// The Theater tab: a run played back as one story across its devices. The script is on the left,
// the device on air sits large on a program monitor, the others on a camera wall, and one
// transport drives a single clock every recording (or, without one, the run's screenshots) follows.
//
// The viewer mounts this into an empty container after each render and disposes it before the
// next (see run-report-tab-host.ts), so everything here is plain DOM that dispose can fully undo.
// Time inside the view is story time (ms from the run's first timestamp); the host speaks epoch ms.
import { mountStageEvidence, type StageChoice } from './run-report-stage';
import { clipFrameSource } from './run-report-clip-player';
import { videoClipRate, videoClipScale } from './run-report-trail-replay';
import { DEFAULT_SCREEN, deviceFrame, frameKindFor, frameSizeOf, hingeOf, placeInEnvelope, registeredFrameFor, type FrameKind, type Hinge } from './run-report-device-frames';
import type { ReportTabHost, ReportTabMount } from './run-report-tab-host';
import {
  acts, BASE, browserHost, buildTheaterStory, cameraCuts, coverFor, chapterIndexAt, chapterStep, clock, deviceActions,
  besideInset, deviceTitle, fit, frameAt, screenshotOutlasts, handoffLayout, labelParts, lapseWindows, LAPSE_RATE, loopClock, loopSpan, markAt,
  poseAt, poseShowing, recordingAt, sameSnapshot, scenes, scriptLines, settledMs, SPEEDS, snapshotAt, span, stepClock, stepCount,
  stepNumber, syncVideo, yamlLineState, yamlReached, yamlSeekTimes, yamlSegments,
  type Box, type FoldState, type Snapshot, type TheaterAction, type TheaterDevice, type TheaterMark, type TheaterPose, type TheaterStory, type ScriptLine,
} from './run-report-theater-model';

/** The Theater has something to tell when the run logged at least one step. */
export function theaterAvailable(session: SessionPayload): boolean {
  return (session.trace || []).some((row) => row.objective);
}

const esc = (text: unknown): string =>
  String(text ?? '').replace(/[&<>"']/g, (ch) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[ch]);

/** What the view keeps across remounts, in `host.state`. */
interface TheaterState {
  /** The playhead as epoch ms: a live run's origin moves back when an older row lands, so an offset
   * from it would shift. */
  atMs?: number;
  /** Playing when last disposed; resumed only by an in-place redraw. */
  playing?: boolean;
  /** Explicit choice for this open view; discarded on navigation, even if storage failed. */
  scriptVisible?: boolean;
  speed?: number;
  lapse?: boolean;
  pinned?: string;
  mode?: 'steps' | 'yaml';
  layout?: 'stage' | 'grid';
  evidence?: StageChoice;
}

const SCRIPT_STORAGE_KEY = 'trailblaze-report-theater-script';

function readScriptVisible(): boolean {
  try {
    return localStorage.getItem(SCRIPT_STORAGE_KEY) === 'shown';
  } catch {
    return false;
  }
}

/** The mounted layout choice; only an accepted user change stores state and notifies the host. */
export function theaterLayout(host: Pick<ReportTabHost, 'state' | 'onLayoutChange'>, multi: boolean) {
  let current: 'stage' | 'grid' = host.state.layout === 'grid' ? 'grid' : 'stage';
  return {
    isGrid: () => multi && current === 'grid',
    select(next: 'stage' | 'grid'): boolean {
      if (next === current || !multi) return false;
      current = next;
      host.state.layout = next;
      host.onLayoutChange?.(next);
      return true;
    },
  };
}

const INSET_GAP = 16;
/** Canvas width of a wall cell's copy of the program device: about a cell's size, not the stage's. */
const MIRROR_WIDTH = 360;
const MIRROR_REFRESH_MS = 500;
/** Ripples only read at speeds a person can follow. */
const TAP_MAX_RATE = 4;
/** A frame this late skips its ripples rather than firing them in a burst. */
const LATE_FRAME_S = 0.25;
const STEP_KEYS = new Set(['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown']);
const KIND_LABEL: Record<FrameKind, string> = { 'phone-notch': 'Phone', phone: 'Phone', tablet: 'Tablet', foldable: 'Foldable', browser: 'Browser' };
/** Each fold, with the hinge angle the simulator is set to for it. */
const FOLD_WORDS: Record<FoldState, string> = { closed: 'folded shut 0°', open: 'open flat 180°', tabletop: 'half open 90°' };

/** A pose in words: which way up the screen is, after how far a foldable's hinge is open. */
export function poseWords(pose: TheaterPose): string {
  const way = pose.screen.w > pose.screen.h ? 'landscape' : 'portrait';
  return pose.fold ? `${FOLD_WORDS[pose.fold]}, ${way}` : way;
}


/**
 * The part of a recording that is the lit screen, as a box in the recording's pixels, or null when
 * the screen fills it. A foldable's recording keeps one size while the lit screen changes shape, so
 * a screen of another shape is boxed in its middle behind black bars.
 */
export function litScreenIn(screen: { w: number; h: number }, vw: number, vh: number): { x: number; y: number; w: number; h: number } | null {
  const box = containIn(screen.w, screen.h, vw, vh);
  if (!box || (vw - box.w <= 4 && vh - box.h <= 4)) return null;
  return box;
}
/** Brighter than this, a recording pixel is screen; at or below it, the black a stitch boxes a screen in. */
export const LIT_LEVEL = 40;

/**
 * The first and last lit pixel of `count` pixels read from `rgba` (RGBA bytes) every `stride` pixels
 * from pixel `offset`, or null when none is lit.
 */
export function litSpan(rgba: ArrayLike<number>, count: number, stride = 1, offset = 0): [number, number] | null {
  let first = -1;
  let last = -1;
  for (let k = 0; k < count; k++) {
    const i = (offset + k * stride) * 4;
    if (Math.max(rgba[i], rgba[i + 1], rgba[i + 2]) > LIT_LEVEL) {
      if (first < 0) first = k;
      last = k;
    }
  }
  return first < 0 ? null : [first, last];
}

/**
 * Which of a foldable's `screens` a recording frame of `vw` x `vh` shows, from how far its lit pixels
 * run (`lit`, in the frame's pixels): the screen whose box, centred and scaled to fit, those edges
 * match. A frame with nothing lit is `dark`; one whose edges match no box, or two boxes about as
 * well (a cover and an inner screen can be close to one shape), says nothing.
 */
export function screenShown(
  lit: { x0: number; x1: number; y0: number; y1: number } | null,
  vw: number,
  vh: number,
  screens: Array<{ w: number; h: number }>,
): { w: number; h: number } | 'dark' | undefined {
  if (!lit) return 'dark';
  const tolerance = Math.max(4, 0.008 * Math.max(vw, vh));
  const w = lit.x1 - lit.x0 + 1;
  const h = lit.y1 - lit.y0 + 1;
  if (Math.abs((lit.x0 + lit.x1 + 1) / 2 - vw / 2) > tolerance || Math.abs((lit.y0 + lit.y1 + 1) / 2 - vh / 2) > tolerance) return undefined;
  const scored = screens
    .map((screen) => {
      const box = containIn(screen.w, screen.h, vw, vh);
      return { screen, miss: box ? Math.max(Math.abs(box.w - w), Math.abs(box.h - h)) : Infinity };
    })
    .sort((a, b) => a.miss - b.miss);
  const best = scored[0];
  if (!best || best.miss > tolerance) return undefined;
  const runnerUp = scored.find((other) => !sameShapeAs(other.screen, best.screen));
  return runnerUp && runnerUp.miss - best.miss < tolerance / 3 ? undefined : best.screen;
}

const sameShapeAs = (a: { w: number; h: number }, b: { w: number; h: number }) => Math.abs(a.w - b.w) <= 2 && Math.abs(a.h - b.h) <= 2;

const OUTCOME_LABEL = { passed: 'Passed', failed: 'Failed', healed: 'Self-healed', unknown: '' } as const;

const ROBOT = '<svg class="storyrobot" viewBox="0 0 16 16" aria-hidden="true"><path fill-rule="evenodd" d="M8 .5a1 1 0 1 1 0 2a1 1 0 1 1 0-2zM7.4 2.5h1.2V4H7.4zM5 4h6a3 3 0 0 1 3 3v3.5a3 3 0 0 1-3 3H5a3 3 0 0 1-3-3V7a3 3 0 0 1 3-3zM5.75 7.25a1.25 1.25 0 1 0 0 2.5a1.25 1.25 0 1 0 0-2.5zM10.25 7.25a1.25 1.25 0 1 0 0 2.5a1.25 1.25 0 1 0 0-2.5zM6.5 11h3a.5 .5 0 0 1 0 1h-3a.5 .5 0 0 1 0-1zM.75 7.25H2v3H.75zM14 7.25h1.25v3H14z"/></svg>';
const PLAY_ICON = '<svg data-icon="play" viewBox="0 0 16 16" aria-hidden="true"><path d="M4 2.5v11l9-5.5z"/></svg><svg data-icon="pause" viewBox="0 0 16 16" aria-hidden="true"><path d="M3.5 2.5h3v11h-3zM9.5 2.5h3v11h-3z"/></svg>';

const labelHtml = (text: string): string =>
  labelParts(text).map((part) => (typeof part === 'string' ? esc(part) : `<code class="storyvar">{{${esc(part.variable)}}}</code>`)).join('');

const pct = (value: number, of: number): string => `${(value / of) * 100}%`;

/**
 * Places a mark on a screen of the given shape. The screen shows its picture fitted inside it
 * (`object-fit: contain`), so a capture of another shape, such as a browser resized mid-run,
 * sits letterboxed and its marks must be scaled and offset with it. With no known shape the
 * screen is taken to be the mark's own.
 */
export function markPlacer(mark: { dw: number; dh: number }, screen?: { w: number; h: number } | null) {
  const w = screen && screen.w > 0 && screen.h > 0 ? screen.w : mark.dw;
  const h = screen && screen.w > 0 && screen.h > 0 ? screen.h : mark.dh;
  const scale = Math.min(w / mark.dw, h / mark.dh);
  const ox = (w - mark.dw * scale) / 2, oy = (h - mark.dh * scale) / 2;
  return {
    left: (x: number) => pct(ox + x * scale, w),
    top: (y: number) => pct(oy + y * scale, h),
    width: (dx: number) => pct(dx * scale, w),
    height: (dy: number) => pct(dy * scale, h),
  };
}

/** The device whose wall cell holds a copy: the one on the program, when there is a wall to fill. */
const DEVICE_WORDS: Record<string, string> = { ios: 'iOS', iphone: 'iPhone', ipad: 'iPad', android: 'Android', web: 'Web' };

/** A device's classifier or platform as words: `ios-iphone` reads "iOS iPhone", `android-tablet` "Android tablet". */
export function deviceWords(raw: string): string {
  return raw.split(/[-_\s]+/).filter(Boolean).map((word, index) => {
    const known = DEVICE_WORDS[word.toLowerCase()];
    if (known) return known;
    return index > 0 ? word.toLowerCase() : word.slice(0, 1).toUpperCase() + word.slice(1);
  }).join(' ');
}

export function mirroredDevice(deviceCount: number, onAir: string | undefined, grid: boolean): string | undefined {
  return deviceCount > 1 && !grid ? onAir : undefined;
}

/** What a wall copy would show: a video at its position, a screenshot, or nothing drawable yet. */
export function mirrorKey(shown: { source?: string; clip?: number; videoReady: boolean; currentTime: number; imageReady: boolean; imageSrc: string }): string {
  if (shown.source === 'video' && shown.videoReady) return `v${shown.clip}:${shown.currentTime}`;
  if (shown.source === 'shots' && shown.imageReady) return `i${shown.imageSrc}`;
  return '';
}

/**
 * Whether a wall copy repaints: when what it shows changed, and every `refreshMs` while it hasn't.
 * A paused video can report a frame before it can draw one, so the same position is drawn again.
 */
export function mirrorDue(key: string, last: string | undefined, lastAt: number, now: number, refreshMs: number): boolean {
  return key !== last || now - lastAt >= refreshMs;
}

/** A picture contained in a box, centred, as the program's own video and screenshot are. */
export function containIn(sw: number, sh: number, w: number, h: number): { x: number; y: number; w: number; h: number } | null {
  if (!(sw > 0 && sh > 0 && w > 0 && h > 0)) return null;
  const scale = Math.min(w / sw, h / sh);
  return { x: (w - sw * scale) / 2, y: (h - sh * scale) / 2, w: sw * scale, h: sh * scale };
}

/**
 * Where a screen of `shape` shows in a recording of `vw` x `vh` drawn contained in a `w` x `h` box.
 * A foldable's recording keeps one size while the lit screen changes shape, so a screen of another
 * shape sits centred in it behind black bars; marks placed in that screen's points belong on that
 * part, not on the whole recording. With no shape known it is the whole recording's box.
 */
export function screenInRecording(
  vw: number,
  vh: number,
  w: number,
  h: number,
  shape?: { w: number; h: number } | null,
): { x: number; y: number; w: number; h: number } | null {
  const box = containIn(vw, vh, w, h);
  if (!box || !shape) return box;
  // Measured in the recording's own pixels, as Theater crops it, so both agree on when a screen is boxed.
  const inner = litScreenIn(shape, vw, vh);
  if (!inner) return box;
  const k = box.w / vw;
  return { x: box.x + inner.x * k, y: box.y + inner.y * k, w: inner.w * k, h: inner.h * k };
}

/**
 * How to scale a recording's element so `piece` (a box in the element's pixels) fills as much of
 * the element as its shape allows, centred: `transform` (origin top-left) and where the piece then
 * sits. A foldable's recording boxes a smaller screen behind black bars; zoomed, it reads at the
 * size its own screenshot would.
 */
export function zoomOnto(piece: { x: number; y: number; w: number; h: number }, w: number, h: number): { k: number; transform: string; frame: { x: number; y: number; w: number; h: number } } {
  const k = Math.min(w / piece.w, h / piece.h);
  const fw = piece.w * k;
  const fh = piece.h * k;
  const fx = (w - fw) / 2;
  const fy = (h - fh) / 2;
  const r = (n: number) => Math.round(n * 1000) / 1000;
  const transform = k > 1.001 ? `translate(${r(fx - piece.x * k)}px, ${r(fy - piece.y * k)}px) scale(${Math.round(k * 1e6) / 1e6})` : '';
  return transform ? { k, transform, frame: { x: fx, y: fy, w: fw, h: fh } } : { k: 1, transform, frame: piece };
}

/** Where the view opens: a navigation's moment always wins; otherwise the saved playhead, then the route's. */
export function openingAt(seek: boolean | undefined, routeAt: number | null, saved: number | undefined): number {
  if (seek && routeAt != null) return routeAt;
  return saved ?? routeAt ?? 0;
}

/**
 * Whether a modal dialog (the LLM transcript, the inspector, a zoomed screenshot) is open over the
 * report. A tab's window-level shortcuts must stand down while one is, as the viewer's own do.
 */
export function modalOpen(keyboardScope?: HTMLElement): boolean {
  if (typeof document === 'undefined') return false;
  const selector = '[aria-modal="true"], dialog[open]';
  if (!keyboardScope) return !!document.querySelector(selector);
  // An embedded host may itself be a dialog. Only an overlay, not an ancestor of
  // the shortcut region, owns its keys. Standalone keeps the document-wide guard.
  return [...document.querySelectorAll(selector)].some((modal) => !modal.contains(keyboardScope));
}

const finite = (value: unknown): number | null => {
  if (typeof value === 'string' ? value.trim() === '' : typeof value !== 'number') return null;
  const n = Number(value);
  return Number.isFinite(n) ? n : null;
};

/**
 * The mark with every coordinate a finite number, or null when any is not. A session's trace is
 * untrusted input and these values are written into markup, so nothing else may reach it.
 */
export function cleanMark(mark: TheaterMark): TheaterMark | null {
  const x = finite(mark.x), y = finite(mark.y), dw = finite(mark.dw), dh = finite(mark.dh);
  if (x === null || y === null || dw === null || dh === null || dw <= 0 || dh <= 0) return null;
  const clean: TheaterMark = { kind: mark.kind, t: mark.t, x, y, dw, dh, ok: mark.ok };
  if (mark.kind === 'check' && mark.box) {
    const left = finite(mark.box.left), top = finite(mark.box.top), right = finite(mark.box.right), bottom = finite(mark.box.bottom);
    // A box that isn't four numbers with area falls back to the point.
    if (left !== null && top !== null && right !== null && bottom !== null && right > left && bottom > top) clean.box = { left, top, right, bottom };
  }
  if (mark.kind === 'swipe') {
    const x2 = finite(mark.x2), y2 = finite(mark.y2);
    if (x2 === null || y2 === null) return null;
    clean.x2 = x2;
    clean.y2 = y2;
  }
  return clean;
}

/** A swipe's line and start dot, drawn in its screen's own pixels. Takes only a mark `cleanMark` passed. */
export function swipeSvg(mark: TheaterMark): string {
  const unit = Math.max(mark.dw, mark.dh);
  return `<svg viewBox="0 0 ${mark.dw} ${mark.dh}" preserveAspectRatio="xMidYMid meet" width="100%" height="100%" style="position:absolute;inset:0;overflow:visible"><line pathLength="1" x1="${mark.x}" y1="${mark.y}" x2="${mark.x2}" y2="${mark.y2}" stroke-width="${(unit * 0.012).toFixed(1)}"/><circle cx="${mark.x}" cy="${mark.y}" r="${(unit * 0.014).toFixed(1)}"/></svg>`;
}
const clamp = (value: number, low: number, high: number): number => Math.max(low, Math.min(high, value));

/** How a foldable moved from one pose to the next, as the Theater shows it. */
export type PoseMove = 'fold' | 'unfold' | 'turn';

/**
 * The move between two poses: shutting onto the cover, opening off it, or turning (the lit screen
 * swaps between portrait and landscape). Bending to half-folded and back, or a change of size alone,
 * is drawn without one.
 */
export function poseMove(from: TheaterPose, to: TheaterPose): PoseMove | undefined {
  const shut = (pose: TheaterPose) => pose.fold === 'closed';
  if (shut(from) !== shut(to)) return shut(to) ? 'fold' : 'unfold';
  if (from.fold !== to.fold) return undefined;
  const wide = (pose: TheaterPose) => pose.screen.w > pose.screen.h;
  return wide(from) !== wide(to) ? 'turn' : undefined;
}

/**
 * Keyframes for each part of a move, as offsets of its one duration. A fold closes the open frame's
 * halves about the hinge until they are edge on, then the cover fades in where the phone was; an
 * unfold fades the cover out and swings the halves open. A turn spins the new frame from where the
 * old one stood, and back the other way on the way back.
 */
export function moveKeyframes(move: PoseMove, hinge: 'up' | 'across', to: TheaterPose, from?: TheaterPose): {
  first?: Keyframe[];
  second?: Keyframe[];
  halves?: Keyframe[];
  cover?: Keyframe[];
  frame: Keyframe[];
} {
  const turn = (deg: number) => (hinge === 'up' ? `rotateY(${deg}deg)` : `rotateX(${-deg}deg)`);
  const shut = 84;
  // A phone stood half open like a book starts (or ends) its halves at that pose's angle, not flat.
  const open = (pose: TheaterPose | undefined) => (pose?.fold === 'tabletop' && hinge === 'up' ? BOOK_ANGLE : 0);
  if (move === 'turn') {
    const from = to.screen.w > to.screen.h ? 90 : -90;
    // Shrunk a little half way round, so the frame's corners stay on the stage as it turns.
    return { frame: [{ transform: `rotate(${from}deg)` }, { transform: `rotate(${from / 2}deg) scale(0.84)` }, { transform: 'rotate(0deg)' }] };
  }
  if (move === 'fold') {
    return {
      first: [{ transform: turn(open(from)) }, { transform: turn(shut), offset: 0.6 }, { transform: turn(shut) }],
      second: [{ transform: turn(-open(from)) }, { transform: turn(-shut), offset: 0.6 }, { transform: turn(-shut) }],
      halves: [{ opacity: 1 }, { opacity: 1, offset: 0.5 }, { opacity: 0, offset: 0.7 }, { opacity: 0 }],
      frame: [{ opacity: 0, transform: 'scale(0.92)' }, { opacity: 0, transform: 'scale(0.92)', offset: 0.5 }, { opacity: 1, transform: 'scale(1)', offset: 0.85 }, { opacity: 1, transform: 'scale(1)' }],
    };
  }
  return {
    cover: [{ opacity: 1, transform: 'scale(1)' }, { opacity: 0, transform: 'scale(0.92)', offset: 0.3 }, { opacity: 0, transform: 'scale(0.92)' }],
    first: [{ transform: turn(shut) }, { transform: turn(shut), offset: 0.25 }, { transform: turn(open(to)), offset: 0.9 }, { transform: turn(open(to)) }],
    second: [{ transform: turn(-shut) }, { transform: turn(-shut), offset: 0.25 }, { transform: turn(-open(to)), offset: 0.9 }, { transform: turn(-open(to)) }],
    halves: [{ opacity: 0 }, { opacity: 0, offset: 0.22 }, { opacity: 1, offset: 0.32 }, { opacity: 1 }],
    frame: [{ opacity: 0 }, { opacity: 0, offset: 0.9 }, { opacity: 1 }],
  };
}

/** How far each half of a phone stood half open like a book is turned, as the frame's half-folded pose draws it. */
const BOOK_ANGLE = 22;

/** What a move is doing, shown on the stage while it plays. */
export function moveWords(move: PoseMove, to: TheaterPose): string {
  if (move === 'fold') return 'Folding shut';
  if (move === 'unfold') return to.fold === 'tabletop' ? 'Opening half way' : 'Opening flat';
  return `Turning to ${to.screen.w > to.screen.h ? 'landscape' : 'portrait'}`;
}

/** How long a move's words stay on the stage: longer than the move, so they can be read. */
const MOVE_WORDS_MS = 1800;

/** How long a fold or a turn takes on the stage, in milliseconds of the reader's time. */
const MOVE_MS: Record<PoseMove, number> = { fold: 700, unfold: 700, turn: 520 };

interface Rig {
  device: TheaterDevice;
  /** A foldable's pose the frame is drawn for. */
  pose?: TheaterPose;
  /** A foldable's box, in screen points: big enough for its largest pose, so every pose is drawn at one scale. */
  envelope?: { w: number; h: number };
  /** A half-folded frame's second half: a canvas painted with the screen, and a copy of the taps over it. */
  copy?: { canvas: HTMLCanvasElement; taps: HTMLElement };
  /** The wall copy's second half when half-folded, painted from the wall copy's own screen. */
  mirrorCopy?: HTMLCanvasElement;
  /** What the second half last painted, and when; it repaints only on a change or a refresh. */
  copied?: string;
  copiedAt?: number;
  /** The recording frame last read for which screen it shows, and what it showed. */
  probed?: string;
  shows?: { w: number; h: number } | 'dark';
  slot: number;
  kind: FrameKind;
  ratio: number;
  el: HTMLElement;
  screen: HTMLElement;
  nodes: HTMLElement[];
  /** The element playing the recording `clip` names; a different recording gets a fresh one. */
  video?: HTMLVideoElement;
  clip?: number;
  /** Recordings that would not load or decode: only those fall back to screenshots. */
  failed: Set<number>;
  /** A `play()` still settling, and one the browser refused: not retried until the reader presses
   * play again or the clip changes, as the Timeline player does. */
  playPending?: boolean;
  playRefused?: boolean;
  /** Takes the listeners off `video` when it is replaced. */
  unwire: Array<() => void>;
  img: HTMLImageElement;
  taps: HTMLElement;
  urlEl: HTMLElement | null;
  /** The screenshot on the slideshow, so a frame is only set once. */
  shown?: string;
  url?: string;
  marked?: TheaterAction;
  /** A copy of the frame left in the device's wall cell while the device is on the program, its
   * screen a canvas painted from what the program shows, so the wall still shows every device. */
  mirror: HTMLElement;
  mirrorCanvas: HTMLCanvasElement;
  /** What the canvas last painted and when, so a still screen is not repainted every frame. */
  mirrored?: string;
  mirroredAt: number;
  /** A fold or turn being drawn: its animations and the stand-in frames it lays over the real one. */
  moving?: { animations: Animation[]; ghosts: HTMLElement[] };
}

interface Layout {
  zone: Box;
  inset: Box;
  /** Where the inset's corner starts, measured from the stage. */
  insetCorner: { x: number; y: number };
  wells: Record<string, Box>;
}

const NO_BOX: Box = { x: 0, y: 0, w: 0, h: 0 };

export function mountTheater(container: HTMLElement, host: ReportTabHost): ReportTabMount {
  const state = host.state as TheaterState;
  // Scratch outlives tab visits. Reset even an empty view before its first live steps arrive.
  if (!host.inPlace) delete state.scriptVisible;
  const session = host.session;
  const story = buildTheaterStory({
    trace: session.trace || [],
    meta: session.meta || {},
    recordingYaml: session.recordingYaml,
    originalYaml: session.originalYaml,
    clips: host.clips.map((clip) => ({ startMs: clip.startMs, endMs: clip.endMs, device: clip.device })),
    hasShot: (file) => host.shotSrc(file) !== null,
    stageTimes: (host.events || []).flatMap((stream) => (stream.stage || []).map((mark) => mark.t)),
  });
  if (!story.chapters.length) {
    container.innerHTML = '<div class="empty">This run has no trail steps to play back.</div>';
    return { dispose() { container.innerHTML = ''; } };
  }

  const reduced = host.reducedMotion;
  const chapters = story.chapters;
  const duration = Math.max(1, story.endMs);
  const multi = story.devices.length > 1;
  const cuts = cameraCuts(chapters);
  const windows = lapseWindows(story);
  const byDevice = deviceActions(story);
  const taps = chapters.flatMap((chapter) => chapter.actions).filter((action) => action.mark?.kind === 'tap').sort((a, b) => a.mark!.t - b.mark!.t);
  const deviceNames = story.devices.map((device) => device.name);

  let speed = (SPEEDS as readonly number[]).includes(state.speed as number) ? state.speed! : 1;
  let lapse = state.lapse !== false;
  let pinned = multi && state.pinned && deviceNames.includes(state.pinned) ? state.pinned : undefined;
  let mode: 'steps' | 'yaml' = story.yaml && state.mode === 'yaml' ? 'yaml' : 'steps';
  const layoutSelection = theaterLayout(host, multi);
  const isGrid = layoutSelection.isGrid;
  let scriptVisible = state.scriptVisible ?? readScriptVisible();

  // Where to open: an explicit navigation's moment, else where the reader left off.
  const routeAt = host.initialEpochMs != null ? host.initialEpochMs - story.originMs : null;
  const savedAt = typeof state.atMs === 'number' ? state.atMs - story.originMs : undefined;
  const clk = { t: clamp(openingAt(host.seek, routeAt, savedAt), 0, duration), playing: false, rate: speed };
  // Coming back to the tab resumes the saved playhead; the address names it again so Copy link does.
  if (!host.seek && savedAt !== undefined && story.originMs + clk.t !== host.initialEpochMs) host.setEpochMs(story.originMs + clk.t);
  /** The script line under the pointer: the clock holds while it's set. A hovered step loops. */
  let preview: { t: number; rate: number; loop?: [number, number] } | undefined;
  let reseek = false;
  let snap: Snapshot | undefined;

  // ---- Listener and frame bookkeeping, so dispose can undo everything ----------------------------
  const cleanups: Array<() => void> = [];
  const on = (target: EventTarget, type: string, handler: (event: any) => void, options?: AddEventListenerOptions | boolean) => {
    target.addEventListener(type, handler, options);
    cleanups.push(() => target.removeEventListener(type, handler, options));
  };
  const pending = new Set<number>();
  const later = (fn: () => void) => {
    const id = requestAnimationFrame(() => { pending.delete(id); fn(); });
    pending.add(id);
  };
  let tickId = 0;
  let disposed = false;

  // ---- Markup ---------------------------------------------------------------------------------------
  const meta = session.meta || {};
  const platform = deviceWords([meta.platform, meta.deviceType].filter(Boolean).join(' '));
  const outcomeLabel = OUTCOME_LABEL[story.outcome] || meta.status || '';
  const total = stepCount(chapters);
  container.innerHTML = `
<div class="storyshell"${reduced ? ' data-reduced' : ''}>
  <div class="storytoolbar">
    <div class="storyfacts">
      <span class="storytitle" title="${esc(story.title)}">${esc(story.title)}</span>
      ${outcomeLabel ? `<span class="storystatus" data-outcome="${esc(story.outcome)}">${esc(outcomeLabel)}</span>` : ''}
      ${platform ? `<span class="storyfact">${esc(platform)}</span>` : ''}
      ${multi ? `<span class="storyfact">${story.devices.length} devices</span>` : ''}
      <span class="storyfact">${total} ${total === 1 ? 'step' : 'steps'}</span>
      <span class="storyfact">${esc(meta.duration || clock(story.endMs))}</span>
    </div>
    ${multi ? `<div class="storysegmented" role="group" aria-label="Theater layout"><button type="button" data-story-layout="stage" aria-pressed="${!isGrid()}">Stage</button><button type="button" data-story-layout="grid" aria-pressed="${isGrid()}">Grid</button></div>` : ''}
    <button type="button" class="storyopen" data-story-script aria-expanded="${scriptVisible}">${scriptVisible ? 'Hide script' : 'Show script'}</button>
    <button type="button" class="storyopen" data-story-open title="${esc(host.openMoment?.title ?? 'Open this moment in the Summary')}">${esc(host.openMoment?.label ?? 'Open this moment in Summary')}</button>
  </div>
  <div class="storydirector"${multi ? '' : ' data-single'}${scriptVisible ? '' : ' data-script-hidden'}>
    <aside class="storyrail" aria-label="Script"${scriptVisible ? '' : ' hidden'}>
      <div class="storyrailhead">
        <span class="storyeyebrow">Script</span>
        <span class="storyrailmeta" data-story-railmeta></span>
        ${story.yaml ? '<div class="storysegmented" role="group" aria-label="Script view"><button type="button" data-story-mode="steps">Steps</button><button type="button" data-story-mode="yaml">YAML</button></div>' : ''}
      </div>
      <div class="storyrailscroll" data-story-scroll></div>
      <button type="button" class="storynowpill" data-story-pill tabindex="-1" aria-hidden="true">Jump to now</button>
    </aside>
    <div class="storymain">
      <div class="storystage" data-story-stage></div>
      <div class="storytransport">
        <div class="storytransportbar">
          <button type="button" class="storyplay" data-story-play aria-label="Play">${PLAY_ICON}</button>
          <span class="storytime"><b data-story-time>0:00</b><span>/ ${clock(duration)}</span></span>
          <div class="storysegmented" role="group" aria-label="Playback speed">${SPEEDS.map((value) => `<button type="button" data-story-speed="${value}" aria-pressed="${value === speed}">${value}×</button>`).join('')}</div>
          <button type="button" class="storyswitch" role="switch" data-story-lapse aria-checked="${lapse}"><span class="storyswitchtrack" aria-hidden="true"></span>Time-lapse the waiting</button>
          <span class="storykeys" aria-hidden="true">${esc(`Space play · ←→ ↑↓ step · A auto${multi ? ` · 1-${Math.min(9, story.devices.length)} pin` : ''}`)}</span>
        </div>
        <div class="storyscrub" role="slider" tabindex="0" data-story-slider aria-label="Story time" aria-valuemin="0" aria-valuemax="${Math.floor(duration / 1000)}" aria-valuenow="0">
          <div class="storyscrubtrack" data-story-track></div>
        </div>
      </div>
    </div>
  </div>
  <div class="storysr" role="status" aria-live="polite" data-story-announce></div>
</div>`;

  const q = <T extends HTMLElement = HTMLElement>(selector: string): T => container.querySelector<T>(selector)!;
  const shell = q('.storyshell');
  const stage = q('[data-story-stage]');
  const scroller = q('[data-story-scroll]');
  const railMeta = q('[data-story-railmeta]');
  const pill = q('[data-story-pill]');
  const playButton = q('[data-story-play]');
  const timeEl = q('[data-story-time]');
  const slider = q('[data-story-slider]');
  const track = q('[data-story-track]');
  const announceEl = q('[data-story-announce]');
  const announce = (text: string) => { announceEl.textContent = text; };

  const slotOf = (name: string) => Math.max(0, deviceNames.indexOf(name));
  const deviceTag = (name: string): string => {
    if (!multi) return '';
    const slot = slotOf(name);
    return `<span class="storydevice"><span class="storydeviceindex" data-story-device="${slot % 6}" aria-hidden="true">${String.fromCharCode(65 + slot)}</span>${esc(deviceTitle(name))}</span>`;
  };
  const stepNo = (index: number): string =>
    chapters[index].selfHeal ? `<span class="storychapterno" data-heal>${ROBOT}</span>` : `<span class="storychapterno">${esc(stepNumber(chapters, index))}</span>`;

  // ---- Devices: one frame each, laid over the program and the wall ---------------------------------
  function newVideo(): HTMLVideoElement {
    const video = document.createElement('video');
    video.muted = true;
    video.playsInline = true;
    video.preload = 'metadata';
    return video;
  }

  // Fixed host enclosures do not turn or fold. Recorded folds keep the existing generic rig.
  const registeredFor = (device: TheaterDevice) => device.poses?.some(pose => pose.fold)
    ? undefined : registeredFrameFor(device, host.deviceFrames);

  const rigs: Rig[] = story.devices.map((device, slot) => {
    const pose = poseAt(device, 0);
    const kind: FrameKind = pose?.fold ? 'foldable' : frameKindFor({ platform: device.platform, classifier: device.classifier, name: device.name, screen: device.screen });
    const nodes: HTMLElement[] = [];
    const video = device.recordings.length ? newVideo() : undefined;
    if (video) nodes.push(video);
    const img = document.createElement('img');
    img.className = 'storyshotimg';
    img.alt = '';
    nodes.push(img);
    const none = document.createElement('span');
    none.className = 'storynorecording';
    none.textContent = 'No recording';
    const waiting = document.createElement('span');
    waiting.className = 'storywaiting';
    const tapLayer = document.createElement('div');
    tapLayer.className = 'storytaps';
    nodes.push(none, waiting, tapLayer);
    const el = document.createElement('div');
    el.className = 'storyframe';
    el.style.width = `${BASE}px`;
    el.style.visibility = 'hidden';
    el.dataset.role = 'wall';
    const mirror = document.createElement('div');
    mirror.className = 'storyframe';
    mirror.style.width = `${BASE}px`;
    mirror.style.visibility = 'hidden';
    mirror.dataset.role = 'wall';
    const mirrorCanvas = document.createElement('canvas');
    mirrorCanvas.className = 'storymirror';
    const rig: Rig = { device, pose, slot, kind, ratio: 1, el, screen: el, nodes, video, failed: new Set(), unwire: [], img, taps: tapLayer, urlEl: null, mirror, mirrorCanvas, mirroredAt: 0 };
    if (device.poses && !registeredFor(device)) {
      rig.envelope = envelopeOf(kind, device.poses);
      // Only a foldable stands half open, with the screen drawn on both halves.
      if (device.poses.some((each) => each.fold)) rig.copy = copyOf(tapLayer);
    }
    mountFrame(rig);
    return rig;
  });
  const rigByName = new Map(rigs.map((rig) => [rig.device.name, rig]));

  /** The screen a device's frame is drawn around now: its pose's (a foldable's lit screen, or a turned device's), else its first. */
  function screenOf(rig: Rig): { w: number; h: number } {
    return rig.pose?.screen ?? rig.device.screen ?? DEFAULT_SCREEN[rig.kind];
  }

  /** The box of a device that folds or turns: as wide as its widest pose's frame and as tall as its tallest, in screen points. */
  function envelopeOf(kind: FrameKind, poses: TheaterPose[]): { w: number; h: number } {
    let w = 0;
    let h = 0;
    for (const pose of poses) {
      const size = frameSizeOf(deviceFrame(kind, pose.screen, { fold: pose.fold }), pose.screen);
      w = Math.max(w, size.w);
      h = Math.max(h, size.h);
    }
    return { w, h };
  }

  /** The second half of a half-folded frame: a canvas for the screen, and taps that follow `taps`. */
  function copyOf(taps: HTMLElement): { canvas: HTMLCanvasElement; taps: HTMLElement } {
    const canvas = document.createElement('canvas');
    canvas.className = 'storymirror';
    const copyTaps = document.createElement('div');
    copyTaps.className = 'storytaps';
    const copies = new WeakMap<Node, Node>();
    const follow = new MutationObserver((changes) => {
      for (const change of changes) {
        change.addedNodes.forEach((node) => {
          const twin = node.cloneNode(true);
          copies.set(node, twin);
          copyTaps.append(twin);
        });
        change.removedNodes.forEach((node) => (copies.get(node) as ChildNode | undefined)?.remove());
      }
    });
    follow.observe(taps, { childList: true });
    cleanups.push(() => follow.disconnect());
    return { canvas, taps: copyTaps };
  }

  /** Which way a foldable's hinge runs on its open `screen`, judged against the cover its shut poses showed. */
  function hingeFor(rig: Rig, screen: { w: number; h: number }): Hinge {
    return hingeOf(screen, coverFor(rig.device.poses, screen));
  }

  /** A foldable's frame for `pose`, placed in its box at the scale every pose shares. */
  function envelopeHtml(envelope: { w: number; h: number }, frame: ReturnType<typeof deviceFrame>, screen: { w: number; h: number }): string {
    const at = placeInEnvelope(envelope, frameSizeOf(frame, screen));
    return `<div class="devenvelope" style="aspect-ratio:${envelope.w.toFixed(2)}/${envelope.h.toFixed(2)}">`
      + `<div class="devplace" style="left:${at.left}px;top:${at.top}px;transform:scale(${at.scale})">${frame.html}</div></div>`;
  }

  function mountFrame(rig: Rig): void {
    endMove(rig);
    const makeFrame = () => deviceFrame(rig.kind, screenOf(rig), { url: rig.url, fold: rig.pose?.fold, hinge: hingeFor(rig, screenOf(rig)), registered: registeredFor(rig.device) });
    const frame = makeFrame();
    let html = frame.html;
    let ratio = frame.ratio;
    if (rig.envelope && rig.pose) {
      // Every pose at one scale, in a box sized for the largest, so folding or turning never rescales the device.
      ratio = rig.envelope.h / rig.envelope.w;
      html = envelopeHtml(rig.envelope, frame, rig.pose.screen);
    }
    rig.el.innerHTML = html;
    rig.screen = rig.el.querySelector<HTMLElement>('[data-story-screen]')!;
    rig.screen.append(...rig.nodes);
    const copySlot = rig.el.querySelector<HTMLElement>('[data-story-copy]');
    if (copySlot && rig.copy) copySlot.append(rig.copy.canvas, rig.copy.taps);
    rig.urlEl = rig.el.querySelector<HTMLElement>('[data-story-url]');
    rig.ratio = ratio;
    // The wall copy needs its own SVG IDs, not a second instance of the program's IDs.
    const mirrorFrame = makeFrame();
    rig.mirror.innerHTML = rig.envelope && rig.pose ? envelopeHtml(rig.envelope, mirrorFrame, rig.pose.screen) : mirrorFrame.html;
    rig.mirror.querySelector<HTMLElement>('[data-story-screen]')?.append(rig.mirrorCanvas);
    const mirrorCopySlot = rig.mirror.querySelector<HTMLElement>('[data-story-copy]');
    if (mirrorCopySlot && rig.copy) {
      rig.mirrorCopy ??= Object.assign(document.createElement('canvas'), { className: 'storymirror' });
      mirrorCopySlot.append(rig.mirrorCopy);
    }
    rig.mirrored = undefined;
    rig.copied = undefined;
  }

  /** Stops a fold or turn mid-way: the real frame shows as it is, and the stand-ins go. */
  function endMove(rig: Rig): void {
    const moving = rig.moving;
    if (!moving) return;
    rig.moving = undefined;
    for (const animation of moving.animations) animation.cancel();
    for (const ghost of moving.ghosts) ghost.remove();
  }

  /** Whether a fold or turn is drawn as it happens: only while the run plays, and never for a reader who asked for less motion. */
  function movesShown(): boolean {
    if (!clk.playing && !preview?.loop) return false;
    return !(typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches);
  }

  /**
   * A stand-in frame for `pose` laid over the real one, its screen dark: by the time the recording
   * shows the fold, it already shows the new screen, and a phone's screens go dark as it folds.
   */
  function ghostFrame(rig: Rig, pose: TheaterPose, fold: FoldState): HTMLElement {
    const ghost = document.createElement('div');
    ghost.className = 'storyghost';
    ghost.innerHTML = envelopeHtml(rig.envelope!, deviceFrame('foldable', pose.screen, { fold, hinge: hingeFor(rig, pose.screen) }), pose.screen);
    ghost.querySelector<HTMLElement>('.devfold')?.setAttribute('data-move', '');
    return ghost;
  }

  let moveWordsTimer = 0;
  cleanups.push(() => clearTimeout(moveWordsTimer));

  /** Names the move on the stage for a moment, when the device making it is the one on the program. */
  function announceMove(rig: Rig, words: string): void {
    if (snap && snap.onAir !== rig.device.name) return;
    const el = stage.querySelector<HTMLElement>('[data-story-badge="move"]');
    if (!el) return;
    el.textContent = words;
    el.hidden = false;
    clearTimeout(moveWordsTimer);
    moveWordsTimer = window.setTimeout(() => { el.hidden = true; }, MOVE_WORDS_MS);
  }

  /** Draws a foldable folding shut or opening, or any device turning, over the frame just mounted for its new pose. */
  function showMove(rig: Rig, move: PoseMove, before: TheaterPose, after: TheaterPose): void {
    const real = rig.el.firstElementChild as HTMLElement | null;
    if (!real || typeof real.animate !== 'function' || !rig.envelope) return;
    const open = move === 'fold' ? before : after;
    const keys = moveKeyframes(move, hingeFor(rig, open.screen), after, before);
    const timing: KeyframeAnimationOptions = { duration: MOVE_MS[move], easing: 'cubic-bezier(0.4, 0, 0.2, 1)' };
    const animations: Animation[] = [];
    const ghosts: HTMLElement[] = [];
    if (move === 'turn') {
      const frame = real.querySelector<HTMLElement>('.devframe') ?? real;
      frame.style.transformOrigin = '50% 50%';
      animations.push(frame.animate(keys.frame, timing));
    } else {
      if (move === 'unfold') {
        const cover = ghostFrame(rig, before, 'closed');
        rig.el.append(cover);
        ghosts.push(cover);
        cover.style.transformOrigin = '50% 50%';
        animations.push(cover.animate(keys.cover!, timing));
      }
      // The open screen as two halves on its hinge.
      const halves = ghostFrame(rig, open, 'tabletop');
      rig.el.append(halves);
      ghosts.push(halves);
      animations.push(halves.animate(keys.halves!, timing));
      const first = halves.querySelector<HTMLElement>('[data-half="first"]');
      const second = halves.querySelector<HTMLElement>('[data-half="second"]');
      if (first) animations.push(first.animate(keys.first!, timing));
      if (second) animations.push(second.animate(keys.second!, timing));
      real.style.transformOrigin = '50% 50%';
      animations.push(real.animate(keys.frame, timing));
    }
    rig.moving = { animations, ghosts };
    announceMove(rig, moveWords(move, after));
    animations[0].onfinish = () => { if (rig.moving?.animations === animations) endMove(rig); };
  }

  /** Paints the program device's wall copy from the recording or screenshot the program shows. */
  function paintMirror(): void {
    const name = snap && mirroredDevice(rigs.length, snap.onAir, isGrid());
    const rig = name ? rigByName.get(name) : undefined;
    if (!rig) return;
    const source = rig.screen.dataset.source;
    const videoReady = !!rig.video && rig.video.readyState >= 2;
    const imageReady = rig.img.complete && rig.img.naturalWidth > 0;
    const key = mirrorKey({ source, clip: rig.clip, videoReady, currentTime: rig.video?.currentTime ?? 0, imageReady, imageSrc: rig.img.src });
    const video = key.startsWith('v') ? rig.video! : null;
    const img = key.startsWith('i') ? rig.img : null;
    const now = performance.now();
    if (!mirrorDue(key, rig.mirrored, rig.mirroredAt, now, MIRROR_REFRESH_MS)) return;
    rig.mirrored = key;
    rig.mirroredAt = now;
    const canvas = rig.mirrorCanvas;
    const screen = screenOf(rig);
    const w = MIRROR_WIDTH;
    const h = Math.max(1, Math.round((MIRROR_WIDTH * screen.h) / screen.w));
    if (canvas.width !== w) canvas.width = w;
    if (canvas.height !== h) canvas.height = h;
    const context = canvas.getContext('2d');
    if (!context) return;
    context.clearRect(0, 0, w, h);
    // A clip the fallback decoder took over is drawn from its canvas; the element may have no frame.
    const drawn = video ? clipFrameSource(video) : img;
    const sw = drawn instanceof HTMLVideoElement ? drawn.videoWidth : drawn instanceof HTMLImageElement ? drawn.naturalWidth : drawn?.width ?? 0;
    const sh = drawn instanceof HTMLVideoElement ? drawn.videoHeight : drawn instanceof HTMLImageElement ? drawn.naturalHeight : drawn?.height ?? 0;
    const lit = video && rig.pose ? litScreenIn(screen, sw, sh) : null;
    const box = containIn(lit?.w ?? sw, lit?.h ?? sh, w, h);
    try {
      if (box && drawn && lit) context.drawImage(drawn, lit.x, lit.y, lit.w, lit.h, box.x, box.y, box.w, box.h);
      else if (box && drawn) context.drawImage(drawn, box.x, box.y, box.w, box.h);
    } catch {
      // A frame not drawable yet: the periodic repaint tries again, and playback keeps ticking.
    }
    // Half-folded, the app runs on across the second half: the same screen, drawn there too.
    const copy = rig.pose?.fold === 'tabletop' ? rig.mirrorCopy : undefined;
    if (copy) {
      if (copy.width !== w) copy.width = w;
      if (copy.height !== h) copy.height = h;
      copy.getContext('2d')?.drawImage(canvas, 0, 0);
    }
  }

  const hardwareLabel = (rig: Rig): string => {
    const raw = (!multi && rig.device.classifier) || rig.device.platform;
    const registered = !rig.pose?.fold && registeredFor(rig.device);
    const words = registered ? registered.definition.label : raw ? deviceWords(raw) : KIND_LABEL[rig.kind];
    return rig.pose ? `${words}, ${poseWords(rig.pose)}` : words;
  };

  /** Puts a device's label, everywhere it is shown, back in step with what it is now. */
  const relabel = (rig: Rig) => {
    const label = hardwareLabel(rig);
    container.querySelectorAll<HTMLElement>('[data-story-hardware]').forEach((el) => {
      if (el.dataset.storyHardware === rig.device.name && el.textContent !== label) el.textContent = label;
    });
  };

  /** A device whose screen no step measured takes its shape from its first picture. */
  const adopt = (rig: Rig, w: number, h: number) => {
    if (rig.device.screen || !(w > 0 && h > 0)) return;
    rig.device.screen = { w, h };
    rig.kind = frameKindFor({ platform: rig.device.platform, classifier: rig.device.classifier, name: rig.device.name, screen: rig.device.screen });
    mountFrame(rig);
    // A device named only by its shape is relabelled now that its shape is known.
    relabel(rig);
    applySnapshot();
    requestMeasure();
  };

  function wireVideo(rig: Rig, video: HTMLVideoElement): void {
    const wait = (on_: boolean) => rig.screen.toggleAttribute('data-waiting', on_);
    const listen = (type: string, handler: () => void) => {
      video.addEventListener(type, handler);
      rig.unwire.push(() => video.removeEventListener(type, handler));
    };
    listen('loadedmetadata', () => { adopt(rig, video.videoWidth, video.videoHeight); syncVideos(); });
    // Only the recording that failed gives way to screenshots; the device's later ones still play.
    listen('error', () => {
      if (rig.clip !== undefined) rig.failed.add(rig.clip);
      wait(false);
      paintScreens(preview?.t ?? clk.t);
    });
    listen('waiting', () => wait(true));
    for (const type of ['playing', 'canplay', 'seeked', 'loadeddata']) listen(type, () => wait(false));
  }

  /** Stops a recording and lets go of its decoder and file. */
  function releaseVideo(video: HTMLVideoElement): void {
    video.pause();
    video.removeAttribute('src');
    video.load();
    video.remove();
  }

  /**
   * Points the device's player at another recording. The element is replaced rather than re-sourced:
   * the CSP fallback adopts an element for good, binding its media methods to the clip it took over,
   * so a new `src` on it would keep drawing the old file.
   */
  function loadClip(rig: Rig, index: number, url: string): void {
    let video = rig.video!;
    if (rig.clip !== undefined) {
      const old = video;
      video = newVideo();
      for (const undo of rig.unwire.splice(0)) undo();
      const at = rig.nodes.indexOf(old);
      if (at >= 0) rig.nodes[at] = video;
      if (old.parentNode) old.parentNode.replaceChild(video, old);
      releaseVideo(old);
      rig.video = video;
      rig.screen.removeAttribute('data-waiting');
      wireVideo(rig, video);
    }
    rig.clip = index;
    rig.playPending = false;
    rig.playRefused = false;
    video.src = url;
  }

  for (const rig of rigs) {
    if (rig.video) wireVideo(rig, rig.video);
    on(rig.img, 'load', () => adopt(rig, rig.img.naturalWidth, rig.img.naturalHeight));
    // No step measured this screen: read its shape off its first picture now, rather than waiting
    // for a still or a recording to come on, so the frame and its label are right from the start.
    if (rig.device.screen) continue;
    const still = rig.device.frames.map((frame) => host.shotSrc(frame.file)).find(Boolean);
    const clip = rig.device.recordings.map((recording) => host.clips[recording.clip]?.url).find(Boolean);
    if (still) {
      const probe = new Image();
      on(probe, 'load', () => adopt(rig, probe.naturalWidth, probe.naturalHeight));
      probe.src = still;
    } else if (clip) {
      // A device seen only on video: its first recording's metadata says how big the screen is.
      const probe = newVideo();
      const done = () => { probe.removeAttribute('src'); probe.load(); };
      on(probe, 'loadedmetadata', () => { adopt(rig, probe.videoWidth, probe.videoHeight); done(); });
      cleanups.push(done);
      probe.src = clip;
    }
  }

  // ---- The stage ------------------------------------------------------------------------------------
  let layout: Layout | undefined;
  let settled = false;
  let kept: Snapshot['inset'];
  let nodeSize = { w: 0, h: 0 };
  let zoneEl: HTMLElement | null = null;
  let insetEl: HTMLElement | null = null;
  let insetWellEl: HTMLElement | null = null;
  let framesEl!: HTMLElement;
  let linksEl: SVGElement | null = null;
  let nodeEl: HTMLElement | null = null;
  let wellEls = new Map<string, HTMLElement>();

  function buildStage(): void {
    const grid = isGrid();
    stage.toggleAttribute('data-grid', grid);
    const cell = (rig: Rig) => `<div class="storygridcell" data-story-cell="${esc(rig.device.name)}" data-story-device="${slotOf(rig.device.name) % 6}">
      <span class="storycammeta">${deviceTag(rig.device.name)}<span class="storycamhardware" data-story-hardware="${esc(rig.device.name)}">${esc(hardwareLabel(rig))}</span></span><span class="storygridwell" data-story-well="${esc(rig.device.name)}"></span></div>`;
    const columns = Math.ceil(Math.sqrt(story.devices.length));
    const program = `<section class="storyprogram" aria-label="${grid ? 'Devices' : 'Program'}">
      <div class="storyprogramhead">
        ${grid ? '<span class="storyeyebrow">Devices</span>' : '<span class="storycamera" data-story-camera></span>'}
        <span class="storybadges">
          <span class="storybadge" data-tone="heal" data-story-badge="heal" hidden><span class="storychapterno" data-heal>${ROBOT}</span>Self-Heal with LLM</span>
          <span class="storybadge" data-story-badge="preview" hidden>Preview</span>
          <span class="storybadge" data-story-badge="pinned" hidden>Pinned</span>
          <span class="storybadge" data-tone="move" data-story-badge="move" aria-live="polite" hidden></span>
          <span class="storybadge" data-tone="lapse" data-story-badge="lapse" hidden>Time-lapse ${LAPSE_RATE}×</span>
        </span>
      </div>
      ${grid
        ? `<div class="storyzone storygrid" style="grid-template-columns:repeat(${columns},minmax(0,1fr));grid-template-rows:repeat(${Math.ceil(story.devices.length / columns)},minmax(0,1fr))">${rigs.map(cell).join('')}</div>`
        : '<div class="storyzone" data-story-zone></div>'}
      ${grid ? '' : '<div class="storyinset" data-story-inset aria-hidden="true"><span class="storyinsetlabel" data-story-insetlabel></span><div class="storyinsetwell" data-story-insetwell></div></div>'}
    </section>`;
    const wall = multi && !grid ? `<section class="storywall" aria-label="Devices">
      <div class="storywallhead"><span class="storyeyebrow">Devices</span><button type="button" class="storyauto" data-story-auto aria-pressed="${!pinned}">Auto</button></div>
      <div class="storywallgrid" style="--storycams:${story.devices.length}">${rigs.map((rig, index) => `<button type="button" class="storycam" data-story-pin="${esc(rig.device.name)}" aria-pressed="false" aria-label="Pin device ${String.fromCharCode(65 + index)}, ${esc(deviceTitle(rig.device.name))}">
        <span class="storycamwell" data-story-well="${esc(rig.device.name)}"></span>
        <span class="storycammeta">${deviceTag(rig.device.name)}<span class="storycamhardware" data-story-hardware="${esc(rig.device.name)}">${esc(hardwareLabel(rig))}</span><span class="storycamstate" data-story-camstate></span></span></button>`).join('')}</div>
    </section>` : '';
    const links = multi && !grid
      ? '<svg class="storylinks" data-story-links aria-hidden="true"></svg><div class="storyhandoffnode" data-story-node aria-hidden="true"><span class="storyeyebrow">Handoff</span><code class="storyvar" data-story-var></code></div>'
      : '';
    stage.innerHTML = `${program}${wall}${links}<div class="storyframes" aria-hidden="true"></div>`;
    zoneEl = stage.querySelector<HTMLElement>('[data-story-zone]');
    insetEl = stage.querySelector<HTMLElement>('[data-story-inset]');
    insetWellEl = stage.querySelector<HTMLElement>('[data-story-insetwell]');
    linksEl = stage.querySelector<SVGElement>('[data-story-links]');
    nodeEl = stage.querySelector<HTMLElement>('[data-story-node]');
    framesEl = stage.querySelector<HTMLElement>('.storyframes')!;
    wellEls = new Map([...stage.querySelectorAll<HTMLElement>('[data-story-well]')].map((well) => [well.dataset.storyWell!, well]));
    framesEl.append(...rigs.map((rig) => rig.el), ...rigs.map((rig) => rig.mirror));
    for (const rig of rigs) {
      rig.el.style.visibility = 'hidden';
      rig.mirror.style.visibility = 'hidden';
    }
    layout = undefined;
    kept = undefined;
    nodeSize = { w: 0, h: 0 };
  }

  // Coalesce only already-deferred shape changes. Mount and layout toggles still measure now.
  let measurePending = false;
  const requestMeasure = () => {
    if (measurePending) return;
    measurePending = true;
    later(() => { if (measurePending) measure(); });
  };
  const measure = () => {
    measurePending = false;
    if (disposed) return;
    const origin = stage.getBoundingClientRect();
    const box = (node?: Element | null): Box => {
      const rect = node?.getBoundingClientRect();
      return rect ? { x: rect.left - origin.left, y: rect.top - origin.top, w: rect.width, h: rect.height } : NO_BOX;
    };
    layout = {
      zone: box(zoneEl),
      inset: box(insetWellEl),
      insetCorner: box(insetWellEl?.parentElement),
      wells: Object.fromEntries(deviceNames.map((name) => [name, box(wellEls.get(name))])),
    };
    if (kept && nodeEl) nodeSize = { w: nodeEl.offsetWidth, h: nodeEl.offsetHeight };
    // Read the visible rail in the same layout, before frame-placement writes.
    followTick();
    settled = false;
    framesEl.removeAttribute('data-settled');
    place();
    later(() => later(() => {
      settled = true;
      framesEl.toggleAttribute('data-settled', true);
    }));
  };

  /** Where each frame goes: the program's zone, the inset, or its cell on the wall. */
  function place(): void {
    if (!layout || !snap) return;
    const grid = isGrid();
    const insetDevice = !grid && snap.inset?.reason === 'meanwhile' ? snap.inset.device : undefined;
    const handoff = !grid && snap.inset?.reason === 'handoff' ? snap.inset : undefined;
    const program = rigByName.get(snap.onAir);
    const far = kept && rigByName.get(kept.device);
    const links = layout && kept && far && nodeSize.w > 0 && layout.wells[kept.device]
      ? handoffLayout(layout.zone, nodeSize, layout.wells[kept.device], { program: program?.ratio ?? 1, cam: far.ratio }, kept.from === kept.device)
      : undefined;
    for (const rig of rigs) {
      const name = rig.device.name;
      const well = layout.wells[name] ?? NO_BOX;
      const spot = grid
        ? fit(well, rig.ratio)
        : name === snap.onAir
          ? fit(handoff && links ? links.program : insetDevice ? besideInset(layout.zone, layout.insetCorner, rig.ratio, INSET_GAP) : layout.zone, rig.ratio)
          : name === insetDevice
            ? fit(layout.inset, rig.ratio)
            : fit(well, rig.ratio, 6);
      rig.el.style.transform = `translate(${spot.x.toFixed(2)}px, ${spot.y.toFixed(2)}px) scale(${spot.s.toFixed(5)})`;
      rig.el.style.setProperty('--storyscale', String(spot.s));
      rig.el.style.visibility = '';
      rig.el.dataset.role = grid ? (name === snap.onAir ? 'program' : 'wall') : name === snap.onAir ? 'program' : name === insetDevice ? 'inset' : 'wall';
      // The device on the program still has a cell on the wall; its copy fills it.
      const mirrored = name === mirroredDevice(rigs.length, snap.onAir, grid);
      if (mirrored) {
        const cell = fit(well, rig.ratio, 6);
        rig.mirror.style.transform = `translate(${cell.x.toFixed(2)}px, ${cell.y.toFixed(2)}px) scale(${cell.s.toFixed(5)})`;
        rig.mirror.style.setProperty('--storyscale', String(cell.s));
      }
      rig.mirror.style.visibility = mirrored ? '' : 'hidden';
    }
    if (linksEl && nodeEl) {
      const shown = !!(handoff && links);
      linksEl.toggleAttribute('data-show', shown);
      nodeEl.toggleAttribute('data-show', shown);
      nodeEl.setAttribute('aria-hidden', String(!shown));
      if (links) {
        linksEl.innerHTML = links.links.map((d) => `<path d="${esc(d)}"/>`).join('');
        nodeEl.style.transform = `translate(${links.node.x.toFixed(2)}px, ${links.node.y.toFixed(2)}px)`;
      }
    }
  }

  // ---- The script rail -----------------------------------------------------------------------------
  const chapterEls: HTMLElement[] = [];
  const actionHosts: HTMLElement[] = [];
  const handoffEls: Array<{ el: HTMLElement; chapter: number }> = [];
  let yamlEls: HTMLElement[] = [];
  const rendered = new Map<number, ScriptLine[]>();

  const setAttr = (el: Element, name: string, value: string | undefined) => {
    if (value === undefined) { if (el.hasAttribute(name)) el.removeAttribute(name); } else if (el.getAttribute(name) !== value) el.setAttribute(name, value);
  };

  function buildSteps(): string {
    const sceneStarts = new Map<number, number>();
    if (multi) scenes(chapters).forEach((scene, index) => sceneStarts.set(scene.chapters[0], index));
    const list = acts(story);
    const actStarts = new Map<number, number>();
    if (list.length > 1) list.forEach((act, index) => actStarts.set(act.chapters[0], index));
    const items = chapters.map((item) => {
      const parts: string[] = [];
      const act = actStarts.get(item.index);
      if (act !== undefined) parts.push(`<li class="storyact" aria-hidden="true">${esc(list[act].title)}</li>`);
      for (const handoff of story.handoffs.filter((candidate) => candidate.toChapter === item.index)) {
        parts.push(`<li class="storyhandoff" data-story-handoff="${item.index}"><button type="button" data-story-seek="${esc(handoff.consumedMs)}" data-story-preview="${esc(handoff.consumedMs)}">
          <span class="storyhandoffroute">${deviceTag(handoff.from)}<span aria-label="to">→</span>${deviceTag(handoff.to)}</span>
          <span class="storyhandoffvalue">Handoff <code class="storyvar">{{${esc(handoff.variable)}}}</code>${item.index - handoff.fromChapter > 1 ? `<span>from ${esc(stepNumber(chapters, handoff.fromChapter))}</span>` : ''}</span></button></li>`);
      }
      if (sceneStarts.has(item.index)) {
        const rig = rigByName.get(item.device);
        parts.push(`<li class="storyscene"><button type="button" data-story-seek="${esc(item.startMs)}" data-story-preview="${esc(item.startMs)}">${deviceTag(item.device)}${rig ? `<span class="storyscenehardware" data-story-hardware="${esc(rig.device.name)}">${esc(hardwareLabel(rig))}</span>` : ''}<time>${clock(item.startMs)}</time></button></li>`);
      }
      const title = item.selfHeal
        ? `<span class="storychaptertext storyhealtitle">Self-Heal with LLM${item.outcome === 'failed' ? '<span class="storyfailed">Failed</span>' : ''}</span>`
        : `<span class="storychaptertext">${item.kind === 'verify' ? '<span class="storycheck">Check</span>' : ''}${labelHtml(item.headline)}${item.outcome === 'failed' ? '<span class="storyfailed">Failed</span>' : ''}</span>`;
      parts.push(`<li class="storychapter" data-story-chapter="${item.index}" data-outcome="${esc(item.outcome)}"${item.selfHeal ? ' data-heal' : ''}>
        <button type="button" data-story-seek="${esc(settledMs(item))}" data-story-preview="${esc(item.startMs)}" data-story-loop="${esc(item.startMs)},${esc(item.endMs)}">${stepNo(item.index)}${title}</button>
        <ol class="storyactions" data-story-actions></ol></li>`);
      return parts.join('');
    });
    return `<ol class="storysteps">${items.join('')}</ol>`;
  }

  function buildYaml(): string {
    const lines = story.yaml!.text.split(/\r?\n/);
    const seeks = yamlSeekTimes(story);
    return `<ol class="storyyaml" aria-label="${story.yaml!.source === 'recording' ? 'Recorded trail YAML' : 'Trail YAML'}">${lines.map((text, index) => {
      const seek = seeks.get(index + 1);
      const indent = /^\s*(?:-\s+)?/.exec(text)![0].length;
      const runs = yamlSegments(text).map((segment) => {
        const cls = [segment.type && `syntax-${segment.type}`, segment.variable && 'storyyamlvar'].filter(Boolean).join(' ');
        return cls ? `<span class="${cls}">${esc(segment.text)}</span>` : esc(segment.text);
      }).join('') || ' ';
      return `<li class="storyyamlline" data-state="rest"${seek === undefined ? '' : ` data-seek data-story-seek="${esc(seek)}" data-story-preview="${esc(seek)}"`}><span class="storyyamlno" aria-hidden="true">${index + 1}</span><code${indent ? ` style="padding-left:${indent}ch;text-indent:-${indent}ch"` : ''}>${runs}</code></li>`;
    }).join('')}</ol>`;
  }

  function buildRail(): void {
    rendered.clear();
    scroller.dataset.mode = mode;
    railMeta.textContent = mode === 'yaml' ? (story.yaml!.source === 'recording' ? 'As recorded' : 'As authored') : `${total} ${total === 1 ? 'step' : 'steps'}`;
    scroller.innerHTML = mode === 'yaml' ? buildYaml() : buildSteps();
    container.querySelectorAll<HTMLElement>('[data-story-mode]').forEach((button) => button.setAttribute('aria-pressed', String(button.dataset.storyMode === mode)));
    chapterEls.length = 0;
    actionHosts.length = 0;
    handoffEls.length = 0;
    scroller.querySelectorAll<HTMLElement>('[data-story-chapter]').forEach((el) => {
      const index = Number(el.dataset.storyChapter);
      chapterEls[index] = el;
      actionHosts[index] = el.querySelector<HTMLElement>('[data-story-actions]')!;
    });
    scroller.querySelectorAll<HTMLElement>('[data-story-handoff]').forEach((el) => handoffEls.push({ el, chapter: Number(el.dataset.storyHandoff) }));
    yamlEls = [...scroller.querySelectorAll<HTMLElement>('.storyyamlline')];
  }

  function updateRail(): void {
    if (!snap) return;
    if (mode === 'yaml') {
      const current = chapters[snap.chapter];
      const reached = yamlReached(current, snap.cue);
      const nowLine = snap.cue?.yaml?.from ?? current?.yaml?.from;
      yamlEls.forEach((el, index) => {
        const line = index + 1;
        setAttr(el, 'data-state', yamlLineState(line, current?.yaml, snap!.cue?.yaml, reached, story.yaml?.unplayed));
        setAttr(el, 'data-now', line === nowLine ? '' : undefined);
      });
      return;
    }
    const playhead = snap.action?.t ?? chapters[snap.chapter]?.startMs;
    chapters.forEach((chapter, index) => {
      const el = chapterEls[index];
      if (!el) return;
      const state = index === snap!.chapter ? 'now' : index < snap!.chapter ? 'past' : undefined;
      setAttr(el, 'data-state', state);
      setAttr(el, 'data-now', state === 'now' && !snap!.action ? '' : undefined);
      setAttr(el.firstElementChild!, 'aria-current', state === 'now' ? 'step' : undefined);
      const wanted = index === snap!.chapter || chapter.selfHeal === true;
      if (wanted && !rendered.has(index)) {
        const lines = scriptLines(chapter);
        rendered.set(index, lines);
        actionHosts[index].innerHTML = lines.map((line) => {
          const meta = line.count > 1 ? `×${line.count} · ${span(line.endMs - line.t)}` : line.endMs - line.t >= 2000 ? span(line.endMs - line.t) : '';
          return `<li${line.ok ? '' : ' data-ok="false"'}><button type="button" data-story-seek="${esc(line.at)}" data-story-preview="${esc(line.at)}"${line.detail ? ` title="${esc(line.detail)}"` : ''}><span class="storyactiontext">${labelHtml(line.label)}</span><span class="storyactionmeta">${esc(meta)}</span></button></li>`;
        }).join('');
      } else if (!wanted && rendered.has(index)) {
        actionHosts[index].innerHTML = '';
        rendered.delete(index);
      }
      const lines = rendered.get(index);
      if (lines) {
        [...actionHosts[index].children].forEach((li, k) => {
          const line = lines[k];
          const now = !!snap!.action && line.actions.includes(snap!.action);
          const past = !now && playhead !== undefined && line.t < playhead;
          setAttr(li, 'data-state', now ? 'now' : past ? 'past' : undefined);
          setAttr(li, 'data-now', now ? '' : undefined);
        });
      }
    });
    for (const { el, chapter } of handoffEls) setAttr(el, 'data-live', chapter === snap.chapter ? '' : undefined);
  }

  // Following the playing line, until the reader scrolls away; an explicit seek brings it back.
  let following = true;
  let away = false;
  let instant = true;
  let followKey = '';
  const nowEl = () => scroller.querySelector<HTMLElement>('[data-now]');
  const nowVisible = () => {
    if (!scriptVisible) return true;
    const line = nowEl()?.getBoundingClientRect();
    const view = scroller.getBoundingClientRect();
    return !line || (line.top >= view.top && line.bottom <= view.bottom);
  };
  const paintPill = () => {
    const show = !following && away;
    pill.toggleAttribute('data-show', show);
    pill.tabIndex = show ? 0 : -1;
    pill.setAttribute('aria-hidden', String(!show));
  };
  const followScroll = (smooth: boolean) => {
    if (!scriptVisible) return;
    const target = nowEl();
    if (!target) return;
    const view = scroller.getBoundingClientRect();
    const line = target.getBoundingClientRect();
    const top = Math.max(0, scroller.scrollTop + line.top - view.top - view.height * 0.3);
    if (Math.abs(top - scroller.scrollTop) < 4) return;
    scroller.scrollTo({ top, behavior: smooth && !reduced ? 'smooth' : 'auto' });
  };
  /** Only a new playing line or a seek moves the list; other updates (a hover preview) must not
   * pull it out from under the pointer. */
  const followTick = (force = false) => {
    // Keep the last followed line while folded; revealing resumes the current moment.
    if (!scriptVisible || !snap) return;
    const key = mode === 'yaml' ? `yaml:${snap.chapter}:${snap.cue?.t ?? ''}` : `${snap.chapter}:${snap.action?.t ?? ''}`;
    if (key === followKey && !force) return;
    followKey = key;
    if (following) {
      followScroll(!instant);
      instant = false;
      away = false;
    } else {
      away = !nowVisible();
    }
    paintPill();
  };
  const resumeFollow = () => { following = true; instant = true; followKey = ''; };
  for (const type of ['wheel', 'touchstart', 'keydown']) on(scroller, type, () => { following = false; }, { passive: true });
  on(scroller, 'scroll', () => { if (scriptVisible) { away = !nowVisible(); paintPill(); } }, { passive: true });
  on(pill, 'click', () => { following = true; instant = false; away = false; followScroll(true); paintPill(); });

  // Hovering a line previews its moment on the stage once the pointer actually moves over it, so a
  // list scrolling under a resting pointer doesn't take the stage over.
  let entered: Element | null = null;
  const previewTarget = (event: Event) => (event.target instanceof Element ? event.target.closest('[data-story-preview]') : null);
  on(scroller, 'pointerover', (event: PointerEvent) => { entered = event.pointerType === 'touch' ? null : previewTarget(event); });
  on(scroller, 'pointermove', (event: PointerEvent) => {
    const el = previewTarget(event) as HTMLElement | null;
    if (!el || entered !== el) return;
    entered = null;
    const loop = el.dataset.storyLoop?.split(',').map(Number);
    previewAt(Number(el.dataset.storyPreview), loop && loop.length === 2 ? [loop[0], loop[1]] : undefined);
  });
  on(scroller, 'pointerleave', () => { entered = null; previewAt(undefined); });
  on(scroller, 'click', (event: MouseEvent) => {
    const el = event.target instanceof Element ? event.target.closest<HTMLElement>('[data-story-seek]') : null;
    if (el) seekFrom(Number(el.dataset.storySeek));
  });

  // ---- The transport -------------------------------------------------------------------------------
  const tpct = (t: number) => `${(clamp(t, 0, duration) / duration) * 100}%`;
  const actList = acts(story);
  const scrubActions = chapters.flatMap((chapter) => chapter.actions.map((action) => ({ action, healed: action.healed === true || chapter.selfHeal === true })));
  track.innerHTML = `
    ${actList.length > 1 ? `<div class="storyscrubacts" aria-hidden="true">${actList.map((act, index) => {
      const start = index === 0 ? 0 : chapters[act.chapters[0]].startMs;
      const end = index === actList.length - 1 ? duration : chapters[actList[index + 1].chapters[0]].startMs;
      return `<span style="left:${tpct(start)};width:${tpct(end - start)}">${esc(act.title)}</span>`;
    }).join('')}</div>` : ''}
    <div class="storyscrubbar" data-story-bar>
      ${chapters.filter((chapter) => chapter.selfHeal).map((chapter) => `<span class="storyscrubheal" style="left:${tpct(chapter.startMs)};width:${tpct(chapter.endMs - chapter.startMs)}"></span>`).join('')}
      ${scrubActions.map(({ action, healed }) => `<span class="storyscrubaction" data-story-device="${slotOf(action.device) % 6}"${healed ? ' data-healed' : ''}${action.ok ? '' : ' data-ok="false"'} style="left:${tpct(action.t)};width:${tpct(action.durMs)}"></span>`).join('')}
      ${chapters.slice(1).map((chapter) => `<span class="storyscrubtick" style="left:${tpct(chapter.startMs)}"></span>`).join('')}
      <div class="storyscrubunplayed" data-story-unplayed></div>
      <span class="storyscrubdim" data-story-dim="before" hidden></span><span class="storyscrubdim" data-story-dim="after" hidden></span>
    </div>
    <div class="storyscrubhead" data-story-head></div>
    <div class="storyscrubtip" data-story-tip hidden></div>`;
  const bar = q('[data-story-bar]');
  const head = q('[data-story-head]');
  const unplayed = q('[data-story-unplayed]');
  const tip = q('[data-story-tip]');
  const dimBefore = q('[data-story-dim="before"]');
  const dimAfter = q('[data-story-dim="after"]');

  const paintTransport = (t: number) => {
    const at = tpct(t);
    head.style.left = at;
    unplayed.style.left = at;
    const now = clock(t);
    if (timeEl.textContent !== now) timeEl.textContent = now;
    const seconds = String(Math.floor(t / 1000));
    if (slider.getAttribute('aria-valuenow') !== seconds) {
      slider.setAttribute('aria-valuenow', seconds);
      const index = chapterIndexAt(chapters, t);
      slider.setAttribute('aria-valuetext', `${now} of ${clock(duration)}, step ${stepNumber(chapters, index)}${chapters[index]?.selfHeal ? ', self-heal' : ''}`);
    }
  };
  /** A hovered step's stretch stands out; the rest of the bar dims. */
  const setFocus = (loop?: [number, number]) => {
    bar.toggleAttribute('data-focus', !!loop);
    dimBefore.hidden = dimAfter.hidden = !loop;
    if (loop) {
      dimBefore.style.left = '0';
      dimBefore.style.width = tpct(loop[0]);
      dimAfter.style.left = tpct(loop[1]);
      dimAfter.style.right = '0';
    }
  };
  const paintControls = () => {
    playButton.toggleAttribute('data-playing', clk.playing);
    playButton.setAttribute('aria-label', clk.playing ? 'Pause' : 'Play');
    container.querySelectorAll<HTMLElement>('[data-story-speed]').forEach((button) => button.setAttribute('aria-pressed', String(Number(button.dataset.storySpeed) === speed)));
    q('[data-story-lapse]').setAttribute('aria-checked', String(lapse));
    container.querySelectorAll<HTMLElement>('[data-story-layout]').forEach((button) => button.setAttribute('aria-pressed', String((button.dataset.storyLayout === 'grid') === isGrid())));
  };

  const timeAt = (event: PointerEvent) => {
    const box = track.getBoundingClientRect();
    return clamp(((event.clientX - box.left) / Math.max(1, box.width)) * duration, 0, duration);
  };
  let dragging = false;
  on(slider, 'pointerdown', (event: PointerEvent) => {
    if (event.button !== 0) return;
    dragging = true;
    try { slider.setPointerCapture(event.pointerId); } catch (_) { /* a synthetic pointer has nothing to capture */ }
    seekFrom(timeAt(event), false);
  });
  on(slider, 'pointermove', (event: PointerEvent) => {
    const t = timeAt(event);
    if (dragging) seekFrom(t, false);
    const tipChapter = chapters[chapterIndexAt(chapters, t)];
    const x = event.clientX - track.getBoundingClientRect().left;
    tip.hidden = false;
    tip.style.left = `clamp(7rem, ${x}px, calc(100% - 7rem))`;
    tip.innerHTML = `<span class="storyscrubtiphead"><b>${clock(t)}</b>${stepNo(tipChapter.index)}${deviceTag(tipChapter.device)}</span><span class="storyscrubtiptext">${labelHtml(tipChapter.headline)}</span>`;
  });
  const endDrag = () => { if (dragging) { dragging = false; commit(); } };
  on(slider, 'pointerup', endDrag);
  on(slider, 'pointercancel', endDrag);
  on(slider, 'pointerleave', () => { tip.hidden = true; });
  on(slider, 'keydown', (event: KeyboardEvent) => {
    const t = clk.t;
    const stepTo = (direction: -1 | 1) => settledMs(chapters[chapterStep(chapters, t, direction)]);
    const to: Record<string, number | undefined> = {
      ArrowLeft: t - 5000, ArrowRight: t + 5000, PageUp: stepTo(-1), PageDown: stepTo(1), Home: 0, End: duration,
    };
    const target = to[event.key];
    if (target === undefined) return;
    event.preventDefault();
    seekFrom(clamp(target, 0, duration));
  });

  // ---- Clock and recordings ------------------------------------------------------------------------
  /** Writes the playhead into the address; only for a discrete change, never per frame. */
  const commit = () => {
    const epoch = story.originMs + clk.t;
    state.atMs = story.originMs + clk.t;
    host.setEpochMs(epoch);
  };

  const refresh = () => {
    paintEvidence();
    const next = snapshotAt(story, cuts, clk, { speed, pinned: isGrid() ? undefined : pinned, grid: isGrid() }, preview?.t);
    if (snap && sameSnapshot(snap, next)) return;
    snap = next;
    applySnapshot();
  };

  function applySnapshot(): void {
    if (!snap) return;
    const s = snap;
    const grid = isGrid();
    const onAir = rigByName.get(s.onAir);
    const camera = stage.querySelector<HTMLElement>('[data-story-camera]');
    if (camera && onAir) {
      const html = `${deviceTag(onAir.device.name)}<span>${esc(hardwareLabel(onAir))}</span>`;
      if (camera.innerHTML !== html) camera.innerHTML = html;
    }
    const badge = (name: string, show: boolean) => { const el = stage.querySelector<HTMLElement>(`[data-story-badge="${name}"]`); if (el) el.hidden = !show; };
    badge('heal', !!chapters[s.shown]?.selfHeal);
    badge('preview', s.previewing);
    badge('pinned', !!pinned && !grid);
    badge('lapse', s.lapsing);
    stage.querySelectorAll<HTMLElement>('[data-story-pin]').forEach((button) => {
      const name = button.dataset.storyPin!;
      button.setAttribute('aria-pressed', String(pinned === name));
      button.dataset.role = name === s.onAir ? 'program' : s.inset?.reason === 'meanwhile' && name === s.inset.device ? 'inset' : 'wall';
      const state_ = button.querySelector<HTMLElement>('[data-story-camstate]');
      if (state_) state_.textContent = pinned === name ? 'Pinned' : '';
    });
    stage.querySelector('[data-story-auto]')?.setAttribute('aria-pressed', String(!pinned));
    stage.querySelectorAll<HTMLElement>('[data-story-cell]').forEach((cell) => { cell.dataset.role = cell.dataset.storyCell === s.onAir ? 'program' : 'wall'; });
    if (insetEl) {
      const device = s.inset?.reason === 'meanwhile' && !grid ? s.inset.device : undefined;
      insetEl.toggleAttribute('data-show', !!device);
      insetEl.setAttribute('aria-hidden', String(!device));
      if (device) q('[data-story-insetlabel]').innerHTML = `${deviceTag(device)}<span>Meanwhile</span>`;
    }
    const newHandoff = s.inset?.reason === 'handoff' && !grid && s.inset.variable !== kept?.variable;
    if (newHandoff) {
      // The box keeps its last handoff while it fades out.
      kept = s.inset;
      const chip = nodeEl?.querySelector<HTMLElement>('[data-story-var]');
      if (chip) chip.textContent = `{{${kept.variable}}}`;
    } else if (s.inset?.reason === 'handoff' && !grid) {
      kept = s.inset;
    }
    paintControls();
    updateRail();
    paintScreens(preview?.t ?? clk.t);
    paintMarks(preview?.t ?? clk.t);
    // Finish compatible content writes before reading handoff/rail geometry. The first
    // placement is synchronous, including the opening pose and evidence panel.
    if (!layout) measure();
    else {
      if (newHandoff && nodeEl) nodeSize = { w: nodeEl.offsetWidth, h: nodeEl.offsetHeight };
      followTick();
      place();
    }
  }

  /** What each screen shows at `t`: its recording, else the screenshot taken last. */
  function paintScreens(t: number): void {
    for (const rig of rigs) {
      const pose = poseNow(rig, t);
      if (pose && pose !== rig.pose) {
        // A device folded or turned: redraw it around the screen now lit, and lay the stage out again.
        // While the run plays, the fold or turn itself is drawn over the new frame.
        const before = rig.pose;
        const move = before && movesShown() && !registeredFor(rig.device) ? poseMove(before, pose) : undefined;
        rig.pose = pose;
        mountFrame(rig);
        if (move && before) showMove(rig, move, before, pose);
        // The mark on it was placed for the old screen's shape: drop it, so it is placed again (or
        // stays gone when no action is current).
        rig.marked = undefined;
        rig.taps.querySelector('.storymark')?.remove();
        relabel(rig);
        const camera = stage.querySelector<HTMLElement>('[data-story-camera] span:last-child');
        if (camera && snap?.onAir === rig.device.name) camera.textContent = hardwareLabel(rig);
        requestMeasure();
      }
      if (rig.video) cropToLitScreen(rig, rig.video);
      const frame = frameAt(rig.device, t);
      const recording = recordingAt(rig.device, t);
      const playing = rig.video && !(recording && rig.failed.has(recording.clip)) && !screenshotOutlasts(recording, frame, t);
      const source = playing ? 'video' : frame ? 'shots' : 'none';
      if (rig.screen.dataset.source !== source) rig.screen.dataset.source = source;
      const file = !playing && frame ? frame.file : undefined;
      if (file !== rig.shown) {
        rig.shown = file;
        const src = file ? host.shotSrc(file) : null;
        if (src) rig.img.src = src; else rig.img.removeAttribute('src');
      }
      if (rig.copy && rig.pose?.fold === 'tabletop') paintCopy(rig, rig.copy.canvas, playing ? 'video' : frame ? 'shots' : 'none');
      if (rig.kind === 'browser' && rig.urlEl) {
        const url = browserHost(story, rig.device.name, t) ?? '';
        if (url !== rig.url) {
          rig.url = url;
          rig.urlEl.textContent = url;
          const copy = rig.mirror.querySelector<HTMLElement>('[data-story-url]');
          if (copy) copy.textContent = url;
        }
      }
    }
  }

  const probeRows = document.createElement('canvas');
  const probeCols = document.createElement('canvas');

  /**
   * A device's pose at `t`: the one whose screen its recording shows now, when the frame on screen
   * says, else the one its fold calls and measured screens give for `t`. A fold call returns before
   * the recording switches screens, so the clock alone would redraw the phone open around a picture
   * of its cover.
   */
  function poseNow(rig: Rig, t: number): TheaterPose | undefined {
    const byClock = poseAt(rig.device, t);
    const video = rig.video;
    if (!byClock || !video || rig.screen.dataset.source !== 'video' || video.readyState < 2 || !video.videoWidth) return byClock;
    const key = `${rig.clip}:${video.currentTime}`;
    if (rig.probed !== key) {
      rig.probed = key;
      const lit = litOf(video);
      rig.shows = lit === undefined ? undefined : screenShown(lit, video.videoWidth, video.videoHeight, rig.device.poses!.map((pose) => pose.screen));
    }
    const shows = rig.shows;
    return shows && shows !== 'dark' ? poseShowing(rig.device, t, shows) ?? byClock : byClock;
  }

  /**
   * How far the lit part of the frame `video` shows runs, read along three rows and three columns
   * through its middle; null when nothing on them is lit, undefined when the frame can't be read.
   */
  function litOf(video: HTMLVideoElement): { x0: number; x1: number; y0: number; y1: number } | null | undefined {
    const vw = video.videoWidth;
    const vh = video.videoHeight;
    try {
      if (probeRows.width !== vw) probeRows.width = vw;
      probeRows.height = 3;
      if (probeCols.height !== vh) probeCols.height = vh;
      probeCols.width = 3;
      const rows = probeRows.getContext('2d', { willReadFrequently: true })!;
      const cols = probeCols.getContext('2d', { willReadFrequently: true })!;
      // Rows clear of a screen's rounded corners; columns inside even the narrowest boxed screen.
      [0.3, 0.5, 0.7].forEach((at, k) => rows.drawImage(video, 0, Math.floor(vh * at), vw, 1, 0, k, vw, 1));
      [0.4, 0.5, 0.6].forEach((at, k) => cols.drawImage(video, Math.floor(vw * at), 0, 1, vh, k, 0, 1, vh));
      const across = rows.getImageData(0, 0, vw, 3).data;
      const down = cols.getImageData(0, 0, 3, vh).data;
      let x0 = Infinity, x1 = -1, y0 = Infinity, y1 = -1;
      for (let k = 0; k < 3; k++) {
        const row = litSpan(across, vw, 1, k * vw);
        if (row) { x0 = Math.min(x0, row[0]); x1 = Math.max(x1, row[1]); }
        const col = litSpan(down, vh, 3, k);
        if (col) { y0 = Math.min(y0, col[0]); y1 = Math.max(y1, col[1]); }
      }
      return x1 < 0 || y1 < 0 ? null : { x0, x1, y0, y1 };
    } catch {
      // A recording from another origin can't be read back; the clock decides alone.
      return undefined;
    }
  }

  /** Paints the second half of a half-folded frame with what the first half's screen shows. */
  function paintCopy(rig: Rig, canvas: HTMLCanvasElement, source: string): void {
    const slot = canvas.parentElement;
    if (!slot) return;
    const w = Math.max(1, Math.round(slot.offsetWidth));
    const h = Math.max(1, Math.round(slot.offsetHeight));
    const videoReady = !!rig.video && rig.video.readyState >= 2;
    const imageReady = rig.img.complete && rig.img.naturalWidth > 0;
    // Like the wall copy: a paused frame is not redrawn every tick, only when it changes or is due.
    const key = `${w}x${h}:${mirrorKey({ source, clip: rig.clip, videoReady, currentTime: rig.video?.currentTime ?? 0, imageReady, imageSrc: rig.img.src })}`;
    const now = performance.now();
    if (!mirrorDue(key, rig.copied, rig.copiedAt ?? 0, now, MIRROR_REFRESH_MS)) return;
    rig.copied = key;
    rig.copiedAt = now;
    if (canvas.width !== w) canvas.width = w;
    if (canvas.height !== h) canvas.height = h;
    const context = canvas.getContext('2d');
    if (!context) return;
    const video = source === 'video' && rig.video && rig.video.readyState >= 2 ? rig.video : null;
    const img = source === 'shots' && rig.img.complete && rig.img.naturalWidth > 0 ? rig.img : null;
    // Nothing to draw yet (the recording is still loading): leave the half clear so it shows the same
    // empty screen as the other half, not a black one beside it.
    if (!video && !img) {
      context.clearRect(0, 0, w, h);
      return;
    }
    context.fillStyle = '#000';
    context.fillRect(0, 0, w, h);
    try {
      if (video) {
        const lit = rig.pose ? litScreenIn(rig.pose.screen, video.videoWidth, video.videoHeight) : null;
        const from = lit ?? { x: 0, y: 0, w: video.videoWidth, h: video.videoHeight };
        const box = containIn(from.w, from.h, w, h);
        if (box) context.drawImage(clipFrameSource(video), from.x, from.y, from.w, from.h, box.x, box.y, box.w, box.h);
      } else if (img) {
        const box = containIn(img.naturalWidth, img.naturalHeight, w, h);
        if (box) context.drawImage(img, box.x, box.y, box.w, box.h);
      }
    } catch {
      // A frame not drawable yet: the next tick paints it.
    }
  }

  /** Fills a screen with the part of its recording that is that screen: a foldable's lit one, or a turned device's new way up. */
  function cropToLitScreen(rig: Rig, video: HTMLVideoElement): void {
    const lit = rig.pose ? litScreenIn(rig.pose.screen, video.videoWidth, video.videoHeight) : null;
    const style = lit
      ? { objectFit: 'fill', width: `${(video.videoWidth / lit.w) * 100}%`, height: `${(video.videoHeight / lit.h) * 100}%`, left: `${(-lit.x / lit.w) * 100}%`, top: `${(-lit.y / lit.h) * 100}%` }
      : { objectFit: '', width: '', height: '', left: '', top: '' };
    for (const [key, value] of Object.entries(style) as Array<[keyof typeof style, string]>) {
      if (video.style[key] !== value) video.style[key] = value;
    }
  }

  function syncVideos(): void {
    const view = preview ?? clk;
    const live = preview ? preview.loop !== undefined : clk.playing;
    for (const rig of rigs) {
      const recording = recordingAt(rig.device, view.t);
      const clip = recording && host.clips[recording.clip];
      if (!rig.video) continue;
      if (!recording || !clip || rig.failed.has(recording.clip)) {
        // Stills stand in here, so the clip loaded for another recording must not play on behind them.
        if (!rig.video.paused) rig.video.pause();
        continue;
      }
      // A rebound device swaps clips; the frame loop resumes syncing once the new one loads.
      if (rig.clip !== recording.clip) loadClip(rig, recording.clip, clip.url);
      const video = rig.video;
      if (video.readyState < 1) continue;
      const length = Number.isFinite(video.duration) ? video.duration : null;
      const scale = videoClipScale(clip, length);
      const command = syncVideo(video, ((view.t - recording.startMs) / 1000) * scale, live, view.rate, speed, reseek);
      if (command.seek !== undefined) video.currentTime = command.seek;
      if (command.play) {
        const rate = videoClipRate(clip, length, command.rate ?? speed);
        if (rate > 0 && Math.abs(video.playbackRate - rate) > 0.02) video.playbackRate = rate;
        if (video.paused && !rig.playPending && !rig.playRefused) {
          const played = video.play();
          if (played && played.then) {
            rig.playPending = true;
            // Autoplay refused: the clock still runs on the stills. A play a pause or a new load cut
            // short is retried on the next frame.
            played.then(() => { rig.playPending = false; }, (error: unknown) => {
              rig.playPending = false;
              if ((error as { name?: string } | null)?.name === 'NotAllowedError') rig.playRefused = true;
            });
          }
        }
      } else if (!video.paused) {
        video.pause();
      }
    }
    reseek = false;
  }

  /** The mark's element, or null when its coordinates aren't usable numbers. */
  const markNode = (raw: TheaterMark, screen: Rig['device']['screen']): HTMLElement | null => {
    const mark = cleanMark(raw);
    if (!mark) return null;
    const at = markPlacer(mark, screen);
    const node = document.createElement('span');
    node.className = 'storymark';
    if (mark.kind === 'swipe') {
      node.dataset.kind = 'swipe';
      node.innerHTML = swipeSvg(mark);
      return node;
    }
    if (mark.kind === 'check' && !mark.ok) node.dataset.ok = 'false';
    // A check that knows what it found outlines that element; otherwise it marks the point.
    if (mark.box) {
      node.dataset.kind = 'box';
      node.style.left = at.left(mark.box.left);
      node.style.top = at.top(mark.box.top);
      node.style.width = at.width(mark.box.right - mark.box.left);
      node.style.height = at.height(mark.box.bottom - mark.box.top);
      return node;
    }
    node.dataset.kind = mark.kind;
    node.style.left = at.left(mark.x);
    node.style.top = at.top(mark.y);
    return node;
  };

  /** Each screen keeps its latest tap, swipe or check on it, paused or playing. */
  function paintMarks(t: number): void {
    for (const rig of rigs) {
      const action = markAt(byDevice.get(rig.device.name) ?? [], t);
      if (rig.marked !== action) {
        rig.marked = action;
        rig.taps.querySelector('.storymark')?.remove();
        const node = action?.mark && markNode(action.mark, screenOf(rig));
        if (node) rig.taps.append(node);
      }
    }
  }

  const ripple = (action: TheaterAction) => {
    const rig = rigByName.get(action.device);
    const mark = action.mark && cleanMark(action.mark);
    if (!rig || !mark) return;
    const dot = document.createElement('span');
    dot.className = 'storytap';
    const at = markPlacer(mark, screenOf(rig));
    dot.style.left = at.left(mark.x);
    dot.style.top = at.top(mark.y);
    rig.taps.append(dot);
  };
  // One listener clears every ripple as it finishes.
  on(stage, 'animationend', (event: AnimationEvent) => {
    if (event.target instanceof Element && event.target.classList.contains('storytap')) event.target.remove();
  });

  function seek(t: number): void {
    clk.t = clamp(t, 0, duration);
    clk.rate = speed;
    state.atMs = story.originMs + clk.t;
    paintTransport(clk.t);
    refresh();
    syncVideos();
    paintScreens(clk.t);
    paintMarks(clk.t);
  }

  /** A deliberate move of the playhead: drops any preview, follows it in the script and, once
   * the move is over, writes it to the address. */
  function seekFrom(t: number, done = true): void {
    preview = undefined;
    setFocus(undefined);
    resumeFollow();
    seek(t);
    followTick(true);
    if (done) commit();
  }

  function previewAt(t: number | undefined, loop?: [number, number]): void {
    if (t === undefined && !preview) return;
    if (t !== undefined && preview?.t === t && preview.loop?.[0] === loop?.[0] && preview.loop?.[1] === loop?.[1]) return;
    // A step with no length, or a reader who asked for less motion, gets a still frame.
    const plays = loop && loop[1] > loop[0] && !reduced ? loop : undefined;
    preview = t === undefined ? undefined : { t, rate: speed, loop: plays };
    setFocus(loop);
    paintTransport(loop && t !== undefined ? t : clk.t);
    refresh();
    syncVideos();
    paintScreens(preview?.t ?? clk.t);
    paintMarks(preview?.t ?? clk.t);
  }

  function setPlaying(playing: boolean): void {
    if (playing && clk.t >= duration - 50) clk.t = 0;
    clk.playing = playing;
    clk.rate = speed;
    if (playing) for (const rig of rigs) rig.playRefused = false;
    refresh();
    paintControls();
    syncVideos();
    if (!playing) commit();
  }

  const chapterJump = (direction: -1 | 1) => {
    const target = chapterStep(chapters, clk.t, direction);
    const chapter = chapters[target];
    if (!chapter) return;
    seekFrom(settledMs(chapter));
    announce(`Step ${stepNumber(chapters, target)} of ${total}${chapter.selfHeal ? ', self-heal' : ''}: ${chapter.headline}`);
  };

  const pin = (name: string | undefined) => {
    pinned = name;
    state.pinned = name;
    snap = undefined;
    refresh();
    announce(name ? `Camera pinned to ${deviceTitle(name)}` : 'Automatic camera');
  };

  const setMode = (next: 'steps' | 'yaml') => {
    if (next === mode || (next === 'yaml' && !story.yaml)) return;
    mode = next;
    state.mode = next;
    buildRail();
    resumeFollow();
    updateRail();
    followTick(true);
  };

  const setLayout = (next: 'stage' | 'grid') => {
    if (!layoutSelection.select(next)) return;
    buildStage();
    snap = undefined;
    refresh();
  };

  const toggleScript = () => {
    scriptVisible = !scriptVisible;
    state.scriptVisible = scriptVisible;
    const rail = q('.storyrail');
    const button = q('[data-story-script]');
    if (!scriptVisible && rail.contains(document.activeElement)) button.focus({ preventScroll: true });
    rail.hidden = !scriptVisible;
    q('.storydirector').toggleAttribute('data-script-hidden', !scriptVisible);
    button.textContent = scriptVisible ? 'Hide script' : 'Show script';
    button.setAttribute('aria-expanded', String(scriptVisible));
    if (scriptVisible) resumeFollow();
    measure();
    try {
      localStorage.setItem(SCRIPT_STORAGE_KEY, scriptVisible ? 'shown' : 'hidden');
    } catch {
      // Storage blocked or absent: keep the choice in this open view.
    }
  };

  const setSpeed = (value: number) => {
    speed = value;
    state.speed = value;
    clk.rate = value;
    if (preview) preview.rate = value;
    paintControls();
  };

  // ---- Clicks and keys -----------------------------------------------------------------------------
  on(shell, 'click', (event: MouseEvent) => {
    const el = event.target instanceof Element ? event.target.closest<HTMLElement>('button') : null;
    if (!el) return;
    const d = el.dataset;
    if (d.storyPlay !== undefined) setPlaying(!clk.playing);
    else if (d.storySpeed) setSpeed(Number(d.storySpeed));
    else if (d.storyLapse !== undefined) { lapse = !lapse; state.lapse = lapse; paintControls(); }
    else if (d.storyPin) pin(pinned === d.storyPin ? undefined : d.storyPin);
    else if (d.storyAuto !== undefined) pin(undefined);
    else if (d.storyMode) setMode(d.storyMode as 'steps' | 'yaml');
    else if (d.storyLayout) setLayout(d.storyLayout as 'stage' | 'grid');
    else if (d.storyScript !== undefined) toggleScript();
    else if (d.storyOpen !== undefined) host.openTab('summary', story.originMs + clk.t);
  });

  on(host.keyboardScope ?? window, 'keydown', (event: KeyboardEvent) => {
    if (event.metaKey || event.ctrlKey || event.altKey || event.defaultPrevented || (event.repeat && !STEP_KEYS.has(event.key))) return;
    // A dialog over the report owns the keyboard.
    if (modalOpen(host.keyboardScope)) return;
    const target = event.target instanceof Element ? event.target : null;
    if (target?.closest('input, textarea, select, audio, video, [contenteditable], .storyevidencemenu, [role=listbox], [role=menu]')) return;
    const onControl = target?.closest('button, a, summary, [role=switch]');
    if (event.key === ' ') {
      if (onControl) return;
      event.preventDefault();
      setPlaying(!clk.playing);
    } else if (STEP_KEYS.has(event.key)) {
      // The scrubber's own arrows seek by seconds; it has no use for up and down.
      if ((event.key === 'ArrowLeft' || event.key === 'ArrowRight') && target?.closest('[role=slider]')) return;
      event.preventDefault();
      chapterJump(event.key === 'ArrowLeft' || event.key === 'ArrowUp' ? -1 : 1);
    } else if (event.key === 'a' || event.key === 'A') {
      event.preventDefault();
      // A pinned camera goes back to automatic; otherwise A toggles the time-lapse.
      if (pinned && !isGrid()) pin(undefined);
      else { lapse = !lapse; state.lapse = lapse; paintControls(); announce(lapse ? 'Time-lapse on' : 'Time-lapse off'); }
    } else if (/^[1-9]$/.test(event.key)) {
      const name = deviceNames[Number(event.key) - 1];
      if (name && multi && !isGrid()) { event.preventDefault(); pin(name); }
    }
  }, true);

  // ---- The frame loop ------------------------------------------------------------------------------
  let last = performance.now();
  let committedChapter = chapterIndexAt(chapters, clk.t);
  const tick = (time: number) => {
    if (disposed) return;
    const dt = Math.max(0, (time - last) / 1000);
    last = time;
    const looping = preview?.loop ? preview : undefined;
    if (looping) {
      const before = looping.t;
      const next = loopClock(looping.t, looping.rate, speed, lapse, windows, looping.loop!, dt);
      looping.t = next.t;
      looping.rate = next.rate;
      if (next.wrapped) reseek = true;
      if (!reduced && dt < LATE_FRAME_S && looping.rate <= TAP_MAX_RATE) {
        const [from, until] = loopSpan(before, next, looping.loop!);
        for (const action of taps) if (action.mark!.t >= from && action.mark!.t < until) ripple(action);
      }
      paintTransport(looping.t);
      refresh();
    } else if (clk.playing && !preview) {
      const before = clk.t;
      const next = stepClock(clk.t, clk.rate, speed, lapse, windows, dt);
      clk.rate = next.rate;
      clk.t = Math.min(duration, next.t);
      state.atMs = story.originMs + clk.t;
      if (!reduced && dt < LATE_FRAME_S && clk.rate <= TAP_MAX_RATE) {
        for (const action of taps) if (action.mark!.t > before && action.mark!.t <= clk.t) ripple(action);
      }
      const ended = clk.t >= duration;
      if (ended) clk.playing = false;
      paintTransport(clk.t);
      refresh();
      const chapter = chapterIndexAt(chapters, clk.t);
      if (ended || chapter !== committedChapter) { committedChapter = chapter; commit(); }
    }
    const shown = preview?.t ?? clk.t;
    paintEvidence();
    syncVideos();
    paintScreens(shown);
    paintMarks(shown);
    paintMirror();
    tickId = requestAnimationFrame(tick);
  };

  // ---- Start ---------------------------------------------------------------------------------------
  buildRail();
  buildStage();
  // Responsive evidence measures the completed stage, not the half-built mount.
  const evidence = mountStageEvidence(shell, host, state.evidence || (state.evidence = {}));
  const paintEvidence = () => evidence.update(story.originMs + (preview?.t ?? clk.t), story.originMs + clk.t, !!preview);
  cleanups.push(() => evidence.dispose());
  const observer = new ResizeObserver(measure);
  observer.observe(stage);
  cleanups.push(() => observer.disconnect());
  paintTransport(clk.t);
  paintControls();
  refresh();
  tickId = requestAnimationFrame(tick);
  // Data landing or a live update redraws the view under the reader; playback carries on through it.
  if (host.inPlace && state.playing) setPlaying(true);

  return {
    dispose() {
      disposed = true;
      cancelAnimationFrame(tickId);
      for (const id of pending) cancelAnimationFrame(id);
      pending.clear();
      for (const undo of cleanups.splice(0)) undo();
      state.atMs = story.originMs + clk.t;
      state.playing = clk.playing;
      // A recording that stays attached keeps decoding and holding its bytes.
      for (const rig of rigs) {
        for (const undo of rig.unwire.splice(0)) undo();
        if (rig.video) releaseVideo(rig.video);
      }
      container.innerHTML = '';
    },
  };
}
