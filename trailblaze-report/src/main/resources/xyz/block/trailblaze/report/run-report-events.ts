// Session-events pipeline for the headless report driver (run-report-cli.ts): decodes
// `events/<name>.ndjson` lines, routes each stream through an optional formatter module
// (EventStreamFormatter in run-report-types.d.ts), and clamps everything a formatter returns so a
// buggy or chatty formatter can't balloon the self-contained report.
//
// Kept separate from the driver so the whole path is testable with raw NDJSON lines and no
// filesystem (run-report-events.test.ts). RunReportGenerator stages this file beside the driver;
// formatter modules are staged the same way and required at runtime by file name.
//
// The renderer knows nothing about any specific producer: formatters turn a stream into
// FormattedRow data (never HTML), and streams without a formatter keep the generic last-N,
// truncated-preview shape the viewer has always rendered.

import { clockTrackForStream, type DeviceClockSync, type DeviceClockTrack, trackToHostMs } from "./device-clock-sync";

// This pipeline itself embeds event payloads IN FULL — no last-N event cap and no preview
// truncation. Report size is kept in check by the driver (it gzips a session's events into
// `eventsGz` past an inline threshold and enforces a loud total budget — see run-report-cli.ts),
// by lazy payload rendering in the viewer, and by the formatters themselves: a formatter receives
// the session outcome (FormatterContext) and may apply a per-stream size budget to raw payloads of
// PASSED sessions (grep REPORT_SIZE_BUDGET for each stream's policy). Sessions that didn't pass
// always keep full payloads. The only per-value clamp here is a pathological-input backstop far
// above any legitimate payload.
export const MAX_VALUE_CHARS = 10_000_000;

// Per-row output budgets. UI-chrome parts (label, badges, summary fields) stay tightly bounded so
// a buggy formatter can't wreck the row grid; the raw payloads get the pathological backstop only.
const CAPS = {
  label: 300,
  badgeText: 40,
  badges: 8,
  fieldKey: 120,
  fieldValue: 2000,
  fields: 16,
  raw: 8,
  rows: 100_000,
};

/**
 * `<name>.ndjson` → stream name, or null for a non-events file. A legacy trailing `.json` style
 * segment (`<name>.json.ndjson`, the only style the retired styled format ever wrote) is stripped
 * so old session dirs keep resolving to the same stream names. Locked against the Kotlin
 * `SessionEvents.parseFileName` by session-events-parity-fixtures.json.
 */
export function parseStreamFileName(file: string): string | null {
  if (!file.endsWith(".ndjson")) return null;
  let base = file.slice(0, -".ndjson".length);
  if (base.endsWith(".json")) base = base.slice(0, -".json".length);
  return base || null;
}

const ROOT_NETWORK_FILE_RE = /^network(?:\.[^/]+)?\.ndjson$/;

/**
 * Network capture writes `network.ndjson` (`network.<device>.ndjson` per Android device) at the
 * session root, outside `events/`, so these are the root files to read as event streams too: the
 * Summary's network lane and run comparisons only see streams. A stream `events/` already carries
 * under the same name wins. A plugin's capture of the same traffic (`com.example.plugin.network`)
 * is read beside it; the Summary's lane shows the plugin's. Mirrors `SessionEventsReader.rootNetworkFiles`.
 */
export function rootNetworkStreamFiles(rootFileNames: readonly string[], eventStreamNames: readonly string[]): string[] {
  const present = new Set(eventStreamNames);
  return rootFileNames
    .filter((name) => ROOT_NETWORK_FILE_RE.test(name) && !present.has(parseStreamFileName(name) ?? ""))
    .sort();
}

/**
 * Decode one NDJSON line. Mirrors the JVM SessionEventsReader envelope rule: a top-level `timeMs`
 * marks the `{ timeMs, data }` envelope (payload is `data`); otherwise the whole object is a bare
 * rich payload ordered by its own `timestampMs` when present. A top-level `clock: "device"` says
 * the device's clock stamped `t` and is carried as `clock`; absent means the host's. With it, a
 * `clockStream` names the stream whose device that was, when not the file's own. Locked against
 * the JVM reader by session-events-parity-fixtures.json.
 */
export function decodeEventLine(line: string): FormatterEntry | null {
  try {
    const o = JSON.parse(line);
    if (o == null || typeof o !== "object") return null;
    const envelope = typeof o.timeMs === "number";
    const t = envelope ? o.timeMs : typeof o.timestampMs === "number" ? o.timestampMs : null;
    const entry: FormatterEntry = { t, data: envelope ? (o.data ?? o) : o };
    if (o.clock === "device") entry.clock = "device";
    if (o.clock === "device" && typeof o.clockStream === "string" && o.clockStream) entry.clockStream = o.clockStream;
    if (envelope && o.row && typeof o.row === "object" && !Array.isArray(o.row)) entry.row = o.row;
    return entry;
  } catch {
    return null;
  }
}

/**
 * `entry` with a device-clock `t` moved onto the host timeline by its device's measured clock
 * readings (`clockTrackForStream`), keeping the raw stamp as `deviceT`. A row the line carries has
 * its `endT` moved on the same readings, so an interval keeps its length. Left on the device clock —
 * still marked `clock: "device"` — when there is nothing to convert with (an on-device run, one from
 * before the measurement, or a device whose clock reads all failed).
 */
export function toHostClock(entry: FormatterEntry, clockTrack: DeviceClockTrack | null): FormatterEntry {
  if (entry.clock !== "device" || entry.t == null) return entry;
  const hostMs = trackToHostMs(clockTrack, entry.t);
  if (hostMs == null) return { ...entry, deviceT: entry.t };
  const { clock: _device, ...rest } = entry;
  const endT = rest.row?.endT;
  if (rest.row && typeof endT === "number" && Number.isFinite(endT)) {
    rest.row = { ...rest.row, endT: trackToHostMs(clockTrack, endT) ?? endT + (hostMs - entry.t) };
  }
  return { ...rest, t: hostMs, deviceT: entry.t };
}

/** Validate a required formatter module (tolerating a `default` export wrapper). */
export function resolveFormatterModule(mod: unknown): EventStreamFormatter | null {
  const f = ((mod as { default?: unknown })?.default ?? mod) as EventStreamFormatter | null;
  if (!f || typeof f !== "object") return null;
  if (typeof f.id !== "string" || !f.id) return null;
  if (!Array.isArray(f.streams) || !f.streams.length || f.streams.some((s) => typeof s !== "string")) return null;
  if (f.comparisonNames != null && (
    typeof f.comparisonNames !== "object" ||
    Array.isArray(f.comparisonNames) ||
    Object.entries(f.comparisonNames).some(([from, to]) => !from || typeof to !== "string" || !to)
  )) return null;
  if (f.comparisonValues != null && typeof f.comparisonValues !== "function") return null;
  if (f.normalizeEntry != null && typeof f.normalizeEntry !== "function") return null;
  if (typeof f.format !== "function") return null;
  return f;
}

/** First formatter owning `name`: exact match, or a `prefix.*` wildcard (dot-anchored). */
export function formatterForStream(
  formatters: EventStreamFormatter[],
  name: string,
): EventStreamFormatter | null {
  return (
    formatters.find((f) =>
      f.streams.some((s) => (s.endsWith(".*") ? name.startsWith(s.slice(0, -1)) : name === s)),
    ) || null
  );
}

// ── Attachment refs ────────────────────────────────────────────────────────────────────────────
// TS mirror of the Kotlin `AttachmentRef` detection contract (trailblaze-models
// commonMain/…/events/AttachmentRef.kt): a producer embeds a media/file reference anywhere in an
// event payload as an object carrying the `"$attachment": true` discriminator plus
// `path` (session-relative), `mimeType`, `sizeBytes`, and an optional `label`. Detection is
// exact-dispatch on the marker — never duck-typed on path+mimeType — with the same field rules as
// the Kotlin side: marker literally boolean `true`, path/mimeType JSON strings, sizeBytes a finite
// NON-NEGATIVE JSON number (truncated to a whole byte count), extra fields tolerated, a non-string
// label read as absent. Locked against the Kotlin implementation by session-events-parity-fixtures.json.

export const ATTACHMENT_MARKER_FIELD = "$attachment";

/** `Long.MAX_VALUE.toDouble()` — the first size the Kotlin contract cannot represent, and so nor may this. */
const LONG_RANGE_EXCLUSIVE_MAX = 9223372036854775808;

/** Exact-dispatch probe of one decoded JSON value; null unless it is a well-formed attachment ref. */
export function attachmentRefOf(value: unknown): AttachmentRef | null {
  if (value == null || typeof value !== "object" || Array.isArray(value)) return null;
  const o = value as Record<string, unknown>;
  if (o[ATTACHMENT_MARKER_FIELD] !== true) return null;
  const { path, mimeType, sizeBytes, label } = o;
  if (typeof path !== "string" || typeof mimeType !== "string") return null;
  // A negative size is bad input, not a very small file: it reaches humanBytes as an empty string
  // and would render a row claiming bytes that cannot exist. A size at or past 2^63 is bad input
  // for the same reason — it cannot be represented as the Kotlin contract's Long, so accepting it
  // here would mean the two languages disagree about what is a ref. Kotlin rejects both identically.
  if (typeof sizeBytes !== "number" || !Number.isFinite(sizeBytes) || sizeBytes < 0 || sizeBytes >= LONG_RANGE_EXCLUSIVE_MAX) return null;
  return { path, mimeType, sizeBytes: Math.trunc(sizeBytes), label: typeof label === "string" ? label : null };
}

/** Reads only the domain data object's own $stage. Mirrors StageMark.fromDataOrNull. */
export function stageMarkOf(data: unknown): StageMark | null {
  if (!data || typeof data !== "object" || Array.isArray(data) || !Object.hasOwn(data, "$stage")) return null;
  const mark = (data as Record<string, unknown>).$stage;
  if (!mark || typeof mark !== "object" || Array.isArray(mark)) return null;
  const o = mark as Record<string, unknown>;
  if (typeof o.slot !== "string" || !o.slot.trim() || !Object.hasOwn(o, "attachment")) return null;
  const attachment = o.attachment === null ? null : attachmentRefOf(o.attachment);
  if (o.attachment !== null && !attachment) return null;
  if (Object.hasOwn(o, "note") && typeof o.note !== "string") return null;
  return { slot: o.slot, attachment, ...(typeof o.note === "string" ? { note: o.note } : {}) };
}

// ── Attachment resolution policy ───────────────────────────────────────────────────────────────
// WHAT a detected ref is allowed to become on a report surface, as opposed to what counts as a ref
// at all (above). Every surface that resolves attachment bytes reads these from here — the bun
// driver by direct import, run-payload.js and zip-report-core.js through the same
// run-report-core channel that already supplies `collectStreamAttachmentRefs` — because three
// hand-kept copies of a policy drift silently, and unlike detection there is no parity fixture
// that would notice.

/**
 * Largest attachment inlined as a `data:` URI. Past this the viewer shows its "in the session
 * bundle, not embedded" note: an exported report has to stay a portable single file, not carry
 * arbitrary megabytes of media.
 */
export const ATTACHMENT_INLINE_MAX_BYTES = 512 * 1024;

/** Per-session ceiling on resolved attachments, so one pathological session cannot exhaust a surface. */
export const MAX_ATTACHMENTS_PER_SESSION = 200;

/**
 * Total decompressed bytes one session's attachments may occupy when a surface materializes them
 * up front — today the zip viewer, which inflates each referenced file into an object URL while
 * building the report. The count ceiling alone does not bound this: 200 refs at a few hundred MB
 * each is an archive that decompresses into the tab before a single attachment is opened. Refs past
 * the budget keep their "in the session bundle, not embedded" note.
 */
export const ATTACHMENT_MATERIALIZE_MAX_TOTAL_BYTES = 64 * 1024 * 1024;

/**
 * Total ENCODED bytes the attachments of one standalone report FILE may add to it — the length of
 * the `data:` URIs themselves, not the files behind them, because that is what lands in the HTML.
 * The count ceiling does not bound this: the policy permits 200 files of 512 KiB, which is 100 MiB
 * of media and ~137 MiB base64-encoded, while the daemon's share route refuses HTML over
 * `SHARE_HTML_MAX_BYTES` (64 MiB) — so Share would fail outright on a report well inside every
 * other limit. Half that ceiling, leaving the other half for the trace, logs and screenshots that
 * share the file. Refs past the budget keep their "in the session bundle, not embedded" note.
 *
 * Per FILE, not per session, because the limit it defends is the file's. That distinction only
 * bites where one file holds many sessions: `readAttachments` (the CLI, which writes every session
 * of a run into one HTML) therefore threads a single budget across its session loop, while
 * `collectAttachments` charges per call because each daemon-built document carries exactly one
 * session. A per-session budget in the CLI would let ten sessions embed ten times this ceiling.
 */
export const ATTACHMENT_EMBED_MAX_TOTAL_BYTES = 32 * 1024 * 1024;

/**
 * Read budgets for the event streams themselves, applied by every surface that turns
 * `events/*.ndjson` into an EventStream: the CLI's filesystem walk sizes each file before reading
 * it, and the zip viewer sizes each archive entry before inflating it. A stream is decompressed in
 * full before a single line is decoded, so a small archive holding one highly compressible stream
 * is otherwise an out-of-memory tab. Streams past either budget are skipped, not truncated — half
 * an ndjson file is a lie about what the session recorded.
 */
export const MAX_EVENT_STREAM_BYTES = 64 * 1024 * 1024;
export const MAX_EVENT_STREAMS_TOTAL_CHARS = 256 * 1024 * 1024;

/**
 * MIME types an attachment's bytes may become a `data:`/`blob:` source for — exactly the ones the
 * lightbox hands to a native `<audio>`/`<video>`/`<img>` element, in attribute-safe spellings.
 * Deliberately narrow: a hostile archive must not be able to turn an attachment into a same-origin
 * document.
 */
export const ATTACHMENT_MIME = /^(audio|video|image)\/[a-z0-9][a-z0-9.+-]*$/i;

/**
 * True for a path that stays inside the session directory: relative, forward slashes, no `.` or
 * `..` segment. A traversal-shaped path must not become a `/static` URL the browser normalizes out
 * of the session's own tree, nor an archive lookup that escapes it.
 */
export function isSafeSessionRelativePath(path: string): boolean {
  if (!path || typeof path !== "string" || path.charAt(0) === "/" || path.includes("\\") || path.includes("\0")) return false;
  return path.split("/").every((seg) => seg !== "" && seg !== "." && seg !== "..");
}

/**
 * Depth-first sweep of a decoded event payload for embedded attachment refs, in document order —
 * the mirror of Kotlin `AttachmentRef.findAll`. Does not descend into a matched ref.
 */
export function findAttachmentRefs(value: unknown): AttachmentRef[] {
  const found: AttachmentRef[] = [];
  const walk = (v: unknown) => {
    if (v == null || typeof v !== "object") return;
    if (Array.isArray(v)) { v.forEach(walk); return; }
    const ref = attachmentRefOf(v);
    if (ref) found.push(ref);
    else Object.values(v).forEach(walk);
  };
  walk(value);
  return found;
}

/**
 * Every attachment ref embedded in a session's event streams, in stream order: generic events'
 * payloads (each `d` is the exact JSON.stringify of the decoded payload — re-parsed here; a
 * payload past the size backstop no longer parses and simply contributes nothing) plus formatted
 * rows' raw payloads. Callers dedupe by path as needed.
 */
export function collectStreamAttachmentRefs(streams: EventStream[] | null | undefined): AttachmentRef[] {
  const refs: AttachmentRef[] = [];
  for (const stream of streams || []) {
    for (const mark of stream.stage || []) if (mark.attachment) refs.push(mark.attachment);
    for (const e of stream.events || []) {
      try { refs.push(...findAttachmentRefs(JSON.parse(e.d))); } catch { /* truncated/non-JSON payload */ }
    }
    for (const row of stream.rows || []) {
      for (const raw of row.raw || []) refs.push(...findAttachmentRefs(raw));
    }
  }
  return refs;
}

const clampText = (value: unknown, max: number): string => {
  const s = typeof value === "string" ? value : value == null ? "" : String(value);
  return s.length > max ? `${s.slice(0, max)}…` : s;
};

/**
 * Validated `RowField.href`: an absolute http(s) URL within the field-value budget, else null.
 * Validated once here at embed time so the viewer only ever sees renderable link targets (it
 * still re-checks before emitting an anchor — the embedded payload is data, not trusted markup).
 */
export function safeFieldHref(value: unknown): string | null {
  if (typeof value !== "string" || !value || value.length > CAPS.fieldValue) return null;
  try {
    const url = new URL(value);
    return url.protocol === "https:" || url.protocol === "http:" ? url.href : null;
  } catch {
    return null;
  }
}

const clampKv = (kv: unknown, maxEntries: number): RowField[] | null => {
  if (!Array.isArray(kv)) return null;
  const out = kv
    .filter((f) => f && typeof f === "object")
    .slice(0, maxEntries)
    .map((f: { k?: unknown; v?: unknown; href?: unknown }) => {
      const field: RowField = {
        k: clampText(f.k, CAPS.fieldKey),
        v: clampText(f.v, CAPS.fieldValue),
      };
      const href = safeFieldHref(f.href);
      if (href) field.href = href;
      return field;
    })
    .filter((f) => f.k || f.v);
  return out.length ? out : null;
};

// Raw payloads are embedded as JSON VALUES (compact — the viewer pretty-prints on expand). Only a
// pathological entry (unserializable, or past the size backstop) degrades to a (truncated) string.
const clampRawEntry = (value: unknown): unknown => {
  let json: string | undefined;
  try {
    json = JSON.stringify(value);
  } catch {
    json = undefined;
  }
  // Unserializable either way (throw, or stringify-to-undefined: functions, symbols) — degrade to
  // a bounded string so nothing bypasses the backstop.
  if (json === undefined) return clampText(String(value), MAX_VALUE_CHARS);
  return json.length > MAX_VALUE_CHARS ? `${json.slice(0, MAX_VALUE_CHARS)}…` : value;
};

/** Author row → embedded row: validate, serialize structured parts, enforce every budget. */
const clampRow = (row: FormatterRowInput | null | undefined): FormattedRow | null => {
  if (!row || typeof row !== "object" || typeof row.label !== "string" || !row.label) return null;
  const out: FormattedRow = {
    t: typeof row.t === "number" ? row.t : null,
    label: clampText(row.label, CAPS.label),
  };
  // An interval's end only when it is one: a finite instant after the row's own start.
  if (out.t != null && typeof row.endT === "number" && Number.isFinite(row.endT) && row.endT > out.t) out.endT = row.endT;
  if (row.tone === "ok" || row.tone === "warn" || row.tone === "error") out.tone = row.tone;
  if (Array.isArray(row.badges)) {
    const badges = row.badges
      .filter((b) => b && typeof b === "object" && b.text != null && b.text !== "")
      .slice(0, CAPS.badges)
      .map((b) => {
        const badge: RowBadge = { text: clampText(b.text, CAPS.badgeText) };
        if (b.tone === "ok" || b.tone === "warn" || b.tone === "error") badge.tone = b.tone;
        return badge;
      });
    if (badges.length) out.badges = badges;
  }
  const fields = clampKv(row.fields, CAPS.fields);
  if (fields) out.fields = fields;
  if (Array.isArray(row.raw)) {
    const raw = row.raw
      .filter((r) => r != null)
      .slice(0, CAPS.raw)
      .map(clampRawEntry);
    if (raw.length) out.raw = raw;
  }
  return out;
};

const FOLDS: ReadonlyArray<NonNullable<LaneOptions["fold"]>> = ["any", "label", "none"];
const MAX_LANE_TITLE = 80;

/**
 * [formatter]'s lane options for the stream [name]. A title names a stream a `prefix.*` pattern
 * matched by what follows the prefix, the device of a pair session's `<stream>.<device>`.
 */
function formatterLane(formatter: EventStreamFormatter, name: string): ReturnType<typeof laneOptionsOf> {
  const lane = laneOptionsOf(formatter.lane);
  if (!lane.title || formatter.streams.includes(name)) return lane;
  const prefix = formatter.streams.find((s) => s.endsWith(".*") && name.startsWith(s.slice(0, -1)))?.slice(0, -1);
  const suffix = prefix ? name.slice(prefix.length) : "";
  return suffix ? { ...lane, title: `${lane.title} (${suffix})` } : lane;
}

/**
 * The lane facts a stream's owner declared ([options]: a formatter's `lane`, or a derived stream's
 * in `events/derived.json`), keeping only the values the report knows, so a typo never breaks a lane.
 */
export function laneOptionsOf(options: unknown): { title?: string; shown?: true; fold?: NonNullable<LaneOptions["fold"]> } {
  if (!options || typeof options !== "object") return {};
  const { title, shown, fold } = options as { title?: unknown; shown?: unknown; fold?: unknown };
  return {
    ...(typeof title === "string" && title.trim() ? { title: title.trim().slice(0, MAX_LANE_TITLE) } : {}),
    ...(shown === true ? { shown: true as const } : {}),
    ...(typeof fold === "string" && (FOLDS as readonly string[]).includes(fold) ? { fold: fold as NonNullable<LaneOptions["fold"]> } : {}),
  };
}

/**
 * Run a formatter over a stream's decoded entries. Null (→ generic fallback) when the formatter
 * throws, returns a non-array, or produces no usable rows — a formatter can never lose data, only
 * decline to improve its rendering.
 */
export function formatRows(
  formatter: EventStreamFormatter,
  entries: FormatterEntry[],
  ctx?: FormatterContext,
): FormattedRow[] | null {
  let produced: Array<FormatterRowInput | null | undefined>;
  try {
    produced = formatter.format(entries, ctx ?? { sessionPassed: false });
  } catch {
    return null;
  }
  if (!Array.isArray(produced)) return null;
  const rows = produced.map(clampRow).filter((r): r is FormattedRow => r != null).slice(0, CAPS.rows);
  return rows.length ? rows : null;
}

/** Run and bound a formatter's Compare-only canonical payload projection. */
function formatComparisonValues(
  formatter: EventStreamFormatter,
  entries: FormatterEntry[],
  ctx?: FormatterContext,
): unknown[] | null {
  if (typeof formatter.comparisonValues !== "function") return null;
  let produced: unknown[] | null;
  try {
    produced = formatter.comparisonValues(entries, ctx ?? { sessionPassed: false });
  } catch {
    return null;
  }
  if (!Array.isArray(produced) || !produced.length) return null;
  return produced.slice(0, CAPS.rows).map(clampRawEntry);
}

/**
 * The whole pipeline for one `events/` file: raw lines in, embeddable EventStream out (null when
 * the file isn't a well-formed events stream). Every line is kept — with a matching formatter as
 * netlog-style rows (the formatter sees `ctx` and may size-budget raw payloads of passed
 * sessions), without one as generic events embedded in full. `clockSync` (the session's
 * `session_device_clock.json`) puts device-clock lines on the host timeline the rest of the report uses.
 */
export function buildEventStream(
  fileName: string,
  lines: string[],
  formatters: EventStreamFormatter[] = [],
  ctx?: FormatterContext,
  clockSync?: DeviceClockSync | null,
): EventStream | null {
  const name = parseStreamFileName(fileName);
  if (!name) return null;
  const nonBlank = lines.filter((l) => l.trim());
  const clockTrack = clockTrackForStream(clockSync, name);
  const decoded = nonBlank
    .map((line) => ({ line, entry: decodeEventLine(line) }))
    .filter((source): source is { line: string; entry: FormatterEntry } => source.entry != null)
    // A line naming the stream whose clock stamped it converts on that one's device, even when it has no readings.
    .map(({ line, entry }) => ({ line, entry: toHostClock(entry, entry.clockStream ? clockTrackForStream(clockSync, entry.clockStream) : clockTrack) }));
  if (!decoded.length) return null;

  const formatter = formatterForStream(formatters, name);
  const entries = decoded.map(({ entry }) => {
    if (!formatter?.normalizeEntry) return entry;
    try {
      const upgraded = formatter.normalizeEntry({ ...entry }, ctx ?? { sessionPassed: false });
      // A trusted data upgrade cannot fabricate a clock or reorder/filter source occurrences.
      if (!upgraded || typeof upgraded !== "object" || !Object.hasOwn(upgraded, "data")) return entry;
      return { ...entry, data: upgraded.data, stageOpenLabel: upgraded.stageOpenLabel, stageObserved: upgraded.stageObserved };
    } catch { return entry; }
  });
  const stage: StageOccurrence[] = [];
  entries.forEach((entry, index) => {
    const mark = stageMarkOf(entry.data);
    if (!mark || entry.clock === "device" || entry.t == null || !Number.isFinite(entry.t)) return;
    // Explicit-null envelopes keep their raw shape, but their sibling marks are not payload marks.
    // Inspect the source: a real domain payload may itself have timeMs and data: null.
    const source = JSON.parse(decoded[index].line);
    if (typeof source.timeMs === "number" && Object.hasOwn(source, "data") && source.data === null) return;
    if (mark.attachment && !isSafeSessionRelativePath(mark.attachment.path)) return;
    stage.push({ ...mark, t: entry.t, index,
      ...(typeof entry.stageOpenLabel === "string" ? { openLabel: clampText(entry.stageOpenLabel, CAPS.label) } : {}),
      ...(entry.stageObserved === true ? { observed: true } : {}),
    });
  });
  const staged = stage.length ? { stage } : {};
  const rows = formatter ? formatRows(formatter, entries, ctx) : null;
  // The lane is the formatter's whether or not it improved the rows, so it behaves as declared either way.
  const lane = formatter ? formatterLane(formatter, name) : {};
  // Not a line still on the device clock with no reading to move it: the generic path keeps those off the step timeline.
  if (!formatter && entries.every((e) => e.row && e.clock !== "device")) {
    // Every line carries its own row, each keeping its payload, so the rows lose nothing. A row that
    // cannot be read leaves the stream to the generic path below, never out of the report.
    let own: FormattedRow[] = [];
    try {
      own = entries.map((e) => clampRow({ ...e.row!, t: e.t, raw: [e.data] })).filter((r): r is FormattedRow => r != null);
    } catch {
      own = [];
    }
    if (own.length === entries.length) return { name, ...staged, total: own.length, truncated: own.length > CAPS.rows, events: [], rows: own.slice(0, CAPS.rows) };
  }
  if (rows) {
    const comparisonNames = formatter?.comparisonNames;
    const declaredComparisonName = comparisonNames && Object.prototype.hasOwnProperty.call(comparisonNames, name)
      ? comparisonNames[name]
      : undefined;
    const comparisonValues = declaredComparisonName && formatter.comparisonValues
      ? formatComparisonValues(formatter, entries, ctx)
      : null;
    // A formatter that declares a projection must produce it successfully before its alias is
    // exposed. Falling back to raw rows under the canonical key would compare different schemas.
    const comparisonName = declaredComparisonName && (!formatter.comparisonValues || comparisonValues)
      ? declaredComparisonName
      : undefined;
    return {
      name,
      ...staged,
      ...(comparisonName ? { comparisonName } : {}),
      ...(comparisonValues ? { comparisonValues } : {}),
      total: rows.length,
      truncated: false,
      events: [],
      rows,
      ...lane,
    };
  }

  const events: SessionEvent[] = [];
  for (const entry of entries) {
    let d: string;
    try {
      d = JSON.stringify(entry.data) ?? String(entry.data);
    } catch {
      continue;
    }
    if (d.length > MAX_VALUE_CHARS) d = `${d.slice(0, MAX_VALUE_CHARS)}…`;
    events.push(entry.clock === "device" ? { t: entry.t, d, clock: "device" } : { t: entry.t, d });
  }
  if (!events.length) return null;
  return {
    name,
    total: nonBlank.length,
    truncated: false,
    events,
    ...staged,
    ...lane,
  };
}

/** The session's `events/derived.json`: the streams a survey file's `stream()` wrote there. */
export const DERIVED_STREAMS_FILE = "derived.json";
/** Far past any real manifest (a few hundred bytes a stream); a bigger one is not read into memory. */
export const DERIVED_STREAMS_MAX_BYTES = 1024 * 1024;

/** Far past the sources any real stream names; a longer list is cut, never read in full. */
export const DERIVED_FROM_MAX = 20;

/**
 * Lane facts for the derived streams `events/derived.json` lists: each one's title, fold and how long it
 * took to derive, when it has them, and the streams and logs it was derived from (empty when the
 * manifest predates recording them).
 * Empty for a file that is absent, unreadable, or not that manifest.
 */
export function derivedLanes(json: string | null): Map<string, { title?: string; derivedFrom: string[]; fold?: NonNullable<LaneOptions["fold"]>; deriveMs?: number }> {
  const out = new Map<string, { title?: string; derivedFrom: string[]; fold?: NonNullable<LaneOptions["fold"]>; deriveMs?: number }>();
  if (!json) return out;
  try {
    const m = JSON.parse(json);
    const streams = m && typeof m === "object" ? m.streams : null;
    if (!streams || typeof streams !== "object" || Array.isArray(streams)) return out;
    for (const name of Object.keys(streams)) {
      const entry = streams[name];
      const title = entry?.title;
      const from = Array.isArray(entry?.derivedFrom) ? entry.derivedFrom : [];
      const derivedFrom = [...new Set(from.filter((s: unknown): s is string => typeof s === "string" && s !== "").map((s: string) => clampText(s, CAPS.label)))].slice(0, DERIVED_FROM_MAX) as string[];
      const { fold } = laneOptionsOf(entry?.lane);
      const ms = entry?.ms;
      const deriveMs = typeof ms === "number" && Number.isFinite(ms) && ms >= 0 ? Math.round(ms) : undefined;
      out.set(name, { ...(typeof title === "string" && title ? { title: clampText(title, CAPS.label) } : {}), derivedFrom, ...(fold ? { fold } : {}), ...(deriveMs !== undefined ? { deriveMs } : {}) });
    }
  } catch {
    // Not the manifest: no stream is derived.
  }
  return out;
}

/** Far past the derived streams any session holds; the rest are left off the report's list. */
export const DERIVED_STATUS_MAX = 100;

/**
 * Every stream `events/derived.json` ([json]) lists, in its order, with its row count, how long it
 * took to derive and why it failed, for the report's Run details. Unlike the lanes, this keeps the
 * streams that failed or found nothing, which have no lane to say so. Empty for a file that is
 * absent, unreadable, or not that manifest.
 */
export function derivedStreamStatus(json: string | null): DerivedStreamStatus[] {
  const out: DerivedStreamStatus[] = [];
  if (!json) return out;
  try {
    const m = JSON.parse(json);
    const streams = m && typeof m === "object" ? m.streams : null;
    if (!streams || typeof streams !== "object" || Array.isArray(streams)) return out;
    for (const name of Object.keys(streams).slice(0, DERIVED_STATUS_MAX)) {
      const entry = streams[name];
      if (!entry || typeof entry !== "object") continue;
      const { title, rows, ms, error } = entry;
      out.push({
        name: clampText(name, CAPS.label),
        ...(typeof title === "string" && title ? { title: clampText(title, CAPS.label) } : {}),
        rows: typeof rows === "number" && Number.isFinite(rows) && rows >= 0 ? Math.trunc(rows) : 0,
        ...(typeof ms === "number" && Number.isFinite(ms) && ms >= 0 ? { ms: Math.round(ms) } : {}),
        // A failure with an empty message is still a failure: an older writer recorded it as "".
        ...(typeof error === "string" ? { error: clampText(error || "failed without a message", CAPS.label) } : {}),
      });
    }
  } catch {
    // Not the manifest: nothing to list.
  }
  return out;
}

/**
 * Marks each of [streams] that `events/derived.json` ([json]) lists as derived: its lane opens by
 * default, under the stream's title, saying what it was derived from and how long that took, and folding as it declares
 * unless the formatter that owns it already set a fold. Shared by the CLI report and
 * the archive viewer, so one session shows the same lanes in both.
 */
export function applyDerivedLanes(streams: EventStream[], json: string | null): void {
  const lanes = derivedLanes(json);
  for (const stream of streams) {
    const lane = lanes.get(stream.name);
    if (lane) Object.assign(stream, { shown: true, derivedFrom: lane.derivedFrom }, lane.title ? { title: lane.title } : {}, lane.fold && !stream.fold ? { fold: lane.fold } : {}, lane.deriveMs !== undefined ? { deriveMs: lane.deriveMs } : {});
  }
}
