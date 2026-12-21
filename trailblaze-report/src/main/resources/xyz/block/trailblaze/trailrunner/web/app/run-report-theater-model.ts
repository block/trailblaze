// The Theater's model: a run's flat trace turned into the story its stage plays, and the pure
// reads over it (who is on air, which line runs now, where the clock fast-forwards). No DOM, so
// the view stays thin and every rule here is testable on its own.
//
// Every time in a story is milliseconds from its start. The payload's own times are epoch ms on
// the capture clock; `originMs` is the epoch the story's zero sits at.
import { frameKindFor } from './run-report-device-frames';
import { conditionalBranchVerdict, conditionalNestedBranchVerdicts, declaredDeviceClassifiers, declaredTrailSteps, isConditionalTool, variableReferences } from './run-report-extract';
import { authoredYaml, type RecordedCall } from './run-report-theater-yaml';
import { childInstants, failureAnchorIndex } from './run-report-trace-model';

export interface YamlSpan {
  /** 1-based, inclusive. */
  from: number;
  to: number;
}

/** What an action drew on the screen: a tap, a swipe, or the point an assertion found. */
export interface TheaterMark {
  kind: 'tap' | 'swipe' | 'check';
  t: number;
  /** Device pixels, in a screen of `dw` x `dh`. A swipe runs from (x, y) to (x2, y2). */
  x: number;
  y: number;
  x2?: number;
  y2?: number;
  dw: number;
  dh: number;
  ok: boolean;
  /** For a check, the element it found, in the same device pixels. */
  box?: MarkBox;
}

export interface TheaterAction {
  t: number;
  durMs: number;
  device: string;
  tool: string;
  label: string;
  /** The tool's own summary or the model's full reasoning, for a tooltip. */
  detail?: string;
  ok: boolean;
  /** Something the AI did while recovering a failed recorded step. */
  healed?: boolean;
  mark?: TheaterMark;
  yaml?: YamlSpan;
  url?: string;
}

export interface TheaterFrame {
  /** When the screenshot was taken. */
  t: number;
  file: string;
}

export interface TheaterRecording {
  /** Index into the host's clips. */
  clip: number;
  startMs: number;
  endMs: number;
}

/** How a foldable phone is held: shut on its cover screen, opened flat, or half-folded and standing. */
export type FoldState = 'closed' | 'open' | 'tabletop';

/** A device's screen from story time `t`: its shape, and on a foldable, which screen is lit and how it is folded. */
export interface TheaterPose {
  t: number;
  screen: { w: number; h: number };
  /** How a foldable is folded; absent on a device the run never folded. */
  fold?: FoldState;
}

export interface TheaterDevice {
  /** The trail's own name for the device, e.g. "seller"; "device" when the run names none. */
  name: string;
  classifier?: string;
  platform?: string;
  /** The first screen a step measured. */
  screen?: { w: number; h: number };
  /** A device the run folded or turned: each change of fold, lit screen or orientation, in time order. Absent otherwise. */
  poses?: TheaterPose[];
  recordings: TheaterRecording[];
  /** Screenshots, by capture time, for a device with no recording that plays. */
  frames: TheaterFrame[];
  /** Time this device led a chapter. */
  activeMs: number;
}

export type ChapterKind = 'setup' | 'trailhead' | 'step' | 'verify' | 'teardown';
export type Outcome = 'passed' | 'failed' | 'healed' | 'unknown';

export interface TheaterChapter {
  index: number;
  kind: ChapterKind;
  text: string;
  headline: string;
  startMs: number;
  endMs: number;
  device: string;
  devices: string[];
  outcome: Outcome;
  /** The recorded step failed and the AI took over. */
  selfHeal?: true;
  yaml?: YamlSpan;
  actions: TheaterAction[];
  /** Recorded binding changes within this chapter, including its initial owner. Not actions. */
  visits?: Cut[];
}

export interface TheaterHandoff {
  variable: string;
  from: string;
  to: string;
  producedMs: number;
  consumedMs: number;
  fromChapter: number;
  toChapter: number;
}

export interface TheaterStory {
  /** The epoch ms the story's zero sits at. */
  originMs: number;
  endMs: number;
  title: string;
  outcome: Outcome;
  devices: TheaterDevice[];
  chapters: TheaterChapter[];
  handoffs: TheaterHandoff[];
  yaml?: { text: string; source: 'original' | 'recording'; unplayed?: YamlSpan[] };
}

export interface TheaterInput {
  trace: TraceStep[];
  meta: RunMeta;
  recordingYaml?: string | null;
  originalYaml?: string | null;
  clips: Array<{ startMs: number; endMs: number; device?: string | null }>;
  /** Marked occurrences near the trace/recording clock also belong to the playable range. */
  stageTimes?: number[];
  /** Whether a screenshot's image is in the report; one that isn't is skipped so the last one holds. */
  hasShot?: (file: string) => boolean;
}

// ---- Building the story ------------------------------------------------------------------------

const normalized = (text: string): string => text.trim().replace(/\s+/g, ' ');

/** Tools that are driver plumbing, never a step of the trail's story. A capture or mark makes one
 * worth showing anyway (a device's own `back` is logged through one of these). */
/** The device a call or dispatch handed over to. Payloads predating `switchTo` name it only in a
 * successful `switchDevice` record's own arguments. */
const switchOf = (step: Pick<TraceStep | TraceChild, 'label' | 'args' | 'ok' | 'switchTo'>): string | null => step.switchTo
  || (step.label === 'switchDevice' && step.ok !== false && /^\s*name\s*:\s*["']?([^"'\n]+)/m.exec(step.args || '')?.[1]?.trim())
  || null;

const PLUMBING = /^(android_|mobile_|ios_|findSelectorMatches$|exec$|block_runIf$|runIf$|wait$|objectiveStatus$|switchDevice$|_)/;
const LINK_WRAPPER = /^open(?:Url|Link)$/i;

/** Text up to its first `. ` or `, `, read past any inside a "quoted" name. */
function firstClause(text: string): string {
  let quoted = false;
  for (let i = 0; i < text.length - 1; i++) {
    if (text[i] === '"') quoted = !quoted;
    else if (!quoted && (text[i] === '.' || text[i] === ',') && /\s/.test(text[i + 1])) return text.slice(0, i + 1);
  }
  return text;
}

/** The step's first sentence, without the device it names. */
export function headline(text: string): string {
  const first = firstClause(normalized(text).replace(/^On the [^,]+,\s*/, ''))
    .replace(/[.,]+$/, '')
    .replace(/\s*\(\{\{\w+\}\}\)/, '');
  return first.slice(0, 1).toUpperCase() + first.slice(1);
}

export function humanizeTool(name: string): string {
  const words = name
    .replace(/^((web|android|mobile|ios)_)+/, '')
    .replace(/([a-z])([A-Z])/g, '$1 $2')
    .replaceAll('_', ' ')
    .split(/\s+/)
    .filter(Boolean)
    .map((word) => (word === word.toUpperCase() && word !== word.toLowerCase() ? word : word.toLowerCase()));
  const text = words.join(' ');
  return text.slice(0, 1).toUpperCase() + text.slice(1);
}

/** A pattern split at its top-level `|`, keeping groups and escapes whole. */
function alternatives(pattern: string): string[] {
  const parts: string[] = [];
  let depth = 0;
  let start = 0;
  for (let i = 0; i < pattern.length; i++) {
    const c = pattern[i];
    if (c === '\\') i++;
    else if (c === '(') depth++;
    else if (c === ')') depth--;
    else if (c === '|' && depth === 0) {
      parts.push(pattern.slice(start, i));
      start = i + 1;
    }
  }
  return [...parts, pattern.slice(start)];
}

/** Whether `(` at 0 closes at the pattern's last character, so the group wraps all of it. */
function wrapsAll(pattern: string): boolean {
  if (!pattern.startsWith('(') || !pattern.endsWith(')')) return false;
  let depth = 0;
  for (let i = 0; i < pattern.length; i++) {
    const c = pattern[i];
    if (c === '\\') i++;
    else if (c === '(') depth++;
    else if (c === ')' && --depth === 0) return i === pattern.length - 1;
  }
  return false;
}

const MAX_PATTERN_CHARS = 300;

/** The words a text pattern matches, when it is words: `(?i).*(Tap now|Insert).*` is "Tap now",
 * with one more it would also take. A pattern that is more than words gives null. */
export function patternWords(pattern: string): { text: string; more: number } | null {
  // A line label reads a pattern someone wrote by hand; a longer one is shown as written, unparsed.
  if (pattern.length > MAX_PATTERN_CHARS) return null;
  let rest = pattern.replace(/\\Q(.*?)\\E/g, (_, literal: string) => literal.replace(/[\\^$.*+?()[\]{}|]/g, '\\$&'));
  let more = 0;
  for (let guard = 0; guard < 8; guard++) {
    const before = rest;
    rest = rest.replace(/^\(\?[a-z]+\)/i, '').replace(/^\^/, '').replace(/^\.\*/, '').replace(/(?<!\\)\$$/, '').replace(/(?<!\\)\.\*$/, '');
    const options = alternatives(rest);
    if (options.length > 1) {
      more += options.length - 1;
      rest = options[0];
    }
    if (wrapsAll(rest)) rest = rest.slice(rest.startsWith('(?:') ? 3 : 1, -1);
    if (rest === before) break;
  }
  // `\d`, `\b` and their kind match classes or positions, not the letter.
  if (/(?<!\\)[[\]()*+?{}|^$]/.test(rest) || /\\[A-Za-z0-9]/.test(rest)) return null;
  const text = rest.replace(/\\(.)/g, '$1').trim();
  return text ? { text, more } : null;
}

/**
 * A YAML or JSON scalar as written: quoted values unescaped, plain ones to the end of the line.
 * A plain null is no value, so a selector's unset field never reads as the word "null".
 */
function scalarValue(raw: string): string | null {
  if (raw.startsWith('"')) {
    const quoted = /^"((?:[^"\\]|\\.)*)"/.exec(raw)?.[0];
    if (quoted) {
      try {
        return JSON.parse(quoted) as string;
      } catch {
        return quoted.slice(1, -1);
      }
    }
  }
  if (raw.startsWith("'")) {
    const quoted = /^'((?:[^']|'')*)'/.exec(raw)?.[1];
    if (quoted !== undefined) return quoted.replaceAll("''", "'");
  }
  return /^(?:null|Null|NULL|~)[\s,}\]]*$/.test(raw) ? null : raw;
}

/** Selector fields in the order a tool honours them: a pattern over its literal, text over ids. */
const TEXT_FIELDS = ['textRegex', 'accessibilityTextRegex', 'contentDescriptionRegex', 'ariaNameRegex', 'text', 'accessibilityText', 'ariaName'];

/** The visible text a selector looked for, from the tool's arguments or its summary. */
function selectorText(row: TraceStep, fields: string[] = TEXT_FIELDS): { text: string; more: number } | null {
  const source = `${row.args || ''}\n${row.tool || ''}`;
  for (const field of fields) {
    const found = new RegExp(`(?<![A-Za-z])${field}["']?[ \\t]*:[ \\t]*([^\\n]+)`).exec(source);
    const value = found ? (scalarValue(found[1].trim()) ?? '').trim() : '';
    if (!value) continue;
    const words = field.endsWith('Regex') ? patternWords(value) : null;
    return words ?? { text: value, more: 0 };
  }
  return null;
}

const SHORT_NOTE_CHARS = 80;

const TYPING = /^(web_type|inputText|type)$/i;

/** What a tool did to the text it targeted, by tool name; the first that matches says it. */
const PHRASES: Array<[tool: RegExp, phrase: (target: string) => string]> = [
  [/^waitUntilNotVisible/i, (target) => `Wait for ${target} to go`],
  [/^assertNotVisible/i, (target) => `No ${target}`],
  [/^web_click/, (target) => `Click ${target}`],
  [/^(tap|click)/i, (target) => `Tap ${target}`],
  [TYPING, (target) => `Type ${target}`],
  [/^(assert|verify|web_verify|waitUntil)/i, (target) => `See ${target}`],
  [/^scrollUntil/, (target) => `Scroll to ${target}`],
];

/** What a script line says: a short reason as written, else what the tool did to what. */
export function actionLabel(row: TraceStep): { label: string; detail?: string } {
  // The navigation fact is safe to show; its resolved target and raw summary are not.
  if (row.opensLink) return { label: 'Open link' };
  const note = (row.note || '').trim();
  const name = row.label || '';
  // Typing is described by what it typed, not by the field it typed into.
  const text = selectorText(row, TYPING.test(name) ? ['text'] : TEXT_FIELDS);
  const quoted = text ? `"${text.text}"${text.more ? ` or ${text.more} more` : ''}` : null;
  const derived = quoted ? PHRASES.find(([tool]) => tool.test(name))?.[1](quoted) ?? null : null;
  const plain = /^_/.test(name) && row.tool ? row.tool.replace(/^./, (c) => c.toUpperCase()) : humanizeTool(name);
  const detail = note || (row.tool || undefined);
  if (note && note.length <= SHORT_NOTE_CHARS) return { label: note, ...(detail ? { detail } : {}) };
  return { label: derived || plain || note, ...(detail ? { detail } : {}) };
}

/** A tool row the run logged only to hand over to the one that does the work: it carries the same
 * reasoning, ran no time, and captured nothing. */
function isDispatch(row: TraceStep, next: TraceStep | undefined): boolean {
  return !row.ms && !row.screenshotFile && !row.mark && !!row.note && !!next && !next.objective && next.note === row.note && next.label !== row.label;
}

function isLlmRow(row: TraceStep): boolean {
  return row.llm != null || !!row.decision || (row.tool === 'agent step' && !row.objective);
}

/** The line ranges of the trail's own YAML: the trailhead's block and each `- step:` / `- verify:`
 * item, found by indentation so the authored bytes can be shown as written. */
export interface YamlItem {
  kind: 'step' | 'verify';
  text: string;
  span: YamlSpan;
}

export interface YamlMap {
  lines: string[];
  trailhead?: YamlSpan;
  items: YamlItem[];
}

const ROOT_KEY = /^(?:-\s+)?[A-Za-z_][\w-]*\s*:/;

export function locateYaml(yaml: string): YamlMap {
  const lines = yaml.replace(/\r\n/g, '\n').split('\n');
  // 0-based [start, end) to a 1-based inclusive span, without the blank lines that trail a block.
  const span = (start: number, end: number): YamlSpan => {
    let last = end;
    while (last > start + 1 && !lines[last - 1].trim()) last--;
    return { from: start + 1, to: last };
  };
  const regionEnd = (start: number) => {
    let end = start + 1;
    while (end < lines.length && !ROOT_KEY.test(lines[end])) end++;
    return end;
  };
  const trailheadAt = lines.findIndex((line) => /^(?:-\s+)?trailhead\s*:/.test(line));
  const trailhead = trailheadAt >= 0 ? span(trailheadAt, regionEnd(trailheadAt)) : undefined;
  const item = /^(\s*)-\s+(step|verify)\s*:/;
  const found: Array<{ kind: 'step' | 'verify'; start: number; end: number }> = [];
  lines.forEach((line, start) => {
    if (!/^(?:-\s+)?(?:trail|prompts)\s*:/.test(line)) return;
    const end = regionEnd(start);
    const region: Array<{ at: number; indent: number; kind: 'step' | 'verify' }> = [];
    for (let at = start + 1; at < end; at++) {
      const match = item.exec(lines[at]);
      if (match) region.push({ at, indent: match[1].length, kind: match[2] as 'step' | 'verify' });
    }
    if (!region.length) return;
    // The shallowest items are the steps; a `step`-named argument nested under a recording is not one.
    const depth = Math.min(...region.map((entry) => entry.indent));
    const steps = region.filter((entry) => entry.indent === depth);
    steps.forEach((entry, k) => found.push({ kind: entry.kind, start: entry.at, end: steps[k + 1]?.at ?? end }));
  });
  const texts = declaredTrailSteps(yaml);
  const aligned = texts.length === found.length;
  return {
    lines,
    ...(trailhead ? { trailhead } : {}),
    items: found.map((entry, k) => ({ kind: entry.kind, text: aligned ? texts[k] : '', span: span(entry.start, entry.end) })),
  };
}

/** A record's picture: its screenshot, else the still the report saved for its first capture. */
const pictureOf = (record: { screenshotFile?: string | null; captureIds?: string[] }): string | null =>
  record.screenshotFile || (record.captureIds?.[0] ? `${record.captureIds[0]}.webp` : null);

/** The largest of `values`, at least `floor`. A loop, not `Math.max(...values)`: a long run has more
 * timestamps than a call can take as arguments. */
function largest(floor: number, values: number[]): number {
  let high = floor;
  for (const value of values) if (value > high) high = value;
  return high;
}

function smallest(values: number[]): number {
  let low = Infinity;
  for (const value of values) if (value < low) low = value;
  return low;
}

/** The extractor's owning completion supplies a recording-free end, never an origin or a
 * replacement for clip coverage. Old payloads and unconfirmed lifecycles retain the fallback. */
function recordingFreeEnd({ trace, clips }: Pick<TheaterInput, 'trace' | 'clips'>): number | null {
  const first = trace[0], end = first?.sessionEndTs;
  return !clips.length && first?.ts != null && Number.isFinite(first.ts)
    && end != null && Number.isFinite(end) && end >= first.ts ? end : null;
}

/** Theater-only admission: trace/recording coverage (or the verified recording-free completion)
 * plus an inclusive two-second margin. Marks and display metadata never extend this baseline. */
export function theaterStageAdmission({ trace, clips }: Pick<TheaterInput, 'trace' | 'clips'>): (t: number) => boolean {
  let start = Infinity, end = -Infinity;
  const include = (t: number | null | undefined) => {
    if (t != null && Number.isFinite(t)) { start = Math.min(start, t); end = Math.max(end, t); }
  };
  const span = (ts: number | null | undefined, ms: number | null | undefined, capture: number | null | undefined) => {
    include(ts); include(capture);
    if (ts != null && Number.isFinite(ts)) include(ts + (ms ?? 0));
  };
  for (const clip of clips) { include(clip.startMs); include(clip.endMs); }
  include(recordingFreeEnd({ trace, clips }));
  for (const row of trace) {
    span(row.ts, row.ms, row.shotEndTs);
    const instants = childInstants(row);
    (row.children || []).forEach((kid, i) => {
      if (kid.ms != null) span(instants[i], kid.ms, kid.shotEndTs);
    });
  }
  return (t) => Number.isFinite(t) && t >= start - 2000 && t <= end + 2000;
}

export function buildTheaterStory(input: TheaterInput): TheaterStory {
  return buildTheaterStoryWithAuthoredYaml(input, authoredYaml);
}

/**
 * Internal testable entry point allowing isolated unit tests to inject a tighter-budget YAML
 * matcher without adding a runtime override to `buildTheaterStory`.
 */
export function buildTheaterStoryWithAuthoredYaml(
  input: TheaterInput,
  resolveAuthoredYaml: typeof authoredYaml = authoredYaml,
): TheaterStory {
  const { trace, meta, clips } = input;
  const stageTimes = (input.stageTimes || []).filter(theaterStageAdmission(input));
  const stamps = [
    ...trace.map((row) => row.ts).filter((ts): ts is number => ts != null),
    ...clips.map((clip) => clip.startMs),
    ...stageTimes,
  ];
  const origin = stamps.length ? smallest(stamps) : 0;
  const rel = (ms: number) => Math.max(0, ms - origin);

  // Devices, in first-seen order, the start device first.
  const traced: string[] = [];
  for (const row of trace) {
    // A handover at the root of or folded under a batch row names a device the row's own stamp (the
    // last) may not.
    const rootTo = switchOf(row);
    if (rootTo && !traced.includes(rootTo)) traced.push(rootTo);
    for (const kid of row.children || []) {
      const to = switchOf(kid);
      if (to && !traced.includes(to)) traced.push(to);
    }
    if (row.device && !traced.includes(row.device)) traced.push(row.device);
  }
  const start = clips[0]?.device || traced[0] || 'device';
  const names = [start, ...[...traced, ...clips.map((clip) => clip.device || '')].filter((name, k, all) => name && name !== start && all.indexOf(name) === k)];
  // Mixed trails may declare configurations that this run never bound. Only captured names
  // identify bindings; the synthetic 'device' above must not match an unused YAML declaration.
  const named = traced.length > 0 || clips.some((clip) => !!clip.device);
  const classifiers = declaredDeviceClassifiers(input.originalYaml || input.recordingYaml);
  const devices: TheaterDevice[] = names.map((name) => ({ name, classifier: named ? classifiers.get(name) : undefined, recordings: [], frames: [], activeMs: 0 }));
  const deviceOf = (name: string) => devices.find((device) => device.name === name)!;
  clips.forEach((clip, index) => {
    deviceOf(clip.device || start).recordings.push({ clip: index, startMs: rel(clip.startMs), endMs: rel(clip.endMs) });
  });
  for (const device of devices) device.recordings.sort((a, b) => a.startMs - b.startMs);
  // A sole named camera can be a companion-only capture, even when its declaration is missing.
  // The unnamed single-device path retains runtime identity regardless of unused declarations.
  if (!named) {
    devices[0].classifier = meta.deviceClassifier || undefined;
    devices[0].platform = meta.platform || undefined;
  }
  // A device without a platform can also be known by the tools that drove it:
  // a binding driven by browser or desktop-window tools is shown as a window, not as a phone.
  const surfaceOf = (tool?: string | null) => (/^web_/.test(tool || '') ? 'web' : /^playwright_desktop_/.test(tool || '') ? 'desktop' : undefined);
  for (const row of trace) {
    const device = row.device ? deviceOf(row.device) : undefined;
    const surface = surfaceOf(row.label) ?? (row.children || []).map((kid) => surfaceOf(kid.label)).find(Boolean);
    if (device && surface && !device.platform) device.platform = surface;
  }

  interface Draft {
    row: TraceStep;
    /** The same-label objective the agent retried a failed self-heal as; its result is the step's. */
    retry?: TraceStep;
    startMs: number;
    actions: TheaterAction[];
    calls: RecordedCall[];
    visited: string[];
    visits: Cut[];
    startDevice: string;
    healing: boolean;
  }
  const drafts: Draft[] = [];
  let open: Draft | undefined;
  let current = start;
  let clock = origin;
  let lastEnd = 0;
  const handoffUses: Array<{ variable: string; device: string; chapter: number; t: number }> = [];
  const produced = new Map<string, { chapter: number; device: string; t: number }>();
  const handoffs: TheaterHandoff[] = [];
  const visit = (device: string, t: number) => {
    if (!open) return;
    if (!open.visited.includes(device)) open.visited.push(device);
    if (open.visits.at(-1)?.device !== device) open.visits.push({ t, device });
  };

  // A device's poses come from its fold tool calls and the screen each step measured.
  const shapes = new Map<string, Array<{ t: number; w: number; h: number }>>();
  const folds = new Map<string, Array<{ t: number; fold: FoldState }>>();
  const sawShape = (device: TheaterDevice, t: number, w: number, h: number) => {
    if (w > 0 && h > 0) shapes.set(device.name, [...(shapes.get(device.name) || []), { t, w, h }]);
  };
  const sawFold = (device: TheaterDevice, t: number, step: { label?: string | null; args?: string | null; ok?: boolean }) => {
    const fold = foldOf(step);
    if (fold) folds.set(device.name, [...(folds.get(device.name) || []), { t, fold }]);
  };

  const addFrame = (device: TheaterDevice, file: string | null | undefined, taken: number) => {
    if (file && (input.hasShot?.(file) ?? true) && !device.frames.some((frame) => frame.file === file)) device.frames.push({ t: rel(taken), file });
  };
  const toMark = (mark: ActionMark, t: number): TheaterMark | undefined => {
    if (mark.kind === 'swipe' && mark.x1 != null && mark.y1 != null && mark.x2 != null && mark.y2 != null) {
      return { kind: 'swipe', t, x: mark.x1, y: mark.y1, x2: mark.x2, y2: mark.y2, dw: mark.dw, dh: mark.dh, ok: true };
    }
    // A not-visible check points at the screen's center, which says nothing about where it looked.
    if (mark.kind === 'assert' && mark.visible === false) return undefined;
    if (mark.x != null && mark.y != null) return { kind: mark.kind === 'assert' ? 'check' : 'tap', t, x: mark.x, y: mark.y, dw: mark.dw, dh: mark.dh, ok: mark.ok !== false, ...(mark.kind === 'assert' && mark.box ? { box: { ...mark.box } } : {}) };
    return undefined;
  };
  const sameMark = (a: ActionMark, b: ActionMark | null | undefined) => !!b && a.kind === b.kind && a.x === b.x && a.y === b.y && a.x1 === b.x1 && a.y1 === b.y1;
  // The row's overlay is a child's own only when the same driver cue drew it: two taps on one spot
  // match by geometry alone, and the cue instant is what tells them apart.
  const drawnByKid = (row: TraceStep, kid: TraceChild) => !!row.mark && sameMark(row.mark, kid.mark) && (row.markTs ?? row.ts) === (kid.markTs ?? kid.ts);
  // A value read on one device and used on another is a handoff; the trace carries the tokens.
  const recordHandoffs = (draft: Draft, source: Pick<TraceStep, 'label' | 'args' | 'variableRefs' | 'ok' | 'ms'>, t: number) => {
    const chapter = drafts.indexOf(draft);
    const args = isConditionalTool(source.label) ? '' : source.args || '';
    const refs = source.variableRefs || [];
    const variable = /^\s*variable\s*:\s*["']?([\w.-]+)/m.exec(args)?.[1];
    for (const name of new Set([...variableReferences(args), ...refs])) {
      handoffUses.push({ variable: name, device: current, chapter, t });
    }
    if (variable && source.ok !== false) produced.set(variable, { chapter, device: current, t: t + (source.ms || 0) });
    // A use is judged against the producer known at that moment, in trace order.
    while (handoffUses.length) {
      const use = handoffUses.shift()!;
      const from = produced.get(use.variable);
      if (!from || from.device === use.device) continue;
      if (handoffs.some((h) => h.variable === use.variable && h.to === use.device && h.fromChapter === from.chapter)) continue;
      handoffs.push({
        variable: use.variable,
        from: from.device,
        to: use.device,
        producedMs: from.t,
        consumedMs: use.t,
        fromChapter: from.chapter,
        toChapter: use.chapter,
      });
    }
  };
  // One script line, from a row or one of the dispatches folded under it.
  const addAction = (draft: Draft, source: TraceStep, ts: number, mark: ActionMark | null | undefined, markTs: number) => {
    const t = rel(ts);
    const { label, detail } = actionLabel(source);
    const action: TheaterAction = {
      t,
      durMs: Math.max(0, source.ms || 0),
      device: current,
      tool: source.label,
      label,
      ...(detail ? { detail } : {}),
      ok: source.ok !== false,
      ...(draft.healing ? { healed: true } : {}),
    };
    const drawn = mark ? toMark(mark, Math.max(t, rel(markTs))) : undefined;
    if (drawn) action.mark = drawn;
    if (/^web_navigate$/.test(source.label)) {
      const url = /^\s*url\s*:\s*["']?([^"'\n]+)/m.exec(source.args || '')?.[1];
      if (url) action.url = url;
    }
    draft.actions.push(action);
    draft.calls.at(-1)!.action = action;
    if (!draft.visited.includes(current)) draft.visited.push(current);
    recordHandoffs(draft, source, t);
  };
  const visibleTool = (source: TraceStep | TraceChild, allowLink = true) =>
    (allowLink && !!source.opensLink) || !PLUMBING.test(source.label || '') || !!source.mark || !!pictureOf(source);

  // Which chapter each row belongs to, for blaming a failed run's anchor row on its chapter.
  const chapterOf: Array<Draft | undefined> = [];
  // The last chapter that is not the Teardown: the run's end-of-run rows belong to it.
  let beforeTeardown: Draft | undefined;

  trace.forEach((row, at) => {
    // The device the row's own record ran on. A batch that handed over mid-way is stamped with its
    // LAST destination, so its own record (and anything captured before the first handover) ran on
    // the device active before it — or on the destination, when the row IS the handover.
    const kids = (row.children || []).filter((kid) => kid.ms != null);
    // Older payloads carry no per-dispatch timestamp, so those are spread inside the row's span.
    const instants = childInstants(row);
    const instantOf = new Map((row.children || []).map((kid, k) => [kid, instants[k]]));
    const handsOver = kids.some((kid) => switchOf(kid));
    const own = handsOver
      ? switchOf(row) || current
      : row.device || current;
    // Each executed dispatch's device, walking its handovers in order (a failed one never moved).
    let walking = own;
    const kidDevice = kids.map((kid) => (walking = switchOf(kid) || walking));
    current = own;
    const ts = row.ts ?? clock;
    clock = Math.max(clock, ts);
    const t = rel(ts);
    const device = deviceOf(current);
    // A frame the batch's row only inherited from a dispatch after a handover is that dispatch's.
    const picture = pictureOf(row);
    const frameFromKid = handsOver && !!picture && kids.some((kid) => pictureOf(kid) === picture);
    if (picture && !frameFromKid) addFrame(device, picture, row.shotEndTs ?? (row.ts != null ? row.ts + (row.ms || 0) : ts));
    // A mark the row only inherited from a dispatch on another device says nothing of this one's screen.
    const ownMark = row.mark && !kids.some((kid, k) => kidDevice[k] !== own && drawnByKid(row, kid)) ? row.mark : null;
    const seen = ownMark ? { w: ownMark.dw, h: ownMark.dh } : row.viewport ? { w: row.viewport.w, h: row.viewport.h } : null;
    if (seen && seen.w > 0 && seen.h > 0 && !device.screen) device.screen = seen;
    if (seen) sawShape(device, t, seen.w, seen.h);
    // The recording changes screens when the fold call returns, not when it starts.
    sawFold(device, rel(ts + (row.ms || 0)), row);
    lastEnd = Math.max(lastEnd, rel(row.shotEndTs ?? ts + (row.ms || 0)));
    // A folded tool batch keeps each later dispatch under the row; a null `ms` is a declared
    // dispatch that never ran, so it has no screen or moment of its own.
    kids.forEach((kid, k) => {
      const kidTs = instantOf.get(kid) ?? ts;
      const onDevice = deviceOf(kidDevice[k]);
      addFrame(onDevice, pictureOf(kid), kid.shotEndTs ?? (kid.ts != null ? kid.ts + (kid.ms || 0) : kidTs));
      if (kid.mark && kid.mark.dw > 0 && kid.mark.dh > 0 && !onDevice.screen) onDevice.screen = { w: kid.mark.dw, h: kid.mark.dh };
      if (kid.mark) sawShape(onDevice, rel(kidTs), kid.mark.dw, kid.mark.dh);
      sawFold(onDevice, rel(kidTs + (kid.ms || 0)), kid);
      lastEnd = Math.max(lastEnd, rel(kid.shotEndTs ?? kidTs + (kid.ms || 0)));
    });
    const settle = () => {
      current = kidDevice.at(-1) ?? current;
    };
    if (row.objective) {
      // A failed self-heal retried under the same objective is still that one authored step.
      const last = drafts.at(-1);
      const base = last?.row;
      if (last && base && base.selfHeal && !base.ok && !(last.retry && last.retry.ok) && !row.trailhead && !row.teardown && !row.setup && !base.trailhead && !base.teardown && !base.setup && base.label === row.label) {
        last.retry = row;
        last.healing = true;
        open = last;
        chapterOf[at] = last;
        settle();
        return;
      }
      if (open && !open.row.teardown) beforeTeardown = open;
      open = { row, startMs: t, actions: [], calls: [], visited: [current], visits: [{ t, device: current }], startDevice: current, healing: false };
      drafts.push(open);
      chapterOf[at] = open;
      settle();
      return;
    }
    // The run's error and failure snapshot are logged after teardown but belong to the trail.
    chapterOf[at] = row.endOfRun && open?.row.teardown ? beforeTeardown : open;
    if (!open || row.terminal || isLlmRow(row)) return settle();
    visit(current, t);
    if (row.selfHealSource) open.healing = true;
    open.calls.push({ tool: row.label, ts: row.ts, ms: row.ms || 0, topLevel: row.topLevel, branch: row.branch, nestedBranches: row.nestedBranches, args: row.args, ok: row.ok !== false, count: row.count && row.count > 1 ? row.count : undefined });
    const skippedDispatch = !row.opensLink && isDispatch(row, trace[at + 1]);
    // Skip the synthetic opensLink line only when a navigation wrapper (such as Android `openUrl`)
    // already represents that operation on the same device in this folded group.
    const linkWrapperDevices = new Set<string>();
    if (!skippedDispatch && LINK_WRAPPER.test(row.label || '')) linkWrapperDevices.add(own);
    kids.forEach((kid, k) => {
      if (LINK_WRAPPER.test(kid.label || '')) linkWrapperDevices.add(kidDevice[k]);
    });
    const visible = visibleTool(row, !linkWrapperDevices.has(own));
    if (visible && !skippedDispatch) {
      // The row's own overlay is its first dispatch's; a child drawn at the same cue owns it.
      const mark = kids.some((kid) => drawnByKid(row, kid)) ? null : row.mark;
      addAction(open, row, ts, mark, row.markTs ?? row.shotTs ?? ts);
    } else if (!skippedDispatch && row.variableRefs?.length) {
      recordHandoffs(open, row, rel(ts));
    }
    kids.forEach((kid, k) => {
      current = kidDevice[k];
      open!.calls.push({ tool: kid.label, ts: kid.ts ?? null, ms: kid.ms || 0, topLevel: kid.topLevel, branch: kid.branch ?? conditionalBranchVerdict(kid.result), nestedBranches: kid.nestedBranches ?? conditionalNestedBranchVerdicts(kid.result), args: kid.args, ok: kid.ok !== false, count: kid.count && kid.count > 1 ? kid.count : undefined });
      const kidTs = instantOf.get(kid) ?? ts;
      visit(current, rel(kidTs));
      if (!visibleTool(kid, !linkWrapperDevices.has(kidDevice[k]))) {
        if (kid.variableRefs?.length) {
          recordHandoffs(open!, { label: kid.label, args: kid.args ?? null, variableRefs: kid.variableRefs, ok: kid.ok !== false, ms: kid.ms || 0 }, rel(kidTs));
        }
        return;
      }
      const source = { ...row, label: kid.label, tool: kid.tool, note: kid.note ?? null, ms: kid.ms || 0, ok: kid.ok !== false, args: kid.args ?? null, variableRefs: kid.variableRefs, opensLink: kid.opensLink, topLevel: kid.topLevel, mark: kid.mark ?? null, screenshotFile: kid.screenshotFile ?? null, children: undefined } as TraceStep;
      addAction(open!, source, kidTs, kid.mark, kid.markTs ?? kidTs);
    });
    settle();
  });
  for (const device of devices) device.frames.sort((a, b) => a.t - b.t);
  for (const device of devices) {
    // A browser's or desktop window's viewport changing shape is a resize, not a turn. Judged as the
    // Theater draws it, so a browser known only by its classifier or name is left out too.
    if (frameKindFor(device) === 'browser') continue;
    const poses = posesOf(shapes.get(device.name) || [], folds.get(device.name) || []);
    if (poses.length) device.poses = poses;
  }

  // A tool exception or run-level error can fail the run before its objective logs a completion, so
  // the objective keeps ok=true. When no step failed itself, blame the chapter the trace's shared
  // failure anchor sits in (a session from before crashes stopped failing runs may have failed as
  // `app_crashed` with every step passed, so it names none). Failed
  // self-heal attempts are tolerated by their step, so they cannot stand in for the run's failure.
  const status = (meta.status || '').toLowerCase();
  const runFailed = status === 'failed' || status === 'error';
  const stepFailed = drafts.some((draft) => !draft.row.teardown && (draft.retry ?? draft.row).ok === false);
  const anchor = runFailed && !stepFailed && meta.failureCode !== 'app_crashed'
    ? failureAnchorIndex(trace.map((row) => (row.selfHealSource || (row.objective && row.selfHeal) ? { ...row, ok: true } : row)))
    : -1;
  const failedDraft = anchor >= 0 ? chapterOf[anchor] : undefined;

  const yamlText = input.originalYaml || input.recordingYaml || null;
  const yamlMap = yamlText ? locateYaml(yamlText) : null;
  const selection = trace.find((row) => row.recordingSelection)?.recordingSelection
    ?? { classifiers: meta.deviceClassifier?.split('-').filter(Boolean) || [] };
  const authored = yamlMap ? resolveAuthoredYaml(yamlMap.lines, selection) : null;
  let cursor = 0;
  let ordinal = 0;
  const chapters: TheaterChapter[] = drafts.map((draft, index) => {
    const row = draft.row;
    const kind: ChapterKind = row.setup ? 'setup' : row.trailhead ? 'trailhead' : row.teardown ? 'teardown' : 'step';
    const next = drafts[index + 1];
    const actionEnd = largest(draft.startMs, draft.actions.map((action) => action.t + action.durMs));
    const endMs = next ? Math.max(draft.startMs, next.startMs) : Math.max(actionEnd, lastEnd);
    const counts = new Map<string, number>();
    for (const action of draft.actions) counts.set(action.device, (counts.get(action.device) ?? 0) + 1);
    const lead = [...counts].reduce<[string, number] | undefined>((best, entry) => (!best || entry[1] > best[1] ? entry : best), undefined)?.[0]
      ?? draft.visits.at(-1)?.device ?? draft.startDevice;
    const touched = [...new Set([lead, ...draft.visited, ...draft.actions.map((action) => action.device)])];
    const final = draft.retry ?? row;
    const outcome: Outcome = final.ok === false || draft === failedDraft ? 'failed' : row.selfHeal || final.selfHeal ? 'healed' : 'passed';
    let chapterKind: ChapterKind = kind;
    let yaml: YamlSpan | undefined;
    if (yamlMap) {
      if (kind === 'trailhead') yaml = yamlMap.trailhead;
      else if (kind === 'step') {
        const wanted = normalized(row.label).slice(0, 100);
        let hit = yamlMap.items.findIndex((item, k) => k >= cursor && !!item.text && normalized(item.text).slice(0, 100) === wanted);
        if (hit < 0 && yamlMap.items.every((item) => !item.text) && yamlMap.items[ordinal]) hit = ordinal;
        if (hit >= 0) {
          cursor = hit + 1;
          yaml = yamlMap.items[hit].span;
          chapterKind = yamlMap.items[hit].kind;
        }
        ordinal++;
      }
      if (yaml) authored!.mapCalls(yaml, draft.calls);
    }
    return {
      index,
      kind: chapterKind,
      text: row.label,
      headline: headline(row.label),
      startMs: draft.startMs,
      endMs,
      device: lead,
      devices: touched,
      outcome,
      ...(row.selfHeal || final.selfHeal ? { selfHeal: true as const } : {}),
      ...(yaml ? { yaml } : {}),
      actions: draft.actions,
      ...(draft.visits.length > 1 ? { visits: draft.visits } : {}),
    };
  });
  for (const chapter of chapters) {
    const visits = chapter.visits ?? [{ t: chapter.startMs, device: chapter.device }];
    visits.forEach((visit, index) => {
      deviceOf(visit.device).activeMs += Math.max(0, Math.min(visits[index + 1]?.t ?? chapter.endMs, chapter.endMs) - visit.t);
    });
  }

  const ends = [
    rel(recordingFreeEnd(input) ?? origin),
    ...stageTimes.map(rel),
    ...chapters.map((chapter) => chapter.endMs),
    ...devices.flatMap((device) => [...device.recordings.map((recording) => recording.endMs), ...device.frames.map((frame) => frame.t)]),
  ];
  return {
    originMs: origin,
    endMs: largest(1, ends),
    title: meta.title || meta.trailId || 'Run',
    outcome: status === 'passed' || status === 'success' ? (meta.selfHeal ? 'healed' : 'passed') : runFailed ? 'failed' : 'unknown',
    devices,
    chapters,
    handoffs,
    ...(yamlText ? { yaml: { text: yamlText, source: input.originalYaml ? ('original' as const) : ('recording' as const), ...(authored?.unplayed.length ? { unplayed: authored.unplayed } : {}) } } : {}),
  };
}

// ---- Formatting ---------------------------------------------------------------------------------

export function clock(ms: number): string {
  const seconds = Math.max(0, Math.floor(ms / 1000));
  return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
}

/** "4s", "11s", "1:02". */
export function span(ms: number): string {
  return ms >= 60_000 ? clock(ms) : `${Math.round(ms / 1000)}s`;
}

export function deviceTitle(name: string): string {
  return name.slice(0, 1).toUpperCase() + name.slice(1);
}

/** Text with each `{{variable}}` split out; values are never resolved, so secrets stay out. */
export function labelParts(text: string): Array<string | { variable: string }> {
  const parts: Array<string | { variable: string }> = [];
  let last = 0;
  for (const match of text.matchAll(/\{\{\s*(\w+)\s*\}\}/g)) {
    if (match.index > last) parts.push(text.slice(last, match.index));
    parts.push({ variable: match[1] });
    last = match.index + match[0].length;
  }
  if (last < text.length) parts.push(text.slice(last));
  return parts;
}

// ---- Reads over a story ---------------------------------------------------------------------------

/** The trailhead is step 0; the device setup before it and a teardown are not steps of the trail. */
const counted = (chapter: TheaterChapter) => chapter.kind !== 'setup' && chapter.kind !== 'trailhead' && chapter.kind !== 'teardown';

export const stepNumber = (chapters: TheaterChapter[], index: number): string => {
  const chapter = chapters[index];
  if (chapter?.kind === 'trailhead') return '0';
  if (chapter?.kind === 'teardown' || chapter?.kind === 'setup') return '';
  return String(chapters.slice(0, index + 1).filter(counted).length);
};

export const stepCount = (chapters: TheaterChapter[]): number => chapters.filter(counted).length;

export function chapterIndexAt(chapters: TheaterChapter[], t: number): number {
  let hit = 0;
  for (let index = 0; index < chapters.length; index++) {
    if (chapters[index].startMs <= t) hit = index;
    else break;
  }
  return hit;
}

/** Where a step jump parks: the end of its last action, when its screenshot is taken, so the
 * screen has settled. A step's start can still be mid-transition. */
export function settledMs(chapter: TheaterChapter): number {
  const last = chapter.actions.at(-1);
  return last ? Math.max(chapter.startMs, Math.min(last.t + last.durMs, chapter.endMs - 1)) : chapter.visits?.at(-1)?.t ?? chapter.startMs;
}

/** The step a jump from `t` lands on: the next one, or back to the one played well past its
 * settled moment, else the one before. */
export function chapterStep(chapters: TheaterChapter[], t: number, direction: -1 | 1): number {
  const index = chapterIndexAt(chapters, t);
  const current = chapters[index];
  if (direction > 0) return Math.min(chapters.length - 1, index + 1);
  return current && t - settledMs(current) > 1500 ? index : Math.max(0, index - 1);
}

/** The action most recently started at `t`, or undefined before the first. */
export function actionAt(chapter: TheaterChapter, t: number): TheaterAction | undefined {
  let hit: TheaterAction | undefined;
  for (const action of chapter.actions) if (action.t <= t) hit = action;
  return hit;
}

/** A mark stays on screen this long past its action, so a quick one still reads. */
export const MARK_HOLD_MS = 1000;

/** Each device's actions by start, for `markAt`. */
export function deviceActions(story: TheaterStory): Map<string, TheaterAction[]> {
  const byDevice = new Map<string, TheaterAction[]>();
  for (const action of story.chapters.flatMap((chapter) => chapter.actions).sort((a, b) => a.t - b.t)) {
    if (!byDevice.has(action.device)) byDevice.set(action.device, []);
    byDevice.get(action.device)!.push(action);
  }
  return byDevice;
}

/** The action whose mark a device's screen shows at `t`: its latest action's, from the moment it
 * happened until a beat after the action ends. */
export function markAt(actions: TheaterAction[], t: number): TheaterAction | undefined {
  let last: TheaterAction | undefined;
  for (const action of actions) {
    if (action.t > t) break;
    last = action;
  }
  const mark = last?.mark;
  return last && mark && mark.t <= t && t < Math.max(mark.t, last.t + last.durMs) + MARK_HOLD_MS ? last : undefined;
}

/** Consecutive runs of one label collapse into a line, so five identical waits read as one line
 * counted five times. */
export interface ScriptLine {
  label: string;
  detail?: string;
  t: number;
  /** Where the line seeks: its first mark, so the stage shows it, else its start. */
  at: number;
  endMs: number;
  count: number;
  ok: boolean;
  actions: TheaterAction[];
}

export function scriptLines(chapter: TheaterChapter): ScriptLine[] {
  const lines: ScriptLine[] = [];
  for (const action of chapter.actions) {
    const last = lines.at(-1);
    const end = action.t + action.durMs;
    if (last && last.label === action.label) {
      last.count++;
      last.endMs = Math.max(last.endMs, end);
      last.ok &&= action.ok;
      last.actions.push(action);
    } else {
      lines.push({ label: action.label, ...(action.detail ? { detail: action.detail } : {}), t: action.t, at: action.mark?.t ?? action.t, endMs: end, count: 1, ok: action.ok, actions: [action] });
    }
  }
  return lines;
}

/** A run of consecutive chapters led by one device. */
export interface Scene {
  device: string;
  chapters: number[];
  startMs: number;
  endMs: number;
}

export function scenes(chapters: TheaterChapter[]): Scene[] {
  const out: Scene[] = [];
  for (const chapter of chapters) {
    const last = out.at(-1);
    if (last && last.device === chapter.device) {
      last.chapters.push(chapter.index);
      last.endMs = chapter.endMs;
    } else {
      out.push({ device: chapter.device, chapters: [chapter.index], startMs: chapter.startMs, endMs: chapter.endMs });
    }
  }
  return out;
}

export interface Act {
  title: string;
  chapters: number[];
}

/** The device setup's chapters, the trailhead's, then the trail's. A run with none of the first two
 * is one trail. */
export function acts(story: TheaterStory): Act[] {
  const setup = story.chapters.filter((chapter) => chapter.kind === 'setup').map((chapter) => chapter.index);
  const trailhead = story.chapters.filter((chapter) => chapter.kind === 'trailhead').map((chapter) => chapter.index);
  const trail = story.chapters.filter((chapter) => chapter.kind !== 'trailhead' && chapter.kind !== 'setup').map((chapter) => chapter.index);
  return [
    { title: 'Device setup', chapters: setup },
    { title: 'Trailhead', chapters: trailhead },
    { title: 'Trail', chapters: trail },
  ].filter((act) => act.chapters.length > 0);
}

/** No cut sooner than this after the last one, so a blink of a chapter on another device doesn't
 * flash the program. */
export const MIN_SHOT_MS = 1200;

export interface Cut {
  t: number;
  device: string;
}

/** Chapter leads hold at least MIN_SHOT_MS. Actual binding changes take effect at their recorded
 * instant instead: a short visit still owns its interval, including a final switch-only step. */
export function cameraCuts(chapters: TheaterChapter[]): Cut[] {
  const cuts: Cut[] = [];
  for (const chapter of chapters) {
    if (chapter.visits) {
      // A scheduled chapter cut must not overtake a later observed binding change.
      while (cuts.length && cuts.at(-1)!.t >= chapter.startMs) cuts.pop();
      for (const visit of chapter.visits) {
        if (cuts.at(-1)?.device !== visit.device) cuts.push({ ...visit });
      }
      continue;
    }
    const last = cuts.at(-1);
    if (last?.device === chapter.device) continue;
    const t = last ? Math.max(chapter.startMs, last.t + MIN_SHOT_MS) : 0;
    if (last && t >= chapter.endMs && chapter !== chapters.at(-1)) continue;
    cuts.push({ t, device: chapter.device });
  }
  return cuts;
}

export function cutAt(cuts: Cut[], t: number): string | undefined {
  let device = cuts[0]?.device;
  for (const cut of cuts) {
    if (cut.t <= t) device = cut.device;
    else break;
  }
  return device;
}

export interface Inset {
  device: string;
  reason: 'handoff' | 'meanwhile';
  variable?: string;
  /** The handoff's sender, which its arrows run from. */
  from?: string;
}

const HANDOFF_LEAD_MS = 3000;
const HANDOFF_HOLD_MS = 3000;
/** A handoff whose value waits longer than this between devices is shown only as its use comes
 * up, not across everything in between. */
const HANDOFF_LONG_MS = 15_000;
const HANDOFF_UPCOMING_MS = 5000;
const WAIT_MS = 2000;
const RESPONSE_MS = 5000;

/** The other device worth watching beside the program: the other end of a handoff it is part of,
 * around the moment it happens, else, while it waits, the device whose chapter it is waiting on. */
export function insetAt(story: TheaterStory, t: number, onAir: string): Inset | undefined {
  if (story.devices.length < 2) return undefined;
  for (const handoff of story.handoffs) {
    const from = handoff.consumedMs - handoff.producedMs > HANDOFF_LONG_MS
      ? handoff.consumedMs - HANDOFF_UPCOMING_MS
      : handoff.producedMs - HANDOFF_LEAD_MS;
    if (t < from || t > handoff.consumedMs + HANDOFF_HOLD_MS) continue;
    // Its arrows join the program, so a third device on air must not stand in for an end.
    if (onAir !== handoff.from && onAir !== handoff.to) continue;
    const device = onAir === handoff.from ? handoff.to : handoff.from;
    return { device, reason: 'handoff', variable: handoff.variable, from: handoff.from };
  }
  const index = chapterIndexAt(story.chapters, t);
  const chapter = story.chapters[index];
  const before = story.chapters[index - 1];
  const waiting = chapter?.actions.find((action) => action.device === onAir && action.durMs >= WAIT_MS && action.t <= t && t < action.t + action.durMs);
  if (waiting && before && before.device !== onAir && waiting.t - before.endMs <= RESPONSE_MS) {
    return { device: before.device, reason: 'meanwhile' };
  }
  return undefined;
}

/** The address a browser device last navigated to, from its navigate actions. */
export function browserHost(story: TheaterStory, device: string, t: number): string | undefined {
  let url: string | undefined;
  for (const chapter of story.chapters) {
    for (const action of chapter.actions) {
      if (action.device === device && action.tool === 'web_navigate' && action.t <= t && action.url) url = action.url.replace(/^https?:\/\//, '');
    }
  }
  return url && `https://${url}`;
}

const FOLDS: Record<string, FoldState> = { closed: 'closed', open: 'open', tabletop: 'tabletop' };

/** The fold a `mobile_setFold` call that ran put the phone in. */
export function foldOf(step: { label?: string | null; args?: string | null; ok?: boolean }): FoldState | undefined {
  if (step.label !== 'mobile_setFold' || step.ok === false) return undefined;
  return FOLDS[/^\s*state\s*:\s*["']?(\w+)/m.exec(step.args || '')?.[1]?.toLowerCase() || ''];
}

const sameShape = (a: { w: number; h: number }, b: { w: number; h: number }) => Math.abs(a.w - b.w) <= 2 && Math.abs(a.h - b.h) <= 2;

/**
 * A device's poses, from the screen sizes its steps measured and the folds its tool calls made. A
 * device the run never folded has one pose per orientation it was turned to, and none when it never
 * turned. A fold takes the shape the next step measured before the
 * following fold, since the lit screen changes with it; a turn of the same screen changes only the
 * shape. How the phone starts is read from its first screen: the cover screen a later close showed
 * means shut, the inner screen a later open showed means open, and a first screen that is not the
 * cover a later close showed, with no open screen to match, means open. With nothing to match it
 * started shut, as every session starts a foldable, an iPhone Duo or an Android emulator, on its
 * cover.
 */
export function posesOf(shapes: Array<{ t: number; w: number; h: number }>, folds: Array<{ t: number; fold: FoldState }>): TheaterPose[] {
  if (!shapes.length) return [];
  const sorted = [...shapes].sort((a, b) => a.t - b.t);
  if (!folds.length) return turnsOf(sorted);
  const order = [...folds].sort((a, b) => a.t - b.t);
  const firstAfter = (t: number, until: number) => sorted.find((shape) => shape.t >= t && shape.t < until);
  const poses: TheaterPose[] = [];
  const push = (t: number, shape: { w: number; h: number }, fold: FoldState) => {
    const last = poses.at(-1);
    if (last && last.fold === fold && sameShape(last.screen, shape)) return;
    poses.push({ t, screen: { w: shape.w, h: shape.h }, fold });
  };
  const after = order.map((event, k) => ({ fold: event.fold, shape: firstAfter(event.t, order[k + 1]?.t ?? Infinity) }));
  const either = (a: { w: number; h: number }, b: { w: number; h: number }) => sameShape(a, b) || sameShape(a, { w: b.h, h: b.w });
  const measured = firstAfter(-Infinity, order[0].t);
  const closedShapes = after.filter((seen) => seen.fold === 'closed' && seen.shape).map((seen) => seen.shape!);
  const openShapes = after.filter((seen) => seen.fold !== 'closed' && seen.shape).map((seen) => seen.shape!);
  const cover = !!measured && closedShapes.some((shape) => either(measured, shape));
  const inner = !!measured && openShapes.some((shape) => either(measured, shape));
  // A measured start that is not the cover a close showed was the inner screen, closed from.
  const notCover = !!measured && !cover && !openShapes.length && closedShapes.length > 0;
  let fold: FoldState = (inner && !cover) || notCover ? 'open' : 'closed';
  const shut = fold === 'closed';
  const opening = measured ?? after.find((seen) => seen.shape && (seen.fold === 'closed') === shut)?.shape ?? sorted[0];
  push(0, opening, fold);
  let k = 0;
  for (const shape of sorted) {
    while (k < order.length && order[k].t <= shape.t) {
      const next = order[k + 1]?.t ?? Infinity;
      fold = order[k].fold;
      push(order[k].t, firstAfter(order[k].t, next) ?? poses.at(-1)!.screen, fold);
      k++;
    }
    push(shape.t, shape, fold);
  }
  for (; k < order.length; k++) push(order[k].t, poses.at(-1)!.screen, order[k].fold);
  return poses;
}

/**
 * The cover a foldable's shut poses showed, to judge which way its hinge runs on the open `screen`:
 * none when every shut pose has the open screen's own shape, as when a phone first measured open is
 * drawn shut before it, so the hinge is judged from the open screen alone.
 */
export function coverFor(poses: TheaterPose[] | undefined, screen: { w: number; h: number }): { w: number; h: number } | undefined {
  const turned = { w: screen.h, h: screen.w };
  return poses?.find((pose) => pose.fold === 'closed' && !sameShape(pose.screen, screen) && !sameShape(pose.screen, turned))?.screen;
}

/** The poses of a device that only turned: one each time a step measured its screen the other way up. */
function turnsOf(sorted: Array<{ t: number; w: number; h: number }>): TheaterPose[] {
  const wide = (shape: { w: number; h: number }) => shape.w > shape.h;
  const poses: TheaterPose[] = [{ t: 0, screen: { w: sorted[0].w, h: sorted[0].h } }];
  for (const shape of sorted) {
    if (wide(shape) !== wide(poses.at(-1)!.screen)) poses.push({ t: shape.t, screen: { w: shape.w, h: shape.h } });
  }
  return poses.length > 1 ? poses : [];
}

/** A device's pose at story time `t`: the last one taken by then, else its first. */
export function poseAt(device: TheaterDevice, t: number): TheaterPose | undefined {
  const poses = device.poses;
  if (!poses?.length) return undefined;
  let hit = poses[0];
  for (const pose of poses) {
    if (pose.t <= t) hit = pose;
    else break;
  }
  return hit;
}

/**
 * The pose a foldable is in while its recording shows a screen of `shown`'s shape: the last pose of
 * that shape taken by `t`, else the first one after it. A fold call returns before the recording
 * catches up, so the screen the picture shows says which side of a fold it is on better than the
 * clock does; a shape no pose has says nothing.
 */
export function poseShowing(device: TheaterDevice, t: number, shown: { w: number; h: number }): TheaterPose | undefined {
  let before: TheaterPose | undefined;
  let after: TheaterPose | undefined;
  for (const pose of device.poses || []) {
    if (!sameShape(pose.screen, shown)) continue;
    if (pose.t <= t) before = pose;
    else if (!after) after = pose;
  }
  return before ?? after;
}

/** The recording a device shows at story time `t`: the last one started by then, or its first
 * before any has. A device rebound mid-run has one per binding. */
export function recordingAt(device: TheaterDevice, t: number): TheaterRecording | undefined {
  return device.recordings.filter((recording) => recording.startMs <= t).at(-1) ?? device.recordings[0];
}

/** The screenshot a device shows at `t`: the latest taken by then, else its first. */
export function frameAt(device: TheaterDevice, t: number): TheaterFrame | undefined {
  let hit: TheaterFrame | undefined;
  for (const frame of device.frames) {
    if (frame.t <= t) hit = frame;
    else break;
  }
  return hit ?? device.frames[0];
}

/** True when `t` is past the recording's end and a screenshot taken after it, by `t`, is up: a feed
 * that died early is followed by the screenshots that show what happened next, each in its turn. */
export function screenshotOutlasts(recording: TheaterRecording | undefined, frame: TheaterFrame | undefined, t: number): boolean {
  return !!recording && !!frame && t > recording.endMs && frame.t > recording.endMs && frame.t <= t;
}

// ---- The trail's YAML as a script ---------------------------------------------------------------

export type YamlLineState = 'now' | 'done' | 'next' | 'rest';

/** The current action's authored location; an unmatched action must not borrow a previous cue. */
export function yamlCue(chapter: TheaterChapter | undefined, t: number): TheaterAction | undefined {
  let hit: TheaterAction | undefined;
  for (const action of chapter?.actions ?? []) if (action.t <= t) hit = action;
  return hit?.yaml ? hit : undefined;
}

const within = (range: YamlSpan | undefined, line: number) => !!range && line >= range.from && line <= range.to;

/** Lines through the furthest one any started action reached, in the chapter. */
export function yamlReached(chapter: TheaterChapter | undefined, cue: TheaterAction | undefined): number {
  if (!chapter?.yaml || !cue) return 0;
  let reached = 0;
  for (const action of chapter.actions) if (action.yaml && action.t <= cue.t) reached = Math.max(reached, action.yaml.to);
  return reached;
}

export function yamlLineState(line: number, chapter: YamlSpan | undefined, cue: YamlSpan | undefined, reached: number, unplayed: YamlSpan[] = []): YamlLineState {
  if (unplayed.some((span) => within(span, line))) return 'rest';
  if (within(cue, line)) return 'now';
  if (!within(chapter, line)) return 'rest';
  return line <= reached ? 'done' : 'next';
}

/** Where clicking a line seeks: the first action written on it, else the start of the chapter it
 * belongs to. */
export function yamlSeekTimes(story: TheaterStory): Map<number, number> {
  const times = new Map<number, number>();
  const actions = story.chapters.flatMap((chapter) => chapter.actions).filter((action) => action.yaml).sort((a, b) => a.t - b.t);
  for (const action of actions) {
    for (let line = action.yaml!.from; line <= action.yaml!.to; line++) if (!times.has(line)) times.set(line, action.t);
  }
  for (const chapter of story.chapters) {
    if (!chapter.yaml) continue;
    for (let line = chapter.yaml.from; line <= chapter.yaml.to; line++) if (!times.has(line)) times.set(line, chapter.startMs);
  }
  for (const span of story.yaml?.unplayed || []) for (let line = span.from; line <= span.to; line++) times.delete(line);
  return times;
}

export interface YamlSegment {
  text: string;
  type?: 'key' | 'string' | 'number' | 'keyword' | 'comment' | 'punct';
  /** A `{{variable}}` or `${variable}`, or the name a `variable:` key holds. */
  variable?: boolean;
}

/** One YAML line's runs for highlighting: keys, quoted and plain scalars, numbers, comments,
 * with variable references split out of them. Deliberately line-local: a block scalar's body
 * reads as plain text. */
export function yamlSegments(line: string): YamlSegment[] {
  const out: YamlSegment[] = [];
  const push = (text: string, type?: YamlSegment['type']) => { if (text) out.push({ text, ...(type ? { type } : {}) }); };
  const scalar = (text: string, forceVariable: boolean) => {
    if (!text) return;
    const trimmed = text.trim();
    const lead = text.slice(0, text.length - text.trimStart().length);
    push(lead);
    const body = trimmed;
    const type: YamlSegment['type'] = /^["']/.test(body) ? 'string' : /^(true|false|null|~)$/.test(body) ? 'keyword' : /^-?\d+(\.\d+)?$/.test(body) ? 'number' : undefined;
    if (forceVariable && /^[\w.-]+$/.test(body)) {
      out.push({ text: body, ...(type ? { type } : {}), variable: true });
    } else {
      let last = 0;
      for (const match of body.matchAll(/\{\{\s*[\w.-]+\s*\}\}|\$\{[\w.-]+\}/g)) {
        if (match.index > last) push(body.slice(last, match.index), type);
        out.push({ text: match[0], ...(type ? { type } : {}), variable: true });
        last = match.index + match[0].length;
      }
      if (last < body.length) push(body.slice(last), type);
    }
    push(text.slice(lead.length + body.length));
  };
  const comment = /(^|\s)#.*$/.exec(line);
  const code = comment ? line.slice(0, comment.index + comment[1].length) : line;
  const key = /^(\s*(?:-\s+)*)([A-Za-z_][\w.-]*)(\s*:)(\s|$)/.exec(code);
  if (key) {
    push(key[1]);
    push(key[2], 'key');
    push(key[3], 'punct');
    scalar(code.slice(key[0].length - key[4].length), key[2] === 'variable');
  } else {
    const dash = /^(\s*(?:-\s+)+)(.*)$/.exec(code);
    if (dash) {
      push(dash[1]);
      scalar(dash[2], false);
    } else {
      scalar(code, false);
    }
  }
  if (comment) push(line.slice(code.length), 'comment');
  return out;
}

// ---- The clock ----------------------------------------------------------------------------------

export const SPEEDS = [0.5, 1, 2, 4] as const;
export const LAPSE_RATE = 8;
/** Real time stays this long after a moment before the clock speeds up... */
const LAPSE_SETTLE_MS = 1000;
/** ...and resumes this long before the next one. */
const LAPSE_LOOK_MS = 1500;
const LAPSE_MIN_MS = 1000;

/** Story time where nothing starts or ends: no chapter boundary, no device visit, no action
 * starting or finishing. A device waiting on a spinner is such a stretch, and so are the minutes a
 * device boots before its first chapter. */
export function lapseWindows(story: TheaterStory): Array<[number, number]> {
  const moments = [0, story.endMs];
  for (const chapter of story.chapters) {
    moments.push(chapter.startMs, chapter.endMs);
    for (const visit of chapter.visits || []) moments.push(visit.t);
    for (const action of chapter.actions) moments.push(action.t, action.t + action.durMs);
  }
  moments.sort((a, b) => a - b);
  const windows: Array<[number, number]> = [];
  for (let index = 1; index < moments.length; index++) {
    const from = moments[index - 1] + LAPSE_SETTLE_MS;
    const to = moments[index] - LAPSE_LOOK_MS;
    if (to - from >= LAPSE_MIN_MS) windows.push([from, to]);
  }
  return windows;
}

/** End of the window `t` is in; windows are half-open so a clock held at an end leaves it. */
export function lapseEnd(windows: Array<[number, number]>, t: number): number | undefined {
  let low = 0;
  let high = windows.length - 1;
  while (low <= high) {
    const mid = (low + high) >> 1;
    if (t < windows[mid][0]) high = mid - 1;
    else if (t >= windows[mid][1]) low = mid + 1;
    else return windows[mid][1];
  }
  return undefined;
}

/** Eases the playback rate toward its target: quick to speed up, quicker to slow down, so the
 * clock lands on the next moment at real speed. */
export function easeRate(rate: number, target: number, dtSeconds: number): number {
  const tau = target > rate ? 0.22 : 0.1;
  const next = rate + (target - rate) * (1 - Math.exp(-dtSeconds / tau));
  return Math.abs(next - target) < 0.02 ? target : next;
}

/** One frame of the clock, by the real time it took however late: recordings playing along keep
 * their own clocks through a delayed frame, so a clock that fell behind them would seek them back. */
export function advance(t: number, rate: number, target: number, elapsedSeconds: number): { t: number; rate: number } {
  const next = easeRate(rate, target, elapsedSeconds);
  return { t: t + elapsedSeconds * 1000 * next, rate: next };
}

/** One frame of the story clock. A time-lapse stops at its window's end, so a late frame can't
 * carry the lapse rate past the moment that follows it. */
export function stepClock(
  t: number, rate: number, speed: number, lapse: boolean, windows: Array<[number, number]>, elapsedSeconds: number,
): { t: number; rate: number } {
  const end = lapse ? lapseEnd(windows, t) : undefined;
  const next = advance(t, rate, end === undefined ? speed : Math.max(LAPSE_RATE, speed), elapsedSeconds);
  return end === undefined ? next : { t: Math.min(next.t, end), rate: next.rate };
}

const LAPSE_THRESHOLD = 1.8;

/** A time-lapse is running once the clock outruns the chosen speed well past what recordings
 * play smoothly at; they then hold still and step. */
export const isLapsing = (rate: number, speed: number): boolean => rate > Math.max(speed * 1.5, LAPSE_THRESHOLD);

/** Drift past which a playing recording is seeked back onto the clock. */
const DRIFT_S = 0.25;
/** While time-lapsing, a held frame steps once the clock is this far ahead. */
const LAPSE_STEP_S = 1.5;

export interface VideoState {
  currentTime: number;
  duration: number;
  paused: boolean;
  seeking: boolean;
}

export interface VideoCommand {
  seek?: number;
  play: boolean;
  rate?: number;
}

/** What one recording should do for the clock at `target` seconds into it, running at `rate`
 * with `speed` chosen. `reseek` seeks whatever the drift, since a loop shorter than the drift
 * tolerance would otherwise never pull back. */
export function syncVideo(video: VideoState, target: number, playing: boolean, rate: number, speed: number, reseek = false): VideoCommand {
  const end = Number.isFinite(video.duration) ? Math.max(0, video.duration - 0.05) : Infinity;
  const time = Math.max(0, Math.min(target, end));
  const live = playing && !isLapsing(rate, speed) && target >= 0 && target < end;
  const tolerance = live ? DRIFT_S : playing ? LAPSE_STEP_S : 0.03;
  const seek = !video.seeking && (reseek || Math.abs(video.currentTime - time) > tolerance) ? time : undefined;
  return { ...(seek !== undefined ? { seek } : {}), play: live, ...(live ? { rate } : {}) };
}

/** One frame of a hovered step's preview, which plays its stretch on a loop. */
export function loopClock(
  t: number, rate: number, speed: number, lapse: boolean, windows: Array<[number, number]>, loop: [number, number], elapsedSeconds: number,
): { t: number; rate: number; wrapped?: true } {
  const next = stepClock(t, rate, speed, lapse, windows, elapsedSeconds);
  return next.t >= loop[1] ? { t: loop[0], rate: speed, wrapped: true } : next;
}

/** The story time a loop frame passed over, from `before` up to but not including the returned
 * end. Half-open, so the loop's first moment counts and its end, which starts the next step, doesn't. */
export function loopSpan(before: number, next: { t: number; wrapped?: true }, loop: [number, number]): [number, number] {
  return [before, next.wrapped ? loop[1] : next.t];
}

// ---- Stage geometry -----------------------------------------------------------------------------

/** Frames render at this width and scale into place, so a camera move is one transform. */
export const BASE = 1000;
/** Room each side of a handoff's box for its arrows. */
export const HANDOFF_GAP = 32;

export interface Box {
  x: number;
  y: number;
  w: number;
  h: number;
}

export function fit(box: Box, ratio: number, pad = 0): { x: number; y: number; s: number } {
  const width = Math.max(1, Math.min(box.w - pad * 2, (box.h - pad * 2) / ratio));
  return { x: box.x + (box.w - width) / 2, y: box.y + (box.h - width * ratio) / 2, s: width / BASE };
}

/**
 * Where the on-air screen goes while the inset sits in the zone's bottom-right corner: the strip
 * above it or the strip beside it, whichever shows the screen bigger. A portrait phone fills the
 * strip beside; a landscape screen would be squeezed there and takes the strip above.
 */
export function besideInset(zone: Box, inset: { x: number; y: number }, ratio: number, gap: number): Box {
  const above: Box = { ...zone, h: Math.min(zone.h, inset.y - gap - zone.y) };
  const beside: Box = { ...zone, w: Math.min(zone.w, inset.x - gap - zone.x) };
  return fit(beside, ratio).s > fit(above, ratio).s ? beside : above;
}

const clamp = (value: number, low: number, high: number) => Math.max(low, Math.min(high, value));
const frameBox = (spot: { x: number; y: number; s: number }, ratio: number): Box => ({ x: spot.x, y: spot.y, w: BASE * spot.s, h: BASE * spot.s * ratio });
const point = (x: number, y: number) => `${+x.toFixed(1)} ${+y.toFixed(1)}`;

/** Clear space between an arrow's ends and the boxes it joins. */
const LINK_GAP = 6;
/** Each arm of an arrow's head runs this far back and out, so the tip is square. */
const HEAD = 7;

/** A connector from `from` to `to` that leaves and arrives square to the axis it runs along,
 * stopping short of both and ending in an open chevron. */
function curve(from: { x: number; y: number }, to: { x: number; y: number }, axis: 'x' | 'y'): string {
  const along = (p: { x: number; y: number }, by: number) => (axis === 'x' ? { x: p.x + by, y: p.y } : { x: p.x, y: p.y + by });
  const side = (p: { x: number; y: number }, by: number) => (axis === 'x' ? { x: p.x, y: p.y + by } : { x: p.x + by, y: p.y });
  const dir = Math.sign(axis === 'x' ? to.x - from.x : to.y - from.y) || 1;
  const a = along(from, dir * LINK_GAP);
  const b = along(to, -dir * LINK_GAP);
  const half = ((axis === 'x' ? b.x - a.x : b.y - a.y)) / 2;
  const back = along(b, -dir * HEAD);
  const [left, right] = [side(back, -HEAD), side(back, HEAD)];
  const [c1, c2] = [along(a, half), along(b, -half)];
  return `M${point(a.x, a.y)}C${point(c1.x, c1.y)} ${point(c2.x, c2.y)} ${point(b.x, b.y)}M${point(left.x, left.y)}L${point(b.x, b.y)}L${point(right.x, right.y)}`;
}

/** Sets a handoff's box between the program and the far device's camera, on the side the
 * cameras sit (beside the program, or under it on a narrow panel), and runs one arrow out of the
 * sender into the box and one out of the box into the receiver. `sending` says the camera's
 * device is the sender. */
export function handoffLayout(
  zone: Box,
  size: { w: number; h: number },
  cam: Box,
  ratios: { program: number; cam: number },
  sending: boolean,
): { program: Box; node: Box; links: [string, string] } {
  const below = cam.y >= zone.y + zone.h;
  const camFrame = frameBox(fit(cam, ratios.cam, 6), ratios.cam);
  const camMid = below ? camFrame.x + camFrame.w / 2 : camFrame.y + camFrame.h / 2;
  const program = below ? { ...zone, h: zone.h - size.h - HANDOFF_GAP * 2 } : { ...zone, w: zone.w - size.w - HANDOFF_GAP * 2 };
  const frame = frameBox(fit(program, ratios.program), ratios.program);
  // Centered in the gap the program frame leaves before the camera.
  const node = below
    ? { x: clamp(camMid - size.w / 2, zone.x, zone.x + zone.w - size.w), y: Math.max(frame.y + frame.h + HANDOFF_GAP, (frame.y + frame.h + camFrame.y - size.h) / 2), ...size }
    : { x: Math.max(frame.x + frame.w + HANDOFF_GAP, (frame.x + frame.w + camFrame.x - size.w) / 2), y: clamp(camMid - size.h / 2, zone.y, zone.y + zone.h - size.h), ...size };
  // Arrows meet a frame within its middle half, clear of rounded corners and stands.
  const across = (box: Box, at: number) =>
    below ? clamp(at, box.x + box.w / 4, box.x + box.w * 3 / 4) : clamp(at, box.y + box.h / 4, box.y + box.h * 3 / 4);
  const mid = below ? node.x + node.w / 2 : node.y + node.h / 2;
  const programEnd = below ? { x: across(frame, mid), y: frame.y + frame.h } : { x: frame.x + frame.w, y: across(frame, mid) };
  const camEnd = below ? { x: across(camFrame, mid), y: camFrame.y } : { x: camFrame.x, y: across(camFrame, mid) };
  const nodeIn = below ? { x: mid, y: node.y } : { x: node.x, y: mid };
  const nodeOut = below ? { x: mid, y: node.y + node.h } : { x: node.x + node.w, y: mid };
  const axis = below ? 'y' : 'x';
  return {
    program,
    node,
    links: sending
      ? [curve(camEnd, nodeOut, axis), curve(nodeIn, programEnd, axis)]
      : [curve(programEnd, nodeIn, axis), curve(nodeOut, camEnd, axis)],
  };
}

// ---- The director's state -------------------------------------------------------------------------

export interface Snapshot {
  /** The playhead's chapter and action, which the script follows. */
  chapter: number;
  action?: TheaterAction;
  /** What the stage shows: the playhead's moment, or the script line under the pointer. */
  shown: number;
  shownAction?: TheaterAction;
  previewing: boolean;
  /** The latest action with a YAML span. */
  cue?: TheaterAction;
  onAir: string;
  inset?: Inset;
  playing: boolean;
  lapsing: boolean;
}

export function sameSnapshot(a: Snapshot, b: Snapshot): boolean {
  return a.chapter === b.chapter && a.action === b.action && a.shown === b.shown && a.shownAction === b.shownAction
    && a.previewing === b.previewing && a.cue === b.cue && a.onAir === b.onAir && a.playing === b.playing
    && a.lapsing === b.lapsing && a.inset?.device === b.inset?.device && a.inset?.reason === b.inset?.reason
    && a.inset?.variable === b.inset?.variable && a.inset?.from === b.inset?.from;
}

/** The director's state at clock time `t`. A `preview` time takes over the stage, the way a cut to
 * that moment would while paused, and leaves the playhead's chapter and action for the script. */
export function snapshotAt(
  story: TheaterStory,
  cuts: Cut[],
  clockState: { t: number; playing: boolean; rate: number },
  settings: { speed: number; pinned?: string; grid?: boolean },
  preview?: number,
): Snapshot {
  const { t, playing, rate } = clockState;
  const view = preview ?? t;
  const live = playing && preview === undefined;
  const chapter = chapterIndexAt(story.chapters, t);
  const current = story.chapters[chapter];
  const shown = preview === undefined ? chapter : chapterIndexAt(story.chapters, view);
  const showing = story.chapters[shown];
  // The grid has no camera to hold a shot, so it follows the step the moment it starts.
  const bound = showing?.visits ? cutAt(showing.visits, view) : showing?.device;
  const auto = (live && !settings.grid ? cutAt(cuts, view) : bound) ?? story.devices[0]?.name ?? '';
  const onAir = settings.pinned ?? auto;
  return {
    chapter,
    action: current && actionAt(current, t),
    cue: yamlCue(current, t),
    shown,
    shownAction: showing && actionAt(showing, view),
    previewing: preview !== undefined,
    onAir,
    inset: settings.pinned ? undefined : insetAt(story, view, onAir),
    playing,
    lapsing: live && isLapsing(rate, settings.speed),
  };
}
