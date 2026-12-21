// The standalone report viewer. run-report-viewer-boot.ts bundles this module (and everything it
// imports) into a self-executing classic script that buildMultiReportHtml embeds into every
// exported report, so the exported file runs offline anywhere — plain DOM only, no React, no
// external scripts. It reads its data from inert JSON scripts: the #tb-index boot chunk plus
// lazily-parsed per-session #tb-session-<i> chunks (with #tb-run-data and window.__TB_RUN_DATA__
// as monolithic fallbacks for older files and in-app embedders).
// Shared contract types come from the ambient run-report-types.d.ts (see its header for why it
// stays ambient rather than becoming module exports).
import { alignedScenes, compareEventStreams, compareEventStreamsByStep, compareEventStreamsMany, compareToolTimelines, defaultComparePair as comparePairDefault, diffPixels, SCENE_DIFF_THRESHOLD_PERCENT, type CompareEventStep, type CompareEventStepAnchor, type CompareEventsResult, type CompareManyEventsResult, type CompareManyStreamDiff, type CompareScene, type CompareStreamDiff, type ContentDiff, type ContentHunk } from './run-report-compare-model';
import { captureFrameFile, declaredTrailSteps, isLlmTurnRow, localRunAgentPrompt, parseLogTimestamp, rowToolCallCount, traceStepCount, traceToolCallCount, transcriptCallMessages, yamlRootSection } from './run-report-extract';
import { hitTestNode, inspectorDetailsHtml, inspectorModel, inspectorRectsHtml, inspectorTreeHtml } from './run-report-inspector';
import { buildStringsModel, carryStringsSelection, DEFAULT_STRING_KINDS, DEFAULT_STRING_VISIBILITY, resolveStringsSelection, shownHits, stillCaptureIds, stringCrops, stringsTabHtml, type StringCrops, type StringKind, type StringsModel, type StringsScreen, type StringVisibility } from './run-report-strings';
import { grabClipFrames, type FrameRequest } from './run-report-strings-frames';
import { chunkJsonWithoutRuntimeAttachments, eventPrettyText, eventValueText, inflateEventsGz, loadSidecarText, inflateGzJsonArray, inflateGzJsonRecord, inflateGzText, inflateLlmMessagesGz, normalizeEventPayload, parseEventJsonish, rawPrettyText, tbBootLoaderHtml, jsonToYaml, toInertJson, transcriptToolCallYaml, transcriptToolResultDisplay, withoutRuntimeAttachments } from './run-report-payload';
import { buildExportSchedule, buildPlaybackSchedule, playbackGapMs, playbackPositionAt, videoEndMs } from './run-report-playback';
import { adjacentMark, entryAtOrBefore, fractionToOffset, snapFraction, timelineTracks, trackMarks, type TimelineTrack, type TrackMark } from './run-report-timeline-tracks';
import { VIEWER_ROUTE_KEYS } from './run-report-route';
import { externalComparisonUrl, hasExternalComparison, isExternalRunComparable } from './run-report-index-links';
import { inspectorKeyForNodeId, isSelectorAnalyzableTree, loadSelectorEngine, loadSelectorEngineFromChunk, mismatchVizHtml, nodeIdForInspectorKey, selectorSuggestionsHtml } from './run-report-selectors';
import { buildReportTraceModel, createReportTraceModelResolver, failureAnchorIndex as traceFailureAnchorIndex, rowPhase, type ReportTraceGroup, type ReportTraceModel } from './run-report-trace-model';
import { buildTrailMatrix, captureShotFile, trailStepToken, pruneIdleTrailCells, traceDeviceLanes, trailIdentity, trailJoinFor, trailViewScopes, videoShotCaptureId, type DeviceLaneTrace, type TrailCell, type TrailFrame, type TrailJoin, type TrailMatrix, type TrailRow } from './run-report-trail-model';
import { buildPerfettoTrace, handToPerfetto, openPerfettoWindow, perfettoBuffer, perfettoMemoryFrom, perfettoTraceJson, type PerfettoHost, type PerfettoLane, type PerfettoMemory, type PerfettoStream } from './run-report-perfetto';
import { alignReplayByStep, aspectHeld, buildReplayMemorySeries, buildReplayTimeline, clampMemorySeries, clampTime, describeMemorySample, fmtMemoryKb, fmtReplayClock, heldClipsTimeAt, laneMarksAt, laneStateAt, laneStops, markWindowMs, memoryEntriesFromStream, MEMORY_SERIES_FIELDS, memoryNearLimit, memoryPoints, memoryPointsAttr, memorySampleAt, memoryStreamName, memoryY, nextStop, remapMemorySeries, replayMemoryScaleKb, replayable, replayChipFor, replayStripZoomMax, replayTickSeconds, replayToolLabelRoom, REPLAY_STRIP_MIN_LABEL_PX, segmentAt, followReplayHead, revealReplayRow, fmtReplaySpan, fmtRulerClock, rangeReplayStrip, replayOpeningMs, replayRecordingStartsMs, replayRulerStep, replayTrackKey, replayTrackOpen, zoomReplayStrip, type ReplayStripZoom, videoClipRate, videoClipTimeAt, type ReplayAlignment, type ReplayLane, type ReplayLaneFailure, type ReplayMemorySeries, type ReplayTimeline } from './run-report-trail-replay';
import { adjacentFrameTime, clipFrameSource, FRAME_TIME_SLACK_SEC, installClipFallback, registerClipBytes, unregisterClipBytes, watchClipElement } from './run-report-clip-player';
import { formatShotClipLength, formatShotClipTime, nextShotClipSpeed, SHOT_CLIP_MIN_SEC, SHOT_CLIP_SPEED, shotClipCovers, shotClipMediaSecAt, shotClipRunSecAt, shotClipSegment, type ShotClipSegment } from './run-report-shot-clip';
import { formatUsd, trailSourceDetails } from './report-format';
import { formatMs } from './run-report-summary-model';
import { mountSummary, summaryAvailable } from './run-report-summary';
import { mountTheater, screenInRecording, theaterAvailable, zoomOnto } from './run-report-theater';
import { reportOpeningTab, resolveReportExtensions, type ReportTab } from './run-report-extensions';
import { foldOf, posesOf, type TheaterPose } from './run-report-theater-model';
import type { ReportHostOptions, ReportTabHost, ReportTabMount } from './run-report-tab-host';
import crashFormatter from '../../../report/event-formatters/crash.formatter';
import { findAttachmentRefs, formatRows, isSafeSessionRelativePath } from '../../../report/run-report-events';

// Run `fn` once the document has finished streaming (immediately when it already has). A chunked
// report's UI is interactive while the document tail — later sessions' #tb-session-<i> /
// #tb-clip-<i> chunks — is still arriving, so work that snapshots the whole document (export)
// must wait for readyState 'complete': by then every chunk that will ever exist is in the DOM.
// One pending slot, latest call wins: re-invoking while armed replaces the deferred work rather
// than queueing a second snapshot.
let pendingWhenComplete: (() => void) | null = null;

// Removes the global listeners (and stops the timeline) of the most recent RUN_REPORT_VIEWER run.
// Module-scoped because the teardown has to outlive the run that installed it: the NEXT run is what
// invokes it, before installing its own.
let disposeViewerGlobals: (() => void) | null = null;
export function whenDocumentComplete(fn: () => void): void {
  if (String(document.readyState || 'complete') === 'complete') { fn(); return; }
  const armed = pendingWhenComplete != null;
  pendingWhenComplete = fn;
  if (armed) return;
  const poll = () => {
    if (String(document.readyState || 'complete') !== 'complete') { setTimeout(poll, 50); return; }
    const run = pendingWhenComplete;
    pendingWhenComplete = null;
    if (run) run();
  };
  setTimeout(poll, 50);
}

export function RUN_REPORT_VIEWER(booted?: boolean, options: ReportHostOptions = {}): void {
  // First paint must be the static #tb-boot loader, not a frozen blank page: on a multi-megabyte
  // report, JSON.parsing the payload and building the first render are heavy main-thread work.
  // When the document carries the loader (the standalone export), yield to the compositor first —
  // a double rAF guarantees a frame with the loader on screen — and boot in the second callback.
  // Raced against a timeout because browsers throttle rAF to zero in hidden/occluded tabs: without
  // it a report opened in a background tab would sit unbooted until fronted (breaking anything
  // reading its DOM headlessly). Environments without the loader or without rAF (in-app reuse,
  // tests) boot synchronously.
  if (!booted && document.getElementById('tb-boot') && typeof requestAnimationFrame === 'function') {
    let bootStarted = false;
    let bootTimer: ReturnType<typeof setTimeout> | undefined;
    // Whichever arm wins clears the timeout so no stale timer outlives the race (the losing rAF
    // arm can't be cancelled from here and is neutralized by the bootStarted guard instead).
    const boot = () => { if (!bootStarted) { bootStarted = true; clearTimeout(bootTimer); RUN_REPORT_VIEWER(true, options); } };
    requestAnimationFrame(() => requestAnimationFrame(boot));
    bootTimer = setTimeout(boot, 300);
    return;
  }
  // Parse one inert application/json script's textContent; null when the element is absent or its
  // JSON is malformed, so callers can fall back.
  const readJsonScript = (id: string) => {
    const el = document.getElementById(id);
    if (!el) return null;
    try { return JSON.parse(el.textContent || ''); } catch (_) { return null; }
  };
  // The payload ships as inert JSON scripts so the JS parser never sees megabytes of data on the
  // boot path. Chunked documents (buildMultiReportHtml) split it: #tb-index (per-session meta +
  // per-call LLM token/cost summaries + trace-derived counts — everything the run list renders) arrives BEFORE
  // this script, and each session's heavy remainder rides in its own #tb-session-<i> chunk AFTER
  // it, JSON.parsed only when that run opens (hydrateSession). Older layouts keep working: a
  // monolithic #tb-run-data document and the window.__TB_RUN_DATA__ fallback (for embedders that
  // inject the payload directly) both boot fully hydrated. textContent → JSON.parse is not an
  // HTML sink (nothing is reinterpreted as markup); render-time escaping still covers every
  // user-supplied field.
  const INDEX_PAYLOAD: Partial<ReportPayload> | null = readJsonScript('tb-index');
  const RAW: Partial<ReportPayload> = INDEX_PAYLOAD || readJsonScript('tb-run-data') || window.__TB_RUN_DATA__ || {};
  // What the embedding app changed through the report's extension points (run-report-extensions.ts).
  const EXTENSIONS = resolveReportExtensions(readJsonScript('tb-extensions'));
  const tabShown = (tab: string) => !EXTENSIONS.hiddenTabs.has(tab as ReportTab);
  const theaterShown = (session: SessionPayload) => tabShown('theater') && theaterAvailable(session);
  const summaryShown = (session: SessionPayload) => tabShown('summary') && summaryAvailable(session);
  // The open run's opening tab (see ReportExtensions.openOn). Boot opens a run before the
  // Lightbox's frame count is defined, so until then a run can't open on its Lightbox; boot settles
  // the tab with the real count just before its first render (openingTabSettles).
  let viewerReady = false;
  let openingTabSettles = false;
  function openingTab(): string {
    if (String((D.meta && D.meta.status) || '').toLowerCase() === 'running') return 'timeline';
    return reportOpeningTab(EXTENSIONS, (tab) => tab === 'theater' ? theaterAvailable(D) : tab === 'summary' ? summaryAvailable(D)
      : tab === 'lightbox' ? viewerReady && countLightboxSteps() > 0 : true);
  }
  const root = document.getElementById('app') as HTMLElement;
  // A config.metadata value is a string, an array, or an object, nested to any depth. Mirrors
  // Kotlin's TrailMetadataValue.displayText: nested arrays/objects are bracketed.
  const metadataText = (v: unknown, nested = false): unknown => {
    if (Array.isArray(v)) {
      const text = v.map((item) => metadataText(item, true)).join(', ');
      return nested ? `[${text}]` : text;
    }
    if (v && typeof v === 'object') {
      const text = Object.entries(v).map(([k, item]) => `${k}: ${metadataText(item, true)}`).join(', ');
      return nested ? `{${text}}` : text;
    }
    return v;
  };
  const esc = (s: unknown) => String(s == null ? '' : s).replace(/[<>&"]/g, (c) => ({ '<': '&lt;', '>': '&gt;', '&': '&amp;', '"': '&quot;' }[c]));
  // A report references its frames one of three ways, and every one has to reach the screen:
  // embedded base64 (the exported, portable report), a relative path (the daemon's /static/ tree
  // and `generate-report --link-images`), or an absolute http(s) URL (device-farm sessions leave
  // frames hosted rather than inlining hundreds of megabytes). What this must keep out is a
  // payload string reaching script or non-image position through an HTML attribute, so: data:
  // must be an image, any other scheme must be http(s), and a relative path may not carry the
  // characters that would end the attribute or open a tag.
  //
  // Nothing is trimmed and no C0 control survives: a browser strips leading controls and whitespace
  // BEFORE it parses a scheme, so a `\u0001javascript:` payload would reach the sink as `javascript:` while
  // a check on the raw string sees a harmless non-letter first character. Reject those outright
  // rather than normalizing, since no producer here emits them.
  const safeImageSrc = (value: unknown) => {
    const uri = String(value || '');
    if (/[\u0000-\u001F\u007F]/.test(uri.replace(/[\r\n]/g, ''))) return '';
    // Only the raster formats the report generators actually produce. `image/svg+xml` is an image to
    // the browser but a document to an attacker, and no producer emits one.
    if (/^data:/i.test(uri)) return /^data:image\/(png|jpe?g|webp|gif);base64,[a-z0-9+/=\r\n]+$/i.test(uri) ? uri : '';
    if (/["'<>`\\\s]/.test(uri) || uri.startsWith('//')) return '';
    return !/^[a-z][a-z0-9+.-]*:/i.test(uri) || /^https?:\/\//i.test(uri) ? uri : '';
  };
  const safeHref = (value: unknown) => {
    try { const url = new URL(String(value || '')); return url.protocol === 'https:' || url.protocol === 'http:' ? url.href : null; }
    catch (e) { return null; }
  };
  // The address to judge "same origin" against, which is deliberately NOT document.baseURI: a
  // `<base href>` inside a crafted bundle sets baseURI to any origin it names, so an origin read
  // back off baseURI only ever agrees with itself and proves nothing. `location` is the one
  // address the document cannot author, so it wins wherever the frame has a real http(s) one.
  // A srcdoc embed (Trail Runner's zip-report iframe) has no address of its own — there baseURI
  // is both the only answer and an honest one, because the host page chose the bundle.
  const originBase = () => {
    const here = typeof location !== 'undefined' && /^https?:$/.test(String(location.protocol || '')) ? String(location.href || '') : '';
    if (here) return here;
    return typeof document !== 'undefined' && document.baseURI ? String(document.baseURI) : '';
  };
  // safeHref for values that are ROOT-RELATIVE, resolved against this document's base and required
  // to land back on this document's own origin. Link mode stores `/static/<id>/<path>` for every
  // attachment MIME (run-payload.js), and the daemon writes its all-runs report as `/report` — so
  // without a base both are dead: one-argument `new URL('/static/…')` throws.
  //
  // Same-origin is REQUIRED, not incidental, for both callers. The attachment link downloads
  // rather than navigates (see attachmentBodyHtml) and `download` is ignored cross-origin, so an
  // absolute off-origin URL in a crafted bundle would silently become the navigation this is here
  // to prevent; the Compare link is a navigation outright. In a standalone file:// report the base
  // resolves to file: and is correctly refused.
  const sameOriginHref = (value: unknown) => {
    const uri = String(value || '');
    if (!uri) return null;
    // One address governs BOTH steps. Resolving against the authored base while validating
    // against the real one would let a same-origin `<base href>` still redirect a relative value
    // within the origin, and leaves two answers to "where is this document" to drift apart.
    const base = originBase();
    if (!base) return null;
    try {
      const url = new URL(uri, base);
      if (url.protocol !== 'https:' && url.protocol !== 'http:') return null;
      return url.origin === new URL(base).origin ? url.href : null;
    } catch (e) { return null; }
  };
  // safeImageSrc's contract for the attachment lightbox's media elements (<audio>/<video>/<img>
  // src). Two additions match how attachment bytes actually arrive: a data: URI may carry any
  // audio/video/image subtype (attribute-safe spelling enforced), and blob: is allowed — the zip
  // pipeline resolves attachment bytes as object URLs over the archive's own entries, which is the
  // one producer of blob: values here (they never serialize into a document — export strips them).
  const safeAttachmentSrc = (value: unknown) => {
    const uri = String(value || '');
    if (/[\u0000-\u001F\u007F]/.test(uri.replace(/[\r\n]/g, ''))) return '';
    if (/^data:/i.test(uri)) return /^data:(audio|video|image)\/[a-z0-9][a-z0-9.+-]*;base64,[a-z0-9+/=\r\n]*$/i.test(uri) ? uri : '';
    if (/["'<>`\\\s]/.test(uri) || uri.startsWith('//')) return '';
    return !/^[a-z][a-z0-9+.-]*:/i.test(uri) || /^https?:\/\//i.test(uri) || /^blob:/i.test(uri) ? uri : '';
  };
  const humanBytes = (n: unknown) => {
    const bytes = Number(n);
    if (!Number.isFinite(bytes) || bytes < 0) return '';
    if (bytes < 1024) return `${Math.round(bytes)} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(bytes < 10 * 1024 ? 1 : 0)} KB`;
    if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
    return `${(bytes / (1024 * 1024 * 1024)).toFixed(1)} GB`;
  };

  // A LINK-OUT run: one whose evidence lives in ANOTHER report rather than in this document. The
  // `generate-run-index` command emits a whole document of these — a CI build's per-session
  // evidence runs to hundreds of megabytes, far past what one embedded report can carry, so the
  // index holds only the matrix and each cell navigates to that run's own report.
  //
  // `meta.linkOut` says a run is one; `meta.reportUrl` only says where it went. Those are separate
  // because a stub can legitimately have nowhere to point — a row with no session archive, or an
  // index built without a viewer URL — and reading absence as "ordinary embedded run" would offer
  // to open a detail view that is empty by construction and report the missing payload as zero
  // tools and no LLM spend. `reportUrl` still implies it, so a document written before the flag
  // existed reads the same. Two consequences below: the index's open controls become links or go
  // inert (see openControl), and every per-run number comes from what the generator precomputed
  // onto `meta` rather than from a payload that isn't here.
  const isLinkOut = (s) => !!(s.meta && (s.meta.linkOut || s.meta.reportUrl));

  // Normalize to a sessions[] array. Chunked documents list index stubs (hydrated on open);
  // monolithic payloads embed full sessions; tolerate the older single-run shape
  // ({ meta, trace, llm, shots }) so previously-exported files still open.
  const SESSIONS: SessionPayload[] = (RAW.sessions && RAW.sessions.length)
    ? RAW.sessions.map((s) => INDEX_PAYLOAD ? { trace: [], llm: [], shots: {}, recordingYaml: null, originalYaml: null, ...s } : s)
    : [{ meta: RAW.meta || {}, trace: RAW.trace || [], llm: RAW.llm || [], shots: RAW.shots || {}, recordingYaml: (RAW.meta && RAW.meta.recordingYaml) || null, originalYaml: (RAW.meta && RAW.meta.originalYaml) || null }];
  // A lone run normally opens straight on its own detail. Not when it is a link-out stub: that
  // detail is an empty document by construction, so a one-row index stays an index — showing the
  // one link the reader came for instead of a run with no steps.
  const MULTI = SESSIONS.length > 1 || SESSIONS.every(isLinkOut);
  // Sessions still awaiting their #tb-session-<i> chunk. Hydration assigns the chunk's fields
  // INTO the existing stub (object identity preserved — the inflater caches and `D` hold object
  // references) and removes the entry. Empty for monolithic payloads (everything starts hydrated).
  const unhydrated = new Set<number>(INDEX_PAYLOAD && RAW.sessions && RAW.sessions.length ? SESSIONS.map((_, i) => i) : []);
  // A completed document with no parseable session chunk is degraded, not an empty run. Keep that
  // distinction durable after hydration gives up so comparison views never turn a truncated report
  // into authoritative "nothing changed" or "nothing captured" claims.
  const hydrationFailures = new Set<number>();
  // The trail projection is a tab of a run's own report, beside Timeline and Lightbox — not a
  // page of its own. Replay is the only one: the Grid it once sat beside is gone, and its
  // `steps` id now routes to the Lightbox.
  const TRAIL_TABS = ['replay'];
  // Theater and Summary draw and drive their own DOM (see run-report-tab-host.ts): render leaves
  // them an empty container, mountActiveTab hands it over after wiring, and the next render
  // disposes the mount before it rewrites the page. Each keeps its scratch in tabMountState, per
  // session and tab, so a re-render (a theme toggle, a stream inflating) resumes where it was.
  const MOUNTED_TABS = ['theater', 'summary'];
  let tabMount: ReportTabMount | null = null;
  // True while `st.tabAt` is a navigation's request (a link, history, another tab's "open this
  // moment") rather than the mounted tab's own last write; the next mount consumes it.
  let tabSeek = false;
  // The session and tab the last render mounted; null after a render that mounted nothing. A mount
  // of the same key is the same view drawn again in place (data landing, a live update).
  let lastTabMountKey: string | null = null;
  // lastTabMountKey as the render now running found it; render() clears the live one, so a render
  // that mounts nothing (the run list, a comparison) breaks the chain.
  let previousTabMountKey: string | null = null;
  // The moment a mounted tab last named, as an epoch: a live run's first row can arrive late and move
  // the origin `at` counts from, so the offset is recomputed from this to keep naming the same moment.
  let tabMoment: { key: string; at: number; epochMs: number } | null = null;
  const tabMountState: Record<string, Record<string, unknown>> = {};
  const onTrailTab = () => st.view === 'detail' && TRAIL_TABS.indexOf(st.tab) >= 0;
  // The trail projections show the SAME authored trail across runs — one lane per device, joined
  // on the authored step — so they exist only when every session names one trail (by trailId when
  // present, title otherwise), carries its own payload (a link-out stub has no trace to align),
  // and is already hydrated (aligning lanes needs every trace, and chunked documents hydrate
  // per-open — the archive-shell path arrives fully hydrated, which is the path that loads several
  // device zips into one document).
  // An unnamed run has no trail identity to match on — runs that all lack one are not "the same
  // trail", they are unidentified, so the projections are not offered for them.
  const trailKey = (s: SessionPayload) => trailIdentity(s.meta);
  // Every trail this document can stage, keyed by trail identity (see trailViewScopes for the
  // rule). Recomputed per call rather than cached: hydration fills traces in place, so a trail
  // that could not align its lanes a moment ago can become comparable without any state of ours
  // changing.
  const trailScopes = () => trailViewScopes(SESSIONS.map((s, i) => ({
    key: trailKey(s),
    skipped: isSkipped(s),
    linkOut: isLinkOut(s),
    hydrated: !unhydrated.has(i),
    hasTrace: (s.trace || []).length > 0,
  })));
  // Whether a specific trail can be staged.
  const trailViewAvailableFor = (key: string | null) => key != null && key !== '' && trailScopes().has(key);
  // Whether the run being read can be staged as a trail — the gate on its Replay tab.
  // A trail with several runs stages one lane per run; a lone run splits into one lane per
  // DEVICE when the session drove several (see trailDeviceLanes), and is otherwise still a trail —
  // its replay is the whole point of loading a recording — so the lone run keeps the tab.
  // Membership, not merely presence. A SKIPPED run is dropped from its trail's lane list while the
  // key survives for the trail's other runs, so testing the key alone puts the tabs on a run whose
  // own stage excludes it — one click and the reader is looking at somebody else's run.
  const detailTrailAvailable = (session: number) => {
    const key = trailKey(SESSIONS[session]);
    const runs = key ? trailScopes().get(key) : null;
    return Boolean(runs && runs.indexOf(session) >= 0);
  };
  // The scoped trail's own name, for every surface that labels the stage. SESSIONS[0] is some other
  // trail entirely in a many-trail report.
  const trailScopeTitle = () => {
    // A pick spanning trails has no single name to take, so it is titled by what it IS. A pick that
    // happens to be one trail's runs still reads as that trail.
    // Always more than one: a single picked run joins by its own spine, so it takes the branch
    // below and is titled by its trail.
    if (st.trailPick && trailScopeJoin() === 'position') return `${trailPickSessions().length} selected runs`;
    return ((SESSIONS[trailScopeSessions()[0]] || {}).meta || {}).title || 'Trail';
  };
  // The one trail a whole-document entry point can mean. A report holding several trails has no
  // such thing — its entry points are per trail (an index row, a run's own header) — so the index
  // header button is simply absent there rather than picking one arbitrarily.
  const documentTrailScope = () => {
    const scopes = trailScopes();
    if (scopes.size !== 1) return null;
    const [key, sessions] = Array.from(scopes.entries())[0];
    const comparable = SESSIONS.filter((s) => !isSkipped(s)).length;
    return sessions.length === comparable ? key : null;
  };
  // A trail's runs by IDENTITY only. Available pre-hydration (a chunked document's stubs still
  // carry meta), which is what lets a Trail-view deep link know which chunks to wait for.
  const trailRuns = (key: string) => SESSIONS
    .map((_, i) => i)
    .filter((i) => trailKey(SESSIONS[i]) === key && !isSkipped(SESSIONS[i]));
  // A run this document can put on a stage: its trace is here (a link-out stub's lives in another
  // report) and it actually ran (a skip has nothing to lane). The one predicate behind both the
  // checkboxes the index offers and the runs a picked stage accepts, so the reader is never offered
  // a run that would then be dropped.
  // Hoisted above its other callers because `stageable` runs while the route is applied, which is
  // before the index's own helpers below have initialized.
  //
  // A trail the runner declined to run (`config.skip:`) gets its own outcome rather than falling
  // into 'other' because it is the one index entry that is not a verdict at all: it must stay
  // visible, and it must never be tallied as a pass or a failure.
  const isSkipped = (s) => String((s.meta && s.meta.status) || '').toLowerCase() === 'skipped';
  const stageable = (s: SessionPayload | undefined) => Boolean(s) && !isLinkOut(s) && !isSkipped(s);
  // A hand-picked set of runs, staged as lanes. Independent of trail identity — the reader chose
  // these — so it is kept as session indices rather than a key, and it outranks a trail scope.
  // Filtered against the document on every read: a `?pick=` link can name an index this report
  // doesn't have.
  const trailPickSessions = () => (st.trailPick || []).filter((i) => stageable(SESSIONS[i]));
  // The runs a trail tab stages: the open run's own trail, every run of it. While its chunks are
  // still streaming `trailScopes()` doesn't list it yet, so fall back to the trail's own runs by
  // identity, and to the open run alone when it has no trail identity at all — never to every
  // session, which would draw unrelated trails as lanes of this one.
  const detailTrailScope = () => {
    const key = trailKey(SESSIONS[st.session]);
    return (key && (trailScopes().get(key) || trailRuns(key))) || [st.session];
  };
  // The chunk-hydration token for a run's trail stage, told apart from a picked one by its prefix.
  const detailTrailToken = () => `scope:${trailKey(SESSIONS[st.session]) || ''}`;
  // The sessions on stage. A run's own trail tabs stage that run's trail; Compare stages the runs
  // it was handed.
  const trailScopeSessions = () => {
    if (onTrailTab()) return detailTrailScope();
    if (st.trailPick) return trailPickSessions();
    return SESSIONS.map((_, i) => i);
  };
  // What a row MEANS on the current stage. Runs of ONE trail share the authored step spine, so they
  // join by step and comparing across a row is the whole point. A pick spanning trails has no such
  // spine — joining by number would put one trail's step 3 beside another's — so those rows are
  // positional neighbours and carry no shared label. See TrailJoin.
  //
  // Asked of the SAME stage `trailScopeSessions` builds: a pick survives leaving Compare (the
  // index keeps the selection ticked), so a run's own trail tabs would otherwise be told how to
  // join by a set of runs they are not showing — one trail's lanes labelled "2 selected runs" and
  // numbered positionally because the reader had earlier compared it against another trail.
  const trailScopeJoin = (): TrailJoin => joinFor(!onTrailTab() && st.trailPick ? trailPickSessions() : null);
  // The rule itself, over any candidate set — the pick bar has to answer it for what is TICKED,
  // before that set is staged, and its note would drift from the stage it opens if it asked
  // differently. `null` means a trail scope, whose runs share a spine by construction. The rule
  // lives in the model beside the scope rule it mirrors, so the two can't drift.
  const joinFor = (runs: number[] | null): TrailJoin => runs ? trailJoinFor(runs.map((i) => trailKey(SESSIONS[i]))) : 'step';
  // The chunk-hydration token for a picked stage. Built in one place because `ensureScopeChunks`
  // compares the token it was given against a freshly-built one to decide whether the reader is
  // still on the same stage — two spellings would never match, and the stage would never resolve.
  const pickToken = (runs: number[]) => `pick:${runs.join(',')}`;
  // The stage the reader is on right now, as the same token its loader was handed.
  const currentStageToken = () => (onTrailTab() ? detailTrailToken()
    : st.view === 'compare' && st.trailPick ? pickToken(st.trailPick)
    : null);
  // Pull in the traces a stage needs. A chunked document parses a run's trace on first open, so a
  // stage can be entered — deep-linked or clicked into — before any of its lanes exist; the
  // loading shell stands in until this resolves. Without it, a reloaded or shared trail URL read a
  // download still in flight as a broken link and dropped the reader on the run index.
  const trailChunksPending = new Set<string>();
  const ensureScopeChunks = (runs: number[], token: string) => {
    const waiting = runs.filter((i) => unhydrated.has(i));
    if (!waiting.length || trailChunksPending.has(token)) return;
    trailChunksPending.add(token);
    Promise.all(waiting.map(awaitSessionChunk)).then(() => {
      trailChunksPending.delete(token);
      // Only if the reader is still waiting on this same stage — they may have navigated away.
      if (currentStageToken() !== token) return;
      // Hydration can also disqualify: a run whose chunk turns out to hold no trace at all. A
      // Compare pick is the reader's own choice of runs, so it is never taken away from them —
      // only a trail, whose whole claim is that its lanes align, can stop being true, and its tabs
      // go with it.
      if (onTrailTab() && !detailTrailAvailable(st.session)) st.tab = 'timeline';
      writeRoute(true);
      render();
    });
  };
  // The Compare view diffs any two runs' tool timelines and event streams — deliberately NOT
  // gated on same-trail like the trail tabs: the same test on two device types is exactly the
  // pair whose event capture differences matter (tablet-only hardware streams, phone-only
  // attestation), and those runs may carry per-device trail files. Not gated on hydration either —
  // chunked documents (the big CI aggregates, i.e. the common multi-run case) hydrate the two
  // picked runs when the view opens, exactly as a detail open does.
  //
  // Link-out stubs carry no payload to diff, so they are filtered OUT of the pickers rather than
  // disqualifying the report: a run index that lists skipped rows as stubs alongside real runs is
  // ordinary, and the usable pair is exactly what the reader wants compared.
  const comparableRuns = () => SESSIONS.map((_, i) => i).filter((i) => stageable(SESSIONS[i]));
  const compareViewAvailable = () => comparableRuns().length > 1;
  // A run's platform and device identity, read straight off meta. Hoisted above the boot-time
  // route apply: a `?view=compare&basesession=<id>` link picks the baseline's same-trail partner while the
  // route is applied, before the index's own helpers further down have initialized.
  const runPlatform = (s) => String((s.meta && s.meta.platform) || '').trim();
  const runDeviceType = (s) => String((s.meta && s.meta.deviceType) || '');
  const runDeviceClassifier = (s) => String((s.meta && s.meta.deviceClassifier) || '');
  const sameTrailComparePartner = (session: number) => {
    const key = trailKey(SESSIONS[session]);
    if (!key || comparableRuns().indexOf(session) < 0) return null;
    const candidates = comparableRuns().filter((i) => i !== session && trailKey(SESSIONS[i]) === key);
    const deviceKey = (i: number) => [runPlatform(SESSIONS[i]), runDeviceClassifier(SESSIONS[i]), runDeviceType(SESSIONS[i])].join('\u0001');
    return candidates.find((i) => deviceKey(i) !== deviceKey(session)) ?? candidates[0] ?? null;
  };
  // Which pair the view opens on. The rule is in the compare model (pure, bun-tested); this only
  // supplies the document's comparable runs and their trail identities.
  const defaultComparePair = () => comparePairDefault(comparableRuns().map((i) => ({ index: i, trailKey: trailKey(SESSIONS[i]) })));
  // What a live push has delivered for a run whose chunk is still unparsed. Hydration assigns the
  // chunk over the stub, and that chunk is the run as it stood when the document was written — so
  // without this a `deviceLog` or `events` stream a push had already merged in would silently roll
  // back to the older copy the moment the reader opened the run.
  const livePatched = new Map<number, Record<string, unknown>>();
  // A chunk element the HTML parser has NOT closed yet holds a partial payload: its text keeps
  // growing until the `</script>` end tag lands, and `nextSibling` is the parser's own signal that
  // it has. A completed document has nothing left to stream, so the final chunk qualifies there.
  const chunkComplete = (el: HTMLElement | null) => !!el && (el.nextSibling != null || String(document.readyState || 'complete') === 'complete');
  // readJsonScript for a chunk that arrives with the streaming document tail. Parsing a
  // still-growing chunk can only fail, and on a large report (CI aggregates run to hundreds of
  // megabytes) re-scanning a multi-megabyte string on every poll turn burns the same main thread
  // the download runs on, so the wait feeds itself and the run never opens.
  const readStreamedJsonScript = (id: string) => {
    const el = document.getElementById(id);
    if (!chunkComplete(el)) return null;
    try { return JSON.parse(el.textContent || ''); } catch (_) { return null; }
  };
  // How many session chunks have finished streaming. They arrive in document order, so the first
  // one still missing is the count, which is the honest progress the loading view reports.
  const arrivedSessionChunks = (): number => {
    let n = 0;
    while (n < SESSIONS.length && chunkComplete(document.getElementById(`tb-session-${n}`))) n++;
    return n;
  };
  const loadingProgressText = () => (MULTI
    ? `Downloaded ${arrivedSessionChunks()} of ${SESSIONS.length} runs. This one opens as soon as its data arrives.`
    : 'This run opens as soon as its data arrives.');
  // Patched in place rather than re-rendered: the loading view is otherwise static, and a full
  // render every 50ms would throw away the spinner's animation frame each turn. Only a changed
  // count is written back, because the note sits in a role=status live region and rewriting the
  // same sentence 20 times a second would have a screen reader read it out on every turn.
  const refreshLoadingProgress = () => {
    const note = root.querySelector<HTMLElement>('[data-run-loading-progress]');
    if (!note) return;
    const text = loadingProgressText();
    if (note.textContent !== text) note.textContent = text;
  };
  // Parse a session's chunk into its stub. Returns true once the session is usable: synchronously
  // when the chunk is already in the DOM (the common case), or — document fully loaded but the
  // chunk genuinely absent/malformed — by giving up on hydration so the run opens with what the
  // index carries instead of hanging.
  const hydrateSession = (i: number): boolean => {
    if (!unhydrated.has(i)) return true;
    const docComplete = String(document.readyState || 'complete') === 'complete';
    const full = readStreamedJsonScript(`tb-session-${i}`);
    if (full) {
      // The recording rides in the #tb-clip-<i> chunk directly after this one (see
      // buildMultiReportHtml) — usually the bulk of the session's bytes, so on a streaming document
      // it can lag well behind. A blanked `clip.uri` says the bytes are in that chunk, and a render
      // before it closes would find no clip and settle on per-step screenshots with nothing to
      // repaint it once the chunk lands. Hold while the document is still streaming; a completed
      // document without one is the truncated-download case — open degraded, as below.
      // A multi-device run's other recordings ride in #tb-clip-<i>-<k> after it, held for alike.
      const videos = full.video ? [full.video, ...(full.video.companions || [])] : [];
      const awaitingClip = !docComplete && videos.some((video, k) => video.clip && !video.clip.uri
        && !readStreamedJsonScript(k === 0 ? `tb-clip-${i}` : `tb-clip-${i}-${k}`));
      if (awaitingClip) return false;
      Object.assign(SESSIONS[i], full);
      const patch = livePatched.get(i);
      if (patch) { Object.assign(SESSIONS[i], patch); livePatched.delete(i); }
      hydrationFailures.delete(i); unhydrated.delete(i); return true;
    }
    if (docComplete) { hydrationFailures.add(i); unhydrated.delete(i); return true; }
    return false;
  };
  // Await a chunk that hasn't streamed in yet (the run was opened while the document tail is
  // still downloading). Cheap 50ms poll — it only ever runs during that streaming window, which
  // hydrateSession's readyState check bounds. Each turn refreshes the loading view's progress line
  // so a long wait on a big report reads as a download in flight, not a hung page.
  const awaitSessionChunk = (i: number): Promise<void> => new Promise((resolve) => {
    const poll = () => {
      if (hydrateSession(i)) { resolve(); return; }
      refreshLoadingProgress();
      setTimeout(poll, 50);
    };
    poll();
  });
  // The embedded session recording (VideoInfo.clip) is hoisted out of the boot payload into an
  // inert #tb-clip-<i> JSON chunk (see buildMultiReportHtml), so boot never parses its bytes. It is
  // resolved lazily — the chunk is only JSON.parsed on the first surface about to show video — and
  // a miss is NOT cached: the chunk may still be streaming in.
  //
  // The data: URI is turned into a Blob object URL rather than being handed to the element
  // directly. A <video src="data:..."> plays in every browser but SEEKS unreliably in some, which
  // is the one thing every consumer here does; a Blob has a real byte range behind it. It is minted
  // once per session and kept for the page's lifetime — the frame surfaces, Trail Replay, and the
  // playback engine all want the same bytes, and re-minting per surface would hold several decoded
  // copies of the same video.
  const clipUrlCache: Record<string, string | null> = {};
  installClipFallback();
  // Sessions whose recording the browser could not decode — a truncated or badly muxed file, or a
  // browser without a VP9 decoder. Once a <video> has fired `error` on it, every surface answers
  // "no recording" for that session and takes the path a session without one takes, instead of
  // holding a dead player. Keyed like clipUrlCache, for the page's life.
  const clipUnplayable: Record<string, boolean> = {};
  const clipObjectUrl = (uri: string, mime: string, key: string): string | null => {
    if (key in clipUrlCache) return clipUrlCache[key];
    let url: string | null = null;
    try {
      const comma = uri.indexOf(',');
      if (uri.slice(0, 5) === 'data:' && comma > 0) {
        const raw = atob(uri.slice(comma + 1));
        const bytes = new Uint8Array(raw.length);
        for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
        url = URL.createObjectURL(new Blob([bytes], { type: mime }));
        // Kept for the in-page fallback player: a host whose CSP bars media from blob: (a CI
        // artifact host) fails every <video> on this URL, and the fallback decodes these bytes.
        registerClipBytes(url, bytes);
      } else {
        // A linked (non-embedded) clip is already a URL the element can range-request.
        url = uri;
      }
    } catch (e) { url = null; }
    clipUrlCache[key] = url;
    return url;
  };
  /**
   * A session's playable recording, whichever way this page got one: the archive loader's
   * `videoClip` (object URL over the zip's own bytes) when it loaded one, otherwise the clip the
   * DOCUMENT carries. That ordering matters — an archive's clip is the original capture at full
   * quality, the embedded one is the report-sized re-encode — and it is what lets every existing
   * `videoClip` consumer light up in an exported report without knowing this exists.
   */
  //
  // A multi-device session has one recording per device, start device first — `video` and its
  // `companions` in a document, `videoClips` from the archive loader. Recording k is cached under
  // `<session>` for k = 0 and `<session>-<k>` otherwise, the same key the document hoists its
  // bytes under (#tb-clip-<key>), so every per-recording table here (clipUrlCache, clipUnplayable,
  // clipDurations) is keyed alike. Recording 0 is the start device's.
  // An archive's recordings arrive as blob: URLs. Their bytes are registered on first use, as an
  // embedded recording's are, so frame stepping and the in-page fallback player can read them, and
  // released on teardown. The archive loader hands them over alongside each clip (not enumerable,
  // see sessionVideoClips in zip-report-core.js); a payload that crossed a JSON boundary on the way
  // here (Trail Runner's zip screen renders into a same-origin srcdoc frame) has lost them, but its
  // blob: URL still resolves in this page, so a WebM's bytes are read back from it.
  const registeredZipClipUrls = new Set<string>();
  const registerZipClipBytes = (clip: VideoClip) => {
    if (!clip.url || registeredZipClipUrls.has(clip.url)) return;
    const url = clip.url;
    const bytes = (clip as { bytes?: unknown }).bytes;
    if (bytes instanceof Uint8Array) {
      registeredZipClipUrls.add(url);
      registerClipBytes(url, bytes);
      return;
    }
    if (url.slice(0, 5) !== 'blob:' || clip.mime !== 'video/webm' || typeof fetch !== 'function') return;
    registeredZipClipUrls.add(url);
    fetch(url).then((r) => r.arrayBuffer()).then((buffer) => {
      // Torn down while reading: the next archive's viewer owns the tables now.
      if (registeredZipClipUrls.has(url)) registerClipBytes(url, new Uint8Array(buffer));
    }).catch(() => { /* frame stepping falls back to a nominal frame; nothing else depends on it */ });
  };
  const sessionClipKey = (sessionIndex: number, k: number) => (k === 0 ? String(sessionIndex) : `${sessionIndex}-${k}`);
  const sessionZipClips = (session: SessionPayload): VideoClip[] | null => (
    session.videoClips && session.videoClips.length ? session.videoClips : session.videoClip ? [session.videoClip] : null
  );
  const sessionVideos = (session: SessionPayload): VideoInfo[] => (session.video ? [session.video, ...(session.video.companions || [])] : []);
  const sessionClipAt = (sessionIndex: number, k: number): VideoClip | null => {
    const session = SESSIONS[sessionIndex];
    if (!session) return null;
    const key = sessionClipKey(sessionIndex, k);
    if (clipUnplayable[key]) return null;
    const zipClips = sessionZipClips(session);
    if (zipClips) {
      const clip = zipClips[k] || null;
      if (clip) registerZipClipBytes(clip);
      return clip;
    }
    const video = sessionVideos(session)[k];
    const clip = video && video.clip;
    if (!clip) return null;
    const uri = clip.uri || readStreamedJsonScript(`tb-clip-${key}`);
    if (!uri || typeof uri !== 'string') return null;
    const url = clipObjectUrl(uri, clip.mime || 'video/webm', key);
    return url ? { url, startMs: clip.startMs, endMs: clip.endMs, mime: clip.mime || 'video/webm', device: video.device ?? null } : null;
  };
  // The first of a session's recordings that still plays, or -1: one that failed to decode must not
  // hide another device's that plays.
  const firstPlayableClipIndex = (sessionIndex: number): number =>
    sessionRecordingDevices(sessionIndex).findIndex((_, k) => sessionClipAt(sessionIndex, k) != null);
  /** The first device a trace names, or null when it names none. */
  const firstTracedDevice = (trace: TraceStep[] | undefined): string | null => {
    for (const t of trace || []) if (t.device) return t.device;
    return null;
  };
  // The device each of a session's recordings shows and the capture window it covers, in recording
  // order; a null device for a recording that names none. Empty for a session with no recording.
  // One device can own several: a companion unbound and bound again records a new file each time.
  const sessionRecordings = (sessionIndex: number): Array<{ device: string | null; startMs: number; endMs: number }> => {
    const session = SESSIONS[sessionIndex];
    if (!session) return [];
    const zipClips = sessionZipClips(session);
    const of = (r: { device?: string | null; startMs: number; endMs: number }) => ({ device: r.device ?? null, startMs: r.startMs, endMs: r.endMs });
    return zipClips ? zipClips.map(of) : sessionVideos(session).map(of);
  };
  const sessionRecordingDevices = (sessionIndex: number): Array<string | null> => sessionRecordings(sessionIndex).map((r) => r.device);
  // Each recording's place among its device's, in capture order (1 for the first), and how many
  // that device made — so the Video tab can number a device's repeat recordings.
  const sessionRecordingOrdinals = (sessionIndex: number): Array<{ n: number; of: number }> => {
    const recordings = sessionRecordings(sessionIndex);
    return recordings.map((r, k) => {
      const same = recordings.filter((o) => o.device === r.device);
      const n = same.filter((o) => o.startMs < r.startMs || (o.startMs === r.startMs && recordings.indexOf(o) < k)).length + 1;
      return { n, of: same.length };
    });
  };
  // What the Video tab calls each recording: its device, numbered in capture order when that device
  // recorded more than once ("buyer", "buyer (2)"), so every recording gets a button of its own.
  const sessionRecordingLabels = (sessionIndex: number): Array<string | null> => {
    const ordinals = sessionRecordingOrdinals(sessionIndex);
    return sessionRecordingDevices(sessionIndex).map((device, k) =>
      device == null || ordinals[k].n === 1 ? device : `${device} (${ordinals[k].n})`);
  };
  // What the Video tab REMEMBERS a pick as: device and ordinal, never the label — a device may
  // literally be named `buyer (2)`, and the label alone would send its button to another recording.
  const sessionRecordingKeys = (sessionIndex: number): string[] => {
    const ordinals = sessionRecordingOrdinals(sessionIndex);
    return sessionRecordingDevices(sessionIndex).map((device, k) => JSON.stringify([device, ordinals[k].n]));
  };
  // Every recording of the device recording `k` shows, as clips in capture order: the clips a
  // one-device surface (a Trail Replay lane) switches between as the playhead crosses a rebind.
  const sessionClipsLike = (sessionIndex: number, k: number): VideoClip[] => {
    if (k < 0) return [];
    const recordings = sessionRecordings(sessionIndex);
    return recordings
      .map((r, i) => (r.device === recordings[k].device ? sessionClipAt(sessionIndex, i) : null))
      .filter((clip): clip is VideoClip => clip != null)
      .sort((a, b) => a.startMs - b.startMs);
  };
  // Of the recordings showing `device`, the one whose window covers `atMs`, else the one whose
  // window is nearest it; the first listed when there is no instant to go by. -1 when none shows it.
  const recordingIndexAt = (sessionIndex: number, device: string | null, atMs: number | null): number => {
    let best = -1;
    let bestGap = Infinity;
    sessionRecordings(sessionIndex).forEach((r, k) => {
      if (r.device !== device) return;
      const gap = atMs == null ? 0 : atMs < r.startMs ? r.startMs - atMs : atMs > r.endMs ? atMs - r.endMs : 0;
      if (gap < bestGap) { best = k; bestGap = gap; }
    });
    return best;
  };
  // Which of a session's recordings shows `device`: -1 when none does, so that device's surface
  // steps screenshots instead of playing another device's screen. Only the FIRST lane falls back to
  // recording 0, the start device's: when that recording names no device (it predates per-device
  // capture, or ran on a host that bound none, and filmed the device the trail started on), and for
  // a `device` of null (a single-device run, or the rows a trail ran before it chose a device). For
  // null, only while recording 0 is the start device's: when the start device's file was unusable a
  // companion's leads instead, and the one sign of it here is a named recording 0 the trace does not
  // act on first. A session that switched devices before the start device acted looks the same, so
  // its early rows show screenshots — never another display's recording.
  // A device that recorded more than once plays the recording whose window covers `atMs`, the
  // instant being shown (see recordingIndexAt); without one, its first.
  const sessionClipIndexFor = (sessionIndex: number, device: string | null, firstLane: boolean, atMs: number | null = null): number => {
    const devices = sessionRecordingDevices(sessionIndex);
    if (!devices.length) return -1;
    const k = device == null ? -1 : recordingIndexAt(sessionIndex, device, atMs);
    if (k >= 0) return k;
    if (!firstLane) return -1;
    if (devices[0] == null) return recordingIndexAt(sessionIndex, null, atMs);
    if (device != null) return -1;
    const first = firstTracedDevice((SESSIONS[sessionIndex] || {}).trace);
    return first == null || first === devices[0] ? recordingIndexAt(sessionIndex, devices[0], atMs) : -1;
  };
  // ── Step thumbnails that play their step ─────────────────────────────────────────────────────
  // A still of a session that was recorded carries where its step sits in that recording, and
  // hovering (or focusing) it plays the stretch from the step's start to the captured frame once,
  // then rests on that frame, with controls to pause, scrub and change speed. Any surface opts a
  // `.galshot` in by stamping shotClipMark's attrs on it; the gallery wiring pass (wireShotClip)
  // does the rest, and the zoom opened from it plays the same stretch, so a new strip
  // of step frames plays the same way without code of its own.
  const prefersReducedMotion = () => {
    try { return typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches; } catch (err) { return false; }
  };
  // The device row `i` ran on: its own, else the last one named before it — a step without a
  // device of its own ran on the last one named (the carry-forward tlDevice applies).
  const traceDeviceAt = (trace: TraceStep[] | undefined, i: number): string | null => {
    let device: string | null = null;
    for (const t of trace || []) {
      if (t.device) device = t.device;
      if (t.i === i) break;
    }
    return device;
  };
  // The device a capture at `at` was taken on. A row is stamped with the device it ends on, so
  // when it hands over partway through, only a capture at or after its last handover is on that
  // device, and one before its first handover is on the device the row before it ran on. Anywhere
  // else (between two handovers, or tied to no one call in the row) it can't be told: undefined.
  // No device named (no row, or an unstamped one) means the one device of a single-device run, and
  // can't be told in a run whose rows name more than one.
  const captureDevice = (trace: TraceStep[], at: { step: number; kid: number | null } | null): string | null | undefined => {
    const multi = new Set(trace.map((t) => t.device).filter(Boolean)).size > 1;
    const named = (device: string | null | undefined) => device || (multi ? undefined : null);
    const index = at ? trace.findIndex((t) => t.i === at.step) : -1;
    const row = index >= 0 ? trace[index] : null;
    if (!row) return named(null);
    const switches: number[] = [];
    (row.children || []).forEach((c, kid) => { if (c.label === 'switchDevice' && c.ok !== false) switches.push(kid); });
    if (!switches.length || (at!.kid != null && at!.kid >= switches[switches.length - 1])) return named(row.device);
    if (at!.kid != null && at!.kid < switches[0]) return named(index > 0 ? trace[index - 1].device : null);
    return undefined;
  };
  // The attributes that make a thumbnail playable: which session's recording (and which of its
  // recordings, for a device that recorded more than once) shows the frame row `rowId` (or its
  // dispatch `kid`) captured, the step's start, and the instant the frame was taken, as epoch ms.
  // Taken is the capturing record's END (shotEndTs), not the cue Replay places the still by
  // (`cueMs`, the action's start): ending there would rest a beat before the still, on the screen
  // the action was about to change. The cue stands in only where no end is known: a recording that
  // stopped before a known end never shows the still's screen, so it keeps its still. Empty — the cell stays a still — when no recording of that device covers
  // the frame, or the reader asked for reduced motion.
  type ShotClipMark = { attrs: string; lengthSec: number };
  // A recording url a thumbnail may load, under the attachment media rule: the archive's blob:, an
  // embedded data: video, a hosted http(s) file, or a linked report's relative path.
  const playableClipUrl = (url: string | null | undefined) => !!safeAttachmentSrc(url);
  const shotClipMark = (sessionIndex: number, rowId: number, kid: number | null, fromMs: number | null, cueMs: number | null): ShotClipMark | null => {
    const session = SESSIONS[sessionIndex];
    if (!session || prefersReducedMotion()) return null;
    const row = (session.trace || []).find((t) => t.i === rowId);
    const child = row && kid != null ? (row.children || [])[kid] : null;
    const takenMs = (kid != null ? child && child.shotEndTs : row && row.shotEndTs) ?? null;
    const atMs = takenMs ?? cueMs;
    if (atMs == null) return null;
    // A row's own still is its last capture, so it is on the device the row ends on. A dispatch's is
    // on whichever device was active when it ran; one between two handovers can't be told: a still.
    const device = kid == null ? traceDeviceAt(session.trace, rowId) : captureDevice(session.trace || [], { step: rowId, kid });
    if (device === undefined) return null;
    const k = sessionClipIndexFor(sessionIndex, device, device == null || firstTracedDevice(session.trace) === device, atMs);
    const recording = k >= 0 ? sessionRecordings(sessionIndex)[k] : null;
    const clip = recording ? sessionClipAt(sessionIndex, k) : null;
    if (!recording || !clip || !playableClipUrl(clip.url)) return null;
    const toMs = atMs;
    if (!shotClipCovers(recording, toMs)) return null;
    // As long as the stretch that plays: a step that began before the recording did plays from its first frame.
    const lengthSec = Math.max(SHOT_CLIP_MIN_SEC, (toMs - Math.max(fromMs ?? toMs, recording.startMs)) / 1000);
    return {
      attrs: ` data-clip-run="${esc(sessionIndex)}" data-clip-k="${esc(k)}"${fromMs != null ? ` data-clip-from="${esc(fromMs)}"` : ''} data-clip-to="${esc(toMs)}"`,
      lengthSec,
    };
  };
  // A playable still's caption hint: how long its step runs. Outside the screenshot, so nothing is
  // drawn over the captured screen until the reader hovers it.
  const shotClipHintHtml = (mark: ShotClipMark) =>
    `<span class="shotcliphint" title="Hover the screenshot to play this step">▶ ${formatShotClipLength(mark.lengthSec)}</span>`;
  // One element per session for the thumbnails, moved into whichever is playing: a wall of them
  // must not hold a decoder per cell. The src is the session's recording, so a second hover in the
  // same session plays without reloading it. The zoom keeps an element of its own: Chrome paints a
  // thumbnail's element black once it is moved into the overlay, though its frames still decode.
  // A slot is keyed by its url too: another recording gets a fresh element, since the CSP fallback
  // adopts an element for good and would keep drawing the old file. Only the few most recently
  // used are kept, each holding a decoder and its file until released.
  const SHOT_CLIP_KEPT_VIDEOS = 4;
  const shotClipVideos = new Map<string, HTMLVideoElement>();
  const releaseShotClipVideo = (vid: HTMLVideoElement) => {
    const owner = shotClipOwners.get(vid);
    if (owner) owner.stop();
    vid.pause();
    if (vid.parentNode) vid.parentNode.removeChild(vid);
    vid.removeAttribute('src');
    if (vid.load) vid.load();
  };
  const shotClipVideo = (surface: 'thumb' | 'zoom', sessionIndex: number, clip: VideoClip): HTMLVideoElement | null => {
    if (!clip.url || !playableClipUrl(clip.url)) return null;
    const key = `${surface}:${sessionIndex}:${clip.url}`;
    let vid = shotClipVideos.get(key);
    if (vid) shotClipVideos.delete(key);
    else {
      for (const [other, old] of shotClipVideos) if (other.startsWith(`${surface}:${sessionIndex}:`)) { shotClipVideos.delete(other); releaseShotClipVideo(old); }
      vid = document.createElement('video');
      const el = vid;
      const url = clip.url;
      // A linked recording is requested in CORS mode, so where its server allows it the zoom's
      // "Open frame" can read a frame back off it (a no-CORS load taints the canvas). A server that
      // doesn't allow it fails that load, so the element retries once without CORS: it still plays,
      // and Open frame reports it can't read the frame. Registered ahead of every other listener,
      // so the failed CORS attempt never reaches the player as a broken recording.
      if (/^https?:/i.test(url)) {
        el.crossOrigin = 'anonymous';
        el.addEventListener('error', (e) => {
          if (el.crossOrigin == null) return;
          e.stopImmediatePropagation();
          el.removeAttribute('crossorigin');
          el.src = url;
        }, true);
      }
      watchClipElement(el);
      el.className = 'shotclip';
      el.muted = true;
      el.playsInline = true;
      el.preload = 'auto';
      el.setAttribute('aria-hidden', 'true');
      el.src = url;
    }
    shotClipVideos.set(key, vid);
    for (const [other, old] of shotClipVideos) {
      if (shotClipVideos.size <= SHOT_CLIP_KEPT_VIDEOS) break;
      shotClipVideos.delete(other);
      releaseShotClipVideo(old);
    }
    return vid;
  };
  // The speed the reader last picked, shared by every thumbnail and the zoom for the page's life.
  let shotClipSpeed = SHOT_CLIP_SPEED;
  // Suppresses focus-to-play while focus is handed back to a thumbnail programmatically (closing
  // the zoom), so the still the reader just came from doesn't start playing under them.
  let shotClipQuietFocus = false;
  type ShotClipRef = { run: number; k: number; from: number | null; to: number };
  const shotClipRefOf = (el: HTMLElement): ShotClipRef | undefined => el.dataset && el.dataset.clipRun != null
    ? { run: Number(el.dataset.clipRun), k: Number(el.dataset.clipK), from: el.dataset.clipFrom != null ? Number(el.dataset.clipFrom) : null, to: Number(el.dataset.clipTo) }
    : undefined;
  const SHOT_CLIP_PLAY_ICON = '<svg viewBox="0 0 10 10" width="9" height="9" aria-hidden="true"><path d="M2 1l7 4-7 4z" fill="currentColor"/></svg>';
  const SHOT_CLIP_PAUSE_ICON = '<svg viewBox="0 0 10 10" width="9" height="9" aria-hidden="true"><path d="M2 1h2.2v8H2zM5.8 1H8v8H5.8z" fill="currentColor"/></svg>';
  type ShotClipBar = { bar: HTMLElement; play: HTMLButtonElement; seek: HTMLInputElement; time: HTMLElement; speed: HTMLButtonElement };
  // The player's controls: play/pause, a scrubber over this step's stretch only, where in the step
  // it is, and the speed. Its keys and clicks stay its own — they would otherwise open the zoom,
  // jump the timeline, or pan the zoomed image — except Escape, which still closes the zoom.
  const buildShotClipBar = (extraClass: string): ShotClipBar => {
    const bar = document.createElement('div'); bar.className = `shotclipbar${extraClass ? ` ${extraClass}` : ''}`;
    const button = (className: string) => { const b = document.createElement('button'); b.type = 'button'; b.className = `shotclipbtn ${className}`; return b; };
    const play = button('shotclipplay');
    const seek = document.createElement('input'); seek.type = 'range'; seek.className = 'shotclipseek'; seek.min = '0'; seek.step = '100'; seek.value = '0';
    seek.setAttribute('aria-label', 'Seek within this step');
    const time = document.createElement('span'); time.className = 'shotcliptime';
    const speed = button('shotclipspeed');
    bar.appendChild(play); bar.appendChild(seek); bar.appendChild(time); bar.appendChild(speed);
    bar.onclick = (e) => e.stopPropagation();
    bar.onpointerdown = (e) => e.stopPropagation();
    bar.onkeydown = (e) => { if (e.key !== 'Escape') e.stopPropagation(); };
    return { bar, play, seek, time, speed };
  };
  type ShotClipPlayer = {
    vid: HTMLVideoElement;
    playing: () => boolean;
    // Resting on the step's captured frame (or not yet on any frame): the surface shows its still.
    atEnd: () => boolean;
    dragging: () => boolean;
    toggle: () => void;
    stepFrames: (n: number) => void;
    stop: () => void;
  };
  // Which player drives each element: a new one takes the element over from the last.
  const shotClipOwners = new Map<HTMLVideoElement, ShotClipPlayer>();
  // Plays one step's stretch of a recording, from the step's start to its captured frame, and
  // drives `ui` to match. `mount` places the element; `onshown` says whether the surface should
  // show the video (a frame of the stretch is up) or its still (resting on the captured frame,
  // which the still shows sharper). Null when there's no recording to play.
  const createShotClipPlayer = (ref: ShotClipRef, ui: ShotClipBar, opts: { surface: 'thumb' | 'zoom'; autoplay: boolean; mount: (vid: HTMLVideoElement) => void; onshown: (shown: boolean) => void; onfail: () => void }): ShotClipPlayer | null => {
    if (typeof document === 'undefined') return null;
    const clip = sessionClipAt(ref.run, ref.k);
    // A recording that already failed to load stays failed: the cell keeps its still rather than
    // retrying the same broken file on every hover.
    if (!clip || clipUnplayable[sessionClipKey(ref.run, ref.k)]) return null;
    const vid = shotClipVideo(opts.surface, ref.run, clip);
    if (!vid) return null;
    const previous = shotClipOwners.get(vid);
    if (previous) previous.stop();
    let segment: ShotClipSegment | null = null;
    let playing = false;
    let hasFrame = false;
    let dead = false;
    let frame = 0;
    let afterSeek: (() => void) | null = null;
    let wantPlay = opts.autoplay;
    let scrubbing = false;
    let resumeAfterScrub = false;
    let dragging = false;
    const durationSec = () => (Number.isFinite(vid.duration) ? vid.duration : null);
    const atEnd = () => !segment || (!playing && !afterSeek && (!hasFrame || vid.currentTime >= segment.toSec - 0.01));
    const sync = () => {
      if (dead) return;
      const state = playing || afterSeek ? 'pause' : 'play';
      if (ui.play.dataset.icon !== state) { ui.play.dataset.icon = state; ui.play.innerHTML = state === 'pause' ? SHOT_CLIP_PAUSE_ICON : SHOT_CLIP_PLAY_ICON; }
      ui.play.setAttribute('aria-label', playing || afterSeek ? 'Pause' : 'Play this step');
      ui.speed.textContent = `${shotClipSpeed}×`;
      ui.speed.setAttribute('aria-label', `Playback speed ${shotClipSpeed}×, change`);
      if (!segment) { ui.seek.disabled = true; ui.time.textContent = ''; opts.onshown(false); return; }
      const lengthMs = Math.round(shotClipRunSecAt(segment, segment.toSec) * 1000);
      const atMs = atEnd() ? lengthMs : Math.round(shotClipRunSecAt(segment, vid.currentTime) * 1000);
      ui.seek.disabled = false;
      // Whole steps of the scrubber's own: a max off its step grid could never be dragged to, and
      // the end of the stretch is the one place the reader most needs to reach.
      ui.seek.max = String(Math.max(100, Math.ceil(lengthMs / 100) * 100));
      if (!scrubbing) ui.seek.value = String(atMs >= lengthMs ? ui.seek.max : atMs);
      ui.seek.style.setProperty('--seek', `${lengthMs > 0 ? Math.min(100, (atMs / lengthMs) * 100) : 100}%`);
      ui.time.textContent = `${formatShotClipTime(atMs / 1000)} / ${formatShotClipTime(lengthMs / 1000)}`;
      opts.onshown(!atEnd());
    };
    const cancelTick = () => { if (frame && typeof cancelAnimationFrame === 'function') cancelAnimationFrame(frame); frame = 0; };
    const seekTo = (sec: number, then: (() => void) | null) => {
      if (!segment) return;
      afterSeek = then;
      vid.currentTime = Math.max(segment.fromSec, Math.min(segment.toSec, sec));
    };
    // Stop ON the captured frame: a check overshoots by up to one check's worth of media, so the
    // rest is a seek to the exact instant, not wherever it paused. Frame callbacks give the
    // precision; timeupdate is the backstop where they don't run (a hidden page never fires them,
    // while its media still plays).
    const reachedEnd = () => {
      if (dead || !playing || !segment) return true;
      if (vid.currentTime < segment.toSec && !vid.ended) return false;
      playing = false;
      cancelTick();
      vid.pause();
      if (Math.abs(vid.currentTime - segment.toSec) > 0.01) seekTo(segment.toSec, null);
      sync();
      return true;
    };
    const tick = () => { if (!reachedEnd()) { sync(); frame = requestAnimationFrame(tick); } };
    const begin = () => {
      if (dead || !segment) return;
      playing = true;
      vid.playbackRate = segment.rate;
      const played = vid.play();
      if (played && typeof played.catch === 'function') played.catch(() => {});
      cancelTick();
      if (typeof requestAnimationFrame === 'function') frame = requestAnimationFrame(tick);
      sync();
    };
    const play = () => {
      if (dead) return;
      if (!segment) { wantPlay = true; return; }
      // From the captured frame (or no frame yet), playing means the step again from its start.
      if (atEnd()) seekTo(segment.fromSec, begin);
      else begin();
      sync();
    };
    const pause = () => {
      wantPlay = false;
      afterSeek = null;
      playing = false;
      cancelTick();
      vid.pause();
      sync();
    };
    const setSpeed = (speed: number) => {
      shotClipSpeed = speed;
      if (segment) segment = shotClipSegment(clip, ref.from, ref.to, durationSec(), speed) || segment;
      if (playing && segment) vid.playbackRate = segment.rate;
      sync();
    };
    const player: ShotClipPlayer = {
      vid,
      playing: () => playing || !!afterSeek,
      atEnd,
      dragging: () => dragging,
      toggle: () => (playing || afterSeek ? pause() : play()),
      stepFrames: (n: number) => {
        if (!segment) return;
        const from = atEnd() ? segment.toSec : vid.currentTime;
        pause();
        // The recording's own neighbouring frame where its frames are known (every WebM, embedded or
        // from an archive); an mp4's aren't, so it nudges by a nominal frame.
        const next = adjacentFrameTime(clip.url, from, n);
        seekTo(next != null ? next + FRAME_TIME_SLACK_SEC : from + n / 30, null);
      },
      stop: () => {
        if (dead) return;
        dead = true;
        cancelTick();
        if (shotClipOwners.get(vid) === player) shotClipOwners.delete(vid);
        vid.onloadedmetadata = null; vid.onseeked = null; vid.ontimeupdate = null; vid.onerror = null;
        vid.pause();
        if (vid.parentNode) vid.parentNode.removeChild(vid);
      },
    };
    shotClipOwners.set(vid, player);
    vid.onerror = () => { clipUnplayable[sessionClipKey(ref.run, ref.k)] = true; player.stop(); opts.onfail(); };
    // A frame of the stretch is up only once a seek lands: showing the element before that would
    // flash whatever frame it last rested on — another step's, when the element was just reused.
    vid.onseeked = () => {
      if (dead) return;
      hasFrame = true;
      const then = afterSeek;
      afterSeek = null;
      if (then) then(); else sync();
    };
    vid.ontimeupdate = () => { if (!reachedEnd()) sync(); };
    ui.play.onclick = () => player.toggle();
    ui.speed.onclick = () => setSpeed(nextShotClipSpeed(shotClipSpeed));
    ui.seek.onpointerdown = (e) => {
      e.stopPropagation();
      dragging = true;
      const release = () => { dragging = false; window.removeEventListener('pointerup', release, true); };
      window.addEventListener('pointerup', release, true);
    };
    ui.seek.oninput = () => {
      if (!segment) return;
      if (!scrubbing) { scrubbing = true; resumeAfterScrub = player.playing(); }
      if (player.playing()) { playing = false; afterSeek = null; cancelTick(); vid.pause(); }
      const atMs = Number(ui.seek.value);
      const lengthSec = shotClipRunSecAt(segment, segment.toSec);
      seekTo(atMs / 1000 >= lengthSec ? segment.toSec : shotClipMediaSecAt(segment, atMs / 1000), null);
      sync();
    };
    ui.seek.onchange = () => {
      scrubbing = false;
      if (resumeAfterScrub && !atEnd()) begin();
      resumeAfterScrub = false;
      sync();
    };
    opts.mount(vid);
    const start = () => {
      if (dead) return;
      segment = shotClipSegment(clip, ref.from, ref.to, durationSec(), shotClipSpeed);
      if (!segment) { player.stop(); opts.onfail(); return; }
      if (wantPlay) { wantPlay = false; play(); } else sync();
    };
    sync();
    if (vid.readyState >= 1 && Number.isFinite(vid.duration) && vid.duration > 0) start();
    else vid.onloadedmetadata = () => { vid.onloadedmetadata = null; start(); };
    return player;
  };
  // The thumbnail playing now, with its controls, fading in over the bottom of its still.
  let shotClipActive: { host: HTMLElement; player: ShotClipPlayer; ui: ShotClipBar } | null = null;
  const stopShotClip = (host?: HTMLElement) => {
    const active = shotClipActive;
    if (!active || (host && active.host !== host)) return;
    shotClipActive = null;
    active.player.stop();
    if (active.host.classList) active.host.classList.remove('clipactive', 'clipplaying');
    if (active.host.setAttribute) active.host.setAttribute('role', 'button');
    if (active.ui.bar.parentNode) active.ui.bar.parentNode.removeChild(active.ui.bar);
  };
  const playShotClip = (host: HTMLElement) => {
    if (typeof document === 'undefined' || prefersReducedMotion()) return;
    // Already this cell's: a click focusing a hovered cell must not restart its playback.
    if (shotClipActive && shotClipActive.host === host) return;
    const ref = shotClipRefOf(host);
    if (!ref) return;
    stopShotClip();
    const ui = buildShotClipBar('');
    const player = createShotClipPlayer(ref, ui, {
      surface: 'thumb',
      autoplay: true,
      mount: (vid) => host.appendChild(vid),
      onshown: (shown) => { if (host.classList) host.classList.toggle('clipplaying', shown); },
      onfail: () => stopShotClip(host),
    });
    if (!player) return;
    shotClipActive = { host, player, ui };
    host.appendChild(ui.bar);
    if (host.classList) host.classList.add('clipactive');
    // A playing still is a player, not a button: a button's contents are presentational, which
    // would hide what its play, seek and speed controls are. Enter still opens the zoom.
    if (host.setAttribute) host.setAttribute('role', 'group');
    // Tabbing out of the controls ends it like tabbing off the still does.
    ui.bar.addEventListener('focusout', (e: FocusEvent) => {
      const to = e.relatedTarget as Node | null;
      if (!to || !host.contains(to)) stopShotClip(host);
    });
  };
  // Hover plays for a pointer that can hover (a touch has no hover, and its tap opens the zoom);
  // keyboard focus plays too, so the preview isn't mouse-only. Leaving either restores the still —
  // except a pointer leaving a cell the keyboard is still in, or one still dragging its scrubber.
  // A click focuses the cell as well, so only keyboard focus (:focus-visible) outlasts the hover.
  const focusVisible = (el: Element | null) => {
    try { return !!el && typeof (el as HTMLElement).matches === 'function' && (el as HTMLElement).matches(':focus-visible'); } catch (err) { return false; }
  };
  const wireShotClip = (el: HTMLElement) => {
    if (!el.dataset || el.dataset.clipRun == null) return;
    el.onpointerenter = (e) => { if (hoverCapablePointer(e)) playShotClip(el); };
    el.onpointerleave = () => {
      const active = shotClipActive;
      if (active && active.host === el && active.player.dragging()) {
        const settle = () => { window.removeEventListener('pointerup', settle); if (!el.matches(':hover')) stopShotClip(el); };
        window.addEventListener('pointerup', settle);
        return;
      }
      const focused = document.activeElement;
      if (!(focused && el.contains(focused) && focusVisible(focused))) stopShotClip(el);
    };
    // Keyboard focus only: a click focuses the cell too, and opens the zoom rather than a hover.
    el.onfocus = () => { if (!shotClipQuietFocus && focusVisible(el)) playShotClip(el); };
    el.onblur = (e: FocusEvent) => { const to = e.relatedTarget as Node | null; if (!to || !el.contains(to)) stopShotClip(el); };
  };
  const generatedAt = RAW.generatedAt || (SESSIONS[0] && SESSIONS[0].meta && SESSIONS[0].meta.generatedAt) || '';
  // `?chrome=none` — the report is embedded in a host that already renders a run header of its own
  // (Trail Runner's run details). Drop the duplicated identity row: the run title, the status dot,
  // and the theme toggle, whose owner is then the embedder, right down to which theme is on. It is
  // deliberately NOT a route key: it describes the frame the report is mounted in, not which
  // run/tab/step is on screen. writeRoute leaves params it doesn't own alone, so the flag rides
  // along through the route writes navigation performs and a reload inside the frame stays
  // chromeless — but nothing in here ever writes it, and no history entry can turn it on.
  const EMBEDDED = (() => {
    if (typeof location === 'undefined') return false;
    const search = String(location.search || '').replace(/^\?/, '');
    return !!search && search.split('&').some((pair) => pair === 'chrome=none');
  })();
  const themeKey = 'trailblaze-report-theme';
  const currentTheme = () => document.documentElement?.dataset?.theme === 'light' ? 'light' : 'dark';
  const renderThemeToggle = () => {
    const theme = currentTheme();
    const next = theme === 'dark' ? 'light' : 'dark';
    return `<button class="themetoggle" type="button" data-theme-toggle aria-label="Use ${next} mode" title="Use ${next} mode"><svg class="themeicon sun" viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="3.6" fill="none" stroke="currentColor" stroke-width="1.75"/><path d="M12 2.5v2M12 19.5v2M5.28 5.28l1.42 1.42M17.3 17.3l1.42 1.42M2.5 12h2M19.5 12h2M5.28 18.72l1.42-1.42M17.3 6.7l1.42-1.42" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round"/></svg><svg class="themeicon moon" viewBox="0 0 24 24" aria-hidden="true"><path d="M19.5 15.1A8 8 0 0 1 8.9 4.5a8 8 0 1 0 10.6 10.6Z" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round"/></svg></button>`;
  };
  const BACK_ICON_SVG = '<svg class="backicon" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 5 5 12l7 7M5 12h14" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round"/></svg>';
  const COMPARE_ICON_SVG = '<svg class="idxsorticon" viewBox="0 0 16 16" aria-hidden="true"><path d="M2.5 5h9m-2.5-2.5L11.5 5 9 7.5M13.5 11h-9M7 8.5 4.5 11 7 13.5" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"/></svg>';
  const CHEVRON_LEFT_SVG = '<svg class="txnavicon" viewBox="0 0 16 16" aria-hidden="true"><path d="m10 3-5 5 5 5" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"/></svg>';
  const CHEVRON_RIGHT_SVG = '<svg class="txnavicon" viewBox="0 0 16 16" aria-hidden="true"><path d="m6 3 5 5-5 5" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"/></svg>';
  const setTheme = (theme, persist = true) => {
    document.documentElement.dataset.theme = theme;
    if (persist) { try { localStorage.setItem(themeKey, theme); } catch (e) {} }
    root.querySelectorAll<HTMLElement>('[data-theme-toggle]').forEach((button) => {
      const next = theme === 'dark' ? 'light' : 'dark';
      button.setAttribute('aria-label', `Use ${next} mode`);
      button.setAttribute('title', `Use ${next} mode`);
    });
  };
  // Registered per boot, so it is torn down per boot too (disposeThemeListener, called from
  // disposeViewerGlobals) — otherwise a document that boots repeatedly, like the viewer shell loading
  // one archive after another, accumulates one stale follower per load.
  // Not registered when embedded: the host app owns the theme there, and its choice may be a pinned
  // one. Following the OS instead would yank the frame to dark the moment the OS flipped, with the
  // app around it still light.
  let disposeThemeListener = null;
  if (typeof matchMedia === 'function' && !EMBEDDED) {
    const media = matchMedia('(prefers-color-scheme: light)');
    const followSystem = (event) => { try { if (!localStorage.getItem(themeKey)) setTheme(event.matches ? 'light' : 'dark', false); } catch (e) {} };
    if (media.addEventListener) {
      media.addEventListener('change', followSystem);
      if (media.removeEventListener) disposeThemeListener = () => media.removeEventListener('change', followSystem);
    }
  }

  // Rebuild this self-contained document around either the full payload or one selected session.
  // No server is needed: screenshots, logs, event streams, and viewer code are already embedded.
  const downloadBlob = (parts, type, filename) => {
    const blob = new Blob(parts, { type });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a'); a.href = url; a.download = filename; a.style.display = 'none';
    document.body.appendChild(a); a.click(); a.remove(); setTimeout(() => URL.revokeObjectURL(url), 0);
  };
  // Both document exports (Export report, Download report) clone this document and rewrite its
  // payload node. A document that publishes its payload as a global instead — the daemon's
  // report-live.html, any embedder that injects window.__TB_RUN_DATA__ — has no node to rewrite, so
  // exportReport bails at its `if (!data) return` and the click does nothing. Adding a node to those
  // documents wouldn't fix it either: report-live.html loads its renderer from daemon-absolute
  // /trailrunner/app/*.js, so the clone would be a file that can't boot once the daemon exits.
  // The frame guards below already hide these items for such a document in the common case (a live
  // report links its frames), but a run with no frames at all leaves them nothing to find.
  const documentCarriesItsPayload = !!document.getElementById('tb-index') || !!document.getElementById('tb-run-data');
  // Deferred through whenDocumentComplete: exporting while the document tail is still streaming
  // would clone a DOM missing later #tb-session-<i>/#tb-clip-<i> chunks — a truncated file.
  // The exported runs travel as the `sessions` array (captured at click), so a deferred export
  // can't follow the user's later navigation to another run.
  const exportReport = (sessions, filename, title) => whenDocumentComplete(() => {
    const clone = document.documentElement.cloneNode(true) as HTMLElement;
    // The Strings tab's crop stylesheet is page state built from the payload; shipped, it would
    // carry every screenshot a second time.
    const cropSheet = clone.querySelector('#strcrops');
    if (cropSheet) cropSheet.remove();
    // Re-seed the static boot loader (the live document's first render replaced it) so the
    // exported file also paints a loader instead of a blank page while it boots.
    const heading = sessions.length === 1 ? (sessions[0].meta.title || 'Trailblaze run') : 'Trailblaze Report';
    const app = clone.querySelector('#app');
    if (app) app.innerHTML = tbBootLoaderHtml(heading);
    const titleEl = clone.querySelector('title'); if (titleEl) titleEl.textContent = title;
    const index = clone.querySelector('#tb-index');
    if (index) {
      // Chunked layout. A FULL export ships the clone as-is: every #tb-session-<i> /
      // #tb-clip-<i> chunk (and the canonical share URL in #tb-index) is already in place. A
      // single-run export renumbers instead: the exported run becomes run 0, so its chunks are
      // re-id'd, every other session's chunks are dropped, and the index is rewritten to just its
      // entry — shareUrl dropped, since a grafted deep link would point at a different run in the
      // hosted original. Session identity is stable across hydration (chunks Object.assign into
      // the boot stubs), so indexOf recovers the exported run's index.
      if (sessions.length !== SESSIONS.length) {
        const exportSession = SESSIONS.indexOf(sessions[0]);
        const entries = (readJsonScript('tb-index') || {}).sessions || [];
        index.textContent = toInertJson({ generatedAt, sessions: [entries[exportSession] || { meta: sessions[0].meta, llm: sessions[0].llm }] });
        // A multi-device run's other recordings ride in #tb-clip-<i>-<k>; they move with it.
        const companionClip = `tb-clip-${exportSession}-`;
        clone.querySelectorAll('[id^="tb-session-"], [id^="tb-clip-"]').forEach((el) => {
          if (el.id === `tb-session-${exportSession}`) el.id = 'tb-session-0';
          else if (el.id === `tb-clip-${exportSession}`) el.id = 'tb-clip-0';
          else if (el.id.startsWith(companionClip) && /^\d+$/.test(el.id.slice(companionClip.length))) el.id = `tb-clip-0-${el.id.slice(companionClip.length)}`;
          else el.remove();
        });
      } else {
        // A FULL chunked export ships #tb-index verbatim, so the daemon's all-runs URL has to be
        // taken out here. It is root-relative and means something only on the host that served
        // this document: re-hosted on a CI artifact server, `/report` resolves against THAT host
        // and the header offers a Compare that goes nowhere. (The single-run branch above rebuilds
        // the index from scratch and never carries it.)
        const shipped = readJsonScript('tb-index');
        if (shipped && shipped.allRunsUrl) {
          const { allRunsUrl: _offHost, ...rest } = shipped;
          index.textContent = toInertJson(rest);
        }
      }
      // The chunked clone ships its #tb-session-<i> payloads verbatim, so the blob: rule the legacy
      // branch below applies has to be applied to them too: a report rendered with the object URLs
      // kept (the zip viewer's in-page iframe) carries them inside these chunks, and downloading it
      // would save a file whose every Open resolves to nothing.
      clone.querySelectorAll('[id^="tb-session-"]').forEach((el) => {
        const stripped = chunkJsonWithoutRuntimeAttachments(el.textContent || '');
        if (stripped != null) el.textContent = stripped;
      });
      downloadBlob(['<!doctype html>\n' + clone.outerHTML], 'text/html;charset=utf-8', filename);
      return;
    }
    const data = clone.querySelector('#tb-run-data');
    if (!data) return;
    // Legacy monolithic layout (older exported files, in-app embed re-exports). The canonical
    // share URL only survives a FULL export: a single-run export out of a multi-run report
    // renumbers sessions (the exported run becomes run=0), so a grafted deep link would point at
    // a different run in the hosted original.
    // A recording clip is an object URL over bytes only THIS page holds, so it must not travel into
    // the download: a blob: reference resolves to nothing in a reopened file, and Replay would badge
    // the lane REC and then fail to play it. Today only a global-payload document can hold a clip,
    // and those are withheld from exporting entirely — this keeps the guarantee at the serialization
    // boundary rather than resting on that gate. Copies, not in-place edits: the live page keeps
    // playing its recording after an export.
    // blob: attachment values (the zip pipeline's object URLs) are page-lifetime references, so
    // they get the same treatment: stripped from the download, kept on the live page.
    // The document is rebuilt key by key below rather than spread from the source, which is also
    // what keeps the daemon's host-bound all-runs URL out of the download — the chunked branch
    // above has to delete it explicitly. Keep it that way: spreading the source would ship it.
    const exported = sessions.map((s) => {
      const att = withoutRuntimeAttachments(s.attachments);
      return (s.videoClip || s.videoClips || att.changed) ? { ...s, videoClip: null, videoClips: null, attachments: att.attachments } : s;
    });
    data.textContent = toInertJson({ generatedAt, ...(SHARE_URL && sessions.length === SESSIONS.length ? { shareUrl: SHARE_URL } : {}), sessions: exported });
    downloadBlob(['<!doctype html>\n' + clone.outerHTML], 'text/html;charset=utf-8', filename);
  });
  const fileSlug = (value) => String(value || 'run').toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '').slice(0, 60) || 'run';
  const screenshotEntries = (session) => (session.trace || []).flatMap((step) => {
    // Each row's inlined frame plus each folded child dispatch's own (duplicates within a row skipped).
    const inlined = (f) => f && /^data:image\//.test(String((session.shots || {})[f] || ''));
    const seen = new Set([step.screenshotFile]);
    return [
      ...(inlined(step.screenshotFile) ? [[step.label || step.screenshotFile, session.shots[step.screenshotFile]]] : []),
      ...(step.children || []).flatMap((c) => {
        if (!inlined(c.screenshotFile) || seen.has(c.screenshotFile)) return [];
        seen.add(c.screenshotFile);
        return [[`${step.label || ''} · ${c.label}`, session.shots[c.screenshotFile]]];
      }),
    ];
  }).map(([name, src], index) => [`${index + 1}. ${name}`, src]);
  // A report whose frames are references, not bytes: the daemon's own /report page, a
  // `--link-images` build, a device-farm run whose screenshots stay hosted. Exporting one produces
  // a file whose images point back at a server, so it looks portable and silently isn't — the
  // pictures die with the daemon or the artifact retention window.
  const linkedFrame = (value) => { const v = String(value || ''); return !!v && !/^data:/.test(v); };
  // The session recording is a frame too, and it follows the same embed-or-link switch as the step
  // screenshots (readVideo's clipValue in run-report-cli.ts). A run can have a recording and no
  // step screenshots at all, so a guard reading only `shots` would clear a linked video-only run
  // for export and hand back a file whose Video tab dies outside the serving daemon. The clip URI
  // is read off the payload as carried: a hoisted (embedded) one reads as '' here, which is neither
  // a link nor a claim of embedded bytes, and resolving the #tb-clip-<i> chunk just to answer this
  // would be the boot cost the hoist exists to avoid.
  // A linked event-stream payload dies with the server the same way.
  const linksItsFrames = (session) => Object.keys(session.shots || {}).some((f) => linkedFrame(session.shots[f]))
    || linkedFrame(session.video && session.video.clip ? session.video.clip.uri : '')
    || !!session.eventsHref;
  const exportScreenshots = (session) => {
    const screenshots = screenshotEntries(session);
    if (!screenshots.length) return;
    const title = `${session.meta.title || 'Trailblaze run'} screenshots`;
    const cells = screenshots.map(([name, src]) => `<figure><img src="${esc(src)}" alt="${esc(name)}"><figcaption>${esc(name)}</figcaption></figure>`).join('');
    const html = `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>${esc(title)}</title><style>body{margin:0;padding:24px;background:#0b0e11;color:#f4f5f7;font:14px/1.4 -apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif}h1{font-size:20px}.gallery{display:grid;grid-template-columns:repeat(auto-fill,minmax(220px,1fr));gap:18px}figure{margin:0;padding:12px;border:1px solid #2a3038;border-radius:10px;background:#14181d}img{display:block;width:100%;height:auto;border-radius:6px;background:#000}figcaption{margin-top:8px;color:#a8b0bc;font-size:12px;word-break:break-word}</style></head><body><h1>${esc(title)}</h1><div class="gallery">${cells}</div></body></html>`;
    downloadBlob([html], 'text/html;charset=utf-8', `trailblaze_run_${fileSlug(session.meta.title)}_screenshots.html`);
  };
  // Payloads past the driver's inline thresholds arrive gzipped (eventsGz, deviceLogGz/networkGz -
  // see packGz in run-report-cli.ts) and inflate lazily through one shared lifecycle: a cache Map
  // plus an inflight Map of promises, keyed by session and living OUTSIDE the session object so
  // exportReport re-embeds the compact form. Inflation kicks off when the session opens and
  // re-renders on completion; a failed inflate caches null so the tab renders a note instead of
  // retrying or breaking. ensure() always returns a promise so exports can await complete data.
  const makeInflater = (needsInflate, inflate) => {
    const cache = new Map();
    const inflight = new Map();
    const ensure = (session) => {
      if (!needsInflate(session) || cache.has(session)) return Promise.resolve();
      if (inflight.has(session)) return inflight.get(session);
      const done = inflate(session).then((value) => {
        inflight.delete(session);
        cache.set(session, value);
        if (st.view === 'detail' && D === session) render();
      });
      inflight.set(session, done);
      return done;
    };
    // Inflation is FINISHED — distinct from "produced data". A failed inflate caches null, so a
    // caller that infers pending-ness from a null accessor would re-arm ensure() forever; the
    // promise resolves from the cache immediately and its completion callback renders again.
    const settled = (session) => !needsInflate(session) || cache.has(session);
    return { cache, inflight, ensure, settled };
  };
  const eventsInflater = makeInflater(
    (session) => (session.eventsGz || session.eventsHref) && !session.events,
    async (session) => {
      const gz = session.eventsGz || await loadSidecarText(session.eventsHref);
      return gz ? inflateEventsGz(gz) : null;
    },
  );
  const ensureEventsInflated = eventsInflater.ensure;
  // An app crash the session recorded (`events/crash.ndjson`, or `crash.<device>`). Its rows are a
  // stream's, but a crash is too important to sit behind the opt-in Streams menu, so the App crash
  // event kind shows them in the main timeline as well; the stream itself stays selectable as any other.
  const isCrashStream = (stream) => !!stream && (stream.name === 'crash' || String(stream.name || '').startsWith('crash.'));
  // Only the CLI's report runs event formatters: Trail Runner's live run view and a ZIP opened in
  // the browser hand the crash stream over raw. Crash rows show by default, so they are formatted here.
  const withCrashRows = (streams) => {
    (streams || []).forEach((stream) => {
      if (!isCrashStream(stream) || (stream.rows && stream.rows.length)) return;
      const rows = formatRows(crashFormatter, (stream.events || []).map((e) => {
        try { return { t: e.t, data: JSON.parse(e.d) }; } catch { return { t: e.t, data: null }; }
      }));
      if (rows) Object.assign(stream, { rows, events: [] });
    });
    return streams;
  };
  const sessionEvents = (session) => withCrashRows(session.events || eventsInflater.cache.get(session) || null);
  // What each trailhead did with the previous trail's setup, read from the `trailhead` stream: reused
  // it, tried to and failed, or ran in full and why ctx.previousRun was null. Only a trailhead that
  // defines teardown logs a `setup` record, so a trail whose trailhead has none shows no decision.
  const trailheadSetupDecisions = (session) => {
    const stream = (sessionEvents(session) || []).find((s) => s && s.name === 'trailhead');
    const offered = new Map();
    const decisions = [];
    ((stream && stream.events) || []).forEach((e) => {
      let data;
      try { data = JSON.parse(e.d); } catch { return; }
      if (!data || typeof data.tool !== 'string') return;
      if (data.type === 'previousRun') offered.set(data.tool, data);
      if (data.type !== 'setup') return;
      const last = offered.get(data.tool);
      if (data.setup === 'reused' || data.setup === 'reuseFailed') {
        const failed = data.setup === 'reuseFailed';
        decisions.push({ tool: data.tool, kind: failed ? 'reuseFailed' : 'reused', sessionId: data.previousRunSessionId || null, trailheadSessionId: data.trailheadSessionId || null, reason: String(data.reason || ''), error: failed && data.error ? String(data.error) : '' });
      } else {
        const why = !last ? '' : last.previousRun ? `the trailhead did not reuse ${last.previousRun.sessionId}` : String(last.reason || '');
        decisions.push({ tool: data.tool, kind: 'full', sessionId: null, trailheadSessionId: null, reason: why, error: '' });
      }
    });
    return decisions;
  };
  // The session has events to show: inflated (or inline) streams, or a compressed payload that
  // will inflate once the session opens.
  const hasEvents = (session) => Boolean((sessionEvents(session) || []).length || session.eventsGz || session.eventsHref);
  // The session carries an event payload that finished loading without producing streams: a linked
  // file that is missing or blocked, or bytes that don't decode. A run that captured no events has
  // no payload at all, and one that captured an empty set inflates to [] — neither reads as this.
  const sessionEventsUnavailable = (session) => Boolean((session.eventsGz || session.eventsHref) && !session.events
    && eventsInflater.cache.has(session) && !eventsInflater.cache.get(session));
  const companionLogs = (session): CompanionDeviceLog[] => session.companionDeviceLogs || [];
  const logsInflater = makeInflater(
    (session) => session.deviceLogGz || session.networkGz || companionLogs(session).some((c) => c.deviceLogGz),
    async (session) => {
      const [deviceLog, network, companions] = await Promise.all([
        session.deviceLogGz ? inflateGzText(session.deviceLogGz) : null,
        session.networkGz ? inflateGzJsonArray(session.networkGz) : null,
        Promise.all(companionLogs(session).map((c) => (c.deviceLogGz ? inflateGzText(c.deviceLogGz) : null))),
      ]);
      return { deviceLog, network, companions };
    },
  );
  const ensureLogsInflated = logsInflater.ensure;
  // The session's tracer spans (SessionPayload.spans / spansGz) are read by the Perfetto export
  // only, so they inflate on that click rather than when the session opens.
  const spansInflater = makeInflater(
    (session) => session.spansGz && !session.spans,
    (session) => inflateGzJsonArray(session.spansGz),
  );
  const ensureSpansInflated = spansInflater.ensure;
  const sessionSpans = (session: SessionPayload): TracerSpan[] => session.spans || (spansInflater.cache.get(session) as TracerSpan[] | null) || [];
  const sessionDeviceLog = (session) => session.deviceLog || (logsInflater.cache.get(session) || {}).deviceLog || null;
  // Every device log the session carries, start device first: one entry on a single-device run, one
  // per device that captured a log on a multi-device one. `log` is null while (or if failing) a
  // compressed log inflates; `gz` says one is coming. `label` is unique within the session: a device
  // unbound and bound again writes a second log under the same name, labeled `buyer (2)`.
  // `label` is what the picker shows; `key` (device and ordinal) is what a pick is remembered as,
  // since a device may literally be named `buyer (2)` — the same rule as sessionRecordingKeys.
  const sessionDeviceLogs = (session): Array<{ device: string | null; label: string; key: string; log: string | null; gz: string | null }> => {
    const inflated = ((logsInflater.cache.get(session) || {}).companions || []) as Array<string | null>;
    const entries = [
      { device: session.deviceLogDevice || null, log: sessionDeviceLog(session), gz: session.deviceLogGz || null },
      ...companionLogs(session).map((c, i) => ({ device: c.device || null, log: c.deviceLog || inflated[i] || null, gz: c.deviceLogGz || null })),
    ].filter((entry, i) => i === 0 || entry.log || entry.gz);
    const seen = new Map<string, number>();
    const ordinals = new Map<string | null, number>();
    return entries.map((entry, i) => {
      const name = entry.device || `Device ${i + 1}`;
      const n = (seen.get(name) || 0) + 1;
      seen.set(name, n);
      const ordinal = (ordinals.get(entry.device) || 0) + 1;
      ordinals.set(entry.device, ordinal);
      return { ...entry, label: n > 1 ? `${name} (${n})` : name, key: JSON.stringify([entry.device, ordinal]) };
    });
  };
  const hasDeviceLog = (session) => sessionDeviceLogs(session).some((entry) => entry.log || entry.gz);
  const sessionNetwork = (session) => session.network || (logsInflater.cache.get(session) || {}).network || null;
  const transcriptInflater = makeInflater(
    (session) => session.llmMessagesGz && !session.llmMessages,
    (session) => inflateLlmMessagesGz(session.llmMessagesGz),
  );
  const ensureTranscriptsInflated = transcriptInflater.ensure;
  const sessionTranscripts = (session) => session.llmMessages || transcriptInflater.cache.get(session) || null;
  // Per-step view hierarchies for the UI Inspector (SessionPayload.hierarchies / hierarchiesGz).
  // Unlike events/logs, inflation is NOT kicked off when the session opens — a large hierarchies
  // map costs a main-thread JSON.parse most readers never need, so it's paid only when an
  // inspector is first opened (openInspector calls ensure; its completion re-render then corrects
  // the row affordances).
  const hierarchiesInflater = makeInflater(
    (session) => session.hierarchiesGz && !session.hierarchies,
    (session) => inflateGzJsonRecord(session.hierarchiesGz),
  );
  const ensureHierarchiesInflated = hierarchiesInflater.ensure;
  const sessionHierarchies = (session) => session.hierarchies || hierarchiesInflater.cache.get(session) || null;
  const stepHierarchy = (i) => { const h = sessionHierarchies(D); return h ? h[String(i)] : null; };
  // The selected step gets the device-side "Inspect UI" affordance when it is a non-header row
  // with a picture (an inlined screenshot, or the recording's frame at a screenshot-less capture)
  // AND a hierarchy. Known precisely once hierarchies are inline (or
  // inflated); while a compressed payload hasn't inflated yet the affordance shows optimistically
  // for a screenshot step, then corrects on the post-inflate re-render.
  const stepInspectable = (t) => Boolean(!t.objective && captureShownIn(st.session, captureShotFile(t))
    && (stepHierarchy(t.i) != null || (D.hierarchiesGz && !hierarchiesInflater.cache.has(D))));

  const logPayload = (session) => ({
    run: session.meta || {},
    deviceLog: sessionDeviceLog(session),
    ...(companionLogs(session).length
      ? { deviceLogDevice: session.deviceLogDevice || null, companionDeviceLogs: sessionDeviceLogs(session).slice(1).map(({ device, log }) => ({ device, deviceLog: log })) }
      : {}),
    network: sessionNetwork(session) || [],
    // `null` plus a note, not `[]`: an empty list reads as a run that captured no events.
    ...(sessionEventsUnavailable(session)
      ? { events: null, eventsError: 'The event streams could not be loaded: the file the report links them from is missing, blocked or undecodable.' }
      : { events: sessionEvents(session) || [] }),
    llm: session.llm || [],
    // The pooled transcript shape, exported as-is ({texts, calls[]} with calls aligned to `llm`
    // by index; resolve a message's text as texts[m.t]). Deliberately NOT resolved per call:
    // the history accumulates, so re-expanding pool refs rebuilds the quadratic naive shape —
    // ~200MB of export JSON for a 100-call session whose report carries ~4MB.
    llmMessages: sessionTranscripts(session),
  });
  const hasLogs = (session) =>
    Boolean(hasDeviceLog(session) || (session.network && session.network.length) || session.networkGz || hasEvents(session) || (session.llm && session.llm.length));
  const exportLogs = async (session) => {
    if (!hasLogs(session)) return;
    // Compressed payloads export inflated, never as opaque base64 - wait out any in-flight
    // inflation (logs, events AND transcripts) so the download can't race it and export empty fields.
    await Promise.all([ensureLogsInflated(session), ensureEventsInflated(session), ensureTranscriptsInflated(session)]);
    downloadBlob([JSON.stringify(logPayload(session), null, 2)], 'application/json;charset=utf-8', `trailblaze_run_${fileSlug(session.meta.title)}_logs.json`);
  };

  // `D` is the session currently in view; every renderer reads D.trace / D.llm / D.shots / D.meta /
  // D.recordingYaml, so the single-run renderers below are unchanged across a session switch.
  let D: SessionPayload = SESSIONS[0];
  const resolveTraceModel = createReportTraceModelResolver();
  const traceModel = () => resolveTraceModel(D);
  const traceRowById = (stepId) => {
    const index = traceModel().indexById.get(stepId);
    return index == null ? null : D.trace[index] || null;
  };
  const TIMELINE_EVENT_KINDS = ['tool', 'llm', 'decision', 'assert', 'fail', 'crash'];
  const crashStreamRowCount = () => (sessionEvents(D) || []).filter(isCrashStream).reduce((n, stream) => n + ((stream.rows && stream.rows.length) || (stream.events || []).length), 0);
  const stepCat = (t) => {
    if (!t.ok) return 'fail';
    // A decision request answers typed questions with probabilities; it is not an LLM call even
    // when an LLM backs the engine, so it gets its own kind (and colour, icon and filter).
    if (t.decision) return 'decision';
    const tool = String(t.tool || ''); const lbl = String(t.label || '').toLowerCase();
    if (t.llm != null || tool === 'agent step' || tool.indexOf('llm') === 0) return 'llm';
    if (lbl.indexOf('assert') === 0 || lbl.indexOf('verify') === 0 || tool.toLowerCase().indexOf('assert') >= 0) return 'assert';
    return 'tool';
  };
  const allTimelineEventKinds = () => [...TIMELINE_EVENT_KINDS];
  // The Timeline's open tracks, by stream name. Null-prototype: a stream is named by its file, so
  // `constructor` or `__proto__` is a name like any other and must not read as already open.
  const openTrackSet = () => Object.create(null) as Record<string, boolean>;
  // The kinds the Events filter offers for the open run: Decision only when the run has one, so a
  // run without decision requests keeps its familiar four-way filter.
  const offeredTimelineEventKinds = () => TIMELINE_EVENT_KINDS.filter((kind) => kind === 'decision' ? (D && Array.isArray(D.trace) && D.trace.some((t) => t && t.decision))
    : kind === 'crash' ? crashStreamRowCount() > 0
    : true);
  const selectedOfferedEventKinds = () => { const offered = offeredTimelineEventKinds(); return st.tlEventKinds.filter((kind) => offered.indexOf(kind) >= 0); };
  // Replay speeds, and the default. A trail runs for minutes, so 1× is a documentary: the useful
  // default is fast enough to watch a whole run and slow enough to see the devices diverge. The top
  // speed stops at 10× because a lane playing its recording drives a real media element, and
  // browsers refuse playbackRate past 16× — a faster ring would make video lanes fall back to
  // step-seeking while the screenshot lanes kept gliding.
  const TRAIL_SPEEDS = [1, 2, 5, 10];
  // How long an interaction's mark stays on screen, in the WATCHER's time rather than the run's.
  // Marks are events: they have to linger to be seen, and a run-clock constant would vanish at 10×
  // (800ms of run time is 80ms of real time) exactly when the reader most needs the cue.
  const TRAIL_MARK_LINGER_MS = 700;
  // Most marks a pane draws at once. Reading four dots on one screen is guesswork about which one
  // just happened; three is a legible trail of "here, then here, then here".
  const TRAIL_MARK_MAX = 3;
  // `kid` narrows the step selection to one folded child dispatch (index into the row's children):
  // the preview pane shows that dispatch's own frame and its args panel expands — how a batched
  // step's every interaction is reachable (WASM-report parity). Null selects the row itself.
  const st = { view: MULTI ? 'index' : 'detail', session: 0, tab: 'timeline', step: 0, kid: null, llmSel: 0, tlStreams: [], tlStreamName: null as string | null, tlEventKinds: allTimelineEventKinds(), tlMenuOpen: false, tlEventMenuOpen: false, tlTracksOpen: false, tlTrackOpen: openTrackSet(), tlTrackSel: null as string | null, tlSeek: null as { ms: number; step: number; kid: number | null } | null, deviceSetupOpen: true, trailheadOpen: true, trailOpen: true, teardownOpen: true, stepsOpen: {}, kidsOpen: {}, lightboxAll: false, lightboxZoom: 1, strMode: 'string' as 'string' | 'screen', strSel: null as number | null, strScreen: 0, strHit: 0, strKinds: { ...DEFAULT_STRING_KINDS } as Record<StringKind, boolean>, strVis: DEFAULT_STRING_VISIBILITY as StringVisibility, strQ: '', runGroup: '', runSort: 'original', runSearch: '', idxOpen: [], compareMode: false, playing: false, vSpeed: 1, vDevice: null as string | null, logDevice: null as string | null, pageTransition: '', trailAll: false, trailAlign: 'clock' as 'clock' | 'step', trailRowsOpen: {}, trailTracksOpen: {} as Record<string, boolean>, trailStripZoom: null as ReplayStripZoom | null, trailT: -1, trailLane: null, trailSpeed: 10, trailLanesOff: {}, trailPick: null as number[] | null, pick: [] as number[], backTo: '', backToTrail: null as { session: number; tab: string; lanesOff: Record<string, boolean>; tracksOpen: Record<string, boolean> } | null, backToCompare: null as { lanesOff: Record<string, boolean>; tracksOpen: Record<string, boolean> } | null, tabAt: null as number | null, cmpBase: defaultComparePair()[0] || 0, cmpVs: defaultComparePair()[1] || 1, cmpGapsOpen: {}, cmpEventsOpen: {} as Record<string, boolean>, cmpStreamsOpen: {} as Record<string, boolean>, cmpJumpAt: {} as Record<string, number>, cmpTab: 'screens', cmpStream: null as string | null, cmpEventGroup: 'stream' as 'stream' | 'step', cmpEventStep: null as string | null, cmpEventPlace: 0, cmpEventSearch: '', cmpEventDiffOnly: true, cmpMissing: null as { missingIds: string[]; wantedIds: { base: string | null; vs: string | null }; shownBase: number; shownVs: number; widenable: boolean } | null };
  const resetEventNavigator = () => {
    st.cmpStream = null;
    st.cmpEventGroup = 'stream';
    st.cmpEventStep = null;
    st.cmpEventPlace = 0;
    st.cmpEventSearch = '';
    st.cmpEventDiffOnly = true;
    st.cmpEventsOpen = {};
    st.cmpStreamsOpen = {};
    st.cmpJumpAt = {};
  };
  // The reader has now chosen a pair themselves, so the "the run your link asked for isn't here"
  // notice is spent — including when their choice lands back ON the pair it was stamped with,
  // which is exactly what leaving compare and re-entering it does. Only the handlers that can
  // reproduce the stamped pair need this; the side pickers always change the pair, so the stamp
  // retires the notice there on its own.
  const clearSubstitutionNotice = () => { st.cmpMissing = null; };
  // A one-render entry marker lets the compare controls explain where they came from without
  // replaying their entrance every time a checkbox updates the selected count.
  let compareModeEntering = false;
  // One comparison workspace owns both the N-run step grid and the A/B detail projections. The
  // staged runs are kept in the existing picked-stage state so the mature Trail grid renderer can
  // draw them without inventing a second alignment model. The pair is always present even for old
  // links that predate `pick=`.
  const comparisonRuns = () => {
    const staged = (st.trailPick || []).filter((i) => comparableRuns().indexOf(i) >= 0);
    const pair = [st.cmpBase, st.cmpVs].filter((i, at, all) => comparableRuns().indexOf(i) >= 0 && all.indexOf(i) === at);
    return staged.length >= 2 ? staged : pair;
  };
  // Hover previews are transient and never enter the route. Selection still owns focus, expansion,
  // and keyboard navigation; this only changes the device preview pane until the pointer leaves.
  let timelinePreview: { step: number; kid: number | null } | null = null;
  // Timeline playback stop handle (the active rAF engine run's stop function). Declared up here
  // (before openSession, which stops it) so the init-time openSession() call for a single-session
  // report doesn't hit a temporal-dead-zone ref.
  let timelinePlaybackStop = null;
  const stopTimeline = () => {
    st.playing = false;
    // The recording plays itself while the engine runs (it is only corrected for drift), so
    // stopping the engine is not enough to stop the video — pause it here, at the one chokepoint
    // every stop goes through, or a paused timeline keeps playing past the step it stopped on.
    if (typeof document !== 'undefined') {
      const clip = document.getElementById('tlvclip') as HTMLVideoElement | null;
      if (clip && !clip.paused) clip.pause();
    }
    if (!timelinePlaybackStop) return;
    const stop = timelinePlaybackStop;
    timelinePlaybackStop = null;
    stop();
  };
  // Transcript-lightbox state, declared up here (like timelinePlaybackStop) so the init-time
  // openSession() call can close a stale dialog without a temporal-dead-zone ref. The dialog
  // itself (openTranscript etc.) lives beside the zoom overlay below.
  let txEl = null;
  let txPanelEl = null;
  let txBodyEl = null;
  let txReturnFocus = null;
  let txReturnSelector = null;
  let txCallIndex = 0;
  let txHistoryPushed = false;
  let txHistoryClosing = false;
  // Inspector route state also participates in the init-time canonical URL write. Keep these
  // declarations above routeParams so a report without an open inspector serializes safely.
  let inspectorEl = null;
  let inspectorReturnFocus = null;
  let inspectorHistoryPushed = false;
  let inspectorHistoryClosing = false;
  const inspState = { step: 0, selected: null, hovered: null, raw: false, session: null };
  // Pushed destinations share the report's navigation motion in both directions. They are mounted
  // outside #app so the report beneath keeps its exact scroll and selection state; on dismissal,
  // animate that preserved page back into place without forcing a render.
  const animateReportReturn = () => {
    // CSS animations only restart when the class is removed for a rendered frame. Pushed views can
    // be opened and dismissed repeatedly without a report render in between, so explicitly reset
    // the class and force style resolution before applying the shared reverse transition again.
    root.className = '';
    void root.offsetWidth;
    root.className = 'page-enter-back';
  };
  // One keyboard boundary for every aria-modal report destination. Keeping this beside the shared
  // pushed-view state prevents the transcript and Inspector from drifting into different dialog
  // behavior as their controls evolve.
  const trapModalTab = (container, e) => {
    if (e.key !== 'Tab' || !container || typeof container.querySelectorAll !== 'function') return false;
    // Native media players are focus stops the reader tabs to like any control (the attachment
    // dialog's whole body is one), so the cycle has to include them or Tab skips straight past the
    // audio the dialog exists to play.
    const focusables = Array.from(container.querySelectorAll('button, [href], summary, audio[controls], video[controls], [tabindex]:not([tabindex="-1"])'))
      .filter((el: any) => !el.disabled && (el.offsetParent !== undefined ? el.offsetParent !== null || el === document.activeElement : true));
    if (!focusables.length) { e.preventDefault(); return true; }
    const first = focusables[0] as any; const last = focusables[focusables.length - 1] as any;
    if (e.shiftKey && (document.activeElement === first || document.activeElement === container)) { e.preventDefault(); last.focus(); }
    else if (!e.shiftKey && document.activeElement === last) { e.preventDefault(); first.focus(); }
    return true;
  };
  // Armed by a `?llm=N` route: the next LLM-tab render scrolls to the deep-linked table row and
  // opens its transcript lightbox (the tab's only detail surface).
  let pendingLlmOpen = false;
  let pendingLlmHistoryBacked = false;
  let pendingInspectorOpen = null;
  let pendingInspectorHistoryBacked = false;
  // `syncRoute` is for the reader-initiated dismissals (Escape, the close button): the lightbox is
  // what `?llm=N` encodes, so closing drops the param back to the tab route. Every other caller
  // (re-open, opening a session, popstate, teardown) is mid-navigation and owns the URL itself —
  // writing here would replaceState the state being navigated away from back over the new one.
  const closeTranscript = (syncRoute = false, animateReturn = false) => {
    if (!txEl) return;
    // A pointer/keyboard dismissal should consume the history entry created by openTranscript,
    // exactly like the browser's Back button. Deep-linked transcripts did not create an entry in
    // this document, so they still close in place and replace the `llm` parameter below.
    if (syncRoute && txHistoryClosing) return;
    if (syncRoute && txHistoryPushed && typeof history !== 'undefined' && typeof history.back === 'function') {
      txHistoryClosing = true;
      history.back();
      return;
    }
    txEl.remove(); txEl = null;
    txPanelEl = null;
    txBodyEl = null;
    txHistoryPushed = false;
    txHistoryClosing = false;
    if (animateReturn) animateReportReturn();
    const back = txReturnFocus; txReturnFocus = null;
    const backSelector = txReturnSelector; txReturnSelector = null;
    // Re-resolve the trigger by selector first: a gz report's transcript inflation completes with a
    // full render(), which replaces #app and detaches the node this dialog captured on open.
    const live = backSelector ? root.querySelector<HTMLElement>(backSelector) : null;
    const target = live || back;
    if (target && target.focus) target.focus();
    if (syncRoute) writeRoute(true);
  };
  // Anchor the open run's failure to its actionable row (traceFailureAnchorIndex owns the rule; the
  // trail matrix anchors every lane's failure with the same one).
  // A crash fails a run whose steps passed, so its failure belongs to the session: any failed row
  // in that trace is one that recovered, and must not stand in for the crash.
  const failureAnchorIndex = () => (D.meta && D.meta.failureCode === 'app_crashed' ? -1 : traceFailureAnchorIndex(D.trace));

  // Objective and terminal rows describe structure; the spatial selection belongs to a tool-call
  // row. Old links may still name an objective, so resolve those to the first actionable row inside
  // that objective instead of leaving the timeline without a roving tab stop.
  const selectableTimelineIndexFor = (stepId) => {
    const at = D.trace.findIndex((t) => t.i === stepId);
    if (at < 0) return -1;
    const visible = (t) => Boolean(t && !t.objective && !t.terminal && st.tlEventKinds.indexOf(stepCat(t)) >= 0);
    if (visible(D.trace[at])) return at;
    for (let i = at + 1; i < D.trace.length && !D.trace[i].objective; i++) {
      if (visible(D.trace[i])) return i;
    }
    // A filter can hide the currently selected row. Keep the roving tab stop and preview attached
    // to the nearest remaining tool row instead of leaving keyboard focus on detached markup.
    for (let distance = 1; distance < D.trace.length; distance++) {
      const after = at + distance;
      const before = at - distance;
      if (after < D.trace.length && visible(D.trace[after])) return after;
      if (before >= 0 && visible(D.trace[before])) return before;
    }
    return -1;
  };

  // The newest row a reader can actually be parked on. A growing run's trace usually ENDS on a
  // structural row — the objective header of a step that has started but not acted yet — and a
  // structural row holds no selection. Both the seed for a running session and the live seam's
  // follow ask this one question, so they can't answer it differently: when they did, the seed
  // resolved the tail to a real row while the follow compared against the raw one, the two never
  // matched, and a run streamed in with its selection stuck on the step it opened at.
  const newestSelectableStep = () => {
    if (!D || !D.trace || !D.trace.length) return null;
    const last = D.trace[D.trace.length - 1].i;
    const at = selectableTimelineIndexFor(last);
    return at >= 0 ? D.trace[at].i : last;
  };
  const normalizeTimelineSelection = () => {
    const selectable = selectableTimelineIndexFor(st.step);
    if (selectable < 0) return;
    if (D.trace[selectable].i !== st.step) st.kid = null; // the selection moved rows; the old row's child can't follow
    st.step = D.trace[selectable].i;
    revealTimelineStep(st.step);
  };

  // A route into a not-yet-hydrated session, parked until the chunk lands: the step/llm bounds
  // checks in applyDetailRoute need the real trace, so seedSessionDetail re-applies it.
  let pendingDetailRoute = null;
  let pendingDetailRouteFromHistory = false;
  // Seed the detail view of the (hydrated) session in D. Failed runs lead with the actionable
  // tool; passing runs start at the authored trail so any recovery summary remains the first
  // thing visible above it. Incidental failed polling rows (a passing run, or a passing step of a
  // failed run) are intentionally ignored.
  const seedSessionDetail = () => {
    ensureEventsInflated(D);
    ensureLogsInflated(D);
    ensureTranscriptsInflated(D);
    const runFailed = ['failed', 'error'].indexOf(String((D.meta && D.meta.status) || '').toLowerCase()) >= 0;
    const runInProgress = String((D.meta && D.meta.status) || '').toLowerCase() === 'running';
    const firstFail = runFailed ? failureAnchorIndex() : -1;
    st.step = firstFail >= 0 ? D.trace[firstFail].i : ((D.trace[0] && D.trace[0].i) || 0);
    const trailheadStart = D.trace.findIndex((t) => t.objective && t.trailhead);
    const trailStart = D.trace.findIndex((t) => t.objective && !t.trailhead && !t.setup);
    // How many ROWS the trailhead phase would render, which is what the threshold below is about:
    // how much of the screen setup takes. Deliberately not the step cards' dispatch count — a folded
    // row's dispatches stay collapsed inside it, so they cost no height. Per-call LLM rows are not
    // rows the reader counts as setup work either.
    const trailheadEnd = trailStart >= 0 ? trailStart : D.trace.length;
    const trailheadRows = trailheadStart >= 0
      ? D.trace.slice(trailheadStart + 1, trailheadEnd).filter((t) => !isLlmTurnRow(t)).length
      : 0;
    const failureIsInTrailhead = firstFail >= 0 && trailheadStart >= 0 && (trailStart < 0 || firstFail < trailStart);
    // Setup is supporting context. Keep small setup visible, but collapse high-volume setup so the
    // authored Trail remains the dominant content. A setup failure overrides that default.
    st.trailheadOpen = trailStart < 0 || failureIsInTrailhead || trailheadRows <= 12;
    if (firstFail < 0 && !st.trailheadOpen && trailStart >= 0) st.step = D.trace[trailStart].i;
    // The run's device setup ran before the trail and is not part of it: collapsed unless it failed,
    // and then the selection opens past it.
    const deviceSetupStart = D.trace.findIndex((t) => t.objective && t.setup);
    const deviceSetupEnd = deviceSetupStart >= 0 ? D.trace.findIndex((t, i) => i > deviceSetupStart && t.objective) : -1;
    st.deviceSetupOpen = deviceSetupStart >= 0 && firstFail >= deviceSetupStart && (deviceSetupEnd < 0 || firstFail < deviceSetupEnd);
    if (firstFail < 0 && deviceSetupStart >= 0 && !st.deviceSetupOpen) {
      const after = st.trailheadOpen && trailheadStart >= 0 ? trailheadStart : trailStart;
      if (after >= 0) st.step = D.trace[after].i;
    }
    // A clean teardown is a footnote under the verdict; a failed one is worth reading, so only a
    // failure opens the phase.
    const teardownStart = D.trace.findIndex((t) => t.objective && t.teardown);
    // The session's end-of-run rows follow the teardown but are the trail's (see buildReportTraceModel).
    st.teardownOpen = teardownStart >= 0 && D.trace.slice(teardownStart).some((t) => t.ok === false && !t.endOfRun);
    // A run still in progress has no conclusion to lead with, and its interesting end is the end:
    // open on the newest row so the first thing on screen is what the device is doing now. The
    // live seam below keeps following that tail on each update.
    if (firstFail < 0 && runInProgress) { const newest = newestSelectableStep(); if (newest != null) st.step = newest; }
    const selectable = selectableTimelineIndexFor(st.step);
    if (selectable >= 0) st.step = D.trace[selectable].i;
    // A finished run opens on its Theater unless the embedder picked another opening tab: the run
    // played back is the quickest read of what happened. A live run stays on the Timeline, which
    // follows its newest row.
    st.tab = openingTab();
    openingTabSettles = !viewerReady && !runInProgress;
    if (pendingDetailRoute) {
      const r = pendingDetailRoute;
      const fromHistory = pendingDetailRouteFromHistory;
      pendingDetailRoute = null;
      pendingDetailRouteFromHistory = false;
      applyDetailRoute(r, fromHistory);
    }
    // Last, so it opens the group holding whatever the route settled on rather than the seeded
    // step the route was about to replace.
    revealTimelineStep(st.step);
  };
  // Open a session's detail view.
  const openSession = (i) => {
    // st.lightboxZoom deliberately survives this reset: thumbnail size is a cross-run viewing
    // preference, unlike the per-session lightboxAll expansion.
    stopTimeline(); closeTranscript(); pendingDetailRoute = null; pendingDetailRouteFromHistory = false; st.session = i; D = SESSIONS[i]; st.view = 'detail'; st.tab = 'timeline'; st.step = 0; st.kid = null; st.llmSel = 0; st.tlStreams = []; st.tlStreamName = null; st.tlEventKinds = allTimelineEventKinds(); st.tlMenuOpen = false; st.tlEventMenuOpen = false; st.tlTracksOpen = false; st.tlTrackOpen = openTrackSet(); st.tlTrackSel = null; st.tlSeek = null; st.trailOpen = true; st.stepsOpen = {}; st.kidsOpen = {}; st.lightboxAll = false;
    st.strMode = 'string'; st.strSel = null; st.strScreen = 0; st.strHit = 0; st.strKinds = { ...DEFAULT_STRING_KINDS }; st.strVis = DEFAULT_STRING_VISIBILITY; st.strQ = '';
    // The trail tabs stage THIS run's trail, so anything aimed at the previous one's lanes has to
    // go with it: hidden lanes are keyed by session index, and the playhead points at a stage that
    // no longer exists.
    st.trailLanesOff = {}; st.trailRowsOpen = {}; st.trailTracksOpen = {}; st.trailStripZoom = null; st.trailT = -1; st.trailLane = null;
    st.tabAt = null;
    // Chunked documents hydrate on open: synchronous when the session's chunk has already
    // streamed in (the common case). Otherwise render()'s loading shell holds the view until the
    // chunk lands, then the seed + re-render below run.
    if (!hydrateSession(i)) {
      const session = D;
      awaitSessionChunk(i).then(() => {
        if (D !== session || st.view !== 'detail') return;
        seedSessionDetail();
        writeRoute(true);
        render();
        if (st.tab === 'timeline') centerTimelineSelection(true);
      });
      return;
    }
    seedSessionDetail();
  };
  // The header id of the group a row belongs to. Resolved through the trace model rather than by
  // scanning back for the nearest objective, because a self-heal retry is itself an objective row
  // that the model MERGES into the group it retried — its own id names no rendered header.
  const groupHeaderIdOf = (stepId) => {
    const row = traceRowById(stepId);
    const group = row ? traceModel().groupByRow.get(row) : null;
    return group && group.header ? group.header.i : null;
  };
  // Whether a step group renders expanded: an explicit toggle first, then the group holding the
  // selection (the preview pane must never point into a hidden body), then the caller's default.
  //
  // The selected group is DERIVED, never recorded. Recording it would make every automatic reveal
  // permanent, so following a live tail or watching a playback to the end would leave every step it
  // walked through expanded — rebuilding the wall this collapse exists to remove. It also keeps
  // `st.stepsOpen` to entries the reader actually asked for, which matters because a row's `i` is
  // positional and a live push can renumber it.
  const groupOpen = (headerId, byDefault) => (headerId in st.stepsOpen
    ? !!st.stepsOpen[headerId]
    : !!byDefault || headerId === groupHeaderIdOf(st.step));
  const revealTimelineStep = (stepId) => {
    const index = traceModel().indexById.get(stepId);
    if (index == null) return;
    const phase = rowPhase(D.trace, traceModel(), index);
    if (phase === 'teardown') st.teardownOpen = true;
    else if (phase === 'setup') st.deviceSetupOpen = true;
    else if (phase === 'trail') st.trailOpen = true;
    else if (phase === 'trailhead') st.trailheadOpen = true;
    // Navigating into a step the reader had collapsed re-opens it, so a selection is never stranded
    // behind a closed header. This only ever CLEARS a toggle — see groupOpen on why it never sets one.
    const headerId = groupHeaderIdOf(stepId);
    if (headerId != null && st.stepsOpen[headerId] === false) delete st.stepsOpen[headerId];
  };

  // ── Autoplay-capture contract (`?autoplay=1`) ───────────────────────────────────────────────
  // The two-signal handshake the CLI's `trailblaze report --video/--gif/--webp` exporters drive:
  // they load this report in headless Chromium with `?autoplay=1`, screen-record the tab, and stop
  // when `globalThis.__tbPlaybackEnded` turns true. So the report must play its timeline start to
  // finish with no user interaction and then say so, exactly once, after the last frame is on
  // screen. Deliberately NOT in routeKeys below: writeRoute only rewrites the keys it owns, so the
  // flag survives the route writes playback itself performs.
  const AUTOPLAY = (() => {
    if (typeof location === 'undefined') return false;
    const search = String(location.search || '').replace(/^\?/, '');
    // Lenient about the value like the legacy report was — `?autoplay` and `?autoplay=1` both fire.
    return !!search && search.split('&').some((pair) => pair === 'autoplay' || pair.indexOf('autoplay=') === 0);
  })();
  // `?autoplay=step` is the frame-stepped variant `--gif/--webp` drive: nothing plays on its own.
  // The document exposes `globalThis.__tbExport = { totalMs, eventMs, renderAt(ms) }` instead, and
  // the exporter asks for each frame's instant in turn, screenshotting once renderAt's promise settles.
  // A real-time recorder samples whatever the page happens to show, so a recording that seeks
  // slower than the shutter froze in the artifact; stepping waits for every frame to be decoded.
  const AUTOPLAY_STEPPED = AUTOPLAY && String(location.search || '').replace(/^\?/, '').split('&').includes('autoplay=step');
  let playbackEndSignaled = false;
  const signalPlaybackEnded = () => {
    if (playbackEndSignaled) return; // the recorder stops on the first true; a second is a no-op anyway
    playbackEndSignaled = true;
    const raise = () => { (globalThis as Record<string, unknown>).__tbPlaybackEnded = true; };
    // Raise it a full paint AFTER the caller's final render: the recorder polls the flag right
    // after a screenshot, so flipping it synchronously can hand it a frame the compositor drew
    // before the last step landed. Two rAF turns guarantee that frame is on screen first.
    if (typeof requestAnimationFrame === 'function') requestAnimationFrame(() => requestAnimationFrame(raise));
    else raise();
  };
  // Marks the document for capture framing (see the html[data-tb-autoplay] rules in the CSS):
  // pure-affordance chrome is hidden and transitions are stilled so no frame catches a half-played
  // one. Set at boot, before the first render, so the very first captured frame is already framed.
  if (AUTOPLAY && document.documentElement && document.documentElement.dataset) document.documentElement.dataset.tbAutoplay = '1';
  // Same idea for the embedded frame (see the html[data-tb-embedded] rules): the host's surface
  // shows through instead of the report painting its own page colour, so the frame reads as a panel
  // of the app rather than a window cut into it.
  if (EMBEDDED && document.documentElement && document.documentElement.dataset) document.documentElement.dataset.tbEmbedded = '1';

  // Report state lives in query parameters so copied URLs communicate their selected run, view,
  // and step. Only these owned keys are changed: signed-artifact parameters such as `jwt` survive
  // every navigation. Legacy hash routes remain readable and are canonicalized on initial load.
  // Shared with the viewer shell, which strips the same set (see run-report-route).
  const routeKeys = VIEWER_ROUTE_KEYS;
  const indexGrouping = [['status', 'Status'], ['owner', 'Owner'], ['none', 'No grouping']];
  const trailSortMetrics = [['name', 'Name'], ['steps', 'Trail steps'], ['cost', 'LLM cost']];
  const deviceSortMetrics = [['duration', 'Duration'], ['tools', 'Tool calls'], ['llm', 'LLM calls'], ['attempts', 'Attempts']];
  const indexGroup = () => st.runGroup || (st.runSort === 'original' ? 'status' : 'none');
  const indexSortAscending = () => st.runSort === 'name';
  const indexOutcomes = [['failed', 'Failed'], ['selfheal', 'Self-healed'], ['passed', 'Passed'], ['skipped', 'Skipped'], ['other', 'Other']];
  const indexTable = { device: '', outcome: '', sortDevice: '', reverse: false };
  const readRoute = () => {
    if (typeof location === 'undefined') return null;
    const query = new URLSearchParams(String(location.search || ''));
    const hasQueryRoute = routeKeys.some((key) => query.has(key));
    const p = hasQueryRoute ? query : new URLSearchParams(String(location.hash || '').replace(/^#/, ''));
    if (p.get('view') === 'trail') return { view: 'trail', trail: p.get('trail') || '', pick: p.get('pick') || '', mode: p.get('mode') || '', all: p.get('all') === '1', align: p.get('align') || '' };
    // Absent stays absent — substituting 0 and 1 here would make "the address named no pair" look
    // identical to "the address named runs 0 and 1", and the default-pair rule could never run.
    if (p.get('view') === 'compare') {
      // A side is a session INDEX in this document (`base`/`vs`, what every URL this viewer
      // writes), or a session ID under its own key (`basesession`/`vssession`). A link written by
      // ANOTHER document — the daemon's single-session page handing off to its all-runs report —
      // cannot know this document's indices, and they renumber as sessions arrive anyway.
      // Separate keys rather than one key told apart by shape: a session id may be all digits
      // (`SessionId` only requires alphanumerics), so shape cannot decide, and a rule that can be
      // wrong here silently opens two runs nobody asked for.
      const side = (key: string) => {
        const id = p.get(`${key}session`);
        if (id) return id;
        const raw = p.get(key);
        return raw != null && /^\d+$/.test(raw) ? Number(raw) : null;
      };
      return {
        view: 'compare', base: side('base'), vs: side('vs'), pick: p.get('pick') || '',
        tab: p.get('tab') || null, lane: p.get('lane') || null, stream: p.get('stream') || null,
        organize: p.get('organize') || null, eventstep: p.get('eventstep') || null,
        place: p.has('place') ? Number(p.get('place')) : null,
        all: p.get('all') === '1', eventq: p.get('eventq') || '', eventall: p.get('eventall') === '1',
      };
    }
    if (p.get('view') === 'runs' || p.has('runs')) {
      // `sort=grouped|owner` came from the original overloaded menu. Read those links as their
      // equivalent independent grouping + ordering pair, then let writeRoute canonicalize them.
      const legacySort = p.get('sort') || 'original';
      const group = p.get('group') || (legacySort === 'owner' ? 'owner' : '');
      const sort = legacySort === 'grouped' ? 'original' : legacySort === 'owner' ? 'name' : legacySort;
      return {
        view: 'index', group, sort, search: p.get('search') || '',
        device: p.get('index-device') || '', outcome: p.get('index-status') || '',
        sortDevice: p.get('index-sort-device') || '', reverse: p.get('index-reverse') === '1',
      };
    }
    if (!p.has('run') && !p.has('tab') && !p.has('step') && !p.has('stream')) return null;
    return {
      // No tab named: the run opens on its default tab (seedSessionDetail), not a fixed one.
      // A bare `stream=<name>` link opens the Timeline, where the streams are.
      view: 'detail', session: Number(p.get('run') || 0), tab: p.get('tab') || (p.has('stream') ? 'timeline' : ''),
      step: p.has('step') ? Number(p.get('step')) : null,
      kid: p.has('kid') ? Number(p.get('kid')) : null,
      at: p.has('at') ? Number(p.get('at')) : null,
      llm: p.has('llm') ? Number(p.get('llm')) : null,
      inspect: p.has('inspect') ? Number(p.get('inspect')) : null,
      stream: p.get('stream') || null,
      streams: p.get('streams'),
      types: p.get('types'),
      // The trail tabs' own settings. Named as the standalone trail page named them, so links
      // written before the projections became tabs keep their expansion.
      all: p.get('all') === '1', align: p.get('align') || '', layout: p.get('layout') || '',
    };
  };
  // Apply the detail-view parts of a parsed route (tab/step/llm/streams) to the open session.
  // Split out of applyRoute because a route into a not-yet-hydrated session parks here and
  // re-applies from seedSessionDetail once the chunk lands.
  let routedSeek: { at: number; step: number; kid: number | null } | null = null;
  // Every change to the stream selection goes through here, so it also drops a `stream=<name>` still
  // waiting on its events: that name no longer describes the selection.
  const setTimelineStreams = (next: number[]) => { st.tlStreams = next; st.tlStreamName = null; };
  const applyDetailRoute = (r, fromHistory = false) => {
    pendingInspectorOpen = null;
    pendingInspectorHistoryBacked = false;
    pendingLlmHistoryBacked = false;
    // `grid` was the Lightbox's old name. `steps` was the Grid, and `map` the trail tab before it;
    // the viewer wrote both into every URL while they were open, so shared links carry them and
    // land on the screenshots they showed.
    // Legacy 'events' routes land on the timeline, where inline event streams now live. The Network
    // tab's requests are on the Summary's network lane, or the Timeline where there's no Summary.
    const requestedTab = r.tab === 'grid' || r.tab === 'steps' || r.tab === 'map' ? 'lightbox' : r.tab === 'events' ? 'timeline'
      : r.tab === 'network' ? (summaryShown(D) ? 'summary' : 'timeline') : r.tab;
    const allowed = ['timeline', ...MOUNTED_TABS, ...TRAIL_TABS, 'lightbox', 'video', 'llm', 'config', 'recording', 'device', 'strings', 'info'].filter(tabShown);
    // A mounted tab opens exactly where its nav entry renders: a shared `?tab=theater` on a run
    // without objectives keeps the seeded default. `step` is a Timeline concept, so a hand-built
    // link carrying it with no tab lands there rather than on the run's opening tab.
    const mountedOk = requestedTab === 'theater' ? theaterShown(D) : requestedTab === 'summary' ? summaryShown(D) : true;
    if (allowed.indexOf(requestedTab) >= 0 && mountedOk) { st.tab = requestedTab; openingTabSettles = false; }
    else if (!requestedTab && r.step != null) { st.tab = 'timeline'; openingTabSettles = false; }
    // A mounted tab's position rides `at` like the Timeline's seek: ms from the run's first timestamp.
    if (MOUNTED_TABS.indexOf(st.tab) >= 0) {
      st.tabAt = r.at != null && Number.isFinite(r.at) ? r.at : null;
      tabSeek = st.tabAt != null;
    }
    // The lanes of a chunked report stream in behind the open run, so the stage is requested here
    // and the loading shell holds the tab until they land (render falls back to the timeline if
    // the trail turns out not to align).
    // `all` keeps the Lightbox's Show all, which old Grid links with `all=1` also meant.
    if (st.tab === 'lightbox') st.lightboxAll = !!r.all;
    if (TRAIL_TABS.indexOf(st.tab) >= 0) {
      st.trailAlign = r.align === 'step' ? 'step' : 'clock';
      ensureScopeChunks(detailTrailScope(), detailTrailToken());
    }
    if (r.types != null) st.tlEventKinds = r.types === 'none' ? [] : r.types.split(',').filter((kind) => TIMELINE_EVENT_KINDS.indexOf(kind) >= 0);
    if (r.step != null && Number.isFinite(r.step) && D.trace.some((t) => t.i === r.step)) {
      const selectable = selectableTimelineIndexFor(r.step);
      st.step = selectable >= 0 ? D.trace[selectable].i : r.step;
      revealTimelineStep(st.step);
      // A deep-linked child selection is honored only when the landed row actually has that child.
      const routed = D.trace.find((t) => t.i === st.step);
      st.kid = r.kid != null && Number.isFinite(r.kid) && routed && routed.children && r.kid >= 0 && r.kid < routed.children.length ? r.kid : null;
    }
    // `at` is a seek, in ms from the run's first timestamp. The route is applied at boot, before
    // the Timeline's axis exists, so it is parked here and resolved on its first read (tlSeekMs).
    st.tlSeek = null;
    routedSeek = r.at != null && Number.isFinite(r.at) ? { at: r.at, step: st.step, kid: st.kid } : null;
    // A deep-linked call (`?llm=N`) highlights its per-request table row AND opens that call's
    // transcript lightbox — the lightbox IS the detail surface, so the link lands the reader in
    // the transcript with the row waiting underneath when it closes.
    if (r.llm != null && Number.isFinite(r.llm) && r.llm >= 0 && r.llm < D.llm.length) {
      st.llmSel = r.llm;
      pendingLlmOpen = true;
      pendingLlmHistoryBacked = fromHistory;
    }
    if (r.inspect != null && Number.isFinite(r.inspect) && D.trace.some((t) => t.i === r.inspect)) {
      pendingInspectorOpen = r.inspect;
      pendingInspectorHistoryBacked = fromHistory;
    }
    // No upper-bound check here: stream counts may be unknown while a compressed events payload
    // is still inflating, so the consumer owns the clamp (streamEvents ignores unknown tlStreams
    // indices). An empty value is an explicit "no streams" selection, not stream 0.
    if (r.streams != null) setTimelineStreams(r.streams === '' ? [] : r.streams.split(',').map(Number).filter((i) => Number.isInteger(i) && i >= 0));
    // `stream=<name>` selects one stream by its exact name, or by the name a producer scopes
    // (`<producer>.<name>`). The names are known only once a compressed events payload inflates, so
    // the name stays in the route (tlStreamName) until it resolves to an index.
    else if (r.stream != null) {
      const session = D;
      const name: string = r.stream;
      const selectNamedStream = () => {
        const streams = sessionEvents(session) || [];
        // A payload entry may be null or carry no name; it simply matches nothing.
        const names = streams.map((stream) => String((stream && stream.name) || ''));
        const exact = names.indexOf(name);
        const index = exact >= 0 ? exact : names.findIndex((candidate) => candidate.endsWith(`.${name}`));
        setTimelineStreams(index >= 0 ? [index] : []);
      };
      if (eventsInflater.settled(session)) selectNamedStream();
      else {
        st.tlStreamName = name;
        ensureEventsInflated(session).then(() => {
          // Any other selection, route or session since then supersedes this one.
          if (D !== session || st.view !== 'detail' || st.tlStreamName !== name) return;
          selectNamedStream();
          writeRoute(true);
          render();
        });
      }
    }
    // An old Network link that lands on the Timeline opens with the session's network streams shown.
    else if (r.tab === 'network' && st.tab === 'timeline') {
      setTimelineStreams((sessionEvents(D) || []).flatMap((stream, i) => (stream && NETWORK_STREAM_NAME.test(stream.name) ? [i] : [])));
    }
  };
  // The built-in capture (`network`, `network.<device>`) and a plugin's (`<plugin>.network…`).
  const NETWORK_STREAM_NAME = /(?:^|\.)network(?:\.|$)/i;
  const applyRoute = (fromHistory = false) => {
    let r = readRoute();
    if (!r) return;
    // ── Legacy `?view=trail` links ────────────────────────────────────────────────────────────
    // The projections are tabs of a run's own report now, so a saved link is rewritten as the
    // route that reaches the same thing and falls through to the branch that handles it. A link
    // that staged a HAND-PICKED set of runs has no one run to land on, so it opens that set in
    // Compare — whose Screens and Replay tabs draw the very same grid and one-clock playback over
    // an arbitrary run set. A link that can't be resolved at all still lands somewhere useful: the
    // run index when there is one, the lone detail otherwise.
    if (r.view === 'trail') {
      stopTimeline();
      // Only `mode=replay` still names a projection. Anything else — the Grid's `steps`, and
      // 'time' and 'map' before it — opens a lone run's screenshots on the Lightbox.
      const replay = r.mode === 'replay';
      // Indices this document can't stage are dropped rather than failing the whole link — a
      // report regenerated with fewer runs still opens on the ones it kept — and the filter is
      // `stageable`, the same predicate the checkboxes use. Deduped and sorted to match what
      // picking the same set produces: `?pick=2,2` is one run.
      const pick = [...new Set(String(r.pick || '').split(',')
        .filter((n) => n.trim() !== '')
        .map((n) => Number(n))
        .filter((i) => Number.isInteger(i) && i >= 0 && i < SESSIONS.length && stageable(SESSIONS[i])))]
        .sort((a, b) => a - b);
      // A link with no `trail` predates per-trail scoping — read it as the document's own trail,
      // which is the only thing it could have meant.
      const scope = r.trail || documentTrailScope();
      const scoped = scope && trailViewAvailableFor(scope) ? trailRuns(scope).filter((i) => stageable(SESSIONS[i])) : [];
      const run = pick.length === 1 ? pick[0] : scoped[0];
      if (pick.length > 1) {
        r = {
          view: 'compare', base: null, vs: null, pick: pick.join(','),
          tab: replay ? 'replay' : 'screens', lane: null, stream: null,
          organize: null, eventstep: null, place: null, all: !!r.all, eventq: '', eventall: false,
        };
      } else if (run != null) {
        r = {
          view: 'detail', session: run, tab: replay ? 'replay' : 'lightbox', step: null, kid: null, at: null, llm: null, inspect: null,
          stream: null, streams: null, types: null, all: r.all, align: r.align, layout: '',
        };
      } else {
        if (MULTI) st.view = 'index';
        return;
      }
    }
    if (r.view === 'compare') {
      stopTimeline();
      // A compare link into a document that can't diff (one run, link-out stubs) lands on the run
      // index when there is one, the lone detail otherwise — same fallback rule as a trail link.
      if (compareViewAvailable()) {
        st.view = 'compare';
        // Both sides must name a diffable run: a link-out index, or one past the end, snaps to the
        // nearest comparable run rather than rendering a pane with no payload.
        const runs = comparableRuns();
        const picked = [...new Set(String(r.pick || '').split(',')
          .filter((n) => n.trim() !== '')
          .map((n) => Number(n))
          .filter((i) => Number.isInteger(i) && runs.indexOf(i) >= 0))]
          .sort((a, b) => a - b);
        // A link carrying a selection but no sides means those runs: the first two are the pair the
        // pixel/tool diffs open on. Falling back to the document's default pair instead would show
        // the reader two runs they didn't choose under a heading that says they did.
        const fallback = picked.length >= 2 ? [picked[0], picked[1]] : defaultComparePair();
        // A side named by session id resolves to the run carrying that id.
        const resolveSide = (value: number | string | null): number | null => {
          if (typeof value !== 'string') return value;
          const at = SESSIONS.findIndex((s) => s.meta && s.meta.sessionId === value);
          return at >= 0 ? at : null;
        };
        // A named run this document can't stage takes the fallback like any out-of-range index —
        // but that substitution is announced: the reader asked for a named run and would otherwise
        // be shown two unrelated runs as though they were the comparison they clicked for. Both
        // sides are collected, and "can't stage" covers a run that is absent AND one that is here
        // but undiffable (a link-out stub, a skipped run) — indistinguishable to the reader.
        const staged = (value: number | string | null) => {
          const at = resolveSide(value);
          return at != null && runs.indexOf(at) >= 0 ? at : null;
        };
        const baseRun = staged(r.base);
        const vsRun = staged(r.vs);
        // A Set because a link can name the SAME absent id on both sides; listing it twice
        // would read as two missing runs.
        const missingIds = [...new Set([
          typeof r.base === 'string' && baseRun == null ? r.base : null,
          typeof r.vs === 'string' && vsRun == null ? r.vs : null,
        ].filter((id): id is string => id != null))];
        st.cmpBase = baseRun ?? fallback[0];
        // A link that names only its baseline wants THAT run compared: against the same trail on
        // another device when there is one — the pair the run's own header would open — rather
        // than against whatever the document-wide default pair happens to be. A link whose OTHER
        // side named a run this document can't stage is the same request with a dead half.
        const partner = vsRun == null && baseRun != null ? sameTrailComparePartner(baseRun) : null;
        st.cmpVs = vsRun ?? partner ?? fallback[1];
        if (st.cmpVs === st.cmpBase) {
          // The SUBSTITUTED side yields, not always side B. A link that named one run and lost the
          // other keeps the run it named on the side it named it for, rather than having it shunted
          // across the diff because a fallback happened to land on the same run.
          const spare = runs.find((i) => i !== st.cmpBase);
          if (baseRun == null && vsRun != null) st.cmpBase = spare;
          else st.cmpVs = spare;
        }
        // Stamped with the pair it explains, so the notice cannot outlive that pair. This is the
        // backstop, not the whole mechanism: a reader who leaves compare and comes back lands on
        // the stamped pair again, so the handlers that establish a pair clear the notice outright
        // (see clearSubstitutionNotice). The stamp covers the handler nobody remembered to touch.
        // `wantedIds` is what the LINK named on each side, resolved or not — the widening link in
        // the notice rebuilds itself from it. Kept for the resolved side too: indices renumber in a
        // wider report, so naming only the missing run would leave the other side on a stranger.
        //
        // `widenable` separates the two things `staged` folds together. A run that is HERE but
        // undiffable reads to the reader exactly like an absent one, so both go in the notice —
        // but only an absent run is something a wider report can supply. The wider report carries
        // the same stub, so offering the retry for it spends a navigation to arrive at the same
        // sentence.
        st.cmpMissing = missingIds.length
          ? {
            missingIds,
            wantedIds: { base: typeof r.base === 'string' ? r.base : null, vs: typeof r.vs === 'string' ? r.vs : null },
            shownBase: st.cmpBase,
            shownVs: st.cmpVs,
            widenable: missingIds.some((id) => resolveSide(id) == null),
          }
          : null;
        st.trailPick = picked.length >= 2 ? picked : [st.cmpBase, st.cmpVs];
        st.pick = st.trailPick.slice();
        st.compareMode = true;
        st.trailLanesOff = {};
        st.trailStripZoom = null;
        // The old Diff/Compare method names collided with the workspace title. Preserve those URLs
        // while moving navigation to stable content categories shared by every comparison.
        const legacyTab = r.tab === 'diff' ? 'tools'
          : r.tab === 'compare' ? 'screens'
            : r.tab === 'screens' && r.mode === 'replay' ? 'replay'
              : r.tab;
        const legacyLane = r.lane === 'tools' ? 'tools' : r.lane === 'events' ? 'events' : r.lane === 'screens' ? 'screens' : null;
        const requestedTab = ['screens', 'replay', 'tools', 'events'].indexOf(legacyTab) >= 0
          ? legacyTab
          : legacyLane || 'screens';
        // Three or more runs remain equal peers. They can share the authored-step matrix, visual
        // grid/replay, and N-column event inventory; pair-only pixel/tool/ordered-event diffs stay
        // unavailable.
        const multiRun = st.trailPick.length > 2;
        st.cmpTab = multiRun
          ? (['screens', 'replay', 'events'].indexOf(requestedTab) >= 0 ? requestedTab : 'screens')
          : requestedTab;
        if (st.cmpTab === 'screens') st.trailAll = !!r.all;
        st.cmpStream = st.cmpTab === 'events' ? r.stream || null : null;
        st.cmpEventGroup = !multiRun && r.organize === 'step' ? 'step' : 'stream';
        st.cmpEventStep = !multiRun ? r.eventstep || null : null;
        st.cmpEventPlace = !multiRun && Number.isFinite(r.place) && r.place > 0 ? Math.floor(r.place - 1) : 0;
        st.cmpEventSearch = st.cmpTab === 'events' ? r.eventq || '' : '';
        st.cmpEventDiffOnly = st.cmpTab === 'events' ? !r.eventall : true;
        ensureScopeChunks(st.trailPick, pickToken(st.trailPick));
      } else {
        // A compare link that names a run THIS document holds opens that run. The run page's own
        // Compare hand-off names its session id, so a reader who follows it into a report that
        // turned out to have nothing to diff against still lands on the run they came from,
        // rather than on an index that may not even list it.
        const named = typeof r.base === 'string' ? r.base : typeof r.vs === 'string' ? r.vs : null;
        const at = named ? SESSIONS.findIndex((x) => x.meta && x.meta.sessionId === named) : -1;
        if (at >= 0) openSession(at);
        else if (MULTI) st.view = 'index';
      }
      return;
    }
    if (r.view === 'index' && MULTI) {
      stopTimeline(); st.view = 'index';
      st.runGroup = indexGrouping.some(([key]) => key === r.group) ? r.group : '';
      const column = r.sortDevice || (useMatrix ? '' : 'run');
      const deviceSort = deviceSortMetrics.some(([key]) => key === r.sort) && indexSortColumns.includes(column);
      st.runSort = deviceSort || trailSortMetrics.some(([key]) => key === r.sort) ? r.sort : 'original';
      indexTable.sortDevice = deviceSort ? column : '';
      st.runSearch = r.search || '';
      indexTable.device = r.device;
      indexTable.outcome = indexOutcomes.some(([key]) => key === r.outcome) ? r.outcome : '';
      indexTable.reverse = st.runSort !== 'original' && r.reverse;
      return;
    }
    const si = Number.isFinite(r.session) ? Math.max(0, Math.min(SESSIONS.length - 1, r.session)) : 0;
    openSession(si);
    if (unhydrated.has(si)) { pendingDetailRoute = r; pendingDetailRouteFromHistory = fromHistory; }
    else applyDetailRoute(r, fromHistory);
  };
  // The viewer's owned route state, serialized. The single source both the URL writer and the
  // Copy-link grafter consume — the grafter can't read the state back off location.search in a
  // sandboxed embed, where writeRoute's history write is refused (see below).
  const routeParams = () => {
    const params = new URLSearchParams();
    if (st.view === 'compare') {
      params.set('view', 'compare');
      const runs = comparisonRuns();
      if (runs.length > 2) {
        // The overview has no privileged pair. Its shareable state names the full run set and the
        // active equal-weight projection: visual grid/replay or N-column event inventory.
        params.set('pick', runs.join(','));
        if (st.cmpTab !== 'screens') params.set('tab', st.cmpTab);
        if (st.cmpTab === 'screens' && st.trailAll) params.set('all', '1');
        if (st.cmpTab === 'events') {
          if (st.cmpStream) params.set('stream', st.cmpStream);
          if (st.cmpEventSearch) params.set('eventq', st.cmpEventSearch);
          if (!st.cmpEventDiffOnly) params.set('eventall', '1');
        }
      } else {
        params.set('base', String(st.cmpBase));
        params.set('vs', String(st.cmpVs));
        if (st.cmpTab !== 'screens') params.set('tab', st.cmpTab);
        if (st.cmpTab === 'screens' && st.trailAll) params.set('all', '1');
        if (st.cmpStream) params.set('stream', st.cmpStream);
        if (st.cmpTab === 'events') {
          if (st.cmpEventGroup === 'step') params.set('organize', 'step');
          if (st.cmpEventGroup === 'step' && st.cmpEventStep) params.set('eventstep', st.cmpEventStep);
          if (st.cmpEventPlace > 0) params.set('place', String(st.cmpEventPlace + 1));
          if (st.cmpEventSearch) params.set('eventq', st.cmpEventSearch);
          if (!st.cmpEventDiffOnly) params.set('eventall', '1');
        }
      }
    } else if (st.view === 'index') {
      params.set('view', 'runs');
      if (st.runGroup) params.set('group', st.runGroup);
      if (st.runSort !== 'original') params.set('sort', st.runSort);
      if (st.runSearch) params.set('search', st.runSearch);
      if (indexTable.device) params.set('index-device', indexTable.device);
      if (indexTable.outcome) params.set('index-status', indexTable.outcome);
      if (indexTable.sortDevice) params.set('index-sort-device', indexTable.sortDevice);
      if (indexTable.reverse) params.set('index-reverse', '1');
    } else {
      params.set('run', String(st.session));
      params.set('tab', st.tab);
      if (st.tab === 'timeline' && Number.isFinite(st.step)) params.set('step', String(st.step));
      if (st.tab === 'timeline' && st.kid != null) params.set('kid', String(st.kid));
      if (st.tab === 'timeline') {
        // A seek is only ever set once the viewer is up; before that (the boot's own route write) a
        // routed one is still parked, unresolved, and goes back out as it came in.
        const seekMs = st.tlSeek ? tlSeekMs() : null;
        const seekT0 = seekMs != null ? traceT0() : null;
        const at = seekMs != null && seekT0 != null ? Math.round(seekMs - seekT0)
          : routedSeek && routedSeek.step === st.step && routedSeek.kid === st.kid ? routedSeek.at : null;
        if (at != null) params.set('at', String(at));
      }
      if (MOUNTED_TABS.indexOf(st.tab) >= 0 && st.tabAt != null) params.set('at', String(Math.round(st.tabAt)));
      // A named stream still waiting on its events stays in the URL by name; `streams` takes over once it resolves.
      if (st.tab === 'timeline' && st.tlStreamName) params.set('stream', st.tlStreamName);
      else if (st.tab === 'timeline' && st.tlStreams.length) params.set('streams', st.tlStreams.join(','));
      if (st.tab === 'timeline') { const selected = selectedOfferedEventKinds(); if (selected.length !== offeredTimelineEventKinds().length) params.set('types', selected.length ? selected.join(',') : 'none'); }
      // Replay's own setting. The tab already names the projection, so `mode` is gone.
      if (st.tab === 'replay' && st.trailAlign === 'step') params.set('align', 'step');
      if (st.tab === 'lightbox' && st.lightboxAll) params.set('all', '1');
      // Pushed destinations are route state: opening one creates a history entry, so browser Back
      // dismisses it without navigating away from the selected report. The same parameters make
      // copied links and browser Forward reopen the exact transcript or hierarchy capture.
      if (txEl || pendingLlmOpen) params.set('llm', String(txEl ? txCallIndex : st.llmSel));
      if (inspectorEl || pendingInspectorOpen != null) params.set('inspect', String(inspectorEl ? inspState.step : pendingInspectorOpen));
    }
    return params;
  };
  const writeRoute = (replace) => {
    if (typeof history === 'undefined' || typeof location === 'undefined') return false;
    const params = new URLSearchParams(String(location.search || ''));
    routeKeys.forEach((key) => params.delete(key));
    const route = routeParams();
    if (st.view === 'index') document.dispatchEvent?.(new CustomEvent('trailblaze:index-route', { detail: route.toString() }));
    route.forEach((value, key) => params.set(key, value));
    const search = params.toString();
    const legacyHash = /^#(?:runs(?:&|$)|run=|tab=|step=)/.test(String(location.hash || ''));
    const next = `${String(location.pathname || '')}${search ? `?${search}` : ''}${legacyHash ? '' : String(location.hash || '')}`;
    const current = `${String(location.pathname || '')}${String(location.search || '')}${String(location.hash || '')}`;
    if (current === next) return false;
    // Route persistence is a progressive enhancement: in an `about:srcdoc`/sandboxed embed (e.g.
    // Trail Runner's zip-report iframe) the History API refuses URL writes with a SecurityError —
    // the report must still render, just without deep-linkable tab/step state.
    try { history[replace ? 'replaceState' : 'pushState'](null, '', next); return !replace; } catch (_) { return false; /* embedded */ }
  };
  // A report served over HTTP(S) is shareable by URL — the route already encodes the view, sort,
  // run, and step state, so the browser's current address IS the deep link. file:// documents and
  // srcdoc embeds (Trail Runner's zip-report iframe) have no address worth sharing, so the
  // Copy-link affordances hide there — unless the generator baked in a canonical share URL
  // (`trailblaze report --share-url …`, e.g. CI pointing at the hosted artifact), which wins over
  // the browser address and keeps the affordance available from any viewing context.
  const SHARE_URL = safeHref(RAW.shareUrl) || '';
  // The multi-run report this document's runs also belong to — set by the daemon on a page it
  // serves scoped to one session. A single-run document has nothing in it to Compare against, so
  // its Compare is a link into that report, opening on this run by session id (an index would
  // point at a different run once more sessions land there).
  // Resolved against this document's own base and REQUIRED to stay on its origin: the daemon
  // writes it root-relative (`/report`), so it must resolve against wherever the reader reached
  // the daemon — a tunnel, another host — and a crafted bundle must not be able to turn the
  // header's Compare into a link off-site. In a standalone file:// report the base is file:,
  // correctly refused: there is no daemon behind such a file.
  const ALL_RUNS_URL = sameOriginHref(RAW.allRunsUrl) || '';
  const allRunsCompareHref = (session: number) => {
    const id = ((SESSIONS[session] || {}).meta || {}).sessionId;
    if (MULTI || !ALL_RUNS_URL || !id) return '';
    // Grafted with URL/searchParams rather than string concatenation: the sanitized value keeps
    // whatever query and fragment it arrived with, and appending `?…` to a URL that already has a
    // `#` buries the parameters inside the fragment where nothing reads them.
    try {
      const url = new URL(ALL_RUNS_URL);
      // This link owns the whole view it opens: a stray `vs=` on the configured URL would pin
      // side B to an arbitrary run of a report we know nothing about, and a stray `pick=` would
      // land the reader on an N-run overview instead of the comparison. So every key the viewer
      // reads is dropped; what the daemon put there for itself (`limit=all`) survives.
      routeKeys.forEach((key) => url.searchParams.delete(key));
      url.searchParams.set('view', 'compare');
      url.searchParams.set('basesession', String(id));
      return url.toString();
    } catch (e) { return ''; }
  };
  // The retry offered by compare's substitution notice: the same daemon report, grafted with the
  // pair the reader's link asked for. The daemon sets `allRunsUrl` on a capped all-runs page too,
  // and only when widening would really add runs, so its presence IS the answer to "can anything
  // here be widened" — a question this page's own address cannot answer, since a copy re-hosted on
  // an artifact server keeps every query parameter and grows no runs.
  //
  // Named by session id on both sides, because the address a reader is looking at by then has been
  // canonicalized to `base`/`vs` INDICES, and indices renumber in a wider report.
  const widerRunsCompareHref = (stamp: NonNullable<typeof st.cmpMissing>) => {
    if (!ALL_RUNS_URL || !stamp.widenable) return '';
    const sideId = (wanted: string | null, shown: number) => wanted || String(((SESSIONS[shown] || {}).meta || {}).sessionId || '');
    const base = sideId(stamp.wantedIds.base, stamp.shownBase);
    const vs = sideId(stamp.wantedIds.vs, stamp.shownVs);
    // Both sides or no link. Naming one and leaving the other to the widened report's own default
    // pair is the unannounced substitution this notice exists to announce — arriving, this time,
    // with nothing to announce it. (A side can go unnamed: `sessionId` is optional on run meta.)
    if (!base || !vs) return '';
    try {
      const url = new URL(ALL_RUNS_URL);
      routeKeys.forEach((key) => url.searchParams.delete(key));
      url.searchParams.set('view', 'compare');
      url.searchParams.set('basesession', base);
      // One id named twice would resolve on both sides of the wider report, leave nothing missing,
      // and pair that run with a stranger silently. Name the side once and let the wider report
      // choose its partner, the way it does for any link that names a baseline and no rival.
      if (vs !== base) url.searchParams.set('vssession', vs);
      return url.toString();
    } catch (e) { return ''; }
  };
  // Embedded, the address IS this frame's `report-live.html?...&chrome=none` URL: it opens, but it
  // is a header-less document rather than the run page the host would send someone to, and the
  // host owns sharing its own runs. A baked share URL still wins, from any context.
  const shareLinkAvailable = () => !!SHARE_URL || (!EMBEDDED && typeof location !== 'undefined' && /^https?:$/.test(String(location.protocol || '')));
  const reportLink = () => {
    if (SHARE_URL) {
      // Graft the current route state onto the canonical URL so the copied link deep-links to
      // the run/step being looked at. Serialized from viewer state, not read back off
      // location.search — a sandboxed embed never gets the URL write. Only our owned keys
      // move — a signed artifact URL's own parameters (e.g. jwt) survive untouched.
      try {
        const url = new URL(SHARE_URL);
        routeKeys.forEach((key) => url.searchParams.delete(key));
        routeParams().forEach((value, key) => url.searchParams.set(key, value));
        return url.toString();
      } catch (e) { return SHARE_URL; }
    }
    return String(location.href || `${location.pathname || ''}${location.search || ''}${location.hash || ''}`);
  };
  /**
   * Shows a message in the page for a few seconds, and announces it.
   *
   * For a click whose work finishes after the control is gone: one of the two Perfetto buttons
   * lives in an export menu that closes on click, so rewriting its label — the pattern the copy
   * buttons use — would put the message somewhere nobody can see. Fixed to the viewport rather
   * than to the control for the same reason.
   *
   * Replaces its predecessor instead of stacking, so a reader who clicks twice sees the current
   * message rather than a growing pile, and the announcement is not queued behind a stale one.
   */
  let pageNoticeTimer = 0;
  const showPageNotice = (text: string) => {
    document.getElementById('pagenotice')?.remove();
    if (pageNoticeTimer) clearTimeout(pageNoticeTimer);
    const note = document.createElement('div');
    note.id = 'pagenotice';
    note.className = 'pagenotice';
    note.setAttribute('role', 'status');
    note.setAttribute('aria-live', 'polite');
    note.textContent = text;
    document.body.appendChild(note);
    pageNoticeTimer = window.setTimeout(() => { note.remove(); pageNoticeTimer = 0; }, 6000);
  };

  const wireCopyLink = (el, after = null) => {
    if (!el) return;
    el.onclick = () => {
      writeRoute(true);
      const label = el.textContent;
      const done = (text) => {
        el.textContent = text;
        setTimeout(() => { el.textContent = label; if (after) after(); }, 1200);
      };
      // writeText resolves async and rejects on permission/insecure-context failures — only
      // claim "Copied" once it settles (Promise.resolve also covers non-promise test doubles).
      try {
        Promise.resolve(navigator.clipboard.writeText(reportLink())).then(() => done('Copied'), () => done('Copy failed'));
      } catch (e) { done('Copy failed'); }
    };
  };

  const catColor = { fail: 'var(--fail)', llm: 'var(--ai)', decision: 'var(--decision)', assert: 'var(--pass)', tool: 'var(--txt)' };
  const timelineEventKindMeta = {
    tool: { label: 'Tool / action', color: 'var(--txt)' },
    llm: { label: 'LLM / agent', color: 'var(--ai)' },
    decision: { label: 'Decision', color: 'var(--decision)' },
    assert: { label: 'Assertion', color: 'var(--amber)' },
    fail: { label: 'Error', color: 'var(--fail)' },
    crash: { label: 'App crash', color: 'var(--fail)' },
  };
  const TIMELINE_FILTER_ICON_SVG = '<svg class="streamselectoricon" viewBox="0 0 16 16" aria-hidden="true"><path d="M2.5 4h11M4.5 8h7M6.5 12h3" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round"/></svg>';
  const TIMELINE_CHECK_ICON_SVG = '<svg class="streamoptioncheck" viewBox="0 0 16 16" aria-hidden="true"><path d="m3 8.5 3 3 7-7" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"/></svg>';
  const STEP_DISCLOSURE_SVG = '<svg class="grpchev" viewBox="0 0 16 16" aria-hidden="true"><path d="m4 6 4 4 4-4" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"/></svg>';
  // The step outcome, stated twice on purpose: as the colour of its STEP token (scannable down a
  // long collapsed trail) and as a word in its status line (readable, and not colour-only).
  const stepStatusIcon = (glyph) => `<svg class="grpstatusicon" viewBox="0 0 16 16" aria-hidden="true"><circle cx="8" cy="8" r="7" fill="currentColor" opacity=".16"/><path d="${glyph}" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/></svg>`;
  const PHASE_WARNING_ICON_SVG = '<svg class="grpstatusicon" viewBox="0 0 16 16" aria-hidden="true"><path d="M8 2.2 14.4 13.4H1.6Z" fill="currentColor" opacity=".16" stroke="currentColor" stroke-width="1.3" stroke-linejoin="round"/><path d="M8 6.4v3M8 11.4v.1" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"/></svg>';
  const STEP_STATUS_ICON_SVG = {
    pass: stepStatusIcon('m4.8 8.3 2.2 2.2 4.2-4.6'),
    fail: stepStatusIcon('m5.6 5.6 4.8 4.8M10.4 5.6l-4.8 4.8'),
    selfheal: stepStatusIcon('M8 4.6v4.2l2.6 1.6'),
    skip: stepStatusIcon('M5.2 8h5.6'),
  };
  const llmStepIcon = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"><path d="M12 8V4H8"/><rect width="16" height="12" x="4" y="8" rx="2"/><path d="M2 14h2M20 14h2M15 13v2M9 13v2"/></svg>';
  const decisionStepIcon = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"><path d="m3 17 2 2 4-4"/><path d="m3 7 2 2 4-4"/><path d="M13 6h8"/><path d="M13 12h8"/><path d="M13 18h8"/></svg>';
  const toolStepIcon = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"><path d="M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.8-3.8a6 6 0 0 1-7.9 7.9l-6.9 6.9a2.1 2.1 0 0 1-3-3l6.9-6.9a6 6 0 0 1 7.9-7.9Z"/></svg>';
  const stepIcon = (t) => {
    const label = String(t.label || '').toLowerCase();
    const tool = String(t.tool || '').toLowerCase();
    const assertion = label.indexOf('assert') === 0 || label.indexOf('verify') === 0 || tool.indexOf('assert') >= 0;
    const tap = label.indexOf('tap') === 0 || label.indexOf('longpress') === 0 || label.indexOf('long press') === 0;
    const llm = t.llm != null || tool === 'agent step' || tool.indexOf('llm') === 0;
    // A device handover is the hinge a multi-device timeline turns on — worth its own glyph so the
    // eye can find where focus moved without reading every row label.
    const handover = label.indexOf('switchdevice') === 0 || label.indexOf('switch device') === 0;
    if (!t.ok) return { cls: 'failure', glyph: '×' };
    if (handover) return { cls: 'switch', glyph: '⇄' };
    if (t.decision) return { cls: 'decision', glyph: decisionStepIcon };
    if (llm) return { cls: 'llm', glyph: llmStepIcon };
    if (assertion) return { cls: 'verify', glyph: '✓' };
    if (tap) return { cls: 'tap', glyph: '◉' };
    return { cls: 'tool', glyph: toolStepIcon };
  };

  // Error producers do not share one wire shape: JVM failures usually arrive as
  // `qualified.Exception: message\n\tat ...`, JS failures use `TypeError: message`, and plugins
  // may serialize a structured error object. Normalize those forms for one digestible summary.
  const parseFailure = (raw) => {
    const text = String(raw || '').replace(/\r\n/g, '\n').trim();
    if (!text) return null;
    try {
      const value = JSON.parse(text);
      const source = value && typeof value.error === 'object' ? value.error : value;
      if (source && typeof source === 'object') {
        const type = source.type || source.name || source.errorType || source.class || 'Error';
        const message = source.message || source.errorMessage || source.reason || source.detail || text;
        const stack = source.stack || source.stackTrace || source.stacktrace || '';
        return { type: String(type), message: String(message), stack: String(stack).trim() };
      }
    } catch (_) { /* Plain-text exception; parsed below. */ }
    const lines = text.split('\n');
    const first = lines[0].trim();
    const typed = first.match(/^(?:Caused by:\s*)?([A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)*(?:Error|Exception|Failure|Throwable))(?::\s*(.*))?$/);
    const stackAt = lines.findIndex((line, i) => i > 0 && /^\s*(?:at\s|Caused by:|Suppressed:|\.\.\. \d+ more)/.test(line));
    const beforeStack = stackAt >= 0 ? lines.slice(0, stackAt) : lines;
    const stack = stackAt >= 0 ? lines.slice(stackAt).join('\n').trim() : '';
    const messageLines = typed ? [typed[2] || '', ...beforeStack.slice(1)] : beforeStack;
    return {
      type: typed ? typed[1] : 'Error',
      message: messageLines.join('\n').trim() || first,
      stack,
    };
  };

  // Failure messages often wrap a serialized driver command in prose. Pull every balanced,
  // parseable JSON object/array into its own readable code block while leaving non-JSON braces
  // and the surrounding explanation untouched.
  const failureMessageHtml = (raw) => {
    const text = String(raw || '');
    const parts: Array<{ kind: 'prose' | 'json'; value: string }> = [];
    let cursor = 0; let search = 0;
    while (search < text.length) {
      const objectAt = text.indexOf('{', search);
      const arrayAt = text.indexOf('[', search);
      const start = objectAt < 0 ? arrayAt : arrayAt < 0 ? objectAt : Math.min(objectAt, arrayAt);
      if (start < 0) break;
      const stack: string[] = [];
      let quoted = false; let escaped = false; let end = -1;
      for (let i = start; i < text.length; i++) {
        const ch = text[i];
        if (quoted) {
          if (escaped) escaped = false;
          else if (ch === '\\') escaped = true;
          else if (ch === '"') quoted = false;
          continue;
        }
        if (ch === '"') { quoted = true; continue; }
        if (ch === '{') stack.push('}');
        else if (ch === '[') stack.push(']');
        else if (ch === '}' || ch === ']') {
          if (stack.pop() !== ch) break;
          if (!stack.length) { end = i; break; }
        }
      }
      if (end < 0) { search = start + 1; continue; }
      const candidate = text.slice(start, end + 1);
      try {
        const formatted = JSON.stringify(JSON.parse(candidate), null, 2);
        if (start > cursor) parts.push({ kind: 'prose', value: text.slice(cursor, start) });
        parts.push({ kind: 'json', value: formatted });
        cursor = end + 1;
        search = cursor;
      } catch (_) { search = start + 1; }
    }
    if (!parts.length) return esc(text).replace(/\n/g, '<br>');
    if (cursor < text.length) parts.push({ kind: 'prose', value: text.slice(cursor) });
    return parts.map((part, index) => {
      if (part.kind === 'json') return `<pre class="failurejson mono">${esc(part.value)}</pre>`;
      const value = index > 0 && parts[index - 1].kind === 'json' ? part.value.replace(/^\s*\.\s*/, '') : part.value;
      return value.trim() ? `<div class="failureprose">${esc(value.trim()).replace(/\n/g, '<br>')}</div>` : '';
    }).join('');
  };

  // Reports currently carry the failure as serialized text, not a strongly typed cause field.
  // Prefer a real exception class when one exists; for the generic `Error` wrapper, derive the
  // final nested cause (for example "Element not found") without discarding the source message.
  // Logcat's `FATAL EXCEPTION: main` banner, quoted by a crash failure, names a thread, not a cause.
  const failureCauseName = (parsed) => {
    const typeName = parsed.type.split('.').pop() || parsed.type;
    if (!/^(?:Error|Exception|Failure|Throwable)$/i.test(typeName)) return typeName;
    const message = String(parsed.message || '');
    const matches = Array.from(message.matchAll(/\b(?:Error|Exception|Failure):\s*([^:\n.{}]+)/gi))
      .filter((match) => !(match[0].startsWith('EXCEPTION:') && /\bFATAL\s+$/.test(message.slice(0, match.index))));
    if (matches.length) return String(matches[matches.length - 1][1]).trim();
    const first = message.split('\n')[0].trim();
    return first.split(/:\s|\.\s/)[0].trim() || typeName;
  };

  const renderFailureSummary = (groups) => {
    const runFailed = ['failed', 'error'].indexOf(String((D.meta && D.meta.status) || '').toLowerCase()) >= 0;
    if (!runFailed && !(D.meta && D.meta.error)) return '';
    const anchorIdx = failureAnchorIndex();
    const failedStep = anchorIdx >= 0 ? D.trace[anchorIdx] : null;
    const failedTool = failedStep && !failedStep.objective ? failedStep : null;
    const failedGroup = failedStep && groups.find((g) => g.header === failedStep || g.items.indexOf(failedStep) >= 0);
    // The message must come from the failed step itself (the anchor, its objective's Complete
    // bookend, or a sibling row): a trace-wide scan could surface an earlier tolerated failure's
    // error (a recovered assertion poll carries err) for a failure that happened steps later.
    const groupRows = failedGroup ? [failedGroup.header].concat(failedGroup.items) : (failedStep ? [failedStep] : []);
    const errorStep = (failedStep && failedStep.err) ? failedStep : groupRows.find((t) => t && !t.ok && t.err);
    const parsed = parseFailure((errorStep && errorStep.err) || (D.meta && D.meta.error));
    if (!parsed) return '';
    const frames = parsed.stack ? parsed.stack.split('\n').filter((line) => /^\s*at\s/.test(line)).length : 0;
    const typeName = parsed.type.split('.').pop() || parsed.type;
    const causeName = failureCauseName(parsed);
    const causeTitle = causeName === typeName ? parsed.type : `Derived from error message · reported type: ${typeName}`;
    // A trailhead that failed while reusing the last trail's setup failed before any normal setup
    // ran; say so first, or the failure reads like an ordinary sign-in bug.
    const failedReuse = trailheadSetupDecisions(D).find((d) => d.kind === 'reuseFailed');
    const reuseContext = failedReuse ? `<span class="failurecontext">While reusing setup from ${esc(failedReuse.sessionId || 'the previous trail')}</span>` : '';
    const yamlLink = failedStep && tabShown('recording') && (D.recordingYaml || D.originalYaml) ? `<button type="button" class="yamllink" data-yaml-step="${esc(failedStep.i)}">View YAML</button>` : '';
    return `<section class="failurepanel" aria-labelledby="failure-title">
      <div class="failurehead"><span class="failureicon" aria-hidden="true">!</span><span class="failuretitle" id="failure-title">ERROR</span>${D.meta && D.meta.failureCode ? `<span class="failurecode">${esc(D.meta.failureCode)}</span>` : ''}${reuseContext}</div>
      ${failedTool ? `<div class="failuretool"><div class="k">Failed tool call</div><div class="failuretoolvalue"><span class="failuretoolname">${esc(failedTool.label)}</span>${failedTool.tool ? `<code class="failuretoolargs mono">${esc(failedTool.tool)}</code>` : ''}${yamlLink}</div></div>` : yamlLink}
      <div class="failurebody"><div class="failurefield"><div class="k">Cause</div><span class="failuretype" title="${esc(causeTitle)}">${esc(causeName)}</span></div><div class="failurefield"><div class="k">Message</div><div class="failuremessage">${failureMessageHtml(parsed.message)}</div></div></div>
      ${parsed.stack ? `<details class="failurestack" open><summary>Stack trace<span class="frames">${frames} frame${frames === 1 ? '' : 's'}</span></summary><pre class="mono">${esc(parsed.stack)}</pre></details>` : ''}
    </section>`;
  };

  const renderSelfHealSummary = (groups) => {
    const status = String((D.meta && D.meta.status) || '').toLowerCase();
    if (!(D.meta && D.meta.selfHeal) || (status !== 'passed' && status !== 'success')) return '';
    const healedGroup = groups.find((g) => g.header && g.header.selfHeal);
    if (!healedGroup) return `<section class="selfhealpanel" aria-labelledby="selfheal-title"><div class="selfhealhead"><span class="selfhealicon" aria-hidden="true">✓</span><span class="selfhealtitle" id="selfheal-title">SELF-HEALED</span></div></section>`;
    const healed = healedGroup.header;
    const parsed = parseFailure(healed.selfHealError);
    return `<section class="selfhealpanel" aria-labelledby="selfheal-title">
      <div class="selfhealhead"><span class="selfhealicon" aria-hidden="true">✓</span><span class="selfhealtitle" id="selfheal-title">SELF-HEALED</span></div>
      <div class="selfhealbody">
        <div class="selfhealfield"><div class="k">Failed recorded action</div><span class="selfhealtoolname">${esc(healed.selfHealTool || 'Recorded action')}</span></div>
        <div class="selfhealfield"><div class="k">Recovery</div><div class="selfhealmessage">Trailblaze used AI to recover this step.${parsed && parsed.message ? ` <span title="${esc(parsed.type)}">${esc(parsed.message)}</span>` : ''}</div>${tabShown('recording') && (D.recordingYaml || D.originalYaml) ? `<button type="button" class="yamllink" data-yaml-step="${esc(healed.i)}">View YAML</button>` : ''}</div>
      </div>
    </section>`;
  };

  const idxOf = (i) => Math.max(0, traceModel().indexById.get(i) ?? -1);
  // What a row IS, independent of where it sits: its capture time and label. Only the live seam
  // needs this, to recognize the reader's selected row again after a push renumbered the trace.
  // A row with no capture time has no identity to match on, so it yields null and is left alone.
  const traceRowKey = (t) => (t && t.ts ? String(t.ts) + ' ' + String(t.label || '') : null);
  const shotForStep = (i) => {
    const at = idxOf(i);
    // Resolve a row to its inlined screenshot — but only if the image is actually present in
    // D.shots. A screenshotFile whose inline failed (the Share path skips failed fetches;
    // run-report-cli skips files dataUri() can't read) must NOT short-circuit the fallbacks and
    // leave the pane empty.
    const shot = (r) => (r && r.screenshotFile) ? safeImageSrc(D.shots[r.screenshotFile]) || null : null;
    // 1. The row's own frame — the screen it acted on (action/tool rows carry their pre-action frame).
    let s = shot(D.trace[at]);
    if (s) return s;
    // 2. A folded row whose own span captured nothing borrows from the dispatches it absorbed: they
    // are the interactions it stands for, so their first frame beats a neighbouring row's screen.
    for (const c of (D.trace[at] && D.trace[at].children) || []) { s = shot(c); if (s) return s; }
    // 3. Screenshot-less rows (step/objective headers, agent-reasoning turns) show the NEXT frame —
    // the screen this step is about to act on. Bounded to THIS step: stop at the next objective
    // header so a frameless middle step never previews a future step's screen.
    for (let k = at + 1; k < D.trace.length && !D.trace[k].objective; k++) {
      s = shot(D.trace[k]);
      if (s) return s;
    }
    // 4. Nothing usable ahead in this step: fall back to the nearest earlier frame so the pane is
    // never empty.
    for (let k = at - 1; k >= 0; k--) {
      s = shot(D.trace[k]);
      if (s) return s;
    }
    return null;
  };

  // The child dispatch a (step, kid) selection previews — its own frame and tap/swipe mark. A row
  // selection (kid null) previews the row's own frame: a folded row stands for its FIRST dispatch,
  // and every dispatch it absorbed is its own timeline entry the transport and playback walk
  // through, so the row has no reason to jump ahead to the batch's last interaction.
  const childAt = (row, kid) => (kid != null && row && row.children) ? row.children[kid] || null : null;
  const selectedChild = (row) => childAt(row, st.kid);

  // The session's video, but only when it can be mapped onto the run clock (its capture-start
  // timestamp and at least one step timestamp exist). Otherwise the timeline keeps screenshots.
  const tlVideo = () => (D.video && D.video.startMs != null && traceT0() != null) ? D.video : null;
  // The same recording as a real, seekable video element source. Present, the timeline's preview
  // pane and its playback engine show every frame at the capture's own rate; absent (the clip chunk
  // still streaming in, or a host with no object URLs), both stay on per-step screenshots.
  // In a multi-device session the pane shows the recording of the device the selected step ran on:
  // execution is sequential and a step without a device of its own ran on the last one named, so
  // the device is the last `device` at or before the step (the same carry-forward the timeline's
  // lane strip uses). A hovered step is the pane's subject while it is previewed, so it is the
  // one whose device counts. Read from the raw attribution, not [detailDevices] — that hides a
  // one-name trace from the row dressing, but a session that switched to a companion before its
  // start device acted has only the companion's rows, and must still play the companion's clip.
  // `subject` defaults to the pane's; a surface showing another step's screen (a transcript's
  // call row) passes that step, so it plays the device that step ran on.
  const tlSubject = () => (timelinePreview ? timelinePreview.step : st.step);
  const tlDevice = (subject: number = tlSubject()): string | null => {
    let device: string | null = null;
    for (const t of D.trace) {
      if (t.device) device = t.device;
      if (t.i === subject) break;
    }
    return device;
  };
  // The instant a device that recorded more than once picks its recording by: the pane's own — a
  // folded dispatch's clock when one is selected or previewed on `subject`, else the step's.
  const tlSubjectClockMs = (subject: number) => {
    // A drag, or a seek left between entries, is the pane's instant — so it picks the recording too:
    // a device that recorded twice inside one step has the later file cover a later seek. Playback
    // drives its own clock and keeps the step's.
    if (!st.playing && subject === tlSubject()) {
      const seekAt = tlPaneSeekMs();
      if (seekAt != null) return seekAt;
    }
    const selection = timelinePreview || { step: st.step, kid: st.kid };
    return clockMsFor(subject, selection.step === subject ? selection.kid : null);
  };
  // `atMs` is an instant the caller is about to map onto the recording, when it has one: the
  // recording is the one covering THAT instant (a transcript's call can sit in an earlier
  // recording than the pane's seek). Without one, the pane's own instant decides.
  const tlClipIndex = (subject: number = tlSubject(), atMs: number | null = null) => {
    const device = tlDevice(subject);
    return sessionClipIndexFor(st.session, device, device == null || firstTracedDevice(D.trace) === device, atMs != null ? atMs : tlSubjectClockMs(subject));
  };
  const tlClipKey = (subject: number = tlSubject(), atMs: number | null = null) => sessionClipKey(st.session, Math.max(0, tlClipIndex(subject, atMs)));
  const tlClip = (subject: number = tlSubject(), atMs: number | null = null) => {
    if (!tlVideo()) return null;
    const k = tlClipIndex(subject, atMs);
    return k >= 0 ? sessionClipAt(st.session, k) : null;
  };
  // Media duration is only readable once the browser has parsed the container — and mapping a run
  // instant onto the clip needs it (videoClipTimeAt scales by duration/window). So it is read from
  // a DETACHED element the moment a surface first asks, rather than from the on-screen one: the
  // pane only renders a <video> once it knows the clip covers the current step, and waiting for
  // the on-screen element to report a duration it can't have yet would deadlock that into never
  // rendering. Priming costs a container header, not the video: `preload="metadata"`.
  const clipDurations: Record<string, number> = {};
  const clipPrimed: Record<string, boolean> = {};
  const knownClipDuration = (key: string) => {
    const d = clipDurations[key];
    return d != null && d > 0 ? d : null;
  };
  const tlClipDuration = (subject: number = tlSubject(), atMs: number | null = null) => {
    const key = tlClipKey(subject, atMs);
    const known = knownClipDuration(key);
    if (known != null) return known;
    primeClipDuration(key, subject, atMs);
    // Re-read rather than returning null outright: a host that already holds the container can
    // answer inside the src assignment, and the surface that asked is about to paint with it.
    return knownClipDuration(key);
  };
  let primingClip = false;
  const primeClipDuration = (key: string, subject: number = tlSubject(), atMs: number | null = null) => {
    if (clipPrimed[key]) return;
    const clip = tlClip(subject, atMs);
    if (!clip || typeof document === 'undefined') return;
    clipPrimed[key] = true;
    const probe = document.createElement('video');
    watchClipElement(probe);
    probe.preload = 'metadata';
    probe.muted = true;
    const done = () => {
      probe.onloadedmetadata = null;
      probe.onerror = null;
      if (!(Number.isFinite(probe.duration) && probe.duration > 0)) return;
      clipDurations[key] = probe.duration;
      // Only repaint the run that asked: a duration arriving after the reader moved on must not
      // yank the view back. And not from inside the priming call itself — that caller is mid-paint
      // and reads the duration on its way out (tlClipDuration), so a repaint here would nest.
      if (!primingClip && tlClipKey() === key) repaintForClip();
    };
    probe.onloadedmetadata = done;
    probe.onerror = () => {
      probe.onloadedmetadata = null; probe.onerror = null;
      // A container the browser can't even read the duration of won't play in the Video tab
      // either; say so once here so that tab renders its fallback instead of a stuck player.
      clipUnplayable[key] = true;
    };
    primingClip = true;
    try { probe.src = clip.url; } finally { primingClip = false; }
  };
  // Where a run-clock instant falls in the recording, in seconds — null when the clip doesn't
  // cover it or its duration isn't known yet. Scaled rather than offset: the recorder's window and
  // the file's duration differ by a beat, and subtracting drifts by that whole difference over a
  // long run (see videoClipTimeAt).
  const tlClipTimeAt = (clockMs: number | null, subject: number = tlSubject()): number | null => {
    const clip = tlClip(subject, clockMs);
    return clip && clockMs != null ? videoClipTimeAt(clip, clockMs, 0, tlClipDuration(subject, clockMs)) : null;
  };
  // Seek the pane's clip element to a position the view already resolved. Paused and exact: this
  // surface is a still of one step, not playback (the playback engine below drives the element
  // itself and corrects drift instead of seeking every frame).
  const seekClipTo = (vid: HTMLVideoElement | null, at: number | null) => {
    if (!vid || at == null) return;
    if (!vid.paused) vid.pause();
    if (Math.abs(vid.currentTime - at) > 0.01) vid.currentTime = at;
  };
  // How far the playing recording may fall off the playback clock before it is seeked back. Same
  // value Trail Replay's syncMedia uses: below a quarter second a correction is less accurate than
  // letting the decoder run, and each seek costs the decode pipeline.
  const CLIP_DRIFT_TOLERANCE_SEC = 0.25;
  // Resolution of the Video tab's scrubber over the recording: the range input runs 0..this and is
  // mapped onto the clip's duration, so a 10-minute run still scrubs in sub-second steps.
  const VCLIP_SEEK_STEPS = 1000;
  // Wall-clock ms a step represents on the run clock: its own timestamp, else the nearest earlier
  // (then next) timed row — mirroring shotForStep's never-empty fallback. Non-null whenever
  // tlVideo() is non-null (its traceT0 gate guarantees a timed row exists).
  const stepClockMs = (i) => {
    const at = idxOf(i);
    for (let k = at; k >= 0; k--) { if (D.trace[k].ts != null) return D.trace[k].ts; }
    for (let k = at + 1; k < D.trace.length; k++) { if (D.trace[k].ts != null) return D.trace[k].ts; }
    return null;
  };
  // Playback timing (videoEndMs, the schedules) lives at module level with the other
  // playback-timing helpers — see run-report-playback.ts.

  // The report-time action overlay on a step's screenshot: a tap/long-press dot, a swipe arrow, an
  // assertion ok-dot, or a failed-assertion red border. Positioned by device-pixel ratio over an
  // <img> that's width:100% and preserves the screenshot's aspect, so percentages map directly.
  const markHtml = (t) => {
    const mk = t.mark;
    if (!mk) return '';
    if (mk.kind === 'swipe') {
      return `<svg class="swipe" viewBox="0 0 ${esc(mk.dw)} ${esc(mk.dh)}" preserveAspectRatio="none">
        <defs><marker id="ah${esc(t.i)}" markerWidth="5" markerHeight="5" refX="2.5" refY="2.5" orient="auto"><path d="M0,0 L5,2.5 L0,5 Z" fill="#5e9bff"/></marker></defs>
        <line x1="${esc(mk.x1)}" y1="${esc(mk.y1)}" x2="${esc(mk.x2)}" y2="${esc(mk.y2)}" stroke="#5e9bff" stroke-width="6" marker-end="url(#ah${esc(t.i)})" /></svg>`;
    }
    // A failed assertion gets the red full-screen border (matches the old report's
    // ScreenshotAnnotation), keyed off the action's own `succeeded` flag.
    if (mk.kind === 'assert' && mk.ok === false) return `<div class="markborder"></div>`;
    const left = (mk.x / mk.dw) * 100;
    const top = (mk.y / mk.dh) * 100;
    const cls = mk.kind === 'assert' ? 'assertok' : 'tap';
    return `<div class="mark ${cls}" style="left:${esc(left)}%;top:${esc(top)}%"></div>`;
  };

  const timelinePaneSubject = () => {
    const selection = timelinePreview || { step: st.step, kid: st.kid };
    const row = traceRowById(selection.step) || D.trace[0] || null;
    const kid = row ? selection.kid : null;
    return {
      row,
      kid,
      child: childAt(row, kid),
      pos: row ? entryIndexFor(row.i, kid) : 0,
      previewing: timelinePreview != null,
    };
  };
  const timelinePaneView = (allowVideo = true) => {
    const subject = timelinePaneSubject();
    const cur = subject.row;
    if (!cur) return {
      cur,
      kid: null,
      shot: null,
      clipAt: null,
      pane: '<div class="noshot">No screenshot captured before this step.</div>',
      paneLabel: '',
      paneMark: '',
      capture: null,
      captureShot: null,
      captureMark: null,
      pos: 0,
      inspectable: false,
      mode: 'none',
    };
    const paneCapture = subject.child;
    const captureShot = paneCapture && paneCapture.screenshotFile ? safeImageSrc(D.shots[paneCapture.screenshotFile]) || null : null;
    const shot = captureShot || shotForStep(cur.i);
    const paneLabel = paneCapture ? `${cur.label} · ${paneCapture.label}` : cur.label;
    const captureMark = paneCapture
      ? (paneCapture.mark ? markHtml({ i: `${cur.i}k${subject.kid}`, mark: paneCapture.mark }) : '')
      : null;
    const paneMark = captureShot ? captureMark : (cur.screenshotFile ? markHtml(cur) : '');
    const inspectable = stepInspectable(cur);
    const v = allowVideo ? tlVideo() : null;
    // A drag on the scrubber, or a seek it left between entries, is an instant of its own: the
    // recording shows THAT moment, while the selection (and the screenshot fallback) stays on the
    // entry that was on screen then.
    const seekAt = tlPaneSeekMs();
    const clockAtStep = v ? (seekAt != null ? seekAt : clockMsFor(cur.i, subject.kid)) : null;
    const clipAt = clockAtStep != null ? tlClipTimeAt(clockAtStep) : null;
    const clipUrl = clipAt != null ? (tlClip(undefined, clockAtStep) || {}).url : null;
    // The recording shows wherever the step maps onto it, and the screenshot is the fallback for
    // everything it can't place: a session with no recording, a clip whose duration the browser
    // hasn't read yet, a step outside the recorder's window, or a run the clip can't be put on the
    // clock of. A folded dispatch's own capture is no exception — the clip is seeked to the
    // dispatch's instant and its mark drawn over that frame. Inspect UI is not a reason to hold the still — the inspector opens over the
    // hierarchy's own screenshot regardless of what the pane shows, and a reader who sees a still on
    // every hierarchy-bearing step reads the run as having no recording at all.
    const mode = clipUrl ? 'clip' : shot ? 'shot' : 'none';
    const pane = mode === 'shot'
      ? `<div class="shotwrap"><img class="shot" id="shot" role="button" tabindex="0" alt="${esc(paneLabel)} at step ${subject.pos + 1}" />${paneMark}</div>`
      : mode === 'clip'
      ? `<div class="shotwrap"><video class="tlvframe tlvclip" id="tlvclip" muted playsinline preload="auto" disablepictureinpicture tabindex="-1" aria-label="Screen recording at ${esc(paneLabel)}, step ${subject.pos + 1}" src="${esc(clipUrl)}"></video><div class="markframe">${captureMark ?? markHtml(cur)}</div></div>`
      : `<div class="noshot">No screenshot captured before this step.</div>`;
    return {
      cur,
      kid: subject.kid,
      shot,
      clipAt: mode === 'clip' ? clipAt : null,
      clipUrl: mode === 'clip' ? clipUrl : null,
      pane,
      paneLabel,
      paneMark: mode === 'clip' ? (captureMark ?? markHtml(cur)) : paneMark,
      capture: paneCapture,
      captureShot,
      captureMark,
      pos: subject.pos,
      inspectable,
      mode,
    };
  };

  // Group flat trace under objective rows -> { header, num, items }. The trailhead (step 0) keeps
  // num 0 so the trail steps still read STEP 1..N.
  // A failed recorded objective followed by the same objective is the recovery retry emitted by
  // self-healing, not another authored step. Keep both attempts in one card and remember where the
  // retry begins so the UI can label the transition without inventing another step number.
  const groupTrace = () => traceModel().groups;

  // The timeline's addressable units — every trace row, each followed by the extra tool dispatches
  // a traceId fold absorbed into it that captured their own frame (see ReportTimelineEntry). The
  // scrub rail, its tick marks, the transport buttons, keyboard navigation and playback all index
  // into THIS list, so a step that tapped four targets replays as four frames rather than one.
  const timelineEntries = () => traceModel().entries;
  const entryIndexOfRow = (i) => Math.max(0, traceModel().entryIndexById.get(i) ?? -1);
  // Entry index of the current (step, kid) selection. A row's dispatches sit immediately after its
  // own entry, so the scan is bounded by that row's dispatch count. Every dispatch in a fold is
  // clickable but only the ones that captured a frame are entries, so a selection can land between
  // two of them: resolve that to the nearest entry BEFORE it, never the row's own. Falling back to
  // the row would put the rail behind the reader's selection and make Next walk backwards, onto a
  // dispatch they already passed.
  const entryIndexFor = (stepId, kid) => {
    const entries = timelineEntries();
    const at = entryIndexOfRow(stepId);
    let preceding = at;
    for (let k = at; k < entries.length && entries[k].row.i === stepId; k++) {
      if (entries[k].kid === kid) return k;
      if (kid != null && entries[k].kid != null && entries[k].kid < kid) preceding = k;
    }
    return preceding;
  };
  const selectedEntryIndex = () => entryIndexFor(st.step, st.kid);
  // The run-clock instant the current selection describes, which is what the video frame under it
  // must show. A selected dispatch has an instant of its own - its entry carries one even when the
  // log had none - and a fold can span seconds, so falling back to the row's clock here would draw
  // that dispatch's mark over a screen from a different interaction. A row's instant is when its
  // screenshot was TAKEN (ReportTimelineEntry.capturedTs), not when its tool started: on a busy
  // device the capture can land seconds after the start, and a recording seeked to the start shows
  // the screen from before the step's action, under a mark and assertion about the screen after it.
  // Playback is the exception: its schedule runs on each entry's start, and the recording it plays
  // has to be picked on that same clock, or a device that recorded twice could have the pane on one
  // file while playback maps its clock onto the other.
  const clockMsFor = (stepId, kid) => {
    const entry = timelineEntries()[entryIndexFor(stepId, kid)];
    const entryAt = entry && entry.row.i === stepId && entry.kid === kid ? (st.playing ? entry.ts : entry.capturedTs) : null;
    if (entryAt != null) return entryAt;
    const child = childAt(traceRowById(stepId), kid);
    return (child && child.ts != null) ? child.ts : stepClockMs(stepId);
  };
  const selectedClockMs = () => clockMsFor(st.step, st.kid);

  // First wall-clock timestamp in the trace — the run-clock zero every row's elapsed offset is
  // measured from (parity with the legacy report's elapsed-from-session-start gutter).
  const traceT0 = () => traceModel().traceT0;
  const fmtDur = (ms) => !ms ? '' : ms < 1000 ? `${ms}ms` : `${(ms / 1000).toFixed(1)}s`;
  const fmtClock = (ms) => `${Math.floor((ms || 0) / 60000)}:${String(Math.floor(((ms || 0) % 60000) / 1000)).padStart(2, '0')}`;

  // Time-compressed scrub rail: real gaps are preserved but
  // clamped so a fast burst stays clickable and a long idle period does not consume the rail. The
  // whole axis derives from the shared steps-mode playback schedule (compressed positions AND the
  // haveTs/lo/hi timestamp coverage) so the rail, its tick marks, and the steps-mode playback
  // clock can never drift apart. Callers that already built the steps schedule pass it in.
  const timelineAxis = (schedule = buildPlaybackSchedule(timelineEntries(), null)) => {
    const entries = timelineEntries();
    const haveTs = schedule.haveTs; const lo = schedule.lo; const hi = schedule.hi;
    const pos = schedule.offsets;
    const real = [];
    entries.forEach((t, i) => {
      const raw = haveTs && t.ts != null ? t.ts - lo : (i > 0 ? real[i - 1] : 0);
      real.push(i > 0 ? Math.max(real[i - 1], raw) : Math.max(0, raw));
    });
    const span = Math.max(1, pos.length ? pos[pos.length - 1] : 0);
    const stepFrac = pos.map((p) => p / span);
    const tsFrac = (ms) => {
      if (ms == null || !haveTs || !entries.length) return null;
      const r = ms - lo;
      if (r <= real[0]) return stepFrac[0];
      for (let i = 1; i < entries.length; i++) {
        if (r <= real[i]) {
          const d = real[i] - real[i - 1] || 1;
          return Math.min(1, Math.max(0, stepFrac[i - 1] + ((r - real[i - 1]) / d) * (stepFrac[i] - stepFrac[i - 1])));
        }
      }
      return 1;
    };
    // The instant at a rail position — tsFrac run backwards — for a seek that lands between entries.
    const fracTs = (f: number): number | null => {
      if (!haveTs || !entries.length) return null;
      const offset = fractionToOffset(real, stepFrac, f);
      return offset == null ? null : lo + offset;
    };
    // Elapsed time at a rail position, on the same clock as totalMs: wall time when the entries
    // carry timestamps, the steps schedule otherwise.
    const fracMs = (f: number): number => {
      const at = fracTs(f);
      return at == null ? Math.max(0, Math.min(1, f)) * span : at - lo;
    };
    // Without two distinct timestamps there is no clock to place an instant on: no seek between
    // entries, and no tracks.
    return { stepFrac, tsFrac, fracTs, fracMs, hasClock: haveTs, totalMs: haveTs ? Math.max(1, hi - lo) : span };
  };

  // Match Trail Runner's high-volume stream behavior: streams are opt-in on the timeline (a crash
  // stream's rows also show through the App crash event kind; see isCrashStream). The
  // selected indices live in the URL so a filtered timeline can be shared exactly as viewed.
  // Extension ids are reverse-domain transport identifiers, not useful scanning labels.
  // Keep the full id in data/title attributes while presenting the extension-owned suffix.
  const streamDisplayName = (name) => {
    const raw = String(name || 'stream');
    const markers = ['.plugin.', '.extension.', '.trailblaze.'];
    let splitAt = -1; let markerLength = 0;
    markers.forEach((marker) => {
      const at = raw.lastIndexOf(marker);
      if (at > splitAt) { splitAt = at; markerLength = marker.length; }
    });
    return splitAt >= 0 && splitAt + markerLength < raw.length ? raw.slice(splitAt + markerLength) : raw;
  };
  const streamEvents = () => (sessionEvents(D) || []).flatMap((stream, streamIndex): Array<{ t: number | null; d?: string; row?: FormattedRow; stream: string; streamIndex: number; key: string }> => {
    if (st.tlStreams.indexOf(streamIndex) < 0 && !(isCrashStream(stream) && st.tlEventKinds.indexOf('crash') >= 0)) return [];
    // A formatted stream contributes its formatter-produced rows to the timeline; a generic one
    // contributes its raw events. Both carry the same clock + stream identity downstream.
    if (stream.rows && stream.rows.length) {
      return stream.rows.map((row, n) => ({ t: row.t, row, stream: stream.name, streamIndex, key: `${stream.name}-${n}` }));
    }
    return (stream.events || []).map((e, n) => ({ ...e, stream: stream.name, streamIndex, key: `${stream.name}-${n}` }));
  }).sort((a, b) => (a.t || 0) - (b.t || 0));

  // ── Event tracks under the scrubber ──────────────────────────────────────────────────────────
  // Every stream with timed events, one track each — independent of the Streams menu, which picks
  // what the event LIST interleaves. The list only counts; a track's marks are built when it is
  // opened, because a raw stream's labels parse every payload. Both are memoized on the stream and
  // its size (a live run appends in place), since the scrubber renders on every selection change.
  const streamSize = (stream) => (stream.rows && stream.rows.length) || (stream.events || []).length;
  const timelineTracksMemo = new WeakMap<object, { sizes: number[]; tracks: TimelineTrack[] }>();
  const timelineTrackModel = (): TimelineTrack[] => {
    const streams = sessionEvents(D) || [];
    const sizes = streams.map(streamSize);
    const prior = timelineTracksMemo.get(streams);
    if (prior && prior.sizes.length === sizes.length && prior.sizes.every((n, i) => n === sizes[i])) return prior.tracks;
    const tracks = timelineTracks(streams);
    timelineTracksMemo.set(streams, { sizes, tracks });
    return tracks;
  };
  const trackMarksMemo = new WeakMap<object, { size: number; marks: TrackMark[] }>();
  const timelineTrackMarks = (track: TimelineTrack): TrackMark[] => {
    const stream = (sessionEvents(D) || [])[track.streamIndex];
    if (!stream) return [];
    const size = streamSize(stream);
    const prior = trackMarksMemo.get(stream);
    if (prior && prior.size === size) return prior.marks;
    const marks = trackMarks(stream, (event, name) => normalizeEventPayload({ ...event, stream: name }).semanticLabel || 'Event');
    trackMarksMemo.set(stream, { size, marks });
    return marks;
  };
  // The event behind a track mark, as the Timeline's event list would hold it: a formatted row, or
  // a raw event. Keys are `<stream>-<n>`, the list's own.
  const timelineTrackEvent = (key: string | null): { stream: string; streamIndex: number; row: FormattedRow | null; event: { t: number | null; d?: string; stream: string; streamIndex: number; key: string } } | null => {
    if (key == null) return null;
    const streams = sessionEvents(D) || [];
    for (let streamIndex = 0; streamIndex < streams.length; streamIndex++) {
      const stream = streams[streamIndex];
      const prefix = `${stream.name}-`;
      if (!key.startsWith(prefix)) continue;
      const n = Number(key.slice(prefix.length));
      if (!Number.isInteger(n) || n < 0) continue;
      if (stream.rows && stream.rows.length) {
        const row = stream.rows[n];
        if (row) return { stream: stream.name, streamIndex, row, event: { t: row.t, stream: stream.name, streamIndex, key } };
      } else {
        const event = (stream.events || [])[n];
        if (event) return { stream: stream.name, streamIndex, row: null, event: { ...event, stream: stream.name, streamIndex, key } };
      }
    }
    return null;
  };
  // A seek between entries holds only while the selection it resolved to is still the selection:
  // moving anywhere else (←/→, Previous/Next, playback) leaves it behind without clearing it. A
  // click on an entry (its list row, or a step via gotoEntry) clears it outright, because a click
  // on the entry the seek already sits in means "this entry", not "this instant". It is dropped the first time it is read off its entry —
  // every selection change repaints the pane, which reads it — so coming back to that entry later
  // lands on the entry, not on an instant the reader has since moved away from.
  const tlSeekMs = (): number | null => {
    // A routed seek is honored only where it lands inside the routed entry — the entry on screen at
    // that instant — so a stale or hand-edited `at` can't put the head where the selection isn't.
    if (routedSeek) {
      const routed = routedSeek;
      routedSeek = null;
      const t0 = traceT0();
      const axis = timelineAxis();
      const entries = timelineEntries();
      const ms = t0 != null ? t0 + routed.at : null;
      const f = ms != null ? axis.tsFrac(ms) : null;
      const entry = f != null ? entries[entryAtOrBefore(axis.stepFrac, (i) => isSelectableTimelineEntry(entries[i]), f)] : null;
      if (entry && entry.row.i === routed.step && entry.kid === routed.kid) st.tlSeek = { ms, step: routed.step, kid: routed.kid };
    }
    if (!st.tlSeek) return null;
    if (st.tlSeek.step === st.step && st.tlSeek.kid === st.kid) return st.tlSeek.ms;
    st.tlSeek = null;
    return null;
  };
  // The instant a drag on the scrubber is at, while the drag runs. Not in `st`: it is committed as
  // a seek when the pointer lifts, and nothing renders mid-drag.
  let timelineScrubMs: number | null = null;
  // The instant the pane shows, when it isn't simply its entry's: a drag's, else a seek's (which a
  // hover preview of another entry sets aside).
  const tlPaneSeekMs = (): number | null => (timelineScrubMs != null ? timelineScrubMs : timelinePreview ? null : tlSeekMs());
  // The event a track mark asked the list to reveal, until a render has produced its row: bringing
  // a stream into the list can take more than the one render the click does (a render that lands
  // after it rebuilds the list), so the reveal belongs to whichever render first has the row.
  let pendingTrackReveal: { session: number; key: string } | null = null;
  const fmtTrackAt = (t: number) => {
    const t0 = traceT0();
    return t0 != null ? `+${((t - t0) / 1000).toFixed(1)}s` : '';
  };
  // One track: its name is the disclosure toggle, and a closed track draws nothing but that name —
  // the reader opens the ones they want, so a run with thousands of analytics events doesn't paint
  // them all under the rail.
  const timelineTrackRowHtml = (track: TimelineTrack, index: number, axis, headFrac: number | null) => {
    const open = !!st.tlTrackOpen[track.name];
    const display = streamDisplayName(track.name);
    const color = streamColor(track.streamIndex);
    const count = track.count;
    const name = `<button type="button" class="tltrackname${open ? '' : ' closed'}" data-tltrack="${esc(track.name)}" aria-expanded="${open}" aria-controls="tltrack-${index}" title="${esc(`${track.name} · ${count} event${count === 1 ? '' : 's'} — ${open ? 'collapse' : 'expand'} the track`)}" style="--stream-color:${color}"><svg class="tltrackchev" viewBox="0 0 8 8" aria-hidden="true"><path d="M2.5 1.5 5.5 4l-3 2.5" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round"/></svg><span class="tltrackdot" aria-hidden="true"></span><span class="tltracklabel">${esc(display)}</span><span class="tltrackcount">${esc(fmtN(count))}</span></button>`;
    if (!open) return `${name}<div class="tltrackrail closed" id="tltrack-${index}" aria-hidden="true"></div>`;
    const marks = timelineTrackMarks(track).map((mark) => {
      const start = axis.tsFrac(mark.t);
      if (start == null) return '';
      const end = mark.endT != null ? axis.tsFrac(mark.endT) : null;
      const width = end != null && end > start ? ` width:max(${((end - start) * 100).toFixed(3)}%, 3px);` : '';
      const cls = `tlmark${width ? ' span' : ''}${mark.tone === 'error' ? ' error' : mark.tone === 'warn' ? ' warn' : ''}${mark.key === st.tlTrackSel ? ' sel' : ''}`;
      const at = fmtTrackAt(mark.t);
      const dur = mark.endT != null ? ` · ${fmtDur(mark.endT - mark.t)}` : '';
      return `<span class="${cls}" data-tlmark="${esc(mark.key)}" style="left:${(start * 100).toFixed(3)}%;${width}" title="${esc(`${mark.label}${at ? ` · ${at}` : ''}${dur}`)}"></span>`;
    }).join('');
    const head = headFrac != null ? `<span class="tltrackhead" data-tltrackhead style="left:${headFrac * 100}%"></span>` : '';
    return `${name}<div class="tltrackrail" id="tltrack-${index}" data-tltrack-rail="${esc(track.name)}" tabindex="0" role="group" style="--stream-color:${color}" aria-label="${esc(`${display} track, ${count} event${count === 1 ? '' : 's'}. Left and right arrows walk the events and open each one in the event list; Escape clears the selection.`)}">${marks}${head}</div>`;
  };
  const timelineTracksHtml = (axis, headFrac: number | null) => {
    if (!st.tlTracksOpen) return '';
    const tracks = timelineTrackModel();
    if (!tracks.length) return '';
    return `<div class="tltracks" id="tltracks" role="group" aria-label="Event tracks">${tracks.map((track, i) => timelineTrackRowHtml(track, i, axis, headFrac)).join('')}</div>`;
  };

  const eventBuckets = (events) => {
    const buckets = D.trace.map(() => []);
    const timedSteps = D.trace
      .map((t, i) => ({ i, t: t.ts }))
      .filter((step) => step.t != null);
    let timedStep = -1;
    events.forEach((e) => {
      let at = 0;
      if (e.t != null) {
        while (timedStep + 1 < timedSteps.length && timedSteps[timedStep + 1].t <= e.t) timedStep++;
        if (timedStep >= 0) at = timedSteps[timedStep].i;
      }
      if (buckets[at]) buckets[at].push(e);
    });
    return buckets;
  };

  // Equal OKLCH lightness/chroma keeps qualitative stream colors visually balanced. Advancing by
  // the golden angle makes adjacent producer colors distinct without giving any stream a semantic
  // status color; the producer name and diamond remain redundant cues when color is unavailable.
  const streamColor = (index) => `oklch(74% .14 ${(70 + index * 137.508) % 360})`;

  // Formatter-produced rows (EventStream.rows): the netlog-style rendering. Rows are pure data
  // built at report-generation time (see run-report-events.ts) — the viewer owns ALL markup, so a
  // formatter can never inject HTML or depend on the report's internals. The summary line carries
  // all the formatting (label, badges, fields); the expanded body is the raw payload, pretty-printed.
  const rowBadgesHtml = (row) => (row.badges || []).map((b) => `<span class="rowbadge ${b.tone || ''}">${esc(b.text)}</span>`).join('');
  const formattedRowBody = (row) => {
    // A field may carry an embed-time-validated `href` (see RowField); re-check it here and
    // render the value as a link only when it is still a well-formed http(s) URL.
    const fieldValueHtml = (f) => {
      const url = f.href ? safeHref(f.href) : null;
      return url ? `<a class="quietlink" href="${esc(url)}" target="_blank" rel="noopener">${esc(f.v)} ↗</a>` : esc(f.v);
    };
    const fields = (row.fields || []).length ? `<div class="eventfields">${row.fields.map((f) => `<div class="eventfield"><div class="k">${esc(f.k)}</div><div class="v">${fieldValueHtml(f)}</div></div>`).join('')}</div>` : '';
    const raw = (row.raw || []).map((r) => `<pre class="mono">${esc(rawPrettyText(r))}</pre>`).join('');
    return `${fields}${raw}`;
  };

  // ── Attachments embedded in event payloads ─────────────────────────────────────────────────
  // Any event payload may embed attachment refs (the framework's generic media primitive —
  // detected by the exact `$attachment` marker dispatch in run-report-events.ts, mirroring the
  // Kotlin AttachmentRef). Each ref renders as a row inside the expanded event body — label · MIME
  // type · human size · Open — and Open pushes a full-page lightbox whose body is a switch on the
  // MIME prefix: browser-native <audio>/<video>/<img>, no custom players. Bytes resolve through
  // the session's `attachments` map (data: embed / static link / zip object URL per surface); a
  // path absent from the map renders the honest "in the session bundle, not embedded" note.
  // In-page rather than window.open or <a download>: the desktop shell's webview drops both (see
  // the share-html route comment in SessionRoutes.kt).
  const attachRefByKey = new Map();
  let attachKeySeq = 0;
  const attachmentDisplayName = (ref) => ref.label || String(ref.path || '').split('/').pop() || 'attachment';
  const attachmentRowsHtml = (refs) => {
    if (!refs.length) return '';
    return `<div class="attachrows">${refs.map((ref) => {
      const key = String(attachKeySeq++);
      attachRefByKey.set(key, ref);
      const size = humanBytes(ref.sizeBytes);
      return `<div class="attachrow"><span class="attachname">${esc(attachmentDisplayName(ref))}</span><span class="attachmeta">${esc(ref.mimeType)}${size ? ` · ${esc(size)}` : ''}</span><button type="button" class="btn attachopen" data-attach="${esc(key)}">Open</button></div>`;
    }).join('')}</div>`;
  };
  const wireAttachmentRows = (el) => {
    Array.from(el.querySelectorAll('[data-attach]')).forEach((btn: any) => {
      btn.onclick = (e) => {
        if (e && e.stopPropagation) e.stopPropagation();
        const ref = attachRefByKey.get(btn.dataset.attach);
        if (ref) openAttachment(ref, btn);
      };
    });
  };
  // Exact JSON only (the embedded `d` is JSON.stringify of the decoded payload) — deliberately not
  // the jsonish multi-decode: a ref hidden inside a further JSON-encoded string is one no producer
  // wrote through the events contract, and its bytes were never resolved into the map anyway.
  // The session attachment map resolves by path. Keep the first ref to each stored file within
  // one source event, not across the source occurrences a formatted row can group together.
  const displayAttachmentRefs = (value: unknown) => {
    const seen = new Set<string>();
    return findAttachmentRefs(value).filter((ref) => {
      if (seen.has(ref.path)) return false;
      seen.add(ref.path);
      return true;
    });
  };
  const eventAttachmentRefs = (event) => {
    try { return displayAttachmentRefs(JSON.parse(String(event.d))); } catch (e) { return []; }
  };
  const rowAttachmentRefs = (row) => (row.raw || []).flatMap((r) => displayAttachmentRefs(r));

  let attachEl = null;
  let attachReturnFocus = null;
  // No animateReportReturn here, unlike the pushed destinations: this dialog sits OVER the report
  // rather than replacing it, so the page beneath was never animated away to bring back.
  const closeAttachment = () => {
    if (!attachEl) return;
    attachEl.remove(); attachEl = null;
    const back = attachReturnFocus; attachReturnFocus = null;
    if (back && back.focus) back.focus();
  };
  // The href an attachment's Download control may carry. `download` never gives the bytes a
  // browsing context, which is the security boundary here (see attachmentBodyHtml) — so unlike
  // the media-src gate this accepts a base64 data: URI of ANY type, plus the zip pipeline's
  // page-lifetime blob: values, plus a same-origin URL. Everything else gets no link.
  const attachmentDownloadHref = (value: unknown) => {
    const uri = String(value || '');
    if (/[\u0000-\u001F\u007F]/.test(uri.replace(/[\r\n]/g, ''))) return null;
    if (/^data:[a-z0-9.+-]+\/[a-z0-9.+-]+;base64,[a-z0-9+/=\r\n]*$/i.test(uri)) return uri;
    // A blob: URL only ever resolves in the page that minted it, and the zip pipeline mints them
    // on this origin — so require the inner origin to match. Map values are bundle-authored and
    // reach this helper unfiltered, and a `blob:https://elsewhere/...` value would otherwise
    // render a Download control that can never resolve.
    if (/^blob:/i.test(uri)) {
      if (/["'<>`\\\s]/.test(uri)) return null;
      // Judged against the same address sameOriginHref uses, not the authored base. The origin
      // comparison is repeated inline rather than delegated because this branch must accept the
      // opaque `blob:null/<uuid>` a file:// page mints, which sameOriginHref's http(s)-only gate
      // correctly refuses.
      const base = originBase();
      if (!base) return null;
      // Parse the WHOLE blob: URL, not its inner half. `trailblaze viewer` opens the standalone
      // HTML over file://, where createObjectURL mints `blob:null/<uuid>` — and `null/<uuid>` is
      // not a URL, so slicing the scheme off throws and drops Download on the one surface that
      // has no other way to reach the bytes. Both origins come out opaque ("null") there, which
      // still rejects a foreign `blob:https://elsewhere/...`.
      try { return new URL(uri).origin === new URL(base).origin ? uri : null; } catch (e) { return null; }
    }
    return sameOriginHref(uri);
  };
  const attachmentSource = (ref: AttachmentRef): string | null => {
    if (ref.sizeBytes <= 0 || !isSafeSessionRelativePath(ref.path)) return null;
    const map = D?.attachments;
    const raw = map && Object.prototype.hasOwnProperty.call(map, ref.path) ? map[ref.path] : '';
    const uri = safeAttachmentSrc(raw);
    if (/^data:/i.test(uri) && uri.slice(5, uri.indexOf(';')).toLowerCase() !== ref.mimeType.toLowerCase()) return null;
    return uri || null;
  };
  const attachmentBodyHtml = (ref, autoplay = true) => {
    // Own properties only: a path like `constructor` would otherwise read Object.prototype's own
    // member off the empty fallback and hand a function to the src check.
    const map = (D && D.attachments) || null;
    const raw = map && Object.prototype.hasOwnProperty.call(map, ref.path) ? map[ref.path] : '';
    const uri = attachmentSource(ref);
    const kind = String(ref.mimeType || '').toLowerCase();
    const filename = String(ref.path || '').split('/').pop() || 'attachment';
    // Every attachment whose bytes are reachable offers Download beside whatever inline view it
    // has: the media elements are best-effort (a browser that can't demux this particular file
    // shows a dead player), and the file itself is the evidence the reader came for.
    const href = attachmentDownloadHref(raw);
    const downloadHtml = href ? `<div class="attachactions"><a class="quietlink" href="${esc(href)}" download="${esc(filename)}" rel="noopener">Download ${esc(filename)} ↓</a></div>` : '';
    // Autoplay: opening an attachment is an explicit click on Open, so playing on arrival is what
    // the reader asked for. `autoplay` alone is enough in a browser that counts that click as the
    // page's activation gesture; the explicit play() in openAttachment covers the rest, and a
    // refusal is silent (the controls are right there).
    // The blocked-playback note ships hidden; openAttachment reveals it AND hides the player on
    // the error event. A refused load leaves the native element sitting at a dead 0:00 with no
    // message of its own, which reads as "the recording is empty" — and a transport control that
    // cannot transport anything is worse than no control at all, so the failed player is hidden
    // rather than annotated. Two causes land here and the note names both: a host serving
    // this report under a CSP whose `default-src` lists only network schemes refuses data:/blob:
    // media (the SAME report plays fine elsewhere), and a browser may simply not decode the
    // format. Download is exempt from that CSP — saving a file never gives the bytes a browsing
    // context — so it stays the way out.
    const blockedNote = `<div class="attachnote attachblockednote" hidden>Inline playback isn't available on this page — its host may block embedded media, or this browser may not support this format.${href ? ' Download the file below to play it.' : ''}</div>`;
    if (uri && kind.indexOf('audio/') === 0) return `<div class="attachmedia"><audio controls${autoplay ? ' autoplay' : ''} src="${esc(uri)}"></audio>${blockedNote}${downloadHtml}</div>`;
    if (uri && kind.indexOf('video/') === 0) return `<div class="attachmedia"><video controls${autoplay ? ' autoplay' : ''} src="${esc(uri)}"></video>${blockedNote}${downloadHtml}</div>`;
    if (uri && kind.indexOf('image/') === 0) return `<div class="attachmedia"><img src="${esc(uri)}" alt="${esc(attachmentDisplayName(ref))}">${downloadHtml}</div>`;
    // No inline view: either a type with no native element, or bytes the media-src gate refused
    // (a non-media data: embed reaches here with its Download intact). Downloading rather than
    // opening a tab is the security boundary — a session bundle can carry an .html or .svg
    // attachment, and `/static` is served by the daemon on the same origin as the app, so
    // navigating to one would run it with everything that origin has. The gate is deliberately
    // "never give these bytes a browsing context" rather than an allowlist of safe-looking types:
    // `ref.mimeType` is bundle-authored data, while what a navigation would actually render is
    // decided by the daemon's own Content-Type.
    if (href) return `<div class="attachnote">No inline view for this type.${downloadHtml}</div>`;
    return uri
      ? `<div class="attachnote">No inline view for this type.<div class="attachpath mono">${esc(ref.path)}</div></div>`
      : `<div class="attachnote">This attachment is in the session bundle, not embedded in this report.<div class="attachpath mono">${esc(ref.path)}</div></div>`;
  };
  const openAttachment = (ref, opener, autoplay = true) => {
    closeAttachment();
    attachReturnFocus = opener || document.activeElement;
    attachEl = document.createElement('div');
    attachEl.className = 'attachoverlay';
    attachEl.setAttribute('role', 'dialog'); attachEl.setAttribute('aria-modal', 'true');
    attachEl.setAttribute('aria-label', `Attachment: ${attachmentDisplayName(ref)}`);
    attachEl.tabIndex = -1;
    const size = humanBytes(ref.sizeBytes);
    attachEl.innerHTML = `<div class="txpanel attachpanel"><div class="txpanelhead"><div class="txpaneltitle"><div class="h">${esc(attachmentDisplayName(ref))}</div><div class="txpanelmeta"><span>${esc(ref.mimeType)}</span>${size ? `<span>${esc(size)}</span>` : ''}<span class="attachpath">${esc(ref.path)}</span></div></div><button type="button" class="btn" data-attach-close>Close</button></div><div class="attachbody">${attachmentBodyHtml(ref, autoplay)}</div></div>`;
    attachEl.onclick = (e) => {
      const target = e && (e.target as any);
      if (target && target.closest && target.closest('[data-attach-close]')) closeAttachment();
      // The scrim itself, never a click that landed inside the panel: dismissing by clicking away
      // is what the surrounding dim promises, and it matches the screenshot zoom.
      else if (target === attachEl) closeAttachment();
      if (e && e.stopPropagation) e.stopPropagation();
    };
    // Same keyboard contract as the transcript/inspector destinations.
    attachEl.onkeydown = (e) => {
      if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); closeAttachment(); return; }
      trapModalTab(attachEl, e);
    };
    document.body.appendChild(attachEl);
    attachEl.focus();
    // The `autoplay` attribute covers the common case; this covers a player that was mounted before
    // the attribute could take effect. Both are best-effort — a browser that refuses leaves the
    // controls sitting there, which is the honest fallback.
    const player: any = attachEl.querySelector && attachEl.querySelector('audio, video');
    // A load failure leaves the native player sitting at a dead 0:00 with no message of its own,
    // so swap it for the pre-rendered note (see attachmentBodyHtml) instead of leaving the reader
    // to conclude the recording is empty — or to keep pressing a play button that cannot work.
    if (player && player.addEventListener) {
      player.addEventListener('error', () => {
        player.hidden = true;
        const note: any = attachEl && attachEl.querySelector && attachEl.querySelector('.attachblockednote');
        if (note) note.hidden = false;
      });
    }
    if (autoplay && player && player.play) { try { const p = player.play(); if (p && p.catch) p.catch(() => {}); } catch (e) { /* autoplay refused */ } }
  };

  // Timeline event bodies are lazy (payloads are untruncated): each rendered <details> carries a
  // data-lazykey resolved through this map by wireLazyTimelineBodies. Rebuilt on every timeline
  // render (streamGroupHtml runs per step bucket within one render pass).
  const tlEventByKey = new Map();
  const streamGroupHtml = (events, owner = null) => {
    if (!events.length) return '';
    return `<div class="streamitems timelineeventitems">${events.map((e) => {
      tlEventByKey.set(e.key, e);
      const producer = streamDisplayName(e.stream);
      const previewAttr = owner ? ` data-tlevent-step="${esc(owner.i)}"` : '';
      // The event a track mark picked, marked so the reader sees which row the click landed on.
      const sel = e.key === st.tlTrackSel ? ' tracksel' : '';
      if (e.row) {
        const badges = rowBadgesHtml(e.row);
        const tone = e.row.tone === 'error' ? ' e' : e.row.tone === 'warn' ? ' w' : '';
        return `<details class="timelineevent${tone}${sel}" style="--stream-color:${streamColor(e.streamIndex)}" data-lazykey="${esc(e.key)}"${previewAttr}><summary title="${esc(e.stream)}"><span class="streamdot" aria-hidden="true"></span><span class="streamtype">${esc(producer)}</span><span class="timelineeventlabel">${esc(e.row.label)}</span>${badges ? `<span class="fmtbadges">${badges}</span>` : '<span></span>'}<span class="timelineeventchev" aria-hidden="true"></span></summary><div class="fmtbody tlbody"></div></details>`;
      }
      const { semanticLabel, failed } = normalizeEventPayload(e);
      const label = semanticLabel || 'Event';
      return `<details class="timelineevent${failed ? ' e' : ''}${sel}" style="--stream-color:${streamColor(e.streamIndex)}" data-lazykey="${esc(e.key)}"${previewAttr}><summary title="${esc(e.stream)}"><span class="streamdot" aria-hidden="true"></span><span class="streamtype">${esc(producer)}</span><span class="timelineeventlabel">${esc(label)}</span><span></span><span class="timelineeventchev" aria-hidden="true"></span></summary><pre class="mono"></pre></details>`;
    }).join('')}</div>`;
  };

  // Screen-reader value text for the scrubber's current position — used by the static render AND
  // updated in place as playback advances, so assistive tech always hears the current row.
  const scrubValueText = (pos) => {
    const entries = timelineEntries();
    const current = entries[pos];
    const trailStart = entries.findIndex((e) => e.row.objective && !e.row.trailhead && !e.row.setup);
    const hasTrailhead = entries.some((e) => e.row.objective && e.row.trailhead);
    const inDeviceSetup = !!(current && traceModel().groupByRow.get(current.row)?.header?.setup);
    const phase = inDeviceSetup ? 'Device setup' : hasTrailhead && (trailStart < 0 || pos < trailStart) ? 'Trailhead' : 'Trail';
    const label = current ? (current.child ? `${current.row.label} · ${current.child.label}` : current.row.label) : null;
    return `${phase}, item ${pos + 1} of ${entries.length}: ${label || 'Timeline item'}`;
  };

  // Objective rows are structural group headers, not selectable timeline actions. Keyboard and
  // transport navigation move between the tool-call rows inside those groups so the selection
  // rail never lands on (or visually promotes) the step container itself.
  const isSelectableTimelineRow = (t) => !!t && !t.objective && !t.terminal && st.tlEventKinds.indexOf(stepCat(t)) >= 0;
  // A dispatch entry is selectable when its row is AND it has a frame of its own to show. In steps
  // mode that means its screenshotFile actually inlined; a failed inline would be an entry showing
  // the frame before it. With a run-clock video there is always a frame at the dispatch's instant —
  // the same reason paintTimelinePane lets `hasVideo` carry a dispatch's mark — so dropping it would
  // hide an interaction the video is displaying.
  const isSelectableTimelineEntry = (e) => !!e && isSelectableTimelineRow(e.row)
    && (e.kid == null || !!tlVideo() || !!(e.child.screenshotFile && safeImageSrc(D.shots[e.child.screenshotFile])));
  const adjacentSelectableIndex = (from, direction) => {
    const entries = timelineEntries();
    for (let i = from + direction; i >= 0 && i < entries.length; i += direction) {
      if (isSelectableTimelineEntry(entries[i])) return i;
    }
    return -1;
  };

  // Resolve empty space on the scrubber to its authored objective. This keeps the rail useful
  // between dense event markers: every horizontal position can still explain which step owns that
  // part of the run. Self-heal retries keep the original authored step number.
  const scrubTimelineModel = (axis) => {
    const outcome = indexOutcome(D);
    const runFailed = outcome === 'failed';
    const failureAnchor = runFailed ? D.trace[failureAnchorIndex()] : null;
    const groups = groupTrace().filter((g) => g.header);
    const rowRange = new Map();
    const ranges = groups.map((g, groupIndex) => {
      const selfHealed = outcome === 'selfheal' && !!g.header.selfHeal;
      const failed = !selfHealed && (!g.header.ok || (runFailed && (
        g.header === failureAnchor || g.items.indexOf(failureAnchor) >= 0 || g.retryHeaders.indexOf(failureAnchor) >= 0
      )));
      const startIndex = entryIndexOfRow(g.header.i);
      const next = groups[groupIndex + 1];
      const endIndex = next ? entryIndexOfRow(next.header.i) : -1;
      const range = {
        group: g,
        token: g.header.setup ? 'Device setup' : g.header.trailhead ? 'Trailhead' : `Step ${g.num}`,
        start: axis.stepFrac[startIndex] || 0,
        end: endIndex >= 0 ? (axis.stepFrac[endIndex] || 0) : 1,
        tone: selfHealed ? 'selfhealed' : failed ? 'failed' : '',
      };
      [g.header, ...g.retryHeaders, ...g.items].forEach((row) => rowRange.set(row, range));
      return range;
    });
    return { ranges, rowRange };
  };

  const scrubStepAtFraction = (ranges, fraction) => {
    if (!ranges.length) return { token: 'Timeline', start: 0, end: 1, tone: '' };
    let lo = 0; let hi = ranges.length - 1; let selected = 0;
    while (lo <= hi) {
      const mid = Math.floor((lo + hi) / 2);
      if (ranges[mid].start <= fraction) { selected = mid; lo = mid + 1; } else hi = mid - 1;
    }
    return ranges[selected];
  };

  const scrubberHtml = (axis, events, pos) => {
    // Objective rows are authored step landmarks, not LLM calls. Although their stored tool name
    // is "agent step", painting them with --ai made most scrubber marks purple and obscured the
    // handful of real LLM turns. Ordinary structural steps use the neutral grayscale token, while
    // failed and recovered objectives reuse the same semantic status as their cards. This makes a
    // recovery or terminal failure visible on the rail without mistaking every objective for AI.
    const scrubModel = scrubTimelineModel(axis);
    // Multi-device sessions split the one track into stacked per-device bands — the scrubber IS
    // the timeline-in-miniature, so it is where "this run drove two devices" must be visible
    // without scrolling a single row. Each device gets a named band in its lane color, its active
    // stretches filled solid, and its action dots repositioned into its band; objective bars and
    // the playhead still span the full track because steps and the clock belong to the whole run.
    // Interaction is untouched: one slider, one playhead, same seek math.
    const laneNames = detailDevices(D.trace);
    const laneCount = laneNames.length;
    const laneEntries = timelineEntries();
    const entryLane = laneEntries.map(() => -1);
    let deviceBands = '';
    if (laneCount) {
      // Activity segments on the fraction axis: execution is sequential, so the active device
      // carries forward between attributed rows and every device change closes a segment.
      const segs: Array<{ lane: number; start: number; end: number }> = [];
      let curLane = -1; let segStart = 0;
      laneEntries.forEach((e, i) => {
        const lane = e.row.device ? laneNames.indexOf(e.row.device) : curLane;
        entryLane[i] = lane;
        if (lane !== curLane) {
          const f = axis.stepFrac[i] || 0;
          if (curLane >= 0) segs.push({ lane: curLane, start: segStart, end: f });
          curLane = lane; segStart = f;
        }
      });
      if (curLane >= 0) segs.push({ lane: curLane, start: segStart, end: 1 });
      const bandTop = (lane: number, inset: number) => `calc(${((lane / laneCount) * 100).toFixed(2)}% + ${inset}px)`;
      const bandHeight = (inset: number) => `calc(${(100 / laneCount).toFixed(2)}% - ${inset * 2}px)`;
      deviceBands = laneNames.map((name, i) =>
        `<span class="scrublane" aria-hidden="true" style="--lane-color:${laneColor(i)};top:${bandTop(i, 3)};height:${bandHeight(3)}"></span>`
        + `<span class="scrublanename" aria-hidden="true" style="--lane-color:${laneColor(i)};top:${(((i + 0.5) / laneCount) * 100).toFixed(2)}%">${esc(name)}</span>`).join('')
        + segs.filter((s) => s.end > s.start).map((s) =>
          `<span class="scrublaneseg" aria-hidden="true" style="--lane-color:${laneColor(s.lane)};left:${(s.start * 100).toFixed(3)}%;right:${((1 - s.end) * 100).toFixed(3)}%;top:${bandTop(s.lane, 4)};height:${bandHeight(4)}"></span>`).join('');
    }
    const ticks = timelineEntries().map((entry, i) => {
      const t = entry.row;
      // A dispatch entry marks one interaction inside a folded row: it earns its own tick only when
      // the transport can actually land on it, so the rail's marks and playback's stops agree.
      if (entry.kid != null && !isSelectableTimelineEntry(entry)) return '';
      if (entry.kid == null && !t.objective && !t.terminal && st.tlEventKinds.indexOf(stepCat(t)) < 0) return '';
      const cat = stepCat(t);
      const authoredRange = scrubModel.rowRange.get(t);
      const currentStep = authoredRange?.token || 'Timeline';
      const objectiveTone = t.objective ? (authoredRange?.tone || '') : '';
      const color = objectiveTone === 'selfhealed' ? 'var(--status-self-healed-mark)'
        : objectiveTone === 'failed' ? 'var(--status-failed-mark)'
        : t.objective ? 'var(--timeline-objective-mark)' : catColor[cat];
      const kind = objectiveTone === 'selfhealed' ? 'Self-healed'
        : objectiveTone === 'failed' ? 'Failed'
        : t.objective ? '' : cat === 'llm' ? 'LLM' : cat === 'decision' ? 'Decision' : cat === 'fail' ? 'Error' : cat === 'assert' ? 'Assertion' : 'Tool / action';
      // A semantic range below represents a recovered or failed authored step more clearly than
      // paired objective bars. A recovered objective can also appear twice (attempt + retry), so
      // this avoids duplicating its status at both boundaries.
      if (t.objective && (objectiveTone === 'selfhealed' || objectiveTone === 'failed')) return '';
      const fraction = axis.stepFrac[i] || 0;
      // In device-band mode an action dot sits vertically inside its device's band; objective
      // bars keep spanning the full track because authored steps belong to the whole run.
      const laneTop = laneCount && !t.objective && entryLane[i] >= 0
        ? `;top:${(((entryLane[i] + 0.5) / laneCount) * 100).toFixed(2)}%` : '';
      return `<span class="scrubtick ${t.objective ? `objective${objectiveTone ? ` ${objectiveTone}` : ''}` : `event ${cat}`}" data-scrub-step="${esc(currentStep)}" data-scrub-kind="${esc(kind)}" aria-hidden="true" style="left:calc(${fraction * 100}% - 1px);background:${color};--tick-color:${color}${laneTop}"></span>`;
    }).join('');
    const statusRanges = scrubModel.ranges.map((range) => {
      const tone = range.tone;
      if (tone !== 'selfhealed' && tone !== 'failed') return '';
      const start = range.start; const end = range.end; const token = range.token;
      const kind = tone === 'selfhealed' ? 'Self-healed' : 'Failed';
      const color = tone === 'selfhealed' ? 'var(--status-self-healed-mark)' : 'var(--status-failed-mark)';
      // Inset both edges so adjacent semantic ranges leave the step landmark visible between
      // them instead of joining into one continuous failed/self-healed outline.
      return `<span class="scrubstatusbox ${tone}" data-scrub-step="${esc(token)}" data-scrub-kind="${kind}" aria-hidden="true" style="left:calc(${start * 100}% + 2px);right:calc(${Math.max(0, 1 - end) * 100}% + 2px);--tick-color:${color}"></span>`;
    }).join('');
    const eventTicks = events.map((e) => {
      const f = axis.tsFrac(e.t); if (f == null) return '';
      const color = streamColor(e.streamIndex);
      return `<span class="scrubtick event stream" data-scrub-step="${esc(scrubStepAtFraction(scrubModel.ranges, f).token)}" data-scrub-kind="Stream" aria-hidden="true" style="left:calc(${f * 100}% - 1px);background:${color};--tick-color:${color}"></span>`;
    }).join('');
    // A seek between entries puts the head at its own instant; otherwise it sits on the selection.
    const seekMs = tlSeekMs();
    const seekFrac = seekMs != null ? axis.tsFrac(seekMs) : null;
    const frac = seekFrac != null ? seekFrac : (axis.stepFrac[pos] || 0);
    const trailStart = timelineEntries().findIndex((e) => e.row.objective && !e.row.trailhead && !e.row.setup);
    // The box spans everything before the trail: the device setup and the trailhead.
    const hasTrailhead = D.trace.some((t) => t.objective && (t.trailhead || t.setup));
    const trailFrac = trailStart >= 0 ? (axis.stepFrac[trailStart] || 0) : 1;
    const rail = hasTrailhead && trailStart < 0
      ? `<div class="scrubphasebox" style="width:100%"></div>`
      : hasTrailhead
      ? `<div class="scrubphasebox" style="width:${trailFrac * 100}%"></div><div class="scrubline trail" style="left:${trailFrac * 100}%"></div>`
      : `<div class="scrubline trail" style="left:0"></div>`;
    // Device names are configuration map keys with no reserved-name rule, so they reach this
    // attribute as untrusted text — escape before interpolating.
    const laneLabel = laneCount ? esc(` One band per device: ${laneNames.join(', ')}.`) : '';
    const phaseLabel = (hasTrailhead && trailStart < 0 ? 'Timeline for Trailhead setup. The dashed box encloses Trailhead activity.'
      : hasTrailhead ? 'Timeline. Dashed box encloses Trailhead activity; solid rail marks the authored Trail.'
      : 'Timeline for the authored Trail.') + laneLabel;
    const playbackLabel = st.playing ? 'Stop' : 'Play';
    const previousAction = adjacentSelectableIndex(pos, -1);
    const nextAction = adjacentSelectableIndex(pos, 1);
    const transport = `<div class="scrubtransport" role="group" aria-label="Timeline playback controls">
      <button type="button" class="timelinecontrol" id="prev" aria-label="Previous tool call" title="Previous tool call"${previousAction < 0 ? ' disabled' : ''}><span class="transporticon direction" aria-hidden="true"></span></button>
      <button type="button" class="timelinecontrol play" id="tlplay" aria-label="${playbackLabel} timeline" title="${playbackLabel} timeline">${st.playing ? '<span class="transporticon stopicon" aria-hidden="true"></span>' : '<svg class="transporticon playicon" viewBox="0 0 24 24" aria-hidden="true"><path d="M7 3.5v17L20 12Z" fill="currentColor"/></svg>'}</button>
      <button type="button" class="timelinecontrol" id="next" aria-label="Next tool call" title="Next tool call"${nextAction < 0 ? ' disabled' : ''}><span class="transporticon direction" aria-hidden="true"></span></button>
    </div>`;
    // The event tracks: a small disclosure at the rail's left end opens the panel, and the panel
    // opens with every track shut. It sits in the track names' column, above their own chevrons.
    const trackCount = axis.hasClock ? timelineTrackModel().length : 0;
    const tracksOpen = st.tlTracksOpen && trackCount > 0;
    const tracksToggle = trackCount
      ? `<button type="button" class="tltracksbtn${tracksOpen ? ' open' : ''}" id="tltracksbtn" aria-expanded="${tracksOpen}" aria-controls="tltracks" aria-label="Event tracks, ${trackCount} stream${trackCount === 1 ? '' : 's'}" title="${tracksOpen ? 'Hide' : 'Show'} the event tracks — one per event stream (${trackCount}), on this rail's axis"><svg class="tltrackchev" viewBox="0 0 8 8" aria-hidden="true"><path d="M2.5 1.5 5.5 4l-3 2.5" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round"/></svg></button>`
      : '';
    return `<div class="scrub${trackCount ? ' hastracks' : ''}">${tracksToggle}<div class="scrubclock">0:00</div><div class="scrubtrack${laneCount ? ' devlanes' : ''}"${laneCount ? ` style="--scrub-lanes:${laneCount}"` : ''} data-scrub role="slider" tabindex="0" aria-label="${phaseLabel}" aria-valuemin="1" aria-valuemax="${timelineEntries().length}" aria-valuenow="${pos + 1}" aria-valuetext="${esc(scrubValueText(pos))}">${rail}${deviceBands}<span class="scrubhoverstep" data-scrubhover-range aria-hidden="true"></span>${statusRanges}${ticks}${eventTicks}<span class="scrubtooltip scrubtracktooltip" data-scrubhover aria-hidden="true" style="--tick-color:var(--timeline-objective-mark)"><span class="scrubtooltipmeta"><span class="scrubtooltiptime" data-scrubhover-time></span><span class="scrubtooltiptag scrubtooltipstep" data-scrubhover-step></span><span class="scrubtooltiptag scrubtooltipkind" data-scrubhover-kind></span></span></span><div class="scrubhead" style="left:${frac * 100}%"></div></div><div class="scrubclock">${fmtClock(axis.totalMs)}</div>${transport}${tracksOpen ? timelineTracksHtml(axis, frac) : ''}</div>`;
  };

  // Chat glyph for every "open this call's transcript" affordance (timeline rows, LLM tab rows) —
  // mirrors the WASM report's per-row Chat History icon button.
  const TX_ICON_SVG = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 5.5A2.5 2.5 0 0 1 6.5 3h11A2.5 2.5 0 0 1 20 5.5v8a2.5 2.5 0 0 1-2.5 2.5H9.4L5.7 19.7A1 1 0 0 1 4 18.9Z" fill="currentColor"/></svg>';
  const txOpenBtnHtml = (llmIndex, context) =>
    `<button type="button" class="txopenbtn" data-tx="${esc(llmIndex)}" aria-label="Open LLM transcript${context ? ` for ${esc(context)}` : ''}" title="LLM transcript">${TX_ICON_SVG}</button>`;

  // Public reports stamp each produced row with the exact LLM-list index. Trace ids are only an
  // extraction-time join key: one id can cover a whole tool batch, so it cannot identify a single
  // transcript after the report has been compacted.
  const llmIndexForTraceRow = (row) => {
    if (row.llm != null && row.llm >= 0 && row.llm < D.llm.length) return row.llm;
    return null;
  };

  const INSPECTOR_CODE_ICON_SVG = '<svg class="inspactionicon" viewBox="0 0 16 16" aria-hidden="true"><path d="m6 4-4 4 4 4M10 4l4 4-4 4" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"/></svg>';
  const INSPECTOR_TREE_ICON_SVG = '<svg class="inspactionicon" viewBox="0 0 16 16" aria-hidden="true"><path d="M3 3.5h3v3H3zM10 3.5h3v3h-3zM10 10h3v3h-3zM6 5h2.25A1.75 1.75 0 0 1 10 6.75v4.75M8.25 8.25H10" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"/></svg>';
  const INSPECTOR_COPY_ICON_SVG = '<svg class="inspactionicon" viewBox="0 0 16 16" aria-hidden="true"><rect x="5" y="5" width="8" height="8" rx="1.5" fill="none" stroke="currentColor" stroke-width="1.5"/><path d="M3 11V4.5A1.5 1.5 0 0 1 4.5 3H11" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round"/></svg>';

  // The devices a trace drove (TraceStep.device), in first-appearance order — the same lane order
  // the trail tabs derive, so the timeline's colors and the trail columns agree. EMPTY for
  // a single-device trace: on the overwhelmingly common single-device run, per-row device dressing
  // would be noise repeating the run header, so every consumer gates on length. Memoized because
  // stepRowHtml asks once per row — keyed on identity AND length, like the trace-model resolver,
  // since a live run appends to its trace array in place and a second device can arrive late.
  const detailDevicesMemo = new WeakMap<object, { length: number; names: string[] }>();
  const detailDevices = (trace: TraceStep[]): string[] => {
    const prior = detailDevicesMemo.get(trace);
    if (prior && prior.length === trace.length) return prior.names;
    let names: string[] = [];
    for (const t of trace) { if (t.device && names.indexOf(t.device) < 0) names.push(t.device); }
    if (names.length < 2) names = [];
    detailDevicesMemo.set(trace, { length: trace.length, names });
    return names;
  };
  const traceShowsDevices = (trace: TraceStep[]): boolean => detailDevices(trace).length > 0;
  // Fixed, deliberately-spaced hues (not streamColor's golden-angle walk): lane 0 and 1 sit on
  // opposite sides of the wheel so the two-device case — nearly every multi-device trail — reads
  // instantly. Sessions somehow past three devices fall back to the stream generator.
  const laneColor = (index: number) => ['oklch(60% .14 250)', 'oklch(62% .15 45)', 'oklch(58% .15 310)'][index] || streamColor(index);
  // A multi-device session announces itself where everyone lands: the legend names each device in
  // its lane color, so nobody has to notice the per-row or per-frame chips to realize a run drove
  // two screens. Empty (and free) on a single-device run.
  const deviceLegendHtml = (): string => {
    const names = detailDevices(D.trace);
    if (!names.length) return '';
    return `<span class="devlegend" role="note" aria-label="Multi-device session: ${esc(names.join(', '))}"><span class="devlegendtitle">${names.length} devices</span>${names.map((name, i) => `<span class="devlegenditem" style="--lane-color:${laneColor(i)}"><span class="devlegenddot" aria-hidden="true"></span>${esc(name)}</span>`).join('')}</span>`;
  };

  const stepRowHtml = (t, child) => {
    const cat = stepCat(t); const sel = t.i === st.step;
    if (!t.objective && !t.terminal && st.tlEventKinds.indexOf(cat) < 0) return '';
    const icon = stepIcon(t);
    // A handful of children (an agent `tap` resolving to its executor) reads best inline; a
    // composite tool's long dispatch list (a scripted trailhead's sign-in) collapses to one
    // summary line that keeps what matters — the dispatch count, the biggest time sink, and every
    // failed dispatch with its error, shown even while collapsed — so the failure the reader came
    // for is reachable without expanding the plumbing.
    //
    // Each dispatch is itself selectable (WASM-report parity): activating it previews THAT
    // dispatch's own frame in the pane and expands its full args below it, so a batched step's
    // every interaction is followable, not just the row's first frame.
    const kidList = t.children || [];
    const kidSelected = (k) => sel && st.kid === k;
    const kidRow = (c, k) => `<div class="kid${c.ok === false ? ' bad' : ''}${kidSelected(k) ? ' sel' : ''}" data-kidsel="${esc(t.i)}:${k}" role="button" tabindex="0"${kidSelected(k) ? ' aria-current="step"' : ''}>${c.note ? `<blockquote class="stepreason">“${esc(c.note)}”</blockquote>` : ''}<span class="mono">${esc(c.label)}</span>${(c.count || 1) > 1 ? `<span class="kcount">×${esc(c.count)}</span>` : ''}<span class="kt mono">${esc(c.tool)}</span>${c.ms != null ? `<span class="kms">${esc(fmtDur(c.ms) || '0ms')}</span>` : ''}</div>${kidSelected(k) && c.args ? `<pre class="toolargs mono">${esc(c.args)}</pre>` : ''}${kidSelected(k) && c.result != null ? `<div class="kidresult"><div class="kidresultlabel">Result${c.resultVaries ? '<span>varies across folded calls</span>' : ''}</div><pre class="mono">${esc(c.result)}</pre></div>` : ''}${c.ok === false && (c.err || c.code) ? `<div class="kiderr">${c.code ? `<span class="kidcode">${esc(c.code)}</span>` : ''}${esc(c.err || '')}</div>` : ''}`;
    const kidRows = kidList.map(kidRow).join('');
    const dispatchCount = kidList.reduce((n, c) => n + (c.count || 1), 0);
    const failedCount = kidList.reduce((n, c) => n + (c.ok === false ? (c.count || 1) : 0), 0);
    // A selected child forces its list open — a deep-linked `?kid=` must never land on a
    // collapsed summary hiding the selection.
    const kidsOpen = !!st.kidsOpen[t.i] || (sel && st.kid != null);
    const slowest = kidList.reduce((a, c) => ((c.ms || 0) > ((a && a.ms) || 0) ? c : a), null);
    const failedRows = kidList.map((c, k) => ({ c, k })).filter(({ c }) => c.ok === false).map(({ c, k }) => kidRow(c, k)).join('');
    const stepId = esc(t.i);
    const kidSummary = `<div class="kidsummary${kidsOpen ? ' open' : ''}" data-kids="${stepId}" data-open="${kidsOpen ? 1 : 0}" role="button" tabindex="0" aria-expanded="${kidsOpen}">${esc(dispatchCount)} tool dispatches${failedCount ? ` · <span class="bad">${esc(failedCount)} failed</span>${[...new Set(kidList.filter((c) => c.ok === false && c.code).map((c) => c.code))].map((code) => `<span class="kidcode">${esc(code)}</span>`).join('')}` : ''}${slowest && slowest.ms ? ` · slowest <span class="mono">${esc(slowest.label)}</span> ${esc(fmtDur(slowest.ms))}` : ''}</div>`;
    const kids = !kidList.length ? ''
      : kidList.length <= 4
      ? `<div class="kids">${kidRows}</div>`
      : `<div class="kids">${kidSummary}${kidsOpen ? kidRows : failedRows}</div>`;
    const count = t.count ? ` <span style="color:var(--sub);font-variant-numeric:tabular-nums">×${esc(t.count)}</span>` : '';
    const t0 = traceT0();
    const rel = (t.ts != null && t0 != null) ? `+${((t.ts - t0) / 1000).toFixed(1)}s` : '';
    const dur = fmtDur(t.ms);
    const time = (rel || dur) ? `<span class="ts">${esc(rel)}${dur ? `<span class="dur">${esc(dur)}</span>` : ''}</span>` : '';
    // An LLM-call row shows the call's own accounting (model + tokens, from the linked llm entry)
    // as its detail line — the same metadata the WASM report's "LLM Request" child row carries.
    const llmIndex = t.llm != null ? llmIndexForTraceRow(t) : null;
    const llmCall = llmIndex != null ? D.llm[llmIndex] : null;
    // Keep the dense timeline categorical. Producer-specific labels such as "Screen Analyzer",
    // "Outer Agent", or "Koog Strategy Graph" remain available in the LLM detail view.
    const isDecision = !!llmCall && llmCall.kind === 'decision';
    const rowLabel = isDecision ? 'Decision' : llmCall ? 'LLM' : t.label;
    const detail = isDecision
      ? [llmCall.outcome, llmCall.model, llmCall.inputTokens != null ? `in ${fmtN(llmCall.inputTokens)}` : ''].filter(Boolean).join(' · ')
      : llmCall
      ? `${llmCall.model || ''}${llmCall.inputTokens != null ? ` · in ${fmtN(llmCall.inputTokens)}` : ''}${llmCall.outputTokens != null ? ` · out ${fmtN(llmCall.outputTokens)}` : ''}`
      : t.tool;
    // Multi-device dressing: the row indents to its device's lane, carries the lane's color, and a
    // handover row bridges the lanes full-width — so the default timeline reads as two (or three)
    // interleaved device columns without the reader ever leaving the timeline.
    const lane = t.device ? detailDevices(D.trace).indexOf(t.device) : -1;
    const laneCls = lane >= 0 ? ` devlane devlane-${lane}${icon.cls === 'switch' ? ' handover' : ''}` : '';
    // The handover row bridges the lanes, so it keeps lane 0's indent while wearing its
    // destination's color.
    const laneStyle = lane >= 0 ? ` style="--lane-color:${laneColor(lane)};--lane-index:${icon.cls === 'switch' ? 0 : lane}"` : '';
    const row = `<div class="step${sel ? ' sel' : ''}${child ? ' child' : ''}${t.selfHealSource ? ' selfheal' : ''}${llmCall ? ' llmturn' : ''}${isDecision ? ' decisionturn' : ''}${laneCls}" data-step="${stepId}"${laneStyle} role="button" tabindex="${sel ? 0 : -1}"${sel ? ' aria-current="step"' : ''}>

      ${child ? '' : `<span class="num">${stepId}</span>`}
      <span class="ic ${icon.cls}"${icon.cls === 'dot' ? ` style="--icon-color:${catColor[cat]}"` : ''} aria-hidden="true">${icon.glyph}</span>
      <div style="flex:1;min-width:0">
        ${t.note ? `<blockquote class="stepreason">“${esc(t.note)}”</blockquote>` : ''}
        <div class="lbl">${esc(rowLabel)}${count}${t.device && traceShowsDevices(D.trace) ? ` <span class="devchip" title="Ran on the ${esc(t.device)} device">${esc(t.device)}</span>` : ''}</div>
        ${t.params && t.params.length ? t.params.map((p) => `<div class="tl-tool mono">${esc(p)}</div>`).join('') : detail ? `<div class="tl-tool mono">${esc(detail)}</div>` : ''}
        ${sel && st.kid == null && t.args ? `<pre class="toolargs mono">${esc(t.args)}</pre>` : ''}
      </div>
      ${time}
      ${kids}
    </div>`;
    // The transcript affordance remains a sibling of its row because the row itself is a button.
    // UI inspection belongs to the device preview and is rendered once for the selected step.
    const affordances = llmCall ? txOpenBtnHtml(llmIndex, `call ${Number(llmIndex) + 1}`) : '';
    return affordances ? `<div class="steprow${isDecision ? ' decision' : ''}">${row}${affordances}</div>` : row;
  };

  const renderTimeline = () => {
    const groups = groupTrace();
    const failureSummary = renderFailureSummary(groups);
    const selfHealSummary = renderSelfHealSummary(groups);
    const runFailed = ['failed', 'error'].indexOf(String((D.meta && D.meta.status) || '').toLowerCase()) >= 0;
    const failureAnchor = runFailed ? D.trace[failureAnchorIndex()] : null;
    const failureGroup = failureAnchor && groups.find((g) => g.header === failureAnchor || g.items.indexOf(failureAnchor) >= 0);
    const healedGroup = groups.find((g) => g.header && g.header.selfHeal);
    const selfHealAnchor = healedGroup && (healedGroup.items.find((t) => t.selfHealSource)
      || (healedGroup.retryAt.length ? healedGroup.items[Math.max(0, healedGroup.retryAt[0] - 1)] : healedGroup.items[0])
      || healedGroup.header);
    const streams = sessionEvents(D) || [];
    tlEventByKey.clear();
    // Same lifetime as tlEventByKey: the rows these keys index are re-rendered from scratch here,
    // and fillLazyBody mints a fresh key for every attachment row it fills. Without the clear the
    // map keeps one entry per attachment row per render for the life of the tab. Safe here because
    // every lookup comes from a data-attach button in the DOM this render is about to replace.
    attachRefByKey.clear();
    const events = streamEvents();
    const offeredKinds = offeredTimelineEventKinds(); const selectedKinds = selectedOfferedEventKinds().length;
    const kindCounts = Object.fromEntries(offeredKinds.map((kind) => [kind, kind === 'crash' ? crashStreamRowCount() : D.trace.filter((t) => !t.objective && !t.terminal && stepCat(t) === kind).length]));
    const eventChooser = `<details class="streamselect eventselect" data-eventselect${st.tlEventMenuOpen ? ' open' : ''}><summary aria-label="Events, ${selectedKinds} of ${offeredKinds.length} selected">${TIMELINE_FILTER_ICON_SVG}<span>Events</span><span class="streamselectcount">${selectedKinds}/${offeredKinds.length}</span></summary><div class="streammenu"><div class="streammenuhead"><span>Events · ${selectedKinds}/${offeredKinds.length}</span><span class="streammenuactions"><button type="button" data-tlkinds="all">All</button><button type="button" data-tlkinds="none">None</button></span></div>${offeredKinds.map((kind) => { const meta = timelineEventKindMeta[kind]; return `<label class="streamoption" style="--stream-color:${meta.color}"><input type="checkbox" data-tlkind="${kind}"${st.tlEventKinds.indexOf(kind) >= 0 ? ' checked' : ''}><span class="streamoptiondot" aria-hidden="true"></span><span class="streamname">${meta.label}</span><span class="streamcount">${kindCounts[kind]}</span>${TIMELINE_CHECK_ICON_SVG}</label>`; }).join('')}</div></details>`;
    const streamChooser = streams.length ? `<details class="streamselect" data-streamselect${st.tlMenuOpen ? ' open' : ''}><summary aria-label="Streams, ${st.tlStreams.length} of ${streams.length} selected">${TIMELINE_FILTER_ICON_SVG}<span>Streams</span><span class="streamselectcount">${st.tlStreams.length}/${streams.length}</span></summary><div class="streammenu"><div class="streammenuhead"><span>Event streams · ${st.tlStreams.length}/${streams.length}</span><span class="streammenuactions"><button type="button" data-tlstreams="all">All</button><button type="button" data-tlstreams="none">None</button></span></div>${streams.map((stream, i) => `<label class="streamoption" style="--stream-color:${streamColor(i)}" title="${esc(stream.name)}"><input type="checkbox" data-tlstream="${i}"${st.tlStreams.indexOf(i) >= 0 ? ' checked' : ''}><span class="streamoptiondot" aria-hidden="true"></span><span class="streamname">${esc(streamDisplayName(stream.name))}</span><span class="streamcount">${stream.total || (stream.events || []).length}</span>${TIMELINE_CHECK_ICON_SVG}</label>`).join('')}</div></details>` : '';
    const outcome = indexOutcome(D);
    const outcomeLabel = outcome === 'failed' && failureGroup && failureGroup.header
      ? (failureGroup.header.setup ? 'failed device setup' : failureGroup.header.trailhead ? 'failed trailhead' : `failed step ${failureGroup.num}`)
      : indexOutcomeLabel(outcome);
    const failureStepToken = failureGroup && failureGroup.header && failureGroup.header.setup ? 'DEVICE SETUP' : failureGroup && failureGroup.header && failureGroup.header.trailhead ? 'TRAILHEAD' : failureGroup ? `STEP ${failureGroup.num}` : 'ERROR';
    const selfHealStepToken = healedGroup && healedGroup.header && healedGroup.header.trailhead ? 'TRAILHEAD' : healedGroup ? `STEP ${healedGroup.num}` : 'RECOVERY';
    const outcomeControl = outcome === 'failed' && failureAnchor
      ? `<button type="button" class="statusjump failedjump" data-failure-step="${esc(failureAnchor.i)}" title="Go to ${esc(outcomeLabel)}" aria-label="Go to ${esc(outcomeLabel)}"><span class="statusjumplabel">Failed</span><span class="statusjumptoken">${esc(failureStepToken)}</span></button>`
      : outcome === 'selfheal' && selfHealAnchor
      ? `<button type="button" class="statusjump selfhealjump" data-selfheal-step="${esc(selfHealAnchor.i)}" title="Go to self-healed ${esc(selfHealStepToken.toLowerCase())}" aria-label="Go to self-healed ${esc(selfHealStepToken.toLowerCase())}"><span class="statusjumplabel">Self-healed</span><span class="statusjumptoken">${esc(selfHealStepToken)}</span></button>`
      : `<span class="badge ${esc(outcome)}">${esc(outcome === 'passed' ? 'PASSED' : outcomeLabel)}</span>`;
    const controls = `<div class="timelinecontrols">${outcomeControl}${deviceLegendHtml()}<span class="timelinefilters">${eventChooser}${streamChooser}</span></div>`;
    // An event-only session (e.g. a run that failed before its first step) still gets its streams:
    // the chooser plus a flat stream list — there are no steps to bucket the events under.
    if (!D.trace.length) return `<div class="timeline-list">${controls}<div class="timelinescroll">${failureSummary}${selfHealSummary}<div class="empty">This run didn't emit any agent-task steps.</div>${streamGroupHtml(events)}</div></div>`;
    const buckets = eventBuckets(events);
    const withEvents = (t, child) => {
      const at = idxOf(t.i);
      return stepRowHtml(t, child) + streamGroupHtml(buckets[at] || [], t);
    };
    const hasSteps = groups.some((g) => g.header);
    let stepsHtml;
    if (!hasSteps) {
      stepsHtml = D.trace.map((t) => withEvents(t, false) + (t === failureAnchor ? failureSummary : '')).join('');
    } else {
      const anchorRow = failureAnchor;
      const groupsHtml = (phaseGroups) => phaseGroups.map((g) => {
        // The header dot reports the OBJECTIVE's outcome (from its Complete bookend), not the worst
        // row inside it: an assertion poll can fail and recover, and a trailhead's internal retry
        // loops can fail rows inside a step that succeeded. For a failed run whose failing step has
        // no failed Complete bookend (a crash), the step holding the failure anchor is still failed.
        // A recovery attempt is only a self-heal when the run ultimately succeeds. Failed runs can
        // carry the same retry metadata, but their affected step and tool rows remain failed/red.
        const selfHealed = outcome === 'selfheal' && !!(g.header && g.header.selfHeal);
        const failed = !selfHealed && (g.header ? (!g.header.ok || (runFailed && g.items.indexOf(anchorRow) >= 0)) : g.items.some((t) => !t.ok));
        const isTrailhead = g.header && g.header.trailhead;
        // The header's count keeps tool-call semantics (LLM-turn rows render below but are calls,
        // not device actions — same split the WASM header's "N tools" subtitle makes).
        const actionCount = g.items.reduce((n, t) => n + rowToolCallCount(t), 0);
        const durationMs = g.items.reduce((ms, t) => ms + (t.ms || 0), 0);
        const mood = selfHealed ? 'selfheal' : failed ? 'fail' : 'pass';
        // A step whose outcome the reader already accepts is noise in a long trail — collapse it so
        // what needs attention leads. groupOpen keeps an explicit toggle, and the selected step's
        // group, ahead of that default: the preview pane must never point into a hidden body.
        const leads = failed || selfHealed;
        const open = !g.header || groupOpen(g.header.i, leads);
        const status = [
          selfHealed ? 'Self-healed' : failed ? 'Failed' : 'Succeeded',
          actionCount ? `${actionCount} action${actionCount === 1 ? '' : 's'}` : '',
          fmtDur(durationMs),
        ].filter(Boolean).join(' · ');
        const hdr = g.header ? `<button type="button" class="grphdr${isTrailhead ? ' trailhead' : g.header.setup ? ' devicesetup' : ''}" data-group="${g.header.i}" aria-expanded="${open}" data-group-leads="${leads}">
            <span class="stepheaderrail"><span class="chip ${mood}">${g.header.setup ? 'DEVICE SETUP' : isTrailhead ? 'TRAILHEAD' : g.header.teardown ? 'TEARDOWN' : `STEP ${g.num}`}</span><span class="grpdisclosure">${STEP_DISCLOSURE_SVG}</span></span>
            <span class="lbl">${esc(g.header.label)}</span>
            <span class="grpstatus ${mood}">${STEP_STATUS_ICON_SVG[mood]}${esc(status)}</span>
          </button>` : '';
        const headerEvents = g.header ? streamGroupHtml(buckets[idxOf(g.header.i)] || [], g.header) : '';
        const inlineHeaderFailure = failureSummary && g === failureGroup && (!anchorRow || g.header === anchorRow) ? failureSummary : '';
        const inlineHeaderSelfHeal = selfHealSummary && g === healedGroup && selfHealAnchor === g.header ? selfHealSummary : '';
        const items = g.items.map((t, itemIndex) => `${g.retryAt.indexOf(itemIndex) >= 0 ? `<div class="retrydivider"><span>Retry ${g.retryAt.indexOf(itemIndex) + 1}</span></div>` : ''}${withEvents(t, hasSteps)}${failureSummary && g === failureGroup && t === anchorRow ? failureSummary : ''}${selfHealSummary && g === healedGroup && t === selfHealAnchor ? selfHealSummary : ''}`).join('');
        // Collapsed bodies stay in the document and hide, the way the phase sections do: playback
        // paints the moving selection in place, and it has to find the row it is moving to.
        return `<div class="stepgroup${selfHealed ? ' selfhealed' : failed ? ' failed' : ''}">${hdr}<div class="stepgroupbody"${open ? '' : ' hidden'}>${headerEvents}${inlineHeaderFailure}${inlineHeaderSelfHeal}${items}</div></div>`;
      }).join('');
      // The run's device setup (`--setup`, a lane's `execution.setupTools`) runs before the trailhead
      // and is not part of the trail: its own phase above the trailhead, never a numbered step.
      const deviceSetupGroups = groups.filter((g) => g.header && g.header.setup);
      const trailheadGroups = groups.filter((g) => g.header && g.header.trailhead);
      // The trailhead's teardown runs after the verdict: its own phase, never a numbered step.
      const teardownGroups = groups.filter((g) => g.header && g.header.teardown);
      const trailGroups = groups.filter((g) => !g.header || (!g.header.trailhead && !g.header.teardown && !g.header.setup));
      const trailStepCount = trailGroups.filter((g) => g.header).length;
      // The steps a failure cut off. Nothing in the logs records them — a step that never started
      // emitted no objective — so the timeline used to just stop, taking with it the "which stage
      // did it die in?" read that the remaining steps give a triager. Only for a failed run: a
      // passing run has no missing tail, and a shorter declared list than what ran means the run
      // didn't come from this YAML.
      const skippedSteps = (() => {
        if (!runFailed) return [];
        const declared = declaredTrailSteps(D.originalYaml);
        const ran = trailGroups.filter((g) => g.header);
        if (declared.length <= ran.length) return [];
        // Trust the tail only when the head lines up. A declared list that disagrees with what
        // actually ran is a YAML we misread, and inventing step numbers beats showing none.
        const key = (s) => String(s == null ? '' : s).replace(/\s+/g, ' ').trim().toLowerCase().slice(0, 40);
        if (ran.some((g, i) => key(g.header.label) !== key(declared[i]))) return [];
        return declared.slice(ran.length);
      })();
      // Deliberately inert: no data-group, no button, nothing to select. There is no trace row
      // behind these, so every affordance the timeline offers a step would dead-end.
      const skippedHtml = skippedSteps.map((label, i) => `<div class="stepgroup skipped">
          <div class="grphdr">
            <span class="stepheaderrail"><span class="chip skip">STEP ${trailStepCount + i + 1}</span></span>
            <span class="lbl">${esc(label)}</span>
            <span class="grpstatus skip">${STEP_STATUS_ICON_SVG.skip}Not run</span>
          </div>
        </div>`).join('');
      const phaseStats = (phaseGroups) => {
        const actions = phaseGroups.reduce((n, g) => n + g.items.reduce((m, t) => m + rowToolCallCount(t), 0), 0);
        const duration = phaseGroups.reduce((ms, g) => ms + g.items.reduce((sum, t) => sum + (t.ms || 0), 0), 0);
        return { actions: `${actions} action${actions === 1 ? '' : 's'}`, duration: duration ? fmtDur(duration) : '' };
      };
      const deviceSetupStats = phaseStats(deviceSetupGroups);
      // The same rule as each step's header: the objective's own outcome, or the failed run's
      // failure anchor inside it. A tool that fails a row and recovers did not fail setup.
      const deviceSetupFailed = deviceSetupGroups.some((g) => !g.header.ok || (runFailed && g.items.indexOf(failureAnchor) >= 0));
      const deviceSetupStatus = deviceSetupGroups.length
        ? `<span class="phasestatus ${deviceSetupFailed ? 'fail' : 'pass'}">${STEP_STATUS_ICON_SVG[deviceSetupFailed ? 'fail' : 'pass']}${deviceSetupFailed ? 'Failed' : 'Applied'}</span>`
        : '';
      const trailheadStats = phaseStats(trailheadGroups);
      const trailStats = phaseStats(trailGroups);
      const teardownStats = phaseStats(teardownGroups);
      // A failed teardown is a warning, not a failure: the trail's verdict stands either way.
      const teardownFailed = teardownGroups.some((g) => !g.header.ok || g.items.some((t) => t.ok === false));
      const teardownStatus = teardownGroups.length
        ? `<span class="phasestatus ${teardownFailed ? 'warn' : 'pass'}">${teardownFailed ? PHASE_WARNING_ICON_SVG : STEP_STATUS_ICON_SVG.pass}${teardownFailed ? 'Failed' : 'Clean'}</span>`
        : '';
      // After a chain of reuses, also name the session that ran the setup: its requests are in that session's capture.
      const setupDecisions = trailheadSetupDecisions(D);
      // A failed reuse outranks a successful one: it is the line a triager needs first.
      const setupKind = setupDecisions.some((d) => d.kind === 'reuseFailed') ? 'reuseFailed' : setupDecisions.some((d) => d.kind === 'reused') ? 'reused' : 'full';
      const trailheadStatus = setupDecisions.length
        ? `<span class="phasestatus ${setupKind === 'reuseFailed' ? 'fail' : setupKind}">${setupKind === 'reuseFailed' ? `${STEP_STATUS_ICON_SVG.fail}Reuse failed` : setupKind === 'reused' ? 'Reused' : 'Full setup'}</span>`
        : '';
      const setupDecisionsHtml = setupDecisions.length
        ? `<div class="setupdecisions">${setupDecisions.map((d) => `<div class="setupdecision ${d.kind}"><span class="setupdecisionverdict">${d.kind === 'full' ? 'Full setup' : `${d.kind === 'reuseFailed' ? 'Failed while reusing setup from' : 'Reused from'} <code>${esc(d.sessionId || 'the previous trail')}</code>${d.trailheadSessionId && d.trailheadSessionId !== d.sessionId ? `, first set up in <code>${esc(d.trailheadSessionId)}</code>` : ''}`}</span><span class="setupdecisiontool">${esc(d.tool)}</span>${d.reason ? `<span class="setupdecisionreason">${esc(d.reason)}</span>` : ''}${d.error ? `<span class="setupdecisionreason setupdecisionerror">${esc(d.error)}</span>` : ''}</div>`).join('')}</div>`
        : '';
      const phaseDisclosure = '<span class="phasedisclosure" aria-hidden="true"><svg class="phasechev" viewBox="0 0 16 16"><path d="m4 6 4 4 4-4" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"/></svg></span>';
      stepsHtml = `<div class="timelinephases">
        ${deviceSetupGroups.length ? `<section class="tlphase devicesetup" aria-labelledby="devicesetup-heading"><div class="tlphasehead"><button type="button" class="phasecontrol" data-phase="setup" aria-expanded="${st.deviceSetupOpen}">${phaseDisclosure}<span class="name" id="devicesetup-heading">Device setup</span>${deviceSetupStatus}<span class="desc">${deviceSetupStats.actions}</span>${deviceSetupStats.duration ? `<span class="phaseduration">${deviceSetupStats.duration}</span>` : ''}</button></div><div class="tlphasebody"${st.deviceSetupOpen ? '' : ' hidden'}><div class="steps">${groupsHtml(deviceSetupGroups)}</div></div></section>` : ''}
        ${trailheadGroups.length ? `<section class="tlphase trailhead" aria-labelledby="trailhead-heading"><div class="tlphasehead"><button type="button" class="phasecontrol" data-phase="trailhead" aria-expanded="${st.trailheadOpen}">${phaseDisclosure}<span class="name" id="trailhead-heading">Trailhead</span>${trailheadStatus}<span class="desc">${trailheadStats.actions}</span>${trailheadStats.duration ? `<span class="phaseduration">${trailheadStats.duration}</span>` : ''}</button></div><div class="tlphasebody"${st.trailheadOpen ? '' : ' hidden'}>${setupDecisionsHtml}<div class="steps">${groupsHtml(trailheadGroups)}</div></div></section>` : ''}
        ${trailGroups.length || skippedSteps.length ? `<section class="tlphase" aria-labelledby="trail-heading"><div class="tlphasehead"><button type="button" class="phasecontrol" data-phase="trail" aria-expanded="${st.trailOpen}">${phaseDisclosure}<span class="name" id="trail-heading">Trail</span><span class="counttoken">${trailStepCount}${skippedSteps.length ? `/${trailStepCount + skippedSteps.length}` : ''}</span><span class="desc">${trailStats.actions}</span>${trailStats.duration ? `<span class="phaseduration">${trailStats.duration}</span>` : ''}</button></div><div class="tlphasebody"${st.trailOpen ? '' : ' hidden'}><div class="steps">${groupsHtml(trailGroups)}${skippedHtml}</div></div></section>` : ''}
        ${teardownGroups.length ? `<section class="tlphase teardown" aria-labelledby="teardown-heading"><div class="tlphasehead"><button type="button" class="phasecontrol" data-phase="teardown" aria-expanded="${st.teardownOpen}">${phaseDisclosure}<span class="name" id="teardown-heading">Teardown</span>${teardownStatus}<span class="desc">${teardownStats.actions}</span>${teardownStats.duration ? `<span class="phaseduration">${teardownStats.duration}</span>` : ''}</button></div><div class="tlphasebody"${st.teardownOpen ? '' : ' hidden'}><div class="steps">${groupsHtml(teardownGroups)}</div></div></section>` : ''}
      </div>`;
    }
    const paneView = timelinePaneView(true);
    const cur = paneView.cur;
    return `<div class="tl">
      <div class="timeline-list">${controls}<div class="timelinescroll">${failureSummary && !failureGroup ? failureSummary : ''}${hasSteps ? stepsHtml : `<div class="steps">${stepsHtml}</div>`}</div></div>
      <div class="preview">
        <div class="devicecolumn hasinspect">
          <div class="deviceplayer${String((D.meta || {}).platform || '').toLowerCase() === 'ios' ? ' device-ios' : ''}${(paneView.clipAt != null || paneView.shot) ? '' : ' empty'}">
            ${paneView.pane}
          </div>
          <div class="previewactions">
            <button type="button" class="btn previewinspect" data-preview-inspect${paneView.inspectable ? ` data-inspect="${esc(cur.i)}"` : ' disabled'} title="${paneView.inspectable ? 'Inspect the selected step\'s UI hierarchy' : 'No UI hierarchy captured for this step'}" aria-label="${paneView.inspectable ? `Inspect UI for: ${esc(cur.label)}` : `Inspect UI unavailable for: ${esc(cur ? cur.label : '')}`}"><svg class="previewinspecticon" viewBox="0 0 16 16" aria-hidden="true"><circle cx="7" cy="7" r="4.5" fill="none" stroke="currentColor" stroke-width="1.5"/><path d="m10.5 10.5 3 3" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round"/></svg><span>Inspect UI</span></button>
          </div>
        </div>
      </div>
    </div>`;
  };

  // Counts come from uploader-written logs and land in HTML: a string passed through toLocaleString
  // unchanged, so anything that is not a finite number shows as a dash.
  const fmtN = (n) => { if (n == null) return '—'; const value = Number(n); return Number.isFinite(value) ? value.toLocaleString() : '—'; };
  const fmtCost = (c) => c == null ? '—' : formatUsd(c);
  const decisionOf = (r) => { if (r.kind === 'decision') return r.outcome || 'decision request'; const t = (r.response || []).find((p) => p.kind === 'tool'); return t ? t.tool : ((r.response || []).find((p) => p.kind === 'text') ? 'text reply' : r.label); };
  // The repo's canonical LLM identity: `<provider id>/<model id>` — the form `trailblaze config`
  // prints, the CLI's "Using LLM:" line uses, and workspace LLM config keys models under. A call
  // whose log carried no provider renders the bare model id (never a guessed prefix), and a call
  // with no model at all takes the table's em-dash convention.
  const llmModelLabel = (call) => {
    const model = call && call.model ? String(call.model) : '';
    if (!model || model === '?') return '—';
    const provider = call && call.provider ? String(call.provider) : '';
    return provider ? `${provider}/${model}` : model;
  };
  // Every distinct model a set of calls used, in first-use order. A session is usually one model,
  // but a mixed run (an agent step plus an MCP-sampling call, or a mid-run model switch) genuinely
  // uses several — printing one of them as "the session's model" would be a lie, so the totals card
  // lists what it finds and the per-request table stays the per-call source of truth.
  const llmModelsUsed = (calls) => {
    const seen = [];
    for (const call of calls || []) {
      const label = llmModelLabel(call);
      if (label !== '—' && seen.indexOf(label) < 0) seen.push(label);
    }
    return seen;
  };

  // One transcript message row for the LLM tab. Short messages (the objective, tool results) show
  // in full; long ones (the system prompt, per-turn screen-state dumps) collapse behind a
  // <details> expander so the transcript stays skimmable.
  const TX_COLLAPSE_CHARS = 600;
  const txRoleClass = (role) => role === 'user' ? 'user' : role === 'assistant' ? 'assistant' : role === 'answer' ? 'answer' : role === 'system' ? 'system' : 'tool';
  // Role word only — the tool name renders in its own span beside it (txMsgHtml), so the CSS
  // small-caps treatment can never mangle a camelCase tool name.
  const txRoleLabel = (m) => {
    const role = String(m.role || '');
    if (role === 'user') return 'Trailblaze';
    if (role === 'assistant') return 'Assistant';
    if (role === 'answer') return 'Answer';
    if (role === 'system') return 'System';
    if (role === 'tool_call' || role === 'tool_use') return 'Tool call';
    if (role === 'tool_result') return 'Tool result';
    // Legacy logs emit both tool calls AND results as bare `tool` turns (today's logger writes
    // tool_use/tool_result), so label them direction-neutrally rather than inverting a call into
    // its own consequence.
    if (role === 'tool' || role === 'function') return 'Tool';
    return role || 'Message';
  };
  // The transcript's two VOICES (the reason the layout is conversational at all): what the model
  // authored (assistant turns + the tool calls it chose) reads on the left with the --ai accent;
  // what our agent/harness supplied (user turns — objective, screen dumps, hints — and the tool
  // results the device reported back) reads on the right with the blue accent, chat-app style.
  // The system prompt is a quiet full-width preamble.
  const txVoice = (role) => role === 'assistant' || role === 'tool_call' || role === 'tool_use' ? 'llm'
    : role === 'answer' ? 'decision'
    : role === 'system' ? 'sys' : 'user';
  const txAvatar = (m) => {
    const role = String(m.role || '');
    const voice = txVoice(role);
    const glyph = voice === 'llm' ? 'AI' : voice === 'decision' ? '✓' : role === 'system' ? 'S' : role === 'user' ? 'T' : '⚙';
    return `<span class="txavatar ${voice}" aria-hidden="true">${glyph}</span>`;
  };
  const txMsgHtml = (m) => {
    const role = String(m.role || '');
    const voice = txVoice(role);
    const isResult = role === 'tool' || role === 'function' || role === 'tool_result';
    // Tool calls render exactly like a trail-file tool entry; tool results get the logger's
    // markdown envelope parsed away (clean body + a "raw" expander for the verbatim text);
    // everything else shows the raw message text.
    let text; let raw = null;
    if (isResult) {
      const display = transcriptToolResultDisplay(m);
      text = display ? display.text : String(m.text == null ? '' : m.text);
      raw = display ? display.raw : null;
    } else {
      const yaml = transcriptToolCallYaml(m);
      text = yaml != null ? yaml : String(m.text == null ? '' : m.text);
    }
    // The tool name rides in its own untransformed span — the role word is small-caps styled, but
    // a camelCase tool name must read exactly as authored (never uppercased).
    const roleTag = `${txAvatar(m)}<span class="txrole ${txRoleClass(role)}">${esc(txRoleLabel(m))}</span>${m.toolName ? `<span class="txtool mono">${esc(String(m.toolName))}</span>` : ''}`;
    // User prompts and tool results are both Trailblaze-authored turns. Keep their identity on the
    // right in both the compact header and the expanded <summary>; otherwise long messages snap the
    // avatar back beside the character count when their disclosure opens.
    const authoredClass = voice === 'user' ? ' user-authored' : '';
    const rawHtml = raw != null ? `<details class="txraw"><summary>raw</summary><pre class="txbody">${esc(raw)}</pre></details>` : '';
    if (text.length <= TX_COLLAPSE_CHARS) return `<div class="txmsg voice-${voice}"><div class="txhead${authoredClass}">${roleTag}</div><pre class="txbody">${esc(text)}</pre>${rawHtml}</div>`;
    return `<details class="txmsg voice-${voice}"><summary class="${authoredClass.trim()}">${roleTag}<span class="txpeek">${esc(text.slice(0, 140))}…</span><span class="txlen">${fmtN(text.length)} chars</span></summary><pre class="txbody">${esc(text)}</pre>${rawHtml}</details>`;
  };
  // The transcript conversation for one call: role-labeled messages in request order, or the
  // pending/failed/empty note. Reused on the async refresh after gz inflation lands.
  const txConversationHtml = (callIndex) => {
    const tx = sessionTranscripts(D);
    if (!tx && !D.llmMessagesGz) return `<div class="txnote">No transcript was captured for this run (older report payload).</div>`;
    const messages = transcriptCallMessages(tx, callIndex);
    const note = messages ? (messages.length ? null : 'No transcript captured for this call.')
      : transcriptInflater.inflight.has(D) ? 'Decompressing transcript…'
      : 'Could not decompress the transcript (requires DecompressionStream support).';
    return note ? `<div class="txnote">${esc(note)}</div>` : messages.map(txMsgHtml).join('');
  };

  // Resolve every LLM call back to the authored step containing its trace row. This one mapping
  // drives the transcript header, context rail, screenshot, and navigation so they cannot drift
  // into showing different steps.
  const txCallMap = () => traceModel().callMap;

  const txCallContext = (callIndex) => {
    const map = txCallMap();
    const mapped = map.byCall[callIndex];
    const group = mapped && mapped.group;
    const row = mapped && mapped.row;
    const stepAt = group ? map.stepIndexByGroup.get(group) ?? -1 : -1;
    const outcome = indexOutcome(D);
    const runFailed = outcome === 'failed';
    const anchor = runFailed ? D.trace[failureAnchorIndex()] : null;
    const anchorGroup = anchor ? traceModel().groupByRow.get(anchor) || null : null;
    const selfHealed = outcome === 'selfheal' && !!(group && group.header && group.header.selfHeal);
    const failed = !selfHealed && !!(runFailed && group && anchorGroup && group.header === anchorGroup.header);
    const rows = group ? [group.header].concat(group.items).filter(Boolean) : [];
    const rowAt = row ? rows.indexOf(row) : rows.length - 1;
    const preceding = rows.slice(0, Math.max(0, rowAt) + 1).reverse();
    const errorRow = preceding.find((item) => item && item.ok === false && item.err)
      || rows.find((item) => item && item.ok === false && item.err)
      || (group && group.header && group.header.selfHealError ? group.header : null);
    const parsed = parseFailure(errorRow && (errorRow.err || errorRow.selfHealError));
    const stepToken = group && group.header && group.header.setup ? 'DEVICE SETUP'
      : group && group.header && group.header.trailhead ? 'TRAILHEAD'
      : group && group.num ? `STEP ${group.num}` : 'UNSCOPED';
    // A legacy/unscoped call has no authored step outcome to report. Avoid presenting that missing
    // relationship as a passed step: the transcript still opens, but only scoped calls get a
    // semantic outcome token.
    const scoped = !!(group && group.header);
    const passed = scoped && outcome === 'passed';
    const status = failed ? 'failed' : selfHealed ? 'selfheal' : passed ? 'passed' : 'neutral';
    const statusLabel = failed ? 'FAILED' : selfHealed ? 'SELF-HEALED' : passed ? 'PASSED' : '';
    // Most exported runs use the session recording as their canonical visual record rather than
    // attaching a standalone screenshot to every LLM row. Resolve the call onto the same run clock
    // the timeline preview uses, so opening a transcript shows the recording at exactly this call
    // rather than an older fallback screenshot (or an empty rail).
    const video = row ? tlVideo() : null;
    const clock = video && row ? stepClockMs(row.i) : null;
    // The call's own row picks the recording: the timeline selection may sit on another device's step.
    const clipAt = clock != null ? tlClipTimeAt(clock, row.i) : null;
    const clip = clipAt != null ? tlClip(row.i, clock) : null;
    return {
      map, group, row, stepAt, status, statusLabel, stepToken,
      title: group && group.header ? group.header.label : 'LLM call',
      shot: row ? shotForStep(row.i) : null,
      video, clip, clipAt,
      errorRow, parsed,
    };
  };

  const txContextHtml = (callIndex) => {
    const context = txCallContext(callIndex);
    // The recording, paused on this call's instant (wireTranscriptScreen seeks it); a step the
    // recording can't place shows its screenshot instead.
    const shot = context.clip
      ? `<div class="txscreenframe"><video class="txscreenvideo" muted playsinline preload="auto" disablepictureinpicture tabindex="-1" aria-label="Screen at ${esc(context.stepToken.toLowerCase())}, call ${callIndex + 1}" src="${esc(context.clip.url)}"></video></div>`
      : context.shot
      ? `<div class="txscreenframe"><img src="${esc(context.shot)}" alt="Screen at ${esc(context.stepToken.toLowerCase())}, call ${callIndex + 1}"></div>`
      : `<div class="txscreenempty"><span>Screen unavailable</span><small>No frame was captured near this call.</small></div>`;
    const failure = context.parsed ? `<section class="txfailure ${esc(context.status)}">
      <span class="txcontextlabel">${context.status === 'selfheal' ? 'Recovered failure' : 'What failed'}</span>
      <strong>${esc(failureCauseName(context.parsed))}</strong>
      ${context.errorRow && context.errorRow.label ? `<span class="txfailuretool mono">${esc(context.errorRow.label)}</span>` : ''}
      <p>${esc(context.parsed.message)}</p>
    </section>` : '';
    return `<aside class="txcontext" aria-label="Current screen and step context">
      <section class="txstepcontext">
        <div class="txcontexttokens"><span class="txsteptoken">${esc(context.stepToken)}</span>${context.statusLabel ? `<span class="txstatustoken ${esc(context.status)}">${esc(context.statusLabel)}</span>` : ''}</div>
        <h2>${esc(context.title)}</h2>
      </section>
      ${shot}
      ${failure}
    </aside>`;
  };

  const txWorkspaceHtml = (callIndex) => `<div class="txworkspace">
    ${txContextHtml(callIndex)}
    <main class="txconversation" aria-label="Transcript for call ${callIndex + 1}"><div class="txconversationinner">${txConversationHtml(callIndex)}</div></main>
  </div>`;

  const viewPage = (title, meta, body, className = '') => `<section class="viewpage${className ? ` ${className}` : ''}">
    <div class="viewhead"><h2 class="viewtitle">${esc(title)}</h2>${meta ? `<span class="viewmeta">${esc(meta)}</span>` : ''}</div>
    <div class="viewbody">${body}</div>
  </section>`;

  const renderLlm = () => {
    if (!D.llm.length) return viewPage('LLM', '', `<div class="empty">This run has no LLM request logs.</div>`);
    const totals = D.llm.reduce((a, r) => ({ i: a.i + (r.inputTokens || 0), o: a.o + (r.outputTokens || 0), c: a.c + (r.totalCost || 0), k: a.k + (r.cacheReadTokens || 0), d: a.d + (r.durationMs || 0), pc: a.pc + (r.promptCost || 0), oc: a.oc + (r.completionCost || 0), s: a.s + (r.cacheSavings || 0) }), { i: 0, o: 0, c: 0, k: 0, d: 0, pc: 0, oc: 0, s: 0 });
    const haveCosts = D.llm.some((r) => r.promptCost != null || r.completionCost != null);
    // Which model(s) produced this session's calls and cost. Listed rather than reduced to one:
    // a mixed run genuinely uses several, and the per-request table ties each cost to its model.
    const modelsUsed = llmModelsUsed(D.llm);
    // Group calls by the objective they ran under (the trace's llm-stamped rows sit inside their
    // objective's step, so one trace walk recovers the mapping). "Request 12345" alone isn't
    // actionable; "which objective burned the budget" is — a deliberate improvement over the WASM
    // report's flat request list. Old payloads without stamped trace rows keep the flat list.
    const objectiveByCall = txCallMap().byCall.map((mapped) => mapped && mapped.group && mapped.group.header);
    const callGroups: Array<{ objective: any; calls: number[] }> = [];
    D.llm.forEach((_, i) => {
      const objective = objectiveByCall[i];
      const last = callGroups[callGroups.length - 1];
      if (last && last.objective === objective) last.calls.push(i);
      else callGroups.push({ objective, calls: [i] });
    });
    const grouped = callGroups.some((g) => g.objective != null);
    const groupLabel = (g) => g.objective ? String(g.objective.label || 'Step') : 'Run';
    // Per-objective subtotals on the header row — the budget question the grouping exists for.
    const groupMeta = (g) => {
      const calls = g.calls.map((i) => D.llm[i]);
      const tin = calls.reduce((n, c) => n + (c.inputTokens || 0), 0);
      const tout = calls.reduce((n, c) => n + (c.outputTokens || 0), 0);
      const cost = llmCostTotal(calls);
      return `${g.calls.length} call${g.calls.length === 1 ? '' : 's'} · in ${fmtN(tin)} · out ${fmtN(tout)}${cost != null ? ` · ${fmtCost(cost)}` : ''}`;
    };
    // Input-token composition: aggregate the per-call comp numbers into the "what takes up space
    // in the context window" breakdown, mirroring computeUsageSummary's aggregation over the
    // requests that carry a breakdown.
    const comps = D.llm.map((call) => call.comp).filter((c) => c);
    const agg = comps.reduce((a, c) => a
      ? { system: a.system + (c.system || 0), user: a.user + (c.user || 0), tools: a.tools + (c.tools || 0), images: a.images + (c.images || 0), systemCount: a.systemCount + (c.systemCount || 0), userCount: a.userCount + (c.userCount || 0), toolsCount: a.toolsCount + (c.toolsCount || 0), imagesCount: a.imagesCount + (c.imagesCount || 0) }
      : { system: c.system || 0, user: c.user || 0, tools: c.tools || 0, images: c.images || 0, systemCount: c.systemCount || 0, userCount: c.userCount || 0, toolsCount: c.toolsCount || 0, imagesCount: c.imagesCount || 0 }, null);
    const breakdown = agg ? (() => {
      const total = agg.system + agg.user + agg.tools + agg.images;
      const segs = [
        { label: 'System prompts', v: agg.system, count: `${fmtN(agg.systemCount)} message${agg.systemCount === 1 ? '' : 's'}`, color: 'var(--run)' },
        { label: 'User prompts', v: agg.user, count: `${fmtN(agg.userCount)} message${agg.userCount === 1 ? '' : 's'}`, color: 'var(--pass)' },
        { label: 'Tool descriptors', v: agg.tools, count: `${fmtN(agg.toolsCount)} tool${agg.toolsCount === 1 ? '' : 's'}`, color: 'var(--event)' },
        ...(agg.imagesCount > 0 ? [{ label: 'Images', v: agg.images, count: `${fmtN(agg.imagesCount)} image${agg.imagesCount === 1 ? '' : 's'}`, color: 'var(--amber)' }] : []),
      ];
      const pct = (v) => total > 0 ? `${Math.round((v / total) * 1000) / 10}%` : '0%';
      return `<div class="card llmbreak"><div style="font-size:12px;font-weight: var(--font-weight-emphasis);color:var(--sub)">Input token breakdown · estimated split of the reported input tokens</div>
        <div class="llmbreakbar" aria-hidden="true">${segs.filter((s) => s.v > 0).map((s) => `<span style="width:${total > 0 ? (s.v / total) * 100 : 0}%;background:${s.color}"></span>`).join('')}</div>
        ${segs.map((s) => `<div class="llmbreakcat"><span class="llmbreakdot" style="background:${s.color}"></span><span class="llmbreaklabel">${esc(s.label)}</span><span class="llmbreaktokens">${fmtN(s.v)}</span><span class="llmbreakpct">${pct(s.v)}</span><span class="llmbreakcount">${esc(s.count)}</span></div>`).join('')}
        <div class="llmbreaktotal">${fmtN(total)} input tokens · aggregated across ${comps.length === D.llm.length ? `all ${D.llm.length}` : `${comps.length} of ${D.llm.length}`} request${D.llm.length === 1 ? '' : 's'}</div>
        <div class="llmbreaknote">These four categories are measured; conversation history and the per-turn screen state after the first are not, and their tokens are distributed across the categories so the split sums to the reported total. A category growing across a run can therefore be history growing, not that category.</div></div>`;
    })() : '';
    // Per-request table mirroring the WASM report's Per-Request Details columns, grouped by
    // objective (full-width group rows with per-objective subtotals). This is the tab's ONLY
    // per-call surface — activating a row (or its chat button) opens the transcript lightbox,
    // which is the detail view; there is no master list or inline detail pane. Numbering stays
    // global across groups so `?llm=N` deep links are stable. A call with no composition shows
    // em-dashes (never zeros); the Images cell is an em-dash when no images were sent.
    // Tag each row by kind only when decisions are in the list; an LLM-only run reads as before.
    const tagKinds = D.llm.some((c) => c.kind === 'decision');
    const tableRowHtml = (call, i, inGroup = false) => {
      const c = call.comp;
      const decision = call.kind === 'decision';
      const chip = decision ? '<span class="decisionchip">Decision</span>' : tagKinds ? '<span class="llmchip">LLM</span>' : '';
      return `<tr class="llmrow${i === st.llmSel ? ' sel' : ''}${inGroup ? ' grouped' : ''}${decision ? ' decision' : ''}" data-llm="${i}" tabindex="0"${i === st.llmSel ? ' aria-current="true"' : ''}>
        <td class="llmreq">${i + 1}. ${chip}${esc(decisionOf(call))}</td>
        <td class="llmmodel mono" title="${esc(llmModelLabel(call))}">${esc(llmModelLabel(call))}</td>
        <td class="num">${c ? fmtN(c.system) : '—'}</td>
        <td class="num">${c ? fmtN(c.user) : '—'}</td>
        <td class="num">${c ? fmtN(c.tools) : '—'}</td>
        <td class="num">${c && c.imagesCount > 0 ? fmtN(c.images) : '—'}</td>
        <td class="num"><span style="font-weight: var(--font-weight-emphasis)">${fmtN(call.inputTokens)}</span>${call.cacheReadTokens ? `<span class="llmcached">${fmtN(call.cacheReadTokens)} cached</span>` : ''}</td>
        <td class="num">${fmtN(call.outputTokens)}</td>
        <td class="txcell">${txOpenBtnHtml(i, `call ${i + 1}`)}</td>
        <td class="num">${call.totalCost != null ? fmtCost(call.totalCost) : '—'}</td>
      </tr>`;
    };
    // Grouping is rendered as containment, not just a divider: each objective is its own <tbody>
    // carrying a hairline rail, the header row bands the objective's prompt (wrapped to two lines,
    // never mid-word truncated — full text in the title), and its calls are inset so the nesting
    // reads at a glance. `.grouped` is what indents the Request cell.
    const tableRows = grouped
      ? callGroups.map((g) => `<tbody class="llmgroup"><tr class="llmgrouprow"><td colspan="10" title="${esc(groupLabel(g))}"><span class="lbl">${esc(groupLabel(g))}</span><span class="llmgroupmeta">${esc(groupMeta(g))}</span></td></tr>${g.calls.map((i) => tableRowHtml(D.llm[i], i, true)).join('')}</tbody>`).join('')
      : `<tbody>${D.llm.map((call, i) => tableRowHtml(call, i)).join('')}</tbody>`;
    // No "Input (Est)" column: the estimated split is folded to sum to the reported total, so an
    // estimate column always equals Input (LLM) — two columns agreeing by construction read as an
    // independent check that isn't happening. The per-category estimates stay (that's the split).
    // On a run with decisions: who answered each of the agent's requests, and everything spent
    // answering it. A decision runs inside the request it serves. One whose start falls inside an
    // LLM call's span was not confident and handed off, so it is charged to that call; any other
    // decision answered the request itself. The rows then add up to the session total. Absent on
    // a run without decisions, so other runs read as before.
    const split = (() => {
      if (!D.llm.some((c) => c.kind === 'decision')) return '';
      const kinds = { llm: D.llm.filter((c) => c.kind !== 'decision').map((c) => ({ own: c, tried: [] })), decision: [] };
      for (const c of D.llm) {
        if (c.kind !== 'decision') continue;
        const home = c.startedAt == null ? null : kinds.llm.find((r) => r.own.startedAt != null && r.own.startedAt <= c.startedAt && c.startedAt <= r.own.startedAt + (r.own.durationMs || 0));
        if (home) home.tried.push(c); else kinds.decision.push({ own: c, tried: [] });
      }
      const costOf = (r) => [r.own, ...r.tried].reduce((a, c) => a + (c.totalCost || 0), 0);
      const usd = (c) => c == null ? '—' : `$${c.toFixed(4)}`;
      // What the agent waited: an LLM call's duration already spans the decision tried first.
      const avg = (rows, f) => rows.length ? rows.reduce((a, r) => a + f(r), 0) / rows.length : null;
      const avgCost = { llm: avg(kinds.llm, costOf), decision: avg(kinds.decision, costOf) };
      const avgTime = { llm: avg(kinds.llm, (r) => r.own.durationMs || 0), decision: avg(kinds.decision, (r) => r.own.durationMs || 0) };
      const row = (label, rows, cls) => {
        if (!rows.length) return '';
        const cost = rows.reduce((a, r) => a + costOf(r), 0);
        const t = avg(rows, (r) => r.own.durationMs || 0);
        return `<tr class="llmsplitrow${cls ? ` ${cls}` : ''}"><th scope="row">${esc(label)}</th><td class="num">${fmtN(rows.length)}</td><td class="num">${usd(cost)}</td><td class="num">${usd(cost / rows.length)}</td><td class="num">${fmtDur(Math.round(t)) || '—'}</td></tr>`;
      };
      const all = [...kinds.llm, ...kinds.decision];
      const total = all.reduce((a, r) => a + costOf(r), 0);
      const handedOff = kinds.llm.filter((r) => r.tried.length);
      const overhead = handedOff.reduce((a, r) => a + r.tried.reduce((b, c) => b + (c.totalCost || 0), 0), 0);
      const skipped = kinds.decision.length;
      const headline = avgCost.llm && avgCost.decision
        ? `A decision answered a request for ${usd(avgCost.decision)} in ${fmtDur(Math.round(avgTime.decision))}; the LLM took ${usd(avgCost.llm)} and ${fmtDur(Math.round(avgTime.llm))}${avgTime.decision ? ` (${Math.round(avgCost.llm / avgCost.decision)}× the cost, ${(avgTime.llm / avgTime.decision).toFixed(1)}× the time)` : ''}. ${fmtN(skipped)} of ${fmtN(all.length)} requests never reached the LLM.`
        : `${fmtN(skipped)} of ${fmtN(all.length)} requests never reached the LLM.`;
      const notes = [
        handedOff.length ? `The LLM row includes the decision tried first on ${fmtN(handedOff.length)} of its ${fmtN(kinds.llm.length)} requests (${usd(overhead)}); it was not confident enough, so it handed the request on.` : '',
      ].filter(Boolean);
      return `<div class="card llmsplit"><div style="font-size:12px;font-weight: var(--font-weight-emphasis);color:var(--sub)">Who answered the agent's requests</div>
        <div class="llmsplithead">${esc(headline)}</div>
        <table class="llmtable"><thead><tr><th>Answered by</th><th class="num">Requests</th><th class="num">Cost</th><th class="num">Cost per request</th><th class="num">Avg time</th></tr></thead><tbody>${row('LLM', kinds.llm, '')}${row('Decision', kinds.decision, 'decision')}<tr class="llmsplitrow total"><th scope="row">Total</th><td class="num">${fmtN(all.length)}</td><td class="num">${usd(total)}</td><td class="num">${all.length ? usd(total / all.length) : '—'}</td><td class="num"></td></tr></tbody></table>
        ${notes.map((n) => `<div class="llmbreaknote">${esc(n)}</div>`).join('')}</div>`;
    })();
    const table = `<div class="card llmtablewrap"><div style="font-size:12px;font-weight: var(--font-weight-emphasis);color:var(--sub)">Per-request details</div>
      <table class="llmtable${grouped ? ' grouped' : ''}"><thead><tr><th>Request</th><th>Model</th><th class="num">System</th><th class="num">User</th><th class="num">Tools</th><th class="num">Images</th><th class="num">Input (LLM)</th><th class="num">Output</th><th><span class="srlabel">Transcript</span></th><th class="num">Cost</th></tr></thead>${tableRows}</table></div>`;
    // Three stacked blocks: session totals, the context-window breakdown, and the per-request
    // table. Per-call detail lives in the transcript lightbox alone.
    return viewPage('LLM', `${D.llm.length} call${D.llm.length === 1 ? '' : 's'}`, `<div class="card"><div style="font-size:12px;font-weight: var(--font-weight-emphasis);color:var(--sub)">Session totals · ${D.llm.length} calls${(() => { const n = D.llm.filter((c) => c.kind === 'decision').length; return n ? ` (${fmtN(D.llm.length - n)} LLM, ${fmtN(n)} decision${n === 1 ? '' : 's'})` : ''; })()}</div>
        <div class="totals"><div><div class="n">${fmtN(totals.i)}</div><div class="t">input tokens</div></div>
        <div><div class="n">${fmtN(totals.o)}</div><div class="t">output tokens</div></div>
        <div><div class="n">${fmtCost(totals.c)}</div><div class="t">total cost</div></div>
        ${haveCosts ? `<div><div class="n">${fmtCost(totals.pc)}</div><div class="t">input cost</div></div>
        <div><div class="n">${fmtCost(totals.oc)}</div><div class="t">output cost</div></div>` : ''}
        ${totals.k ? `<div><div class="n">${fmtN(totals.k)} <span style="font-weight: var(--font-weight-emphasis);color:var(--sub)">(${Math.round((totals.k / (totals.i || 1)) * 100)}%)</span></div><div class="t">cached input</div></div>` : ''}
        ${totals.s > 0 ? `<div><div class="n">−${fmtCost(totals.s)}</div><div class="t">cache savings · ${fmtCost(totals.c + totals.s)} without cache</div></div>` : ''}
        ${totals.d ? `<div><div class="n">${(totals.d / D.llm.length / 1000).toFixed(1)}s</div><div class="t">avg response</div></div>` : ''}</div>
        ${modelsUsed.length ? `<div class="llmmodels"><span class="k">${modelsUsed.length === 1 ? 'Model' : `Models (${modelsUsed.length})`}</span>${modelsUsed.map((m) => `<span class="v mono">${esc(m)}</span>`).join('')}</div>` : ''}</div>${split}${breakdown}${table}`);
  };

  // Thumbnail width steps for the lightbox zoom control. The grid packs as many columns of the
  // selected width as fit (auto-fill), so stepping the width is what decides shots-per-row — and
  // a run with only a couple of screenshots keeps them thumbnail-sized instead of stretching them
  // across the whole page.
  const GAL_ZOOM_SIZES = [140, 190, 260, 360, 500];

  type LightboxEntry = { trace: TraceStep; group: ReportTraceGroup; kid?: TraceChild; kidIndex?: number };
  // A frame is a record's screenshot, or the recording's frame at its screenshot-less capture.
  const lightboxShotAvailable = (file) => captureShownIn(st.session, file);
  // How many steps have a Lightbox frame: the count on its nav entry, and whether the run has one.
  const countLightboxSteps = () => groupTrace().filter((group) => [group.header, ...group.items]
    .some((t) => t && (lightboxShotAvailable(captureShotFile(t))
      || (t.children || []).some((c) => lightboxShotAvailable(captureShotFile(c)))))).length;
  const lightboxCapturedAt = (entry: LightboxEntry): number | null => entry.kid
    ? (entry.kid.ts ?? entry.trace.ts ?? null)
    : (entry.trace.shotTs ?? entry.trace.ts ?? null);
  // Where a step's recording stretch starts: its first timed record.
  const lightboxStepStartMs = (group: ReportTraceGroup): number | null => {
    for (const row of [group.header, ...group.items]) if (row && row.ts != null) return row.ts;
    return null;
  };
  // A step's closing frames — one PER DEVICE, not one per step. A single step can act on more than
  // one device ("check that both screens show $25"), and keeping only the last frame would drop the
  // other device's evidence entirely. Single-device steps are unchanged: every row keys to the same
  // device, so exactly one frame survives.
  const lightboxStepFrames = (group: ReportTraceGroup): LightboxEntry[] => {
    const rows = [group.header, ...group.items].filter((row): row is TraceStep => Boolean(row));
    // Candidates span row captures AND folded-dispatch captures. A device whose work in this step
    // was batched into one folded row has its only frame on a child, so considering rows first and
    // children only as a whole-group fallback would drop that device.
    const candidates: LightboxEntry[] = rows.flatMap((trace) => [
      // Children first preserves the historical row preference when captures have no usable clock
      // (or the same instant). When their clocks differ, the comparison below decides truthfully.
      ...(trace.children || []).flatMap((kid, kidIndex) =>
        lightboxShotAvailable(captureShotFile(kid)) ? [{ trace, group, kid, kidIndex }] : []),
      ...(lightboxShotAvailable(captureShotFile(trace)) ? [{ trace, group }] : []),
    ]);
    // Establish the historical structural fallback first: the last candidate for each device.
    // Only a pair of observed clocks may override it; one missing clock says nothing about order.
    const last = new Map<string | null, LightboxEntry>();
    for (const entry of candidates) last.set(entry.trace.device || null, entry);
    for (const entry of candidates) {
      const device = entry.trace.device || null;
      const previous = last.get(device);
      const at = lightboxCapturedAt(entry);
      const previousAt = previous ? lightboxCapturedAt(previous) : null;
      // Some iOS tool batches keep the row's pre-action frame while a later folded child carries
      // the post-action screen. Structural row preference dropped that later state (for example,
      // the email after inputText). Prefer the observed capture clock; retain the old stable order
      // only when both sides distinguish themselves in time.
      if (!previous || (at != null && previousAt != null && at >= previousAt)) {
        last.set(device, entry);
      }
    }
    return candidates.filter((entry) => last.get(entry.trace.device || null) === entry);
  };
  // The one frame that stands for a step (the hover preview's target): its last screen, whichever
  // device that landed on.
  const lightboxStepFrame = (group: ReportTraceGroup): LightboxEntry | null => {
    const frames = lightboxStepFrames(group);
    let picked = frames.length ? frames[frames.length - 1] : null;
    for (const frame of frames) {
      const at = lightboxCapturedAt(frame);
      const pickedAt = picked ? lightboxCapturedAt(picked) : null;
      if (!picked || (at != null && pickedAt != null && at >= pickedAt)) picked = frame;
    }
    return picked;
  };

  // Screenshot lightbox: default to the final captured frame for each authored step so the view is
  // a concise visual summary. The optional expanded mode preserves access to every tool-level frame
  // — including each folded child dispatch's own capture, so a batched step's interactions are all
  // present (frames the row's fold would otherwise hide; duplicates within a row are skipped).
  const renderLightbox = () => {
    const entries: LightboxEntry[] = groupTrace().flatMap((group): LightboxEntry[] => {
      if (!st.lightboxAll) return lightboxStepFrames(group);
      const rows = [group.header, ...group.items].filter((row): row is TraceStep => Boolean(row));
      return rows.flatMap((trace) => {
        const own = captureShotFile(trace);
        const seen = new Set([own]);
        return [
          ...(lightboxShotAvailable(own) ? [{ trace, group }] : []),
          ...(trace.children || []).flatMap((c, k) => {
            const file = captureShotFile(c);
            if (!lightboxShotAvailable(file) || seen.has(file)) return [];
            seen.add(file);
            return [{ trace, group, kid: c, kidIndex: k }];
          }),
        ];
      });
    });
    // A wall of screenshots from two devices is unreadable unless every frame says which screen it
    // is. Each cell carries its device's name and lane color — the same lanes as the timeline — so
    // a step that captured both devices reads as two labeled frames rather than two similar shots.
    const galLanes = detailDevices(D.trace);
    const cells = entries.map((entry) => {
      const { trace, group, kid, kidIndex } = entry;
      const clip = shotClipMark(st.session, trace.i, kid ? kidIndex ?? null : null, lightboxStepStartMs(group), lightboxCapturedAt(entry));
      const trailhead = Boolean(group.header && group.header.trailhead);
      const token = group.header && group.header.setup ? 'DEVICE SETUP' : trailhead ? 'TRAILHEAD' : (group.num ? `STEP ${group.num}` : 'RUN');
      const label = (group.header && group.header.label) || trace.label;
      const tool = kid ? `${trace.label} · ${kid.label}` : (trace !== group.header ? trace.label : '');
      const file = captureShotFile(kid || trace);
      const lane = trace.device ? galLanes.indexOf(trace.device) : -1;
      const device = lane >= 0 ? trace.device : '';
      const alt = device ? `${label} on the ${device} device` : label;
      // The device name rides ABOVE the frame as a title bar, not below with the caption: reading
      // a screenshot happens top-down, and a label under the image arrives after you have already
      // tried to work out which screen you are looking at. Flush against the top edge so it reads
      // as this frame's header without covering any of the captured screen.
      const deviceBar = device
        ? `<div class="galdevbar" title="Captured on the ${esc(device)} device"><span class="galdevdot" aria-hidden="true"></span>${esc(device)}</div>`
        : '';
      // Clicking the cell opens its step in the Timeline, but the cell isn't a button: a button's
      // contents are presentational to a screen reader, and a playing still holds real controls.
      // The keyboard reaches that action through the caption instead (a click there bubbles here).
      return `<div class="galcell${lane >= 0 ? ` devlane devlane-${lane}` : ''}"${lane >= 0 ? ` style="--lane-color:${laneColor(lane)}"` : ''} data-lightbox-step="${trace.i}"${kid ? ` data-lightbox-kid="${kidIndex}"` : ''}>
        ${deviceBar}<div class="galshot" data-shot="${esc(file)}" data-shot-token="${esc(token)}" data-shot-label="${esc(label)}"${tool ? ` data-shot-tool="${esc(tool)}"` : ''}${device ? ` data-shot-device="${esc(device)}"` : ''}${clip ? clip.attrs : ''} role="button" tabindex="0" aria-label="${esc(alt)}"><img alt="${esc(alt)}" /></div>
        <div class="cap" role="button" tabindex="0" aria-label="Open in Timeline: ${esc(label)}${tool ? ` · ${esc(tool)}` : ''}">${((chip) => (clip ? `<span class="galcaphead">${chip}${shotClipHintHtml(clip)}</span>` : chip))(`<span class="galchip${trailhead ? ' trailhead' : ''}">${token}</span>`)}<span class="gallabel">${esc(label)}</span>${tool ? `<span class="galtool">${esc(tool)}</span>` : ''}</div>
      </div>`;
    }).join('');
    const zoom = `<div class="lightboxzoom" role="group" aria-label="Thumbnail size"><button type="button" class="lightboxzoombtn" data-gal-zoom="-1" aria-label="Smaller thumbnails" title="Smaller thumbnails"${st.lightboxZoom <= 0 ? ' disabled' : ''}>−</button><button type="button" class="lightboxzoombtn" data-gal-zoom="1" aria-label="Larger thumbnails" title="Larger thumbnails"${st.lightboxZoom >= GAL_ZOOM_SIZES.length - 1 ? ' disabled' : ''}>+</button></div>`;
    const toggle = `<div class="lightboxtoolbar"><button class="lightboxtoggle" type="button" role="switch" id="lightboxmode" aria-checked="${st.lightboxAll}"><span class="lightboxtoggletrack" aria-hidden="true"><span class="lightboxtogglethumb"></span></span><span>Show all</span></button>${deviceLegendHtml()}${zoom}</div>`;
    const meta = entries.length ? `${entries.length} ${st.lightboxAll ? 'screenshots' : `step frame${entries.length === 1 ? '' : 's'}`}` : '';
    return viewPage('Lightbox', meta, `${toggle}${cells ? `<div class="gal" style="--galsize:${GAL_ZOOM_SIZES[st.lightboxZoom]}px">${cells}</div>` : `<div class="empty">No screenshots captured for this run.</div>`}`, 'lightboxpage');
  };

  // Severity class for a logcat line. Reads the logcat level token (`E/Tag…` brief form or a
  // standalone `E` column in threadtime form), falling back to crash keywords. Heuristic, but
  // tighter than a bare letter match — used only for row coloring.
  const logLevelClass = (l) => {
    const m = l.match(/(?:^|\s)([VDIWEF])[\/\s]/);
    const lvl = m ? m[1] : '';
    if (lvl === 'E' || lvl === 'F' || /\b(FATAL|ANR)\b|Exception/.test(l)) return 'e';
    if (lvl === 'W' || /\bWARN\b/.test(l)) return 'w';
    return '';
  };

  // Empty-state note for a Logs tab whose payload may be compressed: nothing captured, still
  // decompressing, or inflation failed (the payload needs DecompressionStream support to inflate).
  const gzEmptyNote = (label, gz, missingNote) =>
    !gz ? missingNote
    : logsInflater.inflight.has(D) ? `Decompressing ${label}…`
    : `Could not decompress the ${label} (requires DecompressionStream support).`;

  // A multi-device session captured a log on each device, so the tab grows a device picker
  // (st.logDevice, a log's key), as the Video tab does for recordings. An unknown or unset pick is
  // the start device's log, which is also the only one a single-device run has.
  const deviceLogTabIndex = (logs) => {
    const k = st.logDevice != null ? logs.findIndex((entry) => entry.key === st.logDevice) : -1;
    return k >= 0 ? k : 0;
  };
  const renderDevice = () => {
    const logs = sessionDeviceLogs(D);
    const k = deviceLogTabIndex(logs);
    const { label, log: deviceLog, gz } = logs[k];
    const picker = logs.length > 1
      ? `<div class="vdevs" role="tablist" aria-label="Device">${logs.map((entry, i) => `<button class="btn dlogdev${i === k ? ' on' : ''}" role="tab" aria-selected="${i === k}" data-dlogdev="${i}" title="Show the ${esc(entry.label)} log">${esc(entry.label)}</button>`).join('')}</div>`
      : '';
    const title = logs.length > 1 ? `Device log · ${label}` : 'Device log';
    if (!deviceLog) {
      return viewPage(title, '', `${picker}<div class="empty">${gzEmptyNote('device log', gz, 'No device log captured.')}</div>`);
    }
    const lines = deviceLog.split('\n');
    const html = lines.map((l) => `<div class="ln ${logLevelClass(l)}">${esc(l)}</div>`).join('');
    return viewPage(title, `${lines.length} lines`, `${picker}
      <div class="lfilter" id="dlbar"><input id="dlq" type="search" placeholder="Filter log lines…" />
        <button class="evchip on" data-lvl="">All</button>
        <button class="evchip" data-lvl="w">Warn+</button>
        <button class="evchip" data-lvl="e">Errors</button>
        <span class="count" id="dlcount"></span></div>
      <div class="logpane" id="dlpane">${html}</div>`, 'logview');
  };

  // The Strings tab: every string the run's screens showed, each tied to its screenshots and box.
  // The model is built once per session payload and rebuilt when a live update changes what it
  // reads — the strings, the screenshot map, or the trace — whether by replacing an array or by
  // appending to it in place. The selection lives in `st` and is re-resolved against the chips on
  // every render, so hiding the selected string moves to the next one.
  const stringsModels = new WeakMap<object, { inputs: unknown[]; model: StringsModel }>();
  const sessionStringsModel = (): StringsModel => {
    const inputs = [D.visibleStrings, (D.visibleStrings || []).length, D.shots, Object.keys(D.shots || {}).length, D.trace, (D.trace || []).length];
    const prior = stringsModels.get(D);
    if (prior && prior.inputs.every((v, i) => v === inputs[i])) return prior.model;
    const shotSteps: Record<string, { step: number; kid: number | null }> = {};
    for (const t of D.trace || []) {
      if (t.screenshotFile && !shotSteps[t.screenshotFile]) shotSteps[t.screenshotFile] = { step: t.i, kid: null };
      // A capture with no screenshot is found by its id: on the dispatch whose span it fell in when
      // there is one, else on the row.
      (t.children || []).forEach((c, kid) => {
        if (c.screenshotFile && !shotSteps[c.screenshotFile]) shotSteps[c.screenshotFile] = { step: t.i, kid };
        for (const id of c.captureIds || []) if (!shotSteps[id]) shotSteps[id] = { step: t.i, kid };
      });
      for (const id of t.captureIds || []) if (!shotSteps[id]) shotSteps[id] = { step: t.i, kid: null };
    }
    const model = buildStringsModel(D.visibleStrings, D.shots, shotSteps);
    if (prior) Object.assign(st, (({ sel, screen, hit }) => ({ strSel: sel, strScreen: screen, strHit: hit }))(carryStringsSelection(prior.model, model, stringsState())));
    stringsModels.set(D, { inputs, model });
    return model;
  };
  const stringsState = () => ({ mode: st.strMode, sel: st.strSel, screen: st.strScreen, hit: st.strHit, kinds: st.strKinds, vis: st.strVis });
  // A capture with no screenshot shows the frame the run's recording has at that capture's time
  // (see run-report-strings-frames.ts). Frames are taken only when the tab needs them and kept for
  // the boot's life, keyed `<session>:<captureId>`: a data URL, or null when the recording can't
  // give one. A key that is absent while its capture has a recording
  // to come from is being taken.
  const stringFrames = new Map<string, string | null>();
  const stringFramesTaking = new Set<string>();
  let stringFramesLanded = 0;
  // Set once this boot is torn down: a frame still being taken then belongs to a report that is
  // gone, so it is dropped and repaints nothing.
  let stringFramesRetired = false;
  const stringFrameKey = (session: number, screen: StringsScreen) => `${session}:${screen.captureId}`;
  // A frame the session saved from its recording (captureFrameFile) is the still itself: it goes in
  // the cache on first ask, and the recording is never asked for it. It is there even when the
  // recording is too big to embed.
  const savedStill = (session: number, captureId: string | null | undefined): void => {
    if (!captureId) return;
    const key = `${session}:${captureId}`;
    if (stringFrames.has(key)) return;
    const src = safeImageSrc(((SESSIONS[session] || {}).shots || {})[captureFrameFile(captureId)]);
    if (src) stringFrames.set(key, src);
  };
  // A screen that folded several screenshot-less captures shows whichever of them has a saved frame.
  const savedScreenStill = (session: number, screen: StringsScreen): void => {
    const key = stringFrameKey(session, screen);
    if (stringFrames.has(key)) return;
    const shots = (SESSIONS[session] || {}).shots || {};
    for (const captureId of stillCaptureIds(screen)) {
      const src = safeImageSrc(shots[captureFrameFile(captureId)]);
      if (src) {
        stringFrames.set(key, src);
        return;
      }
    }
  };
  // The recording covering one of this screen's screenshot-less captures, and that capture's time:
  // the recording of the device the capture was taken on, whose window holds the time, taking the
  // first capture that has one. Which lane a device is on follows the Timeline's own rule.
  const clipCovering = (session: number, at: { step: number; kid: number | null } | null, atMs: number): { k: number; clip: VideoClip } | null =>
    clipCoveringOn(session, captureDevice((SESSIONS[session] || {}).trace || [], at), atMs);
  const clipCoveringOn = (session: number, device: string | null | undefined, atMs: number): { k: number; clip: VideoClip } | null => {
    if (device === undefined) return null;
    const trace = (SESSIONS[session] || {}).trace || [];
    const k = sessionClipIndexFor(session, device, device == null || firstTracedDevice(trace) === device, atMs);
    const clip = k >= 0 ? sessionClipAt(session, k) : null;
    return clip && atMs >= clip.startMs && atMs <= clip.endMs ? { k, clip } : null;
  };
  const stringFrameClip = (session: number, screen: StringsScreen): { k: number; clip: VideoClip; atMs: number } | null => {
    if (screen.shot || !screen.captureId) return null;
    for (const { atMs, at } of screen.frameTimes) {
      const found = clipCovering(session, at, atMs);
      if (found) return { ...found, atMs };
    }
    return null;
  };
  const stringFrameFor = (screen: StringsScreen): string | null | undefined => {
    savedScreenStill(st.session, screen);
    const key = stringFrameKey(st.session, screen);
    if (stringFrames.has(key)) return stringFrames.get(key)!;
    return stringFrameClip(st.session, screen) ? undefined : null;
  };
  // Every other surface that shows a capture's picture (Replay, Compare and its pixel diff, the
  // Lightbox and grids, the inspector) names a screenshot-less capture by its video-frame key
  // (captureShotFile) and gets the same still, from the same cache: taken on first ask, in batches
  // per recording, and repainted in when it lands. A capture's time is its strings line's when the
  // run kept one, else the call it fell in.
  type CaptureMoment = { atMs: number | null; at: { step: number; kid: number | null }; w?: number; h?: number; device?: string | null };
  const captureMomentsMemo = new WeakMap<object, { inputs: unknown[]; moments: Map<string, CaptureMoment> }>();
  const captureMoments = (session: number): Map<string, CaptureMoment> => {
    const s = SESSIONS[session];
    if (!s) return new Map();
    const inputs = [s.trace, (s.trace || []).length, s.visibleStrings, (s.visibleStrings || []).length];
    const prior = captureMomentsMemo.get(s);
    if (prior && prior.inputs.every((v, i) => v === inputs[i])) return prior.moments;
    const moments = new Map<string, CaptureMoment>();
    for (const t of s.trace || []) {
      (t.children || []).forEach((c, kid) => {
        for (const id of c.captureIds || []) if (!moments.has(id)) moments.set(id, { atMs: c.ts ?? t.ts ?? null, at: { step: t.i, kid } });
      });
      for (const id of t.captureIds || []) if (!moments.has(id)) moments.set(id, { atMs: t.ts ?? null, at: { step: t.i, kid: null } });
    }
    for (const line of s.visibleStrings || []) {
      const moment = line.captureId && !line.screenshot ? moments.get(line.captureId) : null;
      if (!moment) continue;
      const atMs = parseLogTimestamp(line.timestamp);
      if (atMs != null) moment.atMs = atMs;
      moment.w = line.deviceWidth;
      moment.h = line.deviceHeight;
    }
    // Each capture's device, once: the grids ask whether every capture has a picture on each render.
    for (const moment of moments.values()) moment.device = captureDevice(s.trace || [], moment.at);
    captureMomentsMemo.set(s, { inputs, moments });
    return moments;
  };
  const videoStillClip = (session: number, captureId: string): { k: number; clip: VideoClip; atMs: number; w?: number; h?: number } | null => {
    const moment = captureMoments(session).get(captureId);
    if (!moment || moment.atMs == null) return null;
    const found = clipCoveringOn(session, moment.device, moment.atMs);
    return found ? { ...found, atMs: moment.atMs, w: moment.w, h: moment.h } : null;
  };
  const videoStillAsks = new Map<string, Promise<string | null>>();
  let videoStillsQueued: Array<{ session: number; key: string; found: NonNullable<ReturnType<typeof videoStillClip>>; resolve: (src: string | null) => void }> = [];
  // One recording decodes at a time, as the pixel diff decodes one scene at a time.
  let videoStillQueue: Promise<unknown> = Promise.resolve();
  const takeQueuedVideoStills = () => {
    const batches = new Map<string, { clip: VideoClip; requests: FrameRequest[]; resolvers: Map<string, (src: string | null) => void> }>();
    for (const { session, key, found, resolve } of videoStillsQueued) {
      const id = `${session}|${found.k}`;
      const batch = batches.get(id) || { clip: found.clip, requests: [], resolvers: new Map() };
      batch.requests.push({ key, atMs: found.atMs, width: found.w, height: found.h });
      batch.resolvers.set(key, resolve);
      batches.set(id, batch);
    }
    videoStillsQueued = [];
    for (const { clip, requests, resolvers } of batches.values()) {
      videoStillQueue = videoStillQueue.then(() => grabClipFrames(clip, requests, (key, src) => {
        stringFramesTaking.delete(key);
        if (stringFramesRetired) return;
        stringFrames.set(key, src);
        stringFramesLanded++;
        resolvers.get(key)!(src);
      }));
    }
  };
  /** The recording's still for a screenshot-less capture, or null when its recording can't give one. */
  const takeVideoStill = (session: number, captureId: string): Promise<string | null> => {
    savedStill(session, captureId);
    const key = `${session}:${captureId}`;
    if (stringFrames.has(key)) return Promise.resolve(stringFrames.get(key)!);
    const asked = videoStillAsks.get(key);
    if (asked) return asked;
    const found = videoStillClip(session, captureId);
    if (!found) return Promise.resolve(null);
    const ask = new Promise<string | null>((resolve) => {
      if (!videoStillsQueued.length) setTimeout(takeQueuedVideoStills, 0);
      videoStillsQueued.push({ session, key, found, resolve });
    });
    stringFramesTaking.add(key);
    videoStillAsks.set(key, ask);
    return ask;
  };
  // A landed still repaints the page it was asked for, once per burst. Not a playing Replay: it
  // paints from the recording itself, and a re-render would restart it.
  let videoStillRepaint: ReturnType<typeof setTimeout> | null = null;
  const repaintForVideoStill = () => {
    if (videoStillRepaint != null || stringFramesRetired) return;
    videoStillRepaint = setTimeout(() => {
      videoStillRepaint = null;
      const replaying = onTrailTab() || (st.compareMode && st.cmpTab === 'replay');
      if (!stringFramesRetired && !replaying) render(true);
    }, 50);
  };
  /**
   * What a surface paints for a capture's picture in `session` now: the screenshot's source, or the
   * recording's still once taken. Null while the still is being taken, which asks for it and
   * repaints when it lands.
   */
  const captureSrcIn = (session: number, file: string | null | undefined): string | null => {
    const captureId = videoShotCaptureId(file);
    if (captureId == null) return file ? safeImageSrc(((SESSIONS[session] || {}).shots || {})[file]) || null : null;
    savedStill(session, captureId);
    const key = `${session}:${captureId}`;
    if (stringFrames.has(key)) return stringFrames.get(key) || null;
    // Repaint once the still is settled either way, so a failed one clears its placeholder. Not when
    // there was no recording to ask: nothing changed, and the repaint would ask again.
    void takeVideoStill(session, captureId).then(() => { if (stringFrames.has(key)) repaintForVideoStill(); });
    return null;
  };
  /** Whether a capture has a picture: a kept screenshot, or a recording covering its time that has not failed to give one. */
  const captureShownIn = (session: number, file: string | null | undefined): boolean => {
    const captureId = videoShotCaptureId(file);
    if (captureId == null) return Boolean(file && safeImageSrc(((SESSIONS[session] || {}).shots || {})[file]));
    savedStill(session, captureId);
    const key = `${session}:${captureId}`;
    if (stringFrames.has(key)) return stringFrames.get(key) != null;
    return videoStillClip(session, captureId) != null;
  };
  /** The picture's source for the pixel diff: waits for a still still being taken. */
  const captureSrcFor = async (session: number, file: string | null | undefined): Promise<string | null> => {
    const captureId = videoShotCaptureId(file);
    return captureId == null ? captureSrcIn(session, file) : takeVideoStill(session, captureId);
  };
  // Queue every frame this session's tab still lacks, the screen on show first, one batch per
  // recording. The tab repaints when the first frame lands and again when all have.
  const takeStringFrames = (model: StringsModel, shown: number | null) => {
    const session = st.session;
    const batches = new Map<number, { clip: VideoClip; requests: FrameRequest[] }>();
    const screens = [...model.screens].sort((a, b) => Number(b.id === shown) - Number(a.id === shown));
    for (const screen of screens) {
      savedScreenStill(session, screen);
      const key = stringFrameKey(session, screen);
      if (stringFrames.has(key) || stringFramesTaking.has(key)) continue;
      const found = stringFrameClip(session, screen);
      if (!found) continue;
      stringFramesTaking.add(key);
      const batch = batches.get(found.k) || { clip: found.clip, requests: [] };
      batch.requests.push({ key, atMs: found.atMs, width: screen.w, height: screen.h });
      batches.set(found.k, batch);
    }
    const repaint = () => { if (!stringFramesRetired && st.tab === 'strings' && st.session === session) render(true); };
    for (const { clip, requests } of batches.values()) {
      let first = true;
      void grabClipFrames(clip, requests, (key, src) => {
        if (stringFramesRetired) return;
        stringFrames.set(key, src);
        stringFramesTaking.delete(key);
        stringFramesLanded++;
        if (first) { first = false; repaint(); }
      }).then(repaint);
    }
  };
  // Each model's crops, worked out once, and their stylesheet mounted once in the page's head: the
  // tab re-renders on every click, and its screenshots can be megabytes of inline data URLs. A
  // frame landing from the recording gives its screen a source, so they're worked out again then.
  const stringCropsByModel = new WeakMap<StringsModel, StringCrops & { frames: number }>();
  let mountedCrops: StringCrops | null = null;
  const stringsCrops = (model: StringsModel): StringCrops & { mounted: boolean } => {
    let crops = stringCropsByModel.get(model);
    if (!crops || crops.frames !== stringFramesLanded) {
      crops = { ...stringCrops(model, (key) => safeImageSrc(D.shots[key]), stringFrameFor), frames: stringFramesLanded };
      stringCropsByModel.set(model, crops);
    }
    const head = typeof document !== 'undefined' ? document.head : null;
    if (!head) return { ...crops, mounted: false };
    if (mountedCrops !== crops) {
      let el = document.getElementById('strcrops');
      if (!el) {
        el = document.createElement('style');
        el.id = 'strcrops';
        head.appendChild(el);
      }
      el.textContent = crops.css;
      mountedCrops = crops;
    }
    return { ...crops, mounted: true };
  };
  // The stylesheet carries every screenshot of one run, so it goes as soon as the tab does: it
  // would otherwise pin a run the reader left, or the previous report in a shell that loads another.
  const unmountStringCrops = () => {
    const el = typeof document !== 'undefined' && document.getElementById ? document.getElementById('strcrops') : null;
    if (el) el.remove();
    mountedCrops = null;
  };
  const renderStrings = () => {
    const model = sessionStringsModel();
    const view = resolveStringsSelection(model, stringsState());
    st.strSel = view.sel; st.strScreen = view.screen; st.strHit = view.hit;
    const meta = `${model.captures} captures · ${model.screens.length} distinct screens · ${model.entries.length} distinct strings`;
    const shownScreen = view.mode === 'screen' ? view.screen : (view.sel != null ? (shownHits(model.entries[view.sel], view.vis)[view.hit] || {}).screen ?? null : null);
    takeStringFrames(model, shownScreen);
    return viewPage('Strings', meta, stringsTabHtml(model, view, st.strQ, (key) => safeImageSrc(D.shots[key]), esc, stringFrameFor, stringsCrops(model)), 'stringsview');
  };
  const wireStrings = () => {
    const list = document.getElementById('strlist');
    const input = document.getElementById('strq') as HTMLInputElement | null;
    const countEl = document.getElementById('strcount');
    // The text filter hides rows in place, like the log panes, so typing keeps focus.
    const applyQuery = () => {
      if (!list) return;
      const q = st.strQ.trim().toLowerCase();
      let shown = 0;
      const rows = Array.from(list.querySelectorAll<HTMLElement>('[data-str-id]'));
      for (const r of rows) {
        const on = !q || (r.dataset.strQ || '').indexOf(q) >= 0;
        r.style.display = on ? '' : 'none';
        if (on) shown++;
      }
      if (countEl) countEl.textContent = q ? `${shown} of ${rows.length}` : `${rows.length}`;
    };
    if (input) input.oninput = () => { st.strQ = input.value; applyQuery(); };
    applyQuery();
    const rerender = () => { render(true); };
    root.querySelectorAll<HTMLElement>('[data-str-kind]').forEach((el) => el.onclick = () => {
      const kind = el.dataset.strKind as StringKind;
      st.strKinds = { ...st.strKinds, [kind]: !st.strKinds[kind] };
      rerender();
    });
    root.querySelectorAll<HTMLElement>('[data-str-vis]').forEach((el) => el.onclick = () => {
      const vis = el.dataset.strVis as StringVisibility;
      if (vis === st.strVis) return;
      // Stay on the screen in view when the selected string still shows there.
      const model = sessionStringsModel();
      const sel = st.strSel != null ? model.entries[st.strSel] : null;
      const screenInView = sel ? shownHits(sel, st.strVis)[st.strHit]?.screen : undefined;
      st.strVis = vis;
      st.strHit = sel && screenInView != null ? Math.max(0, shownHits(sel, vis).findIndex((h) => h.screen === screenInView)) : 0;
      rerender();
    });
    root.querySelectorAll<HTMLElement>('[data-str-mode]').forEach((el) => el.onclick = () => {
      const mode = el.dataset.strMode === 'screen' ? 'screen' : 'string';
      if (mode === st.strMode) return;
      // Carry the reader's place across: the screen they were looking at, or its first string.
      const model = sessionStringsModel();
      const sel = st.strSel != null ? model.entries[st.strSel] : null;
      const inView = sel ? shownHits(sel, st.strVis)[st.strHit] : null;
      if (mode === 'screen' && inView) st.strScreen = inView.screen;
      st.strMode = mode;
      rerender();
    });
    root.querySelectorAll<HTMLElement>('.strlist [data-str-id], .strboxes [data-str-id]').forEach((el) => el.onclick = () => {
      const id = +el.dataset.strId;
      const model = sessionStringsModel();
      const prev = st.strSel != null ? model.entries[st.strSel] : null;
      const inView = prev ? shownHits(prev, st.strVis)[st.strHit] : null;
      const screenInView = inView ? inView.screen : null;
      st.strSel = id;
      st.strHit = 0;
      // A box names a string on the screen already in view, so stay on that screen.
      if (st.strMode === 'string' && screenInView != null && el.closest('.strboxes')) {
        const here = shownHits(model.entries[id], st.strVis).findIndex((h) => h.screen === screenInView);
        if (here >= 0) st.strHit = here;
      }
      rerender();
    });
    root.querySelectorAll<HTMLElement>('[data-str-hit]').forEach((el) => el.onclick = () => { st.strHit = +el.dataset.strHit; rerender(); });
    root.querySelectorAll<HTMLElement>('[data-str-screen]').forEach((el) => el.onclick = () => { st.strScreen = +el.dataset.strScreen; rerender(); });
    // Scroll only the list and the strip, never the page: scrollIntoView would also move the page
    // and take the filter row out of view.
    const selRow = list && list.querySelector<HTMLElement>('.strrow.sel');
    if (list && selRow) {
      const top = selRow.offsetTop;
      if (top < list.scrollTop || top + selRow.offsetHeight > list.scrollTop + list.clientHeight) list.scrollTop = top - list.clientHeight / 3;
    }
    const strip = root.querySelector<HTMLElement>('.strstrip');
    const onThumb = strip && strip.querySelector<HTMLElement>('.strthumb.on');
    if (strip && onThumb) {
      const left = onThumb.offsetLeft;
      if (left < strip.scrollLeft || left + onThumb.offsetWidth > strip.scrollLeft + strip.clientWidth) strip.scrollLeft = left - 8;
    }
  };

  // Text + severity filtering for the device log pane. Filters rows in place
  // (display:none) rather than re-rendering, so typing keeps input focus and stays fast on
  // thousands of lines. Severity rides on the row's coloring class: 'e' = error, 'w' = warning.
  const wireLogFilter = (paneId: string, inputId: string, barId: string, countId: string) => {
    const pane = document.getElementById(paneId);
    if (!pane) return;
    const input = document.getElementById(inputId) as HTMLInputElement | null;
    const countEl = document.getElementById(countId);
    const chips = Array.from(root.querySelectorAll<HTMLElement>(`#${barId} [data-lvl]`));
    let lvl = '';
    const apply = () => {
      const q = ((input && input.value) || '').toLowerCase();
      let shown = 0;
      for (const r of Array.from(pane.children) as HTMLElement[]) {
        const okLvl = !lvl || (lvl === 'e' ? r.classList.contains('e') : (r.classList.contains('e') || r.classList.contains('w')));
        const okQ = !q || r.textContent.toLowerCase().indexOf(q) >= 0;
        const on = okLvl && okQ;
        r.style.display = on ? '' : 'none';
        if (on) shown++;
      }
      if (countEl) countEl.textContent = `${shown} shown`;
    };
    if (input) input.oninput = apply;
    chips.forEach((c) => c.onclick = () => { lvl = c.dataset.lvl; chips.forEach((x) => x.classList.toggle('on', x === c)); apply(); });
    apply();
  };

  // Event payloads are embedded untruncated, so their bodies are rendered EMPTY and filled the
  // first time their <details> opens — building tens of MB of payload HTML up front would freeze
  // the tab. 'toggle' doesn't bubble, so wireLazyTimelineBodies listens in the capture phase on
  // its pane; the pane is recreated on every render, so listeners never stack.
  //
  // fillLazyBody is the shared fill: a formatted row gets its full row body (.fmtbody), a generic
  // event gets its pretty-printed payload (pre).
  const fillLazyBody = (el, row, event) => {
    if (row) {
      const body = el.querySelector('.fmtbody');
      if (!body) return;
      body.innerHTML = attachmentRowsHtml(rowAttachmentRefs(row)) + formattedRowBody(row);
      wireAttachmentRows(body);
    } else if (event) {
      const pre = el.querySelector('pre');
      if (!pre) return;
      pre.textContent = eventPrettyText(event);
      const refs = eventAttachmentRefs(event);
      if (refs.length) {
        pre.insertAdjacentHTML('beforebegin', attachmentRowsHtml(refs));
        wireAttachmentRows(el);
      }
    } else {
      return;
    }
    el.dataset.lazyfilled = '1';
  };

  const wireLazyTimelineBodies = () => {
    const list = root.querySelector('.timeline-list') as any;
    if (!list || !list.addEventListener) return;
    list.addEventListener('toggle', (e) => {
      const el = e.target as any;
      if (!el || !el.open || !el.dataset || el.dataset.lazyfilled || el.dataset.lazykey == null) return;
      const entry = tlEventByKey.get(el.dataset.lazykey);
      if (entry) fillLazyBody(el, entry.row, entry);
    }, true);
  };

  // Which event bodies the reader has expanded. A <details> open state lives in the DOM and nowhere
  // in `st`, so a re-render collapses every one of them — and on a live run that is once per log
  // burst, several times a step, on an event the reader is still reading. Keys are the same
  // per-stream `data-lazykey` the lazy fill resolves through, so an event that keeps its key across
  // a push (an append, which is what a growing stream does) stays open.
  const openTimelineEventKeys = () => {
    const keys = new Set<string>();
    Array.from(root.querySelectorAll<HTMLElement>('.timelineevent[data-lazykey]')).forEach((el: any) => {
      if (el.open) keys.add(el.dataset.lazykey);
    });
    return keys;
  };
  // Reopening is not enough: the new node's body is the empty one every render emits, and the
  // 'toggle' listener only ever fires for the reader's own click, so fill it here too.
  const reopenTimelineEvents = (keys) => {
    Array.from(root.querySelectorAll<HTMLElement>('.timelineevent[data-lazykey]')).forEach((el: any) => {
      if (!keys.has(el.dataset.lazykey)) return;
      el.open = true;
      const entry = tlEventByKey.get(el.dataset.lazykey);
      if (entry) fillLazyBody(el, entry.row, entry);
    });
  };

  // The recording as a file to save: the same bytes the <video> plays, named after the run so a
  // folder of downloads stays legible, with the extension the clip's own MIME says. The href goes
  // through attachmentDownloadHref, the same gate the attachment Download uses: `download` is
  // ignored cross-origin, so a linked clip on another origin would navigate instead of save, and a
  // non-http(s) value would make the control a navigation sink. Anything it refuses gets no link.
  // Browser-only: the desktop shell's webview drops `<a download>` and blob: saves (see the
  // share-html route comment in SessionRoutes.kt). There the run page's Files list opens the
  // recording from the session folder, where it already sits as video.webm.
  // A multi-device session passes the recording's device name, so saving every display's clip
  // gives distinct files instead of one name that each save overwrites.
  const clipDownloadName = (clip: VideoClip, device?: string | null) => {
    const ext = String(clip.mime || '').indexOf('mp4') >= 0 ? 'mp4' : 'webm';
    const slug = (v: unknown, max: number) => String(v || '').toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '').slice(0, max);
    const base = slug(D.meta && D.meta.title, 60) || 'recording';
    const suffix = slug(device, 30);
    return `${base}${suffix ? `-${suffix}` : ''}.${ext}`;
  };
  // The Video tab: the session recording itself in a <video> — every captured frame at the
  // capture's own rate, seekable, with a transport (play, scrubber, elapsed/total, speed, and a
  // Download of the file itself) that wireVideo() drives. Controls sit ABOVE the frame (the frame
  // is device-tall; controls below it would sit under the fold), frame height-capped to the viewport. The tab only exists when
  // some recording resolves, so the empty state here is the clip chunk not having streamed in yet
  // (or a failed recording picked beside one that plays).
  //
  // A multi-device session recorded every display, so the tab grows a device picker (st.vDevice,
  // a recording's key — see sessionRecordingKeys: a device that recorded twice has a button per
  // recording); an unknown or
  // unset pick is the start device's recording, which is also the only one a single-device run has.
  const videoTabIndex = () => {
    const keys = sessionRecordingKeys(st.session);
    const k = st.vDevice != null ? keys.indexOf(st.vDevice) : -1;
    return k >= 0 ? k : Math.max(0, firstPlayableClipIndex(st.session));
  };
  const videoTabKey = () => sessionClipKey(st.session, videoTabIndex());
  const renderVideo = () => {
    const k = videoTabIndex();
    const key = videoTabKey();
    const clip = sessionClipAt(st.session, k);
    const devices = sessionRecordingLabels(st.session);
    // Buttons by device, and a device's recordings in capture order: capture lists the one still
    // recording at stop first, which would otherwise put `buyer (2)` before `buyer`.
    const ordinals = sessionRecordingOrdinals(st.session);
    const byDevice = sessionRecordingDevices(st.session);
    const order = devices.map((_, i) => i)
      .sort((a, b) => byDevice.indexOf(byDevice[a]) - byDevice.indexOf(byDevice[b]) || ordinals[a].n - ordinals[b].n);
    const picker = devices.length > 1
      ? `<div class="vdevs" role="tablist" aria-label="Recorded device">${order.map((i) => [devices[i], i] as const).map(([device, i]) => `<button class="btn vdev${i === k ? ' on' : ''}" role="tab" aria-selected="${i === k}" data-vdev="${i}" title="Show the ${esc(device || `device ${i + 1}`)} recording">${esc(device || `Device ${i + 1}`)}</button>`).join('')}</div>`
      : '';
    // Two different absences read differently to a reader: a run that never recorded, and a
    // recording this browser refused to decode (a truncated mux, or VP9 the engine lacks). The
    // second is not "nothing was captured" — say which one it is, so nobody hunts for a capture
    // setting that was on the whole time. The step screenshots on the timeline are still there.
    if (!clip) {
      const message = clipUnplayable[key]
        ? 'This browser could not play the screen recording for this run. The timeline still has every step screenshot.'
        : 'No screen recording captured for this run.';
      return viewPage('Video', '', `${picker}<div class="empty" id="vframe">${message}</div>`);
    }
    const known = clipDurations[key];
    const downloadName = clipDownloadName(clip, devices.length > 1 ? devices[k] : null);
    const downloadHref = attachmentDownloadHref(clip.url);
    const subtitle = `${known ? `${known.toFixed(1)}s screen recording` : 'Screen recording'}${devices.length > 1 && devices[k] ? ` · ${devices[k]}` : ''}`;
    return viewPage('Video', subtitle, `<div class="video">
      ${picker}
      <div class="vctl">
        <button class="btn play" id="vplay">▶ Play</button>
        <input type="range" id="vseek" min="0" max="${VCLIP_SEEK_STEPS}" value="0" aria-label="Seek recording" />
        <span class="count" id="vpos">0.0s / ${known ? `${known.toFixed(1)}s` : '…'}</span>
        <button class="btn" id="vspeed" title="Playback speed">${st.vSpeed}×</button>
        ${downloadHref ? `<a class="quietlink" id="vdownload" href="${esc(downloadHref)}" download="${esc(downloadName)}" rel="noopener" title="Save the screen recording as ${esc(downloadName)}">Download ↓</a>` : ''}
      </div>
      <video class="vframe vclip" id="vclip" src="${esc(clip.url)}" muted playsinline loop preload="auto" disablepictureinpicture aria-label="Screen recording of this run${devices.length > 1 && devices[k] ? ` on the ${esc(devices[k])} device` : ''}"></video>
    </div>`);
  };

  // Every stream derived from this session: its rows and how long it took, or why it failed. The
  // lanes show only the streams that found rows, so this is where a failed or empty one shows.
  const derivedStreamsSection = (list) => {
    if (!Array.isArray(list) || !list.length) return '';
    const took = (s) => (typeof s.ms === 'number' ? ` in ${formatMs(s.ms)}` : '');
    const rows = list.map((s) => {
      const what = s.error ? `Failed${took(s)}: ${s.error}` : `${s.rows ? `${s.rows} row${s.rows === 1 ? '' : 's'}` : 'No rows'}${took(s)}`;
      return `<div class="r"><span class="k" title="${esc(s.name)}">${esc(s.title || s.name)}</span><span class="v">${esc(what)}</span></div>`;
    }).join('');
    return `<section class="infosection"><div class="eyebrow">Derived streams</div><div class="rows">${rows}</div></section>`;
  };

  const renderInfo = () => {
    const m = D.meta;
    const source = trailSourceDetails(m.trailSourceUrl);
    const sourceRow = source ? `<div class="r"><span class="k">Trail source</span><span class="v"><a href="${esc(source.url)}" target="_blank" rel="noopener noreferrer">${esc(source.url)}</a></span></div>` : '';
    // Consumer-injected `config.metadata` key/values render after the built-in rows, keys as-is.
    const rows = [['Target', m.target], ['App version', m.appVersion], ['Platform', m.platform], ['Device classifier', m.deviceClassifier], ['Device type', m.deviceType], ['Device', m.device], ['Bundle / package ID', m.appId], ['Trail', m.trailId], ['Total duration', m.duration], ['Steps', m.steps ? String(m.steps) : null], ['Ran', m.ranAt], ['Build', m.buildNumber], ['Commit', m.commitSha], ['Branch', m.branch], ...Object.entries(m.metadata || {}).map(([k, v]) => [k, metadataText(v)])]
      .filter(([, v]) => v).map(([k, v]) => `<div class="r"><span class="k">${esc(k)}</span><span class="v">${esc(v)}</span></div>`).join('');
    // The trail's authored context leads the page: it says what this run was meant to prove.
    const about = m.context
      ? `<section class="infosection trailabout"><div class="eyebrow">About this trail</div><div class="trailcontext">${esc(m.context)}</div></section>`
      : '';
    return viewPage('Run details', '', `<div>
      ${about}
      ${m.cmd ? `<section class="infosection"><div class="eyebrow">Rerun this in the CLI</div><div class="cmd"><pre class="mono" id="cmd">${esc(m.cmd)}</pre><button class="btn" id="copycmd">Copy</button></div></section>` : ''}
      <section class="infosection"><div class="rows">${sourceRow}${rows}</div></section>
      ${derivedStreamsSection(D.derivedStreams)}
    </div>`);
  };

  const yamlHighlightTarget = () => {
    const selected = D.trace.find((t) => t.i === st.step);
    if (!selected) return null;
    const groups = groupTrace();
    const group = groups.find((g) => g.header === selected || g.items.indexOf(selected) >= 0);
    const header = group && group.header;
    const tone = selected.selfHealSource || (header && header.selfHeal) ? 'selfheal' : (!selected.ok || (header && !header.ok)) ? 'failed' : '';
    if (!tone || !header) return null;
    const toolTerms = [selected.label, selected.tool || '', header.selfHealTool || '']
      .flatMap((term) => String(term).split(/\s{2,}|:\s*/))
      .map((term) => term.trim()).filter((term) => term.length >= 3);
    return { tone, stepLabel: header.label, toolTerms };
  };

  const highlightedYaml = (text) => {
    const target = yamlHighlightTarget();
    if (!text || !target) return esc(text || '');
    const lines = text.replace(/\r\n/g, '\n').split('\n');
    const lowerStep = target.stepLabel.toLowerCase();
    let start = lines.findIndex((line) => line.toLowerCase().indexOf(lowerStep) >= 0 && /(?:^|\s)step\s*:/.test(line));
    if (start < 0) start = lines.findIndex((line) => line.toLowerCase().indexOf(lowerStep) >= 0);
    if (start < 0) return esc(text);
    const startIndent = (lines[start].match(/^\s*/) || [''])[0].length;
    let end = lines.length;
    for (let i = start + 1; i < lines.length; i++) {
      const indent = (lines[i].match(/^\s*/) || [''])[0].length;
      if (indent <= startIndent && (/^\s*(?:-\s*)?step\s*:/.test(lines[i]) || /^[a-zA-Z0-9_-]+\s*:/.test(lines[i]))) { end = i; break; }
      if (/^\s*-\s*step\s*:/.test(lines[i]) && indent <= startIndent) { end = i; break; }
    }
    const lowerTerms = target.toolTerms.map((term) => term.toLowerCase());
    const toolLine = lines.findIndex((line, i) => i >= start && i < end && lowerTerms.some((term) => line.toLowerCase().indexOf(term) >= 0));
    let toolEnd = toolLine >= 0 ? toolLine + 1 : -1;
    if (toolLine >= 0) {
      const toolIndent = (lines[toolLine].match(/^\s*/) || [''])[0].length;
      for (let i = toolLine + 1; i < end; i++) {
        const indent = (lines[i].match(/^\s*/) || [''])[0].length;
        if (lines[i].trim() && indent <= toolIndent && /^\s*-?\s*[A-Za-z0-9_]+\s*:/.test(lines[i])) { toolEnd = i; break; }
        toolEnd = i + 1;
      }
    }
    return lines.map((line, i) => {
      const inStep = i >= start && i < end;
      const inTool = toolLine >= 0 && i >= toolLine && i < toolEnd;
      const cls = inTool ? `yamlmark tool ${target.tone}` : inStep ? `yamlmark ${target.tone}` : '';
      return `<span class="${cls || 'yamlline'}">${esc(line) || ' '}</span>`;
    }).join('');
  };

  const yamlColumn = (title, sub, text, id) => `<div class="yamlcol"><div class="yamlcolhead"><div class="eyebrow">${title} · ${sub}</div>${text ? `<button class="btn yamlcopy" id="copy-${id}">Copy</button>` : ''}</div>${text
      ? `<div class="cmd"><pre class="mono yaml" id="${id}">${highlightedYaml(text)}</pre></div>`
      : `<div class="empty">Not available for this run.</div>`}</div>`;

  const renderConfig = () => {
    const original = yamlRootSection(D.originalYaml, 'config');
    const recorded = yamlRootSection(D.recordingYaml, 'config');
    if (!original && !recorded) return viewPage('Config', '', `<div class="empty">No config captured for this run.</div>`);
    return viewPage('Config', 'Authored and recorded', `<div class="yamlcompare">${yamlColumn('Original config', 'authored inputs', original, 'config-original')}${yamlColumn('Recorded config', 'run snapshot', recorded, 'config-recorded')}</div>`);
  };

  const renderRecording = () => {
    if (!D.recordingYaml && !D.originalYaml) return viewPage('Recording', '', `<div class="empty">No trail YAML captured for this run.</div>`);
    return viewPage('Recording', 'Original and recorded YAML', `<div class="yamlcompare">${yamlColumn('Original trail', 'authored intent', D.originalYaml, 'original-yaml')}${yamlColumn('Recorded run', 'what actually ran', D.recordingYaml, 'recorded-yaml')}</div>`);
  };

  const isPass = (s) => { const v = String((s.meta && s.meta.status) || '').toLowerCase(); return v === 'passed' || v === 'success'; };
  const isFail = (s) => { const v = String((s.meta && s.meta.status) || '').toLowerCase(); return v === 'failed' || v === 'error'; };
  // Why the runner declined to run a trail, when it said.
  const skipReason = (s) => String((s.meta && s.meta.skipReason) || '').trim();
  const indexOutcome = (s) => isSkipped(s) ? 'skipped' : isFail(s) ? 'failed' : (s.meta && s.meta.selfHeal) ? 'selfheal' : isPass(s) ? 'passed' : 'other';
  const indexOutcomeLabel = (outcome) => outcome === 'selfheal' ? 'self-healed' : outcome;
  // Everything the report MEASURES is measured over these, not over SESSIONS: a skipped trail
  // consumed no time, no tokens and no money, and its row is a stub with none of those fields and
  // none of the app/build provenance a real session carries. Every aggregate here reports "unknown"
  // as soon as ONE input is missing, so leaving skips in doesn't just add a zero - it blanks the
  // figure for the whole report the moment a single trail is held back.
  const ranSessions = () => SESSIONS.filter((s) => !isSkipped(s));
  // The well-known `owner` metadata key: a run's owning group, rendered as the row subtitle and
  // the section key for the "Owner" sort. Only a string names an owner: a list or map under `owner`
  // is the author's own metadata (still shown on the Info tab), not an owning group to sort by.
  const runOwner = (s) => {
    const owner = s.meta && s.meta.metadata && s.meta.metadata.owner;
    return typeof owner === 'string' ? owner.trim() : '';
  };
  // A run's device identity, in two flavors. The INSTANCE leg (`meta.device` — a simulator UDID or
  // adb serial) names one concrete device. Retry groups use it together with the LANE leg, because
  // one CI worker can execute several device classes; sharing an instance id must not collapse a
  // phone, tablet, T2, and T3 into one attempt history. The LANE leg is the stable device identity
  // and keys matrix columns, so a build sharded across N interchangeable simulators is ONE column
  // instead of N mostly-dashed ones (every CI shard creates a fresh UDID). Either leg falls back to
  // the other when a payload carries only one of them.
  //
  // The lane prefers `meta.deviceClassifier` — the device's SPECIFIC compound classifier
  // (`android-phone`, `ios-ipad`, `android-kiosk`), not the broad platform family it falls back to.
  // It's the identity the CI config names, the trail files its `recordings:` under, and the results
  // store keys a cell on, so a column heading is a string the reader can carry straight back to
  // those — and it already names its own platform, so it needs no platform prefix.
  // `meta.deviceType` (the platform-stripped, ` · `-joined classifier tail) is the fallback for
  // payloads generated before deviceClassifier existed; those columns still get composed with their
  // platform below.
  const runDeviceInstance = (s) => String((s.meta && (s.meta.device || s.meta.deviceClassifier || s.meta.deviceType)) || '');
  const runLane = (s) => String((s.meta && (s.meta.deviceClassifier || s.meta.deviceType || s.meta.device)) || '');
  // Real step / tool-call counts come from the trace (traceStepCount/traceToolCallCount in
  // run-report-extract — shared with buildMultiReportHtml so the run list and detail view always
  // agree). Chunked index stubs precompute both counts at build time (s.stepCount/s.toolCallCount)
  // since the run list renders before any trace is hydrated; older payloads without either keep
  // meta.steps as the tool-call fallback.
  const isLlmTurn = isLlmTurnRow;
  const runStepCount = (s) => { const trace = s.trace || []; return trace.length ? traceStepCount(trace) : (s.stepCount != null ? s.stepCount : null); };
  const runToolCallCount = (s) => {
    const trace = s.trace || [];
    if (trace.length) return traceToolCallCount(trace);
    // A link-out run has no trace here, and neither fallback survives that: both the index
    // precompute and meta.steps are DERIVED from a trace, so on a stub both read 0 and would
    // report an agent-driven run as having called no tools.
    if (isLinkOut(s)) return null;
    if (s.toolCallCount != null) return s.toolCallCount;
    return s.meta && s.meta.steps != null ? s.meta.steps : null;
  };
  const runReportHref = (s) => safeHref(s.meta && s.meta.reportUrl);
  const remoteSelectable = (s: SessionPayload) => isLinkOut(s) && !isSkipped(s) && isExternalRunComparable(runReportHref(s));
  const remoteComparisonHref = (runs: number[]) => runs.every((i) => SESSIONS[i] && remoteSelectable(SESSIONS[i]))
    ? externalComparisonUrl(runs.map((i) => runReportHref(SESSIONS[i]))) : null;
  // The trail-name link compares a trail's retained runs that have an archive. An attempt with no
  // link (its upload failed) or a replaced retry is left out rather than disabling the link.
  const trailRemoteComparisonHref = (key: string) => {
    const all = trailRuns(key);
    // Only an index with no retained markers (an older summary) falls back to every run.
    const scope = all.some((i) => SESSIONS[i].meta.retainedResult) ? all.filter((i) => SESSIONS[i].meta.retainedResult) : all;
    return remoteComparisonHref(scope.filter((i) => remoteSelectable(SESSIONS[i])));
  };
  const indexComparisonAvailable = () => compareViewAvailable()
    || hasExternalComparison(SESSIONS.filter(remoteSelectable).map(runReportHref));
  /**
   * Element name + attributes for an index control that opens a run — the matrix cell, the flat
   * row, the attempt row. A run carried by this document keeps the interactive in-document form the
   * caller describes (`inDocTag`/`inDocAttrs`, always including `data-session` so wire() binds it).
   * A link-out run becomes an anchor to its own report instead: no `data-session`, role, or
   * tabindex, since an anchor is already keyboard-activable and the [data-session] handler would
   * otherwise hijack the click. With no usable http(s) URL — absent, or a scheme the viewer
   * refuses — the control goes INERT rather than falling back to the in-document form, which could
   * only try to hydrate a payload the document never carried.
   *
   * `interactive` is what callers label against. An inert control still needs its outcome
   * described, but describing it as "Open …" would promise assistive tech an action that does not
   * exist, so callers word the label for the control they actually got.
   */
  const openControl = (s, inDocTag, inDocAttrs) => {
    if (!isLinkOut(s)) return { tag: inDocTag, attrs: inDocAttrs, interactive: true };
    const href = runReportHref(s);
    return href
      ? { tag: 'a', attrs: `href="${esc(href)}" target="_blank" rel="noopener noreferrer"`, interactive: true }
      : { tag: 'span', attrs: 'aria-disabled="true"', interactive: false };
  };
  // The checkbox that puts a run on a hand-picked stage. Rendered beside every run this document
  // can stage, at row, attempt and matrix-cell level alike, so "these three" is expressible however
  // the index happens to be grouped.
  //
  // A real <input type="checkbox"> because the row around it is already a click target: the native
  // control brings its own keyboard activation and accessible checked state, and the handler stops
  // propagation so ticking a run never also opens it.
  //
  // A run this document can't stage still gets the empty slot: it holds the gutter open so the rows
  // beside it don't step sideways, and every layout below can count on the slot being there.
  const EMPTY_PICK_SLOT = '<span class="idxpick idxpickempty" aria-hidden="true"></span>';
  // A flat row's attempt history, in the same `st.idxOpen` set a matrix cell's history uses. Keyed
  // by the latest attempt's session, which is what identifies that row.
  const retryOpenKey = (session: number) => `retry:${session}`;
  const pickControl = (s: SessionPayload, session: number, label: string) => {
    if (!st.compareMode) return EMPTY_PICK_SLOT;
    if (!stageable(s) && !remoteSelectable(s)) return EMPTY_PICK_SLOT;
    const on = st.pick.indexOf(session) >= 0;
    return `<label class="idxpick${on ? ' on' : ''}" title="${esc(on ? `Remove ${label} from the selection` : `Select ${label} to compare`)}"><input type="checkbox" data-pick="${session}"${on ? ' checked' : ''} aria-label="${esc(`Select ${label} to compare`)}" /></label>`;
  };
  // Counts a link-out run can't derive from an absent payload come from the generator; null when it
  // supplied none, which renders blank rather than as a confident zero.
  const runLlmCallCount = (s) => (isLinkOut(s) ? (s.meta.llmCallCount != null ? Number(s.meta.llmCallCount) : null) : (s.llm || []).length);
  const mixedPlatforms = new Set(SESSIONS.map(runPlatform).filter(Boolean)).size > 1;
  const allPlatforms = Array.from(new Set(SESSIONS.map(runPlatform))).sort((a, b) => Number(!a) - Number(!b) || a.localeCompare(b));
  const runTarget = (s) => String((s.meta && s.meta.target) || '').trim();
  const allTargets = Array.from(new Set(SESSIONS.map(runTarget).filter(Boolean))).sort((a, b) => a.localeCompare(b));
  const platformLabel = (platform) => platform || 'other';
  // A matrix column is a platform+lane pair, so two device classes on the same platform (an iPhone
  // and an iPad, a phone and a tablet) stay separate cells instead of masquerading as each other's
  // retry history, while interchangeable instances of one class share a column. encodeURIComponent
  // keeps the key collision-free (':' never appears in its output) and safe to round-trip through
  // the expansion chevron's data attribute; a device-less run keys on the platform alone.
  const matrixColKey = (s) => {
    const lane = runLane(s);
    return lane ? `${encodeURIComponent(runPlatform(s))}:${encodeURIComponent(lane)}` : encodeURIComponent(runPlatform(s));
  };
  // Column order: alphabetical by platform then lane, platform-less runs last.
  //
  // Labels, in priority order:
  //  1. the specific device classifier (`android-kiosk`, `ios-ipad`) verbatim;
  //  2. otherwise `platform · lane`, but only when the platform ran on more than one lane —
  //     a lone lane adds nothing the platform name doesn't already say;
  //  3. otherwise the bare platform.
  // SESSIONS is fixed for the life of the document, so the columns are computed once and shared by
  // the header strip, the matrix gate and the row renderer rather than rebuilt on every render.
  const matrixColumns = (() => {
    const byKey = new Map<string, any>();
    SESSIONS.forEach((s) => {
      const key = matrixColKey(s);
      if (!byKey.has(key)) byKey.set(key, { key, platform: runPlatform(s), lane: runLane(s), deviceClassifier: runDeviceClassifier(s) });
    });
    const cols: any[] = Array.from(byKey.values()).sort((a: any, b: any) => Number(!a.platform) - Number(!b.platform) || a.platform.localeCompare(b.platform) || a.lane.localeCompare(b.lane));
    const perPlatform = new Map<string, number>();
    cols.forEach((col: any) => perPlatform.set(col.platform, (perPlatform.get(col.platform) || 0) + 1));
    cols.forEach((col: any) => {
      col.label = col.deviceClassifier
        ? col.deviceClassifier
        : col.lane && (perPlatform.get(col.platform) as number) > 1 ? `${platformLabel(col.platform)} · ${col.lane}` : platformLabel(col.platform);
    });
    return cols;
  })();
  // Columns that actually name a device. A session carrying neither platform nor device (a bare
  // local run, an older payload) still gets a column so its runs stay visible, but that column is
  // labelled `other` and is not a device — so it neither counts toward the matrix gate nor appears
  // in the header's list of what the report covers.
  const identifiedColumns = matrixColumns.filter((col: any) => col.platform || col.lane);
  // Every device the report covers, in column order — the header's `Device classifiers` strip.
  const allDeviceLabels = identifiedColumns.map((col: any) => col.label);
  // One row per trail with a cell per device whenever the report covers more than one device.
  // Gating on the COLUMN count rather than on a platform count is what makes an N-device
  // single-platform report (five Android devices, say) a matrix instead of a flat run list — the
  // two-platform case is just the instance of that rule people happened to hit first. One device
  // has nothing to compare across, so it keeps the flat per-run rows, and letting a lone `other`
  // column tip the gate would turn a plain run list into a grid whose second column is all dashes.
  const useMatrix = identifiedColumns.length > 1;
  const indexSortColumns = useMatrix ? matrixColumns.map(({ key }) => 'device:' + key) : ['run'];

  // Resolve saved routes after building the columns they can name.
  if (!MULTI && !readRoute()) openSession(0);
  applyRoute();
  writeRoute(true);

  // Only a semantic device class belongs in the reader-facing row subtitle. `meta.device` is an
  // instance identity (often a simulator UDID or adb serial); it remains part of retry identity,
  // but must never leak into the compact index just because a sharded build used several devices.
  // Unreachable while a multi-device report is a matrix — kept for the one-column reports where a
  // device still varies (interchangeable instances of a single class).
  const qualifyFlatRowsByDevice = !useMatrix && new Set(SESSIONS.map(runDeviceType).filter(Boolean)).size > 1;
  // Cells are one uniform width — misaligned columns would defeat the point of a grid — but that
  // width has to come from the LABELS, not from a constant. The stock 164px was sized for
  // `android`/`ios`; a classifier column heading (`android-tablet`) is twice that and would just
  // ellipsis away the part that distinguishes it from its neighbour. Widen every cell to fit the
  // longest heading in the report, never below the stock width.
  //
  // Sized in ch of the .pk type ramp (10px, uppercase, .08em tracking ≈ 0.72em per character)
  // rather than measured, because the index HTML is built as a string with no layout to measure
  // against — and the CSS ellipsis is still there as the backstop if a repo's keys outrun it.
  //
  // Sized from every RENDERED column, `other` included — the header lists only real devices, but a
  // column that renders still has to fit its heading.
  const matrixCellWidth = () => {
    const longest = matrixColumns.reduce((max: number, col: any) => Math.max(max, String(col.label).length), 0);
    return Math.max(164, Math.round(96 + longest * 7.2));
  };
  // How many cells the shell is allowed to widen to hold on ONE line. `.idxcells` wraps, and every
  // row carries the same cell count (a device a trail didn't run on is still a `—` cell), so a wrap
  // breaks at the same place on every row and the grid stays aligned — a wrapped matrix is
  // readable, just two lines per trail. But the stock 1120px shell fits four device columns, so a
  // seven-device fleet wraps even on a monitor with room to spare. Widen the shell to fit the
  // fleet, up to this many columns, then let wrapping take over rather than growing without bound.
  const MATRIX_INLINE_COLUMN_LIMIT = 7;
  // `--content-wide` is what caps each `.indexshell` — the header strip, the run list and the
  // footer — and a custom property set on an element feeds that element's own
  // `max-width: var(--content-wide)`, so putting the override on all three widens them together and
  // keeps the `Device classifiers` strip aligned with the columns it names. It only ever grows: the
  // stock width is the floor, and `max-width` means a narrow viewport still wraps responsively.
  // Everything between the shell edge and the cells, from the CSS above: the run list's 1px border
  // either side, a row's `var(--space-4)` padding either side, the trail-name column's 220px
  // minimum, and the `var(--space-4)` grid gap after it.
  const CELLS_LEFT_OF_ROW = 2 + 32 + 220 + 16;
  const CELL_GAP = 8;
  const DEFAULT_CONTENT_WIDE = 1120;
  const indexShellStyle = () => {
    if (!useMatrix) return '';
    const cell = matrixCellWidth();
    const inline = Math.min(matrixColumns.length, MATRIX_INLINE_COLUMN_LIMIT);
    const needed = CELLS_LEFT_OF_ROW + inline * cell + (inline - 1) * CELL_GAP;
    return ` style="--idxcell-w: ${cell}px; --content-wide: ${Math.max(DEFAULT_CONTENT_WIDE, needed)}px"`;
  };
  // Over the runs only. This asks "did every session agree on this value", and a skip stub agrees
  // with nothing — it carries no appId, appVersion, buildNumber or commitSha, because there was no
  // run to read them from. Counted, a single held-back trail would strip App version, Bundle ID,
  // Build and Commit off the header of an otherwise uniform report.
  const sharedMeta = (key) => {
    const ran = ranSessions();
    const first = ran[0] && ran[0].meta && ran[0].meta[key];
    if (first == null || first === '') return null;
    return ran.every((s) => s.meta && String(s.meta[key] || '') === String(first)) ? first : null;
  };
  const dateLabel = (value) => {
    const raw = String(value || '').trim();
    return raw.match(/^\d{4}-\d{2}-\d{2}/)?.[0] || raw.match(/^[A-Za-z]{3,9} \d{1,2}, \d{4}/)?.[0] || null;
  };

  const indexRunDate = () => {
    const runDates = SESSIONS.map((s) => dateLabel(s.meta && s.meta.ranAt)).filter(Boolean);
    return runDates.length === SESSIONS.length && runDates.every((date) => date === runDates[0])
      ? runDates[0]
      : (runDates.length ? null : dateLabel(generatedAt));
  };

  const renderIndexControls = () => {
    const searchIcon = '<svg class="idxsearchicon" viewBox="0 0 16 16" aria-hidden="true"><circle cx="7" cy="7" r="4.5" fill="none" stroke="currentColor" stroke-width="1.5"/><path d="m10.5 10.5 3 3" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round"/></svg>';
    const compareButton = indexComparisonAvailable() ? `<button class="btn idxcompare${st.compareMode ? ' active' : ''}" type="button" data-index-compare aria-pressed="${st.compareMode}" title="${st.compareMode ? 'Exit run selection' : 'Select runs to compare'}">${COMPARE_ICON_SVG}<span>Compare</span></button>` : '';
    return `<div class="idxfilter">
      <div class="idxsearch">${searchIcon}<input id="runsearch" type="search" aria-label="Search" placeholder="Search" autocomplete="off" value="${esc(st.runSearch)}" /></div>
      ${compareButton}
    </div>`;
  };

  const indexDevices: string[][] = [];
  if (useMatrix) {
    for (const platform of allPlatforms.filter(Boolean)) {
      const columns = identifiedColumns.filter((column) => column.platform === platform);
      if (columns.length > 1) indexDevices.push(['platform:' + platform, platform + ' (all devices)']);
      for (const column of columns) indexDevices.push(['device:' + column.key, column.label]);
    }
    for (const column of identifiedColumns.filter((col) => !col.platform)) {
      indexDevices.push(['device:' + column.key, column.label]);
    }
  }
  const indexDevice = () => indexDevices.some(([key]) => key === indexTable.device) ? indexTable.device : '';

  const renderIndexTableControls = () => {
    const select = (key: string, label: string, value: string, choices: string[][]) =>
      `<label>${label}<select data-index-table="${key}">${choices.map(([id, text]) =>
        `<option value="${esc(id)}"${id === value ? ' selected' : ''}>${esc(text)}</option>`).join('')}</select></label>`;
    const device = indexDevices.length
      ? select('device', 'Device', indexDevice(), [['', 'All devices'], ...indexDevices])
      : '';
    return `<div class="idxtablecontrols" role="group" aria-label="Run filters">
      ${device}
      ${select('outcome', 'Status', indexTable.outcome, [['', 'All statuses'], ...indexOutcomes])}
      ${select('group', 'Group by', indexGroup(), indexGrouping)}
    </div>`;
  };

  const renderSortColumn = (label: string, column: string, metrics: string[][]) => {
    const [defaultMetric, defaultLabel] = metrics[0];
    const currentMetric = metrics.find(([key]) => key === st.runSort);
    const active = st.runSort !== 'original' && currentMetric != null && indexTable.sortDevice === column;
    const [metric, metricLabel] = active ? currentMetric : [defaultMetric, defaultLabel];
    const ascending = indexSortAscending() !== indexTable.reverse;
    const action = active ? (indexTable.reverse ? 'Clear sort' : ascending ? 'Sort descending' : 'Sort ascending')
      : metric === 'name' ? 'Sort ascending' : 'Sort descending';
    const spoken = active ? `${label}, ${metricLabel}, sorted ${ascending ? 'ascending' : 'descending'}. ${action}`
      : `${action} by ${label} ${metricLabel}`;
    const display = active && metric !== defaultMetric ? `${label} · ${metricLabel}` : label;
    const arrow = active ? (ascending ? '↑' : '↓') : '↕';
    return `<div class="idxsortcolumn">
      <button type="button" class="idxsortcolumnbutton" data-index-sort="${esc(metric)}" data-sort-device="${esc(column)}" aria-pressed="${active}" aria-label="${esc(spoken)}" title="${esc(spoken)}">
        <span>${esc(display)}</span><span class="idxsortarrow" aria-hidden="true">${arrow}</span>
      </button>
      <details class="idxmetricpicker">
        <summary data-index-metric-trigger data-sort-device="${esc(column)}" aria-label="${esc('Sort metrics for ' + label)}" title="Choose a sort metric"><span aria-hidden="true">⌄</span></summary>
        <div class="idxsortmenu">
          ${metrics.map(([key, text]) => `<button type="button" class="idxsortoption" data-index-sort-metric="${esc(key)}" data-sort-device="${esc(column)}" aria-pressed="${active && key === metric}">${esc(text)}</button>`).join('')}
        </div>
      </details>
    </div>`;
  };

  const renderIndexHeaders = () => `<div class="idxrow idxcolumnheader${useMatrix ? ' idxmatrixrow' : ''}">
    ${renderSortColumn('Trail', '', trailSortMetrics)}
    ${useMatrix
      ? `<div class="idxcells">${matrixColumns.map((column) => renderSortColumn(column.label, 'device:' + column.key, deviceSortMetrics)).join('')}</div>`
      : renderSortColumn('Run', 'run', deviceSortMetrics)}
  </div>`;

  // The selection's own bar sits directly below the report header while Compare mode is active.
  // It appears before anything is picked so the button's cause and the new controls' purpose read
  // as one transition, rather than making the reader discover the action rail after the first box.
  const renderPickBar = () => {
    const picked = st.pick.filter((i) => SESSIONS[i]);
    if (!st.compareMode) return '';
    const remoteHref = remoteComparisonHref(picked);
    const ready = picked.length >= 2 && picked.every((i) => stageable(SESSIONS[i]));
    const open = remoteHref
      ? `<a class="btn pickopen ready" href="${esc(remoteHref)}" target="_blank" rel="noopener noreferrer">Compare selected</a>`
      : `<button class="btn pickopen${ready ? ' ready' : ''}" type="button" data-pick-open${ready ? '' : ` disabled title="${picked.length < 2 ? 'Select at least two runs' : 'These runs cannot be compared together'}"`}>Compare selected</button>`;
    // Announced: the count changes under a checkbox the reader is still standing on, and a bar
    // that appears silently is a bar a screen reader never mentions.
    return `<div class="pickbar${compareModeEntering ? ' compareenter' : ''}" role="region" aria-label="Selected runs" aria-live="polite">
      <div class="indexshell pickbarcontent"${indexShellStyle()}>
        <span class="pickcount"><strong>${picked.length}</strong> selected</span>
        <span class="pickactions">
          <button class="btn" type="button" data-pick-clear${picked.length ? '' : ' disabled'}>Clear</button>
          ${open}
        </span>
      </div>
    </div>`;
  };

  const renderIndexHeader = () => {
    const platformEntry = mixedPlatforms ? ['Platforms', allPlatforms.filter(Boolean).join(', ')] : ['Platform', sharedMeta('platform')];
    const targetEntry = allTargets.length > 1 ? ['Targets', allTargets.join(', ')] : ['Target', sharedMeta('target') || allTargets[0]];
    // Plural when the report covers several devices, singular otherwise: a one-device report still
    // wants to say WHICH device it ran (`ios-iphone`, `android-tablet`, `android-kiosk`) — the Platform
    // row only names the family. Back-compat payloads that carry no classifier drop the row rather
    // than restate the platform, and a disagreeing set of runs is not shared context.
    const deviceEntry = useMatrix
      ? ['Device classifiers', allDeviceLabels.join(', ')]
      : ['Device classifier', sharedMeta('deviceClassifier')];
    const buildUrl = safeHref(sharedMeta('buildUrl'));
    const commitUrl = safeHref(sharedMeta('commitUrl'));
    const buildNumber = sharedMeta('buildNumber');
    const commitSha = sharedMeta('commitSha');
    const metaEntries: any[] = [targetEntry, ['App version', sharedMeta('appVersion')], platformEntry, deviceEntry, ['Bundle / package ID', sharedMeta('appId')]];
    if (buildNumber || buildUrl) metaEntries.push(['Build', buildNumber || 'Open build', buildUrl]);
    if (commitSha || commitUrl) metaEntries.push(['Commit', commitSha ? String(commitSha).slice(0, 8) : 'Open commit', commitUrl]);
    const meta = metaEntries.filter(([, value]) => value).map(([label, value, url]) => `<div><div class="k">${label}</div><div class="v">${url ? `<a class="indexmetalink" href="${esc(url)}" target="_blank" rel="noopener">${esc(value)} <span aria-hidden="true">↗</span></a>` : esc(value)}</div></div>`).join('');
    // Same rule the run menu applies to its own Export items: a report whose frames are links would
    // download as a file whose pictures die with the server holding them, so it isn't offered.
    const downloadable = documentCarriesItsPayload && !SESSIONS.some((session) => linksItsFrames(session));
    const reportMenuItems = `${shareLinkAvailable() ? '<button class="exportmenuitem" type="button" id="copylink">Copy link</button>' : ''}${downloadable ? '<button class="exportmenuitem" type="button" id="exportall">Download report</button>' : ''}`;
    // Both items can be gone at once — an embedded, link-framed report has nothing here to offer —
    // and a ⋯ that opens on nothing is worse than no ⋯.
    const reportMenu = reportMenuItems
      ? `<details class="exportmenu" data-export-menu><summary aria-label="Report options" title="Report options"><span class="exportdots" aria-hidden="true"><span class="exportdot"></span><span class="exportdot"></span><span class="exportdot"></span></span></summary><div class="exportmenuitems">${reportMenuItems}</div></details>`
      : '';
    return `<header class="indexheader"><div class="indexshell"${indexShellStyle()}>
      <div class="title-row indexheadrow"><h1>Trailblaze Report</h1><div class="indexheadactions">${renderThemeToggle()}${reportMenu}</div></div>
      <div class="indexcontext"><div class="meta indexmeta">${meta}</div>${renderIndexControls()}</div>
      </div>
    </header>`;
  };

  const renderIndexSummary = () => {
    // Count what the index shows: matrix rows (one per trail) on mixed-platform reports, per-run
    // retry groups otherwise — so the footer tallies always match the section counts.
    const groups = useMatrix ? indexMatrixRows() : indexRunGroups();
    const outcomes = groups.map((group) => group.outcome);
    const pass = outcomes.filter((outcome) => outcome === 'passed').length;
    const selfHeal = outcomes.filter((outcome) => outcome === 'selfheal').length;
    const fail = outcomes.filter((outcome) => outcome === 'failed').length;
    const skipped = outcomes.filter((outcome) => outcome === 'skipped').length;
    const other = outcomes.filter((outcome) => outcome === 'other').length;
    // Skipped is shown only when there is one, and after the three verdicts, so the footer keeps
    // reading as a pass/fail tally that a skip count annotates rather than participates in.
    return `<div class="idxsummary"><span class="stat fail"><strong>${fail}</strong> failed</span><span class="stat selfheal"><strong>${selfHeal}</strong> self-healed</span><span class="stat pass"><strong>${pass}</strong> passed</span>${skipped ? `<span class="stat skip"><strong>${skipped}</strong> skipped</span>` : ''}${other ? `<span class="stat"><strong>${other}</strong> other</span>` : ''}</div>`;
  };

  const runDurationMs = ({ meta }: SessionPayload) => {
    if (typeof meta.durationMs === 'number' && Number.isFinite(meta.durationMs) && meta.durationMs >= 0) return meta.durationMs;
    const raw = String(meta.duration || '').trim().toLowerCase()
      .replace(/[٠-٩۰-۹০-৯]/g, (digit) => String('٠١٢٣٤٥٦٧٨٩۰۱۲۳۴۵۶۷۸۹০১২৩৪৫৬৭৮৯'.indexOf(digit) % 10))
      .replace(/[,٫]/g, '.');
    const clock = raw.match(/^(?:(\d+):)?(\d+):(\d+(?:\.\d+)?)$/);
    if (clock) return Math.round((Number(clock[1] || 0) * 3600 + Number(clock[2]) * 60 + Number(clock[3])) * 1000);
    let total = 0;
    let consumed = 0;
    const unitMs = { h: 3_600_000, m: 60_000, s: 1000, ms: 1 };
    for (const part of raw.matchAll(/(\d+(?:\.\d+)?)\s*(ms|h|m|s)\s*/g)) {
      if (part.index !== consumed) return null;
      total += Number(part[1]) * unitMs[part[2]];
      consumed += part[0].length;
    }
    return consumed && consumed === raw.length ? Math.round(total) : null;
  };

  const aggregateDurationLabel = () => {
    const ran = ranSessions();
    const durations = ran.map(runDurationMs).filter((value) => value != null);
    if (!durations.length || durations.length !== ran.length) return '—';
    const totalSeconds = Math.round(durations.reduce((sum, value) => sum + value, 0) / 1000);
    const hours = Math.floor(totalSeconds / 3600);
    const minutes = Math.floor((totalSeconds % 3600) / 60);
    const seconds = totalSeconds % 60;
    return hours ? `${hours}h ${minutes}m ${seconds}s` : minutes ? `${minutes}m ${seconds}s` : `${seconds}s`;
  };

  const llmTokensLabel = (calls) => {
    if (!calls.length) return fmtN(0);
    if (calls.some((call) => call.inputTokens == null || call.outputTokens == null || String(call.inputTokens).trim() === '' || String(call.outputTokens).trim() === '' || !Number.isFinite(Number(call.inputTokens)) || !Number.isFinite(Number(call.outputTokens)))) return '—';
    return fmtN(calls.reduce((sum, call) => sum + Number(call.inputTokens) + Number(call.outputTokens), 0));
  };

  // Null when any call lacks a finite cost — a partial sum would understate real spend.
  const llmCostTotal = (calls) => calls.some((call) => call.totalCost == null || String(call.totalCost).trim() === '' || !Number.isFinite(Number(call.totalCost))) ? null : calls.reduce((sum, call) => sum + Number(call.totalCost), 0);
  const llmCostLabel = (calls) => { const total = llmCostTotal(calls); return total == null ? '—' : fmtCost(total); };
  const fmtCostShort = fmtCost;

  // One run's LLM spend. A link-out run has no calls to sum, so it reports what the generator
  // precomputed — or null, because summing an absent payload would report every such run as $0.00.
  const runLlmCost = (s) => (isLinkOut(s) ? (s.meta.llmCostUsd != null ? Number(s.meta.llmCostUsd) : null) : llmCostTotal(s.llm || []));
  // Total across runs, null as soon as one is unknown — same rule llmCostTotal applies to calls.
  const sumRunCosts = (runs) => { const costs = runs.map(runLlmCost); return costs.some((c) => c == null) ? null : costs.reduce((sum, c) => sum + c, 0); };

  const aggregateLlmCostLabel = () => { const total = sumRunCosts(ranSessions()); return total == null ? '—' : fmtCost(total); };

  const renderIndexMetrics = () => {
    // Token totals have no link-out equivalent (the generator carries cost and call count, not
    // tokens), so a document holding any payload-less run reports them as unknown rather than as
    // the zero an empty call list would sum to.
    const ran = ranSessions();
    const tokens = ran.some((s) => isLinkOut(s) && !(s.llm || []).length) ? '—' : llmTokensLabel(ran.flatMap((s) => s.llm || []));
    return `<div class="indexmetrics"><span class="detailfooteritem"><span class="k">Total duration</span><span class="v">${esc(aggregateDurationLabel())}</span></span><span class="detailfooteritem"><span class="k">Total tokens</span><span class="v">${esc(tokens)}</span></span><span class="detailfooteritem"><span class="k">Total LLM cost</span><span class="v">${esc(aggregateLlmCostLabel())}</span></span></div>`;
  };

  const indexGroupKey = (s, index) => {
    const m = (s && s.meta) || {};
    // Only an explicit trail identity is safe to coalesce. Older exports without trailId can carry
    // independent same-title runs; keeping them separate avoids hiding a failure as retry history.
    if (!m.trailId) return `session:${index}`;
    // Retry identity includes BOTH the stable device class and the concrete instance. The same
    // worker/device id may run multiple form factors, while different instances of one form factor
    // remain independent histories. indexMatrixRows folds a lane's instance groups afterwards.
    return [m.trailId, m.target || '', runPlatform(s), runLane(s), runDeviceInstance(s)].join('\u0001');
  };

  const attemptTime = (attempt) => {
    const parsed = Date.parse(String(attempt.s.meta && attempt.s.meta.ranAt || ''));
    return Number.isFinite(parsed) ? parsed : null;
  };

  // Chronological attempt order, falling back to payload order when any attempt lacks a timestamp
  // (a partially dated set can't be ordered by time without inventing a position for the undated
  // ones). Shared by retry groups and by the lane cells that fold several groups together.
  const sortAttempts = (attempts) => {
    const allDated = attempts.every((attempt) => attemptTime(attempt) != null);
    return attempts.slice().sort((a, b) => allDated ? attemptTime(a) - attemptTime(b) || a.i - b.i : a.i - b.i);
  };

  const indexRunGroups = () => {
    const byTest = new Map();
    SESSIONS.forEach((s, i) => {
      const key = indexGroupKey(s, i);
      if (!byTest.has(key)) byTest.set(key, { key, first: i, attempts: [] });
      byTest.get(key).attempts.push({ s, i, outcome: indexOutcome(s) });
    });
    return Array.from(byTest.values()).map((group) => {
      const attempts = sortAttempts(group.attempts);
      // Summary indexes retain the producer's verdict even when an earlier pass superseded a
      // later failure. Embedded reports and older indexes keep their latest-attempt rule.
      const retained = attempts.filter((attempt) => attempt.s.meta.retainedResult);
      const latest = retained[retained.length - 1] || attempts[attempts.length - 1];
      return { ...group, attempts, latest, outcome: latest.outcome };
    });
  };

  const outcomeRank = { failed: 0, selfheal: 1, passed: 2, skipped: 3, other: 4 };
  const latestCellAttempt = (cells: { latest: { s: SessionPayload; i: number } }[]) =>
    cells.reduce((last, cell) => cell.latest.i > last.i ? cell.latest : last, cells[0].latest);
  // Mixed-platform reports coalesce a trail's per-platform runs into one row: a cell per
  // platform+lane column, holding the attempt history of every retry group that ran in that lane
  // (one group in the normal case - a sharded build only sends a trail to a single device per
  // platform). Sessions without an explicit trail identity stay solo rows (same rule as
  // indexGroupKey). The worst cell outcome sections the row — a trail that failed anywhere is a
  // failed trail.
  const indexMatrixRows = () => {
    const byTrail = new Map();
    indexRunGroups().forEach((group) => {
      const m = group.latest.s.meta || {};
      const key = m.trailId ? `trail:${encodeURIComponent(m.trailId)}:${encodeURIComponent(m.target || '')}` : `session:${group.first}`;
      if (!byTrail.has(key)) byTrail.set(key, { key, first: group.first, cells: new Map<string, any>() });
      const row = byTrail.get(key);
      row.first = Math.min(row.first, group.first);
      const colKey = matrixColKey(group.latest.s);
      if (!row.cells.has(colKey)) row.cells.set(colKey, { groups: [] });
      row.cells.get(colKey).groups.push(group);
    });
    return Array.from(byTrail.values()).map((row: any) => {
      // When a lane did hold more than one device, the cell takes the WORST group's outcome and
      // opens that group's latest attempt: the same rule the row applies across its cells, so
      // another device's later pass can never bury a failure the way plain attempt order would.
      row.cells.forEach((cell) => {
        const worst = cell.groups.reduce((acc, group) => outcomeRank[group.outcome] < outcomeRank[acc.outcome] ? group : acc);
        cell.attempts = cell.groups.length > 1 ? sortAttempts(cell.groups.flatMap((group) => group.attempts)) : cell.groups[0].attempts;
        cell.latest = worst.latest;
        cell.outcome = worst.outcome;
      });
      const cells: any[] = Array.from(row.cells.values());
      const outcome = cells.reduce((worst: any, cell: any) => outcomeRank[cell.outcome] < outcomeRank[worst] ? cell.outcome : worst, cells[0].outcome);
      return { ...row, outcome, latest: latestCellAttempt(cells) };
    });
  };

  // The landing page is grouped by unique trail, not raw session. A retry is attempt history, so
  // the retained verdict determines the section while the other attempts remain nested beneath it.
  // On mixed-platform reports a trail's per-platform runs share one row (see indexMatrixRows).
  const renderIndex = () => {
    const allRuns = useMatrix ? indexMatrixRows() : indexRunGroups();
    const entryHasRetries = (entry) => useMatrix
      ? Array.from(entry.cells.values()).some((cell: any) => cell.attempts.length > 1)
      : entry.attempts.length > 1;
    // Every LLM call a row paid for: all attempts, and on a matrix row all platforms' cells —
    // the total the row subtitle shows and the Cost sort orders by. Skipped attempts are dropped
    // for the same reason they're out of the footer totals: a skip paid for nothing, and
    // `sumRunCosts` is null-if-any-unknown, so one held-back attempt would turn a real, finite row
    // cost into "unknown" and sort the row last under Cost.
    const entryRuns = (entry) => (useMatrix
      ? Array.from(entry.cells.values()).flatMap((cell: any) => cell.attempts)
      : entry.attempts).map((attempt) => attempt.s).filter((s) => !isSkipped(s));
    const device = indexDevice();
    const matchesDevice = (s: SessionPayload) => device === 'platform:' + runPlatform(s) || device === 'device:' + matrixColKey(s);
    const visible = allRuns.flatMap((entry) => {
      if (!device) {
        if (indexTable.outcome && entry.outcome !== indexTable.outcome) return [];
        return [{ ...entry, steps: runStepCount(entry.latest.s) }];
      }
      const matching = Array.from<{ latest: { s: SessionPayload; i: number }; outcome: string }>(entry.cells.values()).filter((cell) =>
        matchesDevice(cell.latest.s) && (!indexTable.outcome || cell.outcome === indexTable.outcome));
      if (!matching.length) return [];
      const outcome = matching.reduce((worst, cell) =>
        outcomeRank[cell.outcome] < outcomeRank[worst] ? cell.outcome : worst, matching[0].outcome);
      return [{ ...entry, outcome, steps: runStepCount(latestCellAttempt(matching).s) }];
    });
    const metric = (cell) => {
      const run = cell.latest.s;
      switch (st.runSort) {
        case 'duration': return runDurationMs(run);
        case 'tools': return runToolCallCount(run);
        case 'llm': return runLlmCallCount(run);
        case 'attempts': return cell.attempts.length;
        default: return null;
      }
    };
    const values = new Map<(typeof allRuns)[number], number | null>();
    if (st.runSort !== 'original' && st.runSort !== 'name') {
      for (const entry of visible) {
        let value: number | null;
        if (st.runSort === 'cost') value = sumRunCosts(entryRuns(entry));
        else if (st.runSort === 'steps') value = entry.steps;
        else {
          const cell = useMatrix ? entry.cells.get(indexTable.sortDevice.slice('device:'.length)) : entry;
          value = cell ? metric(cell) : null;
        }
        values.set(entry, value != null && Number.isFinite(value) ? value : null);
      }
    }
    const compareOrder = (a, b) => {
      const direction = indexTable.reverse ? -1 : 1;
      if (st.runSort === 'name') {
        return direction * String(a.latest.s.meta.title || '').localeCompare(String(b.latest.s.meta.title || '')) || a.first - b.first;
      }
      const aValue = values.get(a);
      const bValue = values.get(b);
      return Number(aValue == null) - Number(bValue == null) || direction * ((bValue ?? 0) - (aValue ?? 0)) || a.first - b.first;
    };
    const ordered = visible.sort((a, b) => {
      if (indexGroup() === 'owner') {
        const aOwner = runOwner(a.latest.s);
        const bOwner = runOwner(b.latest.s);
        return Number(!aOwner) - Number(!bOwner) || aOwner.localeCompare(bOwner) || compareOrder(a, b);
      }
      if (indexGroup() === 'status') {
        const statusOrder = outcomeRank[a.outcome] - outcomeRank[b.outcome];
        if (statusOrder) return statusOrder;
        if (st.runSort === 'original') {
          const retryOrder = Number(entryHasRetries(b)) - Number(entryHasRetries(a));
          if (retryOrder) return retryOrder;
        }
      }
      return compareOrder(a, b);
    });
    const searchText = (s, outcome) => {
      const status = String((s.meta && s.meta.status) || 'unknown').toLowerCase();
      const outcomeLabel = indexOutcomeLabel(outcome);
      return [s.meta.title, s.meta.context, status, outcomeLabel !== status ? outcomeLabel : null, s.meta.platform, s.meta.deviceClassifier, s.meta.deviceType, s.meta.device, s.meta.target, s.meta.appId, s.meta.appVersion, s.meta.steps, s.meta.duration, s.meta.ranAt, s.meta.buildNumber, s.meta.commitSha, s.meta.branch, s.meta.failureCode, s.meta.skipReason, ...Object.values(s.meta.metadata || {}).map((v) => metadataText(v))]
        .filter((v) => v != null && v !== '').join(' ').toLowerCase();
    };
    const facts = (pairs) => `<div class="idxfacts">${pairs.map(([label, value]) => `<div class="idxfact"><div class="k">${label}</div><div class="v">${esc(value != null && value !== '' ? value : '—')}</div></div>`).join('')}</div>`;
    const runFacts = (s) => facts([['Duration', s.meta.duration], ['Tools', runToolCallCount(s)], ['LLM', runLlmCallCount(s)]]);
    // Trail steps follow the Device filter, while the cost totals attempts across all devices.
    const entryStats = (entry) => {
      const { steps } = entry;
      const parts = [...(steps != null ? [`${steps} step${steps === 1 ? '' : 's'}`] : []), fmtCostShort(sumRunCosts(entryRuns(entry)))];
      return `<div class="idxstats">${esc(parts.join(' · '))}</div>`;
    };
    // `offered` is the attempt the row ABOVE this panel already puts a checkbox on — a retry
    // group's summary and a matrix cell both pick their latest attempt. Two controls for one run
    // would carry two different names for it and split focus restore between them, so the attempt
    // they stand for keeps only the gutter slot.
    const attemptRows = (attempts, offered = -1) => attempts.map((attempt, attemptIndex) => {
      const label = indexOutcomeLabel(attempt.outcome);
      const ctl = openControl(attempt.s, 'div', `data-session="${attempt.i}" role="button" tabindex="0"`);
      // A skipped attempt takes the reason where a run shows its Duration/Tools/LLM facts, which
      // are all "—" for it anyway. The row's own subtitle only carries the LATEST attempt's reason,
      // so without this a trail skipped Monday and run Tuesday shows a "skipped" dot in its history
      // with nothing anywhere in the report saying why.
      const attemptFacts = attempt.outcome === 'skipped' && skipReason(attempt.s)
        ? `<div class="idxattemptskip" title="${esc(skipReason(attempt.s))}">${esc(skipReason(attempt.s))}</div>`
        : runFacts(attempt.s);
      return `<div class="idxattemptline">${attempt.i === offered ? EMPTY_PICK_SLOT : pickControl(attempt.s, attempt.i, `attempt ${attemptIndex + 1}`)}<${ctl.tag} class="idxattemptrow" ${ctl.attrs} data-outcome="${esc(attempt.outcome)}" aria-label="${ctl.interactive ? 'Open attempt' : 'Attempt'} ${attemptIndex + 1}, ${esc(label)}${ctl.interactive ? '' : ' (no report to open)'}">
            <span class="idxstatus" role="img" aria-label="${esc(label)}" title="${esc(label)}"><span class="idxstatusdot ${esc(attempt.outcome)}" aria-hidden="true"></span></span>
            <div class="idxattemptmain"><span class="idxattemptlabel">Attempt ${attemptIndex + 1}</span><span class="idxattemptstatus ${esc(attempt.outcome)}">${esc(label)}</span></div>
            ${attemptFacts}
            <span class="arr" aria-hidden="true">→</span>
          </${ctl.tag}></div>`;
    }).join('');
    const renderRow = (entry) => {
      const { attempts, latest, outcome } = entry;
      const { s, i } = latest;
      const outcomeLabel = indexOutcomeLabel(outcome);
      const search = attempts.map((attempt) => searchText(attempt.s, attempt.outcome)).join(' ');
      // The owner subtitle is redundant inside its own owner section — the section head already says it.
      const owner = indexGroup() === 'owner' ? '' : runOwner(s);
      // The skip reason is the only thing a skipped row has to say — it has no duration, no tools,
      // no LLM calls — so it takes the subtitle line the way a failure's error takes the detail
      // view. Without it the row is a title under a "Skipped" heading and the reader still has to
      // go open the YAML to learn why.
      const context = [owner, qualifyFlatRowsByDevice ? runDeviceType(s) : '', skipReason(s)].filter(Boolean).join(' · ');
      const rowMain = `<div class="idxmain"><div class="nm">${esc(s.meta.title || ('Run ' + (i + 1)))}</div>${context ? `<div class="idxowner">${esc(context)}</div>` : ''}${entryStats(entry)}</div>`;
      if (attempts.length > 1) {
        const attemptLabels = attempts.map((attempt) => indexOutcomeLabel(attempt.outcome));
        const attemptDots = attempts.map((attempt, attemptIndex) => `<span class="idxstatusdot ${esc(attempt.outcome)}" aria-hidden="true" title="Attempt ${attemptIndex + 1}: ${esc(attemptLabels[attemptIndex])}"></span>`).join('');
        // The expansion is kept in state, not just in the DOM: ticking a checkbox re-renders the
        // index, and a group that lived only as an open <details> would snap shut under the reader
        // — taking the box they were standing on with it. Matrix cells already work this way.
        const retryKey = retryOpenKey(i);
        return `<details class="idxretry" data-run-entry data-retry-toggle="${i}"${st.idxOpen.indexOf(retryKey) >= 0 ? ' open' : ''} data-search="${esc(search)}"><summary class="idxrow idxretryrow" aria-label="${attempts.length} attempts for ${esc(s.meta.title || ('Run ' + (i + 1)))}">
          ${pickControl(s, i, String(s.meta.title || ('Run ' + (i + 1))))}
          <span class="idxretrydots" role="img" aria-label="Attempt history: ${esc(attemptLabels.join(', '))}">${attemptDots}</span>
          ${rowMain}
          ${facts([['Latest', s.meta.duration], ['Attempts', attempts.length]])}
          <span class="idxretrychev" aria-hidden="true"></span>
        </summary><div class="idxattempts">${attemptRows(attempts, i)}</div></details>`;
      }
      const ctl = openControl(s, 'div', `data-session="${i}" role="button" tabindex="0"`);
      return `<div class="idxrowline" data-run-entry data-search="${esc(search)}">${pickControl(s, i, String(s.meta.title || ('Run ' + (i + 1))))}<${ctl.tag} class="idxrow" ${ctl.attrs}>
          <span class="idxstatus" role="img" aria-label="${esc(outcomeLabel)}" title="${esc(outcomeLabel)}"><span class="idxstatusdot ${esc(outcome)}" aria-hidden="true"></span></span>
          ${rowMain}
          ${runFacts(s)}
          <span class="arr">→</span>
        </${ctl.tag}></div>`;
    };
    // --- mixed-platform matrix rows ---------------------------------------------------------
    const matrixCols = useMatrix ? matrixColumns : [];
    const cellKey = (row, col) => `${row.key}:${col.key}`;
    const renderCell = (row, col) => {
      const cell = row.cells.get(col.key);
      if (!cell) return `<div class="idxcell missing"><span class="pk">${esc(col.label)}</span><span class="pv">—</span></div>`;
      const retried = cell.attempts.length > 1;
      const open = retried && st.idxOpen.indexOf(cellKey(row, col)) >= 0;
      const outcomeLabel = indexOutcomeLabel(cell.outcome);
      const duration = cell.latest.s.meta.duration;
      // The main button always reads latest-outcome dot + duration; the chevron rail — the control
      // that expands the attempt history — previews it as a bare attempt count, so the stats line
      // never shares width with variable-length history (long durations were wrapping mid-value).
      // Per-attempt outcomes live only in the expanded panel.
      const value = `<span class="idxstatusdot ${esc(cell.outcome)}" aria-hidden="true"></span>`;
      const chev = retried ? `<button class="idxcellchev${open ? ' open' : ''}" type="button" data-cell-toggle="${esc(cellKey(row, col))}" aria-expanded="${open}" aria-label="${open ? 'Hide' : 'Show'} ${cell.attempts.length} ${esc(col.label)} attempts"><span class="idxcellcount" aria-hidden="true">${cell.attempts.length}</span></button>` : '';
      // The open-latest and expand controls are sibling <button>s inside a plain wrapper — nesting
      // an interactive chevron inside a role="button" cell would be invalid HTML (two tab stops
      // with ambiguous activation for keyboard and screen-reader users).
      const tools = runToolCallCount(cell.latest.s);
      const llmCalls = runLlmCallCount(cell.latest.s);
      const ctl = openControl(cell.latest.s, 'button', `type="button" data-session="${cell.latest.i}"`);
      // A skipped cell has no room for its reason beside the column label and the counts, so the
      // reason rides the tooltip and the accessible name; the row subtitle carries it as text.
      const reason = skipReason(cell.latest.s);
      return `<div class="idxcell ${esc(cell.outcome)}${retried ? ' retried' : ''}"${reason ? ` title="${esc(reason)}"` : ''}>${pickControl(cell.latest.s, cell.latest.i, `${col.label} run of ${row.latest.s.meta.title || 'this trail'}`)}<${ctl.tag} class="idxcellopen" ${ctl.attrs} aria-label="${ctl.interactive ? 'Open latest' : 'Latest'} ${esc(col.label)} run, ${esc(outcomeLabel)}${reason ? `: ${esc(reason)}` : ''}${ctl.interactive ? '' : ' (no report to open)'}"><span class="pk">${esc(col.label)}</span><span class="pcounts">${tools != null ? `${tools} tool${tools === 1 ? '' : 's'}` : ''}</span><span class="pv">${value}${duration ? `<span class="pvtxt">${esc(duration)}</span>` : ''}</span><span class="pcounts">${llmCalls != null ? `${llmCalls} LLM` : ''}</span></${ctl.tag}>${chev}</div>`;
    };
    const renderMatrixRow = (row) => {
      const title = row.latest.s.meta.title || ('Run ' + (row.latest.i + 1));
      const owner = indexGroup() === 'owner' ? '' : runOwner(row.latest.s);
      // Distinct skip reasons across the row's cells. One trail can be skipped on some devices and
      // run on others, and for different stated reasons, so this is a set rather than the latest
      // cell's reason - showing only one would attribute it to devices it was never written for.
      const reasons = Array.from(new Set(Array.from(row.cells.values()).map((cell: any) => skipReason(cell.latest.s)).filter(Boolean)));
      const subtitle = [owner, ...reasons].filter(Boolean).join(' · ');
      const search = Array.from(row.cells.values()).flatMap((cell: any) => cell.attempts.map((attempt) => searchText(attempt.s, attempt.outcome))).join(' ');
      const cells = matrixCols.map((col) => renderCell(row, col)).join('');
      const openPanels = matrixCols.filter((col) => {
        const cell = row.cells.get(col.key);
        return cell && cell.attempts.length > 1 && st.idxOpen.indexOf(cellKey(row, col)) >= 0;
      });
      const panel = openPanels.length
        ? `<div class="idxattempts idxmatrixattempts">${openPanels.map((col) => `<div class="idxatthead">${esc(col.label)}</div>${attemptRows(row.cells.get(col.key).attempts, row.cells.get(col.key).latest.i)}`).join('')}</div>`
        : '';
      // When these runs are one trail on several devices, the row's title IS the trail: clicking it
      // opens the cross-device view, the same as the header button. The per-device cells beside it
      // keep opening their own run.
      const rowTrail = trailKey(row.latest.s);
      const remoteHref = rowTrail ? trailRemoteComparisonHref(rowTrail) : null;
      const name = trailViewAvailableFor(rowTrail) && (trailScopes().get(rowTrail) || []).length > 1
        ? `<button class="nm nmtrail" type="button" data-goto-compare-trail="${esc(rowTrail)}" title="Compare this trail across its runs">${esc(title)}</button>`
        : remoteHref ? `<a class="nm nmtrail" href="${esc(remoteHref)}" target="_blank" rel="noopener noreferrer" title="Compare this trail across its runs">${esc(title)}</a>`
        : `<div class="nm">${esc(title)}</div>`;
      return `<div class="idxentry" data-run-entry data-search="${esc(search)}">
          <div class="idxrow idxmatrixrow"><div class="idxmain">${name}${subtitle ? `<div class="idxowner">${esc(subtitle)}</div>` : ''}${entryStats(row)}</div><div class="idxcells">${cells}</div></div>
          ${panel}</div>`;
    };
    const renderEntry = useMatrix ? renderMatrixRow : renderRow;
    const renderSection = (key: string, label: string, runs, outcome = '') =>
      `<section class="idxsection" data-index-section="${esc(key)}"><div class="idxsectionhead${outcome ? ' ' + outcome : ''}">${esc(label)} <span class="idxsectioncount">${runs.length}</span></div><div class="idx">${runs.map(renderEntry).join('')}</div></section>`;
    // `ordered` is already owner-alphabetized (ownerless last), so distinct owners come out in
    // section order and each section's runs retain the selected ordering.
    const ownerSections = () => {
      const groups = new Map();
      ordered.forEach((run) => {
        const owner = runOwner(run.latest.s);
        if (!groups.has(owner)) groups.set(owner, []);
        groups.get(owner).push(run);
      });
      return Array.from(groups, ([owner, runs]) => renderSection('owner:' + owner, owner || 'No owner', runs)).join('');
    };
    const sections = indexGroup() === 'none' ? (ordered.length ? renderSection('all', 'All runs', ordered) : '')
      : indexGroup() === 'owner' ? ownerSections()
      : indexOutcomes.map(([outcome, label]) => {
          const runs = ordered.filter((run) => run.outcome === outcome);
          return runs.length ? renderSection(outcome, label, runs, outcome) : '';
        }).join('');
    return `${renderIndexTableControls()}${renderIndexHeaders()}<div class="idxsections">${sections}<div class="empty" id="runempty" ${ordered.length ? 'hidden' : ''}>No runs match these filters.</div></div>`;
  };

  // ── Trail projections: the same trail across devices ─────────────────────────────────────────
  // One lane per run, one row per authored step (the trail YAML is the shared spine, so lanes join
  // on the step number). Two projections of the same matrix: `steps` aligns lanes row-by-row so
  // per-device actualizations of one instruction sit side by side; `time` stretches each lane to
  // its own wall clock so pacing differences and idle gaps become visible.
  // The reader can hide lanes (st.trailLanesOff) to compare just the devices they care about, so
  // the trail surfaces are built over a SELECTION of sessions. Inside the view a "lane" is a
  // position in that selection — matrix columns, replay panes, and their DOM keys all agree on it —
  // and only the exits into the rest of the viewer (Open →, the Lightbox) carry the session index.
  // An off-set that would empty the stage falls back to every lane: a view of nothing helps nobody.
  const trailSel = () => {
    const scope = trailScopeSessions();
    const on = scope.filter((i) => !st.trailLanesOff[i]);
    return on.length ? on : scope;
  };
  // ── Device lanes: ONE session that drove several devices ──────────────────────────────────────
  // A multi-device session (switchDevice handovers, TraceStep.device) loaded on its own splits
  // into one lane per DEVICE instead of one lane per run: same matrix, same three projections,
  // but the columns are the session's own devices. Only for a single-session document — a
  // multi-run document keeps its run lanes, where each lane is a whole session (a device split
  // INSIDE a cross-run comparison would multiply columns without a shared clock to defend it).
  // Memoized on the trace array because hydration replaces it in place and every render asks —
  // on its LENGTH too, since a live run appends rows to the same array and a handover arriving
  // mid-run must re-split the lanes.
  const deviceLanesMemo = { trace: null as TraceStep[] | null, traceLength: -1, lanes: [] as DeviceLaneTrace[], models: [] as ReportTraceModel[] };
  const trailDeviceLanes = () => {
    const scope = trailScopeSessions();
    if (scope.length !== 1) return [];
    const s = SESSIONS[scope[0]];
    if (deviceLanesMemo.trace !== s.trace || deviceLanesMemo.traceLength !== (s.trace || []).length) {
      deviceLanesMemo.trace = s.trace;
      deviceLanesMemo.traceLength = (s.trace || []).length;
      deviceLanesMemo.lanes = traceDeviceLanes(s.trace || []);
      // Every device lane shares the SESSION's clock origin. The lanes ran interleaved in one run,
      // so zeroing each on its own first record — the multi-run rule, where runs genuinely started
      // at different wall times — would slide them against each other and hide the handovers.
      const t0 = resolveTraceModel(s).traceT0;
      deviceLanesMemo.models = deviceLanesMemo.lanes.map((lane) => ({ ...buildReportTraceModel(lane.trace, (s.llm || []).length), traceT0: t0 }));
    }
    return deviceLanesMemo.lanes;
  };
  const trailDeviceMode = () => trailDeviceLanes().length > 0;
  const trailDeviceModels = () => { trailDeviceLanes(); return deviceLanesMemo.models; };
  // Which session a lane's shots/clip/links resolve against: in device mode every lane is the one
  // session; otherwise the lane's selected run.
  const trailLaneSession = (lane: number) => trailDeviceMode() ? trailScopeSessions()[0] : trailSel()[lane];
  const trailShotSrc = (lane, file) => captureSrcIn(trailLaneSession(lane), file);
  // A lane's playable recording, and the epoch origin its clock is measured from. A session may
  // have none (no capture, or a host that produced no embeddable re-encode), so every consumer
  // needs the no-clip path and falls back to stepping that lane's screenshots.
  // In device mode each lane plays ITS device's recording (sessionClipIndexFor): a session that
  // recorded every display has one per lane; one that recorded only the launch device — the first
  // lane by construction (traceDeviceLanes orders by first appearance) — lights that lane alone,
  // because handing the same video to a companion lane would show the wrong device's screen. A
  // lane with no recording of its own steps stills.
  // A device unbound and bound again recorded once per bind: its lane gets every one of those, in
  // capture order, and plays whichever covers the playhead (heldClipsTimeAt).
  const trailClips = (lane: number): VideoClip[] => {
    if (!trailDeviceMode()) {
      // One lane per run, playing its traced device's recordings. Usually the start device's, but a
      // session whose only rows are a companion's (it switched before the start device acted) plays
      // the companion's — the start device's would show the wrong display.
      const session = trailSel()[lane];
      return sessionClipsLike(session, sessionClipIndexFor(session, firstTracedDevice((SESSIONS[session] || {}).trace), true));
    }
    const session = trailScopeSessions()[0];
    return sessionClipsLike(session, sessionClipIndexFor(session, (trailDeviceLanes()[lane] || {}).device ?? null, lane === 0));
  };
  const trailClip = (lane: number): VideoClip | null => trailClips(lane)[0] || null;
  const trailLaneT0 = (lane: number) => SESSIONS[trailLaneSession(lane)] ? resolveTraceModel(SESSIONS[trailLaneSession(lane)]).traceT0 : null;
  // The app-memory readings a lane's device produced (events/memory.ndjson), on that lane's clock —
  // or null when the run captured none, which is what makes the memory rail appear only for runs
  // that have one. An embedded stream comes in one of two shapes: the memory formatter's rows,
  // whose `raw[0]` is the decoded payload, or the generic fallback's events, whose `d` is the
  // payload serialized. In device mode the stream is the launch device's (capture runs there, lane
  // 0 by construction); a companion lane reads the device-scoped `memory.<device>` if one exists.
  // Memoized because building a series parses and sorts every reading in the stream, a long run has
  // thousands, and the body and the wiring each ask for every lane on every render. Keyed by the
  // stream object, which is what changes when a compressed payload finishes inflating.
  // The clock is part of the key, not just the stream: the readings are stamped relative to `t0`, so
  // a second caller asking for the same stream against another origin must not be handed the first
  // one's answer.
  const trailLaneMemoryMemo = new WeakMap<object, { t0: number | null; series: ReplayMemorySeries | null }>();
  // One named stream's readings, on the clock `t0` zeroes. Split out so the Perfetto export builds
  // the SAME series for a run that the rail draws for a lane, off the same memo.
  const memorySeriesOf = (session: SessionPayload, name: string, t0: number | null): ReplayMemorySeries | null => {
    if (!name) return null;
    const stream = (sessionEvents(session) || []).find((candidate) => candidate && candidate.name === name);
    if (!stream) return null;
    const cached = trailLaneMemoryMemo.get(stream);
    if (cached && cached.t0 === t0) return cached.series;
    const series = buildReplayMemorySeries(memoryEntriesFromStream(stream), t0);
    trailLaneMemoryMemo.set(stream, { t0, series });
    return series;
  };
  // Lane 0 is the session's own device, which is what capture is scoped to, so it reads the stream
  // under its plain name; a companion lane reads its own device-scoped one.
  const trailLaneMemoryStream = (lane: number): string => (trailDeviceMode() && lane > 0
    ? memoryStreamName((trailDeviceLanes()[lane] || {}).device || '')
    : memoryStreamName());
  const trailLaneMemory = (lane: number): ReplayMemorySeries | null => {
    const session = SESSIONS[trailLaneSession(lane)];
    if (!session) return null;
    return memorySeriesOf(session, trailLaneMemoryStream(lane), trailLaneT0(lane));
  };

  // ── Open in Perfetto ──────────────────────────────────────────────────────────────────────────
  // The stage the reader is looking at, as a Chrome trace ui.perfetto.dev can open: one process per
  // lane, on the clock the Replay shows. The window has to be opened INSIDE the click — a popup
  // opened after an await is blocked — so callers open it first, then build the trace (which may
  // wait on the event payloads inflating), then hand it over. Anything short of a completed handoff
  // — a blocked popup, a Perfetto that never answers, a window the reader closed while the payloads
  // inflated — falls back to downloading the same file, so the click always yields the trace.
  const perfettoHost: PerfettoHost = {
    open: (url) => window.open(url, '_blank'),
    onMessage: (handler) => {
      const listener = (event: MessageEvent) => handler(event.data, event.origin, event.source);
      window.addEventListener('message', listener);
      return () => window.removeEventListener('message', listener);
    },
    setInterval: (fn, ms) => window.setInterval(fn, ms),
    clearInterval: (handle) => window.clearInterval(handle as number),
    setTimeout: (fn, ms) => window.setTimeout(fn, ms),
    clearTimeout: (handle) => window.clearTimeout(handle as number),
  };
  // Perfetto answers a PING by posting back to the sender's origin, and a page opened from disk has
  // none (`file:` reads as the opaque origin "null"), so the handshake cannot complete there: skip
  // the window and go straight to the download instead of making the reader wait out the timeout.
  const perfettoWindow = () => (window.location.protocol === 'file:' ? null : openPerfettoWindow(perfettoHost));
  // Every path out of here ends in a trace the reader has — handed to Perfetto, or downloaded —
  // except one it cannot: a build that throws has no trace to give. The window is opened in the
  // click, before the trace exists, so on that one path close it rather than leaving a blank
  // Perfetto waiting forever on a handoff that is never coming. That path is also the only one with
  // nothing to show for the click, so it says so in the page — a console line the reader never
  // opens is indistinguishable from a button that does nothing.
  const openInPerfetto = async (win: ReturnType<typeof openPerfettoWindow>, build: () => Promise<{ lanes: PerfettoLane[]; title: string }>) => {
    let json: string;
    let fileName: string;
    let title: string;
    try {
      const built = await build();
      title = built.title;
      json = perfettoTraceJson(buildPerfettoTrace(built.lanes));
      fileName = `trailblaze_${fileSlug(title)}_trace.json`;
    } catch (e) {
      if (win && win.close) win.close();
      console.error('[perfetto] could not build the trace for this run', e);
      showPageNotice('Could not build this run\u2019s trace \u2014 see the browser console for details.');
      return;
    }
    const download = () => downloadBlob([json], 'application/json;charset=utf-8', fileName);
    if (!win) { download(); return; }
    // A handshake that throws is still a handoff that did not happen, so it downloads like any
    // other unfinished one rather than escaping as an unhandled rejection from the click.
    let result: Awaited<ReturnType<typeof handToPerfetto>> | null = null;
    try {
      result = await handToPerfetto(win, perfettoHost, { buffer: perfettoBuffer(json), title: `${title} · Trailblaze`, fileName });
    } catch (e) {
      console.error('[perfetto] handoff failed; downloading the trace instead', e);
    }
    if (result !== 'opened') download();
  };
  // A session's event streams as Perfetto sees them: a formatted stream's rows keep the one-line
  // label the Timeline shows and carry the payload the row covers; a raw stream's events are named
  // for the stream and carry the decoded line.
  // `graphed` names the streams some lane's own memory counter draws: those keep their rows and drop
  // the fields that counter was built from — see [PerfettoStream.graphed]. By stream name rather than
  // "the memory stream" because in device mode every device's `memory.<device>` rides the ONE session
  // that carries the streams, while each is graphed on its own lane's process.
  const perfettoStreamsForSession = (s: SessionPayload, graphed: string[] = []): PerfettoStream[] => (sessionEvents(s) || []).filter(Boolean).map((stream) => ({
    name: stream.name,
    graphed: graphed.includes(stream.name) ? MEMORY_SERIES_FIELDS : [],
    rows: stream.rows && stream.rows.length
      ? stream.rows.map((row) => ({ t: row.t, label: row.label, data: row.raw && row.raw.length === 1 ? row.raw[0] : row.raw }))
      : (stream.events || []).map((event) => {
        let data: unknown = event.d;
        try { data = JSON.parse(event.d); } catch { /* keep the line as text */ }
        return { t: event.t, label: stream.name, data };
      }),
  }));
  const sessionFailureAnchor = (s: SessionPayload) => (indexOutcome(s) !== 'failed' ? null : s.trace[traceFailureAnchorIndex(s.trace)] || null);
  // The memory rail's own series as the export's counter — see [perfettoMemoryFrom].
  const perfettoMemoryFor = (series: ReplayMemorySeries | null): PerfettoMemory | null => (series ? perfettoMemoryFrom(series) : null);
  // One run on its own: the same step model the trail tabs would build for it as a single lane.
  const perfettoLaneForSession = (s: SessionPayload, name: string): PerfettoLane => {
    const model = resolveTraceModel(s);
    const matrix = buildTrailMatrix([model], (_lane, file) => Boolean(file && (s.shots || {})[file]), isLlmTurnRow, () => sessionFailureAnchor(s), 'step');
    const lane = buildReplayTimeline(matrix).lanes[0];
    const stream = memoryStreamName();
    const memory = perfettoMemoryFor(memorySeriesOf(s, stream, model.traceT0));
    return { name, t0: model.traceT0, steps: lane ? lane.steps : [], failure: lane ? lane.failure : null, trace: s.trace || [], memory, streams: perfettoStreamsForSession(s, memory ? [stream] : []), spans: sessionSpans(s) };
  };
  // The compressed payloads the export reads, inflated: the event streams and the tracer spans.
  const ensurePerfettoPayloads = (s: SessionPayload | undefined) => (s ? Promise.all([ensureEventsInflated(s), ensureSpansInflated(s)]) : Promise.resolve());
  // The trail lanes as shown: hidden lanes stay out, and in device mode each lane carries
  // only the rows its device acted on. The steps are the Replay timeline's, so the two agree.
  // Captured synchronously in the click — the payloads inflate afterwards, and a lane the reader
  // hides or an alignment they toggle meanwhile must not change what the click exports.
  // `memoryStream` is the name this lane's readings come from, not the series: which stream a lane
  // reads depends on the device mode the click was made in, but the readings are only parseable once
  // the payloads have inflated.
  interface TrailPerfettoSnapshot { title: string; sessions: SessionPayload[]; lanes: Array<{ lane: PerfettoLane; session: SessionPayload | undefined; carriesSession: boolean; memoryStream: string }> }
  const snapshotTrailForPerfetto = (): TrailPerfettoSnapshot => {
    const lanes = trailLanes();
    const timeline = buildReplayTimeline(trailMatrix());
    const deviceLanes = trailDeviceMode() ? trailDeviceLanes() : null;
    const sessions = new Set<SessionPayload>();
    return {
      title: trailScopeTitle(),
      lanes: lanes.map((lane) => {
        const s = SESSIONS[trailLaneSession(lane.index)];
        if (s) sessions.add(s);
        const replayLane = timeline.lanes[lane.index];
        return {
          session: s,
          memoryStream: trailLaneMemoryStream(lane.index),
          // In device mode the streams and spans are the one session's; they ride with its launch device (lane 0).
          carriesSession: Boolean(s) && (!deviceLanes || lane.index === 0),
          lane: {
            name: lane.label,
            t0: trailLaneT0(lane.index),
            steps: replayLane ? replayLane.steps : [],
            failure: replayLane ? replayLane.failure : null,
            trace: deviceLanes ? (deviceLanes[lane.index] || { trace: [] }).trace : (s ? s.trace : []) || [],
            memory: null,
            streams: [],
            spans: [],
          },
        };
      }),
      sessions: Array.from(sessions),
    };
  };
  // The snapshot's lanes with their sessions' (now inflated) streams, spans and memory readings
  // filled in — the readings only become parseable once the payloads have inflated, which is after
  // the snapshot was taken.
  const perfettoLanesForTrail = (snapshot: TrailPerfettoSnapshot): { lanes: PerfettoLane[]; title: string } => {
    const filled = snapshot.lanes.map((entry) => ({
      ...entry,
      memory: entry.session ? perfettoMemoryFor(memorySeriesOf(entry.session, entry.memoryStream, entry.lane.t0)) : null,
    }));
    // Which of a session's streams are already graphed by a lane's own memory counter — collected
    // across every lane reading that session, because in device mode every device's `memory.<device>`
    // rides the ONE session that carries the streams while each is graphed on its own lane.
    const graphedIn = (session: SessionPayload): string[] => filled
      .filter((entry) => entry.session === session && entry.memory)
      .map((entry) => entry.memoryStream);
    return {
      title: snapshot.title,
      lanes: filled.map(({ lane, session, carriesSession, memory }) => (carriesSession && session
        ? { ...lane, memory, streams: perfettoStreamsForSession(session, graphedIn(session)), spans: sessionSpans(session) }
        : { ...lane, memory })),
    };
  };
  // A lane's failure anchor, for the cell outcomes: only a run the index calls failed has one, so a
  // tolerated failed row inside a passing run can never redden its step. In device mode the one
  // session's anchor belongs to exactly the lane whose device the anchor row acted on — the other
  // devices didn't die, they were abandoned mid-run.
  const trailLaneFailureAnchor = (lane: number) => {
    const s = SESSIONS[trailLaneSession(lane)];
    if (!s || indexOutcome(s) !== 'failed') return null;
    const anchor = s.trace[traceFailureAnchorIndex(s.trace)] || null;
    if (trailDeviceMode()) {
      const laneDevice = (trailDeviceLanes()[lane] || {}).device ?? null;
      return anchor && (anchor.device ?? null) === laneDevice ? anchor : null;
    }
    return anchor;
  };
  /**
   * The matrix for the render in flight, so every caller in one pass gets the SAME object.
   *
   * Two callers ask per render — the markup and the imperative wiring — and building it twice was
   * not just double work: the Replay projection memoizes on the matrix by identity, so two objects
   * meant the memo never hit and the whole step alignment (a clone of every lane's steps, captures
   * and events) was computed twice. Cleared at the top of [render] rather than keyed by a
   * signature, because the matrix also depends on which screenshots have arrived, and a key that
   * missed that would serve a stale stage.
   */
  let trailMatrixThisRender: TrailMatrix | null = null;
  const trailMatrix = (): TrailMatrix => {
    if (trailMatrixThisRender) return trailMatrixThisRender;
    const matrix = buildTrailMatrix(
      trailDeviceMode() ? trailDeviceModels() : trailSel().map((i) => resolveTraceModel(SESSIONS[i])),
      (lane, file) => captureShownIn(trailLaneSession(lane), file),
      isLlmTurnRow,
      trailLaneFailureAnchor,
      trailScopeJoin(),
    );
    // Device lanes carry every step header for alignment; drop the cells where a device only sat
    // and watched, so idle reads as the gap it was.
    trailMatrixThisRender = trailDeviceMode() ? pruneIdleTrailCells(matrix) : matrix;
    return trailMatrixThisRender;
  };
  // Lane labels prefer the device classifier (`android-phone`, `ios-ipad`) — the identity the run
  // was sharded by. Two runs of one classifier (a retry pair loaded side by side) stay two lanes,
  // disambiguated by position rather than folded like the index matrix would. Labels are derived
  // over EVERY session, hidden or not, so a lane keeps its "(2)" while its twin is toggled off.
  const trailAllLanes = () => {
    if (trailDeviceMode()) {
      const only = trailScopeSessions()[0];
      const s = SESSIONS[only];
      const outcome = indexOutcome(s);
      const classifier = runDeviceClassifier(s);
      return trailDeviceLanes().map((lane, i) => ({
        session: only,
        // Binding names ARE the trail's own vocabulary for its devices. The unattributed-prefix
        // lane (device null) is the start device — name it what the index names the run. The start
        // lane also carries the run's classifier, because that is the one device the session
        // metadata actually describes; companion identities aren't in the payload (yet).
        label: lane.device ? (i === 0 && classifier ? `${lane.device} · ${classifier}` : lane.device) : classifier || 'start device',
        on: true,
        // One run, one verdict: the session's outcome dots every device lane, matching the index.
        // Which lane the failure LANDED on is the anchor's job (trailLaneFailureAnchor), not the dot's.
        outcome,
        outcomeLabel: indexOutcomeLabel(outcome),
        duration: '',
      }));
    }
    const seen = new Map<string, number>();
    // A stage spanning trails is titled by how many runs it holds, so the lane is the only place the
    // reader can learn WHICH run each column is: lead with the run's own name and keep the device as
    // the qualifier. A trail's own stage already names the trail in its heading, so there the device
    // alone is the distinguishing fact and stays the whole label.
    const nameByRun = Boolean(st.trailPick) && trailScopeJoin() === 'position';
    return trailScopeSessions().map((session) => {
      const s = SESSIONS[session];
      const device = runDeviceClassifier(s) || [runPlatform(s), runDeviceType(s)].filter(Boolean).join(' · ');
      const named = nameByRun ? String((s.meta && s.meta.title) || '') : '';
      let label = [named, device].filter(Boolean).join(' · ') || `Run ${session + 1}`;
      const n = (seen.get(label) || 0) + 1;
      seen.set(label, n);
      if (n > 1) label = `${label} (${n})`;
      return { session, label, on: trailSel().indexOf(session) >= 0, outcome: indexOutcome(s), outcomeLabel: indexOutcomeLabel(indexOutcome(s)), duration: (s.meta && s.meta.duration) || '' };
    });
  };
  const trailLanes = () => trailAllLanes().filter((lane) => lane.on).map((lane, index) => ({ ...lane, index }));
  // Seconds are rounded before minutes are split off them: rounding the remainder instead lets a
  // step of 119.6s render as "1m 60s".
  const fmtTrailMs = (ms) => {
    if (ms < 60000) return `${(ms / 1000).toFixed(1)}s`;
    const seconds = Math.round(ms / 1000);
    return `${Math.floor(seconds / 60)}m ${seconds % 60}s`;
  };
  const trailRowOpen = (num) => (num in st.trailRowsOpen ? !!st.trailRowsOpen[num] : st.trailAll);
  // Every trail control names its device: these surfaces exist to compare N devices' takes on one
  // step, so a label that only says which STEP it belongs to is ambiguous by construction.
  // `session` (not the lane position) keys `data-shot-run`: the Lightbox resolves frames straight
  // off SESSIONS, and lane positions shift as lanes are toggled. The device rides along explicitly
  // because a device-lane split puts EVERY lane on session 0 — deriving the name from the session
  // index would label every companion's frame with the start device.
  // `t0` is the lane's clock origin: the cell's start and the frame's capture are offsets on it.
  const trailFrameHtml = (row: TrailRow, cell: TrailCell, frame: TrailFrame, session: number, device: string, captioned: boolean, t0: number | null) => {
    const clip = t0 == null ? null : shotClipMark(session, frame.rowId, frame.kid, cell.startMs != null ? t0 + cell.startMs : null, frame.atMs != null ? t0 + frame.atMs : null);
    return `<figure class="trailframe">
      <div class="galshot" data-shot="${esc(frame.file)}" data-shot-run="${session}" data-shot-device="${esc(device)}" data-shot-token="${esc(trailStepToken(row.num))}" data-shot-label="${esc(row.label)}" data-shot-tool="${esc(frame.label)}"${clip ? clip.attrs : ''} role="button" tabindex="0" aria-label="${esc(device)} · ${esc(trailStepToken(row.num))} screenshot: ${esc(frame.label)}"><img alt="${esc(frame.label)}" loading="lazy" /></div>
      ${captioned ? `<figcaption class="trailframecap">${esc(frame.label)}${clip ? ` ${shotClipHintHtml(clip)}` : ''}</figcaption>` : ''}
    </figure>`;
  };
  const trailCellOutcome = (cell: TrailCell) => !cell.ok ? 'failed' : cell.selfHeal ? 'selfheal' : 'passed';
  const trailOpenLabel = (row: TrailRow, device: string) => `Open ${trailStepToken(row.num)} on ${device} in that run's timeline`;
  // `join` comes from the matrix being drawn rather than from the state, so a cell can't disagree
  // with the stage it sits in — and the rule isn't re-derived once per cell.
  const trailCellHtml = (row: TrailRow, cell: TrailCell | null, session: number, device: string, open: boolean, join: TrailJoin, t0: number | null) => {
    if (!cell) return `<div class="trailcell missing"><span class="traildot missing" aria-hidden="true"></span><div class="trailcard trailnotrun">${join === 'position' ? 'no step here' : 'not reached'}</div></div>`;
    const outcome = trailCellOutcome(cell);
    const frames = open ? cell.frames : (cell.lastFrame ? [cell.lastFrame] : []);
    const shots = frames.map((frame) => trailFrameHtml(row, cell, frame, session, device, open, t0)).join('');
    const stats = [
      cell.durationMs != null ? fmtTrailMs(cell.durationMs) : null,
      cell.toolCount ? `${cell.toolCount} tool${cell.toolCount === 1 ? '' : 's'}` : null,
      open && cell.frames.length > 1 ? `${cell.frames.length} frames` : null,
    ].filter(Boolean).join(' · ');
    return `<div class="trailcell ${outcome}${open ? ' open' : ''}">
        <span class="traildot ${outcome}" aria-hidden="true"></span>
        <div class="trailcard">
          ${shots ? `<div class="trailshots${open ? ' all' : ''}">${shots}</div>` : ''}
          ${cell.labelDiffers ? `<div class="trailvariant" title="This device's own wording of the step">${esc(cell.label)}</div>` : ''}
          <div class="trailcellmeta"><span class="trailcellstats">${esc(stats)}</span><button class="trailopenbtn" type="button" data-trail-open="${session}:${cell.headerId}" aria-label="${esc(trailOpenLabel(row, device))}">Open →</button></div>
        </div>
      </div>`;
  };
  // Compare's Screens stage: a column per run, a row per authored step.
  const trailStepsBody = (lanes, matrix, pair: { base: number; current: number } | null = null) => {
    const heads = lanes.map((lane) => `<div class="traillanehead">
        <span class="idxstatusdot ${esc(lane.outcome)}" role="img" aria-label="${esc(lane.outcomeLabel)}" title="${esc(lane.outcomeLabel)}"></span>
        <span class="traillanename">${esc(lane.label)}</span>
        ${pair && lane.session === pair.base ? `<span class="cmppairtag base" role="img" aria-label="Run A: ${esc(compareRunLabel(pair.base))}" title="${esc(compareRunLabel(pair.base))}">A</span>` : ''}
        ${pair && lane.session === pair.current ? `<span class="cmppairtag current" role="img" aria-label="Run B: ${esc(compareRunLabel(pair.current))}" title="${esc(compareRunLabel(pair.current))}">B</span>` : ''}
        ${lane.duration ? `<span class="traillanedur">${esc(lane.duration)}</span>` : ''}
      </div>`).join('');
    const laneT0s = lanes.map((lane) => (SESSIONS[lane.session] ? resolveTraceModel(SESSIONS[lane.session]).traceT0 : null));
    const rows = matrix.rows.map((row) => {
      const open = trailRowOpen(row.num);
      const label = `<div class="trailstep">
          <button class="trailsteptoggle" type="button" data-trail-row="${row.num}" aria-expanded="${open}" aria-label="${open ? 'Show final frame only for' : 'Show every frame of'} ${esc(trailStepToken(row.num))}">
            <span class="trailstepdisclosure" aria-hidden="true"><span class="trailstepchev${open ? ' open' : ''}"></span></span><span class="galchip${row.num <= 0 ? ' trailhead' : ''}">${trailStepToken(row.num)}</span>
          </button>
          <div class="trailsteplabel" title="${esc(row.label)}">${esc(row.label)}</div>
        </div>`;
      return `<div class="trailrowgroup">${label}${row.cells.map((cell, pos) => trailCellHtml(row, cell, (lanes[pos] || {}).session ?? pos, (lanes[pos] || {}).label || '', open, matrix.join, laneT0s[pos])).join('')}</div>`;
    }).join('');
    return `<div class="trailscroll"><div class="trailgrid" style="--trail-lanes:${lanes.length}"><div class="trailcorner"></div>${heads}${rows}</div></div>`;
  };
  // The Replay projection: the trail played back as it happened, one column per device on a single
  // shared wall clock. The stage shows what every device had on screen at the playhead's instant —
  // so the reader watches the devices diverge, one racing ahead while another is still on step 4 —
  // and the strip underneath is the whole run in miniature: proportional step blocks per lane, a
  // tick at every capture, one playhead across all of them. The clock math is pure
  // (run-report-trail-replay); this renders a shell that wireTrailReplay then drives imperatively,
  // because a full re-render per animation frame would be unaffordable.
  // Replay's clock, as the reader chose it: true wall time, or — the Align by step switch — one
  // segment per authored step with every device laid into it from the step's start, so the
  // columns realign at each boundary (alignReplayByStep). Only the Replay tab offers the switch;
  // the Compare stage's replay stays on the wall clock.
  // Memoized per (matrix, axis): the projection clones every lane's steps, captures and events, and
  // the render and the imperative wiring each ask for the same matrix on the same render.
  const trailReplayMemo = new WeakMap<object, Record<string, { timeline: ReplayTimeline; alignment: ReplayAlignment | null }>>();
  const trailReplayTimeline = (matrix: TrailMatrix): { timeline: ReplayTimeline; alignment: ReplayAlignment | null } => {
    // Never on a positional stage. There, a row number is only each lane's Nth step and the lanes
    // are runs of DIFFERENT trails, so folding row 2 into one segment would put unrelated screens
    // side by side under a heading that claims they are the same step. The switch is hidden for
    // those stages, and an `align=step` link to one is declined here rather than honored.
    const aligning = onTrailTab() && st.trailAlign === 'step' && matrix.join === 'step';
    const key = aligning ? 'step' : 'clock';
    const cached = trailReplayMemo.get(matrix);
    if (cached && cached[key]) return cached[key];
    const timeline = buildReplayTimeline(matrix);
    const built = !aligning || !replayable(timeline)
      ? { timeline, alignment: null }
      : (() => { const alignment = alignReplayByStep(timeline); return { timeline: alignment.timeline, alignment }; })();
    trailReplayMemo.set(matrix, { ...(cached || {}), [key]: built });
    return built;
  };
  /**
   * Run `change`, then put the playhead back on the step it was on.
   *
   * The aligned axis is built from the VISIBLE lanes: each segment is as wide as the slowest shown
   * device's time on that step. Hide the slow lane and every segment after it shifts, so the same
   * number now points at a different step — the reader paused on step 3 and the view jumped to
   * step 5 without being asked to. The wall clock has no such problem, which is why this only
   * applies while aligned.
   *
   * The playhead is re-seated at the same offset into the same step, clamped to that segment's new
   * width. A step that the change removed outright leaves the playhead at the reopen instant.
   */
  const keepAlignedPlace = (change: () => void) => {
    const before = st.trailAlign === 'step' && st.trailT >= 0
      ? (() => {
        const { alignment } = trailReplayTimeline(trailMatrix());
        const segment = alignment ? segmentAt(alignment.segments, st.trailT) : null;
        return segment ? { num: segment.num, into: st.trailT - segment.startMs } : null;
      })()
      : null;
    change();
    if (!before) return;
    // The state just moved, so last pass's matrix is not the one this reads from.
    trailMatrixThisRender = null;
    const { alignment } = trailReplayTimeline(trailMatrix());
    const now = alignment?.segments.find((segment) => segment.num === before.num);
    st.trailT = now ? now.startMs + Math.min(before.into, Math.max(0, now.endMs - now.startMs)) : -1;
  };
  // Where the playhead is, in the words of whichever axis is showing. Aligned, the axis is NOT a
  // clock — its length is the sum of each step's slowest span, so a wall-time readout would name an
  // instant that is nobody's, which is the very thing the aligned axis exists to stop doing. It
  // reports the step the playhead is in and how far into that step instead. `label` is the spoken
  // form, for the slider's aria-valuetext; `text` is the compact one for the toolbar.
  const replayPosition = (alignment: ReplayAlignment | null, t: number, spoken: boolean, total = 0): string => {
    if (!alignment) return spoken ? fmtReplayClock(t) : `${fmtReplayClock(t)} / ${fmtReplayClock(total)}`;
    const segment = segmentAt(alignment.segments, t);
    if (!segment) return fmtReplayClock(t);
    const into = fmtTrailMs(Math.max(0, t - segment.startMs));
    const where = segment.num == null
      ? (spoken ? 'before the trail' : 'start')
      : (spoken ? `step ${segment.num}` : trailStepToken(segment.num));
    return spoken ? `${where}, ${into} in` : `${where} · ${into} in`;
  };
  const replayPositionText = (alignment: ReplayAlignment | null, t: number, total: number): string => replayPosition(alignment, t, false, total);
  const replayPositionLabel = (alignment: ReplayAlignment | null, t: number): string => replayPosition(alignment, t, true);
  /**
   * Where a marker sits, in the axis's own words — for the spike, peak, stop and failure readouts.
   *
   * They all used to print a wall clock. On the aligned axis that is a time nobody's device was
   * ever at, which is the exact reading the aligned axis exists to stop showing: it says the peak
   * landed at 0:42 when no device ran for 42 seconds.
   */
  const replayAt = (alignment: ReplayAlignment | null, t: number): string => replayPositionLabel(alignment, t);
  const trailReplayBody = (lanes, matrix, timeline: ReplayTimeline, alignment: ReplayAlignment | null = null) => {
    if (!replayable(timeline)) {
      return `<div class="trailscroll"><div class="rpempty">
          <h2>Nothing to replay</h2>
          <p>Replay needs timestamps to put the devices on one clock, and none of these runs recorded any. ${st.view === 'compare' ? 'The Screens tab' : 'The Lightbox'} has their screenshots.</p>
        </div></div>`;
    }
    const total = timeline.totalMs;
    const pct = (ms: number) => `${(clampTime(ms, total) / total) * 100}%`;
    // Memory, for the lanes whose run captured it. One y-scale across every lane, so a taller
    // trace IS more memory — the rails are for comparing devices. On the aligned clock the
    // readings move with the steps they were taken during.
    const memory = timeline.lanes.map((lane) => trailLaneMemoryOnAxis(lane.index, timeline.totalMs, alignment));
    const memoryScale = replayMemoryScaleKb(memory);
    // The stage: one column per device. Two stacked images per screen so a new capture can slide in
    // over the one it replaces instead of the frame flickering through blank.
    const stage = lanes.map((lane) => `<div class="rplane" data-rp-lane="${lane.index}">
        <div class="rplanehead" data-rp-pick="${lane.index}" role="button" tabindex="0" aria-pressed="false" aria-label="Follow ${esc(lane.label)} with the arrow keys">
          <span class="idxstatusdot ${esc(lane.outcome)}" role="img" aria-label="${esc(lane.outcomeLabel)}" title="${esc(lane.outcomeLabel)}"></span>
          <span class="traillanename">${esc(lane.label)}</span>
          ${trailClip(lane.index) ? `<span class="rpsource" title="This device recorded video, so its pane plays the recording rather than stepping through screenshots">REC</span>` : ''}
          ${memory[lane.index] ? `<span class="rpmem" data-rp-mem="${lane.index}" title="The app's ${memory[lane.index].kind} at the playhead"></span>` : ''}
          <span class="rpstatus" data-rp-status="${lane.index}"></span>
        </div>
        <div class="rpchip" data-rp-chip="${lane.index}"><span class="galchip rpchipnum">${replayChipFor(null).num}</span><span class="rpchiptxt"></span></div>
        <div class="rpscreen" data-rp-screen="${lane.index}">
          <div class="rpbox">
            <div class="rpframe" data-rp-frame="${lane.index}">
              ${trailClips(lane.index).map((clip, n) => `<video class="rpvid" data-rp-vid="${lane.index}" src="${esc(clip.url)}" data-rp-seg="${n}" muted playsinline preload="auto" disablepictureinpicture tabindex="-1" aria-label="${esc(lane.label)} screen recording"></video>`).join('')}
              <img class="rpimg" data-rp-img="${lane.index}:0" alt="" draggable="false" />
              <img class="rpimg" data-rp-img="${lane.index}:1" alt="" draggable="false" />
              <div class="rpmarks" data-rp-marks="${lane.index}" aria-hidden="true"></div>
            </div>
          </div>
          <span class="rpwaiting" data-rp-waiting="${lane.index}">not started</span>
        </div>
        <div class="rplanefoot"><button class="trailopenbtn" type="button" data-trail-open="${lane.session}:0" data-rp-open="${lane.index}" aria-label="Open the step ${esc(lane.label)} is on in that run's timeline" disabled>Open →</button></div>
      </div>`).join('');
    // The strip: names in one column, rails in the other, so a single playhead can span every rail.
    // A lane with memory gets a second row of each: the rail's name column says what the line is
    // and where it topped out, which is the one number that compares across devices at a glance.
    // That row starts collapsed to a thin labelled strip — the data is there, but it stays out of
    // the way of the screens until the reader asks for it — and its name is the toggle.
    const trackOpen = (lane: { session: number; label: string }) => replayTrackOpen(st.trailTracksOpen, replayTrackKey(lane, 'memory'));
    const names = lanes.map((lane) => {
      const series = memory[lane.index];
      const head = `<div class="rpstripname" data-rp-pick="${lane.index}" role="button" tabindex="-1" aria-label="Follow ${esc(lane.label)} with the arrow keys">${esc(lane.label)}</div>`;
      if (!series) return head;
      const open = trackOpen(lane);
      const title = `${lane.label} · app ${series.kind}, peak ${describeMemorySample(series, series.peak)} ${series.peak.atMs < 0 ? 'before the first step' : `at ${replayAt(alignment, series.peak.atMs)}`}`;
      return `${head}<button type="button" class="rpstripmem${memoryNearLimit(series) ? ' nearlimit' : ''}${open ? '' : ' closed'}" data-rp-track="${esc(replayTrackKey(lane, 'memory'))}" data-rp-track-lane="${lane.index}" aria-expanded="${open}" aria-controls="rpmemrail-${lane.index}" title="${esc(`${title} — ${open ? 'collapse' : 'expand'} the memory track`)}">${esc(series.kind)} · peak ${esc(fmtMemoryKb(series.peak.usedKb))}<svg class="rptrackchev" viewBox="0 0 8 8" aria-hidden="true"><path d="M2.5 1.5 5.5 4l-3 2.5" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round"/></svg></button>`;
    }).join('');
    // The memory rail: the app's heap as a filled line on the same axis, broken where the process
    // died, with the spikes and the peak marked — the moments the rail exists to make findable.
    // The SVG stretches to the rail (preserveAspectRatio none), so the stroke is pinned to screen
    // pixels or it would smear with the axis.
    const memoryRail = (lane: ReplayLane) => {
      const series = memory[lane.index];
      if (!series) return '';
      const device = (lanes[lane.index] || {}).label || '';
      const W = 1000; const H = 24;
      const lines = series.segments.map((segment) => {
        // Held level across this lane's waits, so the rail is the only lane element that does not
        // keep animating while the device stands still — on the wall clock there are none.
        const points = memoryPoints(segment, total, memoryScale, W, H, alignment ? alignment.waits(lane.index) : []);
        if (!points.length) return '';
        // The fill is the line closed down to the baseline: the same points plus the two corners,
        // so the area and the stroke cannot describe different shapes.
        const area = memoryPointsAttr([{ x: points[0].x, y: H }, ...points, { x: points[points.length - 1].x, y: H }]);
        return `<polygon class="rpmemarea" points="${area}"/><polyline class="rpmemline" points="${memoryPointsAttr(points)}" vector-effect="non-scaling-stroke"/>`;
      }).join('');
      const y = (kb: number) => `${(memoryY(kb, memoryScale, H) / H) * 100}%`;
      const spikes = series.spikes.map((sample) => `<span class="rpmemspike" style="left:${pct(sample.atMs)}" role="img" aria-label="${esc(`${device} memory spike at ${replayAt(alignment, sample.atMs)}`)}" title="${esc(`${device} · spike · ${describeMemorySample(series, sample)}`)}"></span>`).join('');
      const peak = `<span class="rpmempeak" style="left:${pct(series.peak.atMs)};top:${y(series.peak.usedKb)}" role="img" aria-label="${esc(`${device} peak memory at ${replayAt(alignment, series.peak.atMs)}`)}" title="${esc(`${device} · peak · ${describeMemorySample(series, series.peak)}`)}"></span>`;
      // "Stopped running", not "died": the readings cannot tell a crash from a kill from an orderly
      // teardown, and the mark is drawn for all three.
      const stops = series.stops.map((atMs) => `<span class="rpmemdied" style="left:${pct(atMs)}" role="img" aria-label="${esc(`${device} app stopped running at ${replayAt(alignment, atMs)}`)}" title="${esc(`${device} · app stopped running`)}"></span>`).join('');
      // Drawn even while collapsed, so expanding is a class flip rather than a re-render that
      // would reload every pane's recording.
      return `<div class="rpmemrail${memoryNearLimit(series) ? ' nearlimit' : ''}${trackOpen(lanes[lane.index] || { session: -1, label: '' }) ? '' : ' closed'}" id="rpmemrail-${lane.index}" data-rp-memrail="${lane.index}"><svg class="rpmemsvg" viewBox="0 0 ${W} ${H}" preserveAspectRatio="none" aria-hidden="true">${lines}</svg>${spikes}${stops}${peak}</div>`;
    };
    const rails = timeline.lanes.map((lane) => {
      // Each block carries its instants (for double-click-to-zoom and the sticky label) and a label
      // that shows once the strip is zoomed wide enough to read it, as a trace viewer's slices do.
      const blocks = lane.steps.map((step) => `<span class="rpblock ${step.outcome}" data-rp-block data-start="${step.startMs}" data-end="${step.endMs}" style="left:${pct(step.startMs)};width:max(${((step.endMs - step.startMs) / total) * 100}%, 3px)" title="${esc(`${trailStepToken(step.num)} · ${step.label} · ${(lanes[lane.index] || {}).label || ''} · ${fmtTrailMs(step.endMs - step.startMs)} — double-click to zoom to it`)}"><i class="rpblocklabel" data-rp-blocklabel hidden><b>${esc(trailStepToken(step.num))}</b> ${esc(step.label)}</i></span>`).join('');
      // A tick per capture: these are exactly the instants the stage above changes.
      const ticks = lane.captures.map((capture) => `<span class="rpcap" style="left:${pct(capture.atMs)}"></span>`).join('');
      // The tool behind each capture, named on the zoomed strip's lower row — the thing a long
      // run hides at 1×. Hidden until there is room for it (layoutStripLabels).
      const tools = lane.captures.map((capture) => capture.label ? `<span class="rptool" data-rp-tool data-at="${capture.atMs}" style="left:${pct(capture.atMs)}" title="${esc(`${capture.label} · ${trailStepToken(capture.stepNum)}`)}" hidden>${esc(capture.label)}</span>` : '').join('');
      // And a taller pip per interaction, so the rail reads as what the device DID, not only when
      // its screen was photographed — on a lane recording video the two barely overlap.
      const acts = lane.events.map((event) => `<span class="rpact ${esc(event.mark.kind)}" style="left:${pct(event.atMs)}"></span>`).join('');
      // Past its own end a lane is visibly finished rather than just empty.
      const after = lane.endMs < total ? `<span class="rpdone" style="left:${pct(lane.endMs)};width:${((total - lane.endMs) / total) * 100}%"></span>` : '';
      // The death instant, marked where it happened. A click lands there via the rail's own seek —
      // the marker just makes the one instant worth jumping to findable without hunting.
      const fail = lane.failure ? `<span class="rpfailmark" style="left:${pct(lane.failure.atMs)}" role="img" aria-label="${esc(`${(lanes[lane.index] || {}).label || ''} failed at ${replayAt(alignment, lane.failure.atMs)}`)}" title="${esc(`${(lanes[lane.index] || {}).label || ''} · ${trailStepToken(lane.failure.stepNum)} · failed here — click to jump and follow this device`)}"><svg viewBox="0 0 8 8" aria-hidden="true"><path d="M1.5 1.5l5 5M6.5 1.5l-5 5" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"/></svg></span>` : '';
      return `<div class="rprail" data-rp-rail="${lane.index}">${after}${blocks}${ticks}${tools}${acts}${fail}</div>${memoryRail(lane)}`;
    }).join('');
    // The overview under a zoomed strip: the whole run in miniature, with the part the strip is
    // showing drawn as a window over it — an editor's navigator, in place of a bare scrollbar.
    const overview = timeline.lanes.map((lane) => `<div class="rpovlane">${lane.steps.map((step) => `<span class="rpovblock ${step.outcome}" style="left:${pct(step.startMs)};width:max(${((step.endMs - step.startMs) / total) * 100}%, 1px)"></span>`).join('')}</div>`).join('');
    return `<div class="rpwrap" tabindex="0" role="group" aria-label="Trail replay" aria-describedby="rpkeys">
        <div class="rpstage" style="--rp-lanes:${lanes.length}">${stage}</div>
        <div class="rptransport">
          <button class="timelinecontrol play" type="button" data-rp-play aria-label="Play the replay" title="Play (space)"><svg class="transporticon playicon" viewBox="0 0 24 24" aria-hidden="true"><path d="M7 3.5v17L20 12Z" fill="currentColor"/></svg></button>
          <button class="btn rpspeed" type="button" data-rp-speed title="Playback speed">${st.trailSpeed}×</button>
          <span class="rpclock" data-rp-clock aria-live="off">${esc(replayPositionText(alignment, 0, total))}</span>
          <span class="rpkeys" id="rpkeys">space plays · ← → steps · ↑ ↓ picks a device · W S zoom · A D pan · esc clears</span>
          ${alignment ? `<span class="rpnote rpalignnote" title="Each step is one segment, as wide as the slowest device's time on it. Every device starts the step at the segment's start and waits at its end for the others, so the clock here is not wall time.">aligned by step</span>` : ''}
          ${lanes.some((lane) => trailClip(lane.index)) ? '' : `<span class="rpnote" title="Replay plays the capture video when a run recorded one. These runs did not, so each pane steps between screenshots.">screenshots only</span>`}
          <div class="rpzoom" role="group" aria-label="Timeline zoom"><svg class="rpzoomicon" viewBox="0 0 16 16" aria-hidden="true"><circle cx="6.75" cy="6.75" r="4.25" fill="none" stroke="currentColor" stroke-width="1.5"/><path d="M10 10l3.75 3.75" stroke="currentColor" stroke-width="1.5" stroke-linecap="round"/></svg><button type="button" class="rpzoombtn" data-rp-zoom="out" aria-label="Zoom the timeline out" title="Zoom the timeline out (S or −, or ⌘/ctrl-scroll on the strip)">−</button><span class="rpzoomlvl" data-rp-zoomlvl aria-live="off">${esc(fmtReplaySpan(total))}</span><button type="button" class="rpzoombtn" data-rp-zoom="in" aria-label="Zoom the timeline in" title="Zoom the timeline in (W or +, ⌘/ctrl-scroll on the strip, or drag across the overview below it)">+</button><button type="button" class="rpzoombtn rpzoomfit" data-rp-zoom="fit" aria-label="Fit the whole run" title="Fit the whole run in the strip (0)">Fit</button></div>
        </div>
        <div class="rpstrip">
          <div class="rpstripnames"><div class="rpstripaxisgap"></div>${names}</div>
          <div class="rpscroll" data-rp-scroll>
          <div class="rprails" data-rp-rails role="slider" tabindex="0" aria-label="Replay position" aria-valuemin="0" aria-valuemax="${Math.round(total)}" aria-valuenow="0" aria-valuetext="${esc(replayPositionLabel(alignment, 0))}">
            <div class="rpaxis" data-rp-axis></div>
            ${alignment ? alignment.segments.slice(1).map((segment) => `<div class="rpsegline" style="left:${pct(segment.startMs)}" aria-hidden="true"></div>`).join('') : ''}
            ${rails}
            <div class="rphead" data-rp-head style="left:0%"></div>
            <div class="rphoverline" data-rp-hoverline hidden></div>
            <div class="rphover" data-rp-hover hidden></div>
          </div>
          </div>
          <div class="rpovgap" aria-hidden="true"></div>
          <div class="rpoverview" data-rp-overview aria-hidden="true" title="The whole run — drag across it to zoom to that stretch; drag the window, or its edges, to move or resize it">
            <div class="rpovlanes">${overview}</div>
            <div class="rpovhead" data-rp-ovhead></div>
            <div class="rpovsel" data-rp-ovsel hidden></div>
            <div class="rpovwin" data-rp-ovwin><span class="rpovgrip" data-edge="l"></span><span class="rpovgrip" data-edge="r"></span></div>
          </div>
        </div>
      </div>`;
  };
  // Replay's live driver. Playback repaints on every animation frame, so nothing here re-renders:
  // the shell is stamped once and this mutates the pieces that changed. Playhead position and the
  // followed device are view state (st.trailT / st.trailLane), not route state — a shared link
  // should open at the start, not wherever the sender paused.
  let trailReplayStop: (() => void) | null = null;
  let trailReplayKeys: ((e: KeyboardEvent) => void) | null = null;
  // Every render tears the transport down, because its loop would paint into detached nodes. A
  // redraw that only refreshes the stage's own data — the post-inflation one, which lands while the
  // reader is watching — must not read as a pause. That render sets this, and the rewiring below
  // consumes it and picks the run back up where it was. Navigation does not set it, so leaving the
  // view still stops playback.
  let trailReplayResume = false;
  // An inflation-and-redraw is in flight, so a render while it runs does not arm a second one.
  /**
   * A lane's memory readings on whatever clock the view is drawing.
   *
   * Two moves, in this order. Aligned, the readings follow the steps they were taken during, so
   * they must be remapped before anything measures them against the axis. Then they are clamped to
   * the axis, because capture forces a final reading as it stops and that one lands past the end.
   *
   * Both the shell's rails and the imperative readout go through here, so they cannot disagree
   * about where a reading is.
   */
  const trailLaneMemoryOnAxis = (lane: number, totalMs: number, alignment: ReplayAlignment | null): ReplayMemorySeries | null => {
    const series = trailLaneMemory(lane);
    if (!series) return null;
    const onClock = alignment ? remapMemorySeries(series, (t) => alignment.toAligned(lane, t)) : series;
    return clampMemorySeries(onClock, totalMs);
  };
  let trailReplayInflating = false;
  /** A Replay that opened while a batch was in flight, waiting its turn — see armReplayInflation. */
  let trailReplayRearm: (() => void) | null = null;
  /**
   * Kick the inflation the Replay memory rails need, and redraw once it lands.
   *
   * Replay reads the session event streams, which a large payload carries compressed and inflates
   * lazily. BOTH Replay entry points need this — a run's own Replay tab and Compare's share the
   * renderer, so a rail that is empty in one and drawn in the other is the same rail.
   *
   * Gated on SETTLED, not on data: a failed inflate settles with null, and asking the accessor
   * instead would re-arm on every render. Armed once, not once per render: each redraw tears the
   * whole Replay view down and rebuilds it, and one redraw per render while inflation is in flight
   * would do that repeatedly.
   *
   * A Replay that opens while a batch is still in flight is remembered rather than dropped. The
   * batch finishes holding the FIRST view's "is this still showing" question, which by then answers
   * no, so its redraw is skipped — and the view now on screen would sit with empty rails until
   * something unrelated happened to re-render it.
   *
   * [redrawWhenSettled] is for that second view specifically: it drew empty because the data had
   * not landed, so when its turn comes and there is nothing left to wait for, the redraw is the
   * whole point rather than a no-op.
   */
  const armReplayInflation = (sessions: Array<SessionPayload | undefined>, stillShowing: () => boolean, redrawWhenSettled = false) => {
    const redraw = () => {
      // The rails gaining their readings is not a reason to stop the run the reader is already
      // watching, so this redraw asks the rewiring to pick playback back up.
      trailReplayResume = Boolean(trailReplayStop);
      render(true);
    };
    if (trailReplayInflating) {
      trailReplayRearm = () => armReplayInflation(sessions, stillShowing, true);
      return;
    }
    const pending = sessions.filter((s) => s && !eventsInflater.settled(s));
    if (!pending.length) {
      if (redrawWhenSettled && stillShowing()) redraw();
      return;
    }
    trailReplayInflating = true;
    Promise.all(pending.map((s) => ensureEventsInflated(s)))
      .catch(() => null)
      .then(() => {
        trailReplayInflating = false;
        const rearm = trailReplayRearm;
        trailReplayRearm = null;
        // A redraw re-arms whoever is on screen now, so the waiting view is served by it and does
        // not also need its turn.
        if (stillShowing()) redraw();
        else if (rearm) rearm();
      });
  };
  const stopTrailReplay = () => {
    if (!trailReplayStop) return;
    const stop = trailReplayStop;
    trailReplayStop = null;
    stop();
  };
  // Registered by the wiring so a re-render can silence the media elements it created: the new
  // render replaces the <video> nodes, but a DETACHED element goes on playing, so a lane's
  // recording would keep decoding forever behind whatever the reader navigated to. Separate from
  // stopTrailReplay because pausing the transport must not deregister the teardown.
  let trailReplayMediaStop: (() => void) | null = null;
  const stopTrailReplayMedia = () => {
    if (!trailReplayMediaStop) return;
    const quiet = trailReplayMediaStop;
    trailReplayMediaStop = null;
    quiet();
  };
  const wireTrailReplay = () => {
    trailReplayKeys = null;
    // Consumed here, before any early return, so an intent to resume can never outlive the render
    // that asked for it and restart playback on some later, unrelated wire pass.
    const resume = trailReplayResume;
    trailReplayResume = false;
    const wrap = root.querySelector<HTMLElement>('.rpwrap');
    if (!wrap) return;
    const lanes = trailLanes();
    const { timeline, alignment } = trailReplayTimeline(trailMatrix());
    if (!replayable(timeline)) return;
    const total = timeline.totalMs;
    // A lane's own clock at axis instant t: the axis itself on the wall clock; on the aligned one,
    // wherever that device actually was — which is what its recording has to be seeked to.
    const laneClock = (lane: number, t: number) => (alignment ? alignment.toLane(lane, t) : t);
    // A lane the axis has no step of to advance against is held at its start throughout, so its
    // recording holds its first frame — see [heldClipTimeAt]. On the wall clock every lane runs on
    // the axis's own clock and nothing is held.
    const laneHeldAtStart = (lane: number) => Boolean(alignment) && !(timeline.lanes[lane] || { steps: [] }).steps.length;
    const rails = wrap.querySelector<HTMLElement>('[data-rp-rails]');
    const scroller = wrap.querySelector<HTMLElement>('[data-rp-scroll]');
    const head = wrap.querySelector<HTMLElement>('[data-rp-head]');
    // ── Strip zoom ── the rails stretch to `s` viewports inside the scrolling viewport, like a
    // video editor's timeline, so a long run's tool calls stop overlapping. Everything on the
    // rails is placed in percent of the run, so only the width changes; the axis re-measures
    // itself (drawAxis is width-driven) and thins or thickens its ticks to match. View state
    // (st.trailStripZoom) like the playhead: a re-render restores it, a new session forgets it.
    let stripZoom: ReplayStripZoom = st.trailStripZoom || { s: 1, at: 0 };
    const strip = wrap.querySelector<HTMLElement>('.rpstrip');
    const overviewEl = wrap.querySelector<HTMLElement>('[data-rp-overview]');
    const overviewWin = wrap.querySelector<HTMLElement>('[data-rp-ovwin]');
    const overviewHead = wrap.querySelector<HTMLElement>('[data-rp-ovhead]');
    // ── Labels that appear as the strip widens ── a step's name inside its block, a tool's name
    // at its capture, each shown only when its room on the strip will hold a readable stub.
    const MIN_LABEL_PX = REPLAY_STRIP_MIN_LABEL_PX;
    const toolsByLane = [...wrap.querySelectorAll<HTMLElement>('[data-rp-rail]')].map((rail) => [...rail.querySelectorAll<HTMLElement>('[data-rp-tool]')]);
    const blockLabels = [...wrap.querySelectorAll<HTMLElement>('[data-rp-block]')].map((block) => ({ block, label: block.querySelector<HTMLElement>('[data-rp-blocklabel]'), start: +(block.dataset.start || 0), end: +(block.dataset.end || 0) }));
    const layoutStripLabels = () => {
      if (!rails) return;
      const zoomed = stripZoom.s > 1;
      const width = rails.clientWidth;
      toolsByLane.forEach((tools, laneIndex) => {
        const laneEnd = (timeline.lanes[laneIndex] || { endMs: total }).endMs;
        tools.forEach((tool, i) => {
          const at = +(tool.dataset.at || 0);
          const next = i + 1 < tools.length ? +(tools[i + 1].dataset.at || 0) : Math.max(at, laneEnd);
          const room = replayToolLabelRoom(next - at, total, width);
          tool.hidden = !zoomed || room < MIN_LABEL_PX;
          tool.dataset.room = String(room);
        });
      });
      blockLabels.forEach(({ label, start, end }) => {
        if (label) label.hidden = !zoomed || ((end - start) / total) * width < MIN_LABEL_PX;
      });
      stickBlockLabels();
    };
    // A block that starts off the left edge keeps its name at the edge of the view, so a zoomed
    // strip never shows a long nameless bar.
    const stickBlockLabels = () => {
      if (!rails || !scroller) return;
      const width = rails.clientWidth;
      const left = scroller.scrollLeft;
      blockLabels.forEach(({ label, start, end }) => {
        if (!label || label.hidden) return;
        const blockLeft = (start / total) * width;
        const blockWidth = ((end - start) / total) * width;
        // Slide the name to the view's left edge and shrink its room to what is left of the block,
        // so it ellipsizes at the block's end rather than running past it.
        const shift = Math.max(0, Math.min(blockWidth - MIN_LABEL_PX, left - blockLeft));
        label.style.transform = shift > 0 ? `translateX(${shift}px)` : '';
        label.style.maxWidth = shift > 0 ? `${Math.floor(blockWidth - shift)}px` : '';
      });
      // Tool names the same way, within the stretch up to the next capture.
      toolsByLane.forEach((tools) => tools.forEach((tool) => {
        if (tool.hidden) return;
        const room = +(tool.dataset.room || 0);
        const toolLeft = (+(tool.dataset.at || 0) / total) * width;
        const shift = Math.max(0, Math.min(room - MIN_LABEL_PX, left - toolLeft));
        tool.style.transform = shift > 0 ? `translateX(${shift}px)` : '';
        tool.style.maxWidth = `${Math.floor(room - shift)}px`;
      }));
    };
    // The overview's window and the strip's edge fades follow the scroll position, whatever moved it.
    const syncOverview = () => {
      if (!scroller) return;
      const full = scroller.scrollWidth || 1;
      if (overviewWin) {
        overviewWin.style.left = `${(scroller.scrollLeft / full) * 100}%`;
        overviewWin.style.width = `${Math.min(100, (scroller.clientWidth / full) * 100)}%`;
      }
      const zoomed = stripZoom.s > 1;
      scroller.classList.toggle('fadel', zoomed && scroller.scrollLeft > 1);
      scroller.classList.toggle('fader', zoomed && scroller.scrollLeft + scroller.clientWidth < full - 1);
    };
    // ── More devices than the strip's height cap ── the rows scroll vertically inside the rails'
    // viewport under a sticky ruler. The names column is clipped to the same box and follows its
    // scrollTop, which keeps row N beside name N; the playhead and hover line start at the visible
    // top so they stay on the ruler.
    const namesCol = wrap.querySelector<HTMLElement>('.rpstripnames');
    const syncRows = () => {
      if (!scroller) return;
      const top = scroller.scrollTop;
      if (namesCol && namesCol.scrollTop !== top) namesCol.scrollTop = top;
      if (rails) rails.style.setProperty('--rp-scroll-y', `${top}px`);
      if (strip) strip.classList.toggle('rpmorebelow', top + scroller.clientHeight < scroller.scrollHeight - 1);
    };
    // Scrolls the rows so a followed device's rail is in view — ↑/↓ can pick one that is off it.
    const revealRail = (index: number) => {
      const rail = scroller && wrap.querySelector<HTMLElement>(`[data-rp-rail="${index}"]`);
      if (!scroller || !rail) return;
      const view = scroller.getBoundingClientRect();
      const axis = wrap.querySelector<HTMLElement>('[data-rp-axis]');
      const rect = rail.getBoundingClientRect();
      // The view ends above the scroller's bottom padding, so revealing the last row reaches the end.
      const viewPx = scroller.clientHeight - (parseFloat(getComputedStyle(scroller).paddingBottom) || 0);
      const next = revealReplayRow(scroller.scrollTop, viewPx, axis ? axis.getBoundingClientRect().bottom - view.top : 0, rect.top - view.top + scroller.scrollTop, rect.height);
      if (next != null) scroller.scrollTop = next;
    };
    const stripViewport = () => (scroller ? scroller.clientWidth : 0);
    const stripZoomMax = () => replayStripZoomMax(total, stripViewport());
    const applyStripZoom = (next: ReplayStripZoom) => {
      stripZoom = { s: Math.max(1, Math.min(stripZoomMax(), next.s)), at: Math.max(0, Math.min(1, next.at)) };
      st.trailStripZoom = stripZoom.s > 1 ? stripZoom : null;
      if (rails) rails.style.setProperty('--rp-zoom', String(stripZoom.s));
      // Scrollable only when zoomed: at 1× a mark at the run's very end overshoots by a pixel or
      // two, and that must not become a scrollbar.
      if (scroller) scroller.classList.toggle('rpzoomed', stripZoom.s > 1);
      if (strip) strip.classList.toggle('rpzoomed', stripZoom.s > 1);
      // Reading scrollWidth after the width change forces the layout, so the scroll lands on the
      // new width and not the old one.
      if (scroller) scroller.scrollLeft = stripZoom.at * scroller.scrollWidth;
      wrap.querySelectorAll<HTMLButtonElement>('[data-rp-zoom]').forEach((btn) => {
        btn.disabled = btn.dataset.rpZoom === 'in' ? stripZoom.s >= stripZoomMax() - 1e-6 : stripZoom.s <= 1;
      });
      const level = wrap.querySelector<HTMLElement>('[data-rp-zoomlvl]');
      // How much of the run is in view, as a trace viewer's breadcrumb reads — "4.2 s" says more
      // than "12×" to someone looking for a tool call.
      if (level) {
        level.textContent = fmtReplaySpan(total / stripZoom.s);
        level.title = stripZoom.s > 1 ? `Showing ${fmtReplaySpan(total / stripZoom.s)} of ${fmtReplaySpan(total)}` : `The whole run, ${fmtReplaySpan(total)}`;
      }
      drawAxis();
      syncOverview();
      layoutStripLabels();
      // Zoomed rows are taller, so the rows may start or stop overflowing the cap.
      syncRows();
    };
    // Zoom about an instant: what is under `anchorPx` of the viewport stays there.
    const zoomStripAt = (factor: number, anchorFrac: number, anchorPx: number) => {
      applyStripZoom(zoomReplayStrip(stripZoom, factor, anchorFrac, anchorPx, stripViewport(), stripZoomMax()));
    };
    // Buttons and keys zoom about the playhead when it is in view — the instant the reader is
    // looking at — and about the middle of the view when it is not.
    const zoomStripAtHead = (factor: number) => {
      if (!scroller || !rails) return;
      const frac = total > 0 ? st.trailT / total : 0;
      const headPx = frac * rails.clientWidth - scroller.scrollLeft;
      if (headPx >= 0 && headPx <= scroller.clientWidth) zoomStripAt(factor, frac, headPx);
      else zoomStripAt(factor, rails.clientWidth > 0 ? (scroller.scrollLeft + scroller.clientWidth / 2) / rails.clientWidth : 0.5, scroller.clientWidth / 2);
    };
    let axisFrame = 0;
    const fitStrip = () => applyStripZoom({ s: 1, at: 0 });
    const zoomToRange = (startFrac: number, endFrac: number) => applyStripZoom(rangeReplayStrip(startFrac, endFrac, stripZoomMax()));
    // A/D pan a quarter of the view, the WASD scheme trace viewers share.
    const panStrip = (dir: number) => { if (scroller) scroller.scrollLeft += dir * scroller.clientWidth * 0.25; };
    wrap.querySelectorAll<HTMLButtonElement>('[data-rp-zoom]').forEach((btn) => {
      btn.onclick = () => {
        if (btn.dataset.rpZoom === 'fit') fitStrip();
        else zoomStripAtHead(btn.dataset.rpZoom === 'in' ? 1.5 : 1 / 1.5);
      };
    });
    if (scroller && rails) {
      // ⌘/ctrl + wheel is how a trackpad reports a pinch, and how editors zoom their timeline;
      // a plain wheel is left alone so it scrolls the rows (then the page) and a sideways swipe
      // still pans.
      // Non-passive so the browser's own page zoom can be declined.
      scroller.addEventListener('wheel', (e: WheelEvent) => {
        if (!e.ctrlKey && !e.metaKey) return;
        e.preventDefault();
        const rect = rails.getBoundingClientRect();
        const frac = rect.width > 0 ? Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width)) : 0.5;
        zoomStripAt(Math.exp(-e.deltaY * 0.01), frac, e.clientX - scroller.getBoundingClientRect().left);
      }, { passive: false });
      // Double-click a step to zoom to it, with a little of its neighbours either side — the
      // trace viewer's "zoom to this slice". The first click of the pair seeks, as any click does.
      // The block is found by hit-testing the pointer, not from the event's target: the scrub's
      // pointer capture retargets the pointerup, and with it the click and dblclick, to the rails.
      // It walks the whole stack under the pointer, not just the top element, so a capture tick or
      // action pip drawn over the block does not hide it.
      rails.addEventListener('dblclick', (e: MouseEvent) => {
        const hit = (el: Element | null) => (el && rails.contains(el) ? el.closest('[data-rp-block]') as HTMLElement | null : null);
        const block = hit(e.target instanceof Element ? e.target : null)
          || document.elementsFromPoint(e.clientX, e.clientY).map(hit).find(Boolean)
          || null;
        if (!block) return;
        const start = +(block.dataset.start || 0) / total;
        const end = +(block.dataset.end || 0) / total;
        const pad = (end - start) * 0.06;
        zoomToRange(start - pad, end + pad);
      });
      // The names column is clipped, not a scroller, so a wheel over it scrolls the rows it names.
      // Only while the rows can still move that way: at either end the page gets the wheel.
      if (namesCol) namesCol.addEventListener('wheel', (e: WheelEvent) => {
        if (e.ctrlKey || e.metaKey || !e.deltaY) return;
        const before = scroller.scrollTop;
        scroller.scrollTop += e.deltaMode === 1 ? e.deltaY * 16 : e.deltaY;
        if (scroller.scrollTop !== before) e.preventDefault();
      }, { passive: false });
      // A pan by scrollbar or swipe is view state too, or the next re-render would snap back.
      scroller.addEventListener('scroll', () => {
        syncRows();
        syncOverview();
        stickBlockLabels();
        if (stripZoom.s > 1 && !alignment && !axisFrame) axisFrame = requestAnimationFrame(() => { axisFrame = 0; drawAxis(); });
        if (stripZoom.s <= 1 || !scroller.scrollWidth) return;
        stripZoom = { s: stripZoom.s, at: scroller.scrollLeft / scroller.scrollWidth };
        st.trailStripZoom = stripZoom;
      }, { passive: true });
      // The overview is how a trace viewer is navigated: drag across it to zoom to that stretch,
      // drag the window to move it, drag the window's edges to resize it — and a click beside the
      // window when zoomed centres it there.
      const overviewSel = wrap.querySelector<HTMLElement>('[data-rp-ovsel]');
      if (overviewEl && overviewWin) {
        type Drag = { mode: 'move'; offsetPx: number } | { mode: 'edge'; fixedFrac: number } | { mode: 'select'; fromFrac: number; moved: boolean };
        let drag: Drag | null = null;
        const fracAt = (clientX: number) => {
          const rect = overviewEl.getBoundingClientRect();
          return rect.width > 0 ? Math.max(0, Math.min(1, (clientX - rect.left) / rect.width)) : 0;
        };
        const shown = () => ({ a: scroller.scrollLeft / (scroller.scrollWidth || 1), b: (scroller.scrollLeft + scroller.clientWidth) / (scroller.scrollWidth || 1) });
        overviewEl.onpointerdown = (e: PointerEvent) => {
          e.preventDefault();
          const target = e.target instanceof Element ? e.target : null;
          const edge = target && target.closest('.rpovgrip') as HTMLElement | null;
          const zoomed = stripZoom.s > 1;
          if (zoomed && edge) {
            const { a, b } = shown();
            drag = { mode: 'edge', fixedFrac: edge.dataset.edge === 'l' ? b : a };
          } else if (zoomed && target && target.closest('[data-rp-ovwin]')) {
            drag = { mode: 'move', offsetPx: e.clientX - overviewWin.getBoundingClientRect().left };
          } else {
            drag = { mode: 'select', fromFrac: fracAt(e.clientX), moved: false };
          }
          overviewEl.classList.add('dragging');
          try { overviewEl.setPointerCapture(e.pointerId); } catch { /* no active pointer */ }
        };
        overviewEl.onpointermove = (e: PointerEvent) => {
          if (!drag) return;
          const rect = overviewEl.getBoundingClientRect();
          if (!(rect.width > 0)) return;
          if (drag.mode === 'move') {
            scroller.scrollLeft = ((e.clientX - rect.left - drag.offsetPx) / rect.width) * scroller.scrollWidth;
          } else if (drag.mode === 'edge') {
            zoomToRange(drag.fixedFrac, fracAt(e.clientX));
          } else if (overviewSel) {
            const to = fracAt(e.clientX);
            if (!drag.moved && Math.abs(to - drag.fromFrac) * rect.width < 4) return;
            drag.moved = true;
            overviewSel.hidden = false;
            overviewSel.style.left = `${Math.min(drag.fromFrac, to) * 100}%`;
            overviewSel.style.width = `${Math.abs(to - drag.fromFrac) * 100}%`;
          }
        };
        overviewEl.onpointerup = (e: PointerEvent) => {
          if (drag && drag.mode === 'select') {
            if (drag.moved) zoomToRange(drag.fromFrac, fracAt(e.clientX));
            else if (stripZoom.s > 1) {
              const { a, b } = shown();
              const half = (b - a) / 2;
              scroller.scrollLeft = (fracAt(e.clientX) - half) * scroller.scrollWidth;
            }
          }
          drag = null;
          if (overviewSel) overviewSel.hidden = true;
          overviewEl.classList.remove('dragging');
        };
        overviewEl.onpointercancel = () => { drag = null; if (overviewSel) overviewSel.hidden = true; overviewEl.classList.remove('dragging'); };
        // A plain wheel over the navigator pans, as a mouse without a sideways wheel has no other
        // way to; ⌘/ctrl-wheel still zooms, like it does on the strip.
        overviewEl.addEventListener('wheel', (e: WheelEvent) => {
          e.preventDefault();
          if (e.ctrlKey || e.metaKey) {
            const rect = overviewEl.getBoundingClientRect();
            const frac = rect.width > 0 ? Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width)) : 0.5;
            const headPx = frac * rails.clientWidth - scroller.scrollLeft;
            zoomStripAt(Math.exp(-e.deltaY * 0.01), frac, Math.max(0, Math.min(scroller.clientWidth, headPx)));
            return;
          }
          scroller.scrollLeft += (Math.abs(e.deltaX) > Math.abs(e.deltaY) ? e.deltaX : e.deltaY) * (scroller.scrollWidth / Math.max(1, overviewEl.clientWidth)) * 0.25;
        }, { passive: false });
      }
    }
    const clock = wrap.querySelector<HTMLElement>('[data-rp-clock]');
    const playBtn = wrap.querySelector<HTMLElement>('[data-rp-play]');
    const el = <T extends Element = HTMLElement>(selector: string) => wrap.querySelector<T>(selector);
    // Frames come out of the archive as blob/data URLs, so warming them costs no network — but a
    // cold decode still lands as a blank pane mid-playback. Ask for all of them up front.
    // A recording's still is left alone: the recording itself is what plays there.
    timeline.lanes.forEach((lane) => lane.captures.forEach((capture) => {
      if (videoShotCaptureId(capture.file) != null) return;
      const src = trailShotSrc(lane.index, capture.file);
      if (src && typeof Image === 'function') { const warm = new Image(); warm.src = src; }
    }));
    // Per-lane paint memo: which of the two stacked images is showing, and what it is showing, so
    // an unchanged lane is left completely alone.
    const shown = timeline.lanes.map(() => ({ layer: 0, file: '', step: NaN, phase: '', marks: '', video: -1, aspect: '', mem: '' }));
    // The same series the shell drew its rails from — literally the same helper, so the two cannot
    // disagree about the axis; the live readout in each pane head follows the playhead through them.
    const memory = timeline.lanes.map((lane) => trailLaneMemoryOnAxis(lane.index, timeline.totalMs, alignment));
    let playing = false;
    // The frame box is what everything inside a pane is positioned against, so it is set from the
    // pixel dimensions of whatever is actually on screen — anything else and the marks are drawn in
    // the wrong space. As a plain w/h number, because the CSS has to multiply by it.
    const setAspect = (lane: number, w: number, h: number) => {
      const memo = shown[lane];
      if (!memo || !(w > 0) || !(h > 0)) return;
      const aspect = w / h;
      // Sub-percent wobble between captures is held, not applied (aspectHeld) — re-deriving the
      // frame's width from every capture nudged the picture sideways all through playback.
      if (aspectHeld(Number(memo.aspect), aspect)) return;
      memo.aspect = String(aspect);
      const frame = el(`[data-rp-frame="${lane}"]`);
      if (frame) frame.style.setProperty('--rp-ar', memo.aspect);
    };
    // One media element per recording a lane has (usually one; one per bind for a device bound
    // again), plus the duration its clock needs. Duration only exists once the browser has read the
    // container, so until then videoClipTimeAt declines and the lane shows screenshots — the pane
    // is never blank waiting on metadata. The metadata lands after the first paint, and nothing else
    // repaints a paused replay, so learning a duration repaints — otherwise the lane stays on "no
    // capture yet" over a loaded recording until the reader plays or scrubs. Bound once paint exists.
    let repaintForMedia = () => {};
    type ReplayMedia = { vid: HTMLVideoElement; clip: VideoClip; t0: number | null; duration: number | null };
    const media: Array<ReplayMedia[] | null> = timeline.lanes.map((lane) => {
      const entries = trailClips(lane.index).map((clip, n): ReplayMedia | null => {
        const vid = el<HTMLVideoElement>(`[data-rp-vid="${lane.index}"][data-rp-seg="${n}"]`);
        if (!vid) return null;
        const entry: ReplayMedia = { vid, clip, t0: trailLaneT0(lane.index), duration: null };
        const readDuration = () => {
          const learned = entry.duration == null && Number.isFinite(vid.duration) && vid.duration > 0;
          if (Number.isFinite(vid.duration) && vid.duration > 0) entry.duration = vid.duration;
          if (learned) repaintForMedia();
          // Sizing the frame from the video's own pixels keeps the pane's aspect honest even before
          // a single screenshot has loaded — from the recording on screen, or the first before any is.
          const memo = shown[lane.index];
          if (memo && (memo.video < 0 ? n === 0 : memo.video === n)) setAspect(lane.index, vid.videoWidth, vid.videoHeight);
        };
        vid.onloadedmetadata = readDuration;
        vid.ondurationchange = readDuration;
        readDuration();
        return entry;
      }).filter((entry): entry is ReplayMedia => entry != null);
      return entries.length ? entries : null;
    });
    const liveClip = (lane: number, t: number) => {
      const entries = media[lane];
      return entries ? heldClipsTimeAt(entries, entries[0].t0, laneClock(lane, t), laneHeldAtStart(lane)) : null;
    };
    stopTrailReplayMedia();
    trailReplayMediaStop = () => media.flatMap((entries) => entries || []).forEach((entry) => {
      entry.vid.onloadedmetadata = null;
      entry.vid.ondurationchange = null;
      entry.vid.pause();
      // Dropping the source is what actually frees the decoder; pause alone leaves it resident.
      entry.vid.removeAttribute('src');
      if (entry.vid.load) entry.vid.load();
    });
    // The interaction overlay: every mark still lingering at t, drawn over the frame in the same
    // percentage space the timeline's own overlay uses (markHtml), so a tap in Replay sits exactly
    // where that step's screenshot would have put it. Rebuilt only when the live set changes —
    // re-stamping identical HTML every frame would restart the animation on each one.
    const paintMarks = (lane: ReplayLane, t: number, memo: { marks: string }) => {
      const box = el(`[data-rp-marks="${lane.index}"]`);
      if (!box) return;
      const windowMs = markWindowMs(TRAIL_MARK_LINGER_MS, st.trailSpeed, playing);
      const live = laneMarksAt(lane, t, windowMs, TRAIL_MARK_MAX);
      const key = live.map((event) => `${event.atMs}:${event.mark.kind}`).join('|');
      if (key === memo.marks) return;
      memo.marks = key;
      // Oldest first, so the freshest mark is the one on top and the one that pinged last.
      box.innerHTML = live.map((event, n) =>
        `<div class="rpmark">${markHtml({ i: `rp${lane.index}x${n}`, mark: event.mark })}</div>`).join('');
    };
    const paintLane = (lane: ReplayLane, t: number) => {
      const state = laneStateAt(lane, t);
      const memo = shown[lane.index];
      const chip = el(`[data-rp-chip="${lane.index}"]`);
      // NaN before the lane's first step, which is also what the memo starts at: the pane's initial
      // markup is already the blank chip, and only a lane that has shown a step needs resetting.
      const stepNum = state.step ? state.step.num : NaN;
      if (!Object.is(memo.step, stepNum)) {
        memo.step = stepNum;
        const view = replayChipFor(state.step);
        const num = chip?.querySelector('.rpchipnum');
        const txt = chip?.querySelector('.rpchiptxt');
        if (num) num.textContent = view.num;
        if (txt) txt.textContent = view.label;
        if (chip) chip.className = view.outcome ? `rpchip ${view.outcome}` : 'rpchip';
        const open = el(`[data-rp-open="${lane.index}"]`) as HTMLButtonElement | null;
        // The Open→ target follows the playhead: it opens whatever step this device is on now.
        // Keyed by SESSION — openSession's index — where everything else here is lane-positional.
        if (open) {
          if (view.openHeaderId != null) open.dataset.trailOpen = `${(lanes[lane.index] || {}).session}:${view.openHeaderId}`;
          open.disabled = view.openHeaderId == null;
        }
      }
      if (state.phase !== memo.phase) {
        memo.phase = state.phase;
        const status = el(`[data-rp-status="${lane.index}"]`);
        if (status) {
          // A crashed lane's terminal state is WHERE IT DIED, not "done" in passing green — the
          // instant here is the same one the strip's ✕ badge marks.
          const failed = state.phase === 'done' && lane.failure;
          status.textContent = failed
            ? `failed ${replayAt(alignment, (lane.failure as ReplayLaneFailure).atMs)}`
            : state.phase === 'done' ? `done ${replayAt(alignment, lane.endMs)}` : '';
          status.className = `rpstatus ${failed ? 'failed' : state.phase}`;
        }
        const pane = el(`[data-rp-lane="${lane.index}"]`);
        if (pane) pane.className = `rplane ${state.phase}${st.trailLane === lane.index ? ' selected' : ''}`;
      }
      paintMarks(lane, t, memo);
      // The app's memory at the playhead. Keyed on the reading, so a scrub within one reading's
      // span touches nothing; between the process dying and its next reading there is no figure.
      const series = memory[lane.index];
      if (series) {
        const sample = memorySampleAt(series, t);
        const key = sample ? String(sample.atMs) : (t >= series.samples[0].atMs ? 'gone' : '');
        if (key !== memo.mem) {
          memo.mem = key;
          const readout = el(`[data-rp-mem="${lane.index}"]`);
          if (readout) {
            readout.textContent = sample ? fmtMemoryKb(sample.usedKb) : key === 'gone' ? 'app not running' : '';
            readout.title = sample ? `${describeMemorySample(series, sample)} · at ${replayAt(alignment, sample.atMs)}` : `The app's ${series.kind} at the playhead`;
            readout.classList.toggle('gone', key === 'gone');
          }
        }
      }
      // A lane that recorded plays its recording wherever the recording reaches; outside that span
      // (before it started rolling, past where it stopped) it falls back to captures, which may
      // well be fresher than the video's last frame.
      // A device bound twice has a recording per bind, and the playhead picks which one is on.
      const entries = media[lane.index];
      const live = liveClip(lane.index, t);
      const active = live ? live.index : -1;
      const onVideo = active >= 0;
      const clip = onVideo && entries ? entries[active] : null;
      if (active !== memo.video) {
        memo.video = active;
        (entries || []).forEach((entry, n) => {
          entry.vid.classList.toggle('on', n === active);
          if (n !== active && !entry.vid.paused) entry.vid.pause();
        });
        // Handing the frame's shape over with the picture. A recording and a capture of the same
        // device need not agree — a rotated capture is a different rectangle — and the marks belong
        // to whichever one is actually on screen.
        const held = el<HTMLImageElement>(`[data-rp-img="${lane.index}:${memo.layer}"]`);
        if (onVideo && clip) setAspect(lane.index, clip.vid.videoWidth, clip.vid.videoHeight);
        else if (held) setAspect(lane.index, held.naturalWidth, held.naturalHeight);
        // The still layers step aside rather than being torn down, so leaving the video's span
        // resumes the cross-fade from whatever it was last showing.
        wrap.querySelectorAll<HTMLElement>(`[data-rp-img^="${lane.index}:"]`).forEach((img) => {
          img.classList.toggle('under', onVideo);
        });
      }
      const file = state.capture ? state.capture.file : '';
      const waiting = el(`[data-rp-waiting="${lane.index}"]`);
      // An empty pane means one of two different things — the device hasn't reached the trail yet,
      // or it is working on a step that hasn't captured anything so far. A lane on video is never
      // waiting: the recording covers the idle stretches a screenshot lane has nothing for.
      if (waiting) {
        waiting.hidden = Boolean(file) || onVideo;
        waiting.textContent = state.phase === 'pending' ? 'not started' : 'no capture yet';
      }
      if (file === memo.file) return;
      memo.file = file;
      if (!file) {
        // Scrubbing back before a lane's first capture has to empty the frame, not just label it:
        // leaving the last capture up put "no capture yet" over a screenshot from further along the
        // run, which reads as the device being on a screen it had not reached.
        wrap.querySelectorAll<HTMLElement>(`[data-rp-img^="${lane.index}:"]`).forEach((img) => img.classList.remove('on'));
        return;
      }
      // The incoming capture slides in over the outgoing one: two stacked layers, and the swap waits
      // for the decode so a half-painted frame never animates in.
      const next = memo.layer === 0 ? 1 : 0;
      const incoming = el<HTMLImageElement>(`[data-rp-img="${lane.index}:${next}"]`);
      const outgoing = el<HTMLImageElement>(`[data-rp-img="${lane.index}:${memo.layer}"]`);
      const src = trailShotSrc(lane.index, file);
      if (!incoming || !src) return;
      const flip = () => {
        // A later capture may have overtaken this one while it decoded; the memo is the referee.
        if (memo.file !== file) return;
        if (memo.video < 0) setAspect(lane.index, incoming.naturalWidth, incoming.naturalHeight);
        incoming.classList.add('on');
        if (outgoing) outgoing.classList.remove('on');
        memo.layer = next;
      };
      incoming.onload = flip;
      incoming.onerror = flip;
      incoming.src = src;
      if (incoming.complete) flip();
    };
    // Keeping a recording on the shared clock. While playing, the element plays ITSELF at the
    // replay's speed and is only corrected when it drifts — seeking every animation frame is what
    // makes scrubbed video stutter, because each seek discards the decode pipeline. Paused, the
    // position is authoritative and set exactly.
    const DRIFT_TOLERANCE_SEC = 0.25;
    const syncMedia = (t: number) => {
      media.forEach((entries, index) => {
        if (!entries) return;
        const live = liveClip(index, t);
        // Only the recording on screen rolls; a lane's other binds wait paused for their stretch.
        entries.forEach((other, n) => { if ((!live || n !== live.index) && !other.vid.paused) other.vid.pause(); });
        if (!live) return;
        const entry = entries[live.index];
        const want = live.at;
        // A lane waiting at the end of an aligned segment has a clock that isn't moving: its
        // recording holds the frame it ended the step on, exactly as if the replay were paused.
        if (!playing || (alignment && alignment.frozenAt(index, t))) {
          if (!entry.vid.paused) entry.vid.pause();
          if (Math.abs(entry.vid.currentTime - want) > 0.01) entry.vid.currentTime = want;
          return;
        }
        // The rate carries the clip's own duration/window scale, not just the UI speed: playing at
        // the bare speed walks off the clock at that ratio and turns the drift correction below into
        // a seek about once a second. A rate the element refuses throws, and this runs inside the
        // playback loop — an uncaught throw here would stop every lane, not just this one, so a
        // refusal degrades to the drift correction doing the synchronizing on its own.
        try {
          entry.vid.playbackRate = videoClipRate(entry.clip, entry.duration, st.trailSpeed);
        } catch (e) { /* keep playing at whatever rate the element kept */ }
        if (Math.abs(entry.vid.currentTime - want) > DRIFT_TOLERANCE_SEC) entry.vid.currentTime = want;
        // Autoplay policy can refuse a muted play() in some embeddings; the lane then simply holds
        // its frame rather than the whole replay failing.
        if (entry.vid.paused && entry.vid.play) { const p = entry.vid.play(); if (p && p.catch) p.catch(() => {}); }
      });
    };
    // `follow` pages a zoomed strip to keep the playhead in view — for playback and seeks, not
    // the first paint, which must keep the scroll a re-render just restored.
    const paint = (t: number, follow = true) => {
      st.trailT = clampTime(t, total);
      timeline.lanes.forEach((lane) => paintLane(lane, st.trailT));
      syncMedia(st.trailT);
      const at = `${(st.trailT / total) * 100}%`;
      if (head) head.style.left = at;
      // On a zoomed strip the view pages to keep the playhead in it, as an editor's does.
      if (follow && scroller && rails && stripZoom.s > 1 && total > 0) {
        const next = followReplayHead(scroller.scrollLeft, scroller.clientWidth, (st.trailT / total) * rails.clientWidth);
        if (next != null) scroller.scrollLeft = next;
      }
      if (overviewHead) overviewHead.style.left = at;
      if (clock) clock.textContent = replayPositionText(alignment, st.trailT, total);
      if (rails) {
        rails.setAttribute('aria-valuenow', String(Math.round(st.trailT)));
        rails.setAttribute('aria-valuetext', replayPositionLabel(alignment, st.trailT));
      }
    };
    // Where the view first opened, and so where the head still is if the reader has not moved it. The
    // opening only weighs recordings that have loaded (replayRecordingStartsMs), so one that loads
    // after the first paint may move it earlier — while the head is still where it was opened.
    let opened: number | null = null;
    const openingMs = () => clampTime(replayOpeningMs(timeline.firstCaptureMs, replayRecordingStartsMs(
      timeline.lanes.map((lane) => ({ index: lane.index, heldAtStart: laneHeldAtStart(lane.index), recordings: media[lane.index] || [] })),
      alignment,
    )), total);
    // Playing repaints every frame already; paused, redo the instant on screen in place.
    repaintForMedia = () => {
      if (playing || st.trailT < 0) return;
      if (opened != null && st.trailT === opened) opened = openingMs();
      else opened = null;
      paint(opened ?? st.trailT, false);
    };
    // Also the authority on whether the recordings should be rolling: syncMedia reads this flag, so
    // every route into and out of playback (button, space, scrub, the loop's own end) moves the
    // video with it and no path can leave a lane playing on underneath a paused replay.
    const setPlaying = (on: boolean) => {
      playing = on;
      if (!on) media.flatMap((entries) => entries || []).forEach((entry) => { if (!entry.vid.paused) entry.vid.pause(); });
      if (!playBtn) return;
      playBtn.innerHTML = on
        ? '<span class="transporticon stopicon" aria-hidden="true"></span>'
        : '<svg class="transporticon playicon" viewBox="0 0 24 24" aria-hidden="true"><path d="M7 3.5v17L20 12Z" fill="currentColor"/></svg>';
      playBtn.setAttribute('aria-label', on ? 'Pause the replay' : 'Play the replay');
      playBtn.setAttribute('title', on ? 'Pause (space)' : 'Play (space)');
    };
    const play = () => {
      // Playing from the end restarts: the alternative is a play button that does nothing.
      const from = st.trailT >= total ? 0 : st.trailT;
      setPlaying(true);
      paint(from);
      trailReplayStop = startPlaybackLoop(() => st.trailSpeed, (elapsed) => {
        const at = from + elapsed;
        paint(at);
        if (at < total) return true;
        // Stop at the end and stay there, so the last state of every device is what you're left
        // looking at.
        trailReplayStop = null;
        setPlaying(false);
        return false;
      });
    };
    const pause = () => { stopTrailReplay(); setPlaying(false); };
    const seek = (t: number) => { pause(); paint(t); };
    if (playBtn) playBtn.onclick = () => { if (trailReplayStop) pause(); else play(); };
    const speedBtn = wrap.querySelector<HTMLElement>('[data-rp-speed]');
    if (speedBtn) speedBtn.onclick = () => {
      st.trailSpeed = TRAIL_SPEEDS[(TRAIL_SPEEDS.indexOf(st.trailSpeed) + 1) % TRAIL_SPEEDS.length];
      speedBtn.textContent = `${st.trailSpeed}×`;
      // The rAF loop reads the new multiplier on its own next tick, but a rolling media element
      // keeps its old rate until told, and the mark linger window is speed-scaled too.
      syncMedia(st.trailT);
    };
    // Following a device: its rail is outlined, and the arrow keys switch from the trail's own step
    // boundaries to that device's captures.
    const applySelection = () => {
      wrap.querySelectorAll<HTMLElement>('[data-rp-pick]').forEach((pick) => {
        const on = st.trailLane === +pick.dataset.rpPick!;
        if (pick.hasAttribute('aria-pressed')) pick.setAttribute('aria-pressed', String(on));
      });
      wrap.querySelectorAll<HTMLElement>('[data-rp-rail]').forEach((rail) => {
        rail.classList.toggle('selected', st.trailLane === +rail.dataset.rpRail!);
      });
      wrap.querySelectorAll<HTMLElement>('[data-rp-lane]').forEach((pane) => {
        pane.classList.toggle('selected', st.trailLane === +pane.dataset.rpLane!);
      });
      wrap.querySelectorAll<HTMLElement>('.rpstripname').forEach((name) => {
        name.classList.toggle('selected', st.trailLane === +name.dataset.rpPick!);
      });
    };
    const selectLane = (index: number | null) => {
      st.trailLane = index != null && timeline.lanes[index] ? index : null;
      applySelection();
      if (st.trailLane != null) revealRail(st.trailLane);
    };
    wrap.querySelectorAll<HTMLElement>('[data-rp-pick]').forEach((pick) => {
      pick.onclick = (e) => { if (e) e.stopPropagation(); const index = +pick.dataset.rpPick!; selectLane(st.trailLane === index ? null : index); };
    });
    // A data track's name expands or collapses it in place: the rail is already drawn, so a re-render
    // (which would reload every pane's recording mid-playback) buys nothing. The state lives in `st`
    // so the next render draws the track the way the reader left it.
    wrap.querySelectorAll<HTMLButtonElement>('[data-rp-track]').forEach((toggle) => {
      toggle.onclick = (e) => {
        if (e) e.stopPropagation();
        const key = toggle.dataset.rpTrack!;
        const open = !replayTrackOpen(st.trailTracksOpen, key);
        if (open) st.trailTracksOpen[key] = true; else delete st.trailTracksOpen[key];
        toggle.classList.toggle('closed', !open);
        toggle.setAttribute('aria-expanded', String(open));
        toggle.title = toggle.title.replace(/— (collapse|expand) the/, `— ${open ? 'collapse' : 'expand'} the`);
        const rail = wrap.querySelector<HTMLElement>(`[data-rp-memrail="${toggle.dataset.rpTrackLane}"]`);
        if (rail) rail.classList.toggle('closed', !open);
        // The rows changed height, so they may start or stop overflowing the strip's cap.
        syncRows();
      };
      // The names column is clipped and follows the rails' scroll, so tabbing to a toggle below the
      // fold scrolls the names alone; bring the rails along or row N drifts off its name.
      toggle.onfocus = () => {
        if (scroller && namesCol && namesCol.scrollTop !== scroller.scrollTop) { scroller.scrollTop = namesCol.scrollTop; syncRows(); }
      };
    });
    // The stage frame enlarges, like every other screenshot in the report: the zoom walks THIS
    // device's captures, which is the per-device filmstrip the other projections can't offer.
    timeline.lanes.forEach((lane) => {
      const screen = el(`[data-rp-screen="${lane.index}"]`);
      if (!screen) return;
      // Async because a tree-only run's frames come from its recording, taken on first ask.
      (screen as HTMLElement).onclick = async () => {
        const session = trailLaneSession(lane.index);
        const srcs = await Promise.all(lane.captures.map((capture) => captureSrcFor(session, capture.file)));
        const entries = lane.captures.map((capture, i) => ({
          src: srcs[i],
          token: trailStepToken(capture.stepNum),
          label: capture.stepLabel,
          tool: capture.label,
          device: (lanes[lane.index] || {}).label,
        })).filter((entry) => entry.src);
        if (!entries.length) return;
        const state = laneStateAt(lane, st.trailT);
        const index = Math.max(0, entries.findIndex((entry) => state.capture && entry.tool === state.capture.label && entry.token === trailStepToken(state.capture.stepNum)));
        openZoom(entries[index].src, '', entries, index);
      };
    });
    // Scrubbing the strip. Pointer capture so a drag that leaves the rails keeps scrubbing.
    if (rails) {
      const timeAt = (clientX: number) => {
        const rect = rails.getBoundingClientRect();
        return rect.width > 0 ? ((clientX - rect.left) / rect.width) * total : 0;
      };
      let scrubbing = false;
      rails.onpointerdown = (e: PointerEvent) => {
        scrubbing = true;
        // A press on a failure badge seeks the EXACT instant it marks. The badge is 14px wide and
        // the coordinate scrub reads the pointer's own x, so a press near its edge would land
        // seconds off on a long run — the one instant the badge exists to make precise.
        const badge = e.target instanceof Element ? e.target.closest('.rpfailmark') : null;
        const rail = badge && (badge.closest('[data-rp-rail]') as HTMLElement | null);
        const lane = rail ? timeline.lanes[+(rail.dataset.rpRail as string)] : null;
        if (lane && lane.failure) {
          // Jumping to a death also FOLLOWS that device: the next thing a reader does there is
          // arrow backward through its own last captures, not the trail's shared step boundaries.
          selectLane(lane.index);
          seek(lane.failure.atMs);
        } else {
          seek(timeAt(e.clientX));
        }
        // Capture is an optimization for drags that leave the rails; a pointer id the browser has
        // already released throws, and losing the drag is not worth losing the seek.
        try { if (rails.setPointerCapture) rails.setPointerCapture(e.pointerId); } catch { /* no active pointer */ }
      };
      rails.onpointermove = (e: PointerEvent) => { if (scrubbing) paint(timeAt(e.clientX)); };
      rails.onpointerup = rails.onpointercancel = () => { scrubbing = false; };
      // The hover readout: what a click here would land on — the instant, and over a rail, that
      // device's step at it. Without this the strip only answers questions AFTER you commit a seek.
      const hoverLine = wrap.querySelector<HTMLElement>('[data-rp-hoverline]');
      const hoverTip = wrap.querySelector<HTMLElement>('[data-rp-hover]');
      const hideHover = () => {
        if (hoverLine) hoverLine.hidden = true;
        if (hoverTip) hoverTip.hidden = true;
      };
      rails.addEventListener('pointermove', (e: PointerEvent) => {
        if (!hoverLine || !hoverTip) return;
        // A coarse pointer has no hover state — a tap would leave a stuck readout — and during a
        // scrub the guide line would just double the playhead it sits under.
        if (!hoverCapablePointer(e) || scrubbing) { hideHover(); return; }
        const t = clampTime(timeAt(e.clientX), total);
        const frac = total > 0 ? t / total : 0;
        const railEl = e.target instanceof Element ? e.target.closest('[data-rp-rail]') as HTMLElement | null : null;
        const lane = railEl ? timeline.lanes[+(railEl.dataset.rpRail as string)] : null;
        // Over a memory rail the readout is the reading a click here would land beside, not the step.
        const memEl = e.target instanceof Element ? e.target.closest('[data-rp-memrail]') as HTMLElement | null : null;
        const memLane = memEl ? +(memEl.dataset.rpMemrail as string) : null;
        const series = memLane != null ? memory[memLane] : null;
        // On the aligned clock the axis instant isn't a time anyone would recognise, so the readout
        // leads with the segment — and over a rail, that device's OWN clock at the instant.
        const segment = alignment ? segmentAt(alignment.segments, t) : null;
        let text = segment ? (segment.num == null ? 'before the trail' : trailStepToken(segment.num)) : fmtReplayClock(t);
        if (lane) {
          const device = (lanes[lane.index] || {}).label || '';
          const state = laneStateAt(lane, t);
          const own = alignment ? `${fmtReplayClock(alignment.toLane(lane.index, t))} · ` : '';
          // Held, not finished. Gating this on the lane still RUNNING dropped the label for the
          // case it matters most in: a lane that finished the last step early reads as done for
          // the rest of the segment, which is exactly the stretch where its screen is frozen and
          // the reader is asking why. A lane with no step yet is not waiting on anything.
          const waiting = alignment && state.step && alignment.frozenAt(lane.index, t) ? ' · waiting' : '';
          // Inside its own segment the step's token is already the headline, so only the label repeats.
          const stepText = !state.step ? 'not started' : segment && segment.num === state.step.num ? state.step.label : `${trailStepToken(state.step.num)} ${state.step.label}`;
          // And the tool the device last ran in that step: the hover names what a zoomed strip names.
          const tool = state.capture && state.step && state.capture.stepNum === state.step.num && state.capture.label ? ` · ${state.capture.label}` : '';
          text += ` · ${device} · ${own}${stepText}${tool}${waiting}`;
        } else if (series && memLane != null) {
          const device = (lanes[memLane] || {}).label || '';
          const sample = memorySampleAt(series, t);
          text += ` · ${device} · ${sample ? describeMemorySample(series, sample) : t >= series.samples[0].atMs ? 'app not running' : 'no reading yet'}`;
        }
        hoverLine.style.left = `${frac * 100}%`;
        hoverTip.textContent = text;
        hoverTip.style.left = `${frac * 100}%`;
        hoverLine.hidden = false;
        hoverTip.hidden = false;
        // Flip to the guide line's left on MEASURED overflow, not a fixed fraction: a long
        // device · step label overruns the strip well before any threshold a short clock-only
        // label needs. Measured after unhide, because a hidden element has no width.
        const width = rails.getBoundingClientRect().width;
        const viewportRight = scroller ? scroller.scrollLeft + scroller.clientWidth : width;
        hoverTip.classList.toggle('flip', frac * width + 8 + hoverTip.offsetWidth > viewportRight);
      });
      rails.addEventListener('pointerleave', hideHover);
      // Touch interactions end with up/cancel, never leave — without these a tap-scrub on a
      // hover-capable touchscreen would strand the readout on screen.
      rails.addEventListener('pointerup', hideHover);
      rails.addEventListener('pointercancel', hideHover);
    }
    // Narrower than this and a step token does not fit; matches replayTickSeconds' minGapPx idea.
    const MIN_SEGMENT_LABEL_PX = 28;
    // Axis ticks are measured, so they re-space when the pane resizes.
    const drawAxis = () => {
      const axis = wrap.querySelector<HTMLElement>('[data-rp-axis]');
      if (!axis || !rails) return;
      const width = rails.clientWidth || 0;
      // The aligned axis is steps, not seconds: one labelled segment each, since an m:ss tick on
      // it would name an instant that is nobody's clock.
      if (alignment) {
        // A label only when the segment is wide enough to read it. A trail of a few hundred steps
        // gives each segment a few pixels, and an unconditional label makes the whole axis a row of
        // clipped ellipses — the seconds axis below thins its own ticks for the same reason. The
        // segment and its tooltip stay either way, so nothing becomes unreachable.
        const labelled = (segment: { startMs: number; endMs: number }) => ((segment.endMs - segment.startMs) / total) * width >= MIN_SEGMENT_LABEL_PX;
        axis.innerHTML = alignment.segments.map((segment) => `<span class="rpseg" style="left:${(segment.startMs / total) * 100}%;width:${((segment.endMs - segment.startMs) / total) * 100}%" title="${esc(`${segment.num == null ? 'Before the trail' : trailStepToken(segment.num)}${segment.label ? ` · ${segment.label}` : ''} · slowest device ${fmtTrailMs(segment.endMs - segment.startMs)}`)}">${labelled(segment) ? `<i>${segment.num == null ? 'start' : trailStepToken(segment.num)}</i>` : ''}</span>`).join('');
        return;
      }
      if (stripZoom.s > 1) {
        // Zoomed: labels down to a tenth of a second, with unlabelled minor ticks between them.
        // Only the stretch in (or near) view is drawn — a ten-minute run at full zoom would
        // otherwise stamp thousands of ticks nobody can see.
        const { majorMs, minorMs } = replayRulerStep(total, width);
        const viewFrom = scroller ? (scroller.scrollLeft / width) * total : 0;
        const viewTo = scroller ? ((scroller.scrollLeft + scroller.clientWidth) / width) * total : total;
        const span = viewTo - viewFrom;
        const from = Math.max(0, Math.floor((viewFrom - span) / majorMs) * majorMs);
        const to = Math.min(total, viewTo + span);
        let html = '';
        for (let ms = from; ms <= to + 1e-6; ms += minorMs) {
          const major = Math.abs(ms / majorMs - Math.round(ms / majorMs)) < 1e-6;
          html += major
            ? `<span class="rptick" style="left:${(ms / total) * 100}%"><i>${fmtRulerClock(ms, majorMs)}</i></span>`
            : `<span class="rptick minor" style="left:${(ms / total) * 100}%"></span>`;
        }
        axis.innerHTML = html;
        return;
      }
      const step = replayTickSeconds(total, width);
      let html = '';
      for (let sec = 0; sec * 1000 <= total; sec += step) {
        html += `<span class="rptick" style="left:${(((sec * 1000) / total) * 100)}%"><i>${fmtRulerClock(sec * 1000, step * 1000)}</i></span>`;
      }
      axis.innerHTML = html;
    };
    drawAxis();
    // A new viewport width changes the zoom ceiling and stales the pixel scroll offset, so a
    // resize reapplies the zoom (clamped, at its saved fraction). The scroller is observed, not
    // the rails: zooming resizes the rails, and must not loop back through here.
    let viewportWidth = -1;
    if (typeof ResizeObserver === 'function' && (scroller || rails)) new ResizeObserver(() => {
      // A new height moves the rows' cap, whatever the width did.
      syncRows();
      const width = stripViewport() || (rails ? rails.clientWidth : 0);
      if (width === viewportWidth) return;
      viewportWidth = width;
      applyStripZoom(stripZoom);
    }).observe(scroller || rails);
    // Stamps the controls' state; a re-render mid-zoom also puts the strip back where it was.
    applyStripZoom(stripZoom);
    // Keyboard: the stops depend on whether a device is being followed — its own captures when one
    // is, the instants the trail as a whole moves on when none is.
    const stops = () => st.trailLane != null && timeline.lanes[st.trailLane]
      ? laneStops(timeline.lanes[st.trailLane])
      : timeline.boundaries;
    const cycleLane = (delta: number) => {
      const count = timeline.lanes.length;
      if (!count) return;
      const current = st.trailLane == null ? (delta > 0 ? -1 : 0) : st.trailLane;
      selectLane((current + delta + count) % count);
    };
    trailReplayKeys = (e: KeyboardEvent) => {
      const key = e.key;
      if (key === ' ') { e.preventDefault(); if (trailReplayStop) pause(); else play(); return; }
      if (key === 'ArrowLeft' || key === 'ArrowRight') { e.preventDefault(); seek(nextStop(stops(), st.trailT, key === 'ArrowRight' ? 1 : -1)); return; }
      if (key === 'ArrowDown' || key === 'ArrowUp') { e.preventDefault(); cycleLane(key === 'ArrowDown' ? 1 : -1); return; }
      if (key === 'Home') { e.preventDefault(); seek(0); return; }
      if (key === 'End') { e.preventDefault(); seek(total); return; }
      // Bare +/−/0 only: with ctrl or ⌘ they are the browser's own page zoom.
      if (!e.ctrlKey && !e.metaKey) {
        // W S zoom and A D pan, the scheme Perfetto, Chrome's Performance panel and Winscope share.
        const lower = key.length === 1 ? key.toLowerCase() : key;
        if (lower === 'w') { e.preventDefault(); zoomStripAtHead(1.5); return; }
        if (lower === 's') { e.preventDefault(); zoomStripAtHead(1 / 1.5); return; }
        if (lower === 'a') { e.preventDefault(); panStrip(-1); return; }
        if (lower === 'd') { e.preventDefault(); panStrip(1); return; }
        if (key === '+' || key === '=') { e.preventDefault(); zoomStripAtHead(1.5); return; }
        if (key === '-' || key === '_') { e.preventDefault(); zoomStripAtHead(1 / 1.5); return; }
        if (key === '0') { e.preventDefault(); fitStrip(); return; }
      }
      if (key === 'Escape' && st.trailLane != null) { e.preventDefault(); selectLane(null); }
    };
    wrap.onkeydown = (e: KeyboardEvent) => {
      // Let the controls keep their own keys; everything else on the pane is a transport shortcut.
      const target = e.target as HTMLElement | null;
      if (target && /^(BUTTON|A|INPUT|SELECT|TEXTAREA)$/.test(target.tagName) && (e.key === ' ' || e.key === 'Enter')) return;
      if (target && target.getAttribute && target.getAttribute('role') === 'button' && (e.key === ' ' || e.key === 'Enter')) return;
      if (trailReplayKeys) trailReplayKeys(e);
    };
    applySelection();
    // A followed device survives a re-render (Align by step, a data refresh) but the rows' scroll
    // does not, so bring its rail back into view.
    if (st.trailLane != null && timeline.lanes[st.trailLane]) revealRail(st.trailLane);
    // st.trailT starts at the sentinel -1 meaning "never placed": open where the first device
    // actually has something to show — a capture or a loaded recording — not on a row of empty
    // panes. Home still parks it at 0.
    if (st.trailT < 0) opened = openingMs();
    paint(opened ?? st.trailT, false);
    // A data refresh that arrived mid-playback hands the run back, from the instant it was at.
    if (resume) play();
  };
  // ── The trail tabs' shared toolbar ────────────────────────────────────────────────────────────
  // What the stage IS, then the controls that shape it. Sits between the run's tab nav and the
  // projection itself, so the reader can see which devices are on stage without leaving the tab.
  const renderTrailToolbar = () => {
    const lanes = trailLanes();
    const matrix = trailMatrix();
    const scope = trailScopeSessions();
    const stepCount = matrix.rows.filter((row) => row.num > 0).length;
    // Replay's clock: wall time, or one segment per step that every device starts together. Only
    // offered when there is a clock to realign — on "Nothing to replay" the switch would flip,
    // rewrite the URL and re-render the identical empty state — and only when the rows are a
    // shared authored step, which a positional stage's rows are not.
    const alignSwitch = matrix.join === 'step' && replayable(buildReplayTimeline(matrix))
      ? `<button class="lightboxtoggle" type="button" role="switch" id="trailalign" aria-checked="${st.trailAlign === 'step'}" title="Give every step one segment, as wide as the slowest device's time on it, so the devices realign at each step instead of drifting apart on the wall clock"><span class="lightboxtoggletrack" aria-hidden="true"><span class="lightboxtogglethumb"></span></span><span>Align by step</span></button>`
      : '';
    // One chip per loaded run, shown or not: with five devices on stage the reader often wants just
    // the two that diverge, so a chip toggles its lane rather than the set being all-or-nothing.
    // Gated on RUNS, not lanes: device mode splits one run into several lanes that all carry that
    // one session index, so a chip per lane would be several controls with one key — clicking any
    // of them would hide all of them.
    const laneBar = scope.length > 1
      ? `<div class="traillanebar" role="group" aria-label="Devices shown">${trailAllLanes().map((lane) => `<button class="traillanechip${lane.on ? ' on' : ''}" type="button" data-trail-lane="${lane.session}" aria-pressed="${lane.on}" title="${esc(lane.on ? `Hide ${lane.label}` : `Show ${lane.label}`)}"><span class="idxstatusdot ${esc(lane.outcome)}" aria-hidden="true"></span><span>${esc(lane.label)}</span></button>`).join('')}</div>`
      : '';
    // The trail's own Perfetto export puts each device on its own process, which the run menu's
    // per-run export cannot do. Offered on every stage that has a clock to export, including a
    // single lane: the reader who wants a trace is looking at the stage, and sending them to hunt
    // through the run menu for the same trace is the kind of "you already have this elsewhere"
    // that loses a feature in practice.
    // The wording follows the stage: promising "one process per device" to a reader who has one
    // device describes someone else's feature, which is the same signal the guard removal above
    // is meant to stop sending.
    const perfettoTitle = lanes.length > 1
      ? "Open these devices' steps, tool calls, LLM calls, event streams and traced spans as one trace in ui.perfetto.dev — one process per device"
      : "Open this device's steps, tool calls, LLM calls, event streams and traced spans as a trace in ui.perfetto.dev";
    const perfetto = replayable(buildReplayTimeline(matrix))
      ? `<button class="btn" type="button" id="openperfetto-trail" title="${perfettoTitle} (opens in a new tab; the trace is handed straight to that tab and is not sent to any server)">Open in Perfetto</button>`
      : '';
    // What the stage IS, in the reader's words. Device mode's lanes are one run's devices, so
    // "one lane per run" would claim these columns are separate executions.
    const laneCount = trailDeviceMode()
      ? `${lanes.length} devices, one run`
      : `${lanes.length}${scope.length > lanes.length ? ` of ${scope.length}` : ''} device${scope.length === 1 ? '' : 's'}`;
    return `<div class="trailcontext trailtabtools"><div class="trailsub">${laneCount} · ${stepCount} step${stepCount === 1 ? '' : 's'} · ${trailDeviceMode() ? 'one trail, one lane per device' : 'same trail, one lane per run'}</div><div class="trailtools">${laneBar}${alignSwitch}${perfetto}</div></div>`;
  };
  // The projection itself: the Replay stage.
  const renderTrailBody = () => {
    const lanes = trailLanes();
    const matrix = trailMatrix();
    armReplayInflation(trailScopeSessions().map((i) => SESSIONS[i]), () => onTrailTab());
    const replay = trailReplayTimeline(matrix);
    return trailReplayBody(lanes, matrix, replay.timeline, replay.alignment);
  };

  // ── Compare view: run-vs-run tool-call, event-stream and screen diffs ──
  // The model (run-report-compare-model.ts) is the TS port of `trailblaze report diff`'s engines;
  // this renders its results with the viewer's own chrome.

  // Scene pixel diffs, computed off the render path: an entry moves pending → settled exactly once
  // per (run, file) pair, and one re-render when the queue drains fills every "comparing…" cell.
  // Keyed by run index as well as file so switching the picked pair never shows a stale overlay.
  type SceneDiffEntry =
    | { state: 'pending' }
    | { state: 'unavailable' }
    | { state: 'size_mismatch'; baseline: [number, number]; current: [number, number] }
    | { state: 'done'; percent: number; differing: number; src: string };
  const cmpSceneDiffs = new Map<string, SceneDiffEntry>();
  let cmpDiffQueue: Promise<void> = Promise.resolve();
  const cmpDiffKey = (scene: CompareScene) => `${st.cmpBase}:${scene.baselineFile}|${st.cmpVs}:${scene.currentFile}`;
  // Decode one image to raw RGBA. Resolves null for a failed load AND for a canvas the browser
  // taints (a remote frame served without CORS headers) — either way the pixels are unreadable,
  // and the scene reports "unavailable" rather than pretending it compared something.
  const loadScenePixels = (src: string) => new Promise<{ width: number; height: number; data: Uint8ClampedArray } | null>((resolve) => {
    const img = new Image();
    img.crossOrigin = 'anonymous';
    img.onload = () => {
      try {
        const canvas = document.createElement('canvas');
        canvas.width = img.naturalWidth;
        canvas.height = img.naturalHeight;
        const g = canvas.getContext('2d');
        if (!g) { resolve(null); return; }
        g.drawImage(img, 0, 0);
        const data = g.getImageData(0, 0, canvas.width, canvas.height).data;
        resolve({ width: canvas.width, height: canvas.height, data });
      } catch { resolve(null); }
    };
    img.onerror = () => resolve(null);
    img.src = src;
  });
  // The diff overlay the JVM golden gate writes in its centre panel: baseline pixels, solid red
  // where the runs disagree. JPEG — the overlay is opaque and a scene-sized PNG is 5-10x larger.
  const sceneOverlaySrc = (base: { width: number; height: number; data: Uint8ClampedArray }, mask: Uint8Array) => {
    const canvas = document.createElement('canvas');
    canvas.width = base.width;
    canvas.height = base.height;
    const g = canvas.getContext('2d');
    if (!g) return null;
    const imageData = g.createImageData(base.width, base.height);
    imageData.data.set(base.data);
    for (let p = 0; p < mask.length; p++) {
      if (!mask[p]) continue;
      const o = p * 4;
      imageData.data[o] = 255;
      imageData.data[o + 1] = 0;
      imageData.data[o + 2] = 0;
      imageData.data[o + 3] = 255;
    }
    g.putImageData(imageData, 0, 0);
    return canvas.toDataURL('image/jpeg', 0.75);
  };
  const queueSceneDiffs = (scenes: CompareScene[]) => {
    // No Image constructor means no pixel access at all (embedders, tests): cells stay pending.
    if (typeof Image === 'undefined' || typeof document === 'undefined') return;
    const fresh = scenes.filter((scene) => scene.baselineFile && scene.currentFile && !cmpSceneDiffs.has(cmpDiffKey(scene)));
    if (!fresh.length) return;
    fresh.forEach((scene) => cmpSceneDiffs.set(cmpDiffKey(scene), { state: 'pending' }));
    const baseRun = st.cmpBase;
    const vsRun = st.cmpVs;
    fresh.forEach((scene) => {
      const key = cmpDiffKey(scene);
      // Sequential, not Promise.all: decoding two full-resolution frames per scene is the cost,
      // and a 40-scene decode storm would freeze the tab the reader is scrolling.
      cmpDiffQueue = cmpDiffQueue.then(async () => {
        const [baseSrc, vsSrc] = await Promise.all([captureSrcFor(baseRun, scene.baselineFile), captureSrcFor(vsRun, scene.currentFile)]);
        const [basePx, vsPx] = await Promise.all([baseSrc ? loadScenePixels(baseSrc) : null, vsSrc ? loadScenePixels(vsSrc) : null]);
        if (!basePx || !vsPx) { cmpSceneDiffs.set(key, { state: 'unavailable' }); return; }
        const result = diffPixels(basePx, vsPx);
        if (result.kind === 'size_mismatch') { cmpSceneDiffs.set(key, { state: 'size_mismatch', baseline: result.baseline, current: result.current }); return; }
        const src = sceneOverlaySrc(basePx, result.mask);
        cmpSceneDiffs.set(key, src
          ? { state: 'done', percent: result.percent, differing: result.differing, src }
          : { state: 'unavailable' });
      });
    });
    // One repaint when this batch settles. The queue may have grown by then — the extra render is
    // idempotent (render(true) holds the reader's scroll) and the later batch repaints again.
    cmpDiffQueue.then(() => { if (st.view === 'compare') render(true); });
  };

  const compareRunLabel = (i) => {
    const s = SESSIONS[i];
    const device = runDeviceClassifier(s) || [runPlatform(s), runDeviceType(s)].filter(Boolean).join(' · ');
    const title = (s.meta && s.meta.title) || `Run ${i + 1}`;
    const version = String((s.meta && s.meta.appVersion) || '');
    const build = String((s.meta && s.meta.buildNumber) || '');
    const revision = [version, build ? `build ${build}` : ''].filter(Boolean).join(' · ');
    return `${i + 1}. ${title}${device ? ` — ${device}` : ''}${revision ? ` · ${revision}` : ''}`;
  };
  const compareStepAnchors = (baseline: SessionPayload, current: SessionPayload): { anchors: CompareEventStepAnchor[]; unavailable: string | null } => {
    if (!trailKey(baseline) || trailKey(baseline) !== trailKey(current)) {
      return { anchors: [], unavailable: 'Trail steps are unavailable because these runs do not share a trail identity.' };
    }
    // Use the same canonical authored-step groups as the timeline. Raw objective rows include
    // self-heal retries as new boundaries and would shift every later event into a fabricated step;
    // the trace model folds those retries and gives the trailhead its stable step-zero identity.
    const authoredGroups = (session: SessionPayload) => resolveTraceModel(session).groups.filter((group) => group.header != null);
    const baselineSteps = authoredGroups(baseline);
    const currentSteps = authoredGroups(current);
    if (!baselineSteps.length || !currentSteps.length) {
      return { anchors: [], unavailable: 'Trail steps are unavailable because one or both runs recorded no authored-step boundaries.' };
    }
    const sharedSteps = Math.min(baselineSteps.length, currentSteps.length);
    if (Array.from({ length: sharedSteps }, (_, at) => at).some((at) => baselineSteps[at].num !== currentSteps[at].num
      || String((baselineSteps[at].header && baselineSteps[at].header.label) || '') !== String((currentSteps[at].header && currentSteps[at].header.label) || ''))) {
      return { anchors: [], unavailable: 'Trail steps are unavailable because the authored-step sequences do not align across these run versions.' };
    }
    const anchors: CompareEventStepAnchor[] = [];
    for (let at = 0; at < Math.max(baselineSteps.length, currentSteps.length); at++) {
      const baselineGroup = baselineSteps[at];
      const currentGroup = currentSteps[at];
      const baselineStep = baselineGroup && baselineGroup.header;
      const currentStep = currentGroup && currentGroup.header;
      const canonicalGroup = (baselineGroup || currentGroup)!;
      const canonicalHeader = canonicalGroup.header!;
      anchors.push({
        // Device setup, the trailhead and teardown all carry num 0, and selection takes the first
        // matching key, so the unnumbered phases other than the trailhead get their own keys.
        key: canonicalHeader.setup ? 'setup' : canonicalHeader.teardown ? 'teardown' : String(canonicalGroup.num),
        label: String((baselineStep && baselineStep.label) || (currentStep && currentStep.label) || `Step ${at + 1}`),
        baselineT: baselineStep && typeof baselineStep.ts === 'number' && Number.isFinite(baselineStep.ts) ? baselineStep.ts : null,
        currentT: currentStep && typeof currentStep.ts === 'number' && Number.isFinite(currentStep.ts) ? currentStep.ts : null,
      });
    }
    if (!anchors.some((step) => step.baselineT != null) || !anchors.some((step) => step.currentT != null)) {
      return { anchors: [], unavailable: 'Trail steps are unavailable because one or both runs carry no event-compatible timestamps.' };
    }
    return { anchors, unavailable: null };
  };
  let compareEventsCache: {
    baseline: SessionPayload;
    current: SessionPayload;
    baselineEvents: EventStream[] | null;
    currentEvents: EventStream[] | null;
    baselineNetwork: NetworkEvent[] | null;
    currentNetwork: NetworkEvent[] | null;
    result: CompareEventsResult;
    stepKey: string | null;
    steps: CompareEventStep[] | null;
  } | null = null;
  const cachedCompareEvents = (baseline: SessionPayload, current: SessionPayload) => {
    const baselineEvents = sessionEvents(baseline);
    const currentEvents = sessionEvents(current);
    const baselineNetwork = sessionNetwork(baseline);
    const currentNetwork = sessionNetwork(current);
    if (compareEventsCache && compareEventsCache.baseline === baseline && compareEventsCache.current === current
      && compareEventsCache.baselineEvents === baselineEvents && compareEventsCache.currentEvents === currentEvents
      && compareEventsCache.baselineNetwork === baselineNetwork && compareEventsCache.currentNetwork === currentNetwork) return compareEventsCache;
    compareEventsCache = {
      baseline,
      current,
      baselineEvents,
      currentEvents,
      baselineNetwork,
      currentNetwork,
      result: compareEventStreams({ events: baselineEvents, network: baselineNetwork }, { events: currentEvents, network: currentNetwork }),
      stepKey: null,
      steps: null,
    };
    return compareEventsCache;
  };
  let compareManyEventsCache: {
    sessions: SessionPayload[];
    events: Array<EventStream[] | null>;
    network: Array<NetworkEvent[] | null>;
    result: CompareManyEventsResult;
  } | null = null;
  const cachedCompareManyEvents = (sessions: SessionPayload[]) => {
    const events = sessions.map(sessionEvents);
    const network = sessions.map(sessionNetwork);
    if (compareManyEventsCache && compareManyEventsCache.sessions.length === sessions.length
      && compareManyEventsCache.sessions.every((session, at) => session === sessions[at])
      && compareManyEventsCache.events.every((value, at) => value === events[at])
      && compareManyEventsCache.network.every((value, at) => value === network[at])) return compareManyEventsCache;
    compareManyEventsCache = {
      sessions: sessions.slice(),
      events,
      network,
      result: compareEventStreamsMany(events.map((value, at) => ({ events: value, network: network[at] }))),
    };
    return compareManyEventsCache;
  };
  const renderCompareView = () => {
    const staged = comparisonRuns();
    const multiRun = staged.length > 2;
    const compareTitle = multiRun ? `Compare ${staged.length} runs` : 'Compare runs';
    // A chunked document hydrates every staged run: the Steps tab can show more than the A/B pair.
    // Pull chunks in synchronously when they have streamed and hold a loading shell for the rest.
    const stillLoading = comparisonRuns().filter((i) => unhydrated.has(i) && !hydrateSession(i));
    if (stillLoading.length) {
      Promise.all(stillLoading.map((i) => awaitSessionChunk(i))).then(() => { if (st.view === 'compare') { stillLoading.forEach((i) => hydrateSession(i)); render(true); } });
      return `
        <header class="detailheader notabs compareheader">
          <div class="title-row detailtitle comparetitle"><div class="detailedge"><button class="back" type="button" data-back aria-label="Back to runs" title="Back to runs">${BACK_ICON_SVG}</button></div><div class="runidentity"><h1>${compareTitle}</h1></div></div>
        </header>
        <main class="cmpmain"><div class="runloading" role="status"><div class="tb-boot-spinner" aria-hidden="true"></div><div class="tb-boot-title">Loading runs…</div><div class="tb-boot-note" data-run-loading-progress>${esc(loadingProgressText())}</div></div></main>`;
    }
    const a = SESSIONS[st.cmpBase];
    const b = SESSIONS[st.cmpVs];
    const comparedSessions = multiRun ? staged.map((i) => SESSIONS[i]) : [a, b];
    const degradedRuns = comparisonRuns().filter((i) => hydrationFailures.has(i));
    const degradedNote = degradedRuns.length
      ? `<div class="cmpdegraded" role="alert"><strong>Comparison is incomplete.</strong> Run ${degradedRuns.map((i) => i + 1).join(', ')} ${degradedRuns.length === 1 ? 'could not be loaded' : 'could not be loaded'}. Reload the report or regenerate it before treating missing data as agreement.</div>`
      : '';
    // The link named a run this report cannot stage — the daemon's Compare hand-off after that
    // run aged out of the all-runs window, most often. Two other runs are shown instead, and
    // saying so is the whole point: an unannounced substitution reads as the requested comparison.
    // Shown only while the pair it was stamped for is still on screen.
    const stamp = st.cmpMissing && st.cmpMissing.shownBase === st.cmpBase && st.cmpMissing.shownVs === st.cmpVs ? st.cmpMissing : null;
    const missing = stamp ? stamp.missingIds : null;
    // A LINK, not an instruction to go edit the address: by the time this is read the address has
    // been canonicalized to `base`/`vs` INDICES (see routeParams), so a reader told to widen the
    // report by hand gets the run they came for loaded but NOT selected.
    //
    // Withheld when embedded, where the host owns navigation and the anchor would take its frame
    // out of the shell it is showing — the same reason shareLinkAvailable() excludes it.
    const widenHref = stamp && !EMBEDDED ? widerRunsCompareHref(stamp) : '';
    // Priced, because it is: the daemon's own banner for the same request calls it "slower, much
    // larger", and one click is a lower bar than hand-editing an address was.
    const widenLink = widenHref ? ` <a href="${esc(widenHref)}">Try again over every run this daemon holds</a> (slower, much larger).` : '';
    // No live-region role. The notice is rebuilt on every compare render — a tab click, a picker
    // change — so announcing it each time is noise, and a control inside a live region is read
    // inconsistently. It is prose the reader meets in document order, like any other paragraph.
    const missingNote = missing
      ? `<div class="cmpmissingrun">${missing.length > 1 ? 'The runs' : 'The run'} this link asked for (${missing.map((id) => `<code>${esc(id)}</code>`).join(', ')}) ${missing.length > 1 ? "aren't" : "isn't"} in this report, so two other runs are compared below.${widenLink}</div>`
      : '';
    // Compressed payloads inflate lazily; kick every compared run's inflations and re-render when
    // they land. Pair comparisons still pass exactly A and B through this same path.
    // Pending means inflation hasn't SETTLED — a failed inflate settles with null, and asking the
    // data accessor instead would re-arm this every render.
    const pendingInflate = st.cmpTab === 'events' && comparedSessions.some((s) => !eventsInflater.settled(s) || !logsInflater.settled(s));
    if (pendingInflate) {
      Promise.all(comparedSessions.flatMap((session) => [ensureEventsInflated(session), ensureLogsInflated(session)]))
        .then(() => { if (st.view === 'compare') render(true); });
    }
    // Settled with nothing to show: the payload was there but could not be decoded.
    const eventsUnavailable = !pendingInflate && comparedSessions.some((s) => ((s.eventsGz || s.eventsHref) && !sessionEvents(s)) || (s.networkGz && !sessionNetwork(s)));

    const tools = compareToolTimelines(a.trace || [], b.trace || []);
    const eventCache = multiRun || st.cmpTab !== 'events' || pendingInflate ? null : cachedCompareEvents(a, b);
    const events = eventCache ? eventCache.result : null;
    const manyEvents = !multiRun || st.cmpTab !== 'events' || pendingInflate ? null : cachedCompareManyEvents(comparedSessions).result;
    const stepAlignment = compareStepAnchors(a, b);
    let eventSteps: CompareEventStep[] = [];
    if (eventCache && st.cmpEventGroup === 'step' && !stepAlignment.unavailable) {
      const stepKey = stepAlignment.anchors.map((step) => `${step.key}:${step.baselineT ?? ''}:${step.currentT ?? ''}`).join('|');
      if (eventCache.stepKey !== stepKey || !eventCache.steps) {
        eventCache.stepKey = stepKey;
        eventCache.steps = compareEventStreamsByStep(
          { events: eventCache.baselineEvents, network: eventCache.baselineNetwork },
          { events: eventCache.currentEvents, network: eventCache.currentNetwork },
          stepAlignment.anchors,
        );
      }
      eventSteps = eventCache.steps;
    }

    // How each outcome finishes "The <side> run …" in the picker badge's tooltip.
    const OUTCOME_PHRASE: Record<string, string> = {
      passed: 'passed', failed: 'failed', 'self-healed': 'self-healed',
      skipped: 'was skipped', cancelled: 'was cancelled', running: 'is still running',
      'no result': 'has no recorded outcome',
    };
    const sideName = (side: 'base' | 'current') => side === 'base' ? 'A' : 'B';
    const sideRun = (side: 'base' | 'current') => side === 'base' ? st.cmpBase : st.cmpVs;
    // A and B use one compact visual language throughout the workspace. The marker keeps dense
    // tables scannable; hovering it restores the selected run's full identity on demand.
    const sideBadge = (side: 'base' | 'current', hidden = false) => {
      const label = sideName(side);
      const detail = compareRunLabel(sideRun(side));
      return `<span class="cmppairtag ${side}"${hidden ? ' aria-hidden="true"' : ` role="img" aria-label="Run ${label}: ${esc(detail)}"`} title="${esc(detail)}">${label}</span>`;
    };
    const sideValue = (side: 'base' | 'current', value: string | number) => `<span class="cmpsidevalue ${side}">${sideBadge(side)}<strong>${esc(String(value))}</strong></span>`;
    const runBadge = (sessionIndex: number, at: number) => {
      const label = at < 26 ? String.fromCharCode(65 + at) : String(at + 1);
      const detail = compareRunLabel(sessionIndex);
      return `<span class="cmppairtag cmpmanytag run${at % 4}" role="img" aria-label="Run ${label}: ${esc(detail)}" title="${esc(detail)}">${label}</span>`;
    };
    // Every comparison capability starts from this same compact anatomy: product title, useful
    // facts, then its controls. Explanatory prose belongs beside ambiguous/error states, not in a
    // permanent tagline that pushes the actual comparison down on every tab.
    const compareViewHeader = (title: string, facts = '', actions = '') => `<header class="cmpviewhead">
      <div class="cmpviewidentity"><h2>${esc(title)}</h2>${facts ? `<div class="cmpviewfacts">${facts}</div>` : ''}</div>
      ${actions ? `<div class="cmpviewactions">${actions}</div>` : ''}
    </header>`;
    // Group by canonical trail identity, never display title: duplicate titles remain distinct and
    // title drift within one trail does not fabricate a boundary. The menu uses the same native
    // details/button language as the run-index grouping and sorting controls.
    const picker = (side: 'base' | 'vs', selected, label) => {
      const groups = new Map<string, number[]>();
      comparableRuns().forEach((i) => {
        const key = trailKey(SESSIONS[i]) || `run:${i}`;
        groups.set(key, (groups.get(key) || []).concat(i));
      });
      // The picked run's outcome, beside the picker. Every difference below reads differently
      // depending on which side failed, and without this the reader has to leave the view to find out.
      const outcome = indexOutcome(SESSIONS[selected]);
      // `indexOutcome` folds everything that is neither a pass, a fail, nor a skip into 'other',
      // but the generator does distinguish them — `cancelled` and `running` are statuses in the
      // report contract, and a cancelled run reported as "no result" is a wrong answer, not a
      // vague one. Fall back to the run's own status, and reserve "no result" for a run that
      // genuinely recorded none.
      const rawStatus = String(((SESSIONS[selected].meta || {}).status) || '').toLowerCase();
      const outcomeText = outcome !== 'other' ? indexOutcomeLabel(outcome)
        : rawStatus && rawStatus !== 'unknown' ? rawStatus
        : 'no result';
      // "The baseline run other" was the bug; the phrase map is what keeps any future status the
      // generator adds from reintroducing it, since the fallback still finishes the sentence.
      const outcomeTitle = `Run ${label} ${OUTCOME_PHRASE[outcomeText] || `reported ${outcomeText}`}`;
      const option = (i) => {
        const optionOutcome = indexOutcome(SESSIONS[i]);
        return `<button class="idxsortoption cmprunoption" type="button" data-cmp-side="${side}" data-cmp-run="${i}" aria-pressed="${i === selected}"><span class="idxstatusdot ${esc(optionOutcome)}" aria-hidden="true"></span><span>${esc(compareRunLabel(i))}</span>${i === selected ? '<span class="cmpruncheck" aria-hidden="true">✓</span>' : ''}</button>`;
      };
      const menu = Array.from(groups.entries()).map(([key, indexes]) => {
        const title = ((SESSIONS[indexes[0]].meta || {}).title) || `Run ${indexes[0] + 1}`;
        const duplicate = Array.from(groups.entries()).some(([otherKey, other]) => otherKey !== key && (((SESSIONS[other[0]].meta || {}).title) || `Run ${other[0] + 1}`) === title);
        const groupLabel = duplicate ? `${title} · ${key}` : title;
        return `<div class="cmprungroup"><div class="idxsortmenulabel">${esc(groupLabel)}</div>${indexes.map(option).join('')}</div>`;
      }).join('');
      return `<div class="cmppick" role="group" aria-label="${label} run">
        <details class="idxsort cmpsel" data-cmp-picker="${side}"><summary aria-label="Choose ${label} run; ${esc(compareRunLabel(selected))}"><span class="idxsortvalue">${sideBadge(side === 'base' ? 'base' : 'current', true)}<span>${esc(compareRunLabel(selected))}</span></span><span class="cmppickstatus" title="${esc(outcomeTitle)}"><span class="idxstatusdot ${esc(outcome)}" aria-hidden="true"></span>${esc(outcomeText)}</span><span class="idxsortchev" aria-hidden="true"></span></summary><div class="idxsortmenu cmpselmenu">${menu}</div></details>
      </div>`;
    };

    const openBtn = (sessionIndex, step, side: 'base' | 'current') => (step == null ? '' : `<button class="cmpopen" type="button" data-cmp-open="${sessionIndex}:${step}" aria-label="Open this call in run ${sideName(side)}'s timeline" title="Open in ${esc(compareRunLabel(sessionIndex))}">${sideBadge(side, true)}<span aria-hidden="true">→</span></button>`);

    // One renderer for every diff line in this view, so the tool lane and the event lane read as the
    // same document: a fixed −/+/space gutter down the left, and the side a line belongs to carried
    // by that gutter rather than by prose the reader has to decode line by line. A line's `hi` span
    // gets the deeper GitHub-style tint — the changed word inside the changed line — and a `gap`
    // fold of matching context renders dim, as elision rather than content.
    const gutterFor = (sign) => (sign === '-' ? '−' : sign === '+' ? '+' : ' ');
    // The changed span inside a line, marked. Shared so a diff line and an event row — which is a
    // line the reader can click — mark identically.
    const markSpan = (text, hi) => (hi && hi[0] < hi[1] && hi[1] <= text.length
      ? `${esc(text.slice(0, hi[0]))}<mark class="dlhi">${esc(text.slice(hi[0], hi[1]))}</mark>${esc(text.slice(hi[1]))}`
      : esc(text));
    const diffLine = (l) => {
      const cls = l.sign === '+' ? ' dl-add' : l.sign === '-' ? ' dl-del' : l.gap ? ' dl-gap' : ' dl-ctx';
      return `<span class="dl${cls}">${gutterFor(l.sign)} ${markSpan(l.text, l.hi)}</span>`;
    };
    const diffLines = (lines) => lines.map(diffLine).join('');
    const diffGap = (text) => `<div class="cmpgap">${esc(text)}</div>`;
    const diffGapKeep = (text) => `<div class="cmpgap cmpgapkeep">${esc(text)}</div>`;

    const toolBadge = {
      args_changed: '<span class="badge running">args changed</span>',
      outcome_changed: '<span class="badge failed">outcome changed</span>',
      baseline_only: `<span class="badge selfheal cmpsideonly">only in ${sideBadge('base')}</span>`,
      current_only: `<span class="badge selfheal cmpsideonly">only in ${sideBadge('current')}</span>`,
    };
    // The screen a run was looking at when this call happened: the call's own capture, else the
    // most recent one before it — a tool that captured nothing still ran ON some screen, and that
    // screen is the context. Children are searched too: in a folded turn they often hold the only
    // frames. Returns a file key into that session's shots map, or a capture's video-frame key
    // (captureShotFile), or null when nothing precedes.
    const frameFileAt = (sessionIndex, stepI) => {
      const s = SESSIONS[sessionIndex];
      const trace = (s && s.trace) || [];
      const at = trace.findIndex((t) => t && t.i === stepI);
      if (at < 0) return null;
      for (let k = at; k >= 0; k--) {
        const own = captureShotFile(trace[k]);
        if (captureShownIn(sessionIndex, own)) return own;
        const kids = trace[k].children || [];
        for (let c = kids.length - 1; c >= 0; c--) {
          const file = captureShotFile(kids[c]);
          if (captureShownIn(sessionIndex, file)) return file;
        }
      }
      return null;
    };
    // The [data-shot] gallery pass wires the img and the Lightbox; data-shot-run resolves the file
    // against that run's own shots map, exactly as the trail tabs' cross-run frames do.
    const cmpFrame = (sessionIndex, file, side, position, tool) => (!file ? '' : `<figure class="cmpframe">
      <div class="galshot" data-shot="${esc(file)}" data-shot-run="${sessionIndex}" data-shot-device="${esc(compareRunLabel(sessionIndex))}" data-shot-token="#${position}" data-shot-label="${esc(side)}" data-shot-tool="${esc(tool)}" role="button" tabindex="0" aria-label="${esc(side)} run's screen at ${esc(tool)}"><img alt="${esc(side)} run's screen at this call" loading="lazy" /></div>
      <figcaption class="cmpframecap">${sideBadge(side === 'baseline' ? 'base' : 'current')}</figcaption>
    </figure>`);
    // The tool timeline as one unified diff rather than a table of rows. Runs of identical calls
    // collapse to a gap line in place, so the reader keeps the shape of the run — where the two
    // agreed and for how long, then exactly where they parted — instead of a list of surviving row
    // numbers with the intervening agreement deleted and mentioned only in a footnote. The gap is
    // a button: expanded, it lists the identical calls dimmed, so "what did they agree ON" has an
    // answer without leaving the page.
    const toolDiff = () => {
      const out: string[] = [];
      let matching: Array<{ row; position: number }> = [];
      let gapIndex = 0;
      const flushMatching = () => {
        if (!matching.length) return;
        const k = gapIndex++;
        const open = !!st.cmpGapsOpen[k];
        const n = matching.length;
        out.push(`<button class="cmpgap cmpgapkeep cmpgapbtn" type="button" data-cmp-gap="${k}" aria-expanded="${open}">⋯ ${n} matching tool call${n === 1 ? '' : 's'} — ${open ? 'hide' : 'show'}</button>`);
        if (open) {
          out.push(matching.map(({ row, position }) => `<div class="cmpsame"><span class="cmphunkpos">#${position + 1}</span><code>${esc(row.toolName)}</code><span class="cmphunklinks">${openBtn(st.cmpBase, row.baselineStep, 'base')}${openBtn(st.cmpVs, row.currentStep, 'current')}</span></div>`).join(''));
        }
        matching = [];
      };
      tools.rows.forEach((row, position) => {
        if (row.status === 'same') { matching.push({ row, position }); return; }
        flushMatching();
        out.push(`<div class="cmphunk cmp-${row.status}">
          <div class="cmphunkhead"><span class="cmphunkpos">#${position + 1}</span><code class="cmphunktool">${esc(row.toolName)}</code>${toolBadge[row.status] || ''}<span class="cmphunklinks">${openBtn(st.cmpBase, row.baselineStep, 'base')}${openBtn(st.cmpVs, row.currentStep, 'current')}</span></div>
          <div class="cmphunkbody">${diffLines(row.changes)}</div>
        </div>`);
      });
      flushMatching();
      return out.join('');
    };
    const toolSection = !tools.rows.length
      ? '<p class="cmpnote">Neither run recorded tool calls.</p>'
      : tools.rows.every((r) => r.status === 'same')
        ? `<p class="cmpnote">All ${tools.sameCount} tool calls identical.</p>`
        : `<div class="cmpdiff cmptooldiff">${toolDiff()}</div>
          <p class="cmpnote cmpsidelegend">− is ${sideBadge('base')}, + is ${sideBadge('current')}. # is the call's position in the aligned timeline.</p>`;

    // One stream's events as a list, diffed: one row per event — what fired and its fields —
    // with the gutter saying which run it belongs to. A stream IS a list of events, so the row is
    // the unit here the way a line is the unit of a file diff; the payload behind a row is detail,
    // and expanding a row is how the reader asks for it. Events both runs emitted stay in place as
    // context so a change can be read against the sequence it happened in, and only a long run of
    // them folds. Big hunks cap at MAX_DIFF_EVENTS_SHOWN rows — the gap line says what was elided.
    const MAX_DIFF_EVENTS_SHOWN = 20;
    const MIN_SLOTS_FOR_POSITION = 50;
    type IndexedHunk = { hunk: ContentHunk; at: number };
    const contentClusters = (content: ContentDiff): IndexedHunk[][] => {
      const clusters: IndexedHunk[][] = [];
      let current: IndexedHunk[] = [];
      let preceding: IndexedHunk | null = null;
      content.hunks.forEach((hunk, at) => {
        const indexed = { hunk, at };
        if (hunk.kind === 'same') {
          if (current.length) { current.push(indexed); clusters.push(current); current = []; }
          preceding = indexed;
          return;
        }
        if (!current.length && preceding) current.push(preceding);
        current.push(indexed);
        preceding = null;
      });
      if (current.length) clusters.push(current);
      return clusters;
    };
    const contentDiffBlock = (stream: CompareStreamDiff, scopeKey: string) => {
      const content = stream.content;
      if (!content) {
        return `<div class="cmpeventempty">${stream.incomplete ? 'The retained prefix matches, but the capped tail is unknown.' : 'No event-content differences remain after masking.'}</div>`;
      }
      const clusters = contentClusters(content);
      const place = Math.max(0, Math.min(clusters.length - 1, st.cmpEventPlace));
      const fullSequence = !!st.cmpStreamsOpen[scopeKey];
      const visibleHunks: IndexedHunk[] = fullSequence
        ? content.hunks.map((hunk, at) => ({ hunk, at }))
        : (clusters[place] || content.hunks.map((hunk, at) => ({ hunk, at })));
      const asContext = (lines) => lines.map((text) => ({ sign: ' ', text }));
      const elided = (n, what) => (n > 0 ? diffGap(`… ${n} more ${what} event${n === 1 ? '' : 's'}`) : '');
      const foldSpan = (hunk) => {
        if (!content.ordered || content.slots < MIN_SLOTS_FOR_POSITION) return '';
        const pctAt = (at) => Math.round((at / content.slots) * 100);
        const from = hunk.from + hunk.head.length;
        return ` (${pctAt(from)}%–${pctAt(from + hunk.folded)}%)`;
      };
      const eventRow = (row, sign, detail, key) => {
        const open = !!st.cmpEventsOpen[key];
        const cls = sign === '+' ? ' dl-add' : sign === '-' ? ' dl-del' : ' dl-ctx';
        return `<button class="dl dlrow${cls}" type="button" data-cmp-event="${esc(key)}" aria-expanded="${open}" title="${open ? 'Hide' : 'Show'} this event's fields">${gutterFor(sign)} ${markSpan(row.summary, row.hi)}</button>`
          + (open ? `<div class="cmpevtdetail">${diffLines(detail)}</div>` : '');
      };
      const hunkHtml = visibleHunks.map(({ hunk, at: hunkAt }) => {
        if (hunk.kind === 'same') {
          return hunk.head.map((row, at) => eventRow(row, ' ', asContext(row.detail), `${scopeKey}|${hunkAt}|head${at}`)).join('')
            + (hunk.folded ? diffGapKeep(`⋯ ${hunk.folded} matching event${hunk.folded === 1 ? '' : 's'}${foldSpan(hunk)}`) : '')
            + hunk.tail.map((row, at) => eventRow(row, ' ', asContext(row.detail), `${scopeKey}|${hunkAt}|tail${at}`)).join('');
        }
        if (hunk.kind === 'changed') {
          const shown = hunk.pairs.slice(0, MAX_DIFF_EVENTS_SHOWN);
          return shown.map((pair, at) => {
            const key = `${scopeKey}|${hunkAt}|changed${at}`;
            const open = !!st.cmpEventsOpen[key];
            const side = (row, sign) => `<button class="dl dlrow ${sign === '+' ? 'dl-add' : 'dl-del'}" type="button" data-cmp-event="${esc(key)}" aria-expanded="${open}" title="${open ? 'Hide' : 'Show'} what changed inside this event">${gutterFor(sign)} ${markSpan(row.summary, row.hi)}</button>`;
            return side(pair.before, '-') + side(pair.after, '+')
              + (open ? `<div class="cmpevtdetail">${diffLines(pair.lines)}</div>` : '');
          }).join('') + elided(hunk.pairs.length - shown.length, 'changed');
        }
        const sign = hunk.kind === 'added' ? '+' : '-';
        const shown = hunk.rows.slice(0, MAX_DIFF_EVENTS_SHOWN);
        return shown.map((row, at) => eventRow(row, sign, asContext(row.detail), `${scopeKey}|${hunkAt}|${hunk.kind}${at}`)).join('')
          + elided(hunk.rows.length - shown.length, hunk.kind);
      }).join('');
      const counts = [
        content.changedCount ? `${content.changedCount} changed` : '',
        content.addedCount ? `${content.addedCount} added` : '',
        content.removedCount ? `${content.removedCount} removed` : '',
      ].filter(Boolean).join(' · ');
      const clusterNav = content.ordered && clusters.length > 1 && !fullSequence
        ? `<div class="cmpclusternav" role="group" aria-label="Difference places">
          <button class="btn cmpstep" type="button" data-cmp-place-action="prev" data-cmp-place-total="${clusters.length}" aria-label="Previous difference place">↑</button>
          <span role="status" aria-live="polite">Difference <strong>${place + 1}</strong> of ${clusters.length}</span>
          <button class="btn cmpstep" type="button" data-cmp-place-action="next" data-cmp-place-total="${clusters.length}" aria-label="Next difference place">↓</button>
        </div>`
        : `<span class="cmpclusterlabel">${content.ordered ? `${clusters.length || 1} difference ${clusters.length === 1 ? 'place' : 'places'}` : 'Unordered content difference'}</span>`;
      const orderNote = content.ordered ? '' : '<p class="cmpnote cmporderwarn">This stream is too large to align in order. The rows below are an unordered content difference and do not imply where the records occurred.</p>';
      return `<div class="cmpdiffwrap cmpfocused">
        <div class="cmpdiffhead"><span>${counts || 'Content differs'}</span>${clusterNav}</div>
        ${orderNote}<div class="cmpdiff cmpeventlist">${hunkHtml}</div>
        <div class="cmpdifffoot"><span>One row per compared record. Select a row for its fields.</span><button class="cmptextbtn" type="button" data-cmp-full="${esc(scopeKey)}" aria-pressed="${fullSequence}">${fullSequence ? 'Show focused difference' : 'View full sequence'}</button></div>
      </div>`;
    };
    const streamInspector = (stream: CompareStreamDiff, scopeKey: string, contextLabel = '') => {
      const changedGroups = stream.groups.filter((group) => group.delta !== 0);
      const deltaLabel = stream.delta !== 0 ? `${stream.delta > 0 ? '+' : ''}${stream.delta}`
        : changedGroups.length ? 'same count · different mix' : stream.changed ? 'same count · content differs' : 'matches';
      const groupTable = stream.groupPath == null || !changedGroups.length ? '' : `
        <div class="cmpgrouptable"><table class="cmptable cmpevents" aria-label="Changed ${esc(stream.stream)} groups">
          <thead><tr><th scope="col">${esc(stream.groupPath)}</th><th class="cmpcolbase" scope="col">${sideBadge('base')}</th><th class="cmpcolcurrent" scope="col">${sideBadge('current')}</th><th scope="col">Δ</th></tr></thead>
          <tbody>${changedGroups.map((group) => `<tr><td class="cmpkey">${esc(group.key)}</td><td class="cmpnum cmpcolbase">${group.baselineCount}</td><td class="cmpnum cmpcolcurrent">${group.currentCount}</td><td class="cmpnum">${group.delta > 0 ? '+' : ''}${group.delta}</td></tr>`).join('')}</tbody>
        </table><p class="cmpnote">${stream.groups.length - changedGroups.length} group(s) unchanged · auto-grouped by <code>${esc(stream.groupPath)}</code>.</p></div>`;
      const trust = [
        stream.incomplete ? '<span class="cmptrustwarn">Partial capture · retained prefix only</span>' : '<span>Complete retained capture</span>',
        stream.maskedPaths.length ? `<span title="${esc(stream.maskedPaths.join(', '))}">⊘ ${stream.maskedPaths.length} volatile field${stream.maskedPaths.length === 1 ? '' : 's'} masked</span>` : '<span>No fields masked</span>',
        stream.content && !stream.content.ordered ? '<span class="cmptrustwarn">Unordered fallback</span>' : '<span>Sequence aligned</span>',
      ].join('');
      return `<section class="cmpinspector" aria-labelledby="cmp-active-stream">
        <header class="cmpinspectorhead"><div>${contextLabel ? `<span class="cmpinspectorkicker">${esc(contextLabel)}</span>` : ''}<h3 id="cmp-active-stream">${esc(streamDisplayName(stream.stream))}</h3><code title="${esc(stream.stream)}">${esc(stream.stream)}</code></div><div class="cmpinspectorcount"><div>${sideValue('base', stream.baselineCount)}<span class="cmpsidearrow" aria-hidden="true">→</span>${sideValue('current', stream.currentCount)}</div><span>${esc(deltaLabel)}</span></div></header>
        <div class="cmpevidence">
          <div class="cmptrust" role="group" aria-label="Comparison evidence">${trust}</div>
          ${stream.incomplete ? '<p class="cmpnote cmptrustdetail">One or both runs capped this stream. Anything after the retained prefix is unknown, even when the visible records match.</p>' : ''}
          ${stream.maskedPaths.length ? `<p class="cmpnote cmpmask" title="${esc(stream.maskedPaths.join(', '))}">Not compared: ${esc(stream.maskedPaths.slice(0, 4).join(', '))}${stream.maskedPaths.length > 4 ? ` and ${stream.maskedPaths.length - 4} more` : ''}</p>` : ''}
        </div>
        ${groupTable}${contentDiffBlock(stream, scopeKey)}
      </section>`;
    };
    const eventSection = () => {
      if (pendingInflate) return `${compareViewHeader('Event streams', '<span role="status" aria-live="polite">Loading records…</span>')}<div class="cmpeventloading" role="status" aria-live="polite">Inflating event payloads…</div>`;
      if (!events) return compareViewHeader('Event streams', '<span>Unavailable</span>');
      if (!events.streams.length) {
        return compareViewHeader('Event streams', '<span>No captured streams</span>') + (eventsUnavailable
          ? '<div class="cmpdegraded" role="alert"><strong>Event comparison is unavailable.</strong> One or both event payloads could not be decoded, so an empty result cannot be treated as agreement.</div>'
          : '<p class="cmpnote">Neither run captured event streams.</p>');
      }
      const decodeNote = eventsUnavailable
        ? '<div class="cmpdegraded" role="alert"><strong>Event comparison is incomplete.</strong> One or both payloads could not be decoded; streams missing here may still exist in the archive.</div>'
        : '';
      const changedCount = events.streams.filter((stream) => stream.changed).length;
      const baselineRecords = events.streams.reduce((count, stream) => count + stream.baselineCount, 0);
      const currentRecords = events.streams.reduce((count, stream) => count + stream.currentCount, 0);
      const stepMode = st.cmpEventGroup === 'step' && !stepAlignment.unavailable;
      const search = st.cmpEventSearch.trim().toLowerCase();
      const matchesSearch = (stream: CompareStreamDiff) => !search || stream.stream.toLowerCase().includes(search)
        || stream.groups.some((group) => group.key.toLowerCase().includes(search));
      // Rank what can be interpreted precisely ahead of a huge unordered fallback. Partial
      // evidence still leads because uncertainty itself needs attention; a one-sided stream is the
      // next clearest finding. Magnitude only breaks ties inside the same evidence class.
      const streamPriority = (stream: CompareStreamDiff) => stream.incomplete ? 0
        : (stream.baselineCount === 0 || stream.currentCount === 0) ? 1
          : stream.content && stream.content.ordered ? 2
            : stream.groups.some((group) => group.delta !== 0) ? 3
              : stream.content && !stream.content.ordered ? 4 : 5;
      const rankedStreams = (streams: CompareStreamDiff[]) => streams.slice().sort((a, b) => streamPriority(a) - streamPriority(b)
        || Math.abs(b.delta) - Math.abs(a.delta) || a.stream.localeCompare(b.stream));
      const organizer = `<div class="cmpeventtoolbar">
        <div class="cmpsegment" role="group" aria-label="Organize event differences">
          <button type="button" data-cmp-organize="stream" aria-pressed="${!stepMode}">By stream</button>
          ${stepAlignment.unavailable ? '' : `<button type="button" data-cmp-organize="step" aria-pressed="${stepMode}">By trail step</button>`}
        </div>
        <label class="cmpsearch"><input type="search" data-cmp-event-search value="${esc(st.cmpEventSearch)}" placeholder="Filter streams, event groups, or steps" aria-label="Filter event differences"></label>
        <button class="btn cmponly" type="button" data-cmp-event-all aria-pressed="${st.cmpEventDiffOnly}">${st.cmpEventDiffOnly ? 'Differences only' : 'All captured'}</button>
      </div>`;
      const stepUnavailable = stepAlignment.unavailable ? `<p class="cmporganizenote">${esc(stepAlignment.unavailable)} Stream organization remains available for this pair.</p>` : '';
      const overview = compareViewHeader('Event streams', [
        `<strong role="status" aria-live="polite">${changedCount} of ${events.streams.length} differ</strong>`,
        `<span class="cmpsidecomparison">${sideValue('base', baselineRecords.toLocaleString())}<span class="cmpsidearrow" aria-hidden="true">→</span>${sideValue('current', currentRecords.toLocaleString())}<span>records</span></span>`,
        `<span>${events.streams.filter((stream) => stream.incomplete).length} partial</span>`,
        `<span>${events.streams.filter((stream) => stream.content && !stream.content.ordered).length} unordered</span>`,
        `<span>${events.streams.reduce((count, stream) => count + stream.maskedPaths.length, 0)} masked</span>`,
      ].join(''));

      const renderStreamMode = () => {
        const candidates = rankedStreams(events.streams.filter((stream) => (!st.cmpEventDiffOnly || stream.changed) && matchesSearch(stream)));
        const selected = candidates.find((stream) => stream.stream === st.cmpStream) || candidates[0] || null;
        const rows = candidates.map((stream) => {
          const content = stream.content;
          const displayName = streamDisplayName(stream.stream);
          const description = stream.incomplete ? 'Partial capture'
            : content && !content.ordered ? 'Unordered content difference'
              : content ? `${content.clusters} difference ${content.clusters === 1 ? 'place' : 'places'}`
                : stream.changed ? 'Counts or groups differ' : 'Matches after masking';
          const flags = [stream.incomplete ? 'partial' : '', content && !content.ordered ? 'unordered' : ''].filter(Boolean).join(' · ');
          const producer = displayName === stream.stream ? '' : `<small class="cmpmasterid">${esc(stream.stream)}</small>`;
          return `<button class="cmpmasterrow${selected === stream ? ' selected' : ''}" type="button" data-cmp-stream="${esc(stream.stream)}" aria-current="${selected === stream ? 'true' : 'false'}" title="${esc(stream.stream)}"><span><strong>${esc(displayName)}</strong>${producer}<small>${esc(description)}${flags ? ` · ${flags}` : ''}</small></span><span class="cmpmastercounts"><b>${stream.baselineCount} → ${stream.currentCount}</b><em>${stream.delta > 0 ? '+' : ''}${stream.delta || (stream.changed ? '±' : '0')}</em></span></button>`;
        }).join('');
        if (!selected) return '<div class="cmpeventnomatch">No event streams match the current filter.</div>';
        return `<div class="cmpeventworkspace"><nav class="cmpmaster" aria-label="Event streams"><header><strong>Streams</strong><span>${candidates.length} shown</span></header>${rows}</nav>${streamInspector(selected, selected.stream)}</div>`;
      };

      const renderStepMode = () => {
        const candidates = eventSteps.filter((step) => {
          const relevantStreams = step.streams.filter((stream) => (!st.cmpEventDiffOnly || stream.changed));
          return (!st.cmpEventDiffOnly || relevantStreams.some((stream) => stream.changed))
            && (!search || step.label.toLowerCase().includes(search) || relevantStreams.some(matchesSearch));
        });
        const selectedStep = candidates.find((step) => step.key === st.cmpEventStep) || candidates[0] || null;
        const rows = candidates.map((step) => {
          const stepChanged = step.streams.filter((stream) => stream.changed).length;
          const delta = step.currentCount - step.baselineCount;
          return `<button class="cmpmasterrow cmpsteprow${selectedStep === step ? ' selected' : ''}" type="button" data-cmp-event-step="${esc(step.key)}" aria-current="${selectedStep === step ? 'true' : 'false'}"><span class="cmpsteplabel"><i>${step.unattributed ? '?' : /^\d+$/.test(step.key) ? esc(step.key) : '·'}</i><span><strong>${esc(step.label)}</strong><small>${step.unattributed ? 'Timestamp unavailable' : `${stepChanged} changed stream${stepChanged === 1 ? '' : 's'}`}</small></span></span><span class="cmpmastercounts"><b>${step.baselineCount} → ${step.currentCount}</b><em>${delta > 0 ? '+' : ''}${delta}</em></span></button>`;
        }).join('');
        if (!selectedStep) return '<div class="cmpeventnomatch">No trail steps match the current filter.</div>';
        const stepStreams = rankedStreams(selectedStep.streams.filter((stream) => (!st.cmpEventDiffOnly || stream.changed)));
        const selectedStream = stepStreams.find((stream) => stream.stream === st.cmpStream) || stepStreams[0] || null;
        const chooser = selectedStream && stepStreams.length > 1 ? `<label class="cmpstepstream"><span>Stream</span><select data-cmp-step-stream aria-label="Stream within ${esc(selectedStep.label)}">${stepStreams.map((stream) => {
          const displayName = streamDisplayName(stream.stream);
          const name = displayName === stream.stream ? displayName : `${displayName} — ${stream.stream}`;
          return `<option value="${esc(stream.stream)}"${stream === selectedStream ? ' selected' : ''}>${esc(name)} · ${stream.baselineCount} → ${stream.currentCount}</option>`;
        }).join('')}</select></label>` : '';
        const unattributedNote = selectedStep.unattributed ? '<div class="cmpsteptruth" role="note"><strong>Not placed on the trail timeline.</strong> These records have no compatible timestamp. Their content can be compared, but the report cannot say which authored step produced them.</div>' : '<p class="cmpsteptruth">Records are assigned to the most recent authored-step boundary on each run. This is temporal context, not proof that the step caused the event.</p>';
        const wholeStream = selectedStream && events.streams.find((stream) => stream.stream === selectedStream.stream);
        // A step bucket contains only retained records, so carry the whole-stream capture warning
        // into its inspector. Otherwise a capped stream would look complete after being sliced.
        const inspectedStream = selectedStream && wholeStream && wholeStream.incomplete
          ? { ...selectedStream, incomplete: true }
          : selectedStream;
        const inspector = inspectedStream
          ? `${chooser}${unattributedNote}${streamInspector(inspectedStream, `${selectedStep.key}:${inspectedStream.stream}`, selectedStep.unattributed ? 'Unattributed records' : `Captured during step ${selectedStep.key}`)}`
          : `${chooser}${unattributedNote}<div class="cmpeventempty">No retained event records were attributed to this step.</div>`;
        return `<div class="cmpeventworkspace"><nav class="cmpmaster" aria-label="Trail steps"><header><strong>Trail steps</strong><span>${candidates.length} shown</span></header>${rows}</nav><div class="cmpstepdetail"><header><span>${selectedStep.unattributed ? 'Unattributed' : `Step ${esc(selectedStep.key)}`}</span><h3>${esc(selectedStep.label)}</h3><p class="cmpsidecomparison">${sideValue('base', selectedStep.baselineCount)}<span class="cmpsidearrow" aria-hidden="true">→</span>${sideValue('current', selectedStep.currentCount)}<span>retained records</span></p></header>${inspector}</div></div>`;
      };
      return `${decodeNote}${overview}${organizer}${stepUnavailable}${stepMode ? renderStepMode() : renderStreamMode()}`;
    };

    const manyEventSection = () => {
      if (pendingInflate) return `${compareViewHeader('Event streams', '<span role="status" aria-live="polite">Loading records…</span>')}<div class="cmpeventloading" role="status" aria-live="polite">Inflating event payloads…</div>`;
      if (!manyEvents) return compareViewHeader('Event streams', '<span>Unavailable</span>');
      if (!manyEvents.streams.length) {
        return compareViewHeader('Event streams', '<span>No captured streams</span>') + (eventsUnavailable
          ? '<div class="cmpdegraded" role="alert"><strong>Event comparison is unavailable.</strong> One or more event payloads could not be decoded, so an empty result cannot be treated as agreement.</div>'
          : '<p class="cmpnote">None of the selected runs captured event streams.</p>');
      }
      const allEqual = (values: number[]) => values.every((value) => value === values[0]);
      const search = st.cmpEventSearch.trim().toLowerCase();
      const matchesSearch = (stream: CompareManyStreamDiff) => !search || stream.stream.toLowerCase().includes(search)
        || stream.groups.some((group) => group.key.toLowerCase().includes(search));
      const spread = (stream: CompareManyStreamDiff) => Math.max(...stream.counts) - Math.min(...stream.counts);
      const candidates = manyEvents.streams
        .filter((stream) => (!st.cmpEventDiffOnly || stream.changed) && matchesSearch(stream))
        .slice()
        .sort((left, right) => Number(right.incomplete.some(Boolean)) - Number(left.incomplete.some(Boolean))
          || spread(right) - spread(left) || left.stream.localeCompare(right.stream));
      const selected = candidates.find((stream) => stream.stream === st.cmpStream) || candidates[0] || null;
      const changedCount = manyEvents.streams.filter((stream) => stream.changed).length;
      const totalRecords = comparedSessions.map((_, at) => manyEvents.streams.reduce((total, stream) => total + stream.counts[at], 0));
      const decodeNote = eventsUnavailable
        ? '<div class="cmpdegraded" role="alert"><strong>Event comparison is incomplete.</strong> One or more payloads could not be decoded; streams missing here may still exist in the archive.</div>'
        : '';
      const runTotals = totalRecords.map((count, at) => `<span class="cmpmanyvalue run${at % 4}" title="${esc(compareRunLabel(staged[at]))}">${runBadge(staged[at], at)}<strong>${count.toLocaleString()}</strong></span>`).join('');
      const overview = compareViewHeader('Event streams', `<strong role="status" aria-live="polite">${changedCount} of ${manyEvents.streams.length} differ</strong><span>${staged.length} runs</span><span class="cmpmanysummary">${runTotals}</span>`);
      const toolbar = `<div class="cmpeventtoolbar cmpmanytoolbar">
        <label class="cmpsearch"><input type="search" data-cmp-event-search value="${esc(st.cmpEventSearch)}" placeholder="Filter streams or event groups" aria-label="Filter event differences"></label>
        <button class="btn cmponly" type="button" data-cmp-event-all aria-pressed="${st.cmpEventDiffOnly}">${st.cmpEventDiffOnly ? 'Differences only' : 'All captured'}</button>
      </div>`;
      if (!selected) return `${decodeNote}${overview}${toolbar}<div class="cmpeventnomatch">No event streams match the current filter.</div>`;

      const inventory = candidates.map((stream) => {
        const min = Math.min(...stream.counts);
        const max = Math.max(...stream.counts);
        const description = stream.incomplete.some(Boolean) ? 'Partial capture'
          : min !== max ? `${min.toLocaleString()}–${max.toLocaleString()} records`
            : !stream.contentSame ? `Same count · record content varies`
              : stream.groups.some((group) => !allEqual(group.counts)) ? 'Event-group mix varies' : 'Matches after masking';
        const producer = streamDisplayName(stream.stream) === stream.stream ? '' : `<small class="cmpmasterid">${esc(stream.stream)}</small>`;
        return `<button class="cmpmasterrow${selected === stream ? ' selected' : ''}" type="button" data-cmp-stream="${esc(stream.stream)}" aria-current="${selected === stream ? 'true' : 'false'}" title="${esc(stream.stream)}"><span><strong>${esc(streamDisplayName(stream.stream))}</strong>${producer}<small>${esc(description)}</small></span><span class="cmpmastercounts"><b>${stream.counts.map((count) => count.toLocaleString()).join(' · ')}</b><em>${stream.changed ? 'varies' : 'same'}</em></span></button>`;
      }).join('');
      const shownGroups = selected.groupPath == null ? [] : selected.groups.filter((group) => !st.cmpEventDiffOnly || !allEqual(group.counts));
      const tableRows = selected.groupPath == null
        ? `<tr><th class="cmpkey" scope="row">All records</th>${selected.counts.map((count, at) => `<td class="cmpnum cmpmanycol run${at % 4}">${count.toLocaleString()}</td>`).join('')}</tr>`
        : shownGroups.map((group) => `<tr><th class="cmpkey" scope="row">${esc(group.key)}</th>${group.counts.map((count, at) => `<td class="cmpnum cmpmanycol run${at % 4}">${count.toLocaleString()}</td>`).join('')}</tr>`).join('');
      const hiddenGroups = selected.groupPath == null ? 0 : selected.groups.length - shownGroups.length;
      const headers = staged.map((sessionIndex, at) => `<th class="cmpmanycol run${at % 4}" scope="col">${runBadge(sessionIndex, at)}</th>`).join('');
      const partialRuns = selected.incomplete.map((incomplete, at) => incomplete ? runBadge(staged[at], at) : '').filter(Boolean);
      const trust = [
        partialRuns.length ? `<span class="cmptrustwarn">Partial capture: ${partialRuns.join('')}</span>` : '<span>All retained captures complete</span>',
        selected.maskedPaths.length ? `<span title="${esc(selected.maskedPaths.join(', '))}">⊘ ${selected.maskedPaths.length} volatile field${selected.maskedPaths.length === 1 ? '' : 's'} masked</span>` : '<span>No fields masked</span>',
        '<span>Equal-weight N-run comparison</span>',
      ].join('');
      const groupNote = selected.groupPath == null
        ? '<p class="cmpnote">No trustworthy shared grouping field was found, so this row compares stream totals.</p>'
        : `<p class="cmpnote">${hiddenGroups ? `${hiddenGroups} matching group${hiddenGroups === 1 ? '' : 's'} hidden · ` : ''}auto-grouped by <code>${esc(selected.groupPath)}</code>.</p>`;
      const inspector = `<section class="cmpinspector cmpmanyinspector" aria-labelledby="cmp-active-stream">
        <header class="cmpinspectorhead"><div><h3 id="cmp-active-stream">${esc(streamDisplayName(selected.stream))}</h3><code title="${esc(selected.stream)}">${esc(selected.stream)}</code></div><div class="cmpinspectorcount"><strong>${selected.changed ? 'Varies across runs' : 'Matches across runs'}</strong><span>${selected.groups.length ? `${shownGroups.length} groups shown` : 'stream totals'}</span></div></header>
        <div class="cmpevidence"><div class="cmptrust" role="group" aria-label="Comparison evidence">${trust}</div>${selected.maskedPaths.length ? `<p class="cmpnote cmpmask" title="${esc(selected.maskedPaths.join(', '))}">Not compared: ${esc(selected.maskedPaths.slice(0, 4).join(', '))}${selected.maskedPaths.length > 4 ? ` and ${selected.maskedPaths.length - 4} more` : ''}</p>` : ''}</div>
        <div class="cmpgrouptable"><table class="cmptable cmpevents cmpmanytable" aria-label="${esc(selected.stream)} across ${staged.length} runs"><thead><tr><th scope="col">${esc(selected.groupPath || 'Records')}</th>${headers}</tr></thead><tbody>${tableRows}</tbody></table>${groupNote}</div>
        <p class="cmpnote cmpmanytruth">This view compares totals and event-group distribution across every run. Select exactly two runs for ordered record-by-record and field differences.</p>
      </section>`;
      return `${decodeNote}${overview}${toolbar}<div class="cmpeventworkspace"><nav class="cmpmaster" aria-label="Event streams"><header><strong>Streams</strong><span>${candidates.length} shown</span></header>${inventory}</nav>${inspector}</div>`;
    };

    // ── Screens lane ──
    // The aligned run reduced to its scene changes, each with both runs' frames and a pixel diff:
    // the JVM golden gate's centre panel (baseline pixels, red where the runs disagree), computed
    // in the browser off the same threshold, so this view and a CI golden failure agree.
    const scenes = alignedScenes(tools.rows, (step) => frameFileAt(st.cmpBase, step), (step) => frameFileAt(st.cmpVs, step));
    const sceneEntry = (scene) => (scene.baselineFile && scene.currentFile ? cmpSceneDiffs.get(cmpDiffKey(scene)) : null) || null;
    const pctLabel = (percent) => (percent === 0 ? 'identical pixels' : `${percent >= 10 ? percent.toFixed(0) : percent.toFixed(2)}% of pixels differ`);
    const sceneDiffCell = (scene) => {
      const note = (html) => `<figure class="cmpframe cmpdiffcell"><div class="cmpdiffnote">${html}</div><figcaption class="cmpframecap">Difference</figcaption></figure>`;
      if (!scene.baselineFile || !scene.currentFile) return note(`Only ${sideBadge(scene.baselineFile ? 'base' : 'current')} has a frame here`);
      const entry = sceneEntry(scene);
      if (!entry || entry.state === 'pending') return note('comparing pixels…');
      if (entry.state === 'unavailable') return note('pixels unreadable — an image failed to load or is remote without CORS');
      if (entry.state === 'size_mismatch') return note(`Different sizes: ${sideBadge('base')} is ${esc(entry.baseline.join('×'))}, ${sideBadge('current')} is ${esc(entry.current.join('×'))} — no shared pixel grid to diff`);
      const over = entry.percent > SCENE_DIFF_THRESHOLD_PERCENT;
      return `<figure class="cmpframe cmpdiffcell${over ? ' cmpdiffover' : ''}">
        <div class="galshot cmpdiffshot" data-cmp-diff="${esc(cmpDiffKey(scene))}" role="button" tabindex="0" aria-label="Pixel diff at #${scene.position}: ${esc(pctLabel(entry.percent))}"><img alt="Pixel diff: ${esc(pctLabel(entry.percent))}" src="${entry.src}" /></div>
        <figcaption class="cmpframecap">Difference · ${esc(pctLabel(entry.percent))}</figcaption>
      </figure>`;
    };
    const screensSection = () => {
      if (!scenes.length) return '<p class="cmpnote">Neither run resolved screenshots along the aligned timeline.</p>';
      const cells = scenes.map((scene) => `<div class="cmpscene">
        <div class="cmpscenehead"><span class="cmphunkpos">#${scene.position}</span><code>${esc(scene.toolName)}</code></div>
        <div class="cmpsceneframes">${cmpFrame(st.cmpBase, scene.baselineFile, 'baseline', scene.position, scene.toolName)}${cmpFrame(st.cmpVs, scene.currentFile, 'current', scene.position, scene.toolName)}${sceneDiffCell(scene)}</div>
      </div>`).join('');
      return `<div class="cmpscenes">${cells}</div>
        <p class="cmpnote cmpsidelegend">A scene starts where either run's screen moves on. The diff panel uses ${sideBadge('base')}'s pixels, red where ${sideBadge('current')} differs by more than 0.1 RGBA distance; "differ" in the overview means more than ${SCENE_DIFF_THRESHOLD_PERCENT}% of pixels moved — the golden gate's default threshold.</p>`;
    };
    // The screens headline: known scene count immediately, pixel verdicts as they land. States are
    // spelled out — a scene that could not be compared must not disappear into the "match" tally.
    const screensGlance = () => {
      if (!scenes.length) return { text: 'no screenshots', differs: false };
      const pairable = scenes.filter((scene) => scene.baselineFile && scene.currentFile);
      const entries = pairable.map(sceneEntry);
      const pending = entries.some((e) => !e || e.state === 'pending');
      const parts = [`${scenes.length} scene${scenes.length === 1 ? '' : 's'}`];
      let over = 0;
      if (pending) parts.push('comparing pixels…');
      else {
        over = entries.filter((e) => e.state === 'done' && e.percent > SCENE_DIFF_THRESHOLD_PERCENT).length;
        const mismatched = entries.filter((e) => e.state === 'size_mismatch').length;
        const unavailable = entries.filter((e) => e.state === 'unavailable').length;
        parts.push(`${over} differ >${SCENE_DIFF_THRESHOLD_PERCENT}%`);
        if (mismatched) parts.push(`${mismatched} different sizes`);
        if (unavailable) parts.push(`${unavailable} unreadable`);
        if (pairable.length < scenes.length) parts.push(`${scenes.length - pairable.length} one-sided`);
      }
      return { text: parts.join(' · '), differs: over > 0 };
    };

    // Two different trails still diff — "how does this flow differ from that one" is a real
    // question — but the rows below pair calls by tool name, and across trails that pairing carries
    // no intent: a search trail's `textRegex: 'Pepperoni'` against a navigation trail's
    // `textRegex: 'Search'` renders as a change when nothing changed. Say so rather than let the
    // reader infer a comparison the data does not support.
    //
    // An empty identity is "unidentified", NOT a trail that two runs can share: comparing
    // `'' !== ''` alone let two runs with no trail identity at all pass as the same trail and
    // suppressed this note entirely, which is the one case the reader most needs it.
    const keyA = trailKey(a);
    const keyB = trailKey(b);
    const unidentified = !keyA || !keyB;
    const crossTrail = unidentified || keyA !== keyB;
    const pairing = ' — rows below pair calls by tool name, not by intent, so a difference here is not necessarily a change.';
    const crossTrailNote = multiRun || !crossTrail ? ''
      : unidentified
        ? `<p class="cmpcross" role="note"><strong>These runs carry no trail identity.</strong> Whether they are the same test cannot be told from the report${pairing}</p>`
        : `<p class="cmpcross" role="note"><strong>These are different trails.</strong> ${sideBadge('base')} ${esc(((a.meta || {}).title) || `Run ${st.cmpBase + 1}`)} vs ${sideBadge('current')} ${esc(((b.meta || {}).title) || `Run ${st.cmpVs + 1}`)}${pairing}</p>`;
    // ── Compact summaries for the content tabs ──
    const toolChangedCount = tools.argsChangedCount + tools.outcomeChangedCount + tools.baselineOnlyCount + tools.currentOnlyCount;
    const toolStat = !tools.rows.length ? 'none recorded'
      : !toolChangedCount ? `all ${tools.sameCount} identical`
        : [
          tools.argsChangedCount ? `${tools.argsChangedCount} args changed` : '',
          tools.outcomeChangedCount ? `${tools.outcomeChangedCount} outcome${tools.outcomeChangedCount === 1 ? '' : 's'} changed` : '',
          tools.baselineOnlyCount ? `${tools.baselineOnlyCount} only in ${sideBadge('base')}` : '',
          tools.currentOnlyCount ? `${tools.currentOnlyCount} only in ${sideBadge('current')}` : '',
        ].filter(Boolean).join(' · ');
    const tabButton = (tab, label) => `<button class="${st.cmpTab === tab ? 'active' : ''}" type="button" data-cmp-tab="${tab}"${st.cmpTab === tab ? ' aria-current="page"' : ''}>${label}</button>`;
    // Comparison capabilities register as peer tabs. New products can add a descriptor here
    // without creating another comparison shell; a capability may still declare that it needs a
    // deliberate pair until its model supports N equal peers.
    const comparePlugins = [
      { id: 'screens', label: 'Screens', scope: 'many' },
      { id: 'replay', label: 'Replay', scope: 'many' },
      { id: 'tools', label: 'Tool calls', scope: 'pair' },
      { id: 'events', label: 'Event streams', scope: 'many' },
    ].filter((plugin) => plugin.scope === 'many' || !multiRun);
    const tabs = `<nav aria-label="Comparison features">${comparePlugins.map((plugin) => tabButton(plugin.id, plugin.label)).join('')}</nav>`;
    const visualBody = (mode: 'screens' | 'replay') => {
      if (mode === 'screens' && !multiRun) {
        queueSceneDiffs(scenes);
        const glance = screensGlance();
        const facts = `<span>2 runs</span><span>${glance.text}</span><span>Pixel comparison</span>`;
        return `<section class="cmpvisuals" aria-label="Screens across selected runs">
          ${compareViewHeader('Screens', facts)}
          <div class="cmpvisualstage">${screensSection()}</div>
        </section>`;
      }
      const lanes = trailLanes();
      const matrix = trailMatrix();
      const stepCount = matrix.rows.filter((row) => row.num > 0).length;
      const laneBar = trailAllLanes().length > 1
        ? `<div class="traillanebar" role="group" aria-label="Runs shown">${trailAllLanes().map((lane) => `<button class="traillanechip${lane.on ? ' on' : ''}" type="button" data-trail-lane="${lane.session}" aria-pressed="${lane.on}" title="${esc(lane.on ? `Hide ${lane.label}` : `Show ${lane.label}`)}"><span class="idxstatusdot ${esc(lane.outcome)}" aria-hidden="true"></span><span>${esc(lane.label)}</span></button>`).join('')}</div>`
        : '';
      const showAll = mode === 'screens'
        ? `<button class="lightboxtoggle" type="button" role="switch" id="trailall" aria-checked="${st.trailAll}"><span class="lightboxtoggletrack" aria-hidden="true"><span class="lightboxtogglethumb"></span></span><span>All screenshots</span></button>`
        : '';
      if (mode === 'replay') armReplayInflation(trailScopeSessions().map((i) => SESSIONS[i]), () => st.compareMode && st.cmpTab === 'replay');
      const stage = mode === 'replay'
        ? `<div class="cmpvisualstage trailmain trailreplaymain">${trailReplayBody(lanes, matrix, buildReplayTimeline(matrix))}</div>`
        : `<div class="cmpvisualstage">${trailStepsBody(lanes, matrix, multiRun ? null : { base: st.cmpBase, current: st.cmpVs })}</div>`;
      const alignment = matrix.join === 'step' ? 'Authored-step alignment' : 'Positional alignment';
      const facts = `<span>${staged.length} runs</span><span>${stepCount} step${stepCount === 1 ? '' : 's'}</span><span>${alignment}</span>`;
      return `<section class="cmpvisuals" aria-label="${mode === 'replay' ? 'Replay' : 'Screens'} across selected runs">
        ${compareViewHeader(mode === 'replay' ? 'Replay' : 'Screens', facts, `${laneBar}${showAll}`)}
        ${stage}
      </section>`;
    };
    const unavailableTitle = st.cmpTab === 'screens' ? 'Screens' : st.cmpTab === 'replay' ? 'Replay' : st.cmpTab === 'tools' ? 'Tool calls' : 'Event streams';
    const unavailableBody = `<section>${compareViewHeader(unavailableTitle, '<span>Unavailable</span>')}<div class="cmpdegraded" role="alert">One or more run payloads are missing or malformed, so this comparison cannot be completed.</div></section>`;
    const body = degradedRuns.length ? unavailableBody
      : st.cmpTab === 'screens' ? visualBody('screens')
        : st.cmpTab === 'replay' ? visualBody('replay')
        : st.cmpTab === 'tools' ? `<section>${compareViewHeader('Tool calls', `<span>${toolStat}</span>`)}${toolSection}</section>`
          : `<section class="cmpeventssection" aria-label="Event streams">${multiRun ? manyEventSection() : eventSection()}</section>`;
    return `
      <header class="detailheader compareheader">
        <div class="title-row detailtitle comparetitle"><div class="detailedge"><button class="back" type="button" data-back aria-label="Back to runs" title="Back to runs">${BACK_ICON_SVG}</button></div>${multiRun ? `<div class="runidentity"><h1>${compareTitle}</h1></div>` : `<div class="comparetitleheading"><h1>${compareTitle}</h1></div><div class="cmppickers comparetitlepickers">${picker('base', st.cmpBase, 'A')}<button class="btn cmpswap" type="button" data-cmp-swap aria-label="Swap A and B" title="Swap A and B">${COMPARE_ICON_SVG}</button>${picker('vs', st.cmpVs, 'B')}</div>`}</div>
        ${tabs}
      </header>
      <main class="cmpmain"><div class="indexshell trailshellwide">${missingNote}${degradedNote}${crossTrailNote}${body}</div></main>`;
  };

  const disposeTabMount = () => {
    const mount = tabMount;
    tabMount = null;
    if (mount) { try { mount.dispose(); } catch (_) { /* a failed teardown must not block the next render */ } }
  };
  // Hands the open run to the mounted tab render() left a container for. The host is the tab's
  // whole view of the report: positions cross it as epoch ms on the capture clock, and the viewer
  // turns them into the route's `at` (ms from the run's first timestamp), as the Timeline does.
  // The route's `at` counts from the run's first row, which a live run can receive late. Kept as
  // an epoch, the moment the reader is on is re-counted from the new origin, so the link still opens it.
  const rebaseTabMoment = () => {
    const t0 = traceT0();
    if (st.tabAt == null || t0 == null) return;
    const key = `${st.session}:${st.tab}`;
    // Anchored when the offset came from elsewhere (a link, history); rebased when only the origin moved.
    if (!tabMoment || tabMoment.key !== key || tabMoment.at !== st.tabAt) tabMoment = { key, at: st.tabAt, epochMs: t0 + st.tabAt };
    const rebased = Math.round(tabMoment.epochMs - t0);
    if (rebased === st.tabAt) return;
    st.tabAt = rebased;
    tabMoment.at = rebased;
    writeRoute(true);
  };
  const mountActiveTab = () => {
    const previousKey = previousTabMountKey;
    if (st.view !== 'detail' || MOUNTED_TABS.indexOf(st.tab) < 0) return;
    rebaseTabMoment();
    const container = root.querySelector<HTMLElement>('[data-tabmount]');
    if (!container) return;
    const session = st.session;
    const tab = st.tab;
    const t0 = traceT0();
    // Only Theater plays recordings; resolving them can decode or read whole videos.
    const clips = tab === 'theater'
      ? sessionRecordings(session).map((_, k) => sessionClipAt(session, k)).filter((clip): clip is VideoClip => clip != null)
      : [];
    const stateKey = `${session}:${tab}`;
    lastTabMountKey = stateKey;
    const host: ReportTabHost = {
      deviceFrames: options.deviceFrames,
      session: D,
      sessionIndex: session,
      clips,
      shotSrc: (file) => (file ? safeImageSrc(D.shots[file]) || null : null),
      events: sessionEvents(D),
      eventsPending: !eventsInflater.settled(D),
      attachmentSrc: attachmentSource,
      openAttachment: (ref, opener) => openAttachment(ref, opener, false),
      network: sessionNetwork(D),
      reducedMotion: prefersReducedMotion(),
      initialEpochMs: st.tabAt != null && t0 != null ? t0 + st.tabAt : null,
      seek: tabSeek && st.tabAt != null,
      inPlace: previousKey === stateKey && !tabSeek,
      setEpochMs: (ms) => {
        if (st.view !== 'detail' || st.session !== session || st.tab !== tab) return;
        // Signed: recordings and event streams can start before the first trace row.
        st.tabAt = ms == null || t0 == null || !Number.isFinite(ms) ? null : Math.round(ms - t0);
        tabMoment = st.tabAt == null || ms == null ? null : { key: stateKey, at: st.tabAt, epochMs: ms };
        writeRoute(true);
      },
      shareLink: shareLinkAvailable() ? reportLink : undefined,
      openTab: (asked, epochMs) => {
        if (st.view !== 'detail' || st.session !== session) return;
        // A tab the embedder hid sends the reader where the run opens, as a link naming it does.
        const next: string = tabShown(asked) ? asked : openingTab();
        stopTimeline();
        st.tab = next;
        st.tabAt = MOUNTED_TABS.indexOf(next) >= 0 && epochMs != null && t0 != null ? Math.round(epochMs - t0) : null;
        tabMoment = st.tabAt == null || epochMs == null ? null : { key: `${session}:${next}`, at: st.tabAt, epochMs };
        tabSeek = st.tabAt != null;
        if (next === 'timeline' && epochMs != null) {
          // The step that was running at that moment: the last selectable row started by then.
          const rows = D.trace.filter((t) => t.ts != null && t.ts <= epochMs);
          const row = rows.length ? rows[rows.length - 1] : D.trace[0];
          const selectable = row ? selectableTimelineIndexFor(row.i) : -1;
          if (selectable >= 0) { st.step = D.trace[selectable].i; st.kid = null; revealTimelineStep(st.step); }
        }
        writeRoute(false);
        render();
        if (st.tab === 'timeline') centerTimelineSelection(true);
      },
      state: tabMountState[stateKey] || (tabMountState[stateKey] = {}),
    };
    tabSeek = false;
    try {
      tabMount = (tab === 'theater' ? mountTheater : mountSummary)(container, host);
    } catch (err) {
      // A tab that cannot lay this run out says so in place; the rest of the report still works.
      container.innerHTML = `<div class="empty">This view could not be drawn for this run.</div>`;
      if (typeof console !== 'undefined') console.error(err);
    }
  };
  // A mounted tab's control is rebuilt by every remount, so a live update would drop the reader's
  // focus mid-typing. Named by its tag and every data attribute it carries, and by its place among
  // controls named the same, it is found again in the new mount.
  const tabFocusOf = (): { selector: string; nth: number; start: number | null; end: number | null } | null => {
    const active = document.activeElement as HTMLElement | null;
    const mount = active && active.closest ? active.closest('[data-tabmount]') : null;
    if (!active || !mount) return null;
    // A control whose place can move (a note an earlier event pushes down) names itself in `data-focus-key`.
    const key = active.getAttribute('data-focus-key');
    const attrs = Array.from(active.attributes).filter((a) => (key != null ? a.name === 'data-focus-key' : a.name.indexOf('data-') === 0));
    if (!attrs.length) return null;
    const quote = (value: string) => value.replace(/["\\]/g, '\\$&');
    const selector = active.tagName.toLowerCase() + attrs.map((a) => (a.value ? `[${a.name}="${quote(a.value)}"]` : `[${a.name}]`)).join('');
    const field = active as HTMLInputElement;
    const typed = typeof field.selectionStart === 'number';
    const nth = Array.from(mount.querySelectorAll(selector)).indexOf(active);
    return { selector, nth, start: typed ? field.selectionStart : null, end: typed ? field.selectionEnd : null };
  };
  const restoreTabFocus = (focus: ReturnType<typeof tabFocusOf>) => {
    const matches = focus ? root.querySelectorAll<HTMLElement>(`[data-tabmount] ${focus.selector}`) : null;
    const target = focus && matches ? matches[focus.nth] ?? null : null;
    if (!focus || !target || target === document.activeElement) return;
    target.focus({ preventScroll: true });
    if (focus.start != null && typeof (target as HTMLInputElement).setSelectionRange === 'function') {
      try { (target as HTMLInputElement).setSelectionRange(focus.start, focus.end ?? focus.start); } catch (e) { /* not a text field */ }
    }
  };
  const render = (preserveTimelineScroll = false) => {
    const tabFocus = tabFocusOf();
    disposeTabMount();
    previousTabMountKey = lastTabMountKey;
    lastTabMountKey = null;
    const previousTimelineScroll = preserveTimelineScroll ? root.querySelector<HTMLElement>('.timelinescroll')?.scrollTop : null;
    const previousMainScroll = preserveTimelineScroll ? root.querySelector<HTMLElement>('main')?.scrollTop : null;
    // Sideways too: Compare's Screens stage is a wide lane scroller, and an in-place re-render (a row
    // expanding, a lane toggled off) would otherwise snap it back to the first device.
    const previousMainScrollLeft = preserveTimelineScroll ? root.querySelector<HTMLElement>('main')?.scrollLeft : null;
    const previousPageScroll = preserveTimelineScroll && typeof window.scrollY === 'number' ? window.scrollY : null;
    const openEventKeys = preserveTimelineScroll ? openTimelineEventKeys() : null;
    // A new pass reads the sessions again, so last pass's matrix is not this pass's answer.
    trailMatrixThisRender = null;
    const active = preserveTimelineScroll ? document.activeElement as HTMLElement | null : null;
    const activeCmpPicker = active && active.closest ? active.closest<HTMLElement>('[data-cmp-picker]') : null;
    timelinePreview = null;
    const focusSelector = active && active.matches('[data-scrub]') ? '[data-scrub]'
      : active && active.matches('[data-back]') ? '[data-back]'
      : active && active.matches('[data-theme-toggle]') ? '[data-theme-toggle]'
      : active && active.matches('[data-kidsel]') ? `[data-kidsel="${active.dataset.kidsel}"]`
      // A step header stays put across a render, so focus returns to the header the reader just
      // toggled. Sending it to the selected step instead would aim at a row the collapse just hid.
      : active && active.matches('[data-group]') ? `[data-group="${active.dataset.group}"]`
      : active && active.matches('[data-step]') ? `[data-step="${st.step}"]`
      : active && active.matches('[data-llm]') ? `[data-llm="${active.dataset.llm}"]`
      : active && active.matches('[data-tlstream]') ? `[data-tlstream="${active.dataset.tlstream}"]`
      : active && active.matches('[data-tlstreams]') ? `[data-tlstreams="${active.dataset.tlstreams}"]`
      : active && active.matches('[data-tlkind]') ? `[data-tlkind="${active.dataset.tlkind}"]`
      : active && active.matches('[data-tlkinds]') ? `[data-tlkinds="${active.dataset.tlkinds}"]`
      // A pick checkbox survives its own toggle, so focus returns to the box the reader just ticked
      // rather than falling to <body> — otherwise ticking a second run means finding the list again.
      : active && active.matches('[data-pick]') ? `[data-pick="${active.dataset.pick}"]`
      : activeCmpPicker ? `[data-cmp-picker="${activeCmpPicker.dataset.cmpPicker}"] > summary`
      : active && active.matches('[data-cmp-swap]') ? '[data-cmp-swap]'
      : active && active.matches('[data-cmp-tab]') ? `[data-cmp-tab="${active.dataset.cmpTab}"]`
      : active && active.matches('[data-cmp-stream]') ? `[data-cmp-stream="${active.dataset.cmpStream || ''}"]`
      : active && active.matches('[data-cmp-organize]') ? `[data-cmp-organize="${active.dataset.cmpOrganize}"]`
      : active && active.matches('[data-cmp-event-step]') ? `[data-cmp-event-step="${active.dataset.cmpEventStep}"]`
      : active && active.matches('[data-cmp-place-action]') ? `[data-cmp-place-action="${active.dataset.cmpPlaceAction}"]`
      : active && active.matches('[data-cmp-full]') ? `[data-cmp-full="${active.dataset.cmpFull}"]`
      : active && active.matches('[data-cmp-event-all]') ? '[data-cmp-event-all]'
      : active && active.matches('[data-cmp-event-search]') ? '[data-cmp-event-search]'
      : active && active.matches('[data-cmp-step-stream]') ? '[data-cmp-step-stream]'
      : active && active.matches('[data-cmp-event]') ? `[data-cmp-event="${active.dataset.cmpEvent}"]`
      : active && active.matches('[data-cmp-diff]') ? `[data-cmp-diff="${active.dataset.cmpDiff}"]`
      : active && ['prev', 'next', 'tlplay'].indexOf(active.id) >= 0 ? `#${active.id}`
      : null;
    const pageTransition = st.pageTransition;
    st.pageTransition = '';
    root.className = pageTransition ? `page-enter-${pageTransition}` : '';
    // A trail tab the open run turns out not to be able to stage — no trail identity, a link-out
    // stub, a hydrated run with no trace — falls back to the timeline rather than drawing an empty
    // stage. Asked only once every lane is here: mid-hydration every run looks traceless.
    if (onTrailTab() && !detailTrailScope().some((i) => unhydrated.has(i)) && !detailTrailAvailable(st.session)) st.tab = 'timeline';
    if (st.view === 'compare') {
      root.innerHTML = renderCompareView();
      // An in-view toggle (a gap expanding) re-renders in place: hold the reader's spot in the
      // diff rather than snapping a 15,000px comparison back to the top.
      const cmpMain = previousMainScroll != null && root.querySelector<HTMLElement>('main');
      if (cmpMain) cmpMain.scrollTop = previousMainScroll;
      wire();
      return;
    }
    if (st.view === 'index') {
      const runDate = indexRunDate();
      root.innerHTML = `
        ${renderIndexHeader()}
        ${renderPickBar()}
        <main><div class="indexshell indexruns${st.compareMode ? ' comparemode' : ''}${compareModeEntering ? ' compareenter' : ''}"${indexShellStyle()}>${renderIndex()}</div></main>
        <footer class="indexfooter"><div class="indexshell indexfootercontent"${indexShellStyle()}>${renderIndexSummary()}${renderIndexMetrics()}${runDate ? `<span class="detailfooteritem indexrundate"><span class="k">Run on</span><span class="v">${esc(runDate)}</span></span>` : ''}</div></footer>`;
      wire();
      return;
    }
    if (unhydrated.has(st.session)) {
      // The session's #tb-session chunk hasn't streamed in yet (openSession is awaiting it): hold
      // the detail view with its header + a loading note instead of rendering empty-trace panes.
      // `notabs` restores the bottom padding the tab nav normally contributes, so the header isn't
      // a title flush against its own border. A deep link into a late run of a big CI report can
      // wait a while (the chunk is behind every earlier run's bytes), so the note carries live
      // download progress, and the run index (already fully rendered from #tb-index) stays one
      // click away instead of the view being a dead end.
      const outcome = indexOutcome(D);
      const outcomeLabel = indexOutcomeLabel(outcome);
      root.innerHTML = `
        <header class="detailheader notabs">
          <div class="title-row detailtitle${MULTI ? '' : ' noback'}">${MULTI ? `<div class="detailedge"><button class="back" type="button" data-back aria-label="All runs" title="All runs">${BACK_ICON_SVG}</button></div>` : ''}<div class="runidentity"><span class="idxstatus" role="img" aria-label="${esc(outcomeLabel)}" title="${esc(outcomeLabel)}"><span class="idxstatusdot ${esc(outcome)}" aria-hidden="true"></span></span><h1>${esc((D.meta || {}).title)}</h1></div><div class="detailactions">${renderThemeToggle()}</div></div>
        </header>
        <main><div class="runloading" role="status">
          <div class="tb-boot-spinner" aria-hidden="true"></div>
          <div class="tb-boot-title">Loading run…</div>
          <div class="tb-boot-note" data-run-loading-progress>${esc(loadingProgressText())}</div>
          ${MULTI ? '<button class="btn" type="button" data-back>All runs</button>' : ''}
        </div></main>`;
      wire();
      return;
    }
    const m = D.meta;
    const detailOutcome = indexOutcome(D);
    const source = trailSourceDetails(m.trailSourceUrl);
    const sourceLine = source ? `<div class="trailsource">Trail source: <a href="${esc(source.url)}" target="_blank" rel="noopener noreferrer" aria-label="${esc(`Trail source: ${source.url}`)}" title="${esc(source.url)}">${esc(source.repo)} / ${esc(source.path)} @ ${source.commit.slice(0, 12)} ↗</a></div>` : '';
    const detailOutcomeLabel = indexOutcomeLabel(detailOutcome);
    const detailComparePartner = sameTrailComparePartner(st.session);
    // Built once: it parses and rewrites a URL, and the header asks both whether there is one and
    // what it is.
    const detailAllRunsCompare = allRunsCompareHref(st.session);
    const lightboxStepFrameCount = countLightboxSteps();
    const hasShots = lightboxStepFrameCount > 0;
    // The trail projection, beside the run's other views: playing the run back with every device
    // on one clock. A run that can't be staged as a trail (no identity, a link-out stub, no trace)
    // simply doesn't get it.
    const trailTab = TRAIL_TABS.indexOf(st.tab) >= 0;
    const trailTabs: string[][] = detailTrailAvailable(st.session)
      ? [['replay', 'Replay']]
      : [];
    // A chunked report parses a run's trace on first open, so the OTHER lanes of this run's trail
    // can still be streaming when the tab is deep-linked or clicked into. Drawing the stage anyway
    // would show one full lane beside empty ones and then rearrange under the reader, so the tab
    // holds a loading shell (the tab nav stays — the reader can leave) until every lane is here.
    const trailLanesLoading = trailTab && detailTrailScope().some((i) => unhydrated.has(i));
    const tabs = [
      ...(theaterShown(D) ? [['theater', 'Theater']] : []),
      ...(summaryShown(D) ? [['summary', 'Summary']] : []),
      ['timeline', 'Timeline'],
      ...trailTabs,
      ...(hasShots ? [['lightbox', `Lightbox <span class="counttoken">${lightboxStepFrameCount}</span>`]] : []),
      ...(firstPlayableClipIndex(st.session) >= 0 ? [['video', 'Video']] : []),
      ...(D.llm.length ? [['llm', `LLM <span class="counttoken">${D.llm.length}</span>`]] : []),
      ...(yamlRootSection(D.recordingYaml, 'config') || yamlRootSection(D.originalYaml, 'config') ? [['config', 'Config']] : []),
      ...(D.recordingYaml || D.originalYaml ? [['recording', 'YAML']] : []),
      ...(hasDeviceLog(D) ? [['device', 'Device logs']] : []),
      ...(D.visibleStrings && D.visibleStrings.length ? [['strings', 'Strings']] : []),
      ['info', 'Info'],
    ].filter(([tab]) => tabShown(tab));
    const body = trailLanesLoading
      ? `<div class="runloading" role="status"><div class="tb-boot-spinner" aria-hidden="true"></div><div class="tb-boot-title">Loading the other devices…</div><div class="tb-boot-note" data-run-loading-progress>${esc(loadingProgressText())}</div></div>`
      : st.tab === 'timeline' ? renderTimeline()
      : MOUNTED_TABS.indexOf(st.tab) >= 0 ? `<div class="tabmount" data-tabmount="${esc(st.tab)}"></div>`
      : trailTab ? renderTrailBody()
      : st.tab === 'lightbox' ? renderLightbox()
      : st.tab === 'video' ? renderVideo()
      : st.tab === 'llm' ? renderLlm()
      : st.tab === 'config' ? renderConfig()
      : st.tab === 'recording' ? renderRecording()
      : st.tab === 'device' ? renderDevice()
      : st.tab === 'strings' ? renderStrings()
      : renderInfo();
    const shotCount = screenshotEntries(D).length;
    const logsAvailable = hasLogs(D);
    const localPrompt = localRunAgentPrompt(m);
    // Both image exports write out bytes this document holds: Export report snapshots the document
    // itself, Export screenshots zips its frames. A linked report holds neither, so it offers
    // neither — an "Export screenshots 0" that a reader can't click would also be claiming a run
    // with frames on screen has none. Producing a portable copy of a linked report is the embedding
    // host's job, and its own share action does exactly that.
    // Export report additionally needs a payload node to rewrite in the clone
    // (documentCarriesItsPayload); Export screenshots builds its own blob from the frames and
    // doesn't care where the payload came from.
    const framesEmbedded = !linksItsFrames(D);
    const exportMenu = `<details class="exportmenu" data-export-menu><summary aria-label="Run and export options" title="Run and export options"><span class="exportdots" aria-hidden="true"><span class="exportdot"></span><span class="exportdot"></span><span class="exportdot"></span></span></summary><div class="exportmenuitems">${shareLinkAvailable() ? '<button class="exportmenuitem" type="button" id="copylinkrun">Copy link</button>' : ''}<button class="exportmenuitem" type="button" id="copylocalprompt"${localPrompt ? '' : ' disabled'}>Copy local run prompt</button>${framesEmbedded ? `${documentCarriesItsPayload ? '<button class="exportmenuitem" type="button" id="exportrun">Export report</button>' : ''}<button class="exportmenuitem" type="button" id="exportscreenshots"${shotCount ? '' : ' disabled'}><span>Export screenshots</span><span class="count">${shotCount}</span></button>` : ''}<button class="exportmenuitem" type="button" id="exportlogs"${logsAvailable ? '' : ' disabled'}>Export logs</button><button class="exportmenuitem" type="button" id="openperfetto"${(D.trace || []).some((row) => row.ts != null) ? '' : ' disabled'} title="Open this run's steps, tool calls, LLM calls, event streams and traced spans as a trace in ui.perfetto.dev (opens in a new tab; the trace is handed straight to that tab and is not sent to any server)">Open in Perfetto</button></div></details>`;
    const footerItems = [['Target', m.target], ['App version', m.appVersion], ['Platform', m.platform], ['Device classifier', m.deviceClassifier], ['Device type', m.deviceType], ['Device', m.device], ['Bundle / package', m.appId], ['Total duration', m.duration], ['Tokens used', llmTokensLabel(D.llm || [])], ['LLM cost', llmCostLabel(D.llm || [])]]
      .filter(([, v]) => v != null && v !== '').map(([k, v]) => `<span class="detailfooteritem"><span class="k">${k}</span><span class="v">${esc(v)}</span></span>`).join('');
    const runOn = m.ranAt ? `<span class="detailfooteritem runon"><span class="k">Run on</span><span class="v">${esc(m.ranAt)}</span></span>` : '';
    const tabsNav = `<nav aria-label="Report views">${tabs.map(([id, l]) => `<button class="${st.tab === id ? 'active' : ''}" data-tab="${id}">${l}</button>`).join('')}</nav>`;
    // Embedded, the identity row is the host's job, so the tabs and the export menu share one row
    // instead: tabs left, ⋯ right. The menu can't simply be dropped with the row — four of its five
    // items (Copy link, Copy local run prompt, Export screenshots, Export logs) have no equivalent
    // in the host's own run actions.
    // The trail projections carry a toolbar of their own — which devices are on stage, and the
    // controls that shape the projection. It rides under the tab nav rather than inside <main>,
    // whose layout the Replay stage owns outright.
    const trailToolbar = trailTab && !trailLanesLoading ? renderTrailToolbar() : '';
    const header = EMBEDDED
      ? `<header class="detailheader notitle"><div class="tabrow">${tabsNav}<div class="detailactions">${exportMenu}</div></div>${trailToolbar}</header>`
      : `<header class="detailheader">
        <div class="title-row detailtitle${MULTI ? '' : ' noback'}">${MULTI ? `<div class="detailedge"><button class="back" type="button" data-back aria-label="All runs" title="All runs">${BACK_ICON_SVG}</button></div>` : ''}<div class="runidentity"><span class="idxstatus" role="img" aria-label="${esc(detailOutcomeLabel)}" title="${esc(detailOutcomeLabel)}"><span class="idxstatusdot ${esc(detailOutcome)}" aria-hidden="true"></span></span><h1>${esc(m.title)}</h1></div><div class="detailactions">${detailComparePartner != null
          ? `<button class="btn idxcompare" type="button" data-goto-compare="${st.session}" title="Compare with another device in this trail">${COMPARE_ICON_SVG}<span>Compare</span></button>`
          : detailAllRunsCompare
            ? `<a class="btn idxcompare" href="${esc(detailAllRunsCompare)}" title="Compare with another recent run">${COMPARE_ICON_SVG}<span>Compare</span></a>`
            : ''}${renderThemeToggle()}${exportMenu}</div></div>
        ${sourceLine}${tabsNav}${trailToolbar}
      </header>`;
    // The Streams menu and the event rows simply vanish when the payload can't be read, which looks
    // exactly like a run that captured none; Compare says so in the same words.
    const eventsNotice = sessionEventsUnavailable(D)
      ? '<div class="cmpdegraded detailnotice" role="alert"><strong>Event streams are unavailable.</strong> This run\'s event payload could not be loaded or decoded, so the absence of streams here does not mean none were captured.</div>'
      : '';
    root.innerHTML = `
      ${header}
      ${eventsNotice}
      <main class="${trailLanesLoading ? '' : MOUNTED_TABS.indexOf(st.tab) >= 0 ? 'tabmountmain' : st.tab === 'timeline' ? 'timelinemain' : trailTab ? 'trailmain trailreplaymain' : ''}">${body}</main>
      ${!trailLanesLoading && st.tab === 'timeline' && D.trace.length ? scrubberHtml(timelineAxis(), streamEvents(), selectedEntryIndex()) : ''}
      <footer class="detailfooter"><div class="detailfootermeta" tabindex="0" aria-label="Run metadata">${footerItems}${runOn}</div></footer>`;
    wire();
    mountActiveTab();
    if (lastTabMountKey !== null && lastTabMountKey === previousTabMountKey) restoreTabFocus(tabFocus);
    // Before the scroll restores below: an expanded body is content, and clamping a scrollTop
    // against a shorter list would land the reader somewhere other than where they were.
    if (openEventKeys && openEventKeys.size) reopenTimelineEvents(openEventKeys);
    if (previousTimelineScroll != null) {
      const timelineList = root.querySelector<HTMLElement>('.timelinescroll');
      if (timelineList) timelineList.scrollTop = previousTimelineScroll;
    }
    if (pendingTrackReveal != null && pendingTrackReveal.session !== st.session) pendingTrackReveal = null;
    if (pendingTrackReveal != null && st.tab === 'timeline') {
      const key = pendingTrackReveal.key;
      if (Array.from(root.querySelectorAll<HTMLElement>('.timelineevent[data-lazykey]')).some((el) => el.dataset.lazykey === key)) {
        pendingTrackReveal = null;
        reopenTimelineEvents(new Set([key]));
        centerTimelineRow(`.timelineevent[data-lazykey="${key.replace(/["\\]/g, '\\$&')}"]`);
      }
    }
    if (previousMainScroll != null) {
      const main = root.querySelector<HTMLElement>('main');
      if (main) main.scrollTop = previousMainScroll;
      if (main && previousMainScrollLeft != null) main.scrollLeft = previousMainScrollLeft;
    }
    if (previousPageScroll != null && typeof window.scrollTo === 'function') window.scrollTo(0, previousPageScroll);
    if (focusSelector) root.querySelector<HTMLElement>(focusSelector)?.focus({ preventScroll: true });
    // A `?llm=N` deep link: land the reader on the highlighted table row and open its transcript
    // (the lightbox is the detail surface, so the link opens straight into it; closing leaves the
    // reader at the row).
    if (pendingLlmOpen) {
      const historyBacked = pendingLlmHistoryBacked;
      pendingLlmOpen = false;
      pendingLlmHistoryBacked = false;
      if (st.llmSel >= 0 && st.llmSel < D.llm.length) {
        const rowEl = root.querySelector<HTMLElement>(st.tab === 'llm' ? `[data-llm="${st.llmSel}"]` : `[data-tx="${st.llmSel}"]`);
        if (rowEl && typeof rowEl.scrollIntoView === 'function') rowEl.scrollIntoView({ block: 'center' });
        openTranscript(st.llmSel, rowEl, false, historyBacked);
      }
    }
    if (pendingInspectorOpen != null) {
      const step = pendingInspectorOpen;
      const historyBacked = pendingInspectorHistoryBacked;
      pendingInspectorOpen = null;
      pendingInspectorHistoryBacked = false;
      if (st.tab === 'timeline' && D.trace.some((t) => t.i === step)) openInspector(step, false, historyBacked);
    }
  };

  let zoomEl = null;
  let zoomReturnFocus = null;
  let zoomMove = null;
  // The zoomed still's player, when its step was recorded: the still is the stretch's last frame,
  // and scrubbing back or playing shows the recording leading up to it.
  let zoomClip: { player: ShotClipPlayer; ui: ShotClipBar; layer: HTMLElement } | null = null;
  const stopZoomClip = () => {
    const active = zoomClip;
    if (!active) return;
    zoomClip = null;
    active.player.stop();
    if (active.ui.bar.parentNode) active.ui.bar.parentNode.removeChild(active.ui.bar);
    if (active.layer.classList) active.layer.classList.remove('clipshown');
  };
  // Space plays or pauses, `,` and `.` step a frame back or forward — except where a focused
  // control already owns the key.
  const zoomClipKey = (e: KeyboardEvent): boolean => {
    if (!zoomClip) return false;
    const target = e.target as HTMLElement | null;
    const onControl = !!(target && typeof target.closest === 'function' && target.closest('button, input, select, textarea'));
    if (e.key === ' ' && !onControl) { e.preventDefault(); zoomClip.player.toggle(); return true; }
    if (e.key === ',' || e.key === '.') { e.preventDefault(); zoomClip.player.stepFrames(e.key === ',' ? -1 : 1); return true; }
    return false;
  };
  const dataUrlBlob = (url: string): Blob | null => {
    const m = /^data:([^;,]*)(;base64)?,(.*)$/s.exec(url);
    if (!m) return null;
    const bytes = m[2] ? Uint8Array.from(atob(m[3]), (c) => c.charCodeAt(0)) : new TextEncoder().encode(decodeURIComponent(m[3]));
    return new Blob([bytes], { type: m[1] || 'application/octet-stream' });
  };
  // "Open frame": the frame on screen, in a new tab — the screenshot itself when resting on it,
  // else the recording's frame drawn off the element. Browsers won't navigate a tab to a data: URL,
  // so the screenshot goes as a blob. Where no tab can open (a popup blocker, or the desktop app's
  // web view, which drops window.open like it drops downloads) or the frame can't be read (a
  // recording from another origin without CORS taints the canvas), the button says so instead.
  const openShotFrame = (player: ShotClipPlayer, stillSrc: string, button: HTMLButtonElement) => {
    let url: string | null = null;
    let owned = false;
    try {
      if (player.atEnd()) {
        const blob = /^data:/i.test(stillSrc) ? dataUrlBlob(stillSrc) : null;
        if (blob) { url = URL.createObjectURL(blob); owned = true; } else url = stillSrc;
      } else {
        const source = clipFrameSource(player.vid);
        const width = (source as HTMLVideoElement).videoWidth || source.width;
        const height = (source as HTMLVideoElement).videoHeight || source.height;
        const canvas = document.createElement('canvas');
        canvas.width = width; canvas.height = height;
        const g = canvas.getContext('2d');
        if (!g || !width || !height) throw new Error('no frame');
        g.drawImage(source, 0, 0, width, height);
        const blob = dataUrlBlob(canvas.toDataURL('image/png'));
        if (blob) { url = URL.createObjectURL(blob); owned = true; }
      }
    } catch (err) { url = null; }
    if (!url) { button.textContent = "Can't open this frame"; button.disabled = true; return; }
    // Not 'noopener': that makes window.open return null even when the tab opened, and null is the
    // only sign that nothing did. The opener is cut by hand instead.
    const tab = window.open(url, '_blank');
    if (!tab) {
      if (owned) URL.revokeObjectURL(url);
      button.textContent = "Can't open a tab here"; button.disabled = true; return;
    }
    try { tab.opener = null; } catch (err) { /* already cut */ }
    if (owned) { const opened = url; setTimeout(() => URL.revokeObjectURL(opened), 60_000); }
  };
  // How far a screenshot can be magnified past its fitted size — enough to read fine print on a
  // dense screen without the picture dissolving into visible pixels.
  const ZOOM_IMG_MAX_SCALE = 4;
  const clampZoomScale = (s: number): number => Math.max(1, Math.min(ZOOM_IMG_MAX_SCALE, s));
  // Build the zoom overlay via DOM APIs (not innerHTML) — the image src is a data: URI but we never
  // reinterpret any value as HTML here.
  // `markup` is the step's action-mark overlay (markHtml) so the zoomed view keeps the tap dot /
  // swipe arrow — it's built from numeric coordinates only, never from user strings, so inserting
  // it as HTML is safe.
  const closeZoom = () => {
    if (!zoomEl) return;
    stopZoomClip();
    zoomEl.remove(); zoomEl = null; zoomMove = null;
    if (zoomReturnFocus && zoomReturnFocus.focus) {
      shotClipQuietFocus = true;
      try { zoomReturnFocus.focus(); } finally { shotClipQuietFocus = false; }
    }
  };
  const openZoom = (src: string, markup?: string, gallery: { src: string; token?: string; label?: string; tool?: string; device?: string; clip?: ShotClipRef }[] = [{ src }], startIndex = 0) => {
    // The zoom plays the stretch itself; the thumbnail it opened from goes back to its still.
    stopShotClip();
    zoomReturnFocus = document.activeElement;
    zoomEl = document.createElement('div'); zoomEl.className = gallery.length > 1 ? 'zoom haslist' : 'zoom';
    zoomEl.setAttribute('role', 'dialog'); zoomEl.setAttribute('aria-modal', 'true'); zoomEl.setAttribute('aria-label', 'Expanded screenshot'); zoomEl.tabIndex = -1;
    const wrap = document.createElement('div'); wrap.className = 'zoomwrap';
    const big = document.createElement('img'); big.src = src; big.alt = 'screenshot';
    // Which device this frame came from. A trail gallery is N devices' takes on ONE step, so
    // without it every entry — big image and rail alike — reads identically.
    const deviceBadge = document.createElement('div'); deviceBadge.className = 'zoomdevice';
    // The image and its tap/swipe marks move as one layer, so a zoomed mark stays on the pixel it
    // marks; the device badge and the controls sit outside it and stay put.
    const layer = document.createElement('div'); layer.className = 'zoomlayer';
    layer.appendChild(big);
    if (markup) layer.insertAdjacentHTML('beforeend', markup);
    wrap.appendChild(layer);
    wrap.appendChild(deviceBadge);
    // Magnify past the fitted size and pan the excess by drag — the fitted image already shows the
    // whole screen, but a dense phone screenshot's fine print still wants a closer look than that
    // gives. `cam` mirrors the trail map's own camera (translate then scale, origin pinned to the
    // image's own top-left, so zooming about the pointer is the same math) — it lives here rather
    // than in run-report-trail-camera because it clamps to a different range and has no world to fit.
    let cam = { x: 0, y: 0, s: 1 };
    const zoomOutBtn = document.createElement('button'); zoomOutBtn.type = 'button'; zoomOutBtn.className = 'zoomctrlbtn'; zoomOutBtn.textContent = '−'; zoomOutBtn.setAttribute('aria-label', 'Zoom out');
    const zoomInBtn = document.createElement('button'); zoomInBtn.type = 'button'; zoomInBtn.className = 'zoomctrlbtn'; zoomInBtn.textContent = '+'; zoomInBtn.setAttribute('aria-label', 'Zoom in');
    const zoomResetBtn = document.createElement('button'); zoomResetBtn.type = 'button'; zoomResetBtn.className = 'zoomctrlbtn zoomresetbtn'; zoomResetBtn.textContent = 'Reset'; zoomResetBtn.setAttribute('aria-label', 'Reset zoom');
    const ctrls = document.createElement('div'); ctrls.className = 'zoomctrls';
    ctrls.appendChild(zoomOutBtn); ctrls.appendChild(zoomInBtn); ctrls.appendChild(zoomResetBtn);
    wrap.appendChild(ctrls);
    const applyCam = () => {
      layer.style.transform = cam.s > 1 ? `translate(${cam.x}px, ${cam.y}px) scale(${cam.s})` : '';
      wrap.classList.toggle('zoomed', cam.s > 1);
      zoomOutBtn.disabled = cam.s <= 1;
      zoomResetBtn.disabled = cam.s <= 1;
      zoomInBtn.disabled = cam.s >= ZOOM_IMG_MAX_SCALE;
    };
    // Zoom about a viewport point, exactly like the trail map's zoomedCamera: the content under
    // (px, py) stays under it, so scrolling toward a detail keeps that detail in place rather than
    // recentering the whole image.
    const zoomAt = (px: number, py: number, factor: number) => {
      const s = clampZoomScale(cam.s * factor);
      const ratio = s / cam.s;
      // Back at the fitted size there is nothing to pan, so the offset goes too — otherwise it
      // would resurface the moment the reader zooms in again.
      cam = s <= 1 ? { x: 0, y: 0, s: 1 } : { x: px - (px - cam.x) * ratio, y: py - (py - cam.y) * ratio, s };
      applyCam();
    };
    wrap.onwheel = (e: WheelEvent) => {
      e.preventDefault();
      const rect = wrap.getBoundingClientRect();
      zoomAt(e.clientX - rect.left, e.clientY - rect.top, Math.exp(-e.deltaY * (e.ctrlKey || e.metaKey ? 0.01 : 0.0025)));
    };
    let pan: { px: number; py: number; x: number; y: number } | null = null;
    wrap.onpointerdown = (e: PointerEvent) => {
      if (cam.s <= 1 || (e.target as HTMLElement).closest('.zoomctrls')) return;
      pan = { px: e.clientX, py: e.clientY, x: cam.x, y: cam.y };
      wrap.classList.add('panning');
      if (wrap.setPointerCapture) wrap.setPointerCapture(e.pointerId);
    };
    wrap.onpointermove = (e: PointerEvent) => {
      if (!pan) return;
      cam = { x: pan.x + (e.clientX - pan.px), y: pan.y + (e.clientY - pan.py), s: cam.s };
      applyCam();
    };
    wrap.onpointerup = wrap.onpointercancel = () => { pan = null; wrap.classList.remove('panning'); };
    // A drag that panned a zoomed image must not also close the overlay — the same click that ends
    // the drag would otherwise bubble to the backdrop's click-to-close. Below 1x there is nothing to
    // pan, so a plain click keeps closing the overlay exactly as it always has.
    wrap.onclick = (e) => { if (cam.s > 1) e.stopPropagation(); };
    zoomOutBtn.onclick = (e) => { e.stopPropagation(); zoomAt(wrap.clientWidth / 2, wrap.clientHeight / 2, 1 / 1.4); };
    zoomInBtn.onclick = (e) => { e.stopPropagation(); zoomAt(wrap.clientWidth / 2, wrap.clientHeight / 2, 1.4); };
    zoomResetBtn.onclick = (e) => { e.stopPropagation(); cam = { x: 0, y: 0, s: 1 }; applyCam(); };
    zoomEl.appendChild(wrap);
    let galleryIndex = Math.max(0, Math.min(gallery.length - 1, startIndex));
    const previous = document.createElement('button'); previous.type = 'button'; previous.className = 'zoomnav prev'; previous.setAttribute('aria-label', 'Previous screenshot'); previous.textContent = '‹';
    const next = document.createElement('button'); next.type = 'button'; next.className = 'zoomnav next'; next.setAttribute('aria-label', 'Next screenshot'); next.textContent = '›';
    // Step-label rail on the right: the current entry reads at full strength, the rest are dimmed
    // context. Clicking a label jumps straight to that screenshot.
    const stepItems = [];
    let stepList = null;
    if (gallery.length > 1) {
      stepList = document.createElement('nav'); stepList.className = 'zoomsteps'; stepList.setAttribute('aria-label', 'Screenshot steps');
      stepList.onclick = (e) => e.stopPropagation();
      gallery.forEach((entry, i) => {
        const item = document.createElement('button'); item.type = 'button'; item.className = 'zoomstep';
        if (entry.token) { const chip = document.createElement('span'); chip.className = 'zoomstepchip'; chip.textContent = entry.token; item.appendChild(chip); }
        if (entry.device) { const device = document.createElement('span'); device.className = 'zoomstepdev'; device.textContent = entry.device; item.appendChild(device); }
        const label = document.createElement('span'); label.className = 'zoomsteplabel'; label.textContent = entry.label || `Screenshot ${i + 1}`; item.appendChild(label);
        if (entry.tool) { const tool = document.createElement('span'); tool.className = 'zoomsteptool'; tool.textContent = entry.tool; item.appendChild(tool); }
        item.setAttribute('aria-label', [entry.device, entry.token, entry.label].filter(Boolean).join(' · ') || `Screenshot ${i + 1}`);
        item.onclick = (e) => { e.stopPropagation(); if (i !== galleryIndex) { galleryIndex = i; show(); } };
        stepItems.push(item); stepList.appendChild(item);
      });
    }
    const show = () => {
      const entry = gallery[galleryIndex];
      big.src = entry.src;
      stopZoomClip();
      if (entry.clip && !prefersReducedMotion()) {
        const ui = buildShotClipBar('zoomclipbar');
        const open = document.createElement('button'); open.type = 'button'; open.className = 'shotclipbtn shotclipopen';
        open.textContent = 'Open frame'; open.title = 'Open the frame on screen in a new tab';
        ui.bar.appendChild(open);
        const player = createShotClipPlayer(entry.clip, ui, {
          surface: 'zoom',
          autoplay: false,
          // Over the still and under its tap/swipe marks, inside the layer that zooms and pans.
          mount: (vid) => layer.insertBefore(vid, big.nextSibling),
          onshown: (shown) => { if (layer.classList) layer.classList.toggle('clipshown', shown); },
          onfail: () => { stopZoomClip(); zoomEl.className = zoomEl.className.replace(' hasclip', ''); },
        });
        if (player) {
          zoomClip = { player, ui, layer };
          open.onclick = () => openShotFrame(player, entry.src, open);
          wrap.appendChild(ui.bar);
        }
      }
      zoomEl.className = `zoom${gallery.length > 1 ? ' haslist' : ''}${zoomClip ? ' hasclip' : ''}`;
      // A new screenshot opens fitted, not wherever the last one was left zoomed and panned to.
      cam = { x: 0, y: 0, s: 1 };
      applyCam();
      deviceBadge.textContent = entry.device || '';
      deviceBadge.hidden = !entry.device;
      previous.disabled = galleryIndex === 0; next.disabled = galleryIndex === gallery.length - 1;
      stepItems.forEach((item, i) => {
        item.className = i === galleryIndex ? 'zoomstep cur' : 'zoomstep';
        item.setAttribute('aria-current', i === galleryIndex ? 'true' : 'false');
      });
      const cur = stepItems[galleryIndex];
      if (cur && stepList) stepList.scrollTop = cur.offsetTop - (stepList.clientHeight - cur.offsetHeight) / 2;
    };
    zoomMove = (delta) => { const target = galleryIndex + delta; if (target < 0 || target >= gallery.length) return; galleryIndex = target; show(); };
    previous.onclick = (e) => { e.stopPropagation(); zoomMove(-1); };
    next.onclick = (e) => { e.stopPropagation(); zoomMove(1); };
    zoomEl.appendChild(previous); zoomEl.appendChild(next); if (stepList) zoomEl.appendChild(stepList);
    zoomEl.onclick = closeZoom;
    // show() after attach: the initial scroll-centering needs real layout offsets, which are all
    // zero while the overlay is still detached.
    document.body.appendChild(zoomEl);
    show();
    zoomEl.focus();
  };

  // ── LLM transcript pushed view (see the state + closeTranscript beside stopTimeline above) ──
  // The full conversation for ONE call pushes on from the right like run-detail navigation. It
  // still lives on document.body OUTSIDE #app, so opening and closing it cannot disturb the
  // timeline's scroll, selection, or render state. Triggers: the per-call timeline rows and the
  // LLM tab's per-request table. Dismissal remains Escape or the close button only.
  const txHeaderHtml = (i) => {
    const r: any = D.llm[i] || {};
    const context = txCallContext(i);
    const step = context.stepAt >= 0 ? context.map.steps[context.stepAt] : null;
    const callAt = step ? step.calls.indexOf(i) : -1;
    const previousStep = context.stepAt > 0 ? context.map.steps[context.stepAt - 1].calls[0] : -1;
    const nextStep = context.stepAt >= 0 && context.stepAt < context.map.steps.length - 1
      ? context.map.steps[context.stepAt + 1].calls[0] : -1;
    const previousCall = step && callAt > 0 ? step.calls[callAt - 1] : -1;
    const nextCall = step && callAt >= 0 && callAt < step.calls.length - 1 ? step.calls[callAt + 1] : -1;
    const meta = [
      // Same `<provider>/<model>` identity the LLM tab shows, so the two surfaces agree.
      llmModelLabel(r) !== '—' ? `<span class="mono">${esc(llmModelLabel(r))}</span>` : '',
      r.inputTokens != null ? `<span>in ${fmtN(r.inputTokens)}${r.cacheReadTokens ? ` (${fmtN(r.cacheReadTokens)} cached)` : ''}</span>` : '',
      r.outputTokens != null ? `<span>out ${fmtN(r.outputTokens)}</span>` : '',
      r.totalCost != null ? `<span>${fmtCost(r.totalCost)}</span>` : '',
      r.durationMs ? `<span>${(r.durationMs / 1000).toFixed(1)}s</span>` : '',
    ].filter(Boolean).join('');
    return `<div class="txpanelhead">
      <div class="detailedge"><button type="button" class="back" data-tx-close aria-label="Back to report" title="Back to report">${BACK_ICON_SVG}</button></div>
      <div class="txpaneltitle">
        <div class="txpanelidentity"><span class="txsteptoken">${esc(context.stepToken)}</span><span class="h" id="txpanel-title">${r.kind === 'decision' ? 'Decision transcript' : 'LLM transcript'}</span><span class="txcallposition">Call ${callAt >= 0 ? callAt + 1 : i + 1} of ${step ? step.calls.length : D.llm.length}</span></div>
        <div class="txpanelmeta">${meta}</div>
      </div>
      <nav class="txnav" aria-label="Transcript navigation">
        <div class="txnavgroup"><span class="txnavlabel">Step</span><button type="button" class="btn txnavbutton" data-tx-nav="${previousStep}" data-tx-nav-kind="step" data-tx-nav-direction="previous" ${previousStep < 0 ? 'disabled' : ''} aria-label="Previous step with an LLM call">${CHEVRON_LEFT_SVG}</button><button type="button" class="btn txnavbutton" data-tx-nav="${nextStep}" data-tx-nav-kind="step" data-tx-nav-direction="next" ${nextStep < 0 ? 'disabled' : ''} aria-label="Next step with an LLM call">${CHEVRON_RIGHT_SVG}</button></div>
        <div class="txnavgroup"><span class="txnavlabel">Call</span><button type="button" class="btn txnavbutton" data-tx-nav="${previousCall}" data-tx-nav-kind="call" data-tx-nav-direction="previous" ${previousCall < 0 ? 'disabled' : ''} aria-label="Previous LLM call in this step">${CHEVRON_LEFT_SVG}</button><button type="button" class="btn txnavbutton" data-tx-nav="${nextCall}" data-tx-nav-kind="call" data-tx-nav-direction="next" ${nextCall < 0 ? 'disabled' : ''} aria-label="Next LLM call in this step">${CHEVRON_RIGHT_SVG}</button></div>
      </nav>
    </div>`;
  };
  // Re-render the open panel in place (used by navigation and the post-inflate refresh). The
  // overlay node itself is stable, so the report beneath keeps its exact scroll position.
  const renderTranscriptPanel = () => {
    if (!txPanelEl) return;
    txPanelEl.innerHTML = txHeaderHtml(txCallIndex);
    txBodyEl = document.createElement('div');
    txBodyEl.className = 'txbodylayout';
    txBodyEl.innerHTML = txWorkspaceHtml(txCallIndex);
    txPanelEl.appendChild(txBodyEl);
    wireTranscriptScreen();
    if (txEl) txEl.setAttribute('aria-label', `LLM transcript, call ${txCallIndex + 1} of ${D.llm.length}`);
  };
  // Park the transcript's recording on the call's instant. The element was rendered with the clip
  // as its source; this only seeks it (seekClipTo waits for the metadata when the element hasn't
  // parsed the container yet).
  const wireTranscriptScreen = () => {
    if (!txBodyEl) return;
    const vid = txBodyEl.querySelector('.txscreenvideo') as HTMLVideoElement | null;
    if (!vid) return;
    const context = txCallContext(txCallIndex);
    if (context.clipAt == null) return;
    seekClipTo(vid, context.clipAt);
  };
  const transcriptFocusDescriptor = () => {
    const active: any = document.activeElement;
    if (!active) return null;
    if (active.matches && active.matches('[data-tx-close]')) return { close: true };
    const kind = active.dataset && active.dataset.txNavKind;
    const direction = active.dataset && active.dataset.txNavDirection;
    if (kind && direction) return { kind, direction };
    // The conversation contains disclosure summaries and other controls that do not have a
    // semantic navigation key. Preserve their ordinal position through a live DOM refresh so
    // keyboard focus never falls back to the now-detached node.
    const focusables = transcriptFocusableControls();
    const focusIndex = focusables.indexOf(active);
    return focusIndex >= 0 ? { focusIndex } : null;
  };
  const transcriptFocusableControls = () => {
    const selector = 'button, [href], summary, [tabindex]:not([tabindex="-1"])';
    const controls: any[] = [];
    [txPanelEl, txBodyEl].forEach((container: any) => {
      if (!container || typeof container.querySelectorAll !== 'function') return;
      Array.from(container.querySelectorAll(selector)).forEach((control: any) => {
        if (!controls.includes(control) && !control.disabled) controls.push(control);
      });
    });
    return controls;
  };
  const restoreTranscriptControlFocus = (descriptor) => {
    if (!descriptor || !txPanelEl || !txPanelEl.querySelector) return;
    let nextFocus: any = descriptor.focusIndex != null
      ? transcriptFocusableControls()[descriptor.focusIndex]
      : descriptor.close
        ? txPanelEl.querySelector('[data-tx-close]')
        : txPanelEl.querySelector(`[data-tx-nav-kind="${descriptor.kind}"][data-tx-nav-direction="${descriptor.direction}"]`);
    // A live update can finish the run or move the selected call to a boundary. Keep focus in the
    // same control group when the equivalent button is no longer available.
    if (nextFocus && nextFocus.disabled && descriptor.kind && descriptor.direction) {
      const opposite = descriptor.direction === 'next' ? 'previous' : 'next';
      nextFocus = txPanelEl.querySelector(`[data-tx-nav-kind="${descriptor.kind}"][data-tx-nav-direction="${opposite}"]`);
    }
    if (nextFocus && !nextFocus.disabled && nextFocus.focus) nextFocus.focus();
  };
  const transcriptScrollState = () => ({
    body: txBodyEl ? txBodyEl.scrollTop || 0 : 0,
    context: txBodyEl && txBodyEl.querySelector ? txBodyEl.querySelector('.txcontext')?.scrollTop || 0 : 0,
    conversation: txBodyEl && txBodyEl.querySelector ? txBodyEl.querySelector('.txconversation')?.scrollTop || 0 : 0,
  });
  const restoreTranscriptScrollState = (scroll) => {
    if (!scroll || !txBodyEl) return;
    txBodyEl.scrollTop = scroll.body;
    const context: any = txBodyEl.querySelector && txBodyEl.querySelector('.txcontext');
    const conversation: any = txBodyEl.querySelector && txBodyEl.querySelector('.txconversation');
    if (context) context.scrollTop = scroll.context;
    if (conversation) conversation.scrollTop = scroll.conversation;
  };
  const refreshTranscriptPanel = (includeHeader = false, preserveReaderState = false) => {
    if (!txEl) return;
    const focus = includeHeader || preserveReaderState ? transcriptFocusDescriptor() : null;
    const scroll = preserveReaderState ? transcriptScrollState() : null;
    if (includeHeader) {
      renderTranscriptPanel();
    } else if (txBodyEl) {
      txBodyEl.innerHTML = txWorkspaceHtml(txCallIndex);
      wireTranscriptScreen();
    }
    restoreTranscriptScrollState(scroll);
    restoreTranscriptControlFocus(focus);
  };
  const navigateTranscript = (callIndex, focusKind = null, focusDirection = null) => {
    if (!txEl || callIndex < 0 || callIndex >= D.llm.length || callIndex === txCallIndex) return;
    txCallIndex = callIndex;
    st.llmSel = callIndex;
    const context = txCallContext(callIndex);
    // Stepping through the transcript moves the timeline selection with it, so the phase and step
    // holding the destination have to open — closing the dialog returns the reader to that row.
    if (context.row) { st.step = context.row.i; st.kid = null; revealTimelineStep(st.step); }
    txReturnSelector = st.tab === 'llm' ? `[data-llm="${callIndex}"]` : `[data-tx="${callIndex}"]`;
    writeRoute(true);
    render(true);
    renderTranscriptPanel();
    // Re-rendering replaces the activated navigation button. Put focus on its matching live
    // control so keyboard readers can advance repeatedly and always retain a visible focus cue.
    const focusSelector = focusKind && focusDirection
      ? `[data-tx-nav-kind="${focusKind}"][data-tx-nav-direction="${focusDirection}"]`
      : null;
    let nextFocus: any = focusSelector && txPanelEl && txPanelEl.querySelector ? txPanelEl.querySelector(focusSelector) : null;
    // At a step/call boundary the activated direction becomes disabled after navigation. Keep
    // focus inside the same control group by falling back to its enabled opposite direction.
    if (nextFocus && nextFocus.disabled && focusKind && focusDirection && txPanelEl && txPanelEl.querySelector) {
      const opposite = focusDirection === 'next' ? 'previous' : 'next';
      nextFocus = txPanelEl.querySelector(`[data-tx-nav-kind="${focusKind}"][data-tx-nav-direction="${opposite}"]`);
    }
    if (nextFocus && !nextFocus.disabled && nextFocus.focus) nextFocus.focus();
  };
  const openTranscript = (i, opener, pushHistory = true, historyBacked = false) => {
    closeTranscript();
    txHistoryClosing = false;
    txReturnFocus = opener || document.activeElement;
    // Selector for the trigger, re-resolved at close time so focus still returns after a render()
    // has replaced the captured node (the gz-transcript inflation path does exactly that).
    const openerTx = opener && opener.dataset ? opener.dataset.tx : null;
    const openerLlm = opener && opener.dataset ? opener.dataset.llm : null;
    txReturnSelector = openerTx != null ? `[data-tx="${openerTx}"]` : openerLlm != null ? `[data-llm="${openerLlm}"]` : null;
    txCallIndex = i;
    const session = D;
    txEl = document.createElement('div');
    txEl.className = 'txoverlay';
    txEl.setAttribute('role', 'dialog'); txEl.setAttribute('aria-modal', 'true');
    txEl.setAttribute('aria-label', `LLM transcript, call ${i + 1} of ${D.llm.length}`);
    txEl.tabIndex = -1;
    const panel = document.createElement('div');
    panel.className = 'txpanel';
    txPanelEl = panel;
    renderTranscriptPanel();
    // Close clicks by delegation (the header close button lives inside panel.innerHTML).
    panel.onclick = (e) => {
      const target = e && (e.target as any);
      if (target && target.closest && target.closest('[data-tx-close]')) closeTranscript(true, true);
      else if (target && target.closest) {
        const nav = target.closest('[data-tx-nav]');
        if (nav && !nav.disabled) navigateTranscript(+nav.dataset.txNav, nav.dataset.txNavKind, nav.dataset.txNavDirection);
      }
      if (e && e.stopPropagation) e.stopPropagation();
    };
    txEl.appendChild(panel);
    // Keyboard contract: Escape closes (and never reaches the document-level handlers under the
    // modal); Tab is trapped inside the dialog, wrapping at both ends.
    txEl.onkeydown = (e) => {
      if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); closeTranscript(true, true); return; }
      trapModalTab(txEl, e);
    };
    document.body.appendChild(txEl);
    txEl.focus();
    // The pushed transcript IS the route's `llm` param (see routeParams) — record it so the
    // address stays a shareable deep link whether it opened from the timeline or the LLM table.
    txHistoryPushed = pushHistory ? writeRoute(false) : historyBacked;
    // A gz transcript may still be inflating: the panel shows the Decompressing note now and
    // swaps in the messages when the shared inflater resolves (same session + still open).
    ensureTranscriptsInflated(D).then(() => { if (txEl && D === session) refreshTranscriptPanel(); });
  };
  // ── UI Inspector ──────────────────────────────────────────────────────────────────────────────
  // Per-step view-hierarchy inspector (tree + node details + bounds overlay on the screenshot +
  // raw JSON), opened from the selected step's device-side "Inspect UI" control. It pushes on as a
  // full-page destination but remains mounted on document.body, so full app re-renders can replace
  // #app underneath it without touching it. The markup builders are pure
  // (run-report-inspector.ts); this block owns only the pushed-view lifecycle, state, and wiring.
  // Memoized model of the hierarchy being inspected — the painters and the screenshot hit-testing
  // all read it, and rebuilding a few-hundred-node model per hover/click is avoidable.
  let inspModelCache = { hier: null, model: null };
  const inspectedModel = () => {
    const hier = stepHierarchy(inspState.step);
    if (hier == null) return null;
    if (inspModelCache.hier !== hier) inspModelCache = { hier, model: inspectorModel(hier) };
    return inspModelCache.model;
  };
  const closeInspector = (syncRoute = false, animateReturn = false) => {
    if (!inspectorEl) return;
    // Match transcript dismissal: pop only when this open created a browser-history entry. A
    // directly loaded `?inspect=N` route closes locally because there is no report entry behind it.
    if (syncRoute && inspectorHistoryClosing) return;
    if (syncRoute && inspectorHistoryPushed && typeof history !== 'undefined' && typeof history.back === 'function') {
      inspectorHistoryClosing = true;
      history.back();
      return;
    }
    inspectorEl.remove(); inspectorEl = null;
    inspectorHistoryPushed = false;
    inspectorHistoryClosing = false;
    if (animateReturn) animateReportReturn();
    // Re-resolve the "Inspect UI" trigger by selector first (same reason closeTranscript does): a gz
    // report's hierarchy inflation completes with a full render() that replaces #app, detaching the
    // node captured on open — focusing that node would drop the reader on <body>.
    const back = inspectorReturnFocus; inspectorReturnFocus = null;
    const live = root.querySelector(`[data-inspect="${inspState.step}"]`);
    const target = live || back;
    if (target && target.focus) target.focus();
    if (syncRoute) writeRoute(true);
  };
  // FULL rebuild of the overlay markup. Reserved for changes that alter its structure (open, the
  // raw-JSON toggle, a decompress landing) — NEVER for hover or selection: see
  // syncInspectorHighlight for why those must be in-place.
  // The capture's shape drives the panel geometry (see the .insp-* rules): the screenshot pane is
  // the priority claimant on space — a landscape capture (web/tablet) widens the whole panel and
  // gives the image the free column while the data column caps; a very tall scroll capture renders
  // at pane width and scrolls vertically instead of being scaled to a sliver. Portrait phone
  // captures keep the classic split. Thresholds: landscape is wider than tall; "tall" is h > 3w
  // (a 936×3694 web scroll capture, not a 1080×2400 phone). Classified from the tree's extent at
  // paint time and re-classified from the measured image (applyInspectorImageDims) once it decodes.
  const inspectorShape = (dims) => (!dims ? 'portrait' : (dims.w > dims.h ? 'landscape' : (dims.h > 3 * dims.w ? 'tall' : 'portrait')));
  const inspectorImgEl = () => {
    const wrap = inspectorEl && inspectorEl.querySelector ? inspectorEl.querySelector('[data-insphit]') : null;
    return wrap && wrap.querySelector ? wrap.querySelector('img') : null;
  };
  // Effective overlay coordinate space. The tree's OWN extent cannot be trusted on web: a
  // trailblazeNodeTree carries PAGE-relative bounds (nodes run to the full scroll height, the
  // "document" root has no bounds at all) and off-viewport nodes (hidden carousel slides past the
  // right edge), while the logged screenshot is a viewport capture — an extent derived from the
  // nodes (max x2/y2, ~1999×10700 on a 1280×800 viewport) skewed every rect and hit-tested most of
  // the screenshot onto the wrong nodes. Two better anchors, in order:
  //  - the log's viewport (deviceWidth×deviceHeight, lifted onto the trace row) — the capture's
  //    real coordinate space;
  //  - the image's own aspect ratio, refining the height once it decodes (h = w × naturalH/naturalW)
  //    so a capture taller than the viewport (a full-page export) still lines up.
  // On captures whose tree already matches the image (Android, iOS) all three agree.
  const stepViewport = () => {
    const row = D.trace.find((t) => t.i === inspState.step);
    const vp = row && row.viewport;
    return vp && vp.w > 0 && vp.h > 0 ? vp : null;
  };
  let inspEffDims = null;
  // Best dims available right now: measured (image-refined) > viewport > tree-derived.
  const inspectorAnchorDims = () => {
    if (inspEffDims) return inspEffDims;
    const vp = stepViewport();
    if (vp) return { w: vp.w, h: vp.h };
    const model = inspectedModel();
    return model ? model.dims : null;
  };
  const applyInspectorImageDims = () => {
    if (!inspectorEl) return;
    const model = inspectedModel();
    const img = inspectorImgEl();
    if (!model || !model.dims || !img || !(img.naturalWidth > 0) || !(img.naturalHeight > 0)) return;
    const vp = stepViewport();
    const anchorW = vp ? vp.w : model.dims.w;
    const eff = { w: anchorW, h: (anchorW * img.naturalHeight) / img.naturalWidth };
    if (inspEffDims && Math.abs(inspEffDims.h - eff.h) < 0.5 && Math.abs(inspEffDims.w - eff.w) < 0.5) return;
    inspEffDims = eff;
    // Restyle each rect IN PLACE — a repaint here would reset tree scroll and focus (see
    // syncInspectorHighlight).
    const pctOf = (v, span) => `${((v / span) * 100).toFixed(3)}%`;
    inspectorEl.querySelectorAll('[data-insprect]').forEach((el) => {
      const n = model.nodes[+el.dataset.insprect];
      if (!n || !n.bounds || !el.style) return;
      el.style.left = pctOf(n.bounds.x1, eff.w);
      el.style.width = pctOf(n.bounds.x2 - n.bounds.x1, eff.w);
      el.style.top = pctOf(n.bounds.y1, eff.h);
      el.style.height = pctOf(n.bounds.y2 - n.bounds.y1, eff.h);
    });
    // Re-classify the panel shape from what the reader actually sees (the image), in place.
    const panel = inspectorEl.querySelector('.insppanel');
    if (panel && panel.classList) {
      ['portrait', 'landscape', 'tall'].forEach((s) => panel.classList.remove(`insp-${s}`));
      panel.classList.add(`insp-${inspectorShape({ w: img.naturalWidth, h: img.naturalHeight })}`);
    }
    syncInspectorHighlight();
  };
  const paintInspector = () => {
    if (!inspectorEl) return;
    inspState.hovered = null; // a rebuilt overlay has no pointer over it yet
    inspEffDims = null; // re-measured against the freshly-painted image below
    const row = D.trace.find((t) => t.i === inspState.step);
    const hier = stepHierarchy(inspState.step);
    const model = inspectedModel();
    const shotFile = captureShotFile(row);
    const shot = captureSrcIn(st.session, shotFile);
    // A recording's still still being taken paints in when it lands, or its placeholder clears when
    // it fails, if this step is still open. A failure is cached, so the repaint asks nothing again.
    if (!shot && captureShownIn(st.session, shotFile)) {
      const step = inspState.step;
      void captureSrcFor(st.session, shotFile).then(() => { if (inspectorEl && inspState.step === step) paintInspector(); });
    }
    const anchorDims = inspectorAnchorDims();
    const shape = inspectorShape(anchorDims);
    let body;
    if (model) {
      const dataPane = inspState.raw
        ? `<pre class="mono inspraw">${esc(safeJson(hier))}</pre>`
        : `<div class="inspdetails">${inspectorDetailsHtml(model, inspState.selected)}</div><div class="inspselectors" data-inspselectors></div><div class="insptree">${inspectorTreeHtml(model, inspState.selected)}</div>`;
      body = `<div class="inspbody">
        <div class="insppane inspshotpane">${shot
          ? `<div class="inspshotwrap" data-insphit><img alt="Screenshot at ${esc((row && row.label) || 'this step')}" /><div class="insprects" aria-hidden="true">${inspectorRectsHtml(model, inspState.selected, anchorDims)}</div><div class="inspselvizlayer" data-inspselvizlayer aria-hidden="true"></div><span class="insphovlabel mono" data-insphovlabel aria-hidden="true"></span></div>`
          : `<div class="inspnote">No screenshot captured for this step.</div>`}</div>
        <div class="insppane inspdatapane">${dataPane}</div>
      </div>`;
    } else if (D.hierarchiesGz && !hierarchiesInflater.cache.has(D)) {
      body = `<div class="inspbody"><div class="inspnote">Decompressing UI hierarchy…</div></div>`;
    } else if (D.hierarchiesGz && hier == null) {
      body = `<div class="inspbody"><div class="inspnote">Could not decompress the UI hierarchy (requires DecompressionStream support).</div></div>`;
    } else {
      body = `<div class="inspbody"><div class="inspnote">No view hierarchy was captured for this step.</div></div>`;
    }
    const rawAction = inspState.raw
      ? `${INSPECTOR_TREE_ICON_SVG}<span>Show tree</span>`
      : `${INSPECTOR_CODE_ICON_SVG}<span>Raw JSON</span>`;
    inspectorEl.innerHTML = `<div class="insppanel insp-${shape}">
      <div class="insphead">
        <div class="detailedge"><button class="back" type="button" data-inspclose aria-label="Back to report" title="Back to report">${BACK_ICON_SVG}</button></div>
        <span class="insptitle" id="insp-title">UI Inspector</span>
        <span class="inspcontext">${esc((row && row.label) || `Step ${inspState.step}`)}</span>
        <span class="inspactions">${model ? `<button class="btn inspaction" type="button" data-inspraw>${rawAction}</button><button class="btn inspaction" type="button" data-inspcopy>${INSPECTOR_COPY_ICON_SVG}<span data-inspcopy-label>Copy JSON</span></button>` : ''}</span>
      </div>
      ${body}
    </div>`;
    // Anchor the overlay's coordinate space to the image once it has decoded (data-URI images are
    // usually ready immediately; a late decode corrects in place).
    const img = inspectorImgEl();
    if (img) {
      if (shot) img.src = shot;
      if (img.complete && img.naturalWidth > 0) applyInspectorImageDims();
      else img.onload = applyInspectorImageDims;
    }
    // A full rebuild replaced the suggestions container; re-render it for the retained selection
    // (no-op — the container stays empty and hidden — when nothing is committed).
    updateInspectorSuggestions();
  };
  const safeJson = (value) => { try { return JSON.stringify(value, null, 2); } catch (e) { return String(value); } };
  // ── Selector suggestions (hover-follow, committed fallback) ──────────────────────────────────
  // Ranked nodeSelector suggestions computed by the embedded Kotlin/JS selector engine — the
  // daemon's own generator/resolver, so a suggestion is exactly what the recorder would write.
  // The SUBJECT follows the same rule as the properties card: the hovered node when a hover
  // preview is active, the committed selection otherwise (hover-out restores the committed
  // cards). Hover-driven computes are debounced and stale-discarded so a rapid sweep never
  // queues; analyses are cached per (step, node) so re-visits render instantly; and the engine
  // is preloaded when the inspector opens (async — the modal paints first) so hover suggestions
  // aren't dead during the one-time bundle eval. Graceful absence is the contract: no engine
  // chunk (older report / bundle unavailable at generation time), a malformed chunk, or a legacy
  // ViewHierarchyTreeNode capture all leave the container empty — the inspector reads exactly as
  // it did before suggestions.
  let selectorEngineLoad = null;
  // True once the engine load settled (found or definitively absent): before that, a compute
  // shows the "Computing…" note; after it, warm computes (~tens of ms) render without a flash.
  let selectorEngineReady = false;
  const ensureSelectorEngine = () => {
    if (selectorEngineLoad) return selectorEngineLoad;
    const chunk = readJsonScript('tb-selector-engine');
    const load = loadSelectorEngineFromChunk(chunk).then((engine) => { selectorEngineReady = true; return engine; });
    // Don't memoize a miss while the document tail (where the engine chunk rides) may still be
    // streaming in — the next use retries; a hit or a settled document caches for good.
    if (chunk || loadSelectorEngine() != null || String(document.readyState || 'complete') === 'complete') selectorEngineLoad = load;
    return load;
  };
  // The engine is worth a "Computing…" placeholder only when a source exists at all: an inert
  // chunk in the document, or an engine global already installed (the Trail Runner web app).
  const selectorEngineAvailable = () => loadSelectorEngine() != null || Boolean(document.getElementById('tb-selector-engine'));
  // Render-state behind the suggestions section: YAML payloads for the copy buttons and mismatch
  // payloads for the visualization (both indexed by data-inspselcopy / data-inspselviz), the
  // subject key the rendered cards describe, and the analysis cache (per step:node — analyses
  // are position-independent, so hover re-visits and commit-after-hover render from cache).
  let inspSelYamls = [];
  let inspSelViz = [];
  let inspSelSubjectKey = null;
  let inspSelTimer = null;
  let inspSelToken = 0;
  let inspSelVizPinned = null;
  const inspSelCache = new Map();
  const SUGGESTION_HOVER_DEBOUNCE_MS = 120;
  const mismatchVizLayer = () => (inspectorEl && inspectorEl.querySelector ? inspectorEl.querySelector('[data-inspselvizlayer]') : null);
  const clearMismatchViz = () => {
    inspSelVizPinned = null;
    const layer = mismatchVizLayer();
    if (layer) layer.innerHTML = '';
  };
  // Paint one engaged mismatch onto the screenshot: the intended element's bounds, the actual
  // receiver's bounds, and the tap point — its own layer, so it never fights the hover/selection
  // rects painted by syncInspectorHighlight.
  const paintMismatchViz = (idx) => {
    const layer = mismatchVizLayer();
    const model = inspectedModel();
    const viz = inspSelViz[idx];
    if (!layer || !model || !viz) return;
    const hier = stepHierarchy(inspState.step);
    const subject = inspSelSubjectKey != null ? model.nodes[inspSelSubjectKey] : null;
    const hitKey = viz.hitNodeId != null ? inspectorKeyForNodeId(hier, viz.hitNodeId) : null;
    const hitNode = hitKey != null ? model.nodes[hitKey] : null;
    layer.innerHTML = mismatchVizHtml({
      target: subject ? subject.bounds : null,
      hit: hitNode ? hitNode.bounds : null,
      tap: { x: viz.tapX, y: viz.tapY },
      dims: inspectorAnchorDims(),
    });
  };
  const clearInspectorSuggestions = (box) => {
    inspSelYamls = []; inspSelViz = []; inspSelSubjectKey = null;
    if (inspSelTimer != null) { clearTimeout(inspSelTimer); inspSelTimer = null; }
    if (box) box.innerHTML = '';
    clearMismatchViz();
  };
  // Render one node's cached/computed analysis into the section. The preview flag (and the
  // header's subject label) make it unambiguous WHICH element the cards describe now that the
  // subject follows hover.
  const renderInspectorSuggestions = (box, key, analysis) => {
    const model = inspectedModel();
    const hier = stepHierarchy(inspState.step);
    const built = selectorSuggestionsHtml(analysis, {
      subjectLabel: model && model.nodes[key] ? model.nodes[key].label : null,
      preview: inspState.hovered != null && key === inspState.hovered && key !== inspState.selected,
      hitLabelFor: (nodeId) => {
        const hitKey = inspectorKeyForNodeId(hier, nodeId);
        return hitKey != null && model && model.nodes[hitKey] ? model.nodes[hitKey].label : null;
      },
    });
    inspSelYamls = built.yamls;
    inspSelViz = built.viz;
    inspSelSubjectKey = key;
    box.innerHTML = built.html;
    clearMismatchViz(); // fresh cards — any engaged paint belongs to the old ones
  };
  const updateInspectorSuggestions = () => {
    const token = ++inspSelToken; // any newer call supersedes an in-flight compute
    if (inspSelTimer != null) { clearTimeout(inspSelTimer); inspSelTimer = null; }
    if (!inspectorEl) return;
    const box = inspectorEl.querySelector('[data-inspselectors]');
    if (!box) { clearInspectorSuggestions(null); return; } // raw JSON view / no model
    const hier = stepHierarchy(inspState.step);
    const subject = inspState.hovered != null ? inspState.hovered : inspState.selected;
    if (subject == null || hier == null || !isSelectorAnalyzableTree(hier)) { clearInspectorSuggestions(box); return; }
    if (!selectorEngineAvailable()) {
      // The engine chunk rides LAST, after the session chunks that carry the hierarchies — so an
      // inspector opened while the document tail is still streaming is usable before the chunk
      // exists. Without this retry that window renders a permanently empty section (and nothing
      // re-arms: re-selecting the same node short-circuits on the cache stamp), indistinguishable
      // from the genuine no-engine path. whenDocumentComplete keeps ONE pending slot, latest wins,
      // and only defers while the document is still loading — so a sweep can't queue retries and a
      // settled document with no chunk stays the plain absence path.
      clearInspectorSuggestions(box);
      if (String(document.readyState || 'complete') !== 'complete') whenDocumentComplete(() => { if (inspectorEl) updateInspectorSuggestions(); });
      return;
    }
    const nodeId = nodeIdForInspectorKey(hier, subject);
    if (nodeId == null) { clearInspectorSuggestions(box); return; }
    const step = inspState.step;
    const stamp = `${step}:${subject}`;
    if (inspSelCache.has(stamp)) { renderInspectorSuggestions(box, subject, inspSelCache.get(stamp)); return; }
    const session = D;
    const run = () => {
      inspSelTimer = null;
      // The note only covers the one-time engine load; once warm, computes render in ~a frame.
      if (!selectorEngineReady) box.innerHTML = '<div class="inspselnote">Computing selector suggestions…</div>';
      ensureSelectorEngine().then((engine) => {
        // Only the newest subject paints — a rapid hover sweep discards every superseded result.
        if (token !== inspSelToken) return;
        if (!inspectorEl || inspState.session !== session || inspState.step !== step) return;
        const live = inspectorEl.querySelector('[data-inspselectors]');
        if (!live) return;
        if (!engine) { clearInspectorSuggestions(live); return; }
        let analysis = null;
        try { analysis = engine.computeSelectorAnalysis(hier, nodeId); } catch (e) { analysis = null; }
        inspSelCache.set(stamp, analysis);
        renderInspectorSuggestions(live, subject, analysis);
      });
    };
    // Hover-driven subjects debounce so a sweep across the screenshot computes only where the
    // pointer dwells; commit (and hover-out restore) runs immediately.
    const hoverDriven = inspState.hovered != null && subject === inspState.hovered && subject !== inspState.selected;
    if (hoverDriven) inspSelTimer = setTimeout(run, SUGGESTION_HOVER_DEBOUNCE_MS);
    else run();
  };
  // Selection and hover paint IN PLACE: toggle the two classes on the tree rows and the bounds
  // rects, and re-render only the small details card. Rebuilding the overlay for these would reset
  // the tree's scrollTop and drop keyboard focus to <body> on every click — and with hover driven
  // by mousemove it would rebuild the whole DOM on every pointer move.
  const syncInspectorHighlight = () => {
    if (!inspectorEl) return;
    const model = inspectedModel();
    if (!model) return;
    const { selected, hovered } = inspState;
    const mark = (el, key) => {
      el.classList.toggle('sel', key === selected);
      el.classList.toggle('hov', key === hovered);
    };
    inspectorEl.querySelectorAll('[data-inspnode]').forEach((el) => mark(el, +el.dataset.inspnode));
    inspectorEl.querySelectorAll('[data-insprect]').forEach((el) => mark(el, +el.dataset.insprect));
    const details = inspectorEl.querySelector('.inspdetails');
    if (details) details.innerHTML = inspectorDetailsHtml(model, selected, hovered);
    // The floating label rides the hovered node's own rect (not the cursor), so a tree-row hover
    // and a screenshot hover point at the same place.
    const label = inspectorEl.querySelector('[data-insphovlabel]');
    const node = hovered != null ? model.nodes[hovered] : null;
    const labelDims = inspectorAnchorDims();
    if (label) {
      label.textContent = node ? node.label : '';
      label.classList.toggle('on', !!(node && node.bounds && labelDims));
      if (node && node.bounds && labelDims) {
        label.style.left = `${Math.max(0, Math.min(100, (node.bounds.x1 / labelDims.w) * 100)).toFixed(3)}%`;
        label.style.top = `${Math.max(0, Math.min(100, (node.bounds.y1 / labelDims.h) * 100)).toFixed(3)}%`;
      }
    }
  };
  // Bring the COMMITTED selection into view in the tree: expand any collapsed ancestor branch
  // (a screenshot-originated selection can land deep inside one), then center the row — unless it
  // is already fully visible, so selecting a row you're looking at never moves the tree (the same
  // no-jump guarantee the in-place paint gives). Reveal is a commit affordance only; hover never
  // calls it — a preview must not scroll or expand anything.
  const revealSelectedNode = (key) => {
    if (!inspectorEl || key == null) return;
    const rows = inspectorEl.querySelectorAll('[data-inspnode]');
    let row = null;
    rows.forEach((el) => { if (+el.dataset.inspnode === key) row = el; });
    if (!row) return;
    let expanded = false;
    // The row's own <summary> stays visible when its branch is collapsed; only collapsed ANCESTOR
    // branches hide it — open every one on the chain.
    for (let d = row.closest && row.closest('details'); d; d = d.parentElement && d.parentElement.closest ? d.parentElement.closest('details') : null) {
      if (!d.open) { d.open = true; expanded = true; }
    }
    const tree = inspectorEl.querySelector('.insptree');
    const canMeasure = tree && row.getBoundingClientRect && tree.getBoundingClientRect;
    if (!expanded && canMeasure) {
      const a = row.getBoundingClientRect();
      const b = tree.getBoundingClientRect();
      if (a.top >= b.top && a.bottom <= b.bottom) return; // already fully visible — don't move the tree
    }
    if (row.scrollIntoView) row.scrollIntoView({ block: 'center' });
  };
  // Committing a selection is what computes suggestions (hover only previews the properties card).
  const selectInspectorNode = (key) => { inspState.selected = key; syncInspectorHighlight(); revealSelectedNode(key); updateInspectorSuggestions(); };
  const hoverInspectorNode = (key) => {
    if (inspState.hovered === key) return;
    inspState.hovered = key;
    syncInspectorHighlight();
    // Suggestions follow the hover subject (debounced; hover-out restores the committed node's).
    updateInspectorSuggestions();
  };
  // Hover is a pointer affordance: a coarse pointer (touch) has no hover state, and a tap would
  // otherwise leave a stuck preview behind.
  const hoverCapablePointer = (e) => {
    const kind = e && e.pointerType;
    if (kind === 'mouse' || kind === 'pen') return true;
    if (kind && kind !== 'mouse' && kind !== 'pen') return false;
    if (typeof matchMedia !== 'function') return true;
    try { return matchMedia('(any-hover: hover)').matches || matchMedia('(hover: hover)').matches; } catch (err) { return true; }
  };
  // Map a pointer position inside the screenshot to the smallest node containing it. Coordinates
  // are IMAGE-relative (the rect is re-read per hit), so the mapping stays correct while the shot
  // pane scrolls a tall capture; the device space is the image-anchored one (inspEffDims), so a
  // page-relative web tree doesn't skew the vertical mapping.
  const inspectorHitAt = (hit, clientX, clientY) => {
    const model = inspectedModel();
    const img = hit && hit.querySelector ? hit.querySelector('img') : null;
    if (!model || !model.dims || !img || !img.getBoundingClientRect) return null;
    const r = img.getBoundingClientRect();
    if (!(r.width > 0) || !(r.height > 0)) return null;
    if (!inspEffDims) applyInspectorImageDims(); // late decode — measure on first use
    const dims = inspectorAnchorDims();
    if (!dims) return null;
    return hitTestNode(model, ((clientX - r.left) / r.width) * dims.w, ((clientY - r.top) / r.height) * dims.h);
  };
  // The SCREENSHOT is the only hover source. Pointing at the tree deliberately previews nothing:
  // the tree's one interaction is commit-on-activate (click / Enter / Space) plus expand/collapse,
  // so a preview there would be a second, competing meaning for pointing at a row. Hovering the
  // screenshot does light the matching tree row — that direction locates the node in the hierarchy.
  // Hit-testing runs against a few hundred rects, so it's throttled to one frame.
  let inspHoverScheduled = false;
  let inspHoverPending = null;
  const onInspectorPointerMove = (e) => {
    if (!inspectorEl || !hoverCapablePointer(e)) return;
    const target = e && e.target;
    const closest = (sel) => (target && target.closest ? target.closest(sel) : null);
    const hit = closest('[data-insphit]');
    // Pointer anywhere but the screenshot (the tree included) ends the preview.
    if (!hit || e.clientX == null) { hoverInspectorNode(null); return; }
    inspHoverPending = { hit, x: e.clientX, y: e.clientY };
    if (inspHoverScheduled) return;
    inspHoverScheduled = true;
    const run = () => {
      inspHoverScheduled = false;
      const p = inspHoverPending;
      inspHoverPending = null;
      if (p && inspectorEl) hoverInspectorNode(inspectorHitAt(p.hit, p.x, p.y));
    };
    if (typeof requestAnimationFrame === 'function') requestAnimationFrame(run); else setTimeout(run, 16);
  };
  // One delegated handler for everything inside the overlay — a full paint replaces the markup
  // wholesale, so per-element wiring would have to be redone each time.
  const onInspectorClick = (e) => {
    const target = e && e.target;
    const closest = (sel) => (target && target.closest ? target.closest(sel) : null);
    if (closest('[data-inspclose]')) { closeInspector(true, true); return; }
    if (closest('[data-inspraw]')) { inspState.raw = !inspState.raw; paintInspector(); return; }
    if (closest('[data-inspcopy]')) {
      const btn = closest('[data-inspcopy]');
      const label = btn.querySelector('[data-inspcopy-label]');
      try {
        Promise.resolve(navigator.clipboard.writeText(safeJson(stepHierarchy(inspState.step))))
          .then(() => {
            if (!label) return;
            label.textContent = 'Copied';
            setTimeout(() => { if (label.isConnected) label.textContent = 'Copy JSON'; }, 1200);
          }, () => {});
      } catch (err) { /* clipboard unavailable */ }
      return;
    }
    // Copy one suggestion's trail-file nodeSelector YAML (held in inspSelYamls by the render).
    const selCopyBtn = closest('[data-inspselcopy]');
    if (selCopyBtn) {
      const yaml = inspSelYamls[+selCopyBtn.dataset.inspselcopy];
      if (yaml != null) {
        try {
          Promise.resolve(navigator.clipboard.writeText(yaml))
            .then(() => { selCopyBtn.textContent = 'Copied'; setTimeout(() => { selCopyBtn.textContent = 'Copy'; }, 1200); }, () => {});
        } catch (err) { /* clipboard unavailable */ }
      }
      return;
    }
    // Clicking a mismatch card pins its visualization (tap/touch counterpart of the hover
    // engagement); clicking it again unpins.
    const vizCard = closest('[data-inspselviz]');
    if (vizCard) {
      const idx = +vizCard.dataset.inspselviz;
      if (inspSelVizPinned === idx) { clearMismatchViz(); return; }
      paintMismatchViz(idx);
      inspSelVizPinned = idx;
      return;
    }
    const nodeEl = closest('[data-inspnode]');
    if (nodeEl) {
      // Selecting a branch row must not also collapse its <details>; collapse stays available on
      // the summary chevron / whitespace outside the row span.
      if (e.preventDefault) e.preventDefault();
      selectInspectorNode(+nodeEl.dataset.inspnode);
      return;
    }
    if (closest('[data-insptoggle]')) return; // native <details> collapse
    // Click-to-commit on the screenshot: hover previewed which node a click would take; this makes
    // it the selection. Hit-tested rather than read off the hover state so a tap (no hover) works.
    const hit = closest('[data-insphit]');
    if (hit && e.clientX != null) {
      const key = inspectorHitAt(hit, e.clientX, e.clientY);
      if (key != null) selectInspectorNode(key);
    }
  };
  const openInspector = (stepId, pushHistory = true, historyBacked = false) => {
    closeInspector();
    inspectorHistoryClosing = false;
    inspState.step = stepId; inspState.selected = null; inspState.hovered = null; inspState.raw = false; inspState.session = D;
    // Fresh pushed view, fresh suggestion state; preload the engine now (async — the view paints
    // first) so the first hover/commit isn't dead for the one-time bundle eval.
    inspSelCache.clear();
    clearInspectorSuggestions(null);
    if (selectorEngineAvailable()) ensureSelectorEngine();
    inspectorReturnFocus = document.activeElement;
    inspectorEl = document.createElement('div');
    inspectorEl.className = 'inspector';
    inspectorEl.setAttribute('role', 'dialog');
    inspectorEl.setAttribute('aria-modal', 'true');
    inspectorEl.setAttribute('aria-labelledby', 'insp-title');
    inspectorEl.tabIndex = -1;
    inspectorEl.onclick = onInspectorClick;
    inspectorEl.onpointermove = onInspectorPointerMove;
    inspectorEl.onpointerleave = () => hoverInspectorNode(null);
    // Mismatch-visualization engagement: pointing at a mismatch card paints where its tap would
    // land vs the element it describes; leaving the card reverts (unless click-pinned above).
    inspectorEl.onpointerover = (e) => {
      const target = e && e.target;
      const card = target && target.closest ? target.closest('[data-inspselviz]') : null;
      if (card) paintMismatchViz(+card.dataset.inspselviz);
    };
    inspectorEl.onpointerout = (e) => {
      const target = e && e.target;
      const card = target && target.closest ? target.closest('[data-inspselviz]') : null;
      if (!card) return;
      const to = e && e.relatedTarget;
      if (to && to.closest && to.closest('[data-inspselviz]') === card) return; // still inside the card
      if (inspSelVizPinned != null) { paintMismatchViz(inspSelVizPinned); return; } // pinned paint stays
      const layer = mismatchVizLayer();
      if (layer) layer.innerHTML = '';
    };
    // No focus-driven preview on tree rows, deliberately: with the screenshot as the only hover
    // source, a focus preview would be an interaction no pointer user has. Focusing a row gives
    // its focus ring; activating it commits — identical to what the mouse does on the tree.
    // Keyboard interaction for the tree rows (role="button" spans rebuilt on every state change).
    // Each row is the single tab stop for its node (the branch <summary> is tabindex="-1"), so the
    // row also carries the branch keys: Enter/space selects, ArrowRight/ArrowLeft expand/collapse.
    inspectorEl.onkeydown = (e) => {
      if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); closeInspector(true, true); return; }
      if (trapModalTab(inspectorEl, e)) return;
      const target = e.target;
      const nodeEl = target && target.closest ? target.closest('[data-inspnode]') : null;
      if (!nodeEl) return;
      if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); selectInspectorNode(+nodeEl.dataset.inspnode); return; }
      if (e.key === 'ArrowRight' || e.key === 'ArrowLeft') {
        const branch = nodeEl.closest('summary') ? nodeEl.closest('details') : null;
        if (branch) { e.preventDefault(); branch.open = e.key === 'ArrowRight'; }
      }
    };
    document.body.appendChild(inspectorEl);
    paintInspector();
    // A compressed hierarchies payload inflates on first open; repaint the overlay (and let the
    // inflater's own completion hook re-render the app's row affordances) once it lands.
    if (stepHierarchy(stepId) == null && D.hierarchiesGz) {
      const session = D;
      ensureHierarchiesInflated(session).then(() => { if (inspectorEl && inspState.session === session) paintInspector(); });
    }
    if (inspectorEl.focus) inspectorEl.focus();
    inspectorHistoryPushed = pushHistory ? writeRoute(false) : historyBacked;
  };

  // Scroll the Timeline list so the row `selector` names sits in the middle of it (or at its top, when taller).
  const centerTimelineRow = (selector: string, immediate = false) => {
    const center = () => {
      const list = root.querySelector<HTMLElement>('.timelinescroll');
      const selected = root.querySelector<HTMLElement>(selector);
      if (!list || !selected || !list.scrollTo || !list.getBoundingClientRect || !selected.getBoundingClientRect) return;
      const scrolls = (el: HTMLElement) => el.scrollHeight > el.clientHeight + 1
        && (typeof getComputedStyle === 'undefined' || /(auto|scroll)/.test(getComputedStyle(el).overflowY));
      let scroller = list;
      if (!scrolls(scroller)) {
        for (let parent = list.parentElement; parent; parent = parent.parentElement) {
          if (scrolls(parent)) { scroller = parent; break; }
        }
      }
      const listRect = scroller.getBoundingClientRect();
      const selectedRect = selected.getBoundingClientRect();
      // A row taller than the list (an opened event) leads with its top, so its summary line —
      // what the reader clicked to see — is on screen rather than the middle of its body. Its top
      // goes under the phase and step headers stuck over it (position: sticky), not behind them.
      let stuck = 0;
      if (selectedRect.height > scroller.clientHeight && typeof getComputedStyle !== 'undefined') {
        for (let parent = selected.parentElement; parent && parent !== scroller; parent = parent.parentElement) {
          for (const sibling of Array.from(parent.children) as HTMLElement[]) {
            if (sibling.contains(selected)) continue;
            const style = getComputedStyle(sibling);
            if (style.position === 'sticky') stuck = Math.max(stuck, (parseFloat(style.top) || 0) + sibling.offsetHeight);
          }
        }
      }
      const inset = selectedRect.height > scroller.clientHeight ? stuck + 8 : (scroller.clientHeight - selectedRect.height) / 2;
      const top = Math.max(0, scroller.scrollTop + selectedRect.top - listRect.top - inset);
      const reducedMotion = typeof matchMedia !== 'undefined' && matchMedia('(prefers-reduced-motion: reduce)').matches;
      scroller.scrollTo({ top, behavior: immediate || reducedMotion ? 'auto' : 'smooth' });
    };
    if (typeof requestAnimationFrame === 'undefined') center();
    else requestAnimationFrame(() => requestAnimationFrame(center));
  };
  const centerTimelineSelection = (immediate = false) => centerTimelineRow(`[data-step="${st.step}"]`, immediate);
  // Select the timeline entry at index `p` — a trace row, or one folded dispatch inside it: the
  // shared landing sequence for every explicit timeline navigation (transport buttons, scrubber,
  // arrow keys).
  // ── Seeking the Timeline ──────────────────────────────────────────────────────────────────────
  // A click or drag on the scrubber puts the head at the instant under the pointer, not only on
  // the nearest step: the recording shows that moment and the list selects the entry that was on
  // screen then. Within a few pixels of a step the head lands ON the step, so the steps stay easy
  // to hit; ←/→ still walk entry to entry.
  let timelineSeekDragging = false;
  // An attribute value inside a double-quoted selector: stream names are producer-chosen text.
  const cssAttr = (value: string) => value.replace(/["\\]/g, '\\$&');
  const paintTimelineHead = (f: number) => {
    const head = root.querySelector<HTMLElement>('.scrubhead');
    if (head) head.style.left = `${f * 100}%`;
    root.querySelectorAll<HTMLElement>('[data-tltrackhead]').forEach((line) => { line.style.left = `${f * 100}%`; });
  };
  // What a pointer at `clientX` on the scrubber lands on — shared by hover and press, so the pane a
  // hover previews is the one a press selects. Within a few pixels of a step it lands ON the step;
  // elsewhere on the entry on screen at that instant. A position with no instant of its own — on
  // a step, or between entries that share one time (an untimed row repeats the one before) — holds
  // no seek: its instant would draw the head back at the earlier entry.
  const scrubPointAt = (axis: ReturnType<typeof timelineAxis>, scrub: HTMLElement, clientX: number) => {
    const entries = timelineEntries();
    const selectable = (i: number) => isSelectableTimelineEntry(entries[i]);
    const r = scrub.getBoundingClientRect();
    const width = Math.max(1, r.width);
    const f = snapFraction(Math.min(1, Math.max(0, (clientX - r.left) / width)), axis.stepFrac.filter((_, i) => selectable(i)), 6 / width);
    const index = entryAtOrBefore(axis.stepFrac, selectable, f);
    const onEntry = index >= 0 && axis.stepFrac[index] === f;
    const ms = onEntry ? null : axis.fracTs(f);
    const back = ms != null ? axis.tsFrac(ms) : null;
    return { f, index, ms: back != null && Math.abs(back - f) < 1e-6 ? ms : null };
  };
  const wireTimelineSeek = (scrub: HTMLElement) => {
    const axis = timelineAxis();
    const entries = timelineEntries();
    const resolve = (e: { clientX: number }) => scrubPointAt(axis, scrub, e.clientX);
    const paint = (at: { f: number; index: number; ms: number | null }) => {
      const entry = entries[at.index];
      paintTimelineHead(at.f);
      timelineScrubMs = at.ms;
      timelinePreview = entry ? { step: entry.row.i, kid: entry.kid } : null;
      paintTimelinePane(!!tlVideo());
    };
    const commit = (at: { f: number; index: number; ms: number | null }) => {
      timelineScrubMs = null;
      timelinePreview = null;
      const entry = entries[at.index];
      if (!entry) return;
      st.step = entry.row.i; st.kid = entry.kid;
      st.tlSeek = at.ms != null ? { ms: at.ms, step: entry.row.i, kid: entry.kid } : null;
      revealTimelineStep(st.step); writeRoute(true); render(true); centerTimelineSelection();
    };
    let pointer: number | null = null;
    scrub.onpointerdown = (e: PointerEvent) => {
      if (e.button != null && e.button !== 0) return;
      stopTimeline();
      pointer = e.pointerId;
      timelineSeekDragging = true;
      if (scrub.setPointerCapture) { try { scrub.setPointerCapture(e.pointerId); } catch (err) { /* not capturable */ } }
      paint(resolve(e));
    };
    const move = scrub.onpointermove;
    scrub.onpointermove = (e: PointerEvent) => {
      if (timelineSeekDragging && e.pointerId === pointer) paint(resolve(e));
      if (move) move.call(scrub, e);
    };
    const finish = (e: PointerEvent, keep: boolean) => {
      if (!timelineSeekDragging || e.pointerId !== pointer) return;
      timelineSeekDragging = false;
      pointer = null;
      if (keep) commit(resolve(e));
      else { timelineScrubMs = null; timelinePreview = null; render(true); }
    };
    scrub.onpointerup = (e: PointerEvent) => finish(e, true);
    scrub.onpointercancel = (e: PointerEvent) => finish(e, false);
  };
  // The tracks: the panel's button, each track's name, and the marks. A mark opens its event where
  // every event already opens — in the Timeline's event list, beside the step it happened in — so
  // there is one place to read an event, and the tracks never grow a panel that squeezes the page.
  const selectTimelineTrackMark = (mark: TrackMark, focusRail: string | null) => {
    const hit = timelineTrackEvent(mark.key);
    if (!hit) return;
    stopTimeline();
    st.tlTrackSel = mark.key;
    // The list only shows the streams the reader picked; the one they just clicked into joins them.
    if (st.tlStreams.indexOf(hit.streamIndex) < 0) setTimelineStreams([...st.tlStreams, hit.streamIndex].sort((a, b) => a - b));
    // Seek to the event: the screen shows what was up when it happened.
    const axis = timelineAxis();
    const entries = timelineEntries();
    const f = axis.tsFrac(mark.t);
    const index = f != null ? entryAtOrBefore(axis.stepFrac, (i) => isSelectableTimelineEntry(entries[i]), f) : -1;
    const entry = entries[index];
    if (entry) {
      st.step = entry.row.i; st.kid = entry.kid;
      st.tlSeek = { ms: mark.t, step: entry.row.i, kid: entry.kid };
      revealTimelineStep(st.step);
    }
    // The list files an event under the last row that started at or before it (eventBuckets), which
    // can be a step other than the selected entry's — a header, or the next step's opening row —
    // so that row's step is opened too, or the event would land inside a collapsed body.
    let owner = null;
    for (const row of D.trace) { if (row.ts != null && row.ts <= mark.t) owner = row; }
    if (owner) {
      revealTimelineStep(owner.i);
      const headerId = groupHeaderIdOf(owner.i);
      if (headerId != null && headerId !== groupHeaderIdOf(st.step)) st.stepsOpen[headerId] = true;
    }
    pendingTrackReveal = { session: st.session, key: mark.key };
    writeRoute(true); render(true);
    if (focusRail != null) root.querySelector<HTMLElement>(`[data-tltrack-rail="${cssAttr(focusRail)}"]`)?.focus({ preventScroll: true });
  };
  const clearTimelineTrackSelection = (focusRail: string | null) => {
    if (st.tlTrackSel == null) return;
    st.tlTrackSel = null;
    render(true);
    if (focusRail != null) root.querySelector<HTMLElement>(`[data-tltrack-rail="${cssAttr(focusRail)}"]`)?.focus({ preventScroll: true });
  };
  const wireTimelineTracks = () => {
    const toggle = document.getElementById('tltracksbtn');
    if (toggle) toggle.onclick = () => {
      st.tlTracksOpen = !st.tlTracksOpen;
      render(true);
      document.getElementById('tltracksbtn')?.focus({ preventScroll: true });
    };
    const panel = root.querySelector<HTMLElement>('.tltracks');
    if (!panel) return;
    const tracks = timelineTrackModel();
    const trackOf = (name: string | undefined) => tracks.find((track) => track.name === name) || null;
    panel.querySelectorAll<HTMLElement>('[data-tltrack]').forEach((btn) => {
      btn.onclick = () => {
        const name = btn.dataset.tltrack as string;
        if (st.tlTrackOpen[name]) delete st.tlTrackOpen[name]; else st.tlTrackOpen[name] = true;
        // A closed track can't show its selected event's mark; the selection goes with it.
        const sel = timelineTrackEvent(st.tlTrackSel);
        if (sel && !st.tlTrackOpen[sel.stream]) st.tlTrackSel = null;
        render(true);
        root.querySelector<HTMLElement>(`[data-tltrack="${cssAttr(name)}"]`)?.focus({ preventScroll: true });
      };
    });
    panel.querySelectorAll<HTMLElement>('[data-tltrack-rail]').forEach((rail) => {
      const track = trackOf(rail.dataset.tltrackRail);
      if (!track) return;
      const marks = timelineTrackMarks(track);
      // A click focuses the rail, and the render it triggers replaces it: focus goes back to the new
      // one, so ←/→ and Escape go on working from where the mouse left off.
      rail.onclick = (e) => {
        const target = e.target as HTMLElement | null;
        const markEl = target && target.closest ? target.closest<HTMLElement>('[data-tlmark]') : null;
        const mark = markEl ? marks.find((m) => m.key === markEl.dataset.tlmark) : null;
        if (mark) selectTimelineTrackMark(mark, track.name);
      };
      rail.onkeydown = (e: KeyboardEvent) => {
        if (e.key === 'ArrowRight' || e.key === 'ArrowLeft') {
          e.preventDefault(); e.stopPropagation();
          const current = timelineTrackEvent(st.tlTrackSel);
          const next = adjacentMark(marks, current && current.stream === track.name ? st.tlTrackSel : null, e.key === 'ArrowRight' ? 1 : -1);
          if (next) selectTimelineTrackMark(next, track.name);
        } else if (e.key === 'Escape' && st.tlTrackSel != null) {
          e.preventDefault(); e.stopPropagation();
          clearTimelineTrackSelection(track.name);
        }
      };
    });
  };
  const gotoEntry = (p) => {
    const entry = timelineEntries()[p];
    if (!entry) return;
    stopTimeline(); st.step = entry.row.i; st.kid = entry.kid; st.tlSeek = null; revealTimelineStep(st.step); writeRoute(true); render(true); centerTimelineSelection();
  };
  // The single playback engine behind the timeline AND the Video tab: one requestAnimationFrame
  // loop that accumulates elapsed playback time from real frame-to-frame deltas (dt × speed(), so a
  // throttled or late frame never slows the clock, and a mid-flight speed change applies from that
  // moment without rewinding). paint(elapsedMs) draws the position and returns false to end
  // playback. Returns a stop function. Requires requestAnimationFrame (every viewer host has it;
  // the headless tests stub it with a controllable clock).
  const startPlaybackLoop = (speed, paint) => {
    let live = true; let handle = null; let elapsed = 0; let last = performance.now();
    const tick = (now) => {
      if (!live) return;
      elapsed += Math.max(0, now - last) * speed();
      last = now;
      if (paint(elapsed) === false) { live = false; return; }
      handle = requestAnimationFrame(tick);
    };
    handle = requestAnimationFrame(tick);
    return () => { if (!live) return; live = false; if (handle != null) cancelAnimationFrame(handle); };
  };
  // Playback-time counterpart of revealTimelineStep: apply the same phase expansion to the
  // LIVE DOM so the advancing selection is visible without a full re-render.
  const revealTimelineStepInPlace = () => {
    revealTimelineStep(st.step);
    root.querySelectorAll<HTMLElement>('.phasecontrol[data-phase]').forEach((control) => {
      const open = control.dataset.phase === 'setup' ? st.deviceSetupOpen : control.dataset.phase === 'trailhead' ? st.trailheadOpen : control.dataset.phase === 'teardown' ? st.teardownOpen : st.trailOpen;
      control.setAttribute('aria-expanded', String(open));
      const body = control.closest('.tlphase')?.querySelector<HTMLElement>('.tlphasebody');
      if (body) body.hidden = !open;
    });
    // Same for the step playback just walked into: its rows are in the document but hidden, so
    // without this the selection would advance behind a closed header. The render stamped each
    // header with whether it leads on its own merit, so this applies the same groupOpen rule the
    // render did — including re-closing the step playback just left.
    root.querySelectorAll<HTMLElement>('[data-group]').forEach((control) => {
      const open = groupOpen(+control.dataset.group!, control.dataset.groupLeads === 'true');
      control.setAttribute('aria-expanded', String(open));
      const body = control.closest('.stepgroup')?.querySelector<HTMLElement>('.stepgroupbody');
      if (body) body.hidden = !open;
    });
  };
  // Move the current-step highlight in place (class + aria toggles, keep-in-view scroll) — the
  // step list's markup is otherwise untouched during playback.
  const paintTimelineSelection = () => {
    root.querySelectorAll<HTMLElement>('.step.sel').forEach((el) => { el.classList.remove('sel'); el.removeAttribute('aria-current'); });
    // The dispatch highlight inside a folded row moves too, so the reader can see WHICH interaction
    // is on screen — and so a dispatch highlight painted by the render playback started from does
    // not sit there stale while playback walks away from it. A collapsed dispatch list has no
    // element to paint; the pane still advances, and the full render at stop opens the list around
    // the landed selection.
    root.querySelectorAll<HTMLElement>('.kid.sel').forEach((el) => { el.classList.remove('sel'); el.removeAttribute('aria-current'); });
    const kidEl = st.kid == null ? null : root.querySelector<HTMLElement>(`[data-kidsel="${st.step}:${st.kid}"]`);
    if (kidEl) { kidEl.classList.add('sel'); kidEl.setAttribute('aria-current', 'step'); }
    const el = root.querySelector<HTMLElement>(`[data-step="${st.step}"]`);
    if (!el) return;
    el.classList.add('sel');
    el.setAttribute('aria-current', 'step');
    const scrollTarget = kidEl || el;
    if (scrollTarget.scrollIntoView) scrollTarget.scrollIntoView({ block: 'nearest' });
  };
  const wireTimelineShotZoom = () => {
    const shot = document.getElementById('shot');
    if (!shot) return;
    const openCurrentShot = () => {
      const view = timelinePaneView(false);
      if (!view.cur || !view.shot) return;
      openZoom(view.shot, view.captureShot
        ? (view.capture && view.capture.mark ? markHtml({ i: `${view.cur.i}k${view.kid}`, mark: view.capture.mark }) : '')
        : (view.cur.screenshotFile ? markHtml(view.cur) : ''));
    };
    // Zoom from the pane subject, not by reading the rendered <img>'s src back out of the DOM. Hover
    // previews can temporarily make the pane point at a different row than the committed selection.
    shot.onclick = openCurrentShot;
    shot.onkeydown = (e) => {
      if (e.key !== 'Enter' && e.key !== ' ') return;
      e.preventDefault();
      e.stopPropagation();
      openCurrentShot();
    };
  };
  // The recording's element takes the pane's whole height budget and is clamped to the column's
  // width (.tlvframe), so a picture wider than the box that leaves — a landscape tablet's — sits
  // letterboxed inside it by object-fit: contain. Marks are placed in percentages of their layer,
  // so the layer is fitted to the picture itself, not to the element and its bars; otherwise every
  // tap and assertion is stretched over the black above and below the screen. A foldable's
  // recording keeps one size while the lit screen changes shape, so the layer is fitted further, to
  // the shown step's own screen inside it (`paneScreen`), and the recording is zoomed onto that screen so
  // it fills the pane rather than sitting small behind the bars. A screenshot needs none of this:
  // the <img> box keeps the picture's own aspect, so its marks sit on the wrap.
  let clipMarkFrameObserver: ResizeObserver | null = null;
  // The screen the shown step's mark was placed on, else the one it measured. A step that measured
  // none, like a turn or a fold, is shown at its end, so it takes the next step's screen when no
  // fold comes between, else the foldable's pose by then, as Theater reads it.
  const screenOf = (at: any): { w: number; h: number } | null => {
    const mark = at && at.mark;
    const shape = mark && mark.dw > 0 && mark.dh > 0 ? { w: mark.dw, h: mark.dh } : at && at.viewport;
    return shape && shape.w > 0 && shape.h > 0 ? { w: shape.w, h: shape.h } : null;
  };
  // Per trace, so a report that switches sessions never reads another run's poses.
  const posesByTrace = new WeakMap<object, Map<string, TheaterPose[]>>();
  const posesFor = (device: string | null | undefined): TheaterPose[] => {
    const key = device || '';
    let posesByDevice = posesByTrace.get(D.trace);
    if (!posesByDevice) posesByTrace.set(D.trace, (posesByDevice = new Map()));
    let poses = posesByDevice.get(key);
    if (!poses) {
      const shapes: Array<{ t: number; w: number; h: number }> = [];
      const folds: Array<{ t: number; fold: NonNullable<ReturnType<typeof foldOf>> }> = [];
      for (const row of D.trace) {
        if ((row.device || '') !== key || row.ts == null) continue;
        const shape = screenOf(row);
        if (shape) shapes.push({ t: row.ts, ...shape });
        const fold = foldOf(row);
        if (fold) folds.push({ t: row.ts + (row.ms || 0), fold });
      }
      poses = posesOf(shapes, folds);
      posesByDevice.set(key, poses);
    }
    return poses;
  };
  const paneScreen = (): { w: number; h: number } | null => {
    const subject = timelinePaneSubject();
    const row = subject.row;
    const own = screenOf(subject.child || row);
    if (own || !row || row.ts == null) return own;
    for (let k = D.trace.indexOf(row) + 1; k > 0 && k < D.trace.length; k++) {
      const next = D.trace[k];
      if ((next.device || '') !== (row.device || '')) continue;
      if (foldOf(next)) break;
      const shape = screenOf(next);
      if (shape) return shape;
    }
    const t = row.shotEndTs ?? row.ts + (row.ms || 0);
    let pose: TheaterPose | undefined;
    for (const p of posesFor(row.device)) if (p.t <= t || !pose) pose = p;
    return pose ? pose.screen : null;
  };
  const fitClipMarkFrame = () => {
    const vid = document.getElementById('tlvclip') as HTMLVideoElement | null;
    const frame = vid && vid.parentElement ? vid.parentElement.querySelector<HTMLElement>('.markframe') : null;
    if (!vid || !frame) return;
    const box = screenInRecording(vid.videoWidth, vid.videoHeight, vid.clientWidth, vid.clientHeight, paneScreen());
    // Before the clip's dimensions are known the element's box is all there is to go on.
    if (!box) { frame.style.left = ''; frame.style.top = ''; frame.style.width = ''; frame.style.height = ''; if (vid.style.transform) vid.style.transform = ''; return; }
    const zoom = zoomOnto(box, vid.clientWidth, vid.clientHeight);
    if ((vid.style.transform || '') !== zoom.transform) {
      vid.style.transformOrigin = '0 0';
      vid.style.transform = zoom.transform;
      // The zoomed picture would otherwise spill past the pane over its neighbours.
      const wrapStyle = (vid.parentElement as HTMLElement | null)?.style;
      if (wrapStyle) wrapStyle.overflow = zoom.transform ? 'hidden' : '';
    }
    // Rounded: the fit's float noise would otherwise write lengths like 2.8e-14px.
    const px = (n: number) => `${Math.round(n * 1000) / 1000}px`;
    frame.style.left = px(vid.offsetLeft + zoom.frame.x);
    frame.style.top = px(vid.offsetTop + zoom.frame.y);
    frame.style.width = px(zoom.frame.w);
    frame.style.height = px(zoom.frame.h);
  };
  // Refit when the clip's dimensions arrive and whenever its box changes size (a window resize, or
  // event tracks opening under the pane). One observer, moved to whichever element is current.
  const wireClipMarkFrame = () => {
    const vid = document.getElementById('tlvclip') as HTMLVideoElement | null;
    if (clipMarkFrameObserver) clipMarkFrameObserver.disconnect();
    if (!vid) return;
    vid.addEventListener('loadedmetadata', fitClipMarkFrame);
    vid.addEventListener('resize', fitClipMarkFrame);
    if (typeof ResizeObserver === 'function') {
      if (!clipMarkFrameObserver) clipMarkFrameObserver = new ResizeObserver(fitClipMarkFrame);
      clipMarkFrameObserver.observe(vid);
    }
    fitClipMarkFrame();
  };
  // Per-step paint of the preview pane during playback and hover: swap the screenshot <img> source
  // (steps mode only — in video mode the frame follows the clock), the pane's accessible name (img
  // alt / frame aria-label, kept in lockstep with what the static render would produce), and the
  // action-mark overlay in place.
  const paintTimelinePane = (hasVideo) => {
    const view = timelinePaneView(hasVideo);
    const cur = view.cur;
    const player = root.querySelector<HTMLElement>('.preview .deviceplayer');
    const inspect = root.querySelector<HTMLButtonElement>('[data-preview-inspect]');
    if (inspect && cur) {
      const available = view.inspectable;
      inspect.disabled = !available;
      if (available) inspect.dataset.inspect = String(cur.i);
      else inspect.removeAttribute('data-inspect');
      inspect.title = available ? 'Inspect the selected step\'s UI hierarchy' : 'No UI hierarchy captured for this step';
      inspect.setAttribute('aria-label', available ? `Inspect UI for: ${cur.label}` : `Inspect UI unavailable for: ${cur.label}`);
    }
    if (player && player.classList && player.classList.toggle) {
      player.classList.toggle('empty', !(view.clipAt != null || view.shot));
    }
    const hasShotEl = !!document.getElementById('shot');
    const clipEl = document.getElementById('tlvclip');
    const hasClipEl = !!clipEl;
    const hasNoShotEl = !!(player && player.querySelector && player.querySelector('.noshot'));
    // The pane's markup is only rebuilt when the KIND of surface changes; within a kind, the
    // element is updated in place (a rebuild would restart the video's decode on every step).
    const replacePane = !!player && ((view.mode === 'shot' && !hasShotEl)
      || (view.mode === 'clip' && !hasClipEl)
      // A step on another device plays that device's recording: a different file, so a new element.
      || (view.mode === 'clip' && !!clipEl && clipEl.getAttribute('src') !== view.clipUrl)
      || (view.mode === 'none' && !hasNoShotEl)
      || (view.mode !== 'shot' && hasShotEl)
      || (view.mode !== 'clip' && hasClipEl));
    if (replacePane) player.innerHTML = view.pane;
    const wrap = root.querySelector<HTMLElement>('.preview .shotwrap');
    if (!wrap) return;
    if (view.mode === 'clip') {
      const vid = document.getElementById('tlvclip') as HTMLVideoElement | null;
      if (vid && cur) {
        vid.setAttribute('aria-label', `Screen recording at ${view.paneLabel}, step ${view.pos + 1}`);
        // Only seek when this paint is not part of playback: the playback engine owns the element
        // while it runs and lets it play, and a seek per step would restart the decode pipeline
        // it is deliberately keeping warm.
        if (!st.playing) seekClipTo(vid, view.clipAt);
      }
    } else {
      const img = document.getElementById('shot') as HTMLImageElement | null;
      if (img && view.shot) { img.src = view.shot; if (cur) img.alt = `${view.paneLabel} at step ${view.pos + 1}`; }
    }
    wrap.querySelectorAll<HTMLElement>('.mark, .swipe, .markborder').forEach((el) => el.remove());
    const markLayer = wrap.querySelector<HTMLElement>('.markframe') || wrap;
    if (view.paneMark) markLayer.insertAdjacentHTML('beforeend', view.paneMark);
    wireTimelineShotZoom();
    wireClipMarkFrame();
  };
  // The clip's duration arriving is what promotes the pane from a screenshot to the recording, so
  // it repaints exactly that surface — not a full render, which would collapse an open dispatch
  // list or scroll position for a change the reader sees only as the picture sharpening.
  const repaintForClip = () => { if (st.view === 'detail' && st.tab === 'timeline') paintTimelinePane(true); };
  const selectableEntryIndexAtFraction = (axis, fraction) => {
    const entries = timelineEntries();
    let best = -1;
    let dist = Infinity;
    axis.stepFrac.forEach((sf, i) => {
      if (!isSelectableTimelineEntry(entries[i])) return;
      const d = Math.abs(sf - fraction);
      if (d < dist) { dist = d; best = i; }
    });
    return best;
  };
  const timelineHoverPreviewAllowed = (e) => hoverCapablePointer(e) && st.tab === 'timeline' && !st.playing;
  const previewTimelineEntry = (entryIndex, e) => {
    if (!timelineHoverPreviewAllowed(e)) return;
    const entry = timelineEntries()[entryIndex];
    if (!entry) return;
    if (timelinePreview && timelinePreview.step === entry.row.i && timelinePreview.kid === entry.kid) return;
    timelinePreview = { step: entry.row.i, kid: entry.kid };
    paintTimelinePane(!!tlVideo());
  };
  const previewTimelineSelection = (stepId, kid, e) => {
    if (!timelineHoverPreviewAllowed(e) || !traceRowById(stepId)) return;
    if (timelinePreview && timelinePreview.step === stepId && timelinePreview.kid === kid) return;
    timelinePreview = { step: stepId, kid };
    paintTimelinePane(!!tlVideo());
  };
  const previewTimelineGroup = (headerId, e) => {
    if (!timelineHoverPreviewAllowed(e)) return;
    const group = groupTrace().find((g) => g.header && g.header.i === headerId);
    const frame = group ? lightboxStepFrame(group) : null;
    previewTimelineSelection(frame ? frame.trace.i : headerId, frame ? frame.kidIndex ?? null : null, e);
  };
  const previewTimelineFraction = (fraction, e, axis = timelineAxis()) => {
    const entryIndex = selectableEntryIndexAtFraction(axis, fraction);
    if (entryIndex >= 0) previewTimelineEntry(entryIndex, e);
  };
  const clearTimelinePreview = () => {
    if (!timelinePreview) return;
    timelinePreview = null;
    paintTimelinePane(!!tlVideo());
  };
  // Shared landing sequence when playback ends or is paused: drop the engine, then ONE route write
  // + full render restoring canonical (non-playing) state.
  // Paused on the run clock, the head stays where the recording stopped instead of snapping back
  // to the start of the entry it was in: that instant is left as a seek.
  // Playback that ran to its end leaves no seek: parked at the end, Play starts over.
  let timelinePlayClockMs: number | null = null;
  const endTimelinePlayback = (finished = false) => {
    const at = timelinePlayClockMs;
    timelinePlayClockMs = null;
    stopTimeline();
    st.tlSeek = !finished && at != null ? { ms: at, step: st.step, kid: st.kid } : null;
    writeRoute(true); render(true);
  };
  // Auto-play the timeline like a video: ONE master clock drives the recording (when the run has
  // a run-clock-mappable one), the advancing step selection, and the scrub head, so they can
  // never disagree. With video, the clock is the real run clock — steps advance exactly when their
  // timestamps pass and the recording plays alongside. Without video, the clock runs on the
  // compressed steps schedule (real gaps clamped to the axis's 350–4000ms window — see
  // buildPlaybackSchedule), so pacing is real but a long idle gap never stalls playback. Every tick
  // paints by direct DOM mutation only — no render(true), no writeRoute — until playback ends.
  const playTimeline = () => {
    // Positions are timeline ENTRIES, not rows: a folded row's absorbed dispatches each carry their
    // own frame, so playing rows alone showed one screenshot for a step that tapped four targets.
    const playbackEntries = timelineEntries().filter(isSelectableTimelineEntry);
    if (!playbackEntries.length) {
      st.playing = false;
      render(true);
      if (AUTOPLAY_STEPPED) exposeExportStepper(0, [], () => ({ done: true }));
      if (AUTOPLAY) signalPlaybackEnded();
      return;
    }
    const v = tlVideo();
    const stepsSchedule = buildPlaybackSchedule(playbackEntries, null);
    // Under capture the export schedule replaces both modes: it compresses idle gaps even when a
    // video is driving, so the artifact's length tracks the step count instead of the session's
    // wall clock (a session recorded over an hour must not export an hour of a static screen).
    const schedule = AUTOPLAY ? buildExportSchedule(playbackEntries, v) : v ? buildPlaybackSchedule(playbackEntries, v) : stepsSchedule;
    // Whether this schedule's clock advances at real speed. Only the export one doesn't, and that
    // changes how the recording is driven below: a compressed clock has no playback rate that
    // matches it, so the element gets seeked instead of played.
    const compressedClock = AUTOPLAY;
    const axis = timelineAxis();
    // Where Play resumes from, resolved by POSITION rather than by finding the selected entry among
    // the playable ones: the selection can be an entry playback skips (a dispatch whose screenshot
    // never inlined), and a live push mid-run replaces the entry objects outright. Counting the
    // playable entries up to the selection lands on the nearest frame at or before it; the old
    // `indexOf` answered -1 in both cases and restarted the run from the top.
    const played = timelineEntries().slice(0, selectedEntryIndex() + 1).filter(isSelectableTimelineEntry).length;
    const selectedPlaybackIndex = Math.max(0, played - 1);
    // A seek left between entries is where Play picks up. On the run clock that is the instant
    // itself; on the steps clock, the same share of the way to the next entry as the seek sits on
    // the rail, which is drawn on that clock. The export clock starts at the entry on screen.
    const seekMs = tlSeekMs();
    const entryStart = schedule.offsets[selectedPlaybackIndex] ?? 0;
    const stepsSeekStart = (): number | null => {
      if (seekMs == null || schedule.mode !== 'steps') return null;
      const next = schedule.offsets[selectedPlaybackIndex + 1];
      const all = timelineEntries();
      const at = selectedEntryIndex();
      let nextAt = at + 1;
      while (nextAt < all.length && !isSelectableTimelineEntry(all[nextAt])) nextAt++;
      const f = axis.tsFrac(seekMs);
      const from = axis.stepFrac[at]; const to = axis.stepFrac[nextAt];
      if (next == null || f == null || from == null || to == null || !(to > from)) return null;
      return entryStart + Math.min(1, Math.max(0, (f - from) / (to - from))) * (next - entryStart);
    };
    const stepsStart = compressedClock ? null : stepsSeekStart();
    let startMs = !compressedClock && schedule.mode === 'video' && seekMs != null && schedule.clock0 != null
      ? Math.max(0, seekMs - schedule.clock0)
      : stepsStart ?? entryStart;
    // A seek at (or past) the end has nothing left to play: start over, as Play does from the end.
    if (startMs >= schedule.totalMs) startMs = 0;
    // On the steps clock the head moves entry to entry, so resuming between two entries holds it at
    // the seek until the next entry arrives, rather than stepping it back to this one's start.
    let holdHead = stepsStart != null && startMs === stepsStart;
    const span = Math.max(1, schedule.offsets.length ? schedule.offsets[schedule.offsets.length - 1] : 0);
    const grab = () => ({
      clip: document.getElementById('tlvclip') as HTMLVideoElement | null,
      head: root.querySelector<HTMLElement>('.scrubhead'),
      scrub: root.querySelector<HTMLElement>('[data-scrub]'),
      prev: document.getElementById('prev') as HTMLButtonElement | null,
      next: document.getElementById('next') as HTMLButtonElement | null,
    });
    let els = grab();
    let lastIndex = -1;
    // play() is asked for at most once at a time, and not again after a refusal: autoplay policy
    // can reject even a muted play() in some embeddings, and a rejected element reads `paused`
    // again on the very next frame — asking 60 times a second is promise churn for an answer that
    // won't change until the reader presses Play. The pane holds its position and the drift
    // correction below does the advancing on its own.
    let playInFlight = false;
    let playRefused = false;
    const detached = (el: Element | null) => !!el && !el.isConnected;
    // Paints playback position `playMs` in place and returns it. Shared by the real-time loop below
    // and the frame-stepped export (exposeExportStepper), so both draw a given instant identically.
    const paintAt = (playMs: number) => {
      // The held paint targets can go stale two ways: a stray mid-playback re-render replaces the
      // whole DOM, and the clip's duration arriving swaps just the pane from screenshots onto the
      // recording (repaintForClip) while the scrub head stays connected. Re-grab on either, or
      // playback never plays the video it was just promoted to.
      if (detached(els.head) || detached(els.clip) || (!els.clip && document.getElementById('tlvclip'))) {
        els = grab();
      }
      const pos = playbackPositionAt(schedule, playMs);
      timelinePlayClockMs = compressedClock ? null : pos.clockMs;
      if (pos.stepIndex !== lastIndex) {
        lastIndex = pos.stepIndex;
        const entry = playbackEntries[pos.stepIndex];
        if (entry && (entry.row.i !== st.step || entry.kid !== st.kid)) {
          st.step = entry.row.i;
          st.kid = entry.kid;
          revealTimelineStepInPlace();
          paintTimelineSelection();
          paintTimelinePane(pos.clockMs != null);
          if (els.scrub) {
            // Resolve the rail position from the (step, kid) just assigned, NOT by looking up the
            // entry object: a live push replaces the trace array mid-playback, and an entry held
            // from the pre-push model would then be found nowhere.
            const entryIndex = selectedEntryIndex();
            els.scrub.setAttribute('aria-valuenow', String(entryIndex + 1));
            els.scrub.setAttribute('aria-valuetext', scrubValueText(entryIndex));
          }
          // Keep the frame transport live as playback advances (the full render only runs at
          // stop): Previous must work once playback has moved off the first row, and Next must
          // disable on the last one.
          if (els.prev) els.prev.disabled = pos.stepIndex <= 0;
          if (els.next) els.next.disabled = pos.stepIndex >= playbackEntries.length - 1;
        }
      }
      // A step on another device's recording just rebuilt the pane (paintTimelinePane) around a
      // new <video>. Re-grab before syncing, or this paint seeks the detached element and the new
      // one sits at time zero until the next tick — which a stepped export never gets.
      if (els.clip !== document.getElementById('tlvclip')) els = grab();
      // On the real run clock the recording plays ITSELF and is only corrected when it drifts.
      // Seeking every animation frame is what makes scrubbed video stutter — each seek throws away
      // the decode pipeline — so the element runs free and this only intervenes past the tolerance.
      // Mirrors how Trail Replay keeps its lanes on the shared clock (syncMedia).
      //
      // The EXPORT schedule is the exception: it compresses idle gaps, so its clock jumps and there
      // is no rate the element could play at to follow it. There the position is set outright, once
      // per tick, which is also what the frame-stepped exporter needs.
      if (els.clip && pos.clockMs != null) {
        const clip = tlClip();
        const want = tlClipTimeAt(pos.clockMs);
        if (clip && want != null) {
          if (compressedClock) {
            if (!els.clip.paused) els.clip.pause();
            if (Math.abs(els.clip.currentTime - want) > 0.01) els.clip.currentTime = want;
          } else {
            // The element plays itself, so it has to play at the clip's own rate: the wanted
            // position is scaled by duration/window (tlClipTimeAt), and a file whose duration
            // disagrees with its declared window drifts off the run clock at exactly that ratio at
            // 1× — tripping the correction below on a fixed cadence, each seek discarding the
            // decode pipeline. Same reason Trail Replay's syncMedia sets the rate.
            const rate = videoClipRate(clip, tlClipDuration(), 1);
            if (rate > 0 && els.clip.playbackRate !== rate) els.clip.playbackRate = rate;
            if (Math.abs(els.clip.currentTime - want) > CLIP_DRIFT_TOLERANCE_SEC) els.clip.currentTime = want;
            if (els.clip.paused && !playRefused && !playInFlight && els.clip.play) {
              const p = els.clip.play();
              if (p && p.then) {
                playInFlight = true;
                p.then(() => { playInFlight = false; }, () => { playInFlight = false; playRefused = true; });
              }
            }
          }
        }
      }
      if (holdHead && pos.stepIndex !== selectedPlaybackIndex) holdHead = false;
      if (els.head && !holdHead) {
        const f = pos.clockMs != null ? axis.tsFrac(pos.clockMs) : axis.stepFrac[selectedEntryIndex()];
        if (f != null) paintTimelineHead(f);
      }
      return pos;
    };
    if (AUTOPLAY_STEPPED) {
      exposeExportStepper(schedule.totalMs, schedule.offsets, (playMs) => {
        const pos = paintAt(playMs);
        if (pos.done) endTimelinePlayback(true);
        return pos;
      });
      return;
    }
    timelinePlaybackStop = startPlaybackLoop(() => 1, (elapsed) => {
      const pos = paintAt(startMs + elapsed);
      if (pos.done) { endTimelinePlayback(true); if (AUTOPLAY) signalPlaybackEnded(); return false; }
      return true;
    });
  };
  // How long a frame-stepped export waits on the recording before shooting the frame anyway. A seek
  // on a healthy clip settles in tens of ms; this only bounds a broken file, so one bad seek costs
  // the export a second instead of hanging it.
  const EXPORT_FRAME_SETTLE_MAX_MS = 1000;
  // Calls `done(waited)` once the recording the pane wants has a known duration. Until the probe
  // answers, the pane shows a screenshot where the recording belongs (repaintForClip swaps it in
  // later), so a frame shot now would show the wrong surface. An unreadable file never gets a
  // duration; its screenshot is the right frame, so that settles at once.
  const whenExportClipKnown = (done: (waited: boolean) => void, deadline: number, waited = false) => {
    if (tlClip() && tlClipDuration() == null && !clipUnplayable[tlClipKey()] && performance.now() < deadline) {
      setTimeout(() => whenExportClipKnown(done, deadline, true), 20);
      return;
    }
    done(waited);
  };
  // Calls `done` once the pane's recording element has the frame at the position it was seeked to:
  // the seek has completed and that frame is decoded. Capped at `deadline`, and a pane with no
  // recording settles at once. Compositing is left to the two animation frames renderAt waits
  // after this: headless Chromium draws a seeked frame by then, while requestVideoFrameCallback
  // often never fires for a paused seek, so waiting on it only burned the deadline on most frames.
  // That is observed Chromium behavior, not a guarantee: after a Playwright/Chromium upgrade,
  // re-check that a stepped export's frames match one captured with a requestVideoFrameCallback wait.
  const whenExportClipSettled = (done: () => void, deadline: number) => {
    const vid = document.getElementById('tlvclip') as HTMLVideoElement | null;
    // `readyState`/`seeking` are the element's own account of whether the frame at currentTime is
    // decoded; HAVE_CURRENT_DATA (2) is the first state that has one.
    const ready = () => !vid || (!vid.seeking && (typeof vid.readyState !== 'number' || vid.readyState >= 2));
    if (ready()) { done(); return; }
    const events = ['seeked', 'loadeddata', 'canplay', 'error'];
    let finished = false;
    let timer = null;
    const finish = () => {
      if (finished) return;
      finished = true;
      if (timer != null) clearTimeout(timer);
      events.forEach((type) => vid.removeEventListener(type, check));
      done();
    };
    const check = () => { if (ready()) finish(); };
    events.forEach((type) => vid.addEventListener(type, check));
    timer = setTimeout(finish, Math.max(0, deadline - performance.now()));
  };
  // Publishes the frame-stepped export hook (see AUTOPLAY_STEPPED). `eventMs` is the playback
  // instant each timeline entry starts at — the rail's tick marks — so the exporter can put a
  // frame exactly on every one: a frame taken off a fixed grid lands up to a whole interval after
  // the step it is meant to show, and in a compressed gap that interval is seconds of recording.
  // renderAt paints the instant, waits for the recording to present it, then two animation frames
  // so the compositor has drawn everything the paint changed, and resolves with whether playback
  // has reached its end. The end also raises `__tbPlaybackEnded`, the same signal the real-time
  // exporters stop on.
  const exposeExportStepper = (totalMs: number, eventMs: number[], paint: (playMs: number) => { done: boolean }) => {
    const afterPaint = (cb: () => void) => {
      if (typeof requestAnimationFrame === 'function') requestAnimationFrame(() => requestAnimationFrame(() => cb()));
      else cb();
    };
    (globalThis as Record<string, unknown>).__tbExport = {
      totalMs,
      eventMs: eventMs.slice(),
      renderAt: (playMs: number) => new Promise<boolean>((resolve) => {
        const at = Math.max(0, Number(playMs) || 0);
        const deadline = performance.now() + EXPORT_FRAME_SETTLE_MAX_MS;
        let { done } = paint(at);
        whenExportClipKnown((waited) => {
          // The pane only just moved onto the recording, and that element was never seeked: paint
          // the same instant again so it is. (The end render has already landed; leave it be.)
          if (waited && !done) done = paint(at).done;
          whenExportClipSettled(() => afterPaint(() => {
            if (done) signalPlaybackEnded();
            resolve(done);
          }), deadline);
        }, deadline);
      }),
    };
  };
  // The `?autoplay=1` entry point: land on the timeline of the first run, at its first step, and
  // play through to the end without a click. Runs once the document is COMPLETE — a chunked report
  // streams its per-session payload after this script, so starting earlier would play a run whose
  // steps are still arriving. A run with nothing to play signals immediately rather than leaving
  // the recorder waiting out its whole timeout for playback that can never start.
  const startExportAutoplay = () => {
    if (st.view !== 'detail') openSession(0); // multi-run documents land on the index; capture is per-run
    st.tab = 'timeline';
    if (!D.trace.length) {
      render(true);
      if (AUTOPLAY_STEPPED) exposeExportStepper(0, [], () => ({ done: true }));
      signalPlaybackEnded();
      return;
    }
    st.step = D.trace[0].i;
    revealTimelineStep(st.step);
    st.playing = true;
    render(true); // paint the playing state first; the engine caches its paint targets from it
    playTimeline();
  };
  const wire = () => {
    stopTrailReplay(); // likewise the replay stage — its loop would paint into detached nodes.
    stopTrailReplayMedia(); // and its recordings would go on decoding behind the new page.
    if (st.tab !== 'timeline') stopTimeline(); // playback only lives on the timeline tab
    root.querySelectorAll<HTMLElement>('[data-theme-toggle]').forEach((button) => button.onclick = () => setTheme(currentTheme() === 'dark' ? 'light' : 'dark'));
    root.querySelectorAll<HTMLElement>('[data-session]').forEach((el) => {
      const open = () => { openSession(+el.dataset.session); st.backTo = 'index'; st.backToCompare = null; st.pageTransition = 'forward'; writeRoute(false); render(); if (st.tab === 'timeline') centerTimelineSelection(true); };
      el.onclick = open;
      el.onkeydown = (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); open(); } };
    });
    // A flat row's attempt history opens natively, so nothing needs to re-render — but the state
    // has to learn about it, or the next render (a checkbox tick) rebuilds the group closed.
    root.querySelectorAll<HTMLElement>('[data-retry-toggle]').forEach((el) => {
      el.ontoggle = () => {
        const key = retryOpenKey(Number(el.dataset.retryToggle));
        st.idxOpen = (el as HTMLDetailsElement).open
          ? (st.idxOpen.indexOf(key) >= 0 ? st.idxOpen : [...st.idxOpen, key])
          : st.idxOpen.filter((k) => k !== key);
      };
    });
    root.querySelectorAll<HTMLElement>('[data-cell-toggle]').forEach((chev) => {
      const key = chev.dataset.cellToggle;
      chev.onclick = () => {
        st.idxOpen = st.idxOpen.indexOf(key) >= 0 ? st.idxOpen.filter((k) => k !== key) : [...st.idxOpen, key];
        render();
      };
    });
    const exportRun = document.getElementById('exportrun');
    const exportMenu = root.querySelector<HTMLDetailsElement>('[data-export-menu]');
    const closeExportMenu = () => { if (exportMenu) exportMenu.open = false; };
    const copyLocalPrompt = document.getElementById('copylocalprompt');
    if (copyLocalPrompt) copyLocalPrompt.onclick = () => {
      const prompt = localRunAgentPrompt(D.meta);
      if (!prompt) return;
      try {
        navigator.clipboard.writeText(prompt);
        copyLocalPrompt.textContent = 'Copied local run prompt';
        setTimeout(() => { copyLocalPrompt.textContent = 'Copy local run prompt'; }, 1500);
        closeExportMenu();
      } catch (e) {}
    };
    if (exportRun) exportRun.onclick = () => {
      const name = fileSlug(D.meta && D.meta.title);
      exportReport([D], `trailblaze_run_${name}.html`, `${D.meta.title || 'Trailblaze run'} · Trailblaze run`);
      closeExportMenu();
    };
    const exportScreenshotsButton = document.getElementById('exportscreenshots');
    if (exportScreenshotsButton) exportScreenshotsButton.onclick = () => { exportScreenshots(D); closeExportMenu(); };
    const exportLogsButton = document.getElementById('exportlogs');
    if (exportLogsButton) exportLogsButton.onclick = () => { exportLogs(D); closeExportMenu(); };
    const perfettoButton = document.getElementById('openperfetto');
    if (perfettoButton) perfettoButton.onclick = () => {
      const session = D; // captured: the build below awaits, and the reader may navigate meanwhile
      const win = perfettoWindow();
      closeExportMenu();
      void openInPerfetto(win, async () => {
        await ensurePerfettoPayloads(session);
        return { lanes: [perfettoLaneForSession(session, runDeviceClassifier(session) || (session.meta || {}).device || 'device')], title: (session.meta || {}).title || 'Trailblaze run' };
      });
    };
    if (exportMenu) {
      exportMenu.addEventListener('focusout', (e) => { if (!exportMenu.contains(e.relatedTarget as Node | null)) exportMenu.open = false; });
      exportMenu.onkeydown = (e) => { if (e.key === 'Escape') { exportMenu.open = false; exportMenu.querySelector<HTMLElement>('summary')?.focus(); } };
    }
    const exportAll = document.getElementById('exportall');
    if (exportAll) exportAll.onclick = () => { exportReport(SESSIONS, 'trailblaze_runs.html', 'Trailblaze Report'); closeExportMenu(); };
    wireCopyLink(document.getElementById('copylink'), closeExportMenu);
    wireCopyLink(document.getElementById('copylinkrun'), closeExportMenu);
    root.querySelectorAll<HTMLSelectElement>('select[data-index-table]').forEach((select) => {
      select.onchange = () => {
        const key = select.dataset.indexTable;
        switch (key) {
          case 'device': indexTable.device = select.value; break;
          case 'outcome': indexTable.outcome = select.value; break;
          case 'group': st.runGroup = select.value; break;
        }
        writeRoute(true);
        render(true);
        root.querySelector<HTMLElement>('select[data-index-table="' + key + '"]')?.focus({ preventScroll: true });
      };
    });

    const changeIndexSort = (metric: string, column: string, cycle: boolean) => {
      const same = st.runSort === metric && indexTable.sortDevice === column;
      const clear = cycle && same && indexTable.reverse;
      st.runSort = clear ? 'original' : metric;
      indexTable.sortDevice = clear ? '' : column;
      indexTable.reverse = cycle && same && !clear;
      writeRoute(true);
      render(true);
      const focusTarget = cycle ? 'button[data-index-sort]' : 'summary[data-index-metric-trigger]';
      Array.from(root.querySelectorAll<HTMLElement>(focusTarget))
        .find((control) => control.dataset.sortDevice === column)?.focus({ preventScroll: true });
    };
    root.querySelectorAll<HTMLButtonElement>('button[data-index-sort]').forEach((button) => {
      button.onclick = () => changeIndexSort(button.dataset.indexSort, button.dataset.sortDevice, true);
    });
    root.querySelectorAll<HTMLDetailsElement>('.idxmetricpicker').forEach((picker) => {
      picker.addEventListener('focusout', (event) => {
        // Clicking a button can leave the summary with no related target in WebKit.
        if (event.relatedTarget && !picker.contains(event.relatedTarget as Node)) picker.open = false;
      });
      picker.onkeydown = (event) => {
        if (!picker.open) return;
        if (event.key === 'Escape') {
          event.preventDefault();
          picker.open = false;
          picker.querySelector<HTMLElement>('summary')?.focus({ preventScroll: true });
        } else if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
          event.preventDefault();
          const options = Array.from(picker.querySelectorAll('button'));
          const current = options.findIndex((option) => option === document.activeElement);
          const next = event.key === 'ArrowDown'
            ? (current + 1) % options.length
            : current <= 0 ? options.length - 1 : current - 1;
          options[next]?.focus({ preventScroll: true });
        }
      };
    });
    root.querySelectorAll<HTMLButtonElement>('button[data-index-sort-metric]').forEach((button) => {
      button.onclick = () => changeIndexSort(button.dataset.indexSortMetric, button.dataset.sortDevice, false);
    });
    const runSearch = document.getElementById('runsearch') as HTMLInputElement | null;
    const filterIndexRows = () => {
      const terms = st.runSearch.trim().toLowerCase().split(/\s+/).filter(Boolean);
      let shown = 0;
      root.querySelectorAll<HTMLElement>('[data-run-entry]').forEach((row) => {
        const match = terms.every((term) => String(row.dataset.search || '').indexOf(term) >= 0);
        row.hidden = !match;
        row.classList.toggle('firstmatch', match && shown === 0);
        if (match) shown++;
      });
      root.querySelectorAll<HTMLElement>('[data-index-section]').forEach((section) => {
        section.hidden = !Array.from(section.querySelectorAll<HTMLElement>('[data-run-entry]')).some((row) => !row.hidden);
      });
      const empty = document.getElementById('runempty');
      if (empty) empty.hidden = shown !== 0;
    };
    if (runSearch) {
      runSearch.oninput = () => { st.runSearch = runSearch.value; writeRoute(true); filterIndexRows(); };
      filterIndexRows();
    }
    // querySelectorAll, not querySelector: the loading view offers the same escape as a labelled
    // button in the body as well as the header's back arrow. Back returns to wherever the run was
    // opened FROM — the trail tab of the run whose lane cell opened it, Compare when a comparison
    // did, the run index otherwise. The trail return carries the run as well as the tab, because a
    // lane cell opens a DIFFERENT run than the one whose report the stage was on.
    root.querySelectorAll<HTMLElement>('[data-back]').forEach((backBtn) => { backBtn.onclick = () => {
      stopTimeline();
      const toTrail = st.backTo === 'trail' && st.backToTrail && SESSIONS[st.backToTrail.session] ? st.backToTrail : null;
      // openSession clears the stage's lane visibility and open tracks, because it normally means a
      // different trail. Coming BACK to the stage means the same one, so both ride along.
      if (toTrail) { openSession(toTrail.session); st.tab = toTrail.tab; st.trailLanesOff = toTrail.lanesOff; st.trailTracksOpen = toTrail.tracksOpen; }
      else if (st.view !== 'compare' && st.backTo === 'compare' && compareViewAvailable()) {
        st.view = 'compare';
        if (st.backToCompare) { st.trailLanesOff = st.backToCompare.lanesOff; st.trailTracksOpen = st.backToCompare.tracksOpen; }
      } else st.view = MULTI ? 'index' : 'detail';
      st.backTo = ''; st.backToTrail = null; st.backToCompare = null;
      st.pageTransition = 'back'; writeRoute(false); render(); window.scrollTo({ top: 0 });
    }; });
    // ── Picking runs to compare ──
    // The checkbox sits inside a row that is itself a click target, so activation must not bubble
    // into "open this run" — ticking a box and being thrown into a timeline is the whole failure
    // mode. Re-renders so the bar's count, its note, and every box's checked state stay in step.
    // The label as well as the input: a retry row's control lives inside its <summary>, and a click
    // that lands on the label's padding bubbles into the disclosure even though the input's own
    // click is stopped — ticking a box would also expand the attempt history.
    root.querySelectorAll<HTMLElement>('.idxpick').forEach((el) => {
      el.onclick = (e: any) => { if (e && e.stopPropagation) e.stopPropagation(); };
    });
    root.querySelectorAll<HTMLElement>('[data-pick]').forEach((el) => {
      el.onclick = (e: any) => { if (e && e.stopPropagation) e.stopPropagation(); };
      el.onchange = (e: any) => {
        if (e && e.stopPropagation) e.stopPropagation();
        const session = Number(el.dataset.pick);
        if (!Number.isInteger(session)) return;
        const at = st.pick.indexOf(session);
        if (at >= 0) st.pick.splice(at, 1); else st.pick.push(session);
        // Document order, so the lanes read the way the index does rather than in click order.
        st.pick.sort((a, b) => a - b);
        // Preserving: a bare render() rebuilds the index and drops both the page scroll and focus,
        // so ticking the fortieth run of a build would throw the reader back to the top.
        render(true);
      };
    });
    root.querySelectorAll<HTMLElement>('[data-pick-clear]').forEach((el) => el.onclick = () => { st.pick = []; render(true); });
    root.querySelectorAll<HTMLElement>('[data-pick-open]').forEach((el) => el.onclick = () => {
      const picked = st.pick.filter((i) => SESSIONS[i] && !isLinkOut(SESSIONS[i]));
      if (picked.length < 2) return;
      stopTimeline();
      st.trailLanesOff = {};
      st.trailStripZoom = null;
      st.trailPick = picked.slice();
      st.cmpBase = picked[0];
      st.cmpVs = picked[1];
      st.cmpTab = 'screens';
      st.cmpGapsOpen = {};
      clearSubstitutionNotice();
      resetEventNavigator();
      st.view = 'compare'; st.pageTransition = 'forward'; writeRoute(false);
      ensureScopeChunks(picked, pickToken(picked));
      render(); window.scrollTo({ top: 0 });
    });
    root.querySelectorAll<HTMLElement>('[data-index-compare]').forEach((el) => el.onclick = () => {
      const entering = !st.compareMode;
      st.compareMode = entering;
      if (!entering) st.pick = [];
      compareModeEntering = entering;
      render(true);
      compareModeEntering = false;
      root.querySelector<HTMLElement>('[data-index-compare]')?.focus({ preventScroll: true });
    });
    root.querySelectorAll<HTMLElement>('[data-goto-compare-trail]').forEach((el) => el.onclick = () => {
      const key = el.dataset.gotoCompareTrail || '';
      const runs = trailRuns(key).filter((i) => comparableRuns().indexOf(i) >= 0);
      if (runs.length < 2) return;
      stopTimeline();
      st.trailPick = runs;
      st.pick = runs.slice();
      st.compareMode = true;
      st.trailLanesOff = {};
      st.trailStripZoom = null;
      st.cmpBase = runs[0];
      st.cmpVs = runs[1];
      st.cmpTab = 'screens';
      clearSubstitutionNotice();
      resetEventNavigator();
      st.view = 'compare'; st.pageTransition = 'forward'; writeRoute(false);
      ensureScopeChunks(runs, pickToken(runs));
      render(); window.scrollTo({ top: 0 });
    });
    // ── Compare view controls ──
    // A re-render replaces the whole subtree, so the control that was just clicked is detached and
    // focus falls back to the document — a keyboard reader loses their place in the list. Re-focus
    // the control that took its place.
    const renderKeepingFocus = (attr: string, value: string) => {
      render(true);
      if (value.indexOf('"') >= 0) return;
      const next = root.querySelector<HTMLElement>(`[${attr}="${value}"]`);
      if (next && next.focus) next.focus();
    };
    root.querySelectorAll<HTMLElement>('[data-goto-compare]').forEach((el) => el.onclick = () => {
      const from = el.dataset.gotoCompare;
      if (from) {
        const base = Number(from);
        const partner = sameTrailComparePartner(base);
        if (partner == null) return;
        st.cmpBase = base;
        st.cmpVs = partner;
        const key = trailKey(SESSIONS[base]);
        const runs = key ? trailRuns(key).filter((i) => comparableRuns().indexOf(i) >= 0) : [base, partner];
        st.trailPick = runs.length >= 2 ? runs : [base, partner];
      } else {
        st.trailPick = [st.cmpBase, st.cmpVs];
      }
      st.pick = comparisonRuns().slice();
      st.compareMode = true;
      st.trailLanesOff = {};
      st.trailStripZoom = null;
      st.cmpTab = 'screens';
      clearSubstitutionNotice();
      resetEventNavigator();
      stopTimeline(); st.view = 'compare'; st.pageTransition = 'forward'; writeRoute(false); render(); window.scrollTo({ top: 0 });
    });
    root.querySelectorAll<HTMLElement>('[data-cmp-side][data-cmp-run]').forEach((el) => el.onclick = () => {
      const i = Number(el.dataset.cmpRun);
      if (comparableRuns().indexOf(i) < 0) return;
      // Picking the run the other side already holds would compare a run against itself, and the
      // pair-normalizer then substitutes a different partner when that URL is reopened — a shared
      // link showing a comparison nobody made. Hand the other side this side's run instead, which
      // is the swap the reader was reaching for.
      const onBase = el.dataset.cmpSide === 'base';
      if (i === (onBase ? st.cmpVs : st.cmpBase)) { if (onBase) st.cmpVs = st.cmpBase; else st.cmpBase = st.cmpVs; }
      if (onBase) st.cmpBase = i; else st.cmpVs = i;
      // Pair pickers edit the pair workspace. Do not retain runs from an earlier pair: doing so
      // silently turns a two-run comparison into an N-run stage and removes the pickers the reader
      // was using. The index selection flow is the deliberate way to enter an N-run comparison.
      st.trailPick = [st.cmpBase, st.cmpVs].sort((a, b) => a - b);
      // A zoomed stretch of one pair's strip means nothing on another pair's.
      st.trailStripZoom = null;
      // Gap positions are meaningless across pairs — the Nth gap of this diff is not the Nth gap
      // of the next one, so a stale open-set would expand arbitrary runs of the new diff.
      st.cmpGapsOpen = {};
      resetEventNavigator();
      writeRoute(true); render(true);
      root.querySelector<HTMLElement>(`[data-cmp-picker="${onBase ? 'base' : 'vs'}"] > summary`)?.focus({ preventScroll: true });
    });
    root.querySelectorAll<HTMLDetailsElement>('[data-cmp-picker]').forEach((menu) => {
      menu.addEventListener('focusout', (e) => { if (!menu.contains(e.relatedTarget as Node | null)) menu.open = false; });
      menu.onkeydown = (e) => { if (e.key === 'Escape') { menu.open = false; menu.querySelector<HTMLElement>('summary')?.focus(); } };
    });
    root.querySelectorAll<HTMLElement>('[data-cmp-swap]').forEach((el) => el.onclick = () => {
      const swap = st.cmpBase;
      st.cmpBase = st.cmpVs;
      st.cmpVs = swap;
      st.cmpGapsOpen = {};
      st.cmpEventPlace = 0;
      st.cmpEventsOpen = {};
      st.cmpStreamsOpen = {};
      st.cmpJumpAt = {};
      writeRoute(true); render(true);
      root.querySelector<HTMLElement>('[data-cmp-swap]')?.focus({ preventScroll: true });
    });
    root.querySelectorAll<HTMLElement>('[data-cmp-gap]').forEach((el) => el.onclick = () => {
      const k = Number(el.dataset.cmpGap);
      st.cmpGapsOpen[k] = !st.cmpGapsOpen[k];
      renderKeepingFocus('data-cmp-gap', String(k));
    });
    // An event row is a one-liner by default; opening it reveals that event's fields.
    root.querySelectorAll<HTMLElement>('[data-cmp-event]').forEach((el) => el.onclick = () => {
      const key = el.dataset.cmpEvent || '';
      st.cmpEventsOpen[key] = !st.cmpEventsOpen[key];
      renderKeepingFocus('data-cmp-event', key);
    });
    root.querySelectorAll<HTMLElement>('[data-cmp-tab]').forEach((el) => el.onclick = () => {
      const tab = el.dataset.cmpTab;
      if (['screens', 'replay', 'tools', 'events'].indexOf(tab) < 0 || tab === st.cmpTab) return;
      st.cmpTab = tab;
      writeRoute(false); render();
      window.scrollTo({ top: 0 });
      root.querySelector<HTMLElement>(`[data-cmp-tab="${tab}"]`)?.focus({ preventScroll: true });
    });
    // The master list keeps exactly one working set in the inspector. It never toggles back to an
    // implicit "all" mode: the inventory stays visible beside the focused payload.
    root.querySelectorAll<HTMLElement>('[data-cmp-stream]').forEach((el) => el.onclick = () => {
      const stream = el.dataset.cmpStream || '';
      if (!stream) return;
      st.cmpStream = stream;
      st.cmpEventPlace = 0;
      writeRoute(true);
      renderKeepingFocus('data-cmp-stream', stream);
    });
    root.querySelectorAll<HTMLElement>('[data-cmp-organize]').forEach((el) => el.onclick = () => {
      const mode = el.dataset.cmpOrganize === 'step' ? 'step' : 'stream';
      if (mode === st.cmpEventGroup) return;
      st.cmpEventGroup = mode;
      st.cmpEventStep = null;
      st.cmpEventPlace = 0;
      writeRoute(false);
      renderKeepingFocus('data-cmp-organize', mode);
    });
    root.querySelectorAll<HTMLElement>('[data-cmp-event-step]').forEach((el) => el.onclick = () => {
      const step = el.dataset.cmpEventStep || '';
      if (!step) return;
      st.cmpEventStep = step;
      st.cmpEventPlace = 0;
      writeRoute(true);
      renderKeepingFocus('data-cmp-event-step', step);
    });
    root.querySelectorAll<HTMLSelectElement>('[data-cmp-step-stream]').forEach((select) => select.onchange = () => {
      st.cmpStream = select.value || null;
      st.cmpEventPlace = 0;
      writeRoute(true); render(true);
      root.querySelector<HTMLSelectElement>('[data-cmp-step-stream]')?.focus({ preventScroll: true });
    });
    root.querySelectorAll<HTMLElement>('[data-cmp-place-action]').forEach((el) => el.onclick = () => {
      const total = Math.max(1, Number(el.dataset.cmpPlaceTotal) || 1);
      const current = ((st.cmpEventPlace % total) + total) % total;
      st.cmpEventPlace = (current + (el.dataset.cmpPlaceAction === 'prev' ? -1 : 1) + total) % total;
      writeRoute(true);
      renderKeepingFocus('data-cmp-place-action', el.dataset.cmpPlaceAction || 'next');
    });
    root.querySelectorAll<HTMLElement>('[data-cmp-full]').forEach((el) => el.onclick = () => {
      const scope = el.dataset.cmpFull || '';
      if (!scope) return;
      st.cmpStreamsOpen[scope] = !st.cmpStreamsOpen[scope];
      renderKeepingFocus('data-cmp-full', scope);
    });
    root.querySelectorAll<HTMLElement>('[data-cmp-event-all]').forEach((el) => el.onclick = () => {
      st.cmpEventDiffOnly = !st.cmpEventDiffOnly;
      st.cmpEventPlace = 0;
      writeRoute(false); render(true);
      root.querySelector<HTMLElement>('[data-cmp-event-all]')?.focus({ preventScroll: true });
    });
    root.querySelectorAll<HTMLInputElement>('[data-cmp-event-search]').forEach((input) => input.oninput = () => {
      const caret = input.selectionStart == null ? input.value.length : input.selectionStart;
      st.cmpEventSearch = input.value;
      st.cmpEventPlace = 0;
      writeRoute(true); render(true);
      const replacement = root.querySelector<HTMLInputElement>('[data-cmp-event-search]');
      if (replacement) {
        replacement.focus({ preventScroll: true });
        replacement.setSelectionRange(caret, caret);
      }
    });
    // The diff overlay is a generated data URL, not a shots-map frame, so the gallery pass above
    // can't wire it — zoom it directly.
    root.querySelectorAll<HTMLElement>('[data-cmp-diff]').forEach((el) => el.onclick = () => {
      const entry = cmpSceneDiffs.get(el.dataset.cmpDiff);
      if (entry && entry.state === 'done') openZoom(entry.src, '');
    });
    root.querySelectorAll<HTMLElement>('[data-cmp-open]').forEach((el) => el.onclick = () => {
      const parts = String(el.dataset.cmpOpen || '').split(':');
      const si = Number(parts[0]);
      const step = Number(parts[1]);
      if (!Number.isFinite(si) || si < 0 || si >= SESSIONS.length) return;
      stopTimeline();
      const stage = { lanesOff: st.trailLanesOff, tracksOpen: st.trailTracksOpen };
      openSession(si);
      if (Number.isFinite(step) && (SESSIONS[si].trace || []).some((t) => t.i === step)) { st.step = step; revealTimelineStep(step); }
      st.backTo = 'compare'; st.backToCompare = stage;
      st.pageTransition = 'forward'; writeRoute(false); render(); window.scrollTo({ top: 0 });
    });
    wireTrailReplay();
    const perfettoTrail = document.getElementById('openperfetto-trail');
    if (perfettoTrail) perfettoTrail.onclick = () => {
      const win = perfettoWindow();
      const snapshot = snapshotTrailForPerfetto(); // captured: the view may change while the payloads inflate
      void openInPerfetto(win, async () => {
        await Promise.all(snapshot.sessions.map((s) => ensurePerfettoPayloads(s)));
        return perfettoLanesForTrail(snapshot);
      });
    };
    const trailAllToggle = document.getElementById('trailall');
    if (trailAllToggle) trailAllToggle.onclick = () => {
      st.trailAll = !st.trailAll;
      st.trailRowsOpen = {}; // the global switch resets per-row exceptions, so it reads as absolute
      writeRoute(true); render(true);
      document.getElementById('trailall')?.focus({ preventScroll: true });
    };
    const trailAlignToggle = document.getElementById('trailalign');
    if (trailAlignToggle) trailAlignToggle.onclick = () => {
      st.trailAlign = st.trailAlign === 'step' ? 'clock' : 'step';
      // The playhead's instant means something different on each clock, so it reopens where the
      // first device has something on screen rather than at a translated-nowhere.
      stopTrailReplay();
      st.trailT = -1;
      writeRoute(true); render(true);
      document.getElementById('trailalign')?.focus({ preventScroll: true });
    };
    root.querySelectorAll<HTMLElement>('[data-trail-row]').forEach((el) => el.onclick = () => {
      const num = +el.dataset.trailRow;
      st.trailRowsOpen[num] = !(num in st.trailRowsOpen ? st.trailRowsOpen[num] : st.trailAll);
      render(true);
      root.querySelector<HTMLElement>(`[data-trail-row="${num}"]`)?.focus({ preventScroll: true });
    });
    root.querySelectorAll<HTMLElement>('[data-trail-lane]').forEach((el) => el.onclick = () => {
      const session = +el.dataset.trailLane;
      const sel = trailSel();
      // Hiding the last shown lane is refused outright: the fallback below trailSel would silently
      // re-show everything, which reads as the click doing the opposite of what it says.
      if (!st.trailLanesOff[session] && sel.length === 1 && sel[0] === session) return;
      // On the wall clock the playhead is an instant and survives untouched. Aligned, the axis is
      // built from the shown lanes, so it is re-seated on the step the reader was watching.
      keepAlignedPlace(() => {
        if (st.trailLanesOff[session]) delete st.trailLanesOff[session]; else st.trailLanesOff[session] = true;
      });
      // Lane positions shift, so replay's followed lane lets go.
      st.trailLane = null;
      render(true);
      root.querySelector<HTMLElement>(`[data-trail-lane="${session}"]`)?.focus({ preventScroll: true });
    });
    root.querySelectorAll<HTMLElement>('[data-trail-open]').forEach((el) => el.onclick = () => {
      const [lane, headerId] = String(el.dataset.trailOpen).split(':').map(Number);
      if (!SESSIONS[lane]) return;
      const fromCompare = st.view === 'compare';
      // Captured before openSession replaces both: a lane cell opens a DIFFERENT run than the one
      // whose report the stage was on, so Back has to name the run as well as the projection.
      const fromTrail = onTrailTab() ? { session: st.session, tab: st.tab, lanesOff: st.trailLanesOff, tracksOpen: st.trailTracksOpen } : null;
      // Compare's Replay keeps its lanes and tracks in the same fields, so Back to it carries them too.
      const stage = { lanesOff: st.trailLanesOff, tracksOpen: st.trailTracksOpen };
      openSession(lane);
      st.backTo = fromCompare ? 'compare' : 'trail';
      st.backToTrail = fromTrail;
      st.backToCompare = fromCompare ? stage : null;
      st.step = headerId; st.kid = null; st.tab = 'timeline';
      revealTimelineStep(st.step);
      st.pageTransition = 'forward';
      writeRoute(false); render(); centerTimelineSelection(true);
    });
    root.querySelectorAll<HTMLElement>('[data-tab]').forEach((b) => b.onclick = () => {
      // Whichever playback was running belongs to the tab being left. (wire() stops the replay
      // loop on every pass, so only the timeline's own player needs saying here.)
      stopTimeline();
      st.tab = b.dataset.tab;
      // `at` is the position of the tab that wrote it; re-entering a mounted tab resumes its own.
      st.tabAt = null;
      // A chunked report's other lanes may still be streaming in, so the stage is requested here
      // and the loading shell holds the tab.
      if (TRAIL_TABS.indexOf(st.tab) >= 0) { ensureScopeChunks(detailTrailScope(), detailTrailToken()); }
      writeRoute(false); render(); if (st.tab === 'timeline') centerTimelineSelection(true);
    });
    root.querySelectorAll<HTMLElement>('[data-failure-step]').forEach((button) => button.onclick = () => {
      const at = D.trace.findIndex((trace) => trace.i === +button.dataset.failureStep);
      if (at < 0) return;
      stopTimeline();
      st.step = D.trace[at].i;
      st.kid = null;
      revealTimelineStep(st.step);
      writeRoute(true);
      render(true);
      const reveal = () => {
        const panel = root.querySelector<HTMLElement>('.failurepanel');
        if (!panel || !panel.scrollIntoView) return;
        const reducedMotion = typeof matchMedia !== 'undefined' && matchMedia('(prefers-reduced-motion: reduce)').matches;
        panel.scrollIntoView({ block: 'center', behavior: reducedMotion ? 'auto' : 'smooth' });
      };
      if (typeof requestAnimationFrame === 'undefined') reveal();
      else requestAnimationFrame(() => requestAnimationFrame(reveal));
    });
    root.querySelectorAll<HTMLElement>('[data-selfheal-step]').forEach((button) => button.onclick = () => {
      const at = selectableTimelineIndexFor(+button.dataset.selfhealStep);
      if (at < 0) return;
      stopTimeline();
      st.step = D.trace[at].i;
      st.kid = null;
      revealTimelineStep(st.step);
      writeRoute(true);
      render(true);
      const reveal = () => {
        const panel = root.querySelector<HTMLElement>('.selfhealpanel');
        if (!panel || !panel.scrollIntoView) return;
        const reducedMotion = typeof matchMedia !== 'undefined' && matchMedia('(prefers-reduced-motion: reduce)').matches;
        panel.scrollIntoView({ block: 'center', behavior: reducedMotion ? 'auto' : 'smooth' });
      };
      if (typeof requestAnimationFrame === 'undefined') reveal();
      else requestAnimationFrame(() => requestAnimationFrame(reveal));
    });
    root.querySelectorAll<HTMLElement>('[data-step]').forEach((el) => {
      el.onpointerenter = (e) => previewTimelineSelection(+el.dataset.step, null, e);
      el.onpointerleave = clearTimelinePreview;
      el.onclick = (e) => {
        if (e) e.stopPropagation();
        if (el.focus) el.focus({ preventScroll: true });
        stopTimeline(); st.step = +el.dataset.step; st.kid = null; st.tlSeek = null; revealTimelineStep(st.step); writeRoute(true); render(true);
      };
    });
    // Highlight the activated per-request table row in place (no re-render — the lightbox opens
    // over an untouched table, and closing it leaves the reader at the highlighted row).
    const selectLlmRow = (i) => {
      st.llmSel = i;
      root.querySelectorAll<HTMLElement>('[data-llm]').forEach((el) => {
        const on = +el.dataset.llm === i;
        if (el.classList && el.classList.toggle) el.classList.toggle('sel', on);
        if (el.setAttribute && el.removeAttribute) { if (on) el.setAttribute('aria-current', 'true'); else el.removeAttribute('aria-current'); }
      });
    };
    root.querySelectorAll<HTMLElement>('[data-llm]').forEach((el) => {
      // A table row and its chat button share one path: highlight the row, open the transcript
      // lightbox (the tab's only detail surface).
      const open = () => { selectLlmRow(+el.dataset.llm); openTranscript(+el.dataset.llm, el); };
      el.onclick = open;
      // The rows are focusable via tabindex; <tr>s don't get implicit Enter/Space activation, so
      // wire it explicitly.
      el.onkeydown = (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); open(); } };
    });
    // Transcript triggers (timeline LLM rows + the LLM tab's table rows). stopPropagation so the
    // sibling row's own select/scrub handler doesn't also fire; the trigger element is passed as
    // the focus-return target for close. A trigger inside a data-llm table row also moves the
    // row highlight, same as activating the row itself.
    root.querySelectorAll<HTMLElement>('[data-tx]').forEach((el) => el.onclick = (e) => {
      if (e) e.stopPropagation();
      const row = el.closest ? el.closest('[data-llm]') as HTMLElement | null : null;
      if (row && row.dataset) selectLlmRow(+row.dataset.llm);
      openTranscript(+el.dataset.tx, el);
    });
    const lightboxMode = document.getElementById('lightboxmode');
    if (lightboxMode) lightboxMode.onclick = () => { st.lightboxAll = !st.lightboxAll; writeRoute(true); render(); };
    root.querySelectorAll<HTMLElement>('[data-gal-zoom]').forEach((el) => el.onclick = () => {
      st.lightboxZoom = Math.max(0, Math.min(GAL_ZOOM_SIZES.length - 1, st.lightboxZoom + +el.dataset.galZoom));
      render();
    });
    root.querySelectorAll<HTMLElement>('[data-tlkind]').forEach((el) => el.onclick = () => {
      const kind = el.dataset.tlkind;
      st.tlEventKinds = st.tlEventKinds.indexOf(kind) >= 0 ? st.tlEventKinds.filter((value) => value !== kind) : TIMELINE_EVENT_KINDS.filter((value) => value === kind || st.tlEventKinds.indexOf(value) >= 0);
      normalizeTimelineSelection();
      st.tlEventMenuOpen = true; st.tlMenuOpen = false; writeRoute(true); render(true);
    });
    root.querySelectorAll<HTMLElement>('[data-tlkinds]').forEach((el) => el.onclick = () => {
      st.tlEventKinds = el.dataset.tlkinds === 'all' ? allTimelineEventKinds() : [];
      normalizeTimelineSelection();
      st.tlEventMenuOpen = true; st.tlMenuOpen = false; writeRoute(true); render(true);
    });
    root.querySelectorAll<HTMLElement>('[data-tlstream]').forEach((el) => el.onclick = () => {
      const i = +el.dataset.tlstream; setTimelineStreams(st.tlStreams.indexOf(i) >= 0 ? st.tlStreams.filter((v) => v !== i) : [...st.tlStreams, i].sort((a, b) => a - b));
      st.tlMenuOpen = true; st.tlEventMenuOpen = false; writeRoute(true); render(true);
    });
    root.querySelectorAll<HTMLElement>('[data-tlstreams]').forEach((el) => el.onclick = () => {
      setTimelineStreams(el.dataset.tlstreams === 'all' ? (sessionEvents(D) || []).map((_, i) => i) : []);
      st.tlMenuOpen = true; st.tlEventMenuOpen = false; writeRoute(true); render(true);
    });
    root.querySelectorAll<HTMLElement>('.phasecontrol[data-phase]').forEach((control) => control.onclick = () => {
      const phase = control.dataset.phase;
      const open = control.getAttribute('aria-expanded') !== 'true';
      if (phase === 'setup') st.deviceSetupOpen = open;
      if (phase === 'trailhead') st.trailheadOpen = open;
      if (phase === 'trail') st.trailOpen = open;
      if (phase === 'teardown') st.teardownOpen = open;
      control.setAttribute('aria-expanded', String(open));
      const body = control.closest('.tlphase')?.querySelector<HTMLElement>('.tlphasebody');
      if (body) body.hidden = !open;
    });
    // A step header expands and collapses its own tool calls. Expanding also selects the step's
    // first tool call — skipping agent-reasoning rows and trailing terminal snapshots — so the
    // preview pane jumps to that screenshot, which is what the header click has always done.
    // Collapsing leaves the selection alone; there is nothing to look at in a closed step.
    root.querySelectorAll<HTMLElement>('[data-group]').forEach((control) => {
      control.onpointerenter = (e) => previewTimelineGroup(+control.dataset.group, e);
      control.onpointerleave = clearTimelinePreview;
      control.onclick = () => {
        const headerId = +control.dataset.group;
        const open = control.getAttribute('aria-expanded') !== 'true';
        st.stepsOpen[headerId] = open;
        const at = D.trace.findIndex((t) => t.i === headerId);
        let nextIndex = -1;
        if (open && at >= 0) {
          for (let j = at + 1; j < D.trace.length && !D.trace[j].objective; j++) {
            if (!D.trace[j].terminal && !isLlmTurn(D.trace[j])) { nextIndex = j; break; }
          }
        }
        if (nextIndex >= 0) { stopTimeline(); st.step = D.trace[nextIndex].i; st.kid = null; revealTimelineStep(st.step); }
        writeRoute(true); render(true);
      };
    });
    const eventSelect = root.querySelector<HTMLDetailsElement>('[data-eventselect]');
    const streamSelect = root.querySelector<HTMLDetailsElement>('[data-streamselect]');
    if (eventSelect) eventSelect.ontoggle = () => {
      st.tlEventMenuOpen = eventSelect.open;
      if (eventSelect.open && streamSelect) streamSelect.open = false;
    };
    if (streamSelect) streamSelect.ontoggle = () => {
      st.tlMenuOpen = streamSelect.open;
      if (streamSelect.open && eventSelect) eventSelect.open = false;
    };
    // Dismiss either timeline dropdown on a tap/click outside it. Assignment (not addEventListener)
    // means each re-render replaces the handler instead of stacking stale ones.
    document.onpointerdown = (e) => {
      const target = e.target as Node | null;
      if (eventSelect && eventSelect.open && !eventSelect.contains(target)) eventSelect.open = false;
      if (streamSelect && streamSelect.open && !streamSelect.contains(target)) streamSelect.open = false;
    };
    root.querySelectorAll<HTMLElement>('.timelineevent[data-lazykey]').forEach((el) => {
      el.onpointerenter = (e) => {
        const ev = tlEventByKey.get(el.dataset.lazykey);
        const axis = timelineAxis();
        const fraction = ev && ev.t != null ? axis.tsFrac(ev.t) : null;
        if (fraction != null) previewTimelineFraction(fraction, e, axis);
        else if (el.dataset.tleventStep != null) previewTimelineSelection(+el.dataset.tleventStep, null, e);
      };
      el.onpointerleave = clearTimelinePreview;
    });
    root.querySelectorAll<HTMLElement>('[data-yaml-step]').forEach((el) => el.onclick = () => {
      stopTimeline();
      st.step = +el.dataset.yamlStep;
      st.kid = null;
      st.tab = 'recording';
      revealTimelineStep(st.step);
      writeRoute(true);
      render(true);
    });
    root.querySelectorAll<HTMLElement>('[data-inspect]').forEach((el) => el.onclick = (e) => {
      if (e && e.stopPropagation) e.stopPropagation();
      openInspector(+el.dataset.inspect);
    });
    const previewInspect = root.querySelector<HTMLElement>('[data-preview-inspect]');
    if (previewInspect) previewInspect.onclick = (e) => {
      if (e && e.stopPropagation) e.stopPropagation();
      if (previewInspect.dataset.inspect != null) openInspector(+previewInspect.dataset.inspect);
    };
    root.querySelectorAll<HTMLElement>('[data-lightbox-step]').forEach((el) => el.onclick = () => {
      stopTimeline();
      st.step = +el.dataset.lightboxStep;
      st.kid = el.dataset.lightboxKid != null ? +el.dataset.lightboxKid : null;
      st.tab = 'timeline';
      revealTimelineStep(st.step);
      writeRoute(true);
      render(true);
      centerTimelineSelection();
    });
    const galleryShots = Array.from(root.querySelectorAll<HTMLElement>('[data-shot]'));
    // `data-shot-run` names the session whose shots map resolves the frame — Compare's Screens
    // stage shows every lane's frames on one page, so the open session's map (D.shots) is the
    // fallback only.
    const galleryEntries = galleryShots.map((el) => {
      return {
        src: captureSrcIn(el.dataset.shotRun != null ? +el.dataset.shotRun : st.session, el.dataset.shot),
        token: el.dataset.shotToken,
        label: el.dataset.shotLabel,
        tool: el.dataset.shotTool,
        // Stamped where several devices share a page: Compare's Screens cells, and the Lightbox of a
        // multi-device session.
        device: el.dataset.shotDevice || undefined,
        clip: shotClipRefOf(el),
      };
    });
    // A render that replaced the cell playing its step leaves that element detached; free it.
    if (shotClipActive && shotClipActive.host.isConnected === false) stopShotClip();
    galleryShots.forEach((el, index) => {
      const entry = galleryEntries[index];
      wireShotClip(el);
      const image = el.querySelector?.('img') as HTMLImageElement | null;
      // Not draggable: a native image drag over a shell-hosted report reads as an archive drop.
      if (image) image.draggable = false;
      if (entry.src && image) {
        // Frames stream in over the network. Say which state a blank box is in — plenty of real
        // captures are near-white splash screens, so "still loading", "failed to load" and "the
        // screen really is white" are otherwise indistinguishable.
        const mark = (className: string) => { if (el.classList) { el.classList.remove('loading'); if (className) el.classList.add(className); } };
        if (el.classList) el.classList.add('loading');
        image.onload = () => mark('');
        image.onerror = () => mark('broken');
        image.src = entry.src;
        if (image.complete) mark('');
      }
      el.onclick = (e) => { if (e) e.stopPropagation(); if (entry.src) openZoom(entry.src, '', galleryEntries, index); };
    });
    // A nested one (a Lightbox still inside its cell) answers first; its cell must not act on the
    // same key too.
    root.querySelectorAll<HTMLElement>('[role="button"][tabindex="0"]').forEach((el) => el.onkeydown = (e) => {
      if (e.defaultPrevented) return;
      if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); el.click(); }
    });
    // The dispatch-list summary sits inside a selectable step row: without stopPropagation the
    // toggle would also select the step and re-render — so the open state lives in st.kidsOpen
    // and the render owns what the summary shows. `data-open` carries the effective state so the
    // first toggle flips from what the reader actually sees. Bound after the generic
    // role=button keydown pass above, which would otherwise overwrite this onkeydown (handler
    // assignment, not addEventListener) and let Enter/Space bubble into selecting the step.
    root.querySelectorAll<HTMLElement>('[data-kids]').forEach((el) => {
      const toggle = (e) => {
        if (e) { e.preventDefault(); e.stopPropagation(); }
        st.kidsOpen[+el.dataset.kids] = el.dataset.open !== '1';
        render(true);
      };
      el.onclick = toggle;
      el.onkeydown = (e) => { if (e && (e.key === 'Enter' || e.key === ' ')) toggle(e); };
    });
    // A folded child dispatch: select the row AND that dispatch, so the pane previews its own
    // frame and its args panel expands. Same stopPropagation + post-generic-keydown binding rules
    // as the dispatch-list summary above — the kid sits inside the selectable step row.
    root.querySelectorAll<HTMLElement>('[data-kidsel]').forEach((el) => {
      const activate = (e) => {
        if (e) { e.preventDefault(); e.stopPropagation(); }
        const [step, kid] = String(el.dataset.kidsel).split(':').map(Number);
        stopTimeline(); st.step = step; st.kid = kid; st.tlSeek = null; revealTimelineStep(st.step); writeRoute(true); render(true);
      };
      el.onpointerenter = (e) => {
        const [step, kid] = String(el.dataset.kidsel).split(':').map(Number);
        previewTimelineSelection(step, kid, e);
      };
      el.onpointerleave = (e) => {
        const parent = el.closest?.('[data-step]') as HTMLElement | null;
        const related = (e as PointerEvent | null)?.relatedTarget as Node | null;
        if (parent && related && parent.contains?.(related)) {
          previewTimelineSelection(+parent.dataset.step, null, e);
        } else {
          clearTimelinePreview();
        }
      };
      el.onclick = activate;
      el.onkeydown = (e) => { if (e && (e.key === 'Enter' || e.key === ' ')) activate(e); };
    });
    paintTimelinePane(!!tlVideo());
    const previewShot = root.querySelector<HTMLImageElement>('.preview .shot');
    if (previewShot && !previewShot.complete) previewShot.addEventListener('load', () => centerTimelineSelection(), { once: true });
    const prev = document.getElementById('prev'); const next = document.getElementById('next');
    if (prev) prev.onclick = () => { stopTimeline(); const target = adjacentSelectableIndex(selectedEntryIndex(), -1); if (target >= 0) gotoEntry(target); };
    if (next) next.onclick = () => { stopTimeline(); const target = adjacentSelectableIndex(selectedEntryIndex(), 1); if (target >= 0) gotoEntry(target); };
    const scrub = root.querySelector<HTMLElement>('[data-scrub]');
    const scrubHover = root.querySelector<HTMLElement>('[data-scrubhover]');
    const scrubHoverRange = root.querySelector<HTMLElement>('[data-scrubhover-range]');
    if (scrub && scrubHover) {
      const hoverAxis = timelineAxis();
      const hoverRanges = scrubTimelineModel(hoverAxis).ranges;
      const hoverStep = scrubHover.querySelector<HTMLElement>('[data-scrubhover-step]');
      const hoverKind = scrubHover.querySelector<HTMLElement>('[data-scrubhover-kind]');
      const hoverTime = scrubHover.querySelector<HTMLElement>('[data-scrubhover-time]');
      scrub.onpointermove = (e) => {
        const r = scrub.getBoundingClientRect();
        const pointerX = Math.min(r.width, Math.max(0, e.clientX - r.left));
        const f = pointerX / Math.max(1, r.width);
        // A drag paints its own instant (wireTimelineSeek); the hover preview would fight it.
        if (!timelineSeekDragging) { const at = scrubPointAt(hoverAxis, scrub, e.clientX); if (at.index >= 0) previewTimelineEntry(at.index, e); }
        const hoveredRange = scrubStepAtFraction(hoverRanges, f);
        const marker = (e.target as HTMLElement | null)?.closest?.('.scrubtick,.scrubstatusbox') as HTMLElement | null;
        const step = marker?.dataset.scrubStep || hoveredRange.token;
        const kind = marker?.dataset.scrubKind || '';
        if (scrubHoverRange) {
          scrubHoverRange.style.left = `${hoveredRange.start * 100}%`;
          scrubHoverRange.style.right = `${Math.max(0, 1 - hoveredRange.end) * 100}%`;
          scrubHoverRange.classList.add('visible');
          scrubHoverRange.setAttribute('aria-hidden', 'false');
        }
        if (hoverStep) {
          hoverStep.textContent = step;
          hoverStep.classList.toggle('scrubtooltiptrailhead', step === 'Trailhead');
        }
        if (hoverKind) {
          hoverKind.textContent = kind;
          hoverKind.classList.toggle('visible', !!kind);
        }
        if (hoverTime) hoverTime.textContent = fmtClock(hoverAxis.fracMs(f));
        const markerColor = marker ? getComputedStyle(marker).getPropertyValue('--tick-color') : '';
        scrubHover.style.setProperty('--tick-color', markerColor || 'var(--timeline-objective-mark)');
        scrubHover.classList.add('visible');
        scrubHover.setAttribute('aria-hidden', 'false');
        const tooltipRect = scrubHover.getBoundingClientRect();
        const stepRect = hoverStep?.getBoundingClientRect();
        const stepCenterOffset = stepRect
          ? stepRect.left - tooltipRect.left + stepRect.width / 2
          : tooltipRect.width / 2;
        const desiredLeft = pointerX - stepCenterOffset;
        const maxLeft = Math.max(0, r.width - tooltipRect.width);
        scrubHover.style.left = `${Math.min(maxLeft, Math.max(0, desiredLeft))}px`;
      };
      scrub.onpointerleave = () => {
        clearTimelinePreview();
        scrubHover.classList.remove('visible');
        scrubHover.setAttribute('aria-hidden', 'true');
        if (scrubHoverRange) {
          scrubHoverRange.classList.remove('visible');
          scrubHoverRange.setAttribute('aria-hidden', 'true');
        }
      };
    }
    if (scrub) wireTimelineSeek(scrub);
    wireTimelineTracks();
    if (scrub) scrub.onkeydown = (e) => {
      const p = selectedEntryIndex();
      const total = timelineEntries().length;
      const target = e.key === 'Home' ? adjacentSelectableIndex(-1, 1) : e.key === 'End' ? adjacentSelectableIndex(total, -1) : (e.key === 'ArrowUp' || e.key === 'ArrowLeft') ? adjacentSelectableIndex(p, -1) : (e.key === 'ArrowDown' || e.key === 'ArrowRight') ? adjacentSelectableIndex(p, 1) : -1;
      if (target >= 0 && target < total) { e.preventDefault(); e.stopPropagation(); gotoEntry(target); }
    };
    const tlplay = document.getElementById('tlplay');
    if (tlplay) tlplay.onclick = () => {
      if (timelinePlaybackStop) { endTimelinePlayback(); return; }
      if (!D.trace.length) return;
      // Restart from the top if parked at the end — unless a pause left a seek there to resume from.
      if (selectedEntryIndex() >= timelineEntries().length - 1 && tlSeekMs() == null) { st.step = D.trace[0].i; st.kid = null; }
      timelinePreview = null;
      st.playing = true;
      // Render the playing state (pause icon, selection) FIRST, then start the engine so it caches
      // paint targets from the fresh DOM — playback itself never re-renders.
      render(true);
      playTimeline();
    };
    // While playing, keep the advancing step in view in the step list.
    if (st.playing) { const selEl = root.querySelector('.step.sel'); if (selEl && selEl.scrollIntoView) selEl.scrollIntoView({ block: 'nearest' }); }
    wireTimelineShotZoom();
    wireClipMarkFrame();
    if (st.tab === 'video') wireVideo();
    if (st.tab === 'device') {
      wireLogFilter('dlpane', 'dlq', 'dlbar', 'dlcount');
      const logs = sessionDeviceLogs(D);
      root.querySelectorAll<HTMLElement>('[data-dlogdev]').forEach((b) => {
        b.onclick = () => {
          st.logDevice = (logs[Number(b.dataset.dlogdev)] || {}).key ?? null;
          render();
        };
      });
    }
    if (st.tab === 'strings') wireStrings(); else unmountStringCrops();
    if (st.tab === 'timeline') wireLazyTimelineBodies();
    const copycmd = document.getElementById('copycmd');
    if (copycmd) copycmd.onclick = () => { try { navigator.clipboard.writeText(D.meta.cmd); copycmd.textContent = 'Copied'; setTimeout(() => { copycmd.textContent = 'Copy'; }, 1500); } catch (e) {} };
    const wireCopyYaml = (id, text) => {
      const btn = document.getElementById(`copy-${id}`);
      if (btn) btn.onclick = () => { try { navigator.clipboard.writeText(text); btn.textContent = 'Copied'; setTimeout(() => { btn.textContent = 'Copy'; }, 1500); } catch (e) {} };
    };
    wireCopyYaml('original-yaml', D.originalYaml);
    wireCopyYaml('recorded-yaml', D.recordingYaml);
    wireCopyYaml('config-original', yamlRootSection(D.originalYaml, 'config'));
    wireCopyYaml('config-recorded', yamlRootSection(D.recordingYaml, 'config'));
  };

  // The Video tab's transport over the recording. The <video> element is the clock — it plays
  // itself, the scrubber and readout follow it — so there is no frame engine here. Speed
  // multiplies playbackRate in place, so an in-flight playback changes speed without restarting.
  const wireVideoClip = (vid: HTMLVideoElement, key: string) => {
    const seek = document.getElementById('vseek') as HTMLInputElement | null;
    const posEl = document.getElementById('vpos');
    const playBtn = document.getElementById('vplay');
    const speedBtn = document.getElementById('vspeed');
    const duration = () => (Number.isFinite(vid.duration) && vid.duration > 0 ? vid.duration : null);
    const paint = () => {
      const d = duration();
      if (posEl) posEl.textContent = `${vid.currentTime.toFixed(1)}s / ${d ? `${d.toFixed(1)}s` : '…'}`;
      if (seek && d) {
        const k = Math.round((vid.currentTime / d) * VCLIP_SEEK_STEPS);
        if (+seek.value !== k) seek.value = String(k);
      }
      if (playBtn) playBtn.textContent = vid.paused ? '▶ Play' : '⏸ Pause';
    };
    // Watched on the element too: a render can replace this <video> before its load fails, and a
    // detached element's error never reaches the fallback's window-level listener.
    watchClipElement(vid);
    vid.playbackRate = st.vSpeed;
    vid.onloadedmetadata = () => {
      const d = duration();
      if (d) clipDurations[key] = d;
      paint();
    };
    vid.ontimeupdate = paint;
    vid.onplay = paint;
    vid.onpause = paint;
    // A recording the browser can't decode must not leave a dead Play button under a "…" total.
    // Mark it and re-render: sessionClipAt then answers null for this recording, so the tab says it
    // could not play it (and drops out once no recording plays), and the timeline pane agrees.
    vid.onerror = () => {
      clipUnplayable[key] = true;
      render();
    };
    if (seek) seek.oninput = () => {
      const d = duration();
      if (!d) return;
      if (!vid.paused) vid.pause();
      vid.currentTime = (+seek.value / VCLIP_SEEK_STEPS) * d;
      paint();
    };
    if (playBtn) playBtn.onclick = () => {
      if (vid.paused) { const p = vid.play(); if (p && p.catch) p.catch(() => {}); } else vid.pause();
      paint();
    };
    if (speedBtn) speedBtn.onclick = () => {
      const speeds = [0.5, 1, 2, 4];
      st.vSpeed = speeds[(speeds.indexOf(st.vSpeed) + 1) % speeds.length];
      speedBtn.textContent = `${st.vSpeed}×`;
      vid.playbackRate = st.vSpeed;
    };
    paint();
  };

  // Drive the Video tab's transport when the tab rendered the recording.
  const wireVideo = () => {
    const vid = document.getElementById('vclip') as HTMLVideoElement | null;
    if (vid) wireVideoClip(vid, videoTabKey());
    const keys = sessionRecordingKeys(st.session);
    root.querySelectorAll<HTMLElement>('[data-vdev]').forEach((b) => {
      b.onclick = () => {
        st.vDevice = keys[Number(b.dataset.vdev)] ?? null;
        render();
      };
    });
  };

  // Global listeners are torn down before this run registers its own, so booting a second time into
  // the same document (the viewer shell loading another archive, in-app reuse) can't leave the
  // previous run's handlers live. They would still be bound to that run's own SESSIONS/st and render
  // it back into the shared #app — an arrow key would be handled by the stale closure first, which
  // also calls preventDefault, so the current run would never see it.
  if (disposeViewerGlobals) { disposeViewerGlobals(); disposeViewerGlobals = null; }

  const onKeydown = (e: KeyboardEvent) => {
    // The transcript dialog owns the keyboard while open (its own handler covers Escape and the
    // Tab trap); the timeline/zoom shortcuts below must not fire underneath an aria-modal dialog.
    if (txEl) { if (e.key === 'Escape') { e.preventDefault(); closeTranscript(true, true); } return; }
    if (inspectorEl) {
      if (e.key === 'Escape') { e.preventDefault(); closeInspector(true, true); }
      return; // the overlay is modal — timeline/zoom shortcuts stay inert underneath it
    }
    // The attachment dialog is modal too, and its body is a native <audio>/<video> player: Space and
    // the arrow keys belong to whichever control the reader focused, not to the timeline underneath,
    // which would preventDefault them and leave the player unresponsive.
    if (attachEl) { if (e.key === 'Escape') { e.preventDefault(); closeAttachment(); } return; }
    if (zoomEl) {
      if (zoomClipKey(e)) return;
      if (e.key === 'Escape') { e.preventDefault(); closeZoom(); }
      if (e.key === 'ArrowLeft') { e.preventDefault(); if (zoomMove) zoomMove(-1); }
      if (e.key === 'ArrowRight') { e.preventDefault(); if (zoomMove) zoomMove(1); }
      return;
    }
    if (e.defaultPrevented) return;
    const target = e.target as HTMLElement | null;
    // The replay transport answers from anywhere on the page, including while one of its own
    // buttons holds focus — arrowing between steps shouldn't depend on where the last click landed.
    // (The pane's own handler covers focus inside it and marks the event handled, so this doesn't
    // double-fire; the controls keep Space/Enter for themselves.)
    if (onTrailTab() && trailReplayKeys) {
      if (target && (target.isContentEditable || /^(INPUT|TEXTAREA|SELECT)$/.test(target.tagName))) return;
      const onControl = Boolean(target && target.closest && target.closest('button, [role="button"], a, summary'));
      if (onControl && (e.key === ' ' || e.key === 'Enter')) return;
      trailReplayKeys(e);
      return;
    }
    if (target && (target.isContentEditable || /^(INPUT|TEXTAREA|SELECT|BUTTON|SUMMARY|A)$/.test(target.tagName))) return;
    // Space toggles playback on the video tab too (parity with the legacy player's spacebar).
    if (st.view === 'detail' && st.tab === 'video' && e.key === ' ') { e.preventDefault(); const b = document.getElementById('vplay'); if (b) b.click(); return; }
    if (st.view !== 'detail' || st.tab !== 'timeline' || !D.trace.length) return;
    if (e.key === 'ArrowLeft' || e.key === 'ArrowUp') { stopTimeline(); const target = adjacentSelectableIndex(selectedEntryIndex(), -1); if (target >= 0) { e.preventDefault(); gotoEntry(target); } }
    if (e.key === 'ArrowRight' || e.key === 'ArrowDown') { stopTimeline(); const target = adjacentSelectableIndex(selectedEntryIndex(), 1); if (target >= 0) { e.preventDefault(); gotoEntry(target); } }
    if (e.key === ' ') { e.preventDefault(); const b = document.getElementById('tlplay'); if (b) b.click(); } // space toggles play/pause
  };
  const onPopstate = () => {
    const hadPushedDestination = Boolean(inspectorEl || txEl);
    closeInspector(); // history navigation replaces the view under the modal overlay
    const previousView = st.view;
    const restoreTimelineFocus = st.view === 'detail' && st.tab === 'timeline'
      && Boolean((document.activeElement as HTMLElement | null)?.closest?.('[data-step]'));
    // Navigating away closes the body-mounted dialogs: applyRoute's index branch never reaches
    // openSession, so without this a Back to the runs index re-renders the index with the modal
    // stranded over it — and an attachment left open goes on playing the previous run's audio
    // under a view it has nothing to do with.
    closeTranscript();
    closeAttachment();
    // The marker a lane cell left behind ("Back goes to the stage I came from") is consumed by
    // whichever route leaves the cell — the header's Back button OR the browser's — because
    // applyRoute re-opens the run, and openSession clears the lanes the reader had hidden and the
    // tracks they had opened.
    //
    // ARRIVING at the recorded stage is the whole test, and it has to be: a reader who drills in
    // and then moves around inside that run (a tab, a step) leaves history entries of their own,
    // so one browser Back lands short of the stage — on the same run, even, when the cell they
    // opened was their own lane's. Consuming the marker there would strand them: the header's
    // Back, one press from the stage, would send them to the index instead.
    const returning = st.backToTrail;
    const returningToCompare = st.backToCompare;
    applyRoute(true);
    // A chunked run's tab is applied only once its chunk lands, so the stage may still be reading
    // Timeline with the tab it is on its way to parked in the pending route.
    const arrivedTab = pendingDetailRoute ? pendingDetailRoute.tab : st.tab;
    if (returning && st.view === 'detail' && st.session === returning.session && arrivedTab === returning.tab) {
      st.trailLanesOff = returning.lanesOff;
      st.trailTracksOpen = returning.tracksOpen;
      st.backTo = ''; st.backToTrail = null;
    }
    // Compare's stage the same way: its route reopens the comparison, which shows every lane again.
    if (returningToCompare && st.view === 'compare') {
      st.trailLanesOff = returningToCompare.lanesOff;
      st.trailTracksOpen = returningToCompare.tracksOpen;
      st.backTo = ''; st.backToCompare = null;
    }
    if (st.view !== previousView) st.pageTransition = st.view === 'detail' ? 'forward' : 'back';
    render(hadPushedDestination);
    if (hadPushedDestination && !inspectorEl && !txEl) animateReportReturn();
    if (!hadPushedDestination && st.view === 'detail' && st.tab === 'timeline') centerTimelineSelection(true);
    if (restoreTimelineFocus && st.view === 'detail' && st.tab === 'timeline') {
      root.querySelector<HTMLElement>(`[data-step="${st.step}"]`)?.focus({ preventScroll: true });
    }
  };

  const dismissIndexMetricPicker = (event: PointerEvent) => {
    for (const picker of root.querySelectorAll<HTMLDetailsElement>('.idxmetricpicker[open]')) {
      if (!picker.contains(event.target as Node)) picker.open = false;
    }
  };
  document.addEventListener('pointerdown', dismissIndexMetricPicker);
  document.addEventListener('keydown', onKeydown);
  const canListenOnWindow = typeof window.addEventListener === 'function';
  if (canListenOnWindow) window.addEventListener('popstate', onPopstate);
  // Teardown must never break the boot that invokes it, so every step is guarded: the reduced DOMs
  // this bundle also runs against (in-app reuse, the fake-DOM harness in the tests) do not
  // necessarily implement removeEventListener, and a stale playback stopper closes over the previous
  // run's timers.
  disposeViewerGlobals = () => {
    // A mounted tab owns an animation loop, media and window listeners that would outlive the report.
    disposeTabMount();
    try { unmountStringCrops(); } catch (e) { /* stylesheet already gone */ }
    // A still from this boot's recordings that lands after it must not repaint over the next one.
    stringFramesRetired = true;
    stringFrames.clear();
    if (typeof document.removeEventListener === 'function') {
      document.removeEventListener('keydown', onKeydown);
      document.removeEventListener('pointerdown', dismissIndexMetricPicker);
    }
    if (canListenOnWindow && typeof window.removeEventListener === 'function') window.removeEventListener('popstate', onPopstate);
    if (disposeThemeListener) { try { disposeThemeListener(); } catch (e) { /* media query already gone */ } }
    // A timeline left playing would keep stepping the previous run's state into a replaced DOM.
    try { stopTimeline(); } catch (e) { /* previous run's timers are already gone */ }
    // The recording's mark-layer observer still holds the replaced report's <video>; a shell that
    // opens one archive after another would otherwise keep one observer per report alive.
    if (clipMarkFrameObserver) { clipMarkFrameObserver.disconnect(); clipMarkFrameObserver = null; }
    // The zoom overlay lives on document.body, not inside #app, so a caller that swaps the report out
    // (the shell clearing #app for the next archive) would otherwise leave it stranded over the new
    // one — and the next boot's Escape handler sees its own zoomEl as null, so it can't dismiss it.
    try { closeZoom(); } catch (e) { /* overlay's own nodes are already gone */ }
    // Same for the transcript dialog, the UI Inspector overlay, and the attachment dialog — all
    // three live on document.body. The attachment one also holds a media element playing out of the
    // previous report's bytes, so leaving it stranded keeps that audio going over the new run.
    try { closeTranscript(); } catch (e) { /* overlay's own nodes are already gone */ }
    try { closeInspector(); } catch (e) { /* overlay's own nodes are already gone */ }
    try { closeAttachment(); } catch (e) { /* overlay's own nodes are already gone */ }
    // Object URLs this boot minted over its own recordings. A viewer shell loading one archive
    // after another would otherwise pin every previous report's video bytes for the page's life.
    // Only `blob:` values are ours to release — a linked clip's URL is cached here verbatim and
    // belongs to whoever served it.
    try {
      Object.keys(clipUrlCache).forEach((key) => {
        const url = clipUrlCache[key];
        if (url && url.slice(0, 5) === 'blob:') {
          URL.revokeObjectURL(url);
          unregisterClipBytes(url);
        }
        delete clipUrlCache[key];
      });
      // The shell revokes an archive's URLs; the bytes registered for them are the viewer's to drop.
      registeredZipClipUrls.forEach((url) => unregisterClipBytes(url));
      registeredZipClipUrls.clear();
    } catch (e) { /* the URLs are already gone with the previous document */ }
  };

  // The live seam. A same-origin embedder (Trail Runner's run details) follows a run as it executes —
  // the live report document does it with the daemon's log stream — and pushes the grown payload in
  // through here. It exists because the alternative — booting the viewer again with a fresh payload —
  // resets `st`: the selected tab, the selected step, scroll offsets, which groups are expanded. A
  // run's records arrive several times a step, so that would yank the view out from under whoever is
  // reading it at exactly that rate.
  //
  // Two rules for callers, both load-bearing:
  //
  //  1. Push UNCOMPRESSED `events` / `deviceLog` / `network` / `llmMessages` / `hierarchies`, never
  //     their `*Gz` counterparts. The inflaters cache by session OBJECT and the accessors prefer the
  //     inline field, so an inline value is always read fresh, whereas a gz value would be inflated
  //     once on first use and then served from that cache forever — the reader would watch the
  //     timeline grow while the device log stayed frozen at its first push.
  //  2. Only push when something actually changed. `render` rebuilds the whole subtree, so a
  //     no-change push is pure cost, and on a long run it is cost paid on every update.
  if (typeof window !== 'undefined') {
    // This handle belongs to THIS boot. A document that boots the viewer more than once (the shell
    // does, once per archived run) leaves the module-scoped disposer pointing at the newest boot, so
    // a handle held from an earlier one would tear down its successor's listeners instead of its own.
    const ownDispose = disposeViewerGlobals;
    let torn = false;
    window.__TB_REPORT_LIVE__ = {
      // Merge a payload into the session at `sessionIndex` and re-render in place. Merging INTO the
      // existing object rather than replacing it is required, not incidental: `D` and the inflater
      // caches both hold that object by reference.
      //
      // A null or absent field is left alone rather than merged. A push carries what its producer
      // could assemble at that moment, so a side channel it merely failed to fetch this time (the
      // live document's `/events`, `/analytics`) arrives empty; merging that would blank a stream
      // the reader already has, and if no later push succeeds it would stay blank for good. A push
      // adds and replaces; it never clears.
      update(sessionIndex, payload) {
        // A push queued before teardown must not paint into a document this viewer no longer owns.
        if (torn) return;
        const i = Number(sessionIndex) || 0;
        const session = SESSIONS[i];
        if (!session || !payload) return;
        // Where the tail was before the merge, so the follow decision below can tell "parked at the
        // end" from "reading something earlier".
        const wasAtTail = session.trace && session.trace.length ? st.step === newestSelectableStep() : true;
        // A row's `i` is its POSITION in the derived trace, so a record that lands late and sorts
        // before the reader's selection renumbers it: same `st.step`, different step underneath.
        // Remember which row that number named, and put the selection back on it after the merge.
        const selectedKey = st.view === 'detail' && D === session && session.trace
          ? traceRowKey(session.trace[idxOf(st.step)])
          : null;
        // Positional LLM indexes can also move when an older request arrives late and the live
        // payload is rebuilt in timestamp order. Remember the open request by its stable trace id
        // before replacing the session arrays, then resolve its new index after the merge.
        const selectedLlmTraceId = txEl && D === session && session.llm && session.llm[txCallIndex]
          ? session.llm[txCallIndex].traceId
          : null;
        Object.keys(payload).forEach((key) => { if (payload[key] != null) session[key] = payload[key]; });
        // A push carrying the trace IS what hydration would have delivered, so the chunk it would
        // have come from is moot. A partial push is not: clearing the marker for one of those would
        // make hydrateSession short-circuit, the #tb-session-<i> chunk would never be parsed, and
        // that run would lose its trace, screenshots and side channels for the life of the document.
        if (payload.trace) unhydrated.delete(i);
        // Still unhydrated: remember what this push delivered, so the chunk that eventually parses
        // over the stub does not roll these fields back (see livePatched).
        if (unhydrated.has(i)) {
          const patch = livePatched.get(i) || {};
          Object.keys(payload).forEach((key) => { if (payload[key] != null) patch[key] = payload[key]; });
          livePatched.set(i, patch);
        }
        // A push for a run the reader is not looking at still has to repaint (the index counts its
        // steps and outcome), but it must not cost them their scroll position or focus.
        if (st.view !== 'detail' || D !== session) { render(true); return; }
        // Sticky follow: track the newest row for as long as the reader is parked on the newest row,
        // and stop the moment they select an earlier one. No flag to keep in sync — where the
        // selection sits IS the intent. Selecting the last row again resumes following, which is
        // what "watch the tail" means.
        let followed = false;
        let movedSelection = false;
        if (wasAtTail && session.trace && session.trace.length) {
          const tail = newestSelectableStep();
          if (tail != null && st.step !== tail) { st.step = tail; st.kid = null; followed = true; }
        } else if (selectedKey) {
          const moved = (session.trace || []).find((t) => traceRowKey(t) === selectedKey);
          if (moved && moved.i !== st.step) { st.step = moved.i; st.kid = null; movedSelection = true; }
        }
        let movedTranscript = false;
        if (selectedLlmTraceId) {
          const nextCallIndex = (session.llm || []).findIndex((call) => call.traceId === selectedLlmTraceId);
          if (nextCallIndex >= 0 && nextCallIndex !== txCallIndex) {
            txCallIndex = nextCallIndex;
            st.llmSel = nextCallIndex;
            const context = txCallContext(nextCallIndex);
            if (context.row) { st.step = context.row.i; st.kid = null; }
            txReturnSelector = st.tab === 'llm' ? `[data-llm="${nextCallIndex}"]` : `[data-tx="${nextCallIndex}"]`;
            movedTranscript = true;
          }
        }
        // The address bar is selection state here as everywhere else: leaving it behind would mean
        // reloading a running report lands on whatever step was newest minutes ago. Replace rather
        // than push, so following a run doesn't fill the reader's history with one entry per step.
        // A run in progress has failed nothing yet, so every step group defaults to collapsed.
        // Following the tail into a new step therefore has to open it, or the reader watches a
        // preview pane track a selection hidden behind a closed header.
        if (followed || movedSelection || movedTranscript) { revealTimelineStep(st.step); writeRoute(true); }
        render(true);
        // The pushed transcript is mounted outside #app. Refresh it explicitly so a running call's
        // tokens, status, objective context, and messages stay in sync with the live session while
        // retaining both the selected call and the reader's current header control focus.
        if (txEl && D === session && txCallIndex >= 0 && txCallIndex < D.llm.length) refreshTranscriptPanel(true, true);
        // Only scroll when the selection actually moved. render(true) already restored the reader's
        // scroll offset, and centering on a push that changed nothing they were looking at would
        // drag the timeline out from under them on every tick.
        if (followed && st.tab === 'timeline') centerTimelineSelection(false);
      },
      destroy() {
        torn = true;
        if (ownDispose) ownDispose();
        if (disposeViewerGlobals === ownDispose) disposeViewerGlobals = null;
      },
    };
  }

  viewerReady = true;
  if (openingTabSettles && st.view === 'detail' && openingTab() !== st.tab) { st.tab = openingTab(); writeRoute(true); }
  openingTabSettles = false;
  render();
  if (st.view === 'detail' && st.tab === 'timeline') centerTimelineSelection(true);

  // Autoplay is the LAST thing boot does: everything above (route, listeners, first render) is the
  // state it plays from.
  if (AUTOPLAY) whenDocumentComplete(startExportAutoplay);
}
