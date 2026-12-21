// Log → timeline extraction + share-payload slimming for the interactive run report (moved
// verbatim from data-extract.jsx / share-export.jsx; this is the only copy). Pure functions over
// raw Trailblaze log records — no DOM, no fetch — shared by the Trail Runner web app, the
// standalone viewer bundle, and the bun report driver.
// Shared contract types come from the ambient run-report-types.d.ts (see its header for why it
// stays ambient rather than becoming module exports).
import { deflateGzText, jsonToYaml } from './run-report-payload';

// Clamps at the last word boundary inside the budget, so a cut label reads as a phrase instead of
// ending mid-word ("…it may say 'Search al…"). Falls back to a hard cut when the budget holds no
// whitespace at all (a long unbroken token).
function truncate(s: unknown, n = 60): string {
  if (s == null) return '';
  const str = String(s);
  if (str.length <= n) return str;
  const head = str.slice(0, n - 1);
  const lastSpace = head.lastIndexOf(' ');
  return (lastSpace > n * 0.6 ? head.slice(0, lastSpace).replace(/[\s,;:.\-]+$/, '') : head) + '…';
}

/**
 * A session's device→host clock offsets in ms, keyed by the device each log came from (see
 * [logDeviceKey]), plus the session-wide value for logs that carry no usable key.
 */
export interface DeviceClockOffsets {
  byDeviceName: Map<string | null, number>;
  sessionWideMs: number;
  /** When each binding became the active one, host clock, ascending — see [deviceHandovers]. */
  handovers: Array<{ atMs: number; name: string }>;
  /** The device each trace ran on, for driver logs that arrive late — see [devicesByTraceId]. */
  devicesByTraceId: Map<string, string | null>;
}

const nonEmptyName = (value: unknown): string | null => (typeof value === 'string' && value ? value : null);

/**
 * When each binding of a multi-device session became the active one, on the host clock: every
 * host-clock tool log that names its device — `switchDevice` included, logged under its
 * destination — in time order. A failed handover never moved the session, so it is skipped. Empty
 * for a single-device session, which leaves every lookup exactly as it was before.
 *
 * Each log counts at its completion (`timestamp + durationMs`): the host stamps the binding active
 * when a tool finished, so a wrapper that switched devices mid-way names the device it ended on.
 */
function deviceHandovers(logs: TrailblazeLogRecord[]): Array<{ atMs: number; name: string }> {
  const out: Array<{ atMs: number; name: string }> = [];
  for (const log of logs || []) {
    if (!log || logClass(log) !== 'TrailblazeToolLog' || log.clock === 'device') continue;
    const name = nonEmptyName(log.deviceName);
    if (!name || (log.toolName === 'switchDevice' && log.successful === false)) continue;
    const startMs = parseLogTimestamp(log.timestamp);
    if (startMs != null) out.push({ atMs: startMs + durationOf(log), name });
  }
  return out.sort((a, b) => a.atMs - b.atMs);
}

/** The binding the latest handover at or before `receivedAt` named; null before the first. */
function handoverAt(handovers: Array<{ atMs: number; name: string }>, receivedAt: number | null): string | null {
  if (receivedAt == null) return null;
  let lo = 0;
  let hi = handovers.length;
  while (lo < hi) {
    const mid = (lo + hi) >>> 1;
    if (handovers[mid].atMs <= receivedAt) lo = mid + 1;
    else hi = mid;
  }
  return lo > 0 ? handovers[lo - 1].name : null;
}

const durationOf = (log: TrailblazeLogRecord): number =>
  typeof log.durationMs === 'number' && Number.isFinite(log.durationMs) ? log.durationMs : 0;

/**
 * A tool log's device: its own `deviceName`, else the binding the latest handover named when the
 * host received it (`hostReceivedAt`, host clock like the handovers). Device-emitted logs mostly
 * carry no name — an RPC-dispatched tool is logged by a device that holds no bindings — and
 * execution is sequential, so receipt time is what tells two unnamed devices apart.
 */
function toolLogDeviceKey(log: TrailblazeLogRecord, handovers: Array<{ atMs: number; name: string }>): string | null {
  return nonEmptyName(log.deviceName) ?? handoverAt(handovers, parseLogTimestamp(log.hostReceivedAt));
}

/**
 * The device each trace ran on, from the tool logs that carry it. A trace whose tool logs resolve
 * to more than one device (a wrapper that switched mid-way) is left out.
 */
function devicesByTraceId(
  logs: TrailblazeLogRecord[],
  handovers: Array<{ atMs: number; name: string }>,
): Map<string, string | null> {
  const devices = new Map<string, string | null>();
  const ambiguous = new Set<string>();
  for (const log of logs || []) {
    if (!log || logClass(log) !== 'TrailblazeToolLog') continue;
    const traceId = nonEmptyName(log.traceId);
    if (!traceId) continue;
    const device = toolLogDeviceKey(log, handovers);
    if (devices.has(traceId) && devices.get(traceId) !== device) ambiguous.add(traceId);
    else devices.set(traceId, device);
  }
  for (const traceId of ambiguous) devices.delete(traceId);
  return devices;
}

/**
 * Which device a log came from. A tool log: [toolLogDeviceKey]. Any other log (a driver
 * screenshot, which carries no name) takes its tool's device by `traceId` first — its upload can
 * land after the next `switchDevice`, so its receipt time can name the wrong device — and receipt
 * time otherwise. Null (the device the session started on) when nothing attributes it.
 */
function logDeviceKey(log: TrailblazeLogRecord, offsets: DeviceClockOffsets): string | null {
  if (logClass(log) !== 'TrailblazeToolLog' && !nonEmptyName(log.deviceName)) {
    const traceId = nonEmptyName(log.traceId);
    if (traceId && offsets.devicesByTraceId.has(traceId)) return offsets.devicesByTraceId.get(traceId) ?? null;
  }
  return toolLogDeviceKey(log, offsets.handovers);
}

/**
 * The offset that puts a device-stamped log on the host clock. A log nothing attributes takes the
 * unnamed bucket — the device the session started on; a device this session never anchored falls
 * back to session-wide.
 */
function logOffsetMs(log: TrailblazeLogRecord, offsets: DeviceClockOffsets): number {
  return offsets.byDeviceName.get(logDeviceKey(log, offsets)) ?? offsets.sessionWideMs;
}

/**
 * A log timestamp as epoch ms. Trims sub-millisecond digits, which `Date.parse` does not accept
 * on every engine.
 */
function parseLogTimestamp(value: unknown): number | null {
  if (typeof value !== 'string' || !value) return null;
  const ms = Date.parse(value.replace(/(\.\d{3})\d+/, '$1'));
  return Number.isFinite(ms) ? ms : null;
}

/**
 * This session's device→host clock offsets, derived from tool logs that both carry the
 * device-clock marker and were anchored at host ingestion: each anchored log gives
 * `hostReceivedAt - (timestamp + durationMs)` — the host receives a tool's log just after the tool
 * finishes, so every sample is the true skew PLUS that upload's latency. The MINIMUM across a
 * device's samples is used because latency only ever adds: the least-delayed upload is the closest
 * measurement of pure skew, and a batched upload contributes nothing to a minimum. Per device, not
 * per session, because a multi-device session binds devices with independent clocks — and a
 * sample counts toward the device that sent it, by name or by handover ([toolLogDeviceKey]).
 *
 * Null when the session has no anchored device-clock tool log — an all-host session, logs written
 * before the marker existed, or device logs pulled off the device's own disk without ever reaching
 * host ingestion. Those keep raw timestamps.
 *
 * This MIRRORS `deviceClockOffsets()` in `TrailblazeLogClockNormalization.kt`, which every Kotlin
 * reader shares; the browser runs over raw JSON and can't call it. A change to one derivation
 * belongs in both, or a session's report and its recording disagree about where a device's steps
 * sit. It lives here, not in the profiler, because the profiler and the run report both need it
 * and one derivation that drifts from another is the bug it exists to prevent.
 */
function deviceClockOffsets(logs: TrailblazeLogRecord[]): DeviceClockOffsets | null {
  const handovers = deviceHandovers(logs);
  const samplesByDevice = new Map<string | null, number[]>();
  for (const log of logs || []) {
    if (logClass(log) !== 'TrailblazeToolLog' || log.clock !== 'device') continue;
    const ts = parseLogTimestamp(log.timestamp);
    const receivedAt = parseLogTimestamp(log.hostReceivedAt);
    if (ts == null || receivedAt == null) continue;
    const dur = durationOf(log);
    const key = toolLogDeviceKey(log, handovers);
    const samples = samplesByDevice.get(key);
    if (samples) samples.push(receivedAt - (ts + dur));
    else samplesByDevice.set(key, [receivedAt - (ts + dur)]);
  }
  if (!samplesByDevice.size) return null;
  const byDeviceName = new Map<string | null, number>();
  let sessionWideMs = Infinity;
  for (const [key, samples] of samplesByDevice) {
    const min = samples.reduce((a, b) => Math.min(a, b), Infinity);
    byDeviceName.set(key, min);
    sessionWideMs = Math.min(sessionWideMs, min);
  }
  return { byDeviceName, sessionWideMs, handovers, devicesByTraceId: devicesByTraceId(logs, handovers) };
}

/**
 * `shiftedMs` as an ISO stamp that still carries `timestamp`'s digits past the millisecond.
 *
 * `Date.toISOString()` emits exactly three fractional digits, so re-stamping through a `Date`
 * erases any sub-millisecond remainder — and that remainder is load-bearing here: the ZIP reader
 * sorts on it (`sortLogsByTimestamp`) before falling back to feed order, so two tool logs inside
 * one millisecond would otherwise be ordered by filename. The Kotlin adds whole milliseconds to an
 * `Instant` and keeps its nanoseconds for the same reason; an offset in whole milliseconds cannot
 * change the remainder, so carrying it across is the same arithmetic.
 */
function withSubMillis(timestamp: string, shiftedMs: number): string {
  const iso = new Date(shiftedMs).toISOString();
  const remainder = /\.\d{3}(\d+)/.exec(timestamp);
  return remainder ? iso.replace(/(\.\d{3})Z$/, `$1${remainder[1]}Z`) : iso;
}

/**
 * This session's logs with every device-stamped `timestamp` re-stamped onto the host timeline —
 * the browser's `normalizedToHostClock`, and the reason any of this exists here: the recording's
 * window is host-clock (see `AndroidVideoCapture`'s "Clock alignment"), so a reader that places a
 * step on the recording without normalizing first is off by the whole device skew, which on an
 * emulator is seconds. A session opened from a ZIP is exactly that reader — its logs come off disk
 * raw, with no Kotlin pass in front of them.
 *
 * Idempotent, like the Kotlin: a re-stamped log's `clock` becomes `host`, so a second pass finds
 * no device-clock log to derive an offset from and shifts nothing. That is what makes it safe to
 * apply here as well as on a payload some other reader already normalized. `hostReceivedAt` stays
 * as the provenance of the shift.
 */
function normalizedToHostClock(logs: TrailblazeLogRecord[]): TrailblazeLogRecord[] {
  const offsets = deviceClockOffsets(logs);
  if (!offsets) return logs;
  return logs.map((log) => {
    if (!log || log.clock !== 'device') return log;
    const ts = parseLogTimestamp(log.timestamp);
    if (ts == null) return log;
    const shifted = ts + logOffsetMs(log, offsets);
    return { ...log, timestamp: withSubMillis(log.timestamp as string, shifted), clock: 'host' };
  });
}

/**
 * A browser driver logs the action it took before the tool that took it, under the same trace id;
 * a device driver logs it after. In a session with a browser, an action that ran before the next
 * tool's start, and not within the span of the tool logged just before it, is that next tool's:
 * it moves after that tool, so it folds into the tool's row (or, in a batch, that dispatch's child)
 * as a device driver's does, instead of standing as a row of its own ("Enter text" before "Type").
 * An action inside the earlier tool's span is that tool's and keeps its place, so a capture already
 * following its dispatch, or a native device's dispatch in a mixed cast, is never handed on. A
 * moved action keeps its own instant: it ran on the tool's clock, just before the tool's start
 * stamp, which the span test would otherwise reject as another clock.
 */
const actedBeforeTool = new WeakSet<TrailblazeLogRecord>();

function hasBrowser(logs: TrailblazeLogRecord[]): boolean {
  return logs.some((log) => log && log.sessionStatus && log.sessionStatus.trailblazeDeviceInfo?.trailblazeDeviceId?.trailblazeDevicePlatform === 'WEB');
}

/** A log's stamp in ms, keeping the digits past the millisecond: a capture can land inside one. */
function stampOf(log: TrailblazeLogRecord | null | undefined): number {
  const ms = log ? parseLogTimestamp(log.timestamp) : null;
  if (ms == null) return NaN;
  const sub = /\.\d{3}(\d+)/.exec(log!.timestamp as string);
  return sub ? ms + Number(`0.${sub[1]}`) : ms;
}

/** Whether a driver run is the next tool's: logged no later than its start, outside the last tool's span. */
function ranBeforeTool(run: TrailblazeLogRecord[], tool: TrailblazeLogRecord, previous: TrailblazeLogRecord | null): boolean {
  const toolStart = stampOf(tool);
  if (!Number.isFinite(toolStart)) return false;
  const previousStart = previous && previous.traceId === tool.traceId ? stampOf(previous) : NaN;
  const previousEnd = previousStart + ((previous && previous.durationMs) || 0);
  return run.every((log) => {
    const at = stampOf(log);
    return Number.isFinite(at) && at <= toolStart && !(at >= previousStart && at <= previousEnd);
  });
}

function driverActionsAfterTheirTool(logs: TrailblazeLogRecord[]): TrailblazeLogRecord[] {
  if (!hasBrowser(logs)) return logs;
  const isTool = (log: TrailblazeLogRecord | undefined) => !!log && typeof log.toolName === 'string' && !!log.toolName;
  const out: TrailblazeLogRecord[] = [];
  let previousTool: TrailblazeLogRecord | null = null;
  for (let i = 0; i < logs.length; i++) {
    const log = logs[i];
    const traceId = log && logClass(log) === 'MaestroDriverLog' && log.action ? log.traceId : null;
    if (!traceId) {
      out.push(log);
      if (isTool(log)) previousTool = log;
      continue;
    }
    let end = i;
    while (end + 1 < logs.length && logs[end + 1] && logClass(logs[end + 1]) === 'MaestroDriverLog' && logs[end + 1].traceId === traceId) end++;
    const next = logs[end + 1];
    const run = logs.slice(i, end + 1);
    if (isTool(next) && next.traceId === traceId && ranBeforeTool(run, next, previousTool)) {
      for (const action of run) actedBeforeTool.add(action);
      out.push(next, ...run);
      previousTool = next;
      i = end + 1;
    } else {
      out.push(...run);
      i = end;
    }
  }
  return out;
}

function logClass(log: TrailblazeLogRecord): string {
  const cls = log.class || '';
  const last = cls.split('.').pop();
  return last || '';
}

// Return the immutable trail source captured when the session started. Reading this from the raw
// log keeps browser exports aligned with headless reports even if the trail is edited after the run.
function originalYamlFromLogs(logs: TrailblazeLogRecord[] | null | undefined): string | null {
  for (const log of logs || []) {
    const rawYaml = log && log.sessionStatus && log.sessionStatus.rawYaml;
    if (typeof rawYaml === 'string' && rawYaml.trim()) return rawYaml;
  }
  return null;
}

// Preserve one exact top-level YAML block (including its key) without parsing/re-emitting the
// document. The report uses this for dedicated Config views, where showing the authored bytes is
// more useful than a normalized object and works for both unified (`config:`) and v1 (`- config:`)
// trail shapes.
function yamlRootSection(yaml: string | null | undefined, key: string): string | null {
  if (!yaml || !yaml.trim()) return null;
  const lines = yaml.replace(/\r\n/g, '\n').split('\n');
  const wanted = new RegExp(`^(?:-\\s+)?${key.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}\\s*:`);
  const root = /^(?:-\s+)?[A-Za-z_][\w-]*\s*:/;
  const start = lines.findIndex((line) => wanted.test(line));
  if (start < 0) return null;
  let end = start + 1;
  while (end < lines.length && !root.test(lines[end])) end++;
  return lines.slice(start, end).join('\n').trimEnd();
}

/** Device identities from the captured trail's block-map declarations, never from clip order.
 * Only config.devices.<configuration>.devices.<name>.classifier is read. Unsupported shapes and
 * conflicting declarations stay unknown; a report must not guess which configuration ran. */
export function declaredDeviceClassifiers(yaml: string | null | undefined): Map<string, string | undefined> {
  const lines = (yamlRootSection(yaml, 'config') || '').split('\n');
  type Entry = { key: string; indent: number; classifier?: string };
  const path: Entry[] = [];
  const declarations = new Map<string, Entry[]>();
  let scalarIndent: number | undefined;
  for (let at = 0; at < lines.length; at++) {
    const line = lines[at];
    if (!line.trim() || /^\s*#/.test(line)) continue;
    const indent = line.length - line.trimStart().length;
    if (scalarIndent !== undefined && indent > scalarIndent) continue;
    scalarIndent = undefined;
    while (path.length && path[path.length - 1].indent >= indent) path.pop();
    const match = /^\s*(?:-\s+)?([\w-]+|"(?:[^"\\]|\\.)*"|'(?:[^']|'')*')\s*:(?:\s+(.*))?$/.exec(line);
    if (!match) { scalarIndent = indent; continue; }
    const key = yamlScalarAt([match[1]], 0, 0, match[1]);
    const value = (match[2] || '').trim();
    const entry: Entry = { key, indent };
    const keys = path.map((p) => p.key);
    if (keys.length === 4 && keys[0] === 'config' && keys[1] === 'devices' && keys[3] === 'devices') {
      const entries = declarations.get(key) || [];
      entries.push(entry);
      declarations.set(key, entries);
    }
    if (keys.length === 5 && keys[0] === 'config' && keys[1] === 'devices' && keys[3] === 'devices' && key === 'classifier') {
      const classifier = yamlScalarAt(lines, at, indent, value);
      if (/^[a-zA-Z0-9][a-zA-Z0-9_-]*$/.test(classifier)) path[4].classifier = classifier;
    }
    // Scalar contents (including block text, aliases and flow maps) cannot declare child keys.
    if (!value || value.startsWith('#')) path.push(entry);
    else scalarIndent = indent;
  }
  return new Map([...declarations].map(([name, entries]) => {
    const classifiers = new Set(entries.map((entry) => entry.classifier));
    return [name, classifiers.size === 1 ? entries[0].classifier : undefined];
  }));
}

// Read one YAML scalar written after `key:` on `lines[at]`, whose `- ` marker sits at `indent`.
// Handles the four forms the trail authoring surface actually emits: plain, single-quoted,
// double-quoted, and block (`|`/`>` with any chomping indicator).
function yamlScalarAt(lines: string[], at: number, indent: number, inline: string): string {
  const value = inline.trim();
  if (/^[|>][+-]?\d*$/.test(value)) {
    const body: string[] = [];
    let bodyIndent = -1;
    for (let j = at + 1; j < lines.length; j++) {
      const line = lines[j];
      if (!line.trim()) { body.push(''); continue; }
      const lead = line.length - line.replace(/^\s*/, '').length;
      if (lead <= indent) break;
      // The block ends where indentation falls below its own first line, which is what separates it
      // from a sibling key of the same item: `recording:` under a `- step: |-` sits deeper than the
      // list marker but shallower than the block body, and absorbing it would garble the label.
      if (bodyIndent < 0) bodyIndent = lead;
      else if (lead < bodyIndent) break;
      body.push(line.slice(bodyIndent));
    }
    return body.join(value[0] === '>' ? ' ' : '\n').trim();
  }
  // Take only the quoted literal, so a trailing `# comment` after the closing quote stays out of the
  // label. A quoted scalar may also wrap across physical lines, which YAML folds into one
  // space-joined string, so keep reading until the quote closes. An unterminated one falls through
  // to the plain-scalar reader below.
  if (value[0] === '"' || value[0] === "'") {
    const pattern = value[0] === '"' ? /^"(?:[^"\\]|\\.)*"/ : /^'(?:[^']|'')*'/;
    let text = value;
    for (let j = at + 1; !pattern.test(text) && j < lines.length && lines[j].trim(); j++) text += ' ' + lines[j].trim();
    const quoted = pattern.exec(text);
    if (quoted) {
      if (value[0] === "'") return quoted[0].slice(1, -1).replace(/''/g, "'");
      try { return JSON.parse(quoted[0]); } catch (_) { return quoted[0].slice(1, -1); }
    }
  }
  // A plain scalar folds its continuation lines into one line, so a step prompt wrapped across
  // several indented lines has to be read whole. It ends at the first line that is a sibling key,
  // a new list item, blank, or dedented back to the item.
  const strip = (s: string) => s.replace(/\s+#.*$/, '').trim();
  const folded = [strip(value)];
  for (let j = at + 1; j < lines.length; j++) {
    const line = lines[j];
    if (!line.trim()) break;
    const lead = line.length - line.replace(/^\s*/, '').length;
    if (lead <= indent || /^\s*-\s/.test(line) || /^\s*[\w-]+\s*:/.test(line)) break;
    folded.push(strip(line));
  }
  return folded.join(' ').trim();
}

/**
 * The trail steps the run DECLARED, in authored order, read straight from the trail YAML.
 *
 * An objective row exists only for a step that actually started, so after a failure the timeline
 * simply ends — and the remaining steps, which are what tell a triager WHICH STAGE the run died in,
 * are nowhere in the logs. This is the only record of them.
 *
 * Both authored shapes collapse to the same list: unified is a root `trail:` block of `- step:` /
 * `- verify:` items, v1 is root `- prompts:` blocks holding those same two keys. `tools:` items are
 * excluded because they never produce an objective, and so is the trailhead — it is its own
 * timeline phase, already numbered separately. Labels are truncated exactly as `extractTrace`
 * truncates an objective's prompt, so a declared step and its executed row read identically.
 */
function declaredTrailSteps(yaml: string | null | undefined): string[] {
  if (!yaml || !yaml.trim()) return [];
  const lines = yaml.replace(/\r\n/g, '\n').split('\n');
  const root = /^(?:-\s+)?[A-Za-z_][\w-]*\s*:/;
  const item = /^(\s*)-\s+(?:step|verify)\s*:(.*)$/;
  const steps: string[] = [];
  lines.forEach((line, start) => {
    if (!/^(?:-\s+)?(?:trail|prompts)\s*:/.test(line)) return;
    let end = start + 1;
    while (end < lines.length && !root.test(lines[end])) end++;
    const region = lines.slice(start + 1, end);
    // Anchor on the shallowest `- step:` in the block so a `step`-named argument nested under a
    // step's `recording:` can never be mistaken for a step of its own.
    const indents = region.map((l) => item.exec(l)).filter(Boolean).map((m) => m![1].length);
    if (!indents.length) return;
    const depth = Math.min(...indents);
    region.forEach((l, offset) => {
      const match = item.exec(l);
      if (!match || match[1].length !== depth) return;
      steps.push(truncate(yamlScalarAt(region, offset, depth, match[2]), 120));
    });
  });
  return steps;
}

function localRunAgentPrompt(meta: RunMeta | null | undefined): string | null {
  if (!meta || !meta.cmd) return null;
  const context = [
    meta.title ? `Test: ${meta.title}` : null,
    meta.trailId ? `Trail: ${meta.trailId}` : null,
    meta.target ? `Target: ${meta.target}` : null,
    meta.platform ? `Platform: ${meta.platform}` : null,
  ].filter(Boolean).join('\n');
  const trail = meta.trailId ? `the ${meta.trailId} trail` : 'the same trail';
  return `Run this Trailblaze test locally and report the result.\n\n${context ? `${context}\n\n` : ''}From the repository root, use either:\n- Trailblaze CLI: \`${meta.cmd}\`\n- Trailblaze App: run \`./trailblaze app\`, select ${trail}, and run it.\n\nUse the same target and platform as the original run. If local setup blocks execution, diagnose it, fix it when safe, and retry the test.`;
}

// A web capture logs the SAME ARIA snapshot as two parallel trees, whose bounds come from two
// different DOM correlations: `trailblazeNodeTree` (the shape the inspector prefers — ariaRole /
// test id / landmark detail) gets bounds from a fuzzy role+name walk that leaves most nodes with
// no geometry at all, while the legacy `viewHierarchy` sibling gets them from the ref-resolved
// batched pass and covers 3–10x more nodes (a real dashboard-style web form: 60 vs 212 of 272). Hit-testing
// the sparse tree resolved most of the screenshot to whatever giant landmark container still had
// bounds (`<main>`, a dialog) because the element actually under the cursor had none. Graft the
// dense bounds onto the ARIA tree so the inspector gets the semantics AND the geometry.
//
// The two trees are parsed from one snapshot, so they are structurally parallel; this walks them
// in lockstep and copies each legacy node's rect onto its ARIA twin. Where both carry bounds the
// legacy rect wins — its fast pass is cardinality-gated and the remainder is resolved through
// Playwright's own aria refs, whereas the ARIA tree's unguarded matcher is the one that assigns
// an occluded background element's rect to a foreground node. Any structural disagreement
// (child-count or role mismatch at any position) returns the ARIA tree untouched — never worse
// than not merging. Non-web trees pass through untouched.
//
// Coordinate-space caveat: the two producers don't share one — the ARIA tree's walk adds
// window.scrollX/Y (page coordinates) while all three legacy producers keep the raw viewport
// rect. At scroll 0 (every committed capture) the spaces coincide. On a scrolled capture the
// graft moves merged nodes into viewport space — what the screenshot actually shows, a net win —
// but ARIA-only stragglers keep page coordinates, so the tree comes out mixed rather than
// uniformly page-space. Resolving that belongs to the deferred scroll-anchoring work.
function mergeWebHierarchyBounds(nodeTree: unknown, legacyTree: unknown): unknown {
  const tree = nodeTree as any;
  const legacy = legacyTree as any;
  if (!tree || typeof tree !== 'object' || !legacy || typeof legacy !== 'object') return nodeTree || null;
  const detail = tree.driverDetail;
  if (!detail || typeof detail !== 'object' || detail.class !== 'web') return nodeTree;
  // Legacy-shape bounds read (x1..y2 ints, all-zero means "unset") — same rule the inspector's
  // own bounds reader applies to this shape, so a rect grafted here is exactly a rect it shows.
  const legacyRect = (n: any): { left: number; top: number; right: number; bottom: number } | null => {
    if (!n || typeof n !== 'object') return null;
    if (![n.x1, n.y1, n.x2, n.y2].some((v: unknown) => typeof v === 'number' && v !== 0)) return null;
    const num = (v: unknown) => (typeof v === 'number' && Number.isFinite(v) ? v : 0);
    const [x1, y1, x2, y2] = [num(n.x1), num(n.y1), num(n.x2), num(n.y2)];
    return x2 >= x1 && y2 >= y1 ? { left: x1, top: y1, right: x2, bottom: y2 } : null;
  };
  const kids = (n: any): any[] => (Array.isArray(n.children) ? n.children : []);
  const compatible = (a: any, b: any): boolean => {
    const aObj = a && typeof a === 'object';
    if (aObj !== (b && typeof b === 'object')) return false;
    if (!aObj) return true;
    const role = a.driverDetail && typeof a.driverDetail === 'object' ? a.driverDetail.ariaRole : null;
    if (role != null && b.className != null && role !== b.className) return false;
    const ac = kids(a);
    const bc = kids(b);
    return ac.length === bc.length && ac.every((child, i) => compatible(child, bc[i]));
  };
  if (!compatible(tree, legacy)) return nodeTree;
  const graft = (a: any, b: any): any => {
    if (!a || typeof a !== 'object') return a;
    const bc = kids(b);
    const rect = legacyRect(b);
    return {
      ...a,
      ...(rect ? { bounds: rect } : {}),
      children: Array.isArray(a.children) ? a.children.map((child: any, i: number) => graft(child, bc[i])) : a.children,
    };
  };
  return graft(tree, legacy);
}

// Extraction-only presentation metadata must not be stamped onto the caller's raw log records:
// the report daemon shares those objects with the Raw logs tab. A WeakMap preserves the compact
// timeline quote without making a field appear that the runtime never emitted.
const timelineReasoningByLog = new WeakMap<TrailblazeLogRecord, string>();

/**
 * The instant a folded driver dispatch's cues (its capture, its interaction mark) belong at — or
 * null to keep the enclosing tool row's own `ts`.
 *
 * A `MaestroDriverLog` is written wherever the driver ran, so its timestamp is on the HOST clock
 * for a host-driven session and on the DEVICE clock for an on-device one, with no field saying
 * which. Those clocks routinely differ by seconds (`extractPerfSession` excludes these timestamps
 * from the profile's window bounds for exactly this reason), and a cue placed across the domains is
 * not merely imprecise: Replay's axis takes the maximum of every step end AND every capture
 * offset, so one capture stamped by a clock minutes ahead stretches the whole replay and squeezes
 * the run into its first fraction. A negative skew pushes cues before zero.
 *
 * The row's host-clock span is the evidence available: the dispatch ran while its tool ran, so an
 * instant inside `[spanStart, spanEnd]` is consistent with the host clock and worth believing —
 * that is the case the cue timing exists for, a tool that spent seconds resolving a selector before
 * it acted. An instant outside the span says the clocks disagree by more than the row lasted, and
 * there is no skew estimate to correct it with, so the cue falls back to the row's start rather
 * than being pinned to a boundary that would read as a real measurement.
 *
 * The span is the whole batch's, not the first tool's: a turn's tools fold into one row and keep
 * the first tool's `ms`, so testing against that alone would reject a later tool's honest cue.
 *
 * A row with no span to test against (no timestamp, or no recorded duration anywhere in the batch)
 * is no evidence either way, so it also keeps the row's instant.
 */
const sameClockCueTs = (
  spanStart: number | null | undefined,
  spanEnd: number | null | undefined,
  driverTs: number | null,
): number | null => {
  if (driverTs == null || spanStart == null || spanEnd == null || !(spanEnd > spanStart)) return null;
  return driverTs >= spanStart && driverTs <= spanEnd ? driverTs : null;
};

// When a capture was actually taken: the END of the record that carries it. A driver screenshots
// once its action has completed, so the record's start — the `ts`/`shotTs` cues Replay places a
// still by — is up to that record's whole duration early (seconds, for a wait or a polled
// assertion). The latest carrier wins, as it does for a fold's screenshotFile. A picture that is a
// capture id (a saved frame, no screenshot file) is found by that id.
//
// A tool row folds driver records that may be on another clock, so its carrier is held to the
// same test as a cue: the row's own record passes, and a folded driver record passes only when
// sameClockCueTs puts its start inside `span`, the row's host-clock span. Otherwise — including a
// span with no usable start or length to judge by, where a cue falls back to the row's start —
// null, and the viewer falls back to the cue. A row with no `span` is one whose records all share
// a clock (a driver action and its folded repeats), so its latest carrier stands.
const captureEndTs = (
  logs: TrailblazeLogRecord[] | null | undefined,
  file: string | null | undefined,
  span: { start: number | null | undefined; end: number | null | undefined } | null,
  captureId?: string,
): number | null => {
  if ((!file && !captureId) || !logs) return null;
  for (let j = logs.length - 1; j >= 0; j--) {
    const l: any = logs[j];
    if (!l || (file ? l.screenshotFile !== file : l.screenshotFile || l.captureId !== captureId)) continue;
    const at = l.timestamp ? Date.parse(l.timestamp) : NaN;
    if (!Number.isFinite(at)) return null;
    const onRowClock = !span || at === span.start || actedBeforeTool.has(l) || sameClockCueTs(span.start, span.end, at) != null;
    return onRowClock ? at + (l.durationMs || 0) : null;
  }
  return null;
};

/** Completion of the trace's own session, on the normalized host clock. A display duration,
 * objective bookend or sibling status is not a session end. Older/unanchored logs keep the
 * trace/recording fallback; retain no raw lifecycle payload in the report. */
function completedSessionEnd(logs: TrailblazeLogRecord[], first: RawTraceRow | undefined): number | null {
  const owner = nonEmptyName((first?._logs?.[0] as TrailblazeLogRecord | undefined)?.session);
  if (!owner || first?.ts == null || !Number.isFinite(first.ts)) return null;
  const lifecycle = logs.filter(log => log.session === owner
    && log.class === 'xyz.block.trailblaze.logs.client.TrailblazeLog.TrailblazeSessionStatusChangeLog');
  const prefix = 'xyz.block.trailblaze.logs.model.SessionStatus.';
  const started = lifecycle.find(log => log.sessionStatus?.class === prefix + 'Started');
  const ended = lifecycle.at(-1);
  const terminal = /^(Succeeded|SucceededWithSelfHeal|Failed|FailedWithSelfHeal|Cancelled|TimeoutReached|MaxCallsLimitReached)$/;
  if (!started || !ended || started.clock === 'device' || ended.clock === 'device'
    || typeof ended.sessionStatus?.class !== 'string' || !ended.sessionStatus.class.startsWith(prefix + 'Ended.')
    || !terminal.test(ended.sessionStatus.class.slice((prefix + 'Ended.').length))) return null;
  const start = parseLogTimestamp(started.timestamp), end = parseLogTimestamp(ended.timestamp);
  const duration = ended.sessionStatus.durationMs;
  return start != null && end != null && start <= first.ts && first.ts <= end
    && typeof duration === 'number' && Number.isFinite(duration) && duration >= 0 ? end : null;
}

function extractTrace(rawLogs: TrailblazeLogRecord[]): RawTraceRow[] {
  return extractTraceWithConditionalLimits(rawLogs);
}

/**
 * Internal testable entry point allowing isolated unit tests to inject tighter conditional
 * matcher budgets (clamped to the shipped limits). Not re-exported from `run-report-core.ts`.
 */
function extractTraceWithConditionalLimits(
  rawLogs: TrailblazeLogRecord[],
  limits?: ConditionalMatchLimits,
): RawTraceRow[] {
  // One timeline, one clock. Every stamp below is compared against another — to fold a batch, to
  // place a step on the recording's host-clock window — so a device-stamped log has to be shifted
  // before any of that. Idempotent, so a payload a Kotlin reader already normalized is untouched.
  const logs = driverActionsAfterTheirTool(normalizedToHostClock(rawLogs || []));
  const condRefs = conditionalVariableRefs(logs, limits);
  // Trailblaze writes several log records per logical step; the timeline collapses
  // them so each user-meaningful step shows once:
  //  - an objective logs both a Start and a Complete carrying the same promptStep —
  //    the Complete is a bookend, dropped here;
  //  - one agent tool call logs a delegating tool + the resolved primitive (same
  //    traceId) plus the device action it dispatched — folded into one row;
  //  - assertion polling and scroll loops re-log each attempt — folded with an xN count.
  const out: any[] = [];
  let group: any = null; // open tool call, keyed by traceId, that later records fold into
  let asserts = new Map<string, any>(); // condition -> row, reset whenever the assertion burst breaks
  let objective: string | null = null; // text of the active objective, to suppress per-turn echoes of it
  let objRow: any = null; // the open objective row, so a failing ObjectiveCompleteLog can mark it failed
  const closeGroup = () => { if (group) { out.push(group); group = null; } };

  // The agent response and tool execution are separate records. Correlate them within one response
  // boundary: Koog can reuse a trace id for later graph iterations, so a session-wide trace queue
  // can leak an abandoned response's reasoning into a later same-named tool. Most captures write
  // the response before its tools. Older captures can write the first tools before their response
  // summary, so retain those only until that trace's first response arrives.
  type ResponseCall = { tool: string; reasoning: string | null };
  const reasoningByToolLog = new Map<TrailblazeLogRecord, string | null>();
  const activeResponse = new Map<string, ResponseCall[]>();
  const beforeFirstResponse = new Map<string, Array<{ log: TrailblazeLogRecord; tool: string }>>();
  const seenResponse = new Set<string>();
  const takeCall = (calls: ResponseCall[], toolName: string): string | null | undefined => {
    const at = calls.findIndex((call) => call.tool === toolName);
    if (at < 0) return undefined;
    return calls.splice(at, 1)[0].reasoning;
  };
  for (const log of logs) {
    const traceId = typeof log.traceId === 'string' && log.traceId ? log.traceId : null;
    if (!traceId) continue;
    if (log.llmResponse !== undefined) {
      const calls = parseLlmResponse(log.llmResponse)
        .filter((part): part is LlmResponsePart & { kind: 'tool'; tool: string } =>
          part.kind === 'tool' && typeof part.tool === 'string')
        .map((part) => ({
          tool: part.tool,
          reasoning: typeof part.reasoning === 'string' && part.reasoning.trim() ? part.reasoning.trim() : null,
        }));
      activeResponse.set(traceId, calls);
      seenResponse.add(traceId);
      for (const pending of beforeFirstResponse.get(traceId) || []) {
        const reasoning = takeCall(calls, pending.tool);
        if (reasoning !== undefined) reasoningByToolLog.set(pending.log, reasoning);
      }
      beforeFirstResponse.delete(traceId);
      continue;
    }
    if (typeof log.toolName !== 'string' || !log.toolName) continue;
    if (!seenResponse.has(traceId)) {
      const pending = beforeFirstResponse.get(traceId) || [];
      pending.push({ log, tool: log.toolName });
      beforeFirstResponse.set(traceId, pending);
      continue;
    }
    const calls = activeResponse.get(traceId) || [];
    const reasoning = takeCall(calls, log.toolName);
    if (reasoning !== undefined) reasoningByToolLog.set(log, reasoning);
  }
  const correlateToolReasoning = (log: TrailblazeLogRecord) => {
    const detail = toolDetail(log);
    const responseNote = reasoningByToolLog.get(log) || null;
    const note = detail.note || responseNote;
    const compactNote = note ? truncate(note, 180) : null;
    if (compactNote) timelineReasoningByLog.set(log, compactNote);
    return { detail, note: compactNote };
  };

  // Index every LLM-call-producing log into the session's llm list, mirroring extractLlmLogs'
  // selection EXACTLY (request logs + unpaired MCP sampling logs, in log order) so a trace row's
  // `llm` field is the index the viewer can hand to its transcript/usage views. Every such log
  // gets its own timeline row — the WASM report renders one child row per LLM request inside its
  // step, and that per-call row is where the transcript opens from.
  const samplingRequestTraceIds = new Set(
    logs.filter((l) => (l.llmMessages || l.llmResponse) && l.traceId).map((l) => l.traceId),
  );
  let llmIndex = 0;

  for (const log of logs) {
    if (answeredWithoutModel(log)) continue;
    const cls = logClass(log);
    const llmRowsForLog = (log.llmMessages || log.llmResponse ? 1 : 0)
      + (cls === 'TrailblazeDecisionRequestLog' ? 1 : 0)
      + (log.usageAndCost && log.systemPrompt !== undefined && !(log.traceId && samplingRequestTraceIds.has(log.traceId)) ? 1 : 0);
    const llmAt = llmRowsForLog ? llmIndex : null;
    llmIndex += llmRowsForLog;
    // Self-heal is an outcome of an authored objective, not another timeline action. Preserve the
    // marker on that objective so the report can distinguish the one repaired step from incidental
    // failed polling rows elsewhere in an otherwise-passing run.
    if (cls === 'SelfHealInvokedLog') {
      closeGroup(); asserts = new Map();
      const prompt = stepText(log.promptStep);
      const healed = [...out].reverse().find((row) => row.objective && (!prompt || row.label === truncate(prompt, 120))) || objRow;
      if (healed) {
        const result = log.recordingResult || {};
        const failedTool = result.failedTool || {};
        const failure = result.failureResult || {};
        const failureType = String(failure.class || '').split('.').pop();
        const message = failure.errorMessage || failure.message || 'Recorded actions could not complete this step.';
        const stack = failure.stackTrace || failure.stackTraceString || '';
        healed.selfHeal = true;
        healed.selfHealTool = failedTool.toolName || failedTool.name || summarizeToolArgs(failedTool.raw || failedTool, {});
        healed.selfHealError = `${failureType ? `${failureType}: ` : ''}${message}${stack ? `\n${stack}` : ''}`;
        const source = [...out].reverse().find((row) => !row.objective && (!healed.selfHealTool || row.label === healed.selfHealTool))
          || [...out].reverse().find((row) => !row.objective && !row.ok);
        if (source) source.selfHealSource = true;
      }
      continue;
    }
    // An objective logs a Complete bookend carrying an AgentTaskStatus. On a Failure result, mark
    // the matching objective row failed (it shows red, becomes the default-selected step, and turns
    // its group header red) — this is how MCP-sampling agents record a failed step (no driver-action
    // AssertCondition). The Complete itself is otherwise a bookend and dropped.
    if (cls === 'ObjectiveCompleteLog') {
      const res = log.objectiveResult;
      const failed = res && String(res.class || '').indexOf('Failure') >= 0;
      if (failed && objRow) {
        objRow.ok = false;
        // Preserve the complete failure here. The interactive report parses the exception type,
        // message, and stack trace into separate fields; truncating at extraction time made that
        // impossible and discarded the most actionable frames.
        objRow.err = String(res.llmExplanation || log.errorMessage || 'Objective failed');
      }
      continue;
    }

    const toolName = log.toolName;
    const traceId = typeof log.traceId === 'string' ? log.traceId : null;
    const action = cls === 'MaestroDriverLog' ? log.action : null;
    const promptText = stepText(log.promptStep) || (typeof log.instructions === 'string' ? log.instructions : null);
    const err = typeof log.errorMessage === 'string' ? log.errorMessage : null;
    const screenshotFile = log.screenshotFile || null;
    const viewHierarchy = log.viewHierarchyFiltered || mergeWebHierarchyBounds(log.trailblazeNodeTree, log.viewHierarchy) || log.viewHierarchy || null;
    // The log's device/viewport extent — the coordinate space the screenshot shows. Carried beside
    // the hierarchy because the tree's own extent can't reconstruct it: a web trailblazeNodeTree has
    // page-relative bounds (they run to the full scroll height) and off-viewport nodes (hidden
    // carousel slides past the right edge), so any extent derived from the nodes is polluted. The
    // inspector anchors its bounds overlay and hit-testing on this.
    const viewport = typeof log.deviceWidth === 'number' && log.deviceWidth > 0 && typeof log.deviceHeight === 'number' && log.deviceHeight > 0
      ? { w: log.deviceWidth, h: log.deviceHeight } : null;
    const ts = log.timestamp ? Date.parse(log.timestamp) : null;

    if (toolName) {
      asserts = new Map();
      if (group && traceId && group._trace === traceId) {
        correlateToolReasoning(log);
        // The row keeps the first tool's label and duration, but a later tool in the batch is still
        // running on the same clock, so its span counts when judging that batch's driver cues.
        if (ts != null) {
          const end = ts + (log.durationMs || 0);
          if (group._cueEnd == null || end > group._cueEnd) group._cueEnd = end;
        }
        if (!group.screenshotFile && screenshotFile) group.screenshotFile = screenshotFile;
        if (!group.viewHierarchy && viewHierarchy) group.viewHierarchy = viewHierarchy;
        if (!group.viewport && viewport) group.viewport = viewport;
        if (group.ok && err) { group.ok = false; group.err = err; }
        group._logs.push(log);
        continue;
      }
      closeGroup();
      const ok = log.successful !== false && !err;
      const switchTo = ok ? switchDestination(log) : null;
      const correlated = correlateToolReasoning(log);
      const branch = isConditionalTool(toolName) ? conditionalBranchVerdict(log.resultSummary) : undefined;
      const nestedBranches = isConditionalTool(toolName) ? conditionalNestedBranchVerdicts(log.resultSummary) : undefined;
      group = { _trace: traceId, _logs: [log], label: toolName, tool: correlated.detail.summary, note: correlated.note, args: toolArgsYaml(toolName, log.trailblazeTool && log.trailblazeTool.raw), ...recordedVariableRefs(log, condRefs), ...recordedLinkNavigation(log), ...(switchTo ? { switchTo } : {}), ...(log.isTopLevelToolCall === true ? { topLevel: true } : {}), ...(branch ? { branch } : {}), ...(nestedBranches?.length ? { nestedBranches } : {}), ms: log.durationMs || 0, ok, err: ok ? null : (err || truncate(log.resultSummary)), screenshotFile, viewHierarchy, viewport, ts, _cueEnd: ts == null ? null : ts + (log.durationMs || 0) };
      if (!traceId) closeGroup();
      continue;
    }

    // A driver action belongs to an open tool only when it came from the same agent turn. Older
    // logs omitted one or both trace ids, so retain the legacy adjacency fallback for those rows.
    if (action && group && (!traceId || !group._trace || group._trace === traceId)) {
      // The capture and the mark this action contributes carry the action's OWN instant, not the
      // group's. A tool log's `ts` is timeBeforeExecution, so a tool that spent time resolving a
      // selector before it acted would otherwise place both cues seconds early — invisible in the
      // timeline, but Replay draws them over a synchronized recording where early is simply wrong.
      // sameClockCueTs decides whether this driver log's instant can be believed at all.
      const cueTs = actedBeforeTool.has(log) ? ts : sameClockCueTs(group.ts, group._cueEnd, ts);
      if (!group.screenshotFile && screenshotFile) { group.screenshotFile = screenshotFile; group.shotTs = cueTs; }
      if (!group.viewHierarchy && viewHierarchy) group.viewHierarchy = viewHierarchy;
      if (!group.viewport && viewport) group.viewport = viewport;
      // Not a cross-clock path in practice: `timestamp` is a non-null `Instant` on every
      // `TrailblazeLog` variant, so a tool row only lacks one in a hand-written payload — where the
      // driver instant is the only instant there is, and no span exists to judge it against anyway.
      if (group.ts == null) group.ts = ts;
      if (!group.tool) group.tool = describeAction(action);
      if (!group.mark) { const mk = actionMark(action, log); if (mk) { group.mark = mk; group.markTs = cueTs; } }
      group._logs.push(log);
      continue;
    }

    // A traced action from a different turn must not be folded into the preceding tool merely
    // because the records are adjacent.
    if (action && group) closeGroup();

    if (action) {
      const actionType = (action.class || '').split('.').pop() || 'Device action';
      if (actionType === 'AssertCondition') {
        const cond = action.conditionDescription || '';
        // A failed assertion (`succeeded: false`) marks the step failed so it shows red, is the
        // timeline's default-selected step, and bubbles its group header to failed — matching the
        // legacy report. For a polled assertion the latest attempt's outcome wins.
        const aok = action.succeeded !== false;
        const aerr = aok ? null : (err || `Assertion failed: ${cond}`);
        const open = asserts.get(cond);
        const canFold = open && (!traceId || !open._trace || open._trace === traceId);
        if (canFold) { open.count++; open.ms += log.durationMs || 0; open.ok = aok; open.err = aerr; if (screenshotFile) open.screenshotFile = screenshotFile; if (viewHierarchy) adoptHierarchy(open, log, viewHierarchy, screenshotFile); if (viewport) open.viewport = viewport; open._logs.push(log); continue; }
        const row = { _trace: traceId, label: actionType, _logs: [log], tool: describeAction(action), args: actionArgsYaml(action), ms: log.durationMs || 0, ok: aok, err: aerr, screenshotFile, viewHierarchy, viewport, ts, count: 1, mark: actionMark(action, log) };
        out.push(row); asserts.set(cond, row); continue;
      }
      asserts = new Map();
      const sig = actionType + ':' + describeAction(action);
      const prev = out[out.length - 1];
      if (prev && prev._sig === sig && (!traceId || !prev._trace || prev._trace === traceId)) { prev.count = (prev.count || 1) + 1; prev.ms += log.durationMs || 0; if (screenshotFile) prev.screenshotFile = screenshotFile; if (viewHierarchy) adoptHierarchy(prev, log, viewHierarchy, screenshotFile); if (viewport) prev.viewport = viewport; prev._logs.push(log); continue; }
      out.push({ _sig: sig, _trace: traceId, _logs: [log], label: actionType, tool: describeAction(action), args: actionArgsYaml(action), ms: log.durationMs || 0, ok: true, err: null, screenshotFile, viewHierarchy, viewport, ts, count: 1, mark: actionMark(action, log) });
      continue;
    }

    if (promptText) {
      asserts = new Map(); closeGroup();
      const isObjective = cls === 'ObjectiveStartLog';
      if (isObjective) objective = promptText;
      // Each agent turn (TrailblazeLlmRequestLog) re-logs the active objective as its promptStep.
      // Repeating that text would be noise, but the CALL itself is a step of the run — the WASM
      // report shows one "LLM Request" child row per call inside its step, and that row is where
      // the transcript opens from — so the turn gets a row under the call's own label instead of
      // being dropped.
      // Deliberately screenshot-less: the request log carries its own set-of-mark image, and
      // passing it through would pull one more inlined screenshot into the report per LLM call —
      // measured at roughly double the embedded screenshot bytes on real sessions (+1MB on a
      // 615KB report), ~50x the transcript payload this feature adds. Like every other
      // screenshot-less row, it previews the next captured frame (the outcome of the tool this
      // call chose), and the call's own detail lives in the transcript the row opens.
      else if (promptText === objective && !err && llmAt != null) {
        out.push({ _trace: traceId, label: log.llmRequestLabel || 'LLM Request', _logs: [log], tool: log.modelName ? `llm · ${log.modelName}` : 'agent step', ms: log.durationMs || 0, ok: true, err: null, screenshotFile: null, viewHierarchy, viewport, ts, llm: llmAt });
        continue;
      }
      else if (promptText === objective && !err) continue;
      // `objective` marks the top-level trail steps (ObjectiveStartLog) so the timeline
      // can nest the tool calls / assertions that follow under their step. `trailhead` marks the
      // objective lowered from the trail's `trailhead:` (its step 0) — the DirectionStep.isTrailhead
      // flag rides through the ObjectiveStartLog's promptStep. `teardown` marks the teardown
      // objective the runner adds after the trail (DirectionStep.isTeardown), and `setup` the run's
      // device setup, the setup tool calls that run before the trailhead (DirectionStep.isSetup).
      const prow = { _trace: traceId, label: truncate(promptText, 120), _logs: [log], tool: log.modelName ? `llm · ${log.modelName}` : 'agent step', ms: log.durationMs || 0, ok: !err, err, screenshotFile, viewHierarchy, viewport, ts, objective: isObjective, trailhead: isObjective && log.promptStep?.isTrailhead === true, ...(isObjective && log.promptStep?.isTeardown === true ? { teardown: true } : {}), ...(isObjective && log.promptStep?.isSetup === true ? { setup: true } : {}), ...(llmAt != null ? { llm: llmAt } : {}) };
      out.push(prow);
      if (isObjective) objRow = prow;
      continue;
    }

    // A decision request is a model call of its own kind: one timeline row, opening the same
    // transcript view. Never a failed row: an engine error means the step went to the LLM instead,
    // and marking it failed would pull the run's failure anchor onto it.
    if (cls === 'TrailblazeDecisionRequestLog' && llmAt != null) {
      asserts = new Map(); closeGroup();
      const model = log.response?.model || log.request?.model || '?';
      out.push({ _trace: traceId, label: log.outcome ? `Decision · ${truncate(String(log.outcome), 100)}` : 'Decision request', _logs: [log], tool: `decision · ${model}`, ms: log.durationMs || 0, ok: true, err: null, screenshotFile: null, viewHierarchy: null, ts, llm: llmAt, decision: true });
      continue;
    }

    // An LLM-call log that carries no prompt text (e.g. a standalone MCP sampling call) still
    // surfaces as its own timeline row — every LLM call must be reachable from its step. Also
    // screenshot-less, for the embedded-bytes reason above. An McpSamplingLog is the one log
    // stamped AFTER its call (LocalLlmSamplingSource takes the clock once the completion is back),
    // so its row starts a duration earlier than its timestamp, like every other row starts at its
    // log's instant.
    if (llmAt != null) {
      asserts = new Map(); closeGroup();
      const rowTs = cls === 'McpSamplingLog' && ts != null ? ts - (log.durationMs || 0) : ts;
      out.push({ _trace: traceId, label: log.llmRequestLabel || (log.systemPrompt !== undefined ? 'MCP sampling' : 'LLM Request'), _logs: [log], tool: log.modelName ? `llm · ${log.modelName}` : 'agent step', ms: log.durationMs || 0, ok: !err, err, screenshotFile: null, viewHierarchy, ts: rowTs, llm: llmAt });
      continue;
    }

    // Terminal / failure snapshots (captureFinalScreenshot / captureFailureScreenshot) log a
    // TrailblazeSnapshotLog carrying a screenshotFile + displayName but no tool/action/prompt.
    // Without an explicit row they fall through every branch above and are dropped — so the state
    // after the final action (the tap's result) never shows in the timeline. Render it as its own
    // trailing cell so the run's end state is visible.
    if (cls === 'TrailblazeSnapshotLog' && screenshotFile) {
      asserts = new Map(); closeGroup();
      const label = log.displayName === 'final_screenshot' ? 'Final state'
        : log.displayName === 'failure_screenshot' ? 'Failure state'
        : (log.displayName || 'Snapshot');
      const endOfRun = log.displayName === 'final_screenshot' || log.displayName === 'failure_screenshot';
      out.push({ label, _logs: [log], tool: '', terminal: true, ...(endOfRun ? { endOfRun: true } : {}), ms: log.durationMs || 0, ok: log.displayName !== 'failure_screenshot', err: null, screenshotFile, viewHierarchy, ts });
      continue;
    }

    if (err) {
      asserts = new Map(); closeGroup();
      out.push({ label: 'Error', _logs: [log], tool: '', terminal: true, endOfRun: true, ms: 0, ok: false, err, screenshotFile, viewHierarchy, ts });
    }
  }
  closeGroup();
  assignTraceDevices(out);
  const started = logs.find((log) => logClass(log) === 'TrailblazeSessionStatusChangeLog'
    && String(log.sessionStatus?.class || '').split('.').pop() === 'Started')?.sessionStatus;
  if (out.length && started) {
    const configuration = nonEmptyName(started.selectedDeviceConfiguration);
    const classifiers = Array.isArray(started.trailblazeDeviceInfo?.classifiers)
      ? started.trailblazeDeviceInfo.classifiers.filter((value: unknown) => typeof value === 'string' && value.trim()) : [];
    if (configuration || classifiers.length) out[0].recordingSelection = {
      ...(configuration ? { configuration } : {}), ...(classifiers.length ? { classifiers } : {}),
    };
  }
  const sessionEndTs = completedSessionEnd(logs, out[0]);
  if (sessionEndTs != null) out[0].sessionEndTs = sessionEndTs;

  return out.map((r, idx) => {
    const { _sig, _trace, count, note, ...rest } = r;
    const children = toolChildren(r, condRefs);
    const params = children ? toolParams(r) : null;
    const withChildren = children ? { ...rest, children, ...(params ? { params } : {}) } : rest;
    const withTrace = _trace ? { ...withChildren, traceId: _trace } : withChildren;
    const withCount = count > 1 ? { ...withTrace, count } : withTrace;
    return note != null ? { ...withCount, note, i: idx + 1 } : { ...withCount, i: idx + 1 };
  });
}

// The binding a successful `switchDevice` log handed the session over to (its tool `name`, else the
// stamp the host wrote under the destination); null for any other log and for a failed handover,
// which never moved the session.
function switchDestination(l: any): string | null {
  if (!l || l.toolName !== 'switchDevice' || l.successful === false || (typeof l.errorMessage === 'string' && l.errorMessage)) return null;
  const raw = l.trailblazeTool && l.trailblazeTool.raw;
  return (raw && typeof raw.name === 'string' && raw.name) || (typeof l.deviceName === 'string' && l.deviceName) || null;
}

// Stamps each row of a multi-device session with the binding name of the device it acted on
// (TraceStep.device). Two signals exist in the folded log stream and neither alone covers it:
//  - a log's own `deviceName` — the binding name the host stamps when IT emits the log. Ground
//    truth where present, but most device-dispatched tool logs are written by the device, which
//    never learns its binding name, so they arrive null (TrailblazeToolLog.deviceName's KDoc).
//  - `switchDevice` handover rows — host-local by construction, so always logged, and stamped
//    with the DESTINATION binding (the log is written after the switch).
// Execution within a session is strictly sequential — one device is active at a time, and every
// change of active device is a switchDevice call — so walking rows in order attributes the rest:
// a row belongs to whichever device was active when it ran, and a handover row to its destination
// (the moment that device becomes active). A stamped name resynchronizes the walk wherever one
// appears, covering handovers that themselves went unlogged (the direct-MCP switch path).
// Rows before the first signal ran on the start device. They get the first name stamped before
// any handover (pre-handover, a stamp can only name the start device); failing that, in a
// two-device session, the name that is not the first handover's destination. A prefix neither
// rule can name stays unstamped, and a session with no signal at all is single-device: untouched.
function assignTraceDevices(rows: any[]): void {
  // A handover that failed never moved the session, and its log names a device that never became
  // active — so it carries no usable signal in either direction and is skipped outright.
  const failedSwitch = (l: any): boolean => l.toolName === 'switchDevice' && (l.successful === false || !!(typeof l.errorMessage === 'string' && l.errorMessage));
  const switchDestOf = (logs: any[]): string | null => {
    let dest: string | null = null;
    for (const l of logs) dest = switchDestination(l) || dest;
    return dest;
  };
  const stampOf = (logs: any[]): string | null => {
    for (const l of logs) if (l && typeof l.deviceName === 'string' && l.deviceName && !failedSwitch(l)) return l.deviceName;
    return null;
  };
  let active: string | null = null;
  let firstSwitchDest: string | null = null;
  let preSwitchStamp: string | null = null;
  const names: string[] = [];
  for (const r of rows) {
    const logs = r._logs || [];
    const dest = switchDestOf(logs);
    const stamped = dest || stampOf(logs);
    if (dest && !firstSwitchDest) firstSwitchDest = dest;
    if (stamped) {
      if (!firstSwitchDest && !preSwitchStamp) preSwitchStamp = stamped;
      active = stamped;
    }
    if (active != null) {
      r.device = active;
      if (names.indexOf(active) < 0) names.push(active);
    }
  }
  if (!names.length) return;
  const startName = preSwitchStamp
    || (names.length === 2 && firstSwitchDest ? names.filter((n) => n !== firstSwitchDest)[0] || null : null);
  if (!startName) return;
  for (const r of rows) {
    if (r.device != null) break;
    r.device = startName;
  }
}

// Every parameter of a composite tool call, unabridged. A composite (a scripted trailhead) is
// configured, not inferred — its arguments ARE its documentation — so the row lists all of them
// instead of the three-key crop summarizeToolArgs gives ordinary rows.
function toolParams(r: any): string[] | null {
  const log = (r._logs || [])[0];
  const raw = log && log.trailblazeTool && log.trailblazeTool.raw && typeof log.trailblazeTool.raw === 'object' ? log.trailblazeTool.raw : null;
  if (!raw) return null;
  const skip = { reason: 1, reasoning: 1 };
  const out = Object.keys(raw)
    .filter((k) => !skip[k] && raw[k] != null)
    .map((k) => `${k}=${typeof raw[k] === 'object' ? JSON.stringify(raw[k]) : String(raw[k])}`);
  return out.length ? out : null;
}

// Every tool call this row stands for besides the one it is labelled with, from two sources:
// the `executableTools` a DelegatingTrailblazeToolLog expanded into (e.g. `tap` on a ref
// resolving to `tapOnElementBySelector`), and the sibling tool logs the traceId fold merged in.
// Both are already collapsed into this single row, so surfacing them as expandable children is
// what makes "this step ran those tools" followable. Returns null for a row that really did stand
// for one tool (primitives, scripted host-side tools calling backend APIs directly, raw actions).
/**
 * Lift the machine-readable code off a structured tool-error payload (`TrailblazeToolLog.errorPayload`).
 * TS twin of the Kotlin `failureCodeOf`: an object payload's top-level string `code`, nothing else —
 * non-object payloads, missing `code`, and non-string `code` values all yield null.
 */
function errorCodeOf(payload: any): string | null {
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) return null;
  return typeof payload.code === 'string' ? payload.code : null;
}

// The captures among `logs` that have no screenshot, by the id their log was stamped with as it was
// emitted (a capture with a screenshot is found by that instead). The Strings tab links such a
// capture's strings to its Timeline row with these.
function screenshotlessCaptureIds(logs: TrailblazeLogRecord[]): string[] {
  const ids: string[] = [];
  for (const l of logs) {
    if (l && !l.screenshotFile && typeof l.captureId === 'string' && l.captureId && ids.indexOf(l.captureId) < 0) ids.push(l.captureId);
  }
  return ids;
}

// A folded action row takes each repeat's hierarchy, and the picture goes with it: a repeat with
// no screenshot but a capture id shows that capture's video frame, not an earlier repeat's JPEG.
function adoptHierarchy(row: RawTraceRow, log: TrailblazeLogRecord, viewHierarchy: unknown, screenshotFile: string | null): void {
  row.viewHierarchy = viewHierarchy;
  row._shotCapture = log.captureId;
  if (!screenshotFile && typeof log.captureId === 'string' && log.captureId) row.screenshotFile = null;
}

// A row's picture is its first capture id (see captureShotFile). A folded action row keeps its
// LAST log's hierarchy, so the capture that hierarchy came from goes first, and the frame shown
// is the page the tree describes.
function pictureFirst(ids: string[], shotCapture: unknown): string[] {
  const at = typeof shotCapture === 'string' ? ids.indexOf(shotCapture) : -1;
  return at > 0 ? [ids[at], ...ids.slice(0, at), ...ids.slice(at + 1)] : ids;
}

function toolChildren(r: any, condRefs?: Map<TrailblazeLogRecord, string[]>): TraceChild[] | null {
  const logs: any[] = r._logs || [];
  const isDelegating = (l: any) => logClass(l) === 'DelegatingTrailblazeToolLog';
  // A traceId is allocated per LLM request (one turn's tool batch), not per objective, so an
  // objective spanning several turns folds into several of these rows — each row is one turn.
  // Only a TrailblazeToolLog is an executed tool: MCP request/response and agent-iteration logs
  // share the row's id and name, so keying off "anything with a toolName" nests the row under itself.
  const isExecuted = (l: any) => logClass(l) === 'TrailblazeToolLog';
  // A dispatch's own capture: its log's screenshotFile when present, else the first frame among
  // the folded logs in its span (after it, up to the next executed tool) — the device logs the
  // driver action inside the tool that dispatched it, so a span's frame/action belong to that
  // dispatch. The action also supplies the tap/swipe overlay for the child's frame. This is what
  // lets a folded batch show EVERY interaction's screenshot (the row itself keeps only the first).
  const executedAt = logs.map((l, i) => (i > 0 && l && isExecuted(l) ? i : -1)).filter((i) => i >= 0);
  const spanCapture = (from: number): { screenshotFile: string | null; shotEndTs: number | null; mark: ActionMark | null; markTs: number | null; captureIds: string[] } => {
    const to = executedAt.find((j) => j > from) ?? logs.length;
    const captureIds = screenshotlessCaptureIds(logs.slice(from, to));
    let screenshotFile = (logs[from] && logs[from].screenshotFile) || null;
    // The dispatch's own record is the host-clock span its folded driver records must fall inside.
    const spanStart = logs[from] && logs[from].timestamp ? Date.parse(logs[from].timestamp) : null;
    const span = { start: spanStart, end: spanStart == null || !Number.isFinite(spanStart) ? null : spanStart + ((logs[from] && logs[from].durationMs) || 0) };
    let shotEndTs = screenshotFile ? captureEndTs([logs[from]], screenshotFile, span) : null;
    if (!screenshotFile && captureIds.length) shotEndTs = captureEndTs(logs.slice(from, to), null, span, captureIds[0]);
    let mark: ActionMark | null = null;
    let markTs: number | null = null;
    for (let j = from + 1; j < to && !(screenshotFile && mark); j++) {
      const l = logs[j];
      if (!l) continue;
      if (!screenshotFile && l.screenshotFile) { screenshotFile = l.screenshotFile; shotEndTs = captureEndTs([l], screenshotFile, span); }
      const action = logClass(l) === 'MaestroDriverLog' ? l.action : null;
      if (!mark && action) {
        mark = actionMark(action, l);
        // The instant the driver acted, as the row's own markTs is: a dispatch that waited before
        // acting would otherwise draw its tap at its start.
        const at = mark && l.timestamp ? Date.parse(l.timestamp) : NaN;
        if (mark) markTs = actedBeforeTool.has(l) && Number.isFinite(at) ? at : sameClockCueTs(span.start, span.end, Number.isFinite(at) ? at : null);
      }
    }
    return { screenshotFile, shotEndTs, mark, markTs, captureIds };
  };
  const executed = logs
    .map((l, i) => ({ l, i }))
    .filter(({ l, i }) => i > 0 && l && isExecuted(l))
    .map(({ l, i }) => ({ i, label: String(l.toolName), tool: toolDetail(l).summary, note: timelineReasoningByLog.get(l) || null, sig: JSON.stringify((l.trailblazeTool && l.trailblazeTool.raw) ?? null), ms: l.durationMs || 0, ts: l.timestamp ? Date.parse(l.timestamp) : null, ok: l.successful !== false, err: l.successful === false ? (typeof l.errorMessage === 'string' && l.errorMessage) || (typeof l.exceptionMessage === 'string' && l.exceptionMessage) || null : null, code: l.successful === false ? errorCodeOf(l.errorPayload) : null, switchTo: switchDestination(l), result: l.resultSummary == null ? null : String(l.resultSummary), args: toolArgsYaml(l.toolName, l.trailblazeTool && l.trailblazeTool.raw), ...recordedVariableRefs(l, condRefs), ...recordedLinkNavigation(l), topLevel: l.isTopLevelToolCall === true, branch: isConditionalTool(String(l.toolName)) ? conditionalBranchVerdict(l.resultSummary) : undefined, nestedBranches: isConditionalTool(String(l.toolName)) ? conditionalNestedBranchVerdicts(l.resultSummary) : undefined, _logs: [l], ...spanCapture(i) }));
  // A delegating log is a dispatch wrapper, not a step: it declares executors the device then logs
  // itself under the same traceId. Keep executed records; surface a declaration only to fill in an
  // executor that never logged — matched to its executor by name AND raw args (`sig`, not the
  // display summary, which truncates and can collide) and by remaining count, so a repeated
  // primitive with one unlogged dispatch still shows the missing call.
  const key = (c: { label: string; sig: string }) => JSON.stringify([c.label, c.sig]);
  const unmatched = new Map<string, number>();
  // Seed logs[0]'s own identity (excluded from `executed` by the i>0 filter) so only a wrapper
  // re-declaring exactly it is absorbed — a separate same-named dispatch with other args still shows.
  const rootIdentity = { label: String((logs[0] && logs[0].toolName) || r.label || ''), sig: JSON.stringify((logs[0] && logs[0].trailblazeTool && logs[0].trailblazeTool.raw) ?? null) };
  unmatched.set(key(rootIdentity), (unmatched.get(key(rootIdentity)) || 0) + 1);
  for (const c of executed) unmatched.set(key(c), (unmatched.get(key(c)) || 0) + 1);
  const declared: Array<{ i: number; label: string; tool: string; note: string | null; sig: string; ms: number | null; ts: number | null; ok: boolean; err: string | null; code: string | null; result: string | null; args: string | null; variableRefs?: string[]; opensLink?: true; topLevel?: boolean; branch?: 'then' | 'else'; nestedBranches?: Array<'then' | 'else'>; screenshotFile: string | null; mark: ActionMark | null; markTs?: number | null; switchTo?: string | null; captureIds?: string[]; _logs: TrailblazeLogRecord[] }> = [];
  logs.forEach((l, i) => {
    if (!isDelegating(l)) return;
    for (const e of (Array.isArray(l.executableTools) ? l.executableTools : [])) {
      // Declared-but-never-logged dispatches carry their declared args but no capture (a null ms
      // already means "never logged"; a frame from the wrapper's span would be a guess).
      const c = { i, label: (e && e.toolName) || '', tool: summarizeToolArgs((e && e.raw) || {}, {}), note: null, sig: JSON.stringify((e && e.raw) ?? null), ms: null, ts: null, ok: true, err: null, code: null, result: null, args: toolArgsYaml(e && e.toolName, e && e.raw), screenshotFile: null, mark: null, _logs: [] };
      if (!c.label) continue;
      const n = unmatched.get(key(c)) || 0;
      if (n > 0) { unmatched.set(key(c), n - 1); continue; }
      declared.push(c);
    }
  });
  // Order by log position so children read in dispatch order, not declarations-first. Then fold
  // consecutive identical dispatches into one ×N child with the durations summed — a composite
  // trailhead tool (a scripted UI sign-in) dispatches the same primitive dozens of times in a row,
  // and N identical lines hide the one that matters. Only same-outcome runs fold, so a failed
  // dispatch never disappears into a green ×N. The fold compares the raw args (`sig`), not the
  // lossy display summary, so two dispatches whose differences were truncated away stay separate;
  // it also requires matching ms-nullity so an executed dispatch never folds into a declared-only
  // one (whose null ms means "never logged", not "took 0ms").
  const ordered = [...executed, ...declared].sort((a, b) => a.i - b.i);
  const kids: TraceChild[] = [];
  let prevSig = '';
  for (const c of ordered) {
    const prev = kids[kids.length - 1];
    if (prev && prev.label === c.label && prev.tool === c.tool && prev.note === c.note && prev.ok === c.ok && !!prev.topLevel === !!c.topLevel && prev.branch === c.branch && JSON.stringify(prev.nestedBranches) === JSON.stringify(c.nestedBranches) && prevSig === c.sig && JSON.stringify(prev.variableRefs) === JSON.stringify(c.variableRefs) && (prev.ms == null) === (c.ms == null)) {
      prev.count = (prev.count || 1) + 1;
      if (c.ms != null) prev.ms = (prev.ms || 0) + c.ms;
      if (prev.result !== c.result) { prev.result = null; prev.resultVaries = true; }
      if (c._logs && c._logs.length) prev._logs = [...(prev._logs || []), ...c._logs];
      if (c.captureIds && c.captureIds.length) prev.captureIds = [...(prev.captureIds || []), ...c.captureIds];
      continue;
    }
    // A ×N fold keeps the FIRST member's ts (set here, never advanced above) — the instant the
    // folded sequence began, which is what playback schedules its one entry on.
    kids.push({ ...(c.topLevel ? { topLevel: true } : {}), ...(c.branch ? { branch: c.branch } : {}), ...(c.nestedBranches?.length ? { nestedBranches: c.nestedBranches } : {}), label: c.label, tool: c.tool, note: c.note ?? null, ms: c.ms, ts: c.ts ?? null, ok: c.ok, err: c.err ?? null, code: c.code ?? null, result: c.result ?? null, resultVaries: false, count: 1, args: c.args ?? null, ...(c.variableRefs?.length ? { variableRefs: c.variableRefs } : {}), ...(c.opensLink ? { opensLink: true as const } : {}), screenshotFile: c.screenshotFile ?? null, ...((c.screenshotFile || c.captureIds?.length) && (c as any).shotEndTs != null ? { shotEndTs: (c as any).shotEndTs } : {}), mark: c.mark ?? null, ...(c.markTs != null && c.markTs !== c.ts ? { markTs: c.markTs } : {}), ...(c.switchTo ? { switchTo: c.switchTo } : {}), ...(c.captureIds && c.captureIds.length ? { captureIds: c.captureIds } : {}), _logs: c._logs || [] });
    prevSig = c.sig;
  }
  return kids.length ? kids : null;
}

// The report-time annotation for a device action: a tap/long-press point, a swipe vector, or an
// assertion marker — in device-pixel coordinates (dw×dh = the screenshot's natural size). The viewer
// overlays it on the step's screenshot scaled by ratio. Returns null when there are no coordinates
// (e.g. a keypress) or no device dimensions to scale against. Set-of-mark numbered boxes are NOT
// here — those are baked into the screenshot pixels at capture time.
// The smallest element in the capture's tree centered on a point: the one a visibility assertion
// found there. The screen may have moved on by the time the tree was read, so a point nothing is
// centered on has no box.
function boundsAt(tree: any, x: number, y: number): MarkBox | null {
  let best: MarkBox | null = null;
  const area = (b: MarkBox) => (b.right - b.left) * (b.bottom - b.top);
  const stack = tree ? [tree] : [];
  while (stack.length) {
    const node = stack.pop();
    const b = node && node.bounds;
    if (b && [b.left, b.top, b.right, b.bottom].every((v) => typeof v === 'number' && Number.isFinite(v))
      && Math.abs((b.left + b.right) / 2 - x) <= 1 && Math.abs((b.top + b.bottom) / 2 - y) <= 1 && area(b) > 0 && (!best || area(b) < area(best))) {
      best = { left: b.left, top: b.top, right: b.right, bottom: b.bottom };
    }
    if (node && Array.isArray(node.children)) stack.push(...node.children);
  }
  return best;
}

function actionMark(action: any, log: TrailblazeLogRecord): ActionMark | null {
  if (!action) return null;
  // Geometry lands in SVG/HTML attributes and arithmetic; a NaN, Infinity or numeric string from a
  // malformed log would corrupt both, so only finite numbers count as coordinates.
  const num = (value: unknown) => typeof value === 'number' && Number.isFinite(value) ? value : null;
  const dw = num(log.deviceWidth);
  const dh = num(log.deviceHeight);
  if (!dw || !dh) return null;
  const kind = (action.class || '').split('.').pop() || '';
  if (kind === 'Swipe') {
    const x1 = num(action.startX); const y1 = num(action.startY);
    const x2 = num(action.endX); const y2 = num(action.endY);
    if (x1 == null || y1 == null || x2 == null || y2 == null) return null;
    return { kind: 'swipe', x1, y1, x2, y2, dw, dh };
  }
  const x = num(action.x); const y = num(action.y);
  if (x == null || y == null) return null;
  if (kind === 'AssertCondition') {
    // A not-visible check's point is the screen's center, not something it found.
    const found = action.isVisible === true && action.succeeded !== false;
    const box = found ? boundsAt((log as any).trailblazeNodeTree, x, y) : null;
    return { kind: 'assert', x, y, dw, dh, ok: action.succeeded !== false, ...(action.isVisible === false ? { visible: false as const } : {}), ...(box ? { box } : {}) };
  }
  return { kind: 'tap', x, y, dw, dh };
}

function describeAction(action: any): string {
  if (!action) return '';
  const parts = [];
  if (action.x != null && action.y != null) parts.push(`(${action.x}, ${action.y})`);
  if (action.text) parts.push(`"${truncate(action.text, 30)}"`);
  if (action.conditionDescription) parts.push(truncate(action.conditionDescription, 40));
  if (action.appId) parts.push(action.appId);
  if (action.selector) parts.push(truncate(JSON.stringify(action.selector), 40));
  return parts.join(' ');
}

function parseLlmResponse(resp: unknown): LlmResponsePart[] {
  if (!Array.isArray(resp)) return [];
  const out: LlmResponsePart[] = [];
  for (const msg of resp) {
    for (const part of (msg.parts || [])) {
      const cls = String(part.class || '');
      if (cls.endsWith('Tool.Call')) {
        let args = part.args;
        let reasoning = null;
        try {
          const parsed = JSON.parse(part.args);
          reasoning = parsed.reasoning || parsed.reason || null;
          if (reasoning) { delete parsed.reasoning; delete parsed.reason; }
          args = JSON.stringify(parsed, null, 2);
        } catch (e) { }
        out.push({ kind: 'tool', tool: part.tool, args, reasoning });
      } else if (part.text || part.content) {
        out.push({ kind: 'text', text: part.text || part.content });
      }
    }
  }
  return out;
}

// ─────────────────────────────────────────────────────────────────────────────
// Input-token composition.
//
// Source of truth: the per-request LlmInputTokenBreakdown that LlmTokenBreakdownEstimator
// .estimateBreakdown (trailblaze-models, xyz.block.trailblaze.llm.LlmTokenBreakdownEstimator)
// computed at agent runtime and stored on the log's llmRequestUsageAndCost. Extraction embeds
// those numbers as a small `comp` object — never the messages themselves. When a log predates
// the stored breakdown, the math is re-run here over the log's flattened llmMessages
// ({role, message}) + toolOptions.
// ─────────────────────────────────────────────────────────────────────────────

const LLM_COMP_CHARS_PER_TOKEN = 4;
// ImageTokenFormula.DEFAULT_ESTIMATE — the flat per-image token estimate used when no image
// dimensions / provider formula are available (the stored breakdown already applied the model's
// real formula at runtime; this constant only serves the extraction-time fallback).
const LLM_COMP_TOKENS_PER_IMAGE = 765;
// JSON structure overhead the Kotlin estimator charges per tool descriptor.
const LLM_COMP_TOOL_OVERHEAD_CHARS = 200;

// Port of LlmTokenBreakdownEstimator.estimateBreakdown over the log's flattened message shape.
// Roles are the TrailblazeLlmMessage vocabulary ("system" | "user" | "assistant" | "tool_use" |
// "tool_result" — TrailblazeLogger.toTrailblazeLlmMessages flattens Koog messages so tool
// calls/results become their own entries). Character counts are categorized (system prompts /
// initial-phase user prompts / tool descriptors), converted at ~4 chars per token, images
// estimated flat, then everything is scaled so the categories sum to the LLM-reported input
// total, with the rounding remainder folded into tools (the largest category). Returns null when
// there is nothing to estimate from (no messages) or no reported input total to distribute
// (matching the runtime, which only computes a breakdown when inputTokens > 0).
function estimateLlmComp(
  messages: unknown[] | null | undefined,
  toolOptions: unknown[] | null | undefined,
  totalInputTokens: number | null | undefined,
): LlmComp | null {
  const msgs: any[] = Array.isArray(messages) ? messages : [];
  const tools: any[] = Array.isArray(toolOptions) ? toolOptions : [];
  const total = Number(totalInputTokens);
  if (!msgs.length || !(total > 0)) return null;
  let systemChars = 0, userChars = 0, imageCount = 0, systemCount = 0, userCount = 0;
  let initialPhase = true, seenFirstUser = false;
  for (const m of msgs) {
    const role = String((m && m.role) || '').toLowerCase();
    const text = m && typeof m.message === 'string' ? m.message : '';
    if (role === 'system') { systemCount++; systemChars += text.length; continue; }
    if (role === 'user') {
      userCount++;
      // The flattened log renders an image attachment as an "- Image (…)" inventory line
      // (TrailblazeLogger); those lines are the only image signal left in this shape.
      imageCount += (text.match(/^- Image \(/gm) || []).length;
      if (initialPhase) {
        userChars += text.length;
        if (!seenFirstUser) seenFirstUser = true;
        // The authored prompt ends at the first user turn carrying a view-hierarchy dump.
        else if (text.indexOf('view_hierarchy') >= 0 || text.indexOf('ViewHierarchy') >= 0) initialPhase = false;
      }
      continue;
    }
    // assistant / tool_use / tool_result: conversation history has begun — later user turns are
    // per-turn screen state, so (matching the Kotlin) their chars are NOT counted as user prompt.
    if (role === 'assistant' || role === 'tool_use' || role === 'tool_result') initialPhase = false;
  }
  const toolChars = tools.reduce(
    (n, t) => n + String((t && t.name) || '').length + String((t && t.description) || '').length + LLM_COMP_TOOL_OVERHEAD_CHARS,
    0,
  );
  const estimatedTextTokens = Math.trunc((systemChars + userChars + toolChars) / LLM_COMP_CHARS_PER_TOKEN);
  const estimatedImageTokens = imageCount * LLM_COMP_TOKENS_PER_IMAGE;
  const totalEstimated = estimatedTextTokens + estimatedImageTokens;
  const scale = totalEstimated > 0 ? total / totalEstimated : 1;
  const system = Math.trunc((systemChars / LLM_COMP_CHARS_PER_TOKEN) * scale);
  const user = Math.trunc((userChars / LLM_COMP_CHARS_PER_TOKEN) * scale);
  let toolTokens = Math.trunc((toolChars / LLM_COMP_CHARS_PER_TOKEN) * scale);
  const images = Math.trunc(estimatedImageTokens * scale);
  // Remainder fold, clamped at zero: when the measured chars over-estimate the reported total (a
  // standalone MCP-sampling call, whose tool descriptors dominate a short prompt) the raw fold goes
  // negative, and a negative category renders as a legend number the bar can't draw.
  toolTokens = Math.max(0, toolTokens + (total - (system + user + toolTokens + images)));
  return {
    system, user, tools: toolTokens, images,
    systemCount, userCount, toolsCount: tools.length, imagesCount: imageCount,
    est: system + user + toolTokens + images,
  };
}

// The runtime-computed breakdown stored on the log when present (exact parity with the numbers
// the WASM report rendered), else the extraction-time estimate above. `est` mirrors the Kotlin
// totalEstimatedTokens getter (a computed property, so it is never in the serialized log).
function llmCompOf(usage: any, messages: unknown[] | null | undefined, toolOptions: unknown[] | null | undefined): LlmComp | null {
  const b = usage && usage.inputTokenBreakdown;
  if (b) {
    const tokens = (c: any) => Number((c && c.tokens) || 0);
    const count = (c: any) => Number((c && c.count) || 0);
    const system = tokens(b.systemPrompt), user = tokens(b.userPrompt), tools = tokens(b.toolDescriptors), images = tokens(b.images);
    return {
      system, user, tools, images,
      systemCount: count(b.systemPrompt), userCount: count(b.userPrompt), toolsCount: count(b.toolDescriptors), imagesCount: count(b.images),
      est: system + user + tools + images,
    };
  }
  return estimateLlmComp(messages, toolOptions, usage ? usage.inputTokens : null);
}

// Port of LlmRequestUsageAndCost.cacheSavings: what this call's cached input reads would have
// cost at the full input rate minus what they cost at the cached rate. 0 when nothing was cached
// or the log carries no pricing; an absent cached rate defaults to the full rate (no discount),
// matching the Kotlin model default.
function llmCacheSavings(usage: any): number {
  const cached = Number((usage && usage.cacheReadInputTokens) || 0);
  if (!(cached > 0)) return 0;
  const model = (usage && usage.trailblazeLlmModel) || {};
  const fullRate = Number(model.inputCostPerOneMillionTokens);
  if (!Number.isFinite(fullRate)) return 0;
  const cachedRate = model.cachedInputCostPerOneMillionTokens == null ? fullRate : Number(model.cachedInputCostPerOneMillionTokens);
  return (cached * fullRate) / 1_000_000 - (cached * cachedRate) / 1_000_000;
}

// An LLM request no model answered: a client that settles some requests itself (from a decision it
// logged separately, or by a fixed rule in the framework) marks its response's metadata under this
// key (the Kotlin AnsweredWithoutLlm). Nothing went to a model, so the report shows no row for it:
// the model-call list and the timeline hold only calls that reached a model, and the decision that
// answered it has its own row. Both extractors skip it the same way, so trace-row `llm` indexes
// still line up.
const ANSWERED_BY_KEY = 'trailblaze.answeredBy';
function answeredWithoutModel(log: TrailblazeLogRecord): boolean {
  if (!(log && (log.llmMessages || log.llmResponse))) return false;
  const parts = Array.isArray(log.llmResponse) ? log.llmResponse : [];
  return parts.some((r) => { const v = r && r.metaInfo && r.metaInfo.metadata && r.metaInfo.metadata[ANSWERED_BY_KEY]; return typeof v === 'string' && v !== ''; });
}

function extractLlmLogs(rawLogs: TrailblazeLogRecord[]): RawLlmRow[] {
  const logs = normalizedToHostClock(rawLogs || []); // same one-clock rule as extractTrace
  const rows: RawLlmRow[] = [];
  // Total cost the usage object reports. The logs carry promptCost + completionCost (per-request),
  // not a precomputed totalCost; sum them so the viewer's cost totals match computeUsageSummary
  // ($promptCost + $completionCost per call) instead of showing ~$0.
  const costOf = (u) => {
    if (!u) return null;
    if (u.totalCost != null) return u.totalCost;
    if (u.promptCost != null || u.completionCost != null) return (u.promptCost || 0) + (u.completionCost || 0);
    return null;
  };
  // The SAME LLM call is logged twice in the MCP-sampling agent path: once as a TrailblazeLlmRequestLog
  // (llmMessages/llmResponse) and once as an McpSamplingLog (usageAndCost + systemPrompt), sharing a
  // traceId. Count the request log (matching computeUsageSummary) and skip the paired sampling entry so
  // call counts, tokens, and cost aren't doubled. Precompute the request traceIds so the dedup is
  // order-independent; a sampling log with no paired request (pure-MCP session) is still counted.
  const requestTraceIds = new Set(
    logs.filter((l) => (l.llmMessages || l.llmResponse) && l.traceId).map((l) => l.traceId),
  );
  // Parity anchor: TrailblazeToolCatalog.resolveToolOptions (trailblaze-models). Tool descriptors
  // are written once per session as a TrailblazeToolCatalogLog and referenced by toolCatalogId,
  // so reading log.toolOptions directly reports "no tools offered" on every current session and
  // estimateLlmComp below would size the tool-definition slice of the prompt at zero.
  // Requires a non-empty descriptor list, so only a catalog log can populate this — a request log
  // carries a toolCatalogId too, and its inline field is empty by construction.
  const toolCatalogs = new Map(
    logs
      .filter((l) => l.toolCatalogId && Array.isArray(l.toolOptions) && l.toolOptions.length)
      .map((l) => [l.toolCatalogId, l.toolOptions]),
  );
  // Empty (not the legacy inline field) when a referenced catalog is missing, which is what a
  // partial session looks like — "unknown", and the same thing the Kotlin resolver returns.
  const toolOptionsOf = (log) =>
    (log.toolCatalogId ? toolCatalogs.get(log.toolCatalogId) || [] : log.toolOptions);
  // The provider half of the repo's canonical `<provider id>/<model id>` LLM identity (the form
  // `trailblaze config` prints, TrailCommand's "Using LLM:" line uses, and workspace LLM config
  // keys models under). It rides on the log's TrailblazeLlmModel.trailblazeLlmProvider; a log that
  // only carries a bare model name (older payload, or a modelName-only log) has no provider, and
  // nothing recoverable — the built-in catalog is not part of the report payload, and inferring a
  // provider from a model id would be a guess presented as fact. Those render as the bare model id.
  const providerOf = (...candidates) => {
    for (const c of candidates) {
      const id = c?.trailblazeLlmProvider?.id;
      if (typeof id === 'string' && id) return id;
    }
    return null;
  };
  for (const log of logs) {
    if (answeredWithoutModel(log)) continue;
    if (logClass(log) === 'TrailblazeDecisionRequestLog') {
      rows.push(decisionLlmRow(log));
      continue;
    }
    if (log.llmMessages || log.llmResponse) {
      const u = log.llmRequestUsageAndCost;
      const model = (u?.trailblazeLlmModel?.modelId)
        || (log.trailblazeLlmModel?.modelId)
        || log.modelName
        || '?';
      rows.push({
        model,
        traceId: typeof log.traceId === 'string' ? log.traceId : null,
        provider: providerOf(u?.trailblazeLlmModel, log.trailblazeLlmModel),
        inputTokens: u?.inputTokens ?? null,
        outputTokens: u?.outputTokens ?? null,
        cacheReadTokens: u?.cacheReadInputTokens ?? 0,
        promptCost: u?.promptCost ?? null,
        completionCost: u?.completionCost ?? null,
        cacheSavings: llmCacheSavings(u),
        comp: llmCompOf(u, log.llmMessages, toolOptionsOf(log)),
        totalCost: costOf(u),
        messages: log.llmMessages || [],
        response: parseLlmResponse(log.llmResponse),
        durationMs: log.durationMs || 0,
        label: log.llmRequestLabel || 'LLM Request',
        instructions: log.instructions || null,
        startedAt: typeof log.timestamp === 'string' && !isNaN(Date.parse(log.timestamp)) ? Date.parse(log.timestamp) : null,
      });
    }
    if (log.usageAndCost && log.systemPrompt !== undefined) {
      if (log.traceId && requestTraceIds.has(log.traceId)) continue; // paired duplicate of a request log
      const u = log.usageAndCost;
      const model = (u?.trailblazeLlmModel?.modelId) || log.modelName || '?';
      const provider = providerOf(u?.trailblazeLlmModel);
      // A standalone sampling log has no llmMessages, but its prompt fields carry the same
      // composition signal — synthesize them in the flattened message shape estimateLlmComp
      // reads (an "- Image (…)" inventory line stands in for the included screenshot), so these
      // calls get a composition estimate instead of em-dashes when no breakdown was stored.
      const samplingMessages = [
        ...(typeof log.systemPrompt === 'string' && log.systemPrompt ? [{ role: 'system', message: log.systemPrompt }] : []),
        // Emit the user entry when there's a user message OR a screenshot — an empty user message
        // with includedScreenshot still carries the image signal.
        ...((typeof log.userMessage === 'string' && log.userMessage) || log.includedScreenshot
          ? [{ role: 'user', message: (typeof log.userMessage === 'string' ? log.userMessage : '') + (log.includedScreenshot ? '\n\nAttachments:\n- Image (screenshot)' : '') }]
          : []),
      ];
      rows.push({
        model,
        traceId: typeof log.traceId === 'string' ? log.traceId : null,
        provider,
        inputTokens: u?.inputTokens ?? null,
        outputTokens: u?.outputTokens ?? null,
        cacheReadTokens: u?.cacheReadInputTokens ?? 0,
        promptCost: u?.promptCost ?? null,
        completionCost: u?.completionCost ?? null,
        cacheSavings: llmCacheSavings(u),
        comp: llmCompOf(u, samplingMessages, []),
        totalCost: costOf(u),
        messages: [],
        durationMs: log.durationMs || 0,
        label: 'MCP Sampling',
        instructions: log.userMessage || null,
      });
    }
  }
  return rows;
}

// A decision request (TrailblazeDecisionRequestLog) as a row of the session's model-call list, so
// the LLM tab and transcript show it beside the LLM calls it replaced or handed off to. Its request
// and response are the decision contract's bodies; the transcript renders them as turns: the state,
// each question with its options followed by its answer (a probability bar per option), and what
// the caller did with them. Cost is the engine's own price for the answer, when it logged one.
function decisionLlmRow(log: TrailblazeLogRecord): RawLlmRow {
  const request = log.request || {};
  const response = log.response || null;
  const questions = request.questions && typeof request.questions === 'object' ? request.questions : {};
  const answers = response && response.answers && typeof response.answers === 'object' ? response.answers : {};
  const state = typeof request.state === 'string' ? request.state : JSON.stringify(request.state ?? '', null, 2);
  const num = (v) => (typeof v === 'number' && isFinite(v) ? v : null);
  const fixed = (v) => (num(v) == null ? '?' : v.toFixed(2));
  // 16 cells keeps a 16-option answer under the transcript's collapse length, so it reads open.
  const bar = (p) => '█'.repeat(Math.round(Math.max(0, Math.min(1, num(p) ?? 0)) * 16)).padEnd(16, '·');
  const optionsOf = (q) => {
    const c = q && q.criteria;
    if (q && q.type === 'score' && Array.isArray(c)) return c.map((text, i) => [String(i), String(text)]);
    if (c && typeof c === 'object' && !Array.isArray(c)) return Object.entries(c).map(([k, v]) => [k, String(v)]);
    return q && q.type === 'noul' ? [['true', 'Yes'], ['false', 'No']] : [];
  };
  const questionText = (key, q) => {
    const opts = optionsOf(q);
    return `Question "${key}" (${q?.type || '?'})\n${q?.instructions || ''}${opts.length ? `\n\n${opts.map(([id, text]) => `- ${id}: ${text}`).join('\n')}` : ''}`;
  };
  const answerText = (key, q, a) => {
    if (!a) return `${key}: no answer`;
    if (a.type === 'noul') {
      const yes = num(a.noul);
      return `${key}: yes ${fixed(yes)}\n  yes  ${bar(yes)} ${fixed(yes)}\n  no   ${bar(yes == null ? null : 1 - yes)} ${fixed(yes == null ? null : 1 - yes)}`;
    }
    const probs = a.probabilities && typeof a.probabilities === 'object' ? a.probabilities : {};
    const ids = optionsOf(q).map(([id]) => id);
    Object.keys(probs).forEach((id) => { if (!ids.includes(id)) ids.push(id); });
    const width = Math.max(4, ...ids.map((id) => id.length));
    const picked = a.type === 'score' ? `score ${fixed(a.score)}` : String(a.choice ?? '?');
    return `${key}: ${picked} · confidence ${fixed(a.confidence)}\n${ids.map((id) => `  ${id.padEnd(width)}  ${bar(probs[id])} ${fixed(probs[id] ?? 0)}`).join('\n')}`;
  };
  const keys = Object.keys(questions);
  // Each question is followed by its own answer, so the transcript reads as question and answer
  // pairs; a failed request lists the questions, then says why nothing was answered.
  const messages = [
    { role: 'user', message: `State\n\n${state}` },
    ...keys.flatMap((key) => [
      { role: 'user', message: questionText(key, questions[key]) },
      ...(response ? [{ role: 'answer', message: answerText(key, questions[key], answers[key]) }] : []),
    ]),
    ...(response ? [] : [{ role: 'answer', message: `No answers: ${log.errorMessage || 'the engine failed'}` }]),
    ...(log.outcome ? [{ role: 'system', message: `Outcome: ${log.outcome}` }] : []),
  ];
  const summary = keys.map((key) => {
    const a = answers[key];
    if (!a) return `${key}=?`;
    if (a.type === 'noul') return `${key}=yes ${fixed(a.noul)}`;
    if (a.type === 'score') return `${key}=${fixed(a.score)}`;
    const p = a.probabilities && a.choice != null ? a.probabilities[a.choice] : null;
    return `${key}=${a.choice ?? '?'} ${fixed(p)}`;
  }).join(' · ');
  const usage = response && response.usage;
  const cost = log.cost && typeof log.cost === 'object' ? log.cost : null;
  const inputCost = num(cost?.inputCost);
  const outputCost = num(cost?.outputCost);
  return {
    model: (response && response.model) || request.model || '?',
    traceId: typeof log.traceId === 'string' ? log.traceId : null,
    provider: typeof log.engine === 'string' && log.engine ? log.engine : null,
    inputTokens: num(usage?.input_tokens),
    outputTokens: num(usage?.output_tokens),
    cacheReadTokens: 0,
    promptCost: inputCost,
    completionCost: outputCost,
    cacheSavings: 0,
    comp: null,
    totalCost: inputCost != null && outputCost != null ? inputCost + outputCost : null,
    messages,
    response: [{ kind: 'text', text: response ? summary : `error: ${log.errorMessage || 'engine failed'}` }],
    durationMs: log.durationMs || 0,
    label: 'Decision request',
    instructions: null,
    startedAt: typeof log.timestamp === 'string' && !isNaN(Date.parse(log.timestamp)) ? Date.parse(log.timestamp) : null,
    kind: 'decision',
    outcome: typeof log.outcome === 'string' ? log.outcome : null,
  };
}

function stepText(promptStep: any): string | null {
  if (!promptStep || typeof promptStep !== 'object') return null;
  return promptStep.step || promptStep.verify || promptStep.prompt || null;
}

// The Theater's existing token grammar; keep only names, never the surrounding raw text.
export function variableReferences(text: string): string[] {
  return [...new Set([...text.matchAll(/\{\{\s*([\w.-]+)\s*\}\}|\$\{([\w.-]+)\}/g)]
    .map((match) => (match[1] ?? match[2]).replace(/^memory\./, '')))];
}

/** Conditional wrappers contain written branches, not evidence that those calls ran. */
export const isConditionalTool = (name: string): boolean => /(?:^|_)runIf$/.test(name);

/** Return the balanced body of `nested=[...]`, `undefined` when absent, or `null` when malformed. */
function extractNestedBody(text: string): string | null | undefined {
  const open = /(?:^|\W)nested=\[/.exec(text);
  if (!open) return undefined;
  const start = open.index + open[0].length;
  let depth = 1;
  for (let i = start; i < text.length; i++) {
    if (text[i] === '[') depth++;
    else if (text[i] === ']') {
      depth--;
      if (depth === 0) return text.slice(start, i);
    }
  }
  return null;
}

/** Parse the outer executed branch verdict from a conditional wrapper's result summary. */
export function conditionalBranchVerdict(summary: unknown): 'then' | 'else' | undefined {
  if (typeof summary !== 'string') return undefined;
  const nestedStart = /(?:^|\W)nested=\[/.exec(summary);
  const head = nestedStart ? summary.slice(0, nestedStart.index) : summary;
  const match = /(?:^|\W)ran=(then|else)(?=\W|$)/.exec(head);
  return match ? (match[1] as 'then' | 'else') : undefined;
}

const MAX_NESTED_VERDICT_SUMMARY_LENGTH = 64 * 1024;
const MAX_NESTED_VERDICT_DEPTH = 4;
const MAX_NESTED_VERDICTS = 1024;

/** Parse flattened nested conditional verdicts in pre-order from `nested=[...]` in a wrapper's result summary. */
export function conditionalNestedBranchVerdicts(summary: unknown): Array<'then' | 'else'> | undefined {
  if (typeof summary !== 'string' || summary.length > MAX_NESTED_VERDICT_SUMMARY_LENGTH) return undefined;
  const verdicts: Array<'then' | 'else'> = [];
  const parseList = (text: string, level: number): boolean => {
    if (level > MAX_NESTED_VERDICT_DEPTH) return false;
    let partStart = 0;
    let bracketDepth = 0;
    for (let i = 0; i <= text.length; i++) {
      const char = text[i];
      if (char === '[') bracketDepth++;
      if (char === ']') bracketDepth--;
      if (bracketDepth < 0) return false;
      if (bracketDepth === 0 && (char === ';' || i === text.length)) {
        if (verdicts.length === MAX_NESTED_VERDICTS) return false;
        const part = text.slice(partStart, i);
        const verdict = conditionalBranchVerdict(part);
        if (!verdict) return false;
        verdicts.push(verdict);
        const inner = extractNestedBody(part);
        if (inner === null || (inner !== undefined && !parseList(inner, level + 1))) return false;
        partStart = i + 1;
      }
    }
    return bracketDepth === 0;
  };
  const body = extractNestedBody(summary);
  return body && parseList(body, 1) ? verdicts : undefined;
}

/** Execution spans establish nesting; explicit top-level calls and equal spans are peers. */
export function isNestedCallSpan(
  parent: { ts: number | null; ms: number },
  child: { ts: number | null; ms: number; topLevel?: boolean },
): boolean {
  return !child.topLevel
    && child.ts != null
    && parent.ts != null
    && parent.ms > child.ms
    && child.ts >= parent.ts
    && child.ts < parent.ts + parent.ms
    && child.ts + child.ms <= parent.ts + parent.ms;
}

const VAR_TOKEN_RE = /\{\{\s*[\w.-]+\s*\}\}|\$\{[\w.-]+\}/g;
const PURE_VAR_TOKEN_RE = /^(?:\{\{\s*[\w.-]+\s*\}\}|\$\{[\w.-]+\})$/;

export function templateStringMatches(pattern: string, actual: string): boolean {
  const parts = pattern.split(VAR_TOKEN_RE);
  if (parts.length === 1) return pattern === actual;
  const prefix = parts[0];
  const suffix = parts[parts.length - 1];
  if (prefix.length + suffix.length > actual.length) return false;
  if (!actual.startsWith(prefix) || !actual.endsWith(suffix)) return false;
  let cursor = prefix.length;
  const end = actual.length - suffix.length;
  for (let i = 1; i < parts.length - 1; i++) {
    const part = parts[i];
    if (!part) continue;
    const found = actual.indexOf(part, cursor);
    if (found === -1 || found + part.length > end) return false;
    cursor = found + part.length;
  }
  return true;
}

const asRecord = (value: unknown): Record<string, unknown> | null =>
  value && typeof value === 'object' && !Array.isArray(value) ? (value as Record<string, unknown>) : null;

function collectVarRefs(value: unknown, out = new Set<string>()): Set<string> {
  if (typeof value === 'string') variableReferences(value).forEach((name) => out.add(name));
  else if (Array.isArray(value)) value.forEach((entry) => collectVarRefs(entry, out));
  else if (value && typeof value === 'object') Object.values(value).forEach((entry) => collectVarRefs(entry, out));
  return out;
}

function templateMatchesValue(pattern: string, actual: unknown): boolean {
  if (typeof actual !== 'string') {
    return PURE_VAR_TOKEN_RE.test(pattern.trim()) && actual != null && typeof actual !== 'object';
  }
  return templateStringMatches(pattern, actual);
}

function valueCompatible(expected: unknown, actual: unknown): boolean {
  if (expected === undefined) return true;
  if (typeof expected === 'string') return templateMatchesValue(expected, actual);
  if (expected === null || typeof expected !== 'object') return actual === expected;
  if (Array.isArray(expected)) {
    return Array.isArray(actual) && expected.length === actual.length
      && expected.every((entry, idx) => valueCompatible(entry, actual[idx]));
  }
  const actualObj = asRecord(actual);
  if (!actualObj) return false;
  if (!Object.keys(actualObj).length) return true;
  return Object.entries(expected as Record<string, unknown>)
    .every(([key, val]) => val === undefined || (key in actualObj && valueCompatible(val, actualObj[key])));
}

function singleToolCall(entry: unknown): { name: string; args: unknown } | null {
  const obj = asRecord(entry);
  if (!obj) return null;
  const entries = Object.entries(obj);
  if (entries.length !== 1) return null;
  return { name: entries[0][0], args: entries[0][1] };
}

export interface ConditionalMatchLimits {
  maxFrontierStates?: number;
  maxBranchWork?: number;
}

function clampConditionalLimit(requested: number | undefined, shipped: number): number {
  return requested !== undefined && Number.isFinite(requested)
    ? Math.max(1, Math.min(shipped, Math.floor(requested)))
    : shipped;
}

/**
 * QuickJsTrailblazeTool resolves variable placeholders across the full `runIf` argument tree before
 * dispatching branch children, so child tool logs carry resolved values rather than `{{...}}` names.
 * Match executed children inside each conditional's span back to the evaluated condition and proven
 * branch calls, keeping only variable names present in every valid execution path.
 *
 * Mirrors the conditional branch matcher in `run-report-theater-yaml.ts` (sharing
 * `isNestedCallSpan`, `conditionalBranchVerdict`, `conditionalNestedBranchVerdicts`, and
 * `templateStringMatches`); keep condition, nested `runIf`, and branch-verdict rules aligned when
 * updating either side.
 */
function conditionalVariableRefs(
  logs: TrailblazeLogRecord[],
  limits?: ConditionalMatchLimits,
): Map<TrailblazeLogRecord, string[]> {
  const result = new Map<TrailblazeLogRecord, string[]>();
  interface ToolEntry {
    log: TrailblazeLogRecord;
    name: string;
    ts: number | null;
    ms: number;
    topLevel: boolean;
    index: number;
    children: ToolEntry[];
  }
  const entries: ToolEntry[] = [];
  let hasConditional = false;
  logs.forEach((log, index) => {
    if (!log || logClass(log) !== 'TrailblazeToolLog' || !log.toolName) return;
    const name = String(log.toolName);
    if (isConditionalTool(name)) hasConditional = true;
    entries.push({
      log,
      name,
      ts: log.timestamp ? Date.parse(log.timestamp) : null,
      ms: log.durationMs || 0,
      topLevel: log.isTopLevelToolCall === true,
      index,
      children: [],
    });
  });
  if (!hasConditional) return result;

  entries.sort((a, b) => (a.ts ?? Infinity) - (b.ts ?? Infinity) || b.ms - a.ms || a.index - b.index);
  const open: ToolEntry[] = [];
  for (const entry of entries) {
    while (open.length) {
      const parent = open.at(-1)!;
      if (isNestedCallSpan(parent, entry)) break;
      open.pop();
    }
    if (open.length) open.at(-1)!.children.push(entry);
    open.push(entry);
  }

  const MAX_CONDITIONAL_DEPTH = 4;
  const MAX_CONDITIONAL_FRONTIER_STATES = 64;
  // Work is charged only after matching branches, then on each subsequent item/state transition:
  // an ambiguous nested conditional followed by thousands of steps intentionally degrades by
  // dropping that conditional's inner handoff links rather than spending unbounded time.
  const MAX_CONDITIONAL_BRANCH_WORK = 4096;
  const maxFrontierStates = clampConditionalLimit(limits?.maxFrontierStates, MAX_CONDITIONAL_FRONTIER_STATES);
  const maxBranchWork = clampConditionalLimit(limits?.maxBranchWork, MAX_CONDITIONAL_BRANCH_WORK);

  type RefAssignment = Map<TrailblazeLogRecord, Set<string>>;
  interface BranchMatch {
    nextIndex: number;
    nextNestedIndex: number;
    refs: RefAssignment;
  }
  interface MatchBudget {
    work: number;
    exceeded: boolean;
  }
  interface ConditionalResult {
    condRefs: RefAssignment;
    matches: BranchMatch[];
  }
  type ConditionalMemo = Map<Record<string, unknown>, Map<string, {
    resolvedArgs: Record<string, unknown> | null;
    result: ConditionalResult;
  }>>;
  const cloneRefs = (source: RefAssignment): RefAssignment => {
    const copy = new Map<TrailblazeLogRecord, Set<string>>();
    for (const [log, names] of source) copy.set(log, new Set(names));
    return copy;
  };
  const addRefNames = (target: RefAssignment, log: TrailblazeLogRecord, names: Iterable<string>) => {
    let set = target.get(log);
    for (const name of names) {
      if (!set) { set = new Set<string>(); target.set(log, set); }
      set.add(name);
    }
  };
  const mergeRefsInto = (target: RefAssignment, source: RefAssignment) => {
    for (const [log, names] of source) addRefNames(target, log, names);
  };
  const intersectRefsWithUnion = (
    existing: RefAssignment,
    ...parts: readonly RefAssignment[]
  ): RefAssignment => {
    const out: RefAssignment = new Map();
    if (!existing.size || parts.every((part) => !part.size)) return out;
    for (const [log, names] of existing) {
      let shared: Set<string> | undefined;
      for (const name of names) {
        if (parts.some((part) => part.get(log)?.has(name))) {
          if (!shared) shared = new Set<string>();
          shared.add(name);
        }
      }
      if (shared) out.set(log, shared);
    }
    return out;
  };
  const chargeWork = (budget: MatchBudget, amount = 1): boolean => {
    budget.work += amount;
    if (budget.work > maxBranchWork) {
      budget.exceeded = true;
      return false;
    }
    return true;
  };
  const argsCompatibleWithLog = (rawExpected: unknown, resolvedExpected: unknown, actual: unknown): boolean => {
    if (!valueCompatible(rawExpected, actual)) return false;
    if (resolvedExpected !== undefined && resolvedExpected !== rawExpected) {
      const actualHasTokens = collectVarRefs(actual).size > 0;
      if (!actualHasTokens && !valueCompatible(resolvedExpected, actual)) return false;
    }
    return true;
  };

  const matchConditional = (
    rawArgs: Record<string, unknown>,
    resolvedArgs: Record<string, unknown> | null,
    childEntries: ToolEntry[],
    startIndex: number,
    allowPrefix: boolean,
    explicitBranch: 'then' | 'else' | undefined,
    nestedBranches: readonly ('then' | 'else')[] | undefined,
    nestedStart: number,
    ownerLog: TrailblazeLogRecord,
    depth: number,
    budget: MatchBudget,
    memo: ConditionalMemo,
  ): ConditionalResult => {
    const condRefs: RefAssignment = new Map();
    if (depth > MAX_CONDITIONAL_DEPTH || budget.exceeded) return { condRefs, matches: [] };
    if (depth > 1 && !chargeWork(budget)) return { condRefs, matches: [] };

    const memoKey = `${startIndex}:${explicitBranch ?? ''}:${nestedStart}:${depth}`;
    if (depth > 1) {
      const cached = memo.get(rawArgs)?.get(memoKey);
      if (cached && cached.resolvedArgs === resolvedArgs) return cached.result;
    }

    const rawCond = rawArgs.condition;
    const resolvedCond = resolvedArgs?.condition;
    const condNames = collectVarRefs(rawCond);
    const condObj = asRecord(rawCond);
    const resolvedCondObj = asRecord(resolvedCond);
    const negate = rawArgs.negate === true;

    let idx = startIndex;
    let verdict: 'then' | 'else' | undefined = explicitBranch;
    const condTool = condObj && 'tool' in condObj ? singleToolCall(condObj.tool) : null;
    const resolvedCondTool = resolvedCondObj && 'tool' in resolvedCondObj ? singleToolCall(resolvedCondObj.tool) : null;

    if (condTool && idx < childEntries.length
      && childEntries[idx].name === condTool.name
      && argsCompatibleWithLog(condTool.args, resolvedCondTool?.args, childEntries[idx].log.trailblazeTool?.raw)) {
      const condEntry = childEntries[idx++];
      addRefNames(condRefs, condEntry.log, condNames);
      const condOk = condEntry.log.successful !== false;
      const derived: 'then' | 'else' = (negate ? !condOk : condOk) ? 'then' : 'else';
      if (verdict && verdict !== derived) return { condRefs, matches: [] };
      verdict = derived;
    } else if (condObj && 'selector' in condObj && idx < childEntries.length
      && childEntries[idx].name === 'findSelectorMatches') {
      const condEntry = childEntries[idx++];
      addRefNames(condRefs, condEntry.log, condNames);
    } else {
      addRefNames(condRefs, ownerLog, condNames);
    }

    const branches: Array<'then' | 'else'> = verdict ? [verdict] : ['then', 'else'];
    // Coalesce equivalent (nextIndex, nextNestedIndex) outcomes by intersecting refs:
    // set union distributes over intersection, so merging identical positions preserves exact
    // proven variable provenance while bounding work by position count instead of path count.
    const matchesByPos = new Map<string, BranchMatch>();

    const recordBranchMatch = (
      nextIndex: number,
      nextNestedIndex: number,
      commonRefs: RefAssignment,
      deltaRefs: RefAssignment,
      canConsumeCommon: boolean,
    ): boolean => {
      const key = `${nextIndex}:${nextNestedIndex}`;
      const existing = matchesByPos.get(key);
      if (existing) {
        existing.refs = intersectRefsWithUnion(existing.refs, condRefs, commonRefs, deltaRefs);
        return true;
      }
      if (matchesByPos.size >= maxFrontierStates) {
        budget.exceeded = true;
        return false;
      }
      let refs: RefAssignment;
      if (canConsumeCommon) {
        refs = commonRefs;
        mergeRefsInto(refs, condRefs);
        mergeRefsInto(refs, deltaRefs);
      } else {
        refs = cloneRefs(condRefs);
        mergeRefsInto(refs, commonRefs);
        mergeRefsInto(refs, deltaRefs);
      }
      matchesByPos.set(key, { nextIndex, nextNestedIndex, refs });
      return true;
    };

    interface FrontierState {
      callPos: number;
      nestedPos: number;
      refs: RefAssignment;
    }

    const matchSeq = (
      rawItems: unknown[],
      resolvedItems: unknown[] | null,
      startCallPos: number,
      startNestedPos: number,
    ) => {
      const commonRefs: RefAssignment = new Map();
      const localMatches = new Map<string, BranchMatch>();
      let frontier = new Map<string, FrontierState>([[
        `${startCallPos}:${startNestedPos}`,
        { callPos: startCallPos, nestedPos: startNestedPos, refs: new Map() },
      ]]);
      let hasBranched = false;

      const recordLocalMatch = (state: FrontierState): boolean => {
        const key = `${state.callPos}:${state.nestedPos}`;
        const existing = localMatches.get(key);
        if (existing) {
          existing.refs = intersectRefsWithUnion(existing.refs, state.refs);
          return true;
        }
        if (localMatches.size >= maxFrontierStates) {
          budget.exceeded = true;
          return false;
        }
        localMatches.set(key, { nextIndex: state.callPos, nextNestedIndex: state.nestedPos, refs: state.refs });
        return true;
      };

      const pushNextState = (
        nextFrontier: Map<string, FrontierState>,
        callPos: number,
        nestedPos: number,
        baseRefs: RefAssignment,
        addedRefs: RefAssignment | null,
        reuseBase: boolean,
      ): boolean => {
        const key = `${callPos}:${nestedPos}`;
        const existing = nextFrontier.get(key);
        if (existing) {
          existing.refs = addedRefs
            ? intersectRefsWithUnion(existing.refs, baseRefs, addedRefs)
            : intersectRefsWithUnion(existing.refs, baseRefs);
          return true;
        }
        if (nextFrontier.size >= maxFrontierStates) {
          budget.exceeded = true;
          return false;
        }
        const refs = reuseBase ? baseRefs : cloneRefs(baseRefs);
        if (addedRefs?.size) mergeRefsInto(refs, addedRefs);
        nextFrontier.set(key, { callPos, nestedPos, refs });
        return true;
      };

      for (let itemPos = 0; itemPos < rawItems.length && frontier.size && !budget.exceeded; itemPos++) {
        const rawItem = singleToolCall(rawItems[itemPos]);
        const resolvedItem = rawItem && resolvedItems && itemPos < resolvedItems.length
          ? singleToolCall(resolvedItems[itemPos])
          : null;
        const nextFrontier = new Map<string, FrontierState>();

        for (const state of frontier.values()) {
          if (budget.exceeded) return;
          const { callPos, nestedPos } = state;
          if (allowPrefix && callPos === childEntries.length) {
            hasBranched = true;
            if (!recordLocalMatch(state)) return;
            continue;
          }
          if (hasBranched && !chargeWork(budget)) return;
          if (!rawItem) continue;

          if (isConditionalTool(rawItem.name)) {
            if (callPos < childEntries.length && isConditionalTool(childEntries[callPos].name)) {
              if (!pushNextState(nextFrontier, callPos + 1, nestedPos, state.refs, null, true)) return;
              continue;
            }
            const nestedRaw = asRecord(rawItem.args);
            if (!nestedRaw) continue;
            const nestedResolved = resolvedItem && resolvedItem.name === rawItem.name ? asRecord(resolvedItem.args) : null;
            let nestedExplicit: 'then' | 'else' | undefined;
            let nextNestedPos = nestedPos;
            if (nestedBranches !== undefined) {
              if (nestedPos >= nestedBranches.length) continue;
              nestedExplicit = nestedBranches[nestedPos];
              nextNestedPos = nestedPos + 1;
            }
            const nested = matchConditional(
              nestedRaw,
              nestedResolved,
              childEntries,
              callPos,
              allowPrefix,
              nestedExplicit,
              nestedBranches,
              nextNestedPos,
              ownerLog,
              depth + 1,
              budget,
              memo,
            );
            if (budget.exceeded) return;
            if (!nested.matches.length) continue;
            if (nested.matches.length === 1) {
              const sub = nested.matches[0];
              if (!hasBranched && frontier.size === 1 && localMatches.size === 0) {
                if (sub.refs.size) mergeRefsInto(commonRefs, sub.refs);
                if (!pushNextState(nextFrontier, sub.nextIndex, sub.nextNestedIndex, state.refs, null, true)) return;
              } else {
                if (!pushNextState(nextFrontier, sub.nextIndex, sub.nextNestedIndex, state.refs, sub.refs, true)) return;
              }
              continue;
            }
            hasBranched = true;
            for (let i = 0; i < nested.matches.length; i++) {
              const sub = nested.matches[i];
              if (!chargeWork(budget)) return;
              const reuseBase = i === nested.matches.length - 1;
              if (!pushNextState(nextFrontier, sub.nextIndex, sub.nextNestedIndex, state.refs, sub.refs, reuseBase)) return;
            }
            continue;
          }

          if (callPos >= childEntries.length) continue;
          const child = childEntries[callPos];
          if (child.name !== rawItem.name) continue;
          const resolvedArg = resolvedItem && resolvedItem.name === rawItem.name ? resolvedItem.args : undefined;
          if (!argsCompatibleWithLog(rawItem.args, resolvedArg, child.log.trailblazeTool?.raw)) continue;
          const varRefs = collectVarRefs(rawItem.args);
          if (varRefs.size) {
            if (!hasBranched && frontier.size === 1 && localMatches.size === 0) {
              addRefNames(commonRefs, child.log, varRefs);
            } else {
              addRefNames(state.refs, child.log, varRefs);
            }
          }
          if (!pushNextState(nextFrontier, callPos + 1, nestedPos, state.refs, null, true)) return;
        }
        frontier = nextFrontier;
      }

      if (budget.exceeded) return;
      for (const state of frontier.values()) {
        if (!recordLocalMatch(state)) return;
      }
      const canConsumeCommon = localMatches.size === 1;
      for (const match of localMatches.values()) {
        if (!recordBranchMatch(match.nextIndex, match.nextNestedIndex, commonRefs, match.refs, canConsumeCommon)) return;
      }
    };

    for (const branch of branches) {
      if (budget.exceeded) return { condRefs, matches: [] };
      const rawList = Array.isArray(rawArgs[branch]) ? (rawArgs[branch] as unknown[]) : [];
      const resolvedList = resolvedArgs && Array.isArray(resolvedArgs[branch]) ? (resolvedArgs[branch] as unknown[]) : null;
      matchSeq(rawList, resolvedList, idx, nestedStart);
    }

    if (budget.exceeded) return { condRefs, matches: [] };
    const resultValue: ConditionalResult = { condRefs, matches: [...matchesByPos.values()] };
    if (depth > 1) {
      let byRaw = memo.get(rawArgs);
      if (!byRaw) { byRaw = new Map(); memo.set(rawArgs, byRaw); }
      byRaw.set(memoKey, { resolvedArgs, result: resultValue });
    }
    return resultValue;
  };

  const mergeIntoResult = (log: TrailblazeLogRecord, names: Iterable<string>) => {
    const existing = new Set(result.get(log) || []);
    for (const name of names) existing.add(name);
    if (existing.size) result.set(log, [...existing]);
  };

  for (const entry of entries) {
    if (!isConditionalTool(entry.name)) continue;
    const rawArgs = asRecord(entry.log.rawTrailblazeTool?.raw) ?? asRecord(entry.log.trailblazeTool?.raw);
    if (!rawArgs) continue;
    const resolvedArgs = asRecord(entry.log.trailblazeTool?.raw);
    const explicit = conditionalBranchVerdict(entry.log.resultSummary);
    const nestedVerdicts = conditionalNestedBranchVerdicts(entry.log.resultSummary);
    const allowPrefix = entry.log.successful === false;
    const budget: MatchBudget = { work: 0, exceeded: false };
    const memo: ConditionalMemo = new Map();
    const { condRefs, matches } = matchConditional(
      rawArgs,
      resolvedArgs,
      entry.children,
      0,
      allowPrefix,
      explicit,
      nestedVerdicts,
      0,
      entry.log,
      1,
      budget,
      memo,
    );
    const full = matches.filter((match) =>
      match.nextIndex === entry.children.length
      && (!nestedVerdicts || allowPrefix || match.nextNestedIndex === nestedVerdicts.length));
    if (!full.length) {
      for (const [log, names] of condRefs) mergeIntoResult(log, names);
      continue;
    }
    // Intersect across all valid branch paths so ambiguous branches never attribute untaken variables.
    const first = full[0].refs;
    for (const [log, names] of first) {
      const shared = [...names].filter((name) => full.every((match) => match.refs.get(log)?.has(name)));
      if (shared.length) mergeIntoResult(log, shared);
    }
  }
  return result;
}

function recordedVariableRefs(log: TrailblazeLogRecord, condRefs?: Map<TrailblazeLogRecord, string[]>): { variableRefs?: string[] } {
  const propagated = condRefs?.get(log) || [];
  if (isConditionalTool(log.toolName || '')) {
    return propagated.length ? { variableRefs: [...new Set(propagated)] } : {};
  }
  const refs = collectVarRefs(log.rawTrailblazeTool?.raw);
  for (const name of propagated) refs.add(name);
  return refs.size ? { variableRefs: [...refs] } : {};
}

/** An executed Android link-opening command, not shell text or a declared dispatch. The
 * normalized fact carries neither the target nor any other argument value. */
function recordedLinkNavigation(log: TrailblazeLogRecord): { opensLink?: true } {
  if (logClass(log) !== 'TrailblazeToolLog' || log.toolName !== 'android_adbShell') return {};
  const argv = log.trailblazeTool?.raw?.command;
  // Only the small am-start grammar used to open a link, including the public openUrl tool.
  if (!Array.isArray(argv) || argv.length < 4 || argv.length > 10 || !argv.every((arg) => typeof arg === 'string')) return {};
  if (argv[0] !== 'am' || argv[1] !== 'start') return {};
  const seen = new Set<string>();
  for (let i = 2; i < argv.length; i++) {
    const option = argv[i];
    if (seen.has(option)) return {};
    seen.add(option);
    if (option === '-W') continue;
    const value = argv[++i];
    if (option === '-d') {
      if (!value?.trim()) return {};
    } else if (option === '-a') {
      if (value !== 'android.intent.action.VIEW') return {};
    } else if (option === '-c') {
      if (value !== 'android.intent.category.BROWSABLE') return {};
    } else return {};
  }
  return seen.has('-d') ? { opensLink: true } : {};
}

// Full call content as trail-file YAML — the `- toolName:` + indented-args shape the WASM report's
// toolToYaml emits (and transcriptToolCallYaml renders in LLM transcripts), so an expanded timeline
// row reads exactly like the same call in a trail.yaml and can be pasted into one. Null when the
// args carry nothing beyond the label, so no detail panel renders for it.
function toolArgsYaml(toolName: unknown, raw: unknown): string | null {
  if (!toolName || !raw || typeof raw !== 'object') return null;
  const argsYaml = jsonToYaml(raw);
  if (!argsYaml || argsYaml === '{}') return null;
  const body = argsYaml.split('\n').filter((line) => line.trim() !== '').map((line) => '    ' + line).join('\n');
  return `- ${toolName}:\n${body}`;
}

// A raw device action's full fields in the same expanded-YAML shape — most usefully the
// UNTRUNCATED assert condition (`tool` crops it to 40 chars). The `class` discriminator is
// dropped: the row label already names the action type.
function actionArgsYaml(action: any): string | null {
  if (!action || typeof action !== 'object') return null;
  const { class: cls, ...fields } = action;
  const kind = String(cls || '').split('.').pop() || 'action';
  return toolArgsYaml(kind, fields);
}
function toolDetail(log: TrailblazeLogRecord): { summary: string; note: string | null } {
  const raw = (log.trailblazeTool && log.trailblazeTool.raw) || {};
  const delegated = (log.executableTools && log.executableTools[0] && log.executableTools[0].raw) || {};
  const reasoning = raw.reasoning || raw.reason || delegated.reasoning || delegated.reason || null;
  return {
    summary: summarizeToolArgs(raw, delegated),
    note: reasoning ? truncate(String(reasoning), 180) : null,
  };
}

function summarizeToolArgs(raw: any, delegated: any): string {
  const a = { ...delegated, ...raw };
  const sel = a.selector || delegated.selector || nodeSelectorMatch(a.nodeSelector || delegated.nodeSelector);
  if (sel && typeof sel === 'object') {
    const s = describeSelector(sel);
    if (s) return s;
  }
  if (a.text != null) return `"${truncate(String(a.text), 40)}"`;
  if (a.value != null && typeof a.value !== 'object') return `"${truncate(String(a.value), 40)}"`;
  if (a.x != null && a.y != null) return `(${a.x}, ${a.y})`;
  if (a.appId) return String(a.appId);
  // Structured-payload tools used to summarize to nothing (the generic scan below drops every
  // object-valued arg), leaving a bare tool name in the timeline. Name the work instead: exec's `argv`.
  if (Array.isArray(a.argv) && a.argv.length) return truncate(a.argv.join(' '), 60);
  const skip = { reason: 1, reasoning: 1, ref: 1, selector: 1 };
  const keys = Object.keys(a).filter((k) => !skip[k] && typeof a[k] !== 'object');
  return keys.length ? keys.slice(0, 3).map((k) => `${k}=${truncate(String(a[k]), 24)}`).join(' ') : '';
}

// Unwrap a TrailblazeNodeSelector arg to the property bag describeSelector can summarize: the
// selector properties live one level down under the driver-dialect key (androidAccessibility,
// web, …). Without this, `tapOnElementBySelector` rows whose only arg is the object-valued
// `nodeSelector` summarized to a bare tool name — unreadable in the timeline. A dialect-less
// object passes through as-is (a hand-authored flat bag).
function nodeSelectorMatch(ns: any): any {
  if (!ns || typeof ns !== 'object') return null;
  for (const dialect of ['androidAccessibility', 'androidView', 'androidMaestro', 'web', 'compose', 'iosMaestro', 'iosAxe']) {
    if (ns[dialect] && typeof ns[dialect] === 'object') return ns[dialect];
  }
  return ns;
}

function describeSelector(sel: any): string {
  // Legacy TrailblazeElementSelector keys first, then each dialect's identity-bearing
  // DriverNodeMatch fields (text before ids before structural state) — see TrailblazeNodeSelector.kt.
  // iosAxe's labelRegex (AXLabel) is its primary text; valueRegex/titleRegex are weaker identity but
  // still beat the declaration-order fallback, which would pick roleRegex (`roleRegex: AXButton` —
  // label-less). Compose's exact-match testTag sits with the other id-style keys.
  const order = [
    'text', 'textRegex', 'labelRegex', 'idRegex', 'id', 'accessibilityText', 'accessibilityTextRegex',
    'contentDescription', 'contentDescriptionRegex', 'resourceIdRegex', 'ariaNameRegex',
    'composeTestTagRegex', 'testTag', 'uniqueId', 'valueRegex', 'titleRegex',
    'cssSelector', 'dataTestId', 'hintTextRegex', 'containsChild',
  ];
  const k = order.find((key) => sel[key] != null) || Object.keys(sel)[0];
  if (!k) return '';
  const v = sel[k];
  return `${k}: ${truncate(typeof v === 'object' ? JSON.stringify(v) : String(v), 44)}`;
}

// ─────────────────────────────────────────────────────────────────────────────
// Share-payload slimming (the assembly itself lives in run-report-html.ts).
// ─────────────────────────────────────────────────────────────────────────────

// Every screenshot a report has to carry, deduplicated and in first-seen order. Folded child
// dispatches hold their own frames (the timeline's per-interaction preview and the Lightbox's
// "Show all" read them), so they count too.
//
// Every report producer needs this exact set — the bun driver, the in-app Share button, the zip
// pipeline, the live report — and they used to each spell it out, with a comment in one of them
// asking the next editor to keep all the copies in agreement. They resolve a file to a *value*
// differently (embedded bytes, a linked URL, a zip entry), but they agree on the file list, so
// that part lives here.
function traceScreenshotFiles(trace: RawTraceRow[] | null | undefined): string[] {
  return [...new Set((trace || [])
    .flatMap((t) => [t.screenshotFile, ...(t.children || []).map((c) => c.screenshotFile)])
    .filter(Boolean) as string[])];
}

// A capture that saved no screenshot can have a frame saved from the session's recording instead,
// beside the screenshots under this name (the Kotlin CaptureVideoFrames writes it once the run's
// recording is final). The viewer shows it wherever it would otherwise take that frame from the
// recording itself, so a report carries it even when the recording is too big to embed.
const captureFrameFile = (captureId: string): string => `${captureId}.webp`;

// The frame file each screenshot-less capture in `logs` would have, for a producer to carry beside
// the screenshots. These are candidates: a session whose frames were never saved has none of them,
// so each producer keeps only the files it can read, as it already does for a Strings-tab
// screenshot. An id that isn't a plain file name never names one.
function captureFrameFiles(logs: TrailblazeLogRecord[] | null | undefined): string[] {
  return screenshotlessCaptureIds(Array.isArray(logs) ? logs : [])
    .filter((id) => /^[\w-][\w.-]*$/.test(id))
    .map(captureFrameFile);
}

// Strip the heavy, viewer-irrelevant fields off each trace step before embedding: `_logs` (the
// raw log records), `_sig` (extraction bookkeeping), and `viewHierarchy` (can be hundreds of KB
// per step). Trace ids remain extraction-only correlation keys: the compact public payload stamps
// each LLM row with its exact `llm` list index instead. Children retain only the compact interaction
// details needed by the timeline: identity, args/result/outcome, timing, and an optional frame
// annotation.
function slimTraceForShare(trace: RawTraceRow[] | null | undefined): TraceStep[] {
  return (trace || []).map((t) => ({
    i: t.i,
    ...(t.recordingSelection ? { recordingSelection: t.recordingSelection } : {}),
    ...(t.topLevel ? { topLevel: true } : {}),
    ...(t.branch ? { branch: t.branch } : {}),
    ...(t.nestedBranches?.length ? { nestedBranches: t.nestedBranches } : {}),
    label: t.label,
    tool: t.tool || '',
    note: t.note || null,
    ms: t.ms || 0,
    ts: t.ts || null,
    ...(t.sessionEndTs != null ? { sessionEndTs: t.sessionEndTs } : {}),
    ok: t.ok !== false,
    err: t.ok === false ? (t.err || null) : null,
    screenshotFile: t.screenshotFile || null,
    ...((ids) => (ids.length ? { captureIds: ids } : {}))(pictureFirst(screenshotlessCaptureIds(t._logs || []), t._shotCapture)),
    objective: !!t.objective,
    trailhead: !!t.trailhead,
    ...(t.teardown ? { teardown: true } : {}),
    ...(t.setup ? { setup: true } : {}),
    selfHeal: !!t.selfHeal,
    selfHealTool: t.selfHealTool || null,
    selfHealError: t.selfHealError || null,
    selfHealSource: !!t.selfHealSource,
    terminal: !!t.terminal,
    ...(t.endOfRun ? { endOfRun: true } : {}),
    count: t.count || null,
    mark: t.mark || null,
    // When a folded driver action supplied the row's capture or mark, the instant IT ran (see the
    // fold branch in extractTrace). Carried only when it actually differs from the row's own start,
    // so the common case where the row and its cue share a timestamp costs nothing.
    ...(t.shotTs != null && t.shotTs !== t.ts ? { shotTs: t.shotTs } : {}),
    ...(t.markTs != null && t.markTs !== t.ts ? { markTs: t.markTs } : {}),
    ...((end) => (end != null ? { shotEndTs: end } : {}))(captureEndTs(t._logs as TrailblazeLogRecord[] | undefined, t.screenshotFile, t._cueEnd === undefined ? null : { start: t.ts, end: t._cueEnd }, t.screenshotFile ? undefined : pictureFirst(screenshotlessCaptureIds(t._logs || []), t._shotCapture)[0])),
    // Full call content for the selected row's expanded detail (WASM-report parity).
    ...(t.args ? { args: t.args } : {}),
    ...(t.variableRefs?.length ? { variableRefs: t.variableRefs } : {}),
    ...(t.opensLink ? { opensLink: true as const } : {}),
    // The row's index into the session's llm call list (extractLlmLogs order) — how the viewer
    // opens the right transcript from a timeline row. Only present on LLM-call rows.
    ...(t.llm != null ? { llm: t.llm } : {}),
    ...(t.decision ? { decision: true } : {}),
    // The capture's viewport — the inspector's coordinate anchor (see TraceStep.viewport). Kept
    // only where a hierarchy rides along; ~20 bytes, unlike the hierarchy it describes.
    ...(t.viewport && t.viewHierarchy != null ? { viewport: t.viewport } : {}),
    // Per-child fields ride only when they carry signal (an executed ms, a failure, a real fold,
    // full args, its own capture) — the common green declared-or-single dispatch slims to just
    // label+tool.
    ...(t.children && t.children.length ? { children: t.children.map((c: any) => ({ ...(c.topLevel ? { topLevel: true } : {}), ...(c.branch ? { branch: c.branch } : {}), ...(c.nestedBranches?.length ? { nestedBranches: c.nestedBranches } : {}), label: c.label, tool: c.tool || '', ...(c.note ? { note: c.note } : {}), ...(c.ms != null ? { ms: c.ms } : {}), ...(c.ts != null ? { ts: c.ts } : {}), ...(c.ok === false ? { ok: false } : {}), ...(c.ok === false && c.err ? { err: c.err } : {}), ...(c.ok === false && c.code ? { code: c.code } : {}), ...(c.result ? { result: c.result } : {}), ...(c.resultVaries ? { resultVaries: true } : {}), ...((c.count || 1) > 1 ? { count: c.count } : {}), ...(c.args ? { args: c.args } : {}), ...(c.variableRefs?.length ? { variableRefs: c.variableRefs } : {}), ...(c.opensLink ? { opensLink: true as const } : {}), ...(c.screenshotFile ? { screenshotFile: c.screenshotFile } : {}), ...((c.screenshotFile || c.captureIds?.length) && c.shotEndTs != null ? { shotEndTs: c.shotEndTs } : {}), ...(c.captureIds && c.captureIds.length ? { captureIds: c.captureIds } : {}), ...(c.mark ? { mark: c.mark } : {}), ...(c.markTs != null ? { markTs: c.markTs } : {}), ...(c.switchTo ? { switchTo: c.switchTo } : {}) })) } : {}),
    // The composite call's full argument list (see toolParams). Only present beside children.
    ...(t.params && t.params.length ? { params: t.params } : {}),
    // Which device this row acted on (see assignTraceDevices). Only stamped on multi-device
    // sessions, so the single-device common case carries nothing.
    ...(t.device ? { device: t.device } : {}),
    ...(t.switchTo ? { switchTo: t.switchTo } : {}),
  }));
}

// Per-step view hierarchies lifted off the extracted trace for the UI Inspector, keyed by the
// row's 1-based ordinal (TraceStep.i) — the side-channel SessionPayload.hierarchies carries so
// slimTraceForShare can keep dropping the heavy field from the embedded rows themselves.
//
// Size budget (grep REPORT_SIZE_BUDGET), matching the file's cap-plus-budget policy (an
// unconditional structural cap, with a tighter pass-gated budget layered on top — same shape as
// MAX_LOG_BYTES vs the passed-session log trim): hierarchies embed in step order until the
// serialized total crosses the budget, and the rest are dropped. An affirmatively PASSED session
// gets the tight budget; every other status (failed / cancelled / running / unknown — the
// evidence an inspector exists for) and `--full-report-payloads` (which reaches here as
// sessionPassed=false, see formatterContext in run-report-cli.ts) keeps everything up to the
// unconditional hard cap. Returns null when no row carries a hierarchy (or the first one alone
// already exceeds the budget).
const HIERARCHY_PASSED_BUDGET_CHARS = 8 * 1024 * 1024;
const HIERARCHY_HARD_CAP_CHARS = 64 * 1024 * 1024;
function traceHierarchies(
  trace: RawTraceRow[] | null | undefined,
  sessionPassed: boolean,
  budgetChars?: number,
): Record<string, unknown> | null {
  const budget = budgetChars != null ? budgetChars : (sessionPassed ? HIERARCHY_PASSED_BUDGET_CHARS : HIERARCHY_HARD_CAP_CHARS);
  const out: Record<string, unknown> = {};
  let total = 0;
  let kept = 0;
  for (const t of trace || []) {
    if (t.viewHierarchy == null || t.i == null) continue;
    total += JSON.stringify(t.viewHierarchy).length;
    if (total > budget) break;
    out[String(t.i)] = t.viewHierarchy;
    kept++;
  }
  return kept ? out : null;
}

// Agent-reasoning trace rows carry an `llm` call index or an 'agent step' / 'llm · …' tool; the
// index counts them as LLM calls (the session's llm request list), never as executed tool calls.
function isLlmTurnRow(t: { tool?: string | null; llm?: number | null }): boolean {
  if (t.llm != null) return true;
  const tool = String(t.tool || '');
  return tool === 'agent step' || tool.indexOf('llm') === 0;
}

// Count real test steps from a trace: objective rows, device setup, trailhead and teardown excluded —
// `meta.steps` is the flat trace length (action rows AND step headers), which overstates what a reader
// calls a step.
function traceStepCount(trace: TraceStep[]): number {
  return trace.filter((t) => t.objective && !t.trailhead && !t.teardown && !t.setup).length;
}

// Count executed tool calls from a trace. Terminal snapshot/error rows carry `terminal` and stay
// out; a traceId fold merges one turn's extra tool calls into the row's children — each is a real
// dispatched call the timeline exposes, so they count too. These two counters feed the report's
// index entries (buildMultiReportHtml) AND the viewer's per-run stats, so both always agree.
// The per-row half is exported because the timeline's step cards and phase headers count the same
// thing for one group of rows: sharing this function is what makes a card and the run's headline
// count arithmetically incapable of disagreeing.
function rowToolCallCount(t: TraceStep): number {
  if (t.objective || t.terminal || isLlmTurnRow(t)) return 0;
  return 1 + (t.children || []).reduce((m, c) => m + (c.count || 1), 0);
}
function traceToolCallCount(trace: TraceStep[]): number {
  return trace.reduce((n, t) => n + rowToolCallCount(t), 0);
}

// Keep what makes the LLM view skimmable — the model, token/cost accounting, the step it ran
// under, and the assistant's reasoning + chosen tool. `messages` (the system prompt + per-turn
// screen-state dumps) deliberately stay OFF these rows: embedded verbatim per call they'd dwarf
// the screenshots in file size. The full transcripts ride the session's llmMessages /
// llmMessagesGz side-channel instead (extractLlmTranscripts), pooled + compressed; the
// input-token composition survives on the row as the small `comp` numbers computed at
// extraction time.
function slimLlmForShare(llmLogs: RawLlmRow[] | null | undefined): LlmCall[] {
  return (llmLogs || []).map((r) => ({
    model: r.model,
    // Live reports can receive an older call after the transcript is already open. Keep the
    // request's stable id so the viewer can re-anchor that same call after timestamp sorting moves
    // its positional index. Timeline rows keep using compact positional links.
    ...(r.traceId ? { traceId: r.traceId } : {}),
    // Omitted when unknown, so an older payload (no provider recorded) is indistinguishable from a
    // new one that genuinely has none — both render the bare model id.
    ...(r.provider ? { provider: r.provider } : {}),
    inputTokens: r.inputTokens ?? null,
    outputTokens: r.outputTokens ?? null,
    cacheReadTokens: r.cacheReadTokens || 0,
    totalCost: r.totalCost ?? null,
    promptCost: r.promptCost ?? null,
    completionCost: r.completionCost ?? null,
    cacheSavings: r.cacheSavings || 0,
    comp: r.comp ? {
      system: r.comp.system || 0, user: r.comp.user || 0, tools: r.comp.tools || 0, images: r.comp.images || 0,
      systemCount: r.comp.systemCount || 0, userCount: r.comp.userCount || 0, toolsCount: r.comp.toolsCount || 0, imagesCount: r.comp.imagesCount || 0,
      est: r.comp.est || 0,
    } : null,
    durationMs: r.durationMs || 0,
    label: r.label || 'LLM Request',
    instructions: r.instructions || null,
    response: (r.response || []).map((p) => p.kind === 'tool'
      ? { kind: 'tool', tool: p.tool, args: p.args || null, reasoning: p.reasoning || null }
      : { kind: 'text', text: p.text || '' }),
    ...(r.kind === 'decision' ? { kind: 'decision' as const, outcome: r.outcome ?? null } : {}),
    ...(r.startedAt != null ? { startedAt: r.startedAt } : {}),
  }));
}

// Full per-call chat transcripts for the LLM tab's Transcript view: the system prompt, per-turn
// user messages (including screen-state dumps), assistant turns, and tool calls/results, one
// message list per call, aligned by index with slimLlmForShare's rows. Two size disciplines make
// re-embedding what slimLlmForShare drops affordable:
//  - Message texts are POOLED (`texts` + per-call {role, t} refs): the conversation history
//    accumulates, so call N repeats every earlier turn verbatim — and gzip alone can't neutralize
//    that repetition, because its 32KB window is smaller than one screen-state dump.
//  - Image data URIs inside messages are replaced with a placeholder: those screenshots are
//    already embedded separately in the report (session.shots), so keeping them here would embed
//    every screenshot twice.
// Returns null when no call carries messages (MCP-sampling-only sessions, older logs).
const TRANSCRIPT_IMAGE_PLACEHOLDER = '[screenshot]';
function extractLlmTranscripts(llmLogs: RawLlmRow[] | null | undefined): LlmTranscripts | null {
  const rows = llmLogs || [];
  // A truthy non-array `messages` (a malformed log record) reads as no messages — this runs inside
  // the per-session map, so one bad record must never fail report generation for the whole run.
  const rowMessages = (r: RawLlmRow): any[] => Array.isArray(r.messages) ? r.messages : [];
  if (!rows.some((r) => rowMessages(r).length)) return null;
  const texts: string[] = [];
  const pool = new Map<string, number>();
  const calls = rows.map((r) => rowMessages(r).map((m: any) => {
    const text = String((m && m.message) ?? '')
      .replace(/data:image\/[a-z0-9.+-]+;base64,[A-Za-z0-9+/=]+/gi, TRANSCRIPT_IMAGE_PLACEHOLDER);
    let t = pool.get(text);
    if (t == null) { t = texts.length; texts.push(text); pool.set(text, t); }
    const role = String((m && m.role) || '');
    return m && m.toolName ? { role, t, toolName: String(m.toolName) } : { role, t };
  }));
  return { texts, calls };
}

// Resolve one call's transcript back to renderable {role, text, toolName} messages. Null when the
// session carries no transcripts (older payloads, or a gz blob that hasn't inflated yet); an
// empty array when transcripts exist but this call logged no messages — including a malformed
// per-call entry that isn't an array, so a corrupt transcript degrades instead of throwing.
function transcriptCallMessages(tx: LlmTranscripts | null | undefined, call: number): Array<{ role: string; text: string; toolName?: string | null }> | null {
  if (!tx || !Array.isArray(tx.texts) || !Array.isArray(tx.calls)) return null;
  const messages = tx.calls[call];
  return (Array.isArray(messages) ? messages : []).map((m) => ({
    role: String((m && m.role) || ''),
    text: String(tx.texts[m && m.t] ?? ''),
    ...(m && m.toolName ? { toolName: m.toolName } : {}),
  }));
}

// Pre-pack the lifted hierarchies on session INPUTS for a producer that is about to serialize
// them into an HTML document (the in-app Share button, the zip pipeline's HTML export): compress
// past the same inline threshold the bun driver's packGz uses, so a browser-produced report gets
// the identical gz side-channel — the ~6.5x byte saving AND the deferred JSON.parse (an inline
// map lives inside the #tb-session chunk parsed on session open; the gz form is only inflated
// when an inspector is first opened). Mutates in place; a caller that already packed (the bun
// driver) or has no hierarchies is untouched, and a runtime without CompressionStream falls back
// to the inline lift toSessionPayloads would have done anyway. The shell's in-place hydrate path
// deliberately does NOT call this: its payloads stay live JS objects that are never serialized,
// so inline costs nothing there.
const HIERARCHY_INLINE_MAX_CHARS = 64 * 1024; // keep in lockstep with LOG_INLINE_MAX_CHARS (run-report-cli.ts)
async function packSessionInputsHierarchies(sessions: SessionInput[] | null | undefined): Promise<void> {
  for (const s of sessions || []) {
    if (s.hierarchies || s.hierarchiesGz) continue;
    const lifted = traceHierarchies(s.trace, String((s.meta || {}).status || '') === 'passed');
    if (!lifted) continue;
    const json = JSON.stringify(lifted);
    if (json.length > HIERARCHY_INLINE_MAX_CHARS) {
      const gz = await deflateGzText(json);
      if (gz) { s.hierarchiesGz = gz; continue; }
    }
    s.hierarchies = lifted;
  }
}

// Session inputs (what a report generator or the zip pipeline derives) → the payload shape the
// viewer reads: trace and LLM calls slimmed to their share subset, `llmLogs` renamed to the `llm`
// key the viewer indexes, and recording/original YAML lifted off meta so the (potentially large)
// strings aren't carried twice.
//
// Shared by the two ways a report reaches a viewer: buildMultiReportHtml embeds the result as inert
// JSON, and the viewer shell assigns it straight to window.__TB_RUN_DATA__ after loading an archive.
// Both therefore hand the viewer byte-identical session data — a shell-rendered report and an
// exported one can't diverge in what the viewer actually sees.
function toSessionPayloads({ generatedAt, sessions }: { generatedAt?: string; sessions: SessionInput[] }): SessionPayload[] {
  return (sessions || []).map((s) => {
    const trace = s.trace || [];
    const { recordingYaml = null, originalYaml = null, ...metaRest } = s.meta || {};
    // A caller that already packed hierarchies (the bun driver's packHierarchies, inline or gz)
    // wins; otherwise lift them off the trace rows here so browser producers (the in-app Share
    // button, the zip pipeline) carry the inspector data without their own packing step. The
    // shared budget in traceHierarchies keeps both paths' trimming behavior identical.
    const hierarchies = (s.hierarchies || s.hierarchiesGz)
      ? (s.hierarchies || null)
      : traceHierarchies(trace, String((s.meta || {}).status || '') === 'passed');
    return {
      meta: { generatedAt: generatedAt || '', ...metaRest, steps: trace.length || metaRest.steps || 0 },
      trace: slimTraceForShare(trace),
      llm: slimLlmForShare(s.llmLogs),
      shots: s.shots || {},
      recordingYaml: s.recordingYaml || recordingYaml,
      originalYaml: s.originalYaml || originalYaml,
      deviceLog: s.deviceLog || null,
      deviceLogGz: s.deviceLogGz || null,
      ...(s.companionDeviceLogs && s.companionDeviceLogs.length
        ? { deviceLogDevice: s.deviceLogDevice || null, companionDeviceLogs: s.companionDeviceLogs }
        : {}),
      network: s.network || null,
      networkGz: s.networkGz || null,
      events: s.events || null,
      eventsGz: s.eventsGz || null,
      eventsHref: s.eventsHref || null,
      spans: s.spans || null,
      spansGz: s.spansGz || null,
      visibleStrings: s.visibleStrings && s.visibleStrings.length ? s.visibleStrings : null,
      // The bun driver supplies the transcripts pre-packed (inline or gz — packLlmMessages in
      // run-report-cli.ts); the browser/zip paths hand raw llmLogs, so derive them here.
      llmMessages: s.llmMessages !== undefined ? s.llmMessages : (s.llmMessagesGz ? null : extractLlmTranscripts(s.llmLogs)),
      llmMessagesGz: s.llmMessagesGz || null,
      hierarchies,
      hierarchiesGz: s.hierarchiesGz || null,
      video: s.video || null,
      // Runtime-only: the archive loader's object URL over bytes THIS page holds. Both standalone
      // serialization paths null it out (buildMultiReportHtml, and the viewer's own export), since a
      // blob: URL means nothing in a reopened file — which is why nothing may depend on a clip
      // being present.
      videoClip: s.videoClip || null,
      videoClips: s.videoClips && s.videoClips.length ? s.videoClips : null,
      attachments: s.attachments || null,
      derivedStreams: s.derivedStreams && s.derivedStreams.length ? s.derivedStreams : null,
    };
  });
}

export {
  truncate, logClass, originalYamlFromLogs, yamlRootSection, declaredTrailSteps, localRunAgentPrompt, extractTrace, extractTraceWithConditionalLimits, clampConditionalLimit, mergeWebHierarchyBounds,
  deviceClockOffsets, logOffsetMs, normalizedToHostClock, parseLogTimestamp,
  toolChildren, describeAction, parseLlmResponse, extractLlmLogs, estimateLlmComp, stepText, toolDetail,
  summarizeToolArgs, describeSelector, slimTraceForShare, slimLlmForShare, toSessionPayloads, traceScreenshotFiles, captureFrameFile, captureFrameFiles,
  isLlmTurnRow, traceStepCount, rowToolCallCount, traceToolCallCount, extractLlmTranscripts, transcriptCallMessages,
  traceHierarchies, packSessionInputsHierarchies,
};
