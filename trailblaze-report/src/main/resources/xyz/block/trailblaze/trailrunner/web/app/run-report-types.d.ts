// Ambient (global) types for the interactive run report's data contract — the `__TB_RUN_DATA__`
// payload shared by its three producers (the in-app Share button via share-export.jsx, the headless
// bun driver run-report-cli.ts, and RunReportGenerator.kt's input JSON) and its one consumer (the
// embedded viewer in run-report-viewer.ts).
//
// Deliberately still a GLOBAL declaration file (no import/export). The run-report modules could
// import these types now that they're real ES modules, but the contract is also referenced from
// run-report-cli.ts / run-report-events.ts (packaged, bun-executed sources in ../../../report/)
// and mirrored by the Trail Runner web app's plain-script/babel files, which cannot import —
// ambient interfaces keep one declaration serving every consumer with zero runtime footprint.
// Never packaged into the JAR (see build.gradle.kts).

/** The run header the viewer renders (title, badge, meta strip, error banner, rerun command). */
interface RunMeta {
  title?: string;
  /**
   * The run's own session id. Stable across regenerations, unlike a session's index in the
   * document, so a link from another report (`?view=compare&basesession=<sessionId>`) can name this run.
   */
  sessionId?: string;
  /** Badge class: passed | failed | cancelled | running | unknown (see RunReportGenerator.statusLabel). */
  status?: string;
  target?: string;
  /** Resolved package name (Android) / bundle id (iOS) of the app under test. */
  appId?: string;
  /** Display version of the app under test, e.g. "5.58.0.0 (67500009)". */
  appVersion?: string;
  device?: string;
  /** The device's specific compound classifier — `android-phone`, `ios-ipad`, `android-kiosk`. */
  deviceClassifier?: string;
  /** Human-readable device category, e.g. "phone" or "tablet" — the classifier minus its platform. */
  deviceType?: string;
  platform?: string;
  trailId?: string;
  /** The trail's `config.context`: what the case proves and the setup it assumes. Multi-line. */
  context?: string;
  trailSourceUrl?: string;
  steps?: number;
  ranAt?: string;
  duration?: string;
  durationMs?: number;
  /** Copyable rerun command for the Info tab. */
  cmd?: string;
  /** Failure reason shown as the header error banner. */
  error?: string;
  /** Machine-readable failure code lifted from the session's structured failure payload (`failureCodeOf`); rendered as a chip on the failure banner. */
  failureCode?: string;
  /**
   * Why the runner declined to run this trail — its resolved `config.skip:` reason. Present only on
   * a `status: 'skipped'` stub, which has no run behind it.
   *
   * Carried separately from [error] on purpose: a skip is not a failure, and the viewer styles and
   * sections the two differently. The results JSON does put the reason in `failure_reason` (the
   * field every consumer already reads as "why this row is not a plain pass"), so the generators
   * re-key it here when the outcome is SKIPPED.
   */
  skipReason?: string;
  /** True for *WithSelfHeal statuses — renders the separate self-heal marker badge. */
  selfHeal?: boolean;
  /** What the run's warning surveys found, for triage. A warning never changes [status]. */
  warnings?: RunWarning[];
  generatedAt?: string;
  /** CI build that produced the run, when the report was generated in CI. */
  buildUrl?: string;
  buildNumber?: string;
  /** Source revision that produced the run. */
  commitSha?: string;
  commitUrl?: string;
  branch?: string;
  /**
   * Consumer-injected key/values lifted from the trail's `config.metadata` (account ids, links,
   * team-specific context). Rendered as rows on the Info tab and searchable from the index. The
   * well-known key `owner` additionally renders as the run row's subtitle and powers the index's
   * "Owner" sort sections. A value is a string, a list, or a map, nested to any depth; lists render
   * comma-joined and maps as `key: value` pairs.
   */
  metadata?: Record<string, TrailMetadataValue>;
  /**
   * This run's evidence is NOT in the document carrying it — the session is a stub. Set by the
   * `generate-run-index` command on every row it emits, whether or not [reportUrl] came out with a
   * value: a stub with nowhere to point still has no payload to count, open, or price.
   */
  linkOut?: boolean;
  /**
   * URL of THIS run's own report, for a session whose evidence isn't in the document carrying it.
   * Set only by the `generate-run-index` command, which builds a matrix of runs whose payloads are
   * far too large to embed: the index's open controls become links to this URL instead of opening
   * an in-document detail view. Must be http(s) — the viewer refuses any other scheme. Absent when
   * the row had no session archive or the index was built without a viewer URL, which leaves the
   * cell inert rather than linked.
   */
  reportUrl?: string;
  /** This attempt supplies the test-case verdict in the producer's summary. */
  retainedResult?: boolean;
  /**
   * LLM call count and spend for a run whose payload isn't embedded (see [reportUrl]), precomputed
   * by the generator because there are no calls in the document to count. Null/absent renders as
   * unknown rather than zero.
   */
  llmCallCount?: number | null;
  llmCostUsd?: number | null;
  /** Legacy single-run payloads carried the YAML on meta; lifted onto the session by the builder. */
  recordingYaml?: string | null;
  /** Legacy-compatible transport for the authored trail before the run recorded concrete actions. */
  originalYaml?: string | null;
}

/** Report-time action overlay on a step's screenshot, in device-pixel coordinates (dw×dh). */
interface ActionMark {
  kind: "tap" | "swipe" | "assert";
  x?: number;
  y?: number;
  x1?: number;
  y1?: number;
  x2?: number;
  y2?: number;
  dw: number;
  dh: number;
  /** AssertCondition outcome; `false` renders the red full-screen border. */
  ok?: boolean;
  /** `false` for a not-visible assertion, whose point is only the screen's center. */
  visible?: false;
  /** The element a visibility assertion found, in device pixels, when the capture's tree had one
   * centered on its point. */
  box?: MarkBox;
}

interface MarkBox {
  left: number;
  top: number;
  right: number;
  bottom: number;
}

/** Session-start identity used to select authored recording legs, not to infer device frames. */
interface RecordingSelection {
  configuration?: string;
  classifiers?: string[];
}

/** A tool the outer tool delegated to (expandable child row). */
interface TraceChild {
  /** The recorded call was explicitly top-level, not a helper expansion. */
  topLevel?: boolean;
  /** Executed branch reported by a conditional wrapper, when recorded. */
  branch?: 'then' | 'else';
  /** Executed branches reported for flattened nested conditionals, in pre-order. */
  nestedBranches?: Array<'then' | 'else'>;
  label: string;
  tool: string;
  /** Human-readable reasoning from the LLM response that produced this dispatch. */
  note?: string | null;
  /** Summed execution time of the folded dispatches; null for a declared-but-never-logged dispatch. */
  ms?: number | null;
  /** Wall-clock ms this dispatch was logged at (the FIRST member's, for a ×N fold) — the run-clock
   * instant timeline playback schedules this interaction on. Null for a declared-but-never-logged
   * dispatch, or one whose log carried no timestamp. */
  ts?: number | null;
  /** `false` when the dispatch logged a failure. */
  ok?: boolean;
  /** The failed dispatch's error message (errorMessage or the JVM log's exceptionMessage); null when it passed or logged none. */
  err?: string | null;
  /** Machine-readable code from the failed dispatch's structured error payload (top-level string `code`); null when it passed or the payload carried none. */
  code?: string | null;
  /** The dispatch's result summary. Preserved independently from failures so a successful nested
   * interaction remains inspectable without opening its raw log. */
  result?: string | null;
  /** True when otherwise-identical folded dispatches returned different summaries. */
  resultVaries?: boolean;
  /** Consecutive identical dispatches folded into this child (×N); 1 when it ran once. */
  count?: number | null;
  /** Full tool call as trail-file YAML (`- toolName:` + indented args) — what the selected child
   * expands to, matching the WASM report's per-call YAML detail. Absent when the call had no args. */
  args?: string | null;
  /** Recorded variable names used by Theater, without raw argument values or display text. */
  variableRefs?: string[];
  /** An executed Android link-opening command; carries no target or raw argument values. */
  opensLink?: true;
  /** This dispatch's own captured frame (its log's, else the driver log in its span) — the
   * screenshot the preview pane shows when the child is selected. Absent when none was captured. */
  screenshotFile?: string | null;
  /** When this dispatch's frame was taken — see TraceStep.shotEndTs. */
  shotEndTs?: number | null;
  /** The captures in this dispatch's span that have no screenshot, by their stamped `captureId` —
   * how a screenshot-less capture's strings find this row. Absent when there are none. */
  captureIds?: string[];
  /** Tap/swipe/assert overlay for this dispatch's frame (see ActionMark). */
  mark?: ActionMark | null;
  /** The instant the driver drew `mark` (see TraceStep.markTs) — later than `ts` when the dispatch
   * waited before acting. Present ONLY when it is known and differs from `ts`; consumers fall back
   * to `ts`. */
  markTs?: number | null;
  /** The device binding a successful `switchDevice` dispatch handed the session over to. Absent on
   * every other dispatch and on a failed handover (which never moved the session). */
  switchTo?: string | null;
  /** Live Trail Runner detail source. Deliberately omitted from the slim shared-report payload. */
  _logs?: TrailblazeLogRecord[];
}

/** One timeline row after slimTraceForShare — the embedded shape the viewer renders. */
interface TraceStep {
  /** Session-start recording identity, carried once on the first extracted row. */
  recordingSelection?: RecordingSelection;
  /** The recorded call was explicitly top-level, not a helper expansion. */
  topLevel?: boolean;
  /** Executed branch reported by a conditional wrapper, when recorded. */
  branch?: 'then' | 'else';
  /** Executed branches reported for flattened nested conditionals, in pre-order. */
  nestedBranches?: Array<'then' | 'else'>;
  /** 1-based ordinal, stable across filtering (rows are looked up by `i`, not index). */
  i: number;
  label: string;
  tool: string;
  note: string | null;
  /** Duration in ms, summed across folded log records. */
  ms: number;
  /** Wall-clock epoch ms of the first folded record, or null when the log carried no timestamp. */
  ts: number | null;
  /** First row only: the owning session's verified terminal-status timestamp, on the normalized
   * host clock. A recording-free Theater can play through it; not an action or capture time. */
  sessionEndTs?: number;
  ok: boolean;
  err: string | null;
  screenshotFile: string | null;
  /** Every capture folded into this row that has no screenshot, by its stamped `captureId` (see
   * TraceChild.captureIds). Absent when there are none. */
  captureIds?: string[];
  /** True for top-level trail steps (ObjectiveStartLog) — starts a STEP group header. */
  objective: boolean;
  /** True when the objective is the trail's `trailhead:` (step 0) — rendered as TRAILHEAD, unnumbered. */
  trailhead: boolean;
  /** True for the "Teardown" objective: the trailhead's teardown after the trail. Never a step
   * of the trail, never its verdict. */
  teardown?: boolean;
  /** True for the run's device setup: the setup tool calls (`trailblaze run --setup`, a lane's
   * `execution.setupTools`) that run before the trailhead. Never a step of the trail; rendered
   * unnumbered, above the trailhead. */
  setup?: boolean;
  /** True when recorded actions for this authored objective failed and self-heal took over. */
  selfHeal?: boolean;
  /** Recorded tool that triggered self-heal, retained for the recovery summary. */
  selfHealTool?: string | null;
  /** Original recording failure, retained separately from the recovered objective outcome. */
  selfHealError?: string | null;
  /** True only on the recorded tool row whose failure triggered self-heal. */
  selfHealSource?: boolean;
  /** True for trailing non-action rows (final/failure snapshots, errors) — never a step's "first tool call". */
  terminal?: boolean;
  /**
   * True for the rows the run logs once it has finished — the final or failure screenshot and the
   * run's error — which follow any teardown but belong to the trail. A snapshot named during
   * teardown is terminal but not end-of-run.
   */
  endOfRun?: boolean;
  /** Fold count for repeated actions / polled assertions (rendered as ×N), or null. */
  count: number | null;
  mark: ActionMark | null;
  /**
   * The instant the folded driver action that supplied `screenshotFile` / `mark` actually ran.
   *
   * A tool log's own `ts` is timeBeforeExecution, so on a tool that resolved a selector before it
   * acted these can be seconds later than the row's start. Present ONLY when a folded action
   * supplied the cue and its instant differs from `ts`; consumers fall back to `ts`. Replay needs
   * them because it draws these cues over a synchronized recording, where the row's start is the
   * wrong moment.
   */
  shotTs?: number | null;
  markTs?: number | null;
  /**
   * When `screenshotFile` was actually taken: the end of the record that carries it (a driver
   * screenshots after its action completes, so `shotTs`/`ts` are up to that record's duration
   * early). What a step thumbnail's hover playback rests on. Absent when no record carries it.
   */
  shotEndTs?: number | null;
  /**
   * Full call content as trail-file YAML — a tool row's complete arguments (`- toolName:` +
   * indented args, the WASM report's toolToYaml shape) or a raw device action's full fields (the
   * untruncated assert condition). Rendered expanded under the SELECTED row, so what a step
   * tapped/validated is readable in full, not just the `tool` summary's crop. Absent when the
   * call carried nothing beyond its label.
   */
  args?: string | null;
  /** Recorded variable names used by Theater, without raw argument values or display text. */
  variableRefs?: string[];
  /** An executed Android link-opening command; carries no target or raw argument values. */
  opensLink?: true;
  /**
   * Index into the session's llm call list (extractLlmLogs order) for LLM-call rows — the link
   * that lets the timeline open this call's transcript/usage. Absent on every other row.
   */
  llm?: number | null;
  /** A decision-request row: rendered as its own event kind, never as an LLM call. */
  decision?: boolean;
  /**
   * Turn-level trace id shared by an LLM request and the tool/action rows it produced. `llm` is
   * the durable positional link; this id is a compatibility fallback for older report rows.
   */
  traceId?: string | null;
  /**
   * Device/viewport extent of this row's capture (the log's deviceWidth×deviceHeight) — the
   * coordinate space the screenshot shows. The UI Inspector anchors its bounds overlay and
   * hit-testing on it, because a web trailblazeNodeTree's own extent is page-relative and
   * polluted by off-viewport nodes. Present only on rows that carried a hierarchy.
   */
  viewport?: { w: number; h: number } | null;
  /** Composite-tool dispatch list (see toolChildren). Only present on rows that carry one. */
  children?: TraceChild[];
  /** A composite call's full argument list as preformatted `key=value` lines — unabridged, unlike
   * the `tool` summary's three-key crop. Only present on rows that carry children. */
  params?: string[] | null;
  /**
   * Binding name of the device this row acted on (`buyer`, `seller`, …) in a session that drove
   * several devices through `switchDevice` handovers. Stamped from a host-emitted log's
   * deviceName where one exists; otherwise derived by walking the handovers, which is sound
   * because execution is strictly sequential (see assignTraceDevices). Absent on single-device
   * sessions AND on a leading prefix the walk could not attribute — so absence means "no device
   * signal", never "the start device".
   */
  device?: string | null;
  /** The device binding a successful root `switchDevice` call handed the session over to.
   * Absent on every other row and on a failed root handover, even when a later folded child failed
   * or switched devices. */
  switchTo?: string | null;
}

/** Rows as extractTrace produces them, before slimTraceForShare strips extraction bookkeeping. */
interface RawTraceRow extends Partial<Omit<TraceStep, "children">> {
  label: string;
  children?: TraceChild[] | null;
  /** Raw view-hierarchy JSON captured with this row's log (viewHierarchyFiltered ||
   * trailblazeNodeTree || viewHierarchy). Lifted into SessionPayload.hierarchies at share time
   * (traceHierarchies); never embedded on the row itself. */
  viewHierarchy?: unknown;
  /** The capture id of the log that supplied a folded action row's viewHierarchy. */
  _shotCapture?: unknown;
  _logs?: unknown[];
  /** Tool rows only: the latest end of any tool in the row's batch — the host-clock span its driver cues are judged by. */
  _cueEnd?: number | null;
}

/** One parsed part of an LLM response: a tool call (with optional extracted reasoning) or text. */
interface LlmResponsePart {
  kind: "tool" | "text";
  tool?: string;
  args?: string | null;
  reasoning?: string | null;
  text?: string;
}

/**
 * Per-call input-token composition — what filled the request's context window. Small numbers
 * only, never the messages themselves: sourced from the runtime-computed LlmInputTokenBreakdown
 * stored on the request log when present, else re-estimated from the log's flattened messages at
 * extraction time (estimateLlmComp). Token values are estimates scaled so the categories sum to
 * the LLM-reported input total; `est` is that sum, which therefore equals the reported input total
 * by construction (why the LLM tab shows no estimate-total column).
 */
interface LlmComp {
  /** Estimated tokens per category. */
  system: number;
  user: number;
  tools: number;
  images: number;
  /** Item counts per category (messages / messages / tool descriptors / images). */
  systemCount: number;
  userCount: number;
  toolsCount: number;
  imagesCount: number;
  /** Sum of the four token categories — the estimated input total. */
  est: number;
}

/** One LLM call after slimLlmForShare — the embedded shape the LLM tab renders. */
interface LlmCall {
  model: string;
  /** Optional compatibility fallback shared with older timeline rows from this request. */
  traceId?: string | null;
  /**
   * Provider id (`TrailblazeLlmProvider.id`, e.g. "openai") that owns `model`, forming the
   * repo's canonical `<provider>/<model>` identity. Absent when the log carried no provider (older
   * payloads, modelName-only logs) — render the bare model id then, never a guessed prefix.
   */
  provider?: string | null;
  inputTokens: number | null;
  outputTokens: number | null;
  cacheReadTokens: number;
  totalCost: number | null;
  /** Input-side cost of this call (cache-discounted), when the log carried per-call costs. */
  promptCost: number | null;
  /** Output-side cost of this call, when the log carried per-call costs. */
  completionCost: number | null;
  /** USD saved by cached input reads vs full-rate input pricing (0 when nothing cached / no pricing). */
  cacheSavings: number;
  /** Input-token composition, or null when the log had neither a stored breakdown nor messages. */
  comp: LlmComp | null;
  durationMs: number;
  label: string;
  instructions: string | null;
  response: LlmResponsePart[];
  /**
   * `'decision'` for a decision request (TrailblazeDecisionRequestLog): typed questions answered
   * with probabilities rather than an LLM chat call. Absent on LLM calls.
   */
  kind?: "decision";
  /** For a decision request, the caller's one-line account of what it did with the answers. */
  outcome?: string | null;
  /** When the request started, epoch ms. Lets a decision be matched to the request it was asked inside. */
  startedAt?: number | null;
}

/** Rows as extractLlmLogs produces them (superset of LlmCall; messages move to LlmTranscripts at share time). */
interface RawLlmRow extends Omit<LlmCall, "response"> {
  messages?: unknown[];
  response?: LlmResponsePart[];
}

/** One transcript message: role + index into LlmTranscripts.texts (+ tool name on tool turns). */
interface LlmTranscriptMessage {
  role: string;
  /** Index into LlmTranscripts.texts (message texts are pooled — see extractLlmTranscripts). */
  t: number;
  toolName?: string | null;
}

/**
 * A session's full LLM chat transcripts, one message list per call, aligned by index with the slim
 * `llm` array. The conversation history accumulates across calls (call N repeats every earlier
 * turn verbatim), so message texts are pooled: `texts` holds each distinct text once and each
 * call's messages reference it by index. Image data URIs inside messages are replaced with a
 * placeholder at extraction time (screenshots are already embedded separately in the report).
 */
interface LlmTranscripts {
  texts: string[];
  calls: LlmTranscriptMessage[][];
}

/** One network.ndjson event, reduced to the fields the report reads. */
interface NetworkEvent {
  method: string;
  statusCode: number | null;
  durationMs: number | null;
  urlPath: string;
  phase: string;
  /** The trail phase the request started in (trailhead / trail / teardown); null or absent when unknown. */
  trailPhase?: string | null;
}

/** One generic session event: offset epoch ms (or null) + pre-truncated serialized data. */
interface SessionEvent {
  t: number | null;
  d: string;
  /** `"device"` when `t` is still on the device's clock (no measured offset to convert it with). */
  clock?: "device";
}

/** Tone accent for a formatted row or badge. */
type RowTone = "ok" | "warn" | "error";

/** Short status chip on a formatted row's summary line (e.g. "200", "142ms"). */
interface RowBadge {
  text: string;
  tone?: RowTone;
}

/** One key/value pair in a formatted row's summary strip. */
interface RowField {
  k: string;
  v: string;
  /**
   * Optional absolute http(s) URL; when present the viewer renders `v` as a link opening in a
   * new tab. Validated at embed time (`safeFieldHref` in run-report-events.ts) and re-checked by
   * the viewer before an anchor is emitted; anything non-http(s) is dropped, never rendered.
   */
  href?: string;
}

/**
 * One display row a stream formatter produced — the embedded, already-clamped shape the viewer
 * renders netlog-style (see run-report-events.ts for the clamping pass and EventStreamFormatter
 * for the author-side contract). Formatting is summary-line chrome only (label, badges, fields);
 * the expanded body is the raw payload itself.
 */
interface FormattedRow {
  t: number | null;
  /**
   * Where the row's interval ends, on the same clock as `t` — a request row's response — so the
   * Timeline's tracks draw it as a span rather than an instant. Absent for a row that is an instant.
   */
  endT?: number | null;
  label: string;
  tone?: RowTone;
  badges?: RowBadge[];
  fields?: RowField[];
  /**
   * Source payload(s) this row covers — JSON values, embedded compact. The viewer pretty-prints
   * them (recursively parsing JSON-in-string values) when the row is expanded. An entry past the
   * pathological-size backstop is embedded as a truncated string instead.
   */
  raw?: unknown[];
}

/** One decoded `events/` line handed to a stream formatter (full payload, pre-truncation). */
interface FormatterEntry {
  t: number | null;
  data: any;
  /**
   * The row the line describes itself with, as a derived stream writes it (`row` beside `data` in
   * the envelope). A stream whose every line carries one is shown as those rows when no formatter
   * claims it.
   */
  row?: FormatterRowInput;
  /** `"device"` when `t` is still on the device's clock (no measured offset to convert it with). */
  clock?: "device";
  /**
   * With `clock: "device"`, the stream whose device stamped `t`, when not the file's own: a derived
   * row in a multi-device session converts on the clock of the device it was derived from.
   */
  clockStream?: string;
  /**
   * The device-clock stamp the line carried — the event's own emit time — before `t` was moved onto
   * the host clock. Absent for a host-stamped line. Tells a formatter that `t` is when the event
   * happened, not when it arrived.
   */
  deviceT?: number;
  /** Trusted formatter presentation; never decoded from a session envelope. */
  stageOpenLabel?: string;
  stageObserved?: boolean;
}

/**
 * Author-side row shape returned by EventStreamFormatter.format: FormattedRow before the embed-time
 * clamp. Formatters describe the summary line only; `raw` carries the payload(s) the row covers.
 */
interface FormatterRowInput {
  t?: number | null;
  /** Optional end of the interval the row covers; kept only when it is after `t`. */
  endT?: number | null;
  label: string;
  tone?: RowTone;
  badges?: RowBadge[];
  fields?: RowField[];
  raw?: unknown[];
}

/**
 * Session-level context handed to EventStreamFormatter.format so a formatter can apply a report
 * size budget where full payloads aren't worth their bytes. `sessionPassed` is true only when the
 * session affirmatively passed — anything else (failed, cancelled, unknown, or a driver that
 * doesn't supply context) reads as not-passed, so failure evidence is never budgeted away. A
 * driver may also deliberately present a passed session as not-passed when the user opted out of
 * budgeting (`--full-report-payloads`) — see formatterContext in run-report-cli.ts.
 */
interface FormatterContext {
  sessionPassed: boolean;
}

/**
 * How a stream's lane behaves on the timeline, declared by whatever owns the stream (its formatter,
 * or a derived stream's `lane`), so the report never special-cases a stream by name.
 */
interface LaneOptions {
  /**
   * The lane's name. A formatter's applies to every stream it owns; one a `prefix.*` pattern matched
   * on a device suffix reads `<title> (<device>)`, so a pair session's lanes stay told apart.
   */
  title?: string;
  /** Open on the timeline until the reader hides it, rather than waiting in the "+" menu. */
  shown?: boolean;
  /** How same-instant bursts fold: `any` folds every burst (the default), `label` only runs of one label, `none` keeps every row. */
  fold?: 'any' | 'label' | 'none';
}

/**
 * The default export of an event-formatter module. RunReportGenerator discovers these on the JVM
 * classpath (xyz/block/trailblaze/report/event-formatters/*.formatter.ts|js), stages them beside
 * run-report-cli.ts, and the driver maps each `events/<name>.ndjson` stream to the first
 * formatter whose `streams` matches `name`. Formatters see the WHOLE decoded stream at once so
 * they can pair related events (e.g. a request with its response) into a single row.
 */
interface EventStreamFormatter {
  id: string;
  /** Stream names this formatter owns: exact names, or `prefix.*` wildcards. */
  streams: string[];
  /** Exact producer stream names that comparisons should present under one canonical name. */
  comparisonNames?: Record<string, string>;
  /**
   * Optional canonical payload projection used only by Compare. Return null when the formatter
   * cannot safely translate every entry; Timeline continues to render `format` rows unchanged.
   */
  comparisonValues?(entries: FormatterEntry[], ctx?: FormatterContext): unknown[] | null;
  /** Trusted, one-to-one data upgrade before generic extraction and row formatting. */
  normalizeEntry?(entry: FormatterEntry, ctx: FormatterContext): FormatterEntry;
  format(entries: FormatterEntry[], ctx?: FormatterContext): Array<FormatterRowInput | null | undefined>;
  /** How the lane of every stream this formatter owns behaves. Unset, the report's defaults apply. */
  lane?: LaneOptions;
}

/**
 * A media/file reference a producer embedded in an event payload — the decoded shape of the
 * framework's attachment primitive (Kotlin `AttachmentRef` in trailblaze-models; detected in TS by
 * `attachmentRefOf`/`findAttachmentRefs` in run-report-events.ts via its `"$attachment": true`
 * discriminator). `path` is session-relative; bytes are resolved per surface through
 * `SessionPayload.attachments`.
 */
interface AttachmentRef {
  path: string;
  mimeType: string;
  sizeBytes: number;
  label?: string | null;
}

/** An opt-in on a domain event's data, not an instruction to show ordinary attachments. */
interface StageMark {
  slot: string;
  attachment: AttachmentRef | null;
  note?: string;
}

/** A normalized mark on its original stream occurrence, before row formatting. */
interface StageOccurrence extends StageMark {
  t: number;
  index: number;
  openLabel?: string;
  observed?: boolean;
}

/** One `events/<name>.ndjson` producer stream, embedded in full. */
interface EventStream {
  name: string;
  /** Canonical comparison identity; ordinary Timeline rendering continues to use `name`. */
  comparisonName?: string;
  /** Formatter-owned values in the canonical comparison schema; never used by Timeline. */
  comparisonValues?: unknown[];
  /** Host-aligned marks in source order; absent for ordinary streams. */
  stage?: StageOccurrence[];
  total: number;
  truncated: boolean;
  events: SessionEvent[];
  /** Formatter-produced rows; when present the viewer renders these instead of `events`. */
  rows?: FormattedRow[] | null;
  /** The lane's name, when the stream names it (a derived stream's `title`). */
  title?: string;
  /** Open on the timeline until the reader hides it, as every derived stream is, or as its formatter asks. */
  shown?: boolean;
  /** How the lane folds same-instant bursts, as the stream's owner declares; unset, it folds every burst. */
  fold?: 'any' | 'label' | 'none';
  /**
   * Set only on a derived stream: the streams and logs its rows were derived from, as
   * `events/derived.json` records them. Empty when the session's manifest predates recording them.
   */
  derivedFrom?: string[];
  /** Set only on a derived stream: how long its code took to derive it, in ms, as `events/derived.json` records it. */
  deriveMs?: number;
}

/**
 * The session recording the report plays, with its capture window (see run-report-cli.ts
 * readVideo). Present only when capture produced a recording the report could carry; absent, the
 * timeline, the LLM transcript and the Video tab fall back to per-step screenshots.
 */
interface VideoInfo {
  /**
   * Wall-clock epoch ms of the recording's first frame, on the session-log clock. Lets the timeline
   * map a step's `ts` onto a position in the recording (see videoClipTimeAt).
   */
  startMs: number;
  /** Wall-clock epoch ms of the recording's last frame, on the same clock. */
  endMs: number;
  /** The recording itself; its `startMs`/`endMs` are this same window. */
  clip: VideoClipSource;
  /**
   * The configuration name of the device this recording shows (`seller`, `buyer`) when the session
   * drove more than one; absent for a single-device run, and for recordings made before capture
   * stamped it — which the viewer reads as "the device the trail started on".
   */
  device?: string | null;
  /** The device's instance id (`emulator-5560`), for readers that key on it rather than the name. */
  deviceId?: string | null;
  /**
   * The other displays' recordings in a multi-device session, one per companion device, in the
   * order capture listed them. The session's own `video` is the START device's recording, so
   * every single-recording reader keeps working; a device-aware surface (Trail Replay's device
   * lanes, the Video tab's picker) looks its lane up here by `device`.
   */
  companions?: VideoInfo[] | null;
}

/**
 * A playable recording embedded in the report. Unlike {@link VideoClip} — the archive loader's
 * object URL over bytes held for one page's lifetime — this is carried BY the document, so it
 * survives export and re-hosting.
 *
 * `startMs`/`endMs` are the recorder's wall-clock window on the session-log clock, not the
 * container's duration; the two differ by a beat or two, so mapping an instant to a media
 * position scales by duration/window rather than subtracting (see videoClipTimeAt).
 */
interface VideoClipSource {
  /**
   * `data:` URI of the clip, or the linked URL when the report references media instead of
   * embedding it. Reads as `''` in the embedded payload once buildMultiReportHtml has hoisted it
   * into the per-session inert `#tb-clip-<i>` chunk, so opening a report never parses video bytes
   * it isn't about to play.
   */
  uri: string;
  /** Container MIME (`video/webm` for an Android capture, `video/mp4` for iOS and web). */
  mime: string;
  startMs: number;
  endMs: number;
}

/**
 * A playable recording of the run, as the archive loader hands it over. Only the
 * archive loader produces one: `url` is an object URL over bytes held for this page's lifetime, so
 * it is deliberately absent from exported documents (a self-contained report cannot carry tens of
 * megabytes of base64, and an object URL means nothing in another page).
 *
 * `startMs`/`endMs` are the recorder's own wall-clock bookends (capture_metadata.json), which is
 * what puts the video on the same clock as the trace. They are NOT interchangeable with the
 * container's duration: the recorder's window routinely runs a few seconds longer than the file it
 * produced, so mapping an instant to a video position has to scale by duration/window rather than
 * subtract (see videoClipTimeAt).
 */
interface VideoClip {
  url: string;
  startMs: number;
  endMs: number;
  /** Container MIME type for the <source> element (video/mp4, video/webm). */
  mime: string;
  /** See VideoInfo.device. */
  device?: string | null;
}

/**
 * The Kotlin/JS selector-engine bundle (:trailblaze-selector-engine-js) as the report transports
 * it: `js` inline below the driver's threshold, `gz` (gzip+base64) above it — the same split as
 * every other side-channel (see packGz in run-report-cli.ts). buildMultiReportHtml embeds it ONCE
 * per document as the inert `#tb-selector-engine` JSON chunk, and only when a session carries
 * hierarchies; the viewer inflates + evaluates it on first inspector use, never on page load.
 */
interface SelectorEnginePayload {
  js?: string | null;
  gz?: string | null;
}

/**
 * One string off a screen capture, from the `visibleStrings` its capture log recorded. `bounds` is
 * absent when the driver has no viewport coordinates.
 */
interface VisibleStringEntry {
  text: string;
  source: string;
  ref?: string | null;
  /** Localization key or keys recorded with this text; absent for unmarked captures. */
  stringKey?: string | null;
  /** `[left, top, right, bottom]` in the capture's device coordinates (deviceWidth × deviceHeight). */
  bounds?: [number, number, number, number] | null;
  /** False when the element was in the tree but scrolled away or hidden when captured. */
  visible: boolean;
}

/**
 * One screen capture and the strings it showed, read off the capture's log record (see
 * report/run-report-visible-strings.ts). One per capture, in capture order.
 */
interface VisibleStringsScreen {
  /** Names the capture; opaque. The screenshot's filename when it has one, else the id its log was stamped with. */
  captureId: string;
  /** The screenshot's filename — the key into SessionPayload.shots. Absent when the capture has no screenshot. */
  screenshot?: string | null;
  /** The full reference the log recorded, when that was more than the filename (a farm URL). */
  captureUrl?: string | null;
  /** When the capture was taken, on the host clock the Timeline and the recording use. */
  timestamp?: string | null;
  action?: string | null;
  deviceWidth: number;
  deviceHeight: number;
  /** The Android capture lost part of its tree, so strings may be missing. */
  partialCapture?: boolean | null;
  strings: VisibleStringEntry[];
}

/** One finding of a warning survey (`warning: true`) on this run: see run-report-warnings.ts. */
interface RunWarning {
  /** The warning survey's id. */
  survey: string;
  /** The finding, as plain text. */
  summary: string;
}

/**
 * One span out of the session's `trace.json` — what `TrailblazeTracer` recorded in the host
 * process (the agent loop, each tool it dispatched, every HTTP call) and, when a device uploaded its
 * half, the driver's own operations. Chrome Trace "X" events, slimmed to what a timeline needs:
 * `ts`/`dur` are MICROseconds (epoch / elapsed); `tid` is the recording thread, which is what spans
 * nest by. Every payload assembler reads the file through run-report-trace-spans.ts (the bun
 * driver's readTraceFile, the zip viewer, the live document) and the report keeps it only for the
 * Perfetto export — the page's own timeline is built from the log records.
 */
interface TracerSpan {
  name: string;
  cat: string;
  ts: number;
  dur: number;
  tid: number;
  /**
   * The recording process. A run that starts while another is still recording shares its
   * `trace.json`, so two processes can both have a thread 92; the export keeps them apart by this.
   * Absent on payloads written before it was carried.
   */
  pid?: number;
  args?: Record<string, string> | null;
  /** OpenTelemetry span kind ("CLIENT", "SERVER", ...); absent means in-process work. */
  kind?: string | null;
  /**
   * `"device"` when a device's own wall clock stamped `ts` — that clock drifts from the host's by
   * whole seconds, so such spans are shown on their own threads and never nested into host spans.
   * Absent means the host clock.
   */
  clock?: string | null;
}

/**
 * A companion device's log in a multi-device session (`device-<name>.log`), carried like the start
 * device's: inline text below the driver's threshold, gzip+base64 above it.
 */
interface CompanionDeviceLog {
  /** The configuration name of the device (`buyer`). */
  device: string;
  deviceLog?: string | null;
  deviceLogGz?: string | null;
}

/** One run inside the embedded payload. */
interface SessionPayload {
  meta: RunMeta;
  trace: TraceStep[];
  llm: LlmCall[];
  /**
   * Index-chunk precomputes (chunked documents only): the run list's step / tool-call counts,
   * derived from the trace at build time (traceStepCount/traceToolCallCount) so the index renders
   * before any session chunk is hydrated. Absent on monolithic payloads, where the viewer derives
   * both from the trace directly.
   */
  stepCount?: number | null;
  toolCallCount?: number | null;
  /** screenshotFile → data: URI. */
  shots: Record<string, string>;
  recordingYaml: string | null;
  originalYaml: string | null;
  deviceLog?: string | null;
  /** gzip(deviceLog text) as base64 — used instead of `deviceLog` past the driver's inline
   * threshold; the viewer inflates it lazily via DecompressionStream. */
  deviceLogGz?: string | null;
  /** The configuration name of the device `deviceLog` came from, in a multi-device session. */
  deviceLogDevice?: string | null;
  /** The other devices' logs in a multi-device session, in capture order. Absent when there are none. */
  companionDeviceLogs?: CompanionDeviceLog[] | null;
  network?: NetworkEvent[] | null;
  /** gzip(JSON.stringify(NetworkEvent[])) as base64 — see deviceLogGz. */
  networkGz?: string | null;
  events?: EventStream[] | null;
  /** gzip(JSON.stringify(EventStream[])) as base64 — used instead of `events` past the driver's
   * inline threshold; the viewer inflates it lazily via DecompressionStream. */
  eventsGz?: string | null;
  /** In a linked-media report, where `eventsGz` lives instead: a script file beside the session's
   * screenshots that hands the same base64 payload to the viewer (see loadSidecarText). */
  eventsHref?: string | null;
  /** The session's `trace.json` spans (see TracerSpan), inline below the driver's threshold. */
  spans?: TracerSpan[] | null;
  /** gzip(JSON.stringify(TracerSpan[])) as base64 — see deviceLogGz. */
  spansGz?: string | null;
  /** Each screen capture's strings, read off its log record, for the Strings tab. */
  visibleStrings?: VisibleStringsScreen[] | null;
  /** Per-call LLM chat transcripts (see LlmTranscripts), inline below the driver's threshold. */
  llmMessages?: LlmTranscripts | null;
  /** gzip(JSON.stringify(LlmTranscripts)) as base64 — see deviceLogGz. */
  llmMessagesGz?: string | null;
  /** Per-step view-hierarchy snapshots for the UI Inspector, keyed by TraceStep.i (stringified).
   * Each value is the raw hierarchy JSON captured with that step's log. */
  hierarchies?: Record<string, unknown> | null;
  /** gzip(JSON.stringify(hierarchies)) as base64 — used instead of `hierarchies` past the
   * driver's inline threshold; the viewer inflates it lazily when an inspector is opened. */
  hierarchiesGz?: string | null;
  video?: VideoInfo | null;
  videoClip?: VideoClip | null;
  /**
   * Every recording the archive loader read for the session, start device first — `videoClip` is
   * `videoClips[0]`. Only a multi-device session has more than one. Runtime-only like `videoClip`,
   * and stripped from exported documents with it.
   */
  videoClips?: VideoClip[] | null;
  /**
   * Attachment bytes resolution: session-relative attachment path (AttachmentRef.path) → a URI the
   * lightbox can load. Producers fill it per surface: the bun driver embeds `data:` URIs under its
   * inline cap, the live daemon document links `/static/<sessionId>/<path>`, and the zip pipeline
   * creates object URLs over the archive's own bytes. A referenced path absent from this map
   * renders as "in the session bundle, not embedded". `blob:` values are runtime-only and are
   * stripped from exported documents, same as `videoClip`.
   */
  attachments?: Record<string, string> | null;
  /** Every stream `events/derived.json` lists, for Run details: rows, time taken, and why one failed. */
  derivedStreams?: DerivedStreamStatus[] | null;
}

/** One derived stream as the session's `events/derived.json` last recorded it. */
interface DerivedStreamStatus {
  name: string;
  title?: string;
  rows: number;
  /** How long its code took to derive it, in ms; absent when the manifest predates recording it. */
  ms?: number;
  /** Why it failed when last written; it then has no rows. */
  error?: string;
}

/** One run as callers hand it to buildMultiReportHtml, before the slim/normalize pass. */
interface SessionInput {
  meta?: RunMeta;
  trace?: RawTraceRow[];
  llmLogs?: RawLlmRow[];
  shots?: Record<string, string>;
  recordingYaml?: string | null;
  originalYaml?: string | null;
  deviceLog?: string | null;
  /** See SessionPayload.deviceLogGz. */
  deviceLogGz?: string | null;
  /** See SessionPayload.deviceLogDevice. */
  deviceLogDevice?: string | null;
  /** See SessionPayload.companionDeviceLogs. */
  companionDeviceLogs?: CompanionDeviceLog[] | null;
  network?: NetworkEvent[] | null;
  /** See SessionPayload.networkGz. */
  networkGz?: string | null;
  events?: EventStream[] | null;
  /** See SessionPayload.eventsGz. */
  eventsGz?: string | null;
  /** See SessionPayload.eventsHref. */
  eventsHref?: string | null;
  spans?: TracerSpan[] | null;
  /** See SessionPayload.spansGz. */
  spansGz?: string | null;
  /** See SessionPayload.visibleStrings. */
  visibleStrings?: VisibleStringsScreen[] | null;
  /** See SessionPayload.llmMessages. When neither transcript field is supplied, toSessionPayloads
   * derives the transcripts from `llmLogs` (the browser/zip paths); the bun driver supplies them
   * pre-packed instead. */
  llmMessages?: LlmTranscripts | null;
  /** See SessionPayload.llmMessagesGz. */
  llmMessagesGz?: string | null;
  /** See SessionPayload.hierarchies. When neither this nor hierarchiesGz is supplied,
   * toSessionPayloads lifts hierarchies off the trace rows itself. */
  hierarchies?: Record<string, unknown> | null;
  /** See SessionPayload.hierarchiesGz. */
  hierarchiesGz?: string | null;
  video?: VideoInfo | null;
  videoClip?: VideoClip | null;
  /** See SessionPayload.videoClips. */
  videoClips?: VideoClip[] | null;
  /** See SessionPayload.attachments. */
  attachments?: Record<string, string> | null;
  /** See SessionPayload.derivedStreams. */
  derivedStreams?: DerivedStreamStatus[] | null;
}

/**
 * The run payload the self-contained report embeds. Chunked documents (buildMultiReportHtml)
 * split it across inert JSON script elements: `#tb-index` (this shape, with each session reduced
 * to a stub of meta + per-call LLM token/cost summaries + stepCount/toolCallCount, and the
 * `eventsHref` of a session that links its event streams) is JSON.parsed
 * at boot, and each session's
 * full payload rides in its own `#tb-session-<i>` element, parsed into the stub when that run
 * opens. Fallback reads, in order: a monolithic `#tb-run-data` element (older exported files),
 * then `window.__TB_RUN_DATA__` (out-of-repo embedders that set the global directly instead of
 * shipping a JSON script element).
 */
interface ReportPayload {
  generatedAt: string;
  /**
   * Canonical URL where this report is hosted, baked in at generation time
   * (`trailblaze report --share-url …`). When set, the Copy-link affordances use it (with the
   * current route state grafted on) instead of the browser's address, and stay available even
   * when the document is opened from file:// or an embed.
   */
  shareUrl?: string;
  /**
   * A wider report on the same daemon that also holds this document's runs, when one exists.
   * Two kinds of page carry it: one scoped to a single session, which has nothing local to
   * Compare against and so offers Compare as a link into this report, naming its run by
   * `RunMeta.sessionId`; and an all-runs page the daemon capped, whose compare view offers it as
   * a retry when a link named a run that fell outside the cap.
   *
   * Absent for standalone files, which are the whole report, and absent whenever widening would
   * add nothing — so its presence is the only trustworthy answer to "is there more to see here".
   */
  allRunsUrl?: string;
  sessions: SessionPayload[];
  /** Pre-multi-session single-run shape, tolerated by the viewer for old exports. */
  meta?: RunMeta;
  trace?: TraceStep[];
  llm?: LlmCall[];
  shots?: Record<string, string>;
}

/** A raw Trailblaze log record as the daemon serves it (`class` discriminator + open fields). */
interface TrailblazeLogRecord {
  class?: string;
  [key: string]: any;
}

/**
 * The zip pipeline (`zip-report-core.js`), loaded as a classic script beside the viewer. Only the
 * members the shell calls are declared; the module's full surface is exercised from its own tests.
 */
interface ZipReportExports {
  buildSessionInputsFromZipBytes: (
    zipBytes: Uint8Array,
    options?: { render?: unknown; onStage?: (stage: string) => void; inflateRaw?: unknown; generatedAt?: string; sessionPath?: string },
  ) => Promise<{ sessions: SessionInput[]; generatedAt: string; zipBytes: number }>;
}

/**
 * The viewer's live-update seam, published by a booted viewer. A same-origin embedder polls the
 * daemon and merges each grown payload into the rendered session instead of rebooting, which would
 * reset the reader's tab, step and scroll. Callers must push the uncompressed fields, never `*Gz` —
 * see the seam's own contract in run-report-viewer.ts.
 */
interface ReportLiveHandle {
  update: (sessionIndex: number, payload: Partial<SessionPayload>) => void;
  destroy: () => void;
}

interface Window {
  __TB_RUN_DATA__?: ReportPayload;
  /** Set by run-report-viewer-boot; the viewer shell's handoff into the report once a payload is in place. */
  __TB_BOOT_REPORT__?: (options?: import('./run-report-tab-host').ReportHostOptions) => void;
  /** Published by a booted viewer for live embedders. */
  __TB_REPORT_LIVE__?: ReportLiveHandle;
  /** Published by zip-report-core.js. */
  TbZipReport?: ZipReportExports;
}

/** A config.metadata value: a string, an array, or an object, nested to any depth. */
type TrailMetadataValue = string | TrailMetadataValue[] | { [key: string]: TrailMetadataValue };
