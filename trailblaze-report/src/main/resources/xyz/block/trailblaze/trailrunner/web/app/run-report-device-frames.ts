// Generic device enclosures for the Theater's stage: a notched phone, an Android phone, a tablet,
// a foldable opened out and a browser window, drawn here as simple vector shapes around a screen opening that is sized
// to the recording's own aspect. They stand for a kind of device, never a particular product.
//
// Every frame is laid out in design units on a 1000-wide canvas (the stage scales the whole frame
// with one transform), so `ratio` — height over width — is known before anything is measured.
// Colors are CSS custom properties the stylesheet maps onto the report's design tokens, which is
// what lets one drawing hold in both themes.

export type FrameKind = 'phone-notch' | 'phone' | 'tablet' | 'foldable' | 'browser';

/** How a foldable is held; see `deviceFrame`. */
export type Fold = 'closed' | 'open' | 'tabletop';
/** Which way a foldable's hinge runs on its open screen: up it, folding like a book, or across it, like a laptop. */
export type Hinge = 'up' | 'across';

/** Short side over long side from which an open screen, seen without its cover, folds like a book. */
const NEARLY_SQUARE = 0.85;

/**
 * Which way the hinge runs on a foldable's open `screen`. Shut, the phone is one half of its open
 * screen with the cover on the outside, so the hinge splits the open screen into the two halves
 * shaped most like the cover: an iPhone Duo's tall inner screen folds across its middle, a Pixel
 * Fold's nearly square one up its middle. With no cover seen, the screen's shape decides: a nearly
 * square one folds like a book, up its long side; a wide one hinges up it and a tall one across it.
 */
export function hingeOf(screen: { w: number; h: number }, cover?: { w: number; h: number } | null): Hinge {
  const narrowness = (w: number, h: number) => Math.min(w, h) / Math.max(w, h);
  const book = screen.w > 0 && screen.h > 0 && narrowness(screen.w, screen.h) >= NEARLY_SQUARE;
  const byShape: Hinge = book ? (screen.w <= screen.h ? 'up' : 'across') : screen.w >= screen.h ? 'up' : 'across';
  if (!cover || !(cover.w > 0 && cover.h > 0 && screen.w > 0 && screen.h > 0)) return byShape;
  const target = narrowness(cover.w, cover.h);
  const up = Math.abs(narrowness(screen.w / 2, screen.h) - target);
  const across = Math.abs(narrowness(screen.w, screen.h / 2) - target);
  return up === across ? byShape : up < across ? 'up' : 'across';
}

export interface FrameInfo {
  platform?: string | null;
  classifier?: string | null;
  /** The device's name in the trail, e.g. "seller"; read as a hint when nothing else says. */
  name?: string | null;
  screen?: { w: number; h: number } | null;
}

/** The enclosure that best stands for a device: by what the run says it is, else by its shape. */
export function frameKindFor(info: FrameInfo): FrameKind {
  const id = `${info.classifier || ''} ${info.platform || ''} ${info.name || ''}`.toLowerCase();
  const screen = info.screen && info.screen.w > 0 && info.screen.h > 0 ? info.screen : null;
  const aspect = screen ? Math.max(screen.w, screen.h) / Math.min(screen.w, screen.h) : 0;
  if (/\b(web|browser|chrome|desktop)\b/.test(id) || /^web/.test(info.classifier || '')) return 'browser';
  if (/ipad|tablet|kiosk/.test(id)) return 'tablet';
  // Phones run upright at about 2:1. A screen at 16:10 or squarer is a tablet either way up, and a
  // landscape 16:9 one is a tablet or a wide external display, which run that way; an upright 16:9 is an
  // older phone.
  const landscape = !!screen && screen.w > screen.h;
  const squat = aspect > 0 && (aspect < 1.7 || (landscape && aspect < 1.9));
  if (/ios|iphone/.test(id)) return squat ? 'tablet' : 'phone-notch';
  if (/android/.test(id)) return squat ? 'tablet' : 'phone';
  return squat ? 'tablet' : 'phone';
}

/** A screen of this kind's usual shape, for a device that never said how big its screen is. */
export const DEFAULT_SCREEN: Record<FrameKind, { w: number; h: number }> = {
  'phone-notch': { w: 402, h: 874 },
  phone: { w: 1080, h: 2400 },
  tablet: { w: 820, h: 1180 },
  foldable: { w: 950, h: 670 },
  browser: { w: 1440, h: 900 },
};

export const FRAME_WIDTH = 1000;
// A slim bar: a frame shown about 1000px wide keeps it near a real browser's size.
const CHROME_HEIGHT = 30;

interface Build {
  height: number;
  screen: { x: number; y: number; w: number; h: number; r: number };
  art: string;
}

const round = (value: number) => Math.round(value * 100) / 100;

/** A rounded rectangle as a closed path, so an enclosure and its opening can share one evenodd fill. */
function roundedRect(x: number, y: number, w: number, h: number, r: number): string {
  const radius = Math.min(r, w / 2, h / 2);
  return `M${round(x + radius)} ${round(y)}H${round(x + w - radius)}A${round(radius)} ${round(radius)} 0 0 1 ${round(x + w)} ${round(y + radius)}`
    + `V${round(y + h - radius)}A${round(radius)} ${round(radius)} 0 0 1 ${round(x + w - radius)} ${round(y + h)}`
    + `H${round(x + radius)}A${round(radius)} ${round(radius)} 0 0 1 ${round(x)} ${round(y + h - radius)}`
    + `V${round(y + radius)}A${round(radius)} ${round(radius)} 0 0 1 ${round(x + radius)} ${round(y)}Z`;
}

interface Spec {
  /** Margin outside the body, where side buttons stand out of it. */
  pad: number;
  bezel: number;
  radius: number;
  inner: number;
}

const SPECS: Record<Exclude<FrameKind, 'browser'>, Spec> = {
  'phone-notch': { pad: 12, bezel: 30, radius: 150, inner: 120 },
  phone: { pad: 12, bezel: 26, radius: 112, inner: 88 },
  tablet: { pad: 8, bezel: 54, radius: 78, inner: 24 },
  foldable: { pad: 12, bezel: 22, radius: 64, inner: 44 },
};

/** The decoration (notch, camera, side buttons) in the device's own upright coordinates: `w` x `h`
 * is the body's canvas, `top` where the screen opening starts. A landscape device turns it. */
function decor(kind: Exclude<FrameKind, 'browser'>, w: number, h: number, spec: Spec): string {
  const cx = w / 2;
  const top = spec.pad + spec.bezel;
  const button = (x: number, y: number, bh: number, side: 'left' | 'right') =>
    `<rect class="devhwrim" x="${side === 'left' ? x - 7 : x}" y="${y}" width="7" height="${bh}" rx="3"/>`;
  if (kind === 'phone-notch') {
    const half = 168;
    const notch = `M${cx - half} ${top}H${cx + half}V${top + 22}A38 38 0 0 1 ${cx + half - 38} ${top + 60}H${cx - half + 38}A38 38 0 0 1 ${cx - half} ${top + 22}Z`;
    return `<path class="devhw" d="${notch}"/>`
      + `<rect class="devdark" x="${cx - 56}" y="${top + 17}" width="112" height="14" rx="7"/>`
      + `<circle class="devdark" cx="${cx + 92}" cy="${top + 24}" r="10"/>`
      + button(spec.pad, 190, 56, 'left') + button(spec.pad, 290, 104, 'left') + button(spec.pad, 420, 104, 'left')
      + button(w - spec.pad, 330, 170, 'right');
  }
  if (kind === 'phone') {
    return `<circle class="devdark" cx="${cx}" cy="${top + 36}" r="17"/>`
      + button(w - spec.pad, 300, 150, 'right') + button(w - spec.pad, 500, 70, 'right');
  }
  if (kind === 'foldable') return `<circle class="devdark" cx="${cx + w / 4}" cy="${spec.pad + spec.bezel / 2}" r="6"/>`;
  return `<circle class="devdark" cx="${cx}" cy="${spec.pad + spec.bezel / 2}" r="7"/>`;
}

/**
 * What folding adds to a handheld: the hinge, up or across the middle of the open screen as `hinge`
 * says (see `hingeOf`); shut, that hinge is the spine along one long edge of the cover. Half-folded,
 * the frame itself bends at the hinge (see `deviceFrame`), so only the hinge is drawn here.
 */
function foldArt(fold: Fold, height: number, spec: Spec, screen: Build['screen'], hinge: Hinge): string {
  if (fold === 'closed') {
    const y = spec.pad + spec.radius;
    return `<rect class="devspine" x="${spec.pad - 2}" y="${round(y)}" width="10" height="${round(height - 2 * y)}" rx="5"/>`;
  }
  // `up`: the hinge is a vertical line at the screen's middle.
  const vertical = hinge === 'up';
  const mid = vertical ? round(screen.x + screen.w / 2) : round(screen.y + screen.h / 2);
  // The hinge shows on the bezel at both ends; across the screen it is only a faint crease.
  const line = vertical
    ? `M${mid} ${spec.pad}V${screen.y}M${mid} ${round(screen.y + screen.h)}V${round(height - spec.pad)}`
    : `M${spec.pad} ${mid}H${screen.x}M${round(screen.x + screen.w)} ${mid}H${FRAME_WIDTH - spec.pad}`;
  if (fold === 'tabletop') return `<path class="devhinge" d="${line}"/>`;
  const crease = vertical ? `M${mid} ${screen.y}V${round(screen.y + screen.h)}` : `M${screen.x} ${mid}H${round(screen.x + screen.w)}`;
  return `<path class="devhinge" d="${line}"/><path class="devcrease" d="${crease}"/>`;
}

function buildHandheld(kind: Exclude<FrameKind, 'browser'>, content: { w: number; h: number }, fold?: Fold, hinge?: Hinge): Build {
  const spec = SPECS[kind];
  const landscape = content.w > content.h;
  const edge = spec.pad + spec.bezel;
  const screenW = FRAME_WIDTH - 2 * edge;
  const screenH = round((screenW * content.h) / content.w);
  const height = round(screenH + 2 * edge);
  const body = roundedRect(spec.pad, spec.pad, FRAME_WIDTH - 2 * spec.pad, height - 2 * spec.pad, spec.radius);
  const opening = roundedRect(edge, edge, screenW, screenH, spec.inner);
  // The decoration is drawn upright and turned a quarter when the device lies on its side.
  // A foldable shut shows its cover, whose camera sits in the screen itself, so no bezel camera is drawn.
  const upright = kind === 'foldable' && fold === 'closed' ? '' : decor(kind, landscape ? height : FRAME_WIDTH, landscape ? FRAME_WIDTH : height, spec);
  const art = `<path class="devbody" fill-rule="evenodd" d="${body}${opening}"/>`
    + `<path class="devrimline" d="${body}"/>`
    + (landscape ? `<g transform="translate(0 ${height}) rotate(-90)">${upright}</g>` : upright);
  const screen = { x: edge, y: edge, w: screenW, h: screenH, r: spec.inner };
  return { height, screen, art: fold ? art + foldArt(fold, height, spec, screen, hinge ?? hingeOf(content)) : art };
}

function buildBrowser(content: { w: number; h: number }): Build {
  const screenH = round((FRAME_WIDTH * content.h) / content.w);
  const height = CHROME_HEIGHT + screenH;
  // The chrome is HTML (see `deviceFrame`), so the vector layer only draws the window's outline.
  const art = `<path class="devrimline" d="${roundedRect(1, 1, FRAME_WIDTH - 2, height - 2, 10)}"/>`;
  return { height, screen: { x: 0, y: CHROME_HEIGHT, w: FRAME_WIDTH, h: screenH, r: 0 }, art };
}

export interface DeviceFrameMarkup {
  html: string;
  /** Height over width: what the stage lays the frame out by. */
  ratio: number;
  /** The screen opening, in the frame's design units (it is `FRAME_WIDTH` wide). */
  screen: { x: number; y: number; w: number; h: number };
}

/** A host-owned static enclosure. Archive data can name a device, never supply this artwork. */
export interface RegisteredDeviceFrame {
  label: string;
  width: number;
  height: number;
  screen: { x: number; y: number; width: number; height: number; radius: number };
  /** Trusted local SVG markup; __FRAME__ IDs are scoped separately for every mounted copy. */
  artwork: string;
}

/** A trusted host selects a registered key using only this device's own identity. */
export interface DeviceFrameHost {
  select(info: FrameInfo): string | undefined;
  frames: Readonly<Record<string, RegisteredDeviceFrame>>;
}

export interface SelectedDeviceFrame {
  id: string;
  definition: RegisteredDeviceFrame;
}

/** Missing, unknown and unregistered selections keep the ordinary frame and label. */
export function registeredFrameFor(info: FrameInfo, host?: DeviceFrameHost): SelectedDeviceFrame | undefined {
  const id = host?.select(info);
  if (!id || !/^[a-z][a-z0-9-]*$/.test(id) || !Object.hasOwn(host!.frames, id)) return undefined;
  const definition = host!.frames[id];
  const s = definition.screen;
  if (![definition.width, definition.height, s.x, s.y, s.width, s.height, s.radius].every(Number.isFinite)
    || definition.width <= 0 || definition.height <= 0 || s.width <= 0 || s.height <= 0
    || s.x < 0 || s.y < 0 || s.radius < 0 || s.x + s.width > definition.width || s.y + s.height > definition.height) return undefined;
  return { id, definition };
}

let frameInstance = 0;

/** A fixed enclosure with the recording contained at its actual aspect inside the glass. */
function registeredDeviceFrame(selected: SelectedDeviceFrame, content: { w: number; h: number }): DeviceFrameMarkup {
  const { id, definition: f } = selected;
  const scale = FRAME_WIDTH / f.width;
  const s = f.screen;
  const fit = Math.min(s.width / content.w, s.height / content.h);
  const w = content.w * fit * scale, h = content.h * fit * scale;
  const left = (s.width * scale - w) / 2, top = (s.height * scale - h) / 2;
  const prefix = `report-frame-${++frameInstance}-`;
  const html = `<div class="devframe" data-device="${id}" style="aspect-ratio:${f.width}/${f.height}">`
    + `<div class="devframescreen" style="left:${s.x * scale}px;top:${s.y * scale}px;width:${s.width * scale}px;height:${s.height * scale}px;border-radius:${s.radius * scale}px">`
    + `<div class="devframecontent" data-story-screen style="left:${left}px;top:${top}px;width:${w}px;height:${h}px"></div></div>`
    + `<svg class="devframeart" viewBox="0 0 ${f.width} ${f.height}" aria-hidden="true" focusable="false">${f.artwork.replaceAll('__FRAME__', prefix)}</svg></div>`;
  return { html, ratio: f.height / f.width, screen: { x: s.x * scale + left, y: s.y * scale + top, w, h } };
}

/** A frame's markup around an empty screen slot (`[data-story-screen]`) the stage fills with the
 * recording. `url` is the browser window's address, kept in `[data-story-url]` for the stage to update.
 * `fold` draws a foldable's hinge: on the spine of a phone shut on its cover, across an opened one.
 *
 * Half-folded (`tabletop`), the frame bends at its hinge: it is drawn twice, each copy clipped to one
 * half and turned about the hinge in 3D, like a book stood half open when the hinge runs up the screen
 * and like a laptop, its top half upright and its bottom half lying flat, when the hinge runs across it. The
 * first half (left or top) holds the screen slot; the second holds `[data-story-copy]`, an empty slot the stage
 * paints a copy of the screen into. `hinge` says which way the hinge runs (see `hingeOf`); without it,
 * it is read from the screen's shape alone. */
export function deviceFrame(kind: FrameKind, screen: { w: number; h: number }, options: { url?: string; fold?: Fold; hinge?: Hinge; registered?: SelectedDeviceFrame } = {}): DeviceFrameMarkup {
  const content = screen.w > 0 && screen.h > 0 ? screen : DEFAULT_SCREEN[kind];
  if (options.registered && !options.fold) return registeredDeviceFrame(options.registered, content);
  const hinge = options.hinge ?? hingeOf(content);
  const build = kind === 'browser' ? buildBrowser(content) : buildHandheld(kind, content, options.fold, hinge);
  const s = build.screen;
  const chrome = kind === 'browser'
    ? `<div class="devchrome"><span class="devlights"><i></i><i></i><i></i></span><span class="devurl" data-story-url>${escapeText(options.url || '')}</span></div>`
    : '';
  const fold = options.fold && kind !== 'browser' ? options.fold : undefined;
  const frame = (slot: string) => `<div class="devframe" data-device="${kind}"${fold ? ` data-fold="${fold}"` : ''} style="aspect-ratio:${FRAME_WIDTH}/${build.height}">`
    + chrome
    + `<div class="devframescreen" style="left:${s.x}px;top:${s.y}px;width:${s.w}px;height:${s.h}px;border-radius:${kind === 'browser' ? '0 0 9px 9px' : `${s.r}px`}">`
    + `<div class="devframecontent" ${slot}></div></div>`
    + `<svg class="devframeart" viewBox="0 0 ${FRAME_WIDTH} ${build.height}" preserveAspectRatio="none" aria-hidden="true">${build.art}</svg>`
    + `</div>`;
  const html = fold === 'tabletop'
    ? `<div class="devfold" data-hinge="${hinge}" style="aspect-ratio:${FRAME_WIDTH}/${build.height}">`
      + `<div class="devhalf" data-half="first">${frame('data-story-screen')}<i class="devshade"></i></div>`
      + `<div class="devhalf" data-half="second">${frame('data-story-copy')}<i class="devshade"></i></div>`
      + `</div>`
    : frame('data-story-screen');
  return { html, ratio: build.height / FRAME_WIDTH, screen: { x: s.x, y: s.y, w: s.w, h: s.h } };
}

/** How big a frame drawn around a screen of `screen` points really is, in those points. */
export function frameSizeOf(frame: DeviceFrameMarkup, screen: { w: number; h: number }): { w: number; h: number } {
  const perUnit = screen.w / frame.screen.w;
  return { w: FRAME_WIDTH * perUnit, h: frame.ratio * FRAME_WIDTH * perUnit };
}

/**
 * Where a frame of `size` goes in a box of `envelope` (both in screen points) drawn `FRAME_WIDTH`
 * wide: centred, at the one scale every frame in that box shares, so a phone shown folded and then
 * opened keeps its real proportions instead of each pose filling the box.
 */
export function placeInEnvelope(envelope: { w: number; h: number }, size: { w: number; h: number }): { left: number; top: number; scale: number } {
  const scale = size.w / envelope.w;
  const height = (FRAME_WIDTH * envelope.h) / envelope.w;
  return { left: round((FRAME_WIDTH * (1 - scale)) / 2), top: round((height - (FRAME_WIDTH * size.h) / envelope.w) / 2), scale: Math.round(scale * 1e5) / 1e5 };
}

function escapeText(text: string): string {
  return text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}

/** Stylesheet for the frames; `--story-hw` and friends are mapped to design tokens by the Theater's. */
export const DEVICE_FRAME_CSS = `
.devframe { position: relative; display: block; width: 100%; isolation: isolate; }
.devframescreen { position: absolute; overflow: hidden; background: var(--story-screen, #000); }
.devframecontent { position: absolute; inset: 0; transform-origin: 0 0; }
.devframeart { position: absolute; inset: 0; width: 100%; height: 100%; pointer-events: none; }
.devbody { fill: var(--story-hw); }
.devhw { fill: var(--story-hw); }
.devhwrim { fill: var(--story-hw-rim); }
.devdark { fill: var(--story-hw-deep); }
.devrimline { fill: none; stroke: var(--story-hw-rim); stroke-width: 3; }
.devspine { fill: var(--story-hw-rim); }
.devhinge { fill: none; stroke: var(--story-hw-rim); stroke-width: 6; }
.devcrease { fill: none; stroke: rgb(128 128 128 / 0.45); stroke-width: 1.5; stroke-dasharray: 8 8; }
/* Half-folded: two copies of the frame, each clipped to a half and turned about the hinge. A hair of
   overlap at the hinge keeps the two halves from opening a seam when they are scaled. */
.devfold { position: relative; width: 100%; perspective: 2600px; }
.devhalf { position: absolute; inset: 0; transform-origin: 50% 50%; }
.devshade { position: absolute; inset: 0; pointer-events: none; }
.devfold[data-hinge="up"] > [data-half="first"] { clip-path: inset(0 calc(50% - 1px) 0 0); transform: rotateY(22deg); }
.devfold[data-hinge="up"] > [data-half="second"] { clip-path: inset(0 0 0 calc(50% - 1px)); transform: rotateY(-22deg); }
.devfold[data-hinge="up"] > [data-half="first"] > .devshade { background: linear-gradient(to right, transparent 20%, rgb(0 0 0 / 0.16) 50%, transparent 50%); }
.devfold[data-hinge="up"] > [data-half="second"] > .devshade { background: linear-gradient(to left, transparent 20%, rgb(0 0 0 / 0.16) 50%, transparent 50%); }
/* Laptop: the top half leans back a little like a lid and the bottom half lies flat, seen from a
   distant eye level with the top edge. The flat half's near edge comes out about an eighth wider than
   the phone and the pose is about five sixths as tall, so it is scaled to the phone's width and
   centred in the box the open phone fills. */
.devfold[data-hinge="across"] { perspective: 6000px; perspective-origin: 50% 0; transform: translateY(12%) scale(0.89); transform-origin: 50% 0; }
.devfold[data-hinge="across"] > [data-half="first"] { clip-path: inset(0 0 calc(50% - 1px) 0); transform: rotateX(-10deg); }
.devfold[data-hinge="across"] > [data-half="second"] { clip-path: inset(calc(50% - 1px) 0 0 0); transform: rotateX(60deg); }
.devfold[data-hinge="across"] > [data-half="second"] > .devshade { background: linear-gradient(to bottom, transparent 50%, rgb(0 0 0 / 0.14) 50%, transparent 100%); }
/* Folding or opening: the halves start flat and are turned by the animation, not held at a pose. */
.devfold[data-move][data-hinge] { transform: none; perspective: 2600px; perspective-origin: 50% 50%; }
.devenvelope { position: relative; width: 100%; }
.devenvelope > .devplace { position: absolute; width: ${FRAME_WIDTH}px; transform-origin: 0 0; }
.devframe[data-device="browser"] { overflow: hidden; border-radius: 10px; background: var(--story-hw); }
.devchrome { position: absolute; top: 0; right: 0; left: 0; display: flex; align-items: center; gap: 10px; height: ${CHROME_HEIGHT}px; padding: 0 10px; background: var(--story-hw); border-bottom: 1px solid var(--story-hw-rim); }
.devlights { display: flex; gap: 6px; flex: none; }
.devlights i { width: 9px; height: 9px; border-radius: 50%; background: var(--story-hw-rim); }
.devlights i:nth-child(1) { background: var(--fail); }
.devlights i:nth-child(2) { background: var(--amber); }
.devlights i:nth-child(3) { background: var(--pass); }
/* A fixed height: an address bar with no address yet is as tall as one with it. */
.devurl { flex: 1; min-width: 0; box-sizing: border-box; height: 20px; padding: 3px 10px; overflow: hidden; border-radius: 999px; background: var(--story-hw-deep); color: color-mix(in oklab, var(--story-ink) 62%, var(--story-hw)); font: 12px/14px ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; text-overflow: ellipsis; white-space: nowrap; }
`;
