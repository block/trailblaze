// Headless generator for the interactive Trailblaze run report. This is the CLI/CI counterpart to
// the in-app "Share as HTML" button: it reuses the SAME extraction + renderer (run-report-core.js)
// so the file a CI run emits is byte-for-byte the same artifact a user would Share from Trail Runner.
//
// TypeScript run directly by bun (no transpile step for this file — bun strips types in memory).
// Types come from the ambient run-report-types.d.ts, compiled together via the tsconfig.json at
// xyz/block/trailblaze/ (`tsc --noEmit` gate in the TypeScript unit-test CI step).
//
// The Kotlin side (RunReportGenerator) copies this file and run-report-core.js (the transpiled
// artifact of run-report-core.ts) into a temp dir, writes an input JSON describing the run(s),
// then invokes:  bun run-report-cli.ts <input.json> <output.html>
//
// `logs` is the verbatim array of a session's Trailblaze log records (the same JSON the daemon serves
// to the web app at /trailrunner/api/session/{id}/logs). `sessionDir` is where screenshots live.
import { createHash } from "crypto";
import { createRequire } from "module";
import { spawn, spawnSync } from "child_process";
import { existsSync, readFileSync, readdirSync, realpathSync, renameSync, rmSync, statSync, writeFileSync } from "fs";
import { availableParallelism } from "os";
import { basename, join, sep } from "path";
import { gzipSync } from "zlib";
import {
  ATTACHMENT_EMBED_MAX_TOTAL_BYTES, ATTACHMENT_INLINE_MAX_BYTES, ATTACHMENT_MIME, MAX_ATTACHMENTS_PER_SESSION, MAX_EVENT_STREAM_BYTES,
  MAX_EVENT_STREAMS_TOTAL_CHARS, buildEventStream, collectStreamAttachmentRefs, DERIVED_STREAMS_FILE, DERIVED_STREAMS_MAX_BYTES, applyDerivedLanes, derivedStreamStatus, rootNetworkStreamFiles,
  isSafeSessionRelativePath, resolveFormatterModule,
} from "./run-report-events";
import { MAX_TRACE_BYTES, parseTraceFileText } from "./run-report-trace-spans";
import { DERIVED_MANIFEST_PATH, MAX_DERIVED_MANIFEST_BYTES, MAX_SURVEYS_BYTES, SURVEYS_FILE, mergeRunWarnings, runWarningsFromDerivedStreams, runWarningsFromSurveys } from "./run-report-warnings";
import { DEVICE_CLOCK_FILE_NAME, DEVICE_CLOCK_MAX_BYTES, type DeviceClockSync, parseDeviceClockSync } from "./device-clock-sync";

/** The input JSON RunReportGenerator writes (one entry per session in the report). */
interface DriverInput {
  generatedAt?: string;
  /** Canonical hosted URL baked into the report so its Copy link works from any serving location. */
  shareUrl?: string;
  /**
   * The multi-run report this document's runs also belong to (the daemon's `/report` when it
   * serves one session). A single-run document links its Compare there, scoped by session id.
   */
  allRunsUrl?: string;
  /** File names of event-formatter modules staged beside this driver (see run-report-events.ts). */
  formatters?: string[];
  /**
   * When true (the --full-report-payloads CLI flag), formatters embed full event payloads even
   * for passed sessions — the report size budgets are bypassed entirely.
   */
  fullEventPayloads?: boolean;
  /**
   * File name (beside this driver) of the Kotlin/JS selector-engine bundle RunReportGenerator
   * staged from its JAR resources, when present. Embedded once per report — gz+base64 past the
   * shared inline threshold — so the UI Inspector can compute selector suggestions offline.
   */
  selectorEngine?: string;
  /**
   * When set, local screenshots and the session recording are REFERENCED at
   * `<imageBaseUrl><sessionId>/<file>` instead of base64-embedded (see [localShotUrl]). Absent —
   * the default — embeds every image, which is what makes a report a portable single file.
   *
   * Screenshots that are ALREADY absolute URLs (a device-farm leg — see [isRemoteScreenshot]) pass
   * through unchanged either way; this switch governs only the images that live on disk.
   */
  imageBaseUrl?: string | null;
  /**
   * Per-attachment embed ceiling for event-payload attachment refs (bytes). An attachment at or
   * under it embeds as a `data:` URI; over it the record still renders but the lightbox shows the
   * "in the session bundle, not embedded" note. Defaults to [ATTACHMENT_INLINE_MAX_BYTES].
   */
  attachmentInlineMaxBytes?: number;
  sessions?: Array<{
    meta?: RunMeta;
    recordingYaml?: string | null;
    originalYaml?: string | null;
    sessionDir: string;
    logs?: TrailblazeLogRecord[];
  }>;
}

const require = createRequire(import.meta.url);
// The renderer is loaded at runtime (in main) from the sibling transpiled artifact; assert its API
// surface here so this driver typechecks against the same contract the viewer implements. Loaded
// lazily so the test suite can import this module's exported helpers without staging the artifact.
type ReportCore = {
  extractTrace(logs: TrailblazeLogRecord[]): RawTraceRow[];
  extractLlmLogs(logs: TrailblazeLogRecord[]): RawLlmRow[];
  extractLlmTranscripts(llmLogs: RawLlmRow[]): LlmTranscripts | null;
  traceHierarchies(trace: RawTraceRow[], sessionPassed: boolean): Record<string, unknown> | null;
  traceScreenshotFiles(trace: RawTraceRow[]): string[];
  captureFrameFiles(logs: TrailblazeLogRecord[]): string[];
  isSelectorAnalyzableTree(hierarchy: unknown): boolean;
  // From the bundle, not a staged sibling: the strings reader imports viewer modules that are
  // only reachable through it.
  extractVisibleStrings(logs: unknown[] | null | undefined): VisibleStringsScreen[] | null;
  visibleStringsShotFiles(lines: VisibleStringsScreen[] | null | undefined): string[];
  sidecarScript(text: string): string;
  buildMultiReportHtml(args: { generatedAt?: string; shareUrl?: string; allRunsUrl?: string; sessions: SessionInput[]; selectorEngine?: SelectorEnginePayload | null }): string;
};

const MIME = { png: "image/png", jpg: "image/jpeg", jpeg: "image/jpeg", webp: "image/webp", gif: "image/gif" };
const MAX_LOG_BYTES = 5 * 1024 * 1024; // skip device/network logs over 5MB
const MAX_LOG_LINES = 5000; // keep only the tail
const CAPTURE_METADATA_FILE_NAME = "capture_metadata.json";

function dataUri(path: string): string | null {
  try {
    const bytes = readFileSync(path);
    const ext = (path.split(".").pop() || "").toLowerCase();
    const mime = MIME[ext] || "image/png";
    return `data:${mime};base64,${bytes.toString("base64")}`;
  } catch {
    return null;
  }
}

// The session recording the report embeds and plays (capture's VIDEO_WEBM artifact, or the mp4
// VIDEO artifact iOS and web capture produce). Refuses anything over CLIP_MAX_BYTES: a VP9 encode
// of a normal session is a few hundred KB, so an oversized one means an unusually long run or a
// host whose encode came out badly, and silently inlining tens of MB of base64 into a document
// that has to parse on open is worse than falling back to per-step screenshots.
const CLIP_MAX_BYTES = 12 * 1024 * 1024;

const CLIP_MIME = { webm: "video/webm", mp4: "video/mp4" };

/**
 * ONE embed allowance for all of a report's media, spent by every session's recording AND every
 * session's attachments, charged in the encoded bytes each one adds to the document.
 *
 * Per-file caps are not a bound on the file: a report holds as many sessions as the run had, and
 * six recordings just under the per-recording cap inline over 96 MiB of base64 on their own. Nor
 * do separate per-feature budgets bound it, which is why recordings and attachments share this
 * one: two independent 32 MiB allowances is 64 MiB of media before a single byte of trace, log or
 * screenshot — the whole ceiling the Share route refuses HTML above. The reserved headroom is the
 * other half of that ceiling, which is why the allowance is half of it rather than all of it.
 *
 * Recordings charge before attachments, so a squeeze falls on attachments. Refusing a recording
 * saves less than it costs, because the per-step screenshots it falls back to are embedded anyway;
 * refusing an attachment saves all of it, because its fallback is a one-line note.
 */
export type MediaBudget = { remaining: number };

export function newMediaBudget(totalBytes: number = ATTACHMENT_EMBED_MAX_TOTAL_BYTES): MediaBudget {
  return { remaining: totalBytes };
}

/**
 * `readVideo`'s embed resolver, charged against a report's media budget. The default resolver
 * embeds without one, which is right for a caller building a single run; a report holding a batch
 * has to spend one allowance across all of them.
 */
export function budgetedClipValue(budget: MediaBudget): (path: string) => string | null {
  return (path) => clipDataUri(path, budget)?.uri ?? null;
}

/** Base64 length of `bytes` raw bytes, which is what the document actually pays. */
function base64Bytes(bytes: number): number {
  return Math.ceil(bytes / 3) * 4;
}

function clipDataUri(path: string, budget?: MediaBudget): { uri: string; mime: string } | null {
  try {
    const ext = (path.split(".").pop() || "").toLowerCase();
    const mime = CLIP_MIME[ext];
    if (!mime) return null;
    // Measure before reading: the cap exists so an oversized recording never enters the report,
    // and reading the file just to learn its size would allocate exactly what the cap refuses.
    const size = statSync(path).size;
    if (!size) return null;
    if (size > CLIP_MAX_BYTES) {
      console.error(`video: ${path} is ${Math.round(size / 1024)}KB, over the ${CLIP_MAX_BYTES / 1024 / 1024}MB embed cap; report will use per-step screenshots`);
      return null;
    }
    // Charge what the document pays: the whole `data:` URI, on the same meter the attachments of
    // this same report are charged on, prefix included.
    const prefix = `data:${mime};base64,`;
    const encodedSize = prefix.length + base64Bytes(size);
    if (budget && encodedSize > budget.remaining) {
      console.error(`video: ${path} does not fit the report's remaining ${Math.round(budget.remaining / 1024)}KB media budget; this run will use per-step screenshots`);
      return null;
    }
    const bytes = readFileSync(path);
    if (budget) budget.remaining -= encodedSize;
    return { uri: `${prefix}${bytes.toString("base64")}`, mime };
  } catch {
    return null;
  }
}

// Step screenshots dominate report size: drivers write them at full device resolution and iOS
// emits raw PNGs (200-500KB each), so a long session inlines tens of MB of base64. The report
// renders them in a ~360px-wide timeline column (zoomable), so re-encoding to JPEG capped at
// SCREENSHOT_MAX_HEIGHT keeps them visually identical in context at ~10-20x fewer bytes.
// ffmpeg is Trailblaze's documented media dependency (Hermit-pinned; the capture pipeline already
// assumes it on PATH) — but external report generation must not require it, so every failure
// (no ffmpeg, decode error, result not actually smaller) falls back to inlining the original
// bytes. Screenshots at or under SCREENSHOT_RECOMPRESS_MIN_BYTES (already-compressed WEBPs from
// the Android path are ~30-50KB) skip the subprocess entirely. One ffmpeg per screenshot is the
// bulk of a large report's generation time, so they run as a pool across cores before the
// sessions are assembled (see recompressScreenshots).
const SCREENSHOT_MAX_HEIGHT = 900;
const SCREENSHOT_JPEG_QSCALE = 5; // mjpeg qscale 2(best)..31; 5 ≈ libjpeg quality ~80
const SCREENSHOT_RECOMPRESS_MIN_BYTES = 100 * 1024;

const ffmpegAvailability = new Map<string, boolean>();
function hasFfmpeg(ffmpeg: string): boolean {
  let available = ffmpegAvailability.get(ffmpeg);
  if (available == null) {
    try {
      available = spawnSync(ffmpeg, ["-version"], { stdio: "ignore" }).status === 0;
    } catch {
      available = false;
    }
    ffmpegAvailability.set(ffmpeg, available);
  }
  return available;
}

/** Re-encode one screenshot to a bounded JPEG; null on any failure (caller falls back). */
export function recompressScreenshot(path: string, originalBytes: number, ffmpeg: string): Promise<Buffer | null> {
  // scale=-2:min(ih,MAX): downscale to MAX px tall (keeping aspect, even width for the encoder);
  // an already-short screenshot passes through at its own height. The JPEG is written to stdout
  // (-f mjpeg pipe:1) and collected here - no temp files. The pool already runs one ffmpeg per
  // core, so each is pinned to one thread per stage; left to auto-size, every process spawns a
  // thread per core in the decoder, filter graph and encoder.
  return new Promise((resolve) => {
    let proc: ReturnType<typeof spawn>;
    try {
      proc = spawn(ffmpeg, [
        "-threads", "1", "-i", path,
        "-vf", `scale=-2:'min(ih,${SCREENSHOT_MAX_HEIGHT})'`, "-filter_threads", "1",
        "-frames:v", "1", "-qscale:v", String(SCREENSHOT_JPEG_QSCALE),
        "-threads", "1", "-f", "mjpeg", "pipe:1",
      ], { stdio: ["ignore", "pipe", "ignore"] });
    } catch {
      // spawn throws synchronously for arguments it rejects (e.g. a NUL byte in the path); one
      // screenshot that cannot be encoded must not fail the whole report.
      return resolve(null);
    }
    const chunks: Buffer[] = [];
    let received = 0;
    let discarded = false;
    proc.stdout!.on("data", (chunk: Buffer) => {
      if (discarded) return;
      received += chunk.length;
      // A JPEG that is not smaller than the original is thrown away below, so stop buffering it.
      if (received >= originalBytes) {
        discarded = true;
        chunks.length = 0;
        proc.kill();
        return resolve(null);
      }
      chunks.push(chunk);
    });
    proc.on("error", () => resolve(null));
    proc.on("close", (code) => {
      if (code !== 0) return resolve(null);
      const jpeg = Buffer.concat(chunks);
      // A tiny/flat original keeps its original bytes.
      resolve(jpeg.length ? jpeg : null);
    });
  });
}

/**
 * Re-encode every screenshot in [paths] that is over the budget, [concurrency] ffmpeg processes
 * at a time, keyed by path. A path missing from the result (under the budget, unreadable, or a
 * failed or larger encode) is one [screenshotDataUri] inlines as its original bytes.
 */
export async function recompressScreenshots(
  paths: string[],
  ffmpeg: string = "ffmpeg",
  concurrency: number = availableParallelism(),
): Promise<Map<string, Buffer>> {
  const recompressed = new Map<string, Buffer>();
  const jobs: Array<{ path: string; size: number }> = [];
  for (const path of new Set(paths)) {
    try {
      const size = statSync(path).size;
      if (size > SCREENSHOT_RECOMPRESS_MIN_BYTES) jobs.push({ path, size });
    } catch {
      // Unreadable here is unreadable when inlining too; screenshotDataUri reports it as missing.
    }
  }
  if (jobs.length === 0 || !hasFfmpeg(ffmpeg)) return recompressed;
  let next = 0;
  const worker = async () => {
    while (next < jobs.length) {
      const { path, size } = jobs[next++];
      const jpeg = await recompressScreenshot(path, size, ffmpeg);
      if (jpeg) recompressed.set(path, jpeg);
    }
  };
  await Promise.all(Array.from({ length: Math.min(Math.max(1, concurrency), jobs.length) }, worker));
  return recompressed;
}

/**
 * Device-farm legs don't ship step screenshots inside the session dir: the farm ingest rewrites
 * `screenshotFile` on driver/LLM logs to an absolute artifact URL and downloads only the
 * `final_screenshot` locally. Such a value is a URL, not a path under sessionDir, so it can't be
 * read off disk — it's handed to the viewer for the browser to load.
 */
export function isRemoteScreenshot(file: string): boolean {
  return /^https?:\/\//i.test(file);
}

/**
 * What the viewer interpolates into `src="…"` for a remote screenshot: the URL, reserialized.
 *
 * Deliberately NOT fetched and inlined here. `screenshotFile` comes from session-log JSON, so
 * fetching it would let a crafted or corrupted log point report generation at any host the
 * generating machine can reach and embed the response in the report — an exfiltration path out of
 * a CI job. Letting the browser load it keeps that surface where it already was: this mirrors
 * [StoryboardHtmlBuilder]'s handling of the same remote-URL case, which also emits the URL for
 * Chromium to fetch. The cost is that farm-leg screenshots need network at view time.
 *
 * Escaping here is load-bearing: the viewer interpolates a shot into the attribute WITHOUT escaping
 * (safe for the base64 data URIs a local screenshot produces), so a URL carrying a `"` would
 * otherwise break out of it. Reserializing through the URL parser rather than `encodeURI`, because
 * a farm URL already carries `%xx` escapes — the artifact key is a percent-encoded path — and
 * `encodeURI` re-encodes the `%` itself, turning `%2F` into `%252F` and making the host reject the
 * request. The parser leaves valid escapes alone while still encoding what would close the
 * attribute.
 */
export function remoteShotValue(url: string): string {
  try {
    return new URL(url).href;
  } catch {
    // Not parseable as a URL, so it can't be normalized — it still must not close the attribute.
    return url.replace(/"/g, "%22");
  }
}

/**
 * What the viewer renders for a LOCAL screenshot or recording when the report links images
 * instead of embedding them (`imageBaseUrl` in the driver input — see [DriverInput.imageBaseUrl]).
 *
 * The emitted key is `<sessionId>/<file>`, the same key the legacy WASM report hands its
 * `window.transformImageUrl` hook and the same one the in-app Share path already fetches
 * (`share-export.tsx` builds this exact `/static/<enc sessionId>/<enc file>` shape), so every
 * hosting environment that already serves that layout keeps working unchanged:
 *
 * - the daemon passes `/static/`, which its `staticFiles("/static", logsRepo.logsDir)` route serves;
 * - CI passes `""`, leaving a document-relative reference that the browser resolves against the
 *   report's own artifact URL — arithmetic identical to what a hosted-report `transformImageUrl`
 *   hook computes for the WASM report, against the same `<sessionId>/<file>` artifact paths the
 *   report step uploads.
 *
 * ESCAPING IS LOAD-BEARING, in two different contexts. The viewer interpolates a screenshot into
 * `src="…"` and a recording into a `<video src="…">` — both WITHOUT escaping, because
 * both were only ever fed base64 data URIs before. So the value must be unable to close EITHER
 * delimiter: percent-encoding each path segment handles `"`, and `'` is encoded explicitly because
 * `encodeURIComponent` leaves it intact. Segments are encoded individually rather than encoding the
 * whole key, so a name that itself contains `/` still yields a real path instead of `%2F` (which no
 * static file route would resolve).
 */
export function localShotUrl(baseUrl: string, sessionId: string, file: string): string {
  // A base is a URL prefix, so it must end in `/` — tolerate a caller that omits it rather than
  // silently emitting `/staticmy_session/shot.webp`.
  const base = baseUrl === "" || baseUrl.endsWith("/") ? baseUrl : `${baseUrl}/`;
  return `${base}${encodePathSegments(sessionId)}/${encodePathSegments(file)}`;
}

/** Percent-encodes each `/`-separated segment, preserving the separators. See [localShotUrl]. */
function encodePathSegments(value: string): string {
  return value
    .split("/")
    .map((segment) => encodeURIComponent(segment).replace(/'/g, "%27"))
    .join("/");
}

/** A screenshot's data URI: its [recompressScreenshots] JPEG when it has one, else the original bytes. */
export function screenshotDataUri(sessionDir: string, file: string, recompressed: ReadonlyMap<string, Buffer>): string | null {
  const path = join(sessionDir, file);
  const jpeg = recompressed.get(path);
  if (jpeg) return `data:image/jpeg;base64,${jpeg.toString("base64")}`;
  return dataUri(path);
}

/** A log file's last MAX_LOG_LINES lines, or null when it is empty, oversized or unreadable. */
function readLogTail(path: string): string | null {
  try {
    const size = statSync(path).size;
    if (size === 0 || size > MAX_LOG_BYTES) return null;
    return readFileSync(path, "utf8").split("\n").slice(-MAX_LOG_LINES).join("\n");
  } catch {
    return null;
  }
}

/**
 * The start device's log file name: device.log, else (matching LogcatParser) a file whose name contains
 * "logcat" or "system_log". A companion's `device-<name>.log` is never it, even one named `logcat`.
 */
function deviceLogFileName(sessionDir: string): string | null {
  try {
    const names = readdirSync(sessionDir);
    if (names.includes("device.log")) return "device.log";
    return names.find((n) => {
      const l = n.toLowerCase();
      return !COMPANION_DEVICE_LOG.test(n) && (l === "device.log" || l.includes("logcat") || l.includes("system_log"));
    }) ?? null;
  } catch {
    return null;
  }
}

// Device log (logcat) of the device the session started on. Skip empty/oversized; keep the tail.
export function readDeviceLog(sessionDir: string): string | null {
  const name = deviceLogFileName(sessionDir);
  return name ? readLogTail(join(sessionDir, name)) : null;
}

/** A companion device's log as the report carries it: the device's configuration name and its log tail. */
export interface CompanionDeviceLogText {
  device: string;
  text: string;
}

/**
 * The device logs of a multi-device session beyond the start device's: each companion's
 * `device-<name>.log` (CaptureFilenames.companionDeviceLog), devices in the order
 * capture_metadata.json lists them, then any it doesn't list. Each is named by the `deviceName` the metadata stamps
 * on it, falling back to the file name's suffix when the metadata is missing (a run cut short before
 * capture published it). `startDevice` is the name the metadata gives the start device's log, so the
 * viewer can label it beside the companions. Empty, oversized and out-of-session files are skipped,
 * the same as the start device's log.
 */
export function readCompanionDeviceLogs(sessionDir: string): { startDevice: string | null; companions: CompanionDeviceLogText[] } {
  const none = { startDevice: null, companions: [] };
  let names: string[];
  try {
    names = readdirSync(sessionDir).filter((n) => COMPANION_DEVICE_LOG.test(n));
  } catch {
    return none;
  }
  const owners = new Map<string, string>();
  try {
    const artifacts: any[] = JSON.parse(readFileSync(join(sessionDir, CAPTURE_METADATA_FILE_NAME), "utf8")).artifacts || [];
    for (const a of artifacts) {
      if (a && a.type === "LOGCAT" && typeof a.filename === "string" && a.deviceName != null && !owners.has(a.filename)) {
        owners.set(a.filename, String(a.deviceName));
      }
    }
  } catch { /* no metadata: fall back to file names */ }
  const deviceOf = (name: string) => owners.get(name) ?? COMPANION_DEVICE_LOG.exec(name)![1];
  // Devices in the order capture first lists them; a device's own logs in bind order —
  // `device-buyer.log`, then `device-buyer-2.log` — which is by length, as they share a prefix.
  // Capture lists a log still being written at stop first, so its order is not the bind order.
  const devices = [...owners.values()];
  const rank = (name: string) => (devices.indexOf(deviceOf(name)) >= 0 ? devices.indexOf(deviceOf(name)) : devices.length);
  names.sort((a, b) => rank(a) - rank(b) || a.length - b.length || (a < b ? -1 : a > b ? 1 : 0));
  const companions: CompanionDeviceLogText[] = [];
  for (const name of names) {
    const path = join(sessionDir, name);
    if (!resolvesInsideSession(sessionDir, path)) continue;
    const text = readLogTail(path);
    if (text == null) continue;
    companions.push({ device: deviceOf(name), text });
  }
  const startFile = deviceLogFileName(sessionDir);
  return { startDevice: (startFile && owners.get(startFile)) || null, companions };
}

/** A companion device's log file name, `device-<name>.log`; group 1 is the name. */
const COMPANION_DEVICE_LOG = /^device-(.+)\.log$/;

// Network log (network.ndjson). One NetworkEvent JSON object per line; keep the fields the viewer
// renders. Skip empty/oversized; keep the last MAX_LOG_LINES events.
export function readNetworkLog(sessionDir: string): NetworkEvent[] | null {
  try {
    const path = join(sessionDir, "network.ndjson");
    if (!existsSync(path) || statSync(path).size > MAX_LOG_BYTES) return null;
    const lines = readFileSync(path, "utf8").split("\n").filter((l) => l.trim()).slice(-MAX_LOG_LINES);
    const out: NetworkEvent[] = [];
    for (const line of lines) {
      try {
        const e = JSON.parse(line);
        out.push({ method: e.method || "", statusCode: e.statusCode ?? null, durationMs: e.durationMs ?? null, urlPath: e.urlPath || e.url || "", phase: e.phase || "", trailPhase: e.trailPhase || null });
      } catch { /* skip malformed line */ }
    }
    return out.length ? out : null;
  } catch {
    return null;
  }
}

/**
 * The session's `trace.json` — the spans `TrailblazeTracer` recorded (see `SessionTraceFile`) —
 * as the slim `TracerSpan` shape the Perfetto export reads (the slimming itself is
 * run-report-trace-spans.ts, shared with the zip viewer and the live document). An absent,
 * oversized or unparseable file yields null. Exported for tests.
 */
export function readTraceFile(sessionDir: string): TracerSpan[] | null {
  try {
    const path = join(sessionDir, "trace.json");
    if (!existsSync(path)) return null;
    const size = statSync(path).size;
    if (size === 0) return null;
    if (size > MAX_TRACE_BYTES) {
      console.error(`trace: skipping ${path} (${size} bytes is over the ${MAX_TRACE_BYTES}-byte cap)`);
      return null;
    }
    return parseTraceFileText(readFileSync(path, "utf8"));
  } catch {
    return null;
  }
}

/**
 * The run's warnings: what its warning surveys found (`surveys.json`), then each derived stream that
 * failed (`events/derived.json`); see run-report-warnings.ts. An absent, oversized or unparseable file
 * adds none. Exported for tests.
 */
export function readRunWarnings(sessionDir: string): RunWarning[] | null {
  return mergeRunWarnings(
    readCapped(join(sessionDir, SURVEYS_FILE), MAX_SURVEYS_BYTES, runWarningsFromSurveys),
    readCapped(join(sessionDir, DERIVED_MANIFEST_PATH), MAX_DERIVED_MANIFEST_BYTES, runWarningsFromDerivedStreams),
  );
}

function readCapped(path: string, maxBytes: number, parse: (text: string) => RunWarning[] | null): RunWarning[] | null {
  try {
    if (!existsSync(path)) return null;
    if (statSync(path).size > maxBytes) {
      console.error(`warnings: skipping ${path} (over the ${maxBytes}-byte cap)`);
      return null;
    }
    return parse(readFileSync(path, "utf8"));
  } catch {
    return null;
  }
}

// Generic session events (`<sessionDir>/events/<name>.ndjson`) — the producer-agnostic
// artifact `xyz.block.trailblaze.events.SessionEvents` writes: any producer drops NDJSON streams
// here and they surface without report-side per-producer code. The line-level decode, the optional
// per-stream formatter pass, and every payload budget live in run-report-events.ts (shared with its
// raw-line tests); this wrapper only owns the filesystem walk.
//
// Event payloads embed in full by default (no last-N window, no preview truncation — see
// run-report-events.ts), bounded by the shared per-stream read cap and per-session total budget
// (MAX_EVENT_STREAM_BYTES / MAX_EVENT_STREAMS_TOTAL_CHARS, which the zip viewer applies to archive
// entries); anything past a small inline threshold is embedded gzipped (the viewer inflates lazily
// via DecompressionStream). Formatters additionally receive the session outcome and may size-budget
// raw payloads of PASSED sessions (grep REPORT_SIZE_BUDGET); sessions that didn't pass always
// embed full payloads, and `--full-report-payloads` opts passed sessions out of the budgets too
// (see formatterContext). A network stream that captures large response bodies is legitimately
// tens of MB on disk and gzips ~10-20x.
// Below this, embed plain JSON: a small events payload stays greppable in the HTML and skips the
// async inflate; only genuinely heavy sessions pay for compression.
const EVENTS_INLINE_MAX_CHARS = 1024 * 1024;

/**
 * Formatter size budgets key off the session outcome: only an affirmative "passed" (see
 * RunReportGenerator.statusLabel) lets a formatter budget raw payloads — failed / cancelled /
 * unknown sessions keep full evidence. `fullEventPayloads` (the `--full-report-payloads` CLI
 * flag) turns budgeting off entirely by presenting every session as not-passed.
 */
export function formatterContext(status: string | undefined, fullEventPayloads: boolean): FormatterContext {
  return { sessionPassed: !fullEventPayloads && status === "passed" };
}

/** The session's measured device clock readings (`session_device_clock.json`), or null when it took none. */
export function readDeviceClockSync(sessionDir: string): DeviceClockSync | null {
  try {
    const path = join(sessionDir, DEVICE_CLOCK_FILE_NAME);
    if (!existsSync(path) || statSync(path).size > DEVICE_CLOCK_MAX_BYTES) return null;
    return parseDeviceClockSync(readFileSync(path, "utf8"));
  } catch {
    return null;
  }
}

/** The session's `events/derived.json`, or null when it is absent, too big, or unreadable. */
function readDerivedManifest(sessionDir: string): string | null {
  try {
    const path = join(sessionDir, "events", DERIVED_STREAMS_FILE);
    if (existsSync(path) && statSync(path).isFile() && statSync(path).size <= DERIVED_STREAMS_MAX_BYTES) return readFileSync(path, "utf8");
  } catch { /* none */ }
  return null;
}

/** Exported for tests. */
export function readEvents(
  sessionDir: string,
  formatters: EventStreamFormatter[],
  ctx: FormatterContext,
): EventStream[] | null {
  try {
    const dir = join(sessionDir, "events");
    const clockSync = readDeviceClockSync(sessionDir);
    // Lane titles only: a manifest that cannot be read costs them, never the captured streams.
    const derived = readDerivedManifest(sessionDir);
    const streams: EventStream[] = [];
    let totalChars = 0;
    // False once the total budget is spent, so later streams are skipped too.
    const add = (path: string, file: string): boolean => {
      try {
        if (statSync(path).size > MAX_EVENT_STREAM_BYTES) {
          console.error(`events: skipping ${file} — exceeds the ${MAX_EVENT_STREAM_BYTES / 1024 / 1024}MB per-stream cap`);
          return true;
        }
        const stream = buildEventStream(file, readFileSync(path, "utf8").split("\n"), formatters, ctx, clockSync);
        if (!stream) return true;
        totalChars += JSON.stringify(stream).length;
        if (totalChars > MAX_EVENT_STREAMS_TOTAL_CHARS) {
          console.error(`events: skipping ${file} and later streams — session events exceed the ${MAX_EVENT_STREAMS_TOTAL_CHARS / 1024 / 1024}MB total budget`);
          return false;
        }
        streams.push(stream);
      } catch { /* skip this stream */ }
      return true;
    };
    let withinBudget = true;
    if (existsSync(dir) && statSync(dir).isDirectory()) {
      for (const file of readdirSync(dir).filter((n) => n.endsWith(".ndjson")).sort()) {
        if (!(withinBudget = add(join(dir, file), file))) break;
      }
    }
    if (withinBudget) {
      for (const file of rootNetworkStreamFiles(readdirSync(sessionDir), streams.map((s) => s.name))) {
        if (!add(join(sessionDir, file), file)) break;
      }
    }
    applyDerivedLanes(streams, derived);
    return streams.length ? streams : null;
  } catch {
    return null;
  }
}

// Attachment refs embedded in event payloads (see collectStreamAttachmentRefs). The bytes live at
// `<sessionDir>/<ref.path>` — by convention under `attachments/` — and are resolved here into the
// SessionPayload.attachments map the lightbox reads: linked (`imageBaseUrl` mode, like screenshots),
// or embedded as a `data:` URI when the file is a browser-renderable media type at or under the
// inline cap. Anything else is deliberately left out of the map — the viewer renders the record
// with a "in the session bundle, not embedded" note, which `sizeBytes` on the ref makes honest.
// The cap, the per-session ceiling, the renderable-MIME rule and the path rule are the SHARED
// attachment policy (run-report-events.ts) — this driver, the daemon payload builder and the zip
// viewer all resolve bytes and must agree. Re-exported here because they were this module's
// public surface first.
export { ATTACHMENT_EMBED_MAX_TOTAL_BYTES, ATTACHMENT_INLINE_MAX_BYTES, isSafeSessionRelativePath };

/**
 * True when `filePath` still lands inside `sessionDir` after symlinks are resolved. The lexical
 * path rule cannot express this — it never touches the filesystem — so it is the two together that
 * make "the bytes belong to this session" true rather than merely well-spelled. An unresolvable
 * path is refused, not assumed safe.
 */
export function resolvesInsideSession(sessionDir: string, filePath: string): boolean {
  try {
    const root = realpathSync(sessionDir);
    const target = realpathSync(filePath);
    return target === root || target.startsWith(root + sep);
  } catch { return false; }
}

export function readAttachments(
  sessionDir: string,
  streams: EventStream[] | null,
  sessionId: string,
  imageBaseUrl: string | null,
  inlineMaxBytes: number = ATTACHMENT_INLINE_MAX_BYTES,
  // Shared by reference across the sessions of ONE report, and with that report's recordings,
  // because the limit it defends is per-FILE: a standalone report holds every session, so a budget
  // re-seeded per session — or a second budget handed to another kind of media — would let the
  // file embed several times the ceiling and fail Share exactly as before.
  embedBudget: MediaBudget = newMediaBudget(),
): Record<string, string> | null {
  const refs = collectStreamAttachmentRefs(streams);
  if (!refs.length) return null;
  // Prototype-free: the keys are producer-authored file names and the shared path rule accepts any
  // single segment, so `attachments['__proto__'] = uri` on a plain object would go through
  // Object.prototype's setter and set nothing. Serialized as JSON, where the null prototype is
  // invisible. `mimeByPath` is a Map for the same reason.
  const attachments: Record<string, string> = Object.create(null);
  // Unsafe paths are dropped BEFORE the cap, matching run-payload.js and zip-report-core.js: a
  // session carrying traversal-shaped refs would otherwise spend cap slots on paths no surface
  // resolves, and the three would disagree about which of the first 200 files they carry.
  // One pass, first ref wins: a Map keeps document order like the Set it replaces, and carries each
  // path's MIME with it instead of re-scanning the whole ref list per path below.
  const mimeByPath = new Map<string, string>();
  for (const ref of refs) if (!mimeByPath.has(ref.path)) mimeByPath.set(ref.path, ref.mimeType);
  const paths = [...mimeByPath.keys()].filter(isSafeSessionRelativePath);
  if (paths.length > MAX_ATTACHMENTS_PER_SESSION) {
    console.error(`attachments: embedding only the first ${MAX_ATTACHMENTS_PER_SESSION} of ${paths.length} referenced attachment files`);
  }
  // Aggregate budget for the embedded path, charged in ENCODED bytes: the per-file cap and the
  // count ceiling together still permit ~137 MiB of base64 in a file that has to stay openable and
  // that Share posts back to a route refusing HTML over 64 MiB. Refs past it keep their in-bundle
  // note. Link mode is unaffected — it embeds nothing.
  let skippedForBudget = 0;
  for (const path of paths.slice(0, MAX_ATTACHMENTS_PER_SESSION)) {
    const filePath = join(sessionDir, path);
    try {
      if (!existsSync(filePath)) continue;
      // `isSafeSessionRelativePath` is LEXICAL, so it cannot see that `attachments/take.wav` is a
      // symlink to somewhere else on the host. statSync/readFileSync follow it and would embed
      // those bytes in a standalone report under the ref's own declared MIME. Containment is
      // therefore re-checked on the resolved target, the same boundary the CI enumerator applies.
      if (!resolvesInsideSession(sessionDir, filePath)) continue;
      if (imageBaseUrl != null) {
        // Linked mode, same switch as screenshots: reference the daemon/CI static tree.
        attachments[path] = localShotUrl(imageBaseUrl, sessionId, path);
        continue;
      }
      const mime = mimeByPath.get(path) || "";
      if (!ATTACHMENT_MIME.test(mime)) continue;
      const size = statSync(filePath).size;
      if (size > inlineMaxBytes) continue;
      // TEST the budget before reading, but CHARGE it after. base64 is a fixed expansion, so the
      // encoded length is exact from the file size — a file that cannot fit is skipped without
      // spending a read and an encode on bytes that get thrown away. The subtraction still waits
      // for the read to succeed: `statSync` passes on a directory or an unreadable file, and
      // charging one of those would spend shared capacity on an attachment that contributes no
      // bytes, pushing readable attachments in LATER sessions under the note for no reason.
      const prefix = `data:${mime.toLowerCase()};base64,`;
      if (prefix.length + 4 * Math.ceil(size / 3) > embedBudget.remaining) { skippedForBudget++; continue; }
      const uri = prefix + readFileSync(filePath).toString("base64");
      embedBudget.remaining -= uri.length;
      attachments[path] = uri;
    } catch { /* unreadable file → present-in-bundle note */ }
  }
  if (skippedForBudget) {
    console.error(`attachments: ${skippedForBudget} attachment(s) left as bundle-only notes; ${embedBudget.remaining} bytes of this report's media budget were left`);
  }
  return Object.keys(attachments).length ? attachments : null;
}

// Device/network logs ride the same gzip+base64 transport as events (the viewer inflates lazily
// via DecompressionStream when the tab first needs them). Logs are the largest field in many
// reports (a capped logcat tail is still ~800KB of text, gzipping ~10x); below the threshold they
// stay plain so small logs remain greppable in the HTML and skip the async inflate.
const LOG_INLINE_MAX_CHARS = 64 * 1024;

/** Splits a payload into an inline value vs a gzip+base64 blob at `maxInlineChars`. */
function packGz<T>(value: T | null, encode: (value: T) => string, maxInlineChars: number): { inline: T | null; gz: string | null } {
  if (value == null) return { inline: null, gz: null };
  const text = encode(value);
  if (text.length <= maxInlineChars) return { inline: value, gz: null };
  return { inline: null, gz: gzipSync(text).toString("base64") };
}

/** Splits a session's streams into inline `events` vs compressed `eventsGz` at the threshold. */
function packEvents(streams: EventStream[] | null): { events: EventStream[] | null; eventsGz: string | null } {
  const { inline, gz } = packGz(streams, (s) => JSON.stringify(s), EVENTS_INLINE_MAX_CHARS);
  return { events: inline, eventsGz: gz };
}

/**
 * Named from the payload, so every render's report keeps linking the events it was built with: a
 * later render (other `fullEventPayloads`, a session that gained events) writes a file of its own
 * instead of replacing the one an earlier report points at. The Kotlin side recognizes these names
 * (ReportSidecarFiles) to keep them out of session archives.
 */
export function eventsSidecarFile(eventsGz: string): string {
  return `report-events-${createHash("sha256").update(eventsGz).digest("hex").slice(0, 16)}.js`;
}

/**
 * In linked-media mode, moves a session's packed events out of the report into a content-named
 * sidecar (see [eventsSidecarFile]) in its session directory, linked the way its screenshots are
 * (SessionPayload.eventsHref). They are most of a linked report's bytes, and the report is built as
 * one string the runtime caps at 2^31 characters. Embedded mode, or a session directory that can't
 * be written, keeps them inline.
 */
export function linkEventsGz(
  eventsGz: string | null,
  sessionDir: string,
  sessionId: string,
  imageBaseUrl: string | null,
  toScript: (text: string) => string,
): { eventsGz: string | null; eventsHref: string | null } {
  if (eventsGz == null || imageBaseUrl == null) return { eventsGz, eventsHref: null };
  const name = eventsSidecarFile(eventsGz);
  const file = join(sessionDir, name);
  // Renamed into place, so a viewer reading the previous report's sidecar never sees half of one.
  const partial = `${file}.${process.pid}.tmp`;
  try {
    writeFileSync(partial, toScript(eventsGz));
    renameSync(partial, file);
  } catch {
    rmSync(partial, { force: true });
    return { eventsGz, eventsHref: null };
  }
  return { eventsGz: null, eventsHref: localShotUrl(imageBaseUrl, sessionId, name) };
}

/** Splits a device log into inline `deviceLog` vs compressed `deviceLogGz` at the threshold. */
export function packDeviceLog(text: string | null): { deviceLog: string | null; deviceLogGz: string | null } {
  const { inline, gz } = packGz(text, (t) => t, LOG_INLINE_MAX_CHARS);
  return { deviceLog: inline, deviceLogGz: gz };
}

/** Splits network events into inline `network` vs compressed `networkGz` at the threshold. */
export function packNetwork(events: NetworkEvent[] | null): { network: NetworkEvent[] | null; networkGz: string | null } {
  const { inline, gz } = packGz(events, (e) => JSON.stringify(e), LOG_INLINE_MAX_CHARS);
  return { network: inline, networkGz: gz };
}

/** Splits the session's tracer spans into inline `spans` vs compressed `spansGz` at the threshold. */
export function packSpans(spans: TracerSpan[] | null): { spans: TracerSpan[] | null; spansGz: string | null } {
  const { inline, gz } = packGz(spans, (s) => JSON.stringify(s), LOG_INLINE_MAX_CHARS);
  return { spans: inline, spansGz: gz };
}

/** Splits a session's LLM transcripts into inline `llmMessages` vs compressed `llmMessagesGz` at
 * the threshold. The transcripts arrive already pooled + image-stripped (extractLlmTranscripts). */
export function packLlmMessages(transcripts: LlmTranscripts | null): { llmMessages: LlmTranscripts | null; llmMessagesGz: string | null } {
  const { inline, gz } = packGz(transcripts, (t) => JSON.stringify(t), LOG_INLINE_MAX_CHARS);
  return { llmMessages: inline, llmMessagesGz: gz };
}

/**
 * Whether any session carries a hierarchy the selector engine can actually analyze — the gate for
 * embedding the engine at all. Presence of *some* hierarchy isn't enough: a session that only
 * logged the legacy `ViewHierarchyTreeNode` shape (agent/MCP-sampling captures) opens an inspector
 * that can never show a suggestion, so paying ~110 KB for it is pure weight. `isAnalyzable` is the
 * viewer's own `isSelectorAnalyzableTree` (passed in — this driver reaches shared logic through the
 * bundled core, never a re-implementation), so the gate and the UI agree by construction.
 */
export function anyAnalyzableHierarchy(
  liftedPerSession: Array<Record<string, unknown> | null>,
  isAnalyzable: (hierarchy: unknown) => boolean,
): boolean {
  return liftedPerSession.some((lifted) => lifted != null && Object.values(lifted).some(isAnalyzable));
}

/**
 * Splits the Kotlin/JS selector-engine bundle into the shared inline/gz transport (see packGz) for
 * buildMultiReportHtml's `selectorEngine` argument. The real bundle (~320 KB) always lands on the
 * gz side (~110 KB as base64); the inline branch exists only for threshold symmetry with every
 * other side-channel. Null in, null out — an absent bundle embeds nothing.
 */
export function packSelectorEngine(code: string | null): SelectorEnginePayload | null {
  if (!code) return null;
  const { inline, gz } = packGz(code, (t) => t, LOG_INLINE_MAX_CHARS);
  return { js: inline, gz };
}

// The staged engine file name comes from input.json; require the same plain path-safe shape as
// event formatters so a crafted input can't point report generation at an arbitrary file and
// embed its contents (the exfiltration concern remoteShotValue documents).
const SAFE_ENGINE_FILE_NAME = /^[A-Za-z0-9][A-Za-z0-9._-]*$/;

/** Read the staged selector-engine bundle, or null when unnamed/unsafe/unreadable. */
function readSelectorEngineSource(name: string | undefined): string | null {
  if (!name || !SAFE_ENGINE_FILE_NAME.test(name)) return null;
  try {
    return readFileSync(name, "utf8");
  } catch {
    return null;
  }
}

/**
 * Splits the per-step view-hierarchies map (lifted off the extracted trace by traceHierarchies in
 * run-report-extract — shared with the browser producers, so the size budget behaves identically
 * everywhere; grep REPORT_SIZE_BUDGET) into inline `hierarchies` vs compressed `hierarchiesGz` at
 * the threshold. Measured on real captured hierarchies: gzip alone is ~9x, ~6.5x end-to-end after
 * the base64 leg re-inflates it 4/3x — and the viewer inflates it only when an inspector is
 * opened. The shared inline threshold is well under one real hierarchy (median ~75 KB on Android
 * captures), so real sessions land on the gz side by design; the inline branch exists for the
 * deferred-parse split, not greppability. `hierarchyStepCount` is how many trace rows carried a
 * hierarchy, so a budget-trimmed session logs what was dropped.
 */
export function packHierarchies(
  lifted: Record<string, unknown> | null,
  hierarchyStepCount: number,
): { hierarchies: Record<string, unknown> | null; hierarchiesGz: string | null } {
  const kept = lifted ? Object.keys(lifted).length : 0;
  if (hierarchyStepCount > kept) {
    console.error(`hierarchies: report size budget kept ${kept} of ${hierarchyStepCount} step hierarchies on this session (passed sessions trim at 8 MB, every status caps at 64 MB; --full-report-payloads lifts the passed-session trim)`);
  }
  const { inline, gz } = packGz(kept ? lifted : null, (h) => JSON.stringify(h), LOG_INLINE_MAX_CHARS);
  return { hierarchies: inline, hierarchiesGz: gz };
}

// Event-formatter modules staged beside this driver by RunReportGenerator. A module that fails to
// load or doesn't export the EventStreamFormatter shape is skipped with a note — formatting is a
// rendering upgrade, never a reason to lose the report.
function loadFormatters(names: string[]): EventStreamFormatter[] {
  const formatters: EventStreamFormatter[] = [];
  for (const name of names) {
    try {
      const formatter = resolveFormatterModule(require(`./${name}`));
      if (formatter) formatters.push(formatter);
      else console.error(`skipping event formatter ${name}: not an EventStreamFormatter module`);
    } catch (e) {
      console.error(`skipping event formatter ${name}: ${e}`);
    }
  }
  return formatters;
}

/**
 * Every image a session's report carries, first seen first: the Timeline's screenshots, then the
 * Strings tab's that the Timeline doesn't show, then the frames saved from the recording for
 * captures with no screenshot. The last two are only candidates, so each is kept only when it is
 * on disk (or, for a Strings-tab farm capture, a URL the browser loads itself).
 */
export function reportShotFiles(sessionDir: string, traceFiles: string[], stringsFiles: string[], frameFiles: string[]): string[] {
  const files = [...traceFiles];
  for (const f of stringsFiles) if (files.indexOf(f) < 0 && (isRemoteScreenshot(f) || existsSync(join(sessionDir, f)))) files.push(f);
  for (const f of frameFiles) if (files.indexOf(f) < 0 && existsSync(join(sessionDir, f))) files.push(f);
  return files;
}

/**
 * The session recording the report plays, read from capture_metadata.json. Prefers the VIDEO_WEBM
 * artifact (Android's live VP9 encode) and otherwise takes the VIDEO mp4 (iOS, web, or an Android
 * host whose ffmpeg can't encode VP9). The artifact must name a file that exists and carry a
 * capture-start timestamp: without one the timeline cannot map a step onto a position in the
 * recording, and a recording it can't seek is one the report is better off without. Absent a
 * usable recording every surface falls back to per-step screenshots.
 *
 * `startMs`/`endMs` are the artifact's own capture window on the same clock as the session logs.
 * They are the viewer's only handle on WHERE in the clip a run instant falls, and it maps by
 * SCALING onto them (videoClipTimeAt: duration/window), not by subtracting `startMs` — a recorder's
 * window routinely runs slightly longer than the file it produced, and a plain offset drifts by
 * that whole difference over a long run. Which is also why the window is deliberately NOT read
 * back off the container: the viewer needs the recorder's own bookends to scale against.
 *
 * The artifact list is producer-written data, so the file it names is held to the boundary
 * attachments are: a lexically safe session-relative name AND a resolved target still inside the
 * session directory. Neither a `../` name nor an in-session symlink gets a host file base64-embedded
 * under a video MIME, or linked out of a published report.
 *
 * A multi-device session lists one recording per device — more for a device unbound and bound
 * again, which records a new file each time — each stamped with the device's configuration name
 * (`deviceName`). The session's video is normally the START device's — capture lists it first, and
 * it is the one every single-recording reader already expects — and the other recordings ride
 * along as `companions`, in list order, each charged against the same
 * budget. A recording that fails any check above is dropped on its own and the first one left
 * leads, so when the start device's file is unusable a companion becomes `video`. Each keeps its
 * `device`, which is what the viewer matches a step against, so the promoted one still plays only
 * for its own display.
 *
 * @param clipValue what to put in the clip's `uri` — the base64 data URI by default (null when the
 *   file is over the embed cap), or the linked URL when the report references media instead of
 *   embedding it. The recording is an ordinary file in the session dir, served by the same two
 *   hosts as the step screenshots, so it follows the same switch — and it is the largest single
 *   blob a session contributes.
 */
export function readVideo(
  sessionDir: string,
  clipValue: (path: string) => string | null = (path) => clipDataUri(path)?.uri ?? null,
): VideoInfo | null {
  try {
    const metaPath = join(sessionDir, CAPTURE_METADATA_FILE_NAME);
    if (!existsSync(metaPath)) return null;
    const artifacts: any[] = (JSON.parse(readFileSync(metaPath, "utf8")).artifacts) || [];
    // One entry per recording, in the order capture listed them. A recording is a file stem — a
    // device unbound and bound again records `video-buyer` and then `video-buyer-2`, and each is
    // kept — and within one the webm (the live VP9 encode) wins over the mp4, falling to the next
    // when that fails a check.
    const byRecording = new Map<string, any[]>();
    for (const a of artifacts) {
      if (a.type !== "VIDEO_WEBM" && a.type !== "VIDEO") continue;
      const device = a.deviceName == null ? "" : String(a.deviceName);
      const key = `${device}\u0000${String(a.filename ?? "").replace(/\.[^./]*$/, "")}`;
      byRecording.set(key, [...(byRecording.get(key) ?? []), a]);
    }
    const videos = [...byRecording.values()]
      .map((group) => {
        const preferred = [...group.filter((a) => a.type === "VIDEO_WEBM"), ...group.filter((a) => a.type !== "VIDEO_WEBM")];
        for (const art of preferred) {
          const video = readVideoArtifact(sessionDir, art, clipValue);
          if (video) return video;
        }
        return null;
      })
      .filter((video): video is VideoInfo => video != null);
    const [primary, ...companions] = videos;
    if (!primary) return null;
    return companions.length ? { ...primary, companions } : primary;
  } catch {
    return null;
  }
}

/** One recording as [readVideo] describes it, or null when the artifact fails any of its checks. */
function readVideoArtifact(sessionDir: string, art: any, clipValue: (path: string) => string | null): VideoInfo | null {
  if (!art || !art.filename || art.startTimestampMs == null) return null;
  if (!isSafeSessionRelativePath(art.filename)) return null;
  const path = join(sessionDir, art.filename);
  if (!existsSync(path) || !resolvesInsideSession(sessionDir, path)) return null;
  const mime = CLIP_MIME[(art.filename.split(".").pop() || "").toLowerCase()];
  if (!mime) return null;
  const uri = clipValue(path);
  if (!uri) return null;
  const startMs: number = art.startTimestampMs;
  const endMs: number = art.endTimestampMs ?? art.startTimestampMs;
  const video: VideoInfo = { startMs, endMs, clip: { uri, mime, startMs, endMs } };
  if (art.deviceName != null) video.device = String(art.deviceName);
  if (art.deviceId != null) video.deviceId = String(art.deviceId);
  return video;
}

async function main(): Promise<void> {
  const [, , inputPath, outputPath] = process.argv;
  if (!inputPath || !outputPath) {
    console.error("usage: bun run-report-cli.ts <input.json> <output.html>");
    process.exit(2);
  }
  const core = require("./run-report-core.js") as ReportCore;
  const input: DriverInput = JSON.parse(readFileSync(inputPath, "utf8"));
  const formatters = loadFormatters(input.formatters || []);
  // Each session's lifted per-step hierarchies, kept for the selector-engine embed gate below.
  const liftedHierarchies: Array<Record<string, unknown> | null> = [];
  const imageBaseUrl = input.imageBaseUrl ?? null;
  // ONE media budget for the whole output file, spent by the recordings and the attachments of
  // every session in `input.sessions`. The ceiling exists to keep that FILE shareable, so it is
  // spent across the sessions rather than granted to each of them, and across both kinds of media
  // rather than granted to each of those.
  const embedBudget = newMediaBudget();
  const embedClip = budgetedClipValue(embedBudget);
  const prepared = (input.sessions || []).map((s) => {
    const logs = s.logs || [];
    const trace = core.extractTrace(logs);
    const llmLogs = core.extractLlmLogs(logs);
    // Inline only the screenshots the timeline references, plus the ones the Strings tab shows.
    // The strings ride on the capture logs, so they come from the logs already in hand.
    const visibleStrings = core.extractVisibleStrings(logs);
    const traceFiles = core.traceScreenshotFiles(trace);
    const files = reportShotFiles(s.sessionDir, traceFiles, core.visibleStringsShotFiles(visibleStrings), core.captureFrameFiles(logs));
    // Session id == the session dir's own name, the segment both hosts address images under.
    const sessionId = basename(s.sessionDir);
    // In linked-image mode a file that isn't on disk is dropped rather than referenced, matching
    // what embedding does with the same file: a shot the report can't produce is one the viewer
    // renders without, not a broken <img>. NOTE: this is why any caller that deletes the image
    // files must do so AFTER generation — see the CI report step's ordering gate.
    const linkedShot = (file: string) =>
      imageBaseUrl != null && existsSync(join(s.sessionDir, file))
        ? localShotUrl(imageBaseUrl, sessionId, file)
        : null;
    return { s, trace, llmLogs, visibleStrings, files, sessionId, linkedShot };
  });
  // Every screenshot that will be embedded, encoded up front in parallel; the sessions are then
  // assembled in order exactly as before, so the shared media budget is spent in the same order.
  const recompressed = await recompressScreenshots(prepared.flatMap(({ s, files, linkedShot }) =>
    files.filter((f) => !isRemoteScreenshot(f) && linkedShot(f) == null).map((f) => join(s.sessionDir, f))));
  const sessions: SessionInput[] = prepared.map(({ s, trace, llmLogs, visibleStrings, files, sessionId, linkedShot }) => {
    const shots: Record<string, string> = {};
    for (const f of files) {
      if (isRemoteScreenshot(f)) {
        shots[f] = remoteShotValue(f);
        continue;
      }
      const uri = linkedShot(f) ?? screenshotDataUri(s.sessionDir, f, recompressed);
      if (uri) shots[f] = uri;
    }
    const ctx = formatterContext(s.meta?.status, input.fullEventPayloads === true);
    const streams = readEvents(s.sessionDir, formatters, ctx);
    const { events, eventsGz: packedEventsGz } = packEvents(streams);
    const { eventsGz, eventsHref } = linkEventsGz(packedEventsGz, s.sessionDir, sessionId, imageBaseUrl, core.sidecarScript);
    // Before the attachments, deliberately: both draw on `embedBudget`, and the recording is the
    // one whose fallback (per-step screenshots) is embedded anyway.
    const video = readVideo(s.sessionDir, (path) => linkedShot(basename(path)) ?? embedClip(path));
    const attachments = readAttachments(s.sessionDir, streams, sessionId, imageBaseUrl, input.attachmentInlineMaxBytes ?? ATTACHMENT_INLINE_MAX_BYTES, embedBudget);
    const { deviceLog, deviceLogGz } = packDeviceLog(readDeviceLog(s.sessionDir));
    const { startDevice: deviceLogDevice, companions } = readCompanionDeviceLogs(s.sessionDir);
    const companionDeviceLogs = companions.length
      ? companions.map((c) => ({ device: c.device, ...packDeviceLog(c.text) }))
      : null;
    const { network, networkGz } = packNetwork(readNetworkLog(s.sessionDir));
    const { spans, spansGz } = packSpans(readTraceFile(s.sessionDir));
    const { llmMessages, llmMessagesGz } = packLlmMessages(core.extractLlmTranscripts(llmLogs));
    const lifted = core.traceHierarchies(trace, ctx.sessionPassed);
    liftedHierarchies.push(lifted);
    const { hierarchies, hierarchiesGz } = packHierarchies(
      lifted,
      trace.filter((t) => t.viewHierarchy != null).length,
    );
    const warnings = readRunWarnings(s.sessionDir);
    return {
      meta: warnings ? { ...(s.meta || {}), warnings } : s.meta || {},
      trace,
      llmLogs,
      shots,
      recordingYaml: s.recordingYaml || null,
      originalYaml: s.originalYaml || null,
      deviceLog,
      deviceLogGz,
      ...(companionDeviceLogs ? { deviceLogDevice, companionDeviceLogs } : {}),
      network,
      networkGz,
      events,
      eventsGz,
      eventsHref,
      spans,
      spansGz,
      visibleStrings,
      attachments,
      derivedStreams: derivedStreamStatus(readDerivedManifest(s.sessionDir)),
      llmMessages,
      llmMessagesGz,
      hierarchies,
      hierarchiesGz,
      video,
    };
  });

  // Embed the selector engine only when some session carries a hierarchy it can analyze — an
  // inspector-less (or legacy-tree-only) report gets no engine bytes at all.
  const selectorEngine = anyAnalyzableHierarchy(liftedHierarchies, core.isSelectorAnalyzableTree)
    ? packSelectorEngine(readSelectorEngineSource(input.selectorEngine))
    : null;
  const html = core.buildMultiReportHtml({ generatedAt: input.generatedAt || "", ...(input.shareUrl ? { shareUrl: input.shareUrl } : {}), ...(input.allRunsUrl ? { allRunsUrl: input.allRunsUrl } : {}), ...(selectorEngine ? { selectorEngine } : {}), sessions });
  writeFileSync(outputPath, html);
}

// Entry-point guard so the test suite can import the exported helpers without running the CLI.
if (import.meta.main) await main();
