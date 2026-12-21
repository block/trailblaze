// The viewer shell's loader: the chrome and load paths that turn a session archive into a rendered
// report IN THE SAME DOCUMENT, with no daemon and no backend. buildViewerShellHtml emits the markup
// this wires up (see run-report-html.ts) plus the two scripts it composes:
//
//   window.TbZipReport      — zip-report-core.js: archive bytes → per-session renderer inputs
//   window.__TB_BOOT_REPORT__ — boots the viewer once a payload is in place
//
// The log-derivation and payload-shaping functions come from ordinary imports, so they are bundled
// into THIS script rather than published on the window by the viewer bundle — that keeps them out of
// the bundle every exported report embeds, which never calls them.
//
// Three ways in, all client-side:
//   1. ?zip=<url-encoded archive URL> — a shareable permalink; also the deep-link carrier, since the
//      viewer's own route keys (tab/step/run) ride alongside it on the SAME url and it never strips
//      unknown params. `?zip=…&tab=lightbox` therefore opens straight on the Lightbox.
//   2. Paste a URL and press Render — navigates to form 1 rather than rendering in place, so the
//      address bar is always the permalink and the viewer is never re-entered mid-session. Enter
//      (and Add) line the URL up as a row instead, which is how several are assembled before any
//      of them renders; Render takes the field along with the list either way.
//   3. Drop .zip files on the page, or pick them — read locally, rendered in place. Nothing uploads,
//      and there is no URL to share, so Share stays disabled for these.
//
// All three feed ONE list of sources (see ArchiveSource), which is what makes several archives
// combinable at all: a URL can be added without rendering, a file can be dropped alongside it, and
// any row can be taken back out. A list of URLs still renders via form 1's permalink; a list holding
// any local file has no address, so it renders where it is.
//
// Rendering happens in place (window.__TB_RUN_DATA__ + the viewer's own boot), NOT into a child
// frame: an `about:srcdoc` frame inherits this document's origin anyway, so a frame bought no
// isolation while costing the viewer its URL — no deep links, no Copy link. Real isolation would
// mean a sandboxed frame with an opaque origin, which is a deliberate trade, not a default.

// Out-of-directory like run-report-core.ts's own import: the events module lives beside the bun
// driver (report/), and every surface must reach the SAME decode/detection implementation.
import { applyDerivedLanes, derivedStreamStatus, ATTACHMENT_MATERIALIZE_MAX_TOTAL_BYTES, ATTACHMENT_MIME, buildEventStream, collectStreamAttachmentRefs, isSafeSessionRelativePath, MAX_ATTACHMENTS_PER_SESSION, MAX_EVENT_STREAM_BYTES, MAX_EVENT_STREAMS_TOTAL_CHARS, rootNetworkStreamFiles } from '../../../report/run-report-events';
import { parseDeviceClockSync } from '../../../report/device-clock-sync';
import { MAX_TRACE_BYTES, slimTracerSpans } from '../../../report/run-report-trace-spans';
import { DERIVED_MANIFEST_PATH, MAX_DERIVED_MANIFEST_BYTES, MAX_SURVEYS_BYTES, SURVEYS_FILE, mergeRunWarnings, runWarningsFromDerivedStreams, runWarningsFromSurveys } from '../../../report/run-report-warnings';
import { extractVisibleStrings, visibleStringsShotFiles } from '../../../report/run-report-visible-strings';
import { extractLlmLogs, extractTrace, normalizedToHostClock, originalYamlFromLogs, toSessionPayloads, traceScreenshotFiles, captureFrameFiles } from './run-report-extract';
import type { ReportHostOptions } from './run-report-tab-host';
import { VIEWER_ROUTE_KEYS } from './run-report-route';

const ZIP_PARAM = 'zip';
const ANALYSIS_PARAM = 'analysis';

// The collaborator zip-report-core's resolveRenderer expects; field names match what it looks for.
// This shell embeds the viewer bundle alone, so a function the zip pipeline consults and this object
// omits has no window fallback to land on — it would surface only as a broken archive load. Exported
// so the pipeline's own tests derive through THIS object rather than a stub that can't go stale.
// The two attachment-policy values ride here for exactly that reason: the pipeline defines neither
// itself (run-report-events.ts is the single home), so an object without them materializes no
// attachment at all, silently.
export const REPORT_DERIVE = { extractTrace, extractLlmLogs, normalizedToHostClock, originalYamlFromLogs, traceScreenshotFiles, captureFrameFiles, buildEventStream, applyDerivedLanes, derivedStreamStatus, rootNetworkStreamFiles, parseDeviceClockSync, collectStreamAttachmentRefs, ATTACHMENT_MIME, MAX_ATTACHMENTS_PER_SESSION, ATTACHMENT_MATERIALIZE_MAX_TOTAL_BYTES, isSafeSessionRelativePath, MAX_EVENT_STREAM_BYTES, MAX_EVENT_STREAMS_TOTAL_CHARS, MAX_TRACE_BYTES, slimTracerSpans, MAX_SURVEYS_BYTES, SURVEYS_FILE, runWarningsFromSurveys, DERIVED_MANIFEST_PATH, MAX_DERIVED_MANIFEST_BYTES, runWarningsFromDerivedStreams, mergeRunWarnings, extractVisibleStrings, visibleStringsShotFiles };

// The permalink for one or more archive URLs — a repeated `zip` param, one per archive, so a link
// can carry the same trail's runs across several devices and render them as one report. Each value
// is percent-encoded as a single opaque string so an archive URL that carries its own query (a
// signed artifact URL's `jwt`, an S3 `key`) survives intact instead of its `&`s splitting into
// params of this page.
export function zipPermalink(pathname: string, archiveUrls: string[]): string {
  const urls = archiveUrls.map((url) => String(url || '').trim()).filter(Boolean);
  return `${pathname}?${urls.map((url) => `${ZIP_PARAM}=${encodeURIComponent(url)}`).join('&')}`;
}

// Archive URLs pasted as one string: whitespace/newline separated (URLs carry no whitespace — a
// list pasted out of a build log or a doc splits cleanly), tolerating a stray trailing comma.
export function splitArchiveUrls(raw: string): string[] {
  return String(raw || '').split(/[\s,]+/).map((url) => url.trim()).filter(Boolean);
}

/**
 * One archive the reader has lined up to render. The shell keeps a LIST of these rather than a
 * single field, because assembling a multi-archive report by editing one whitespace-separated
 * string is only workable for URLs — a local file has no text form at all, so before this there was
 * no way to combine two of them.
 *
 * A URL source can be shared (it becomes a `zip` param); a file source can only be read here.
 */
export type ArchiveSource = { url: string } | { name: string; file: ArchiveFile };

// What the loader needs of a dropped or picked archive: its bytes, plus the two properties that
// tell two same-named files apart. Structural rather than `File` so a test can stand one up, and
// narrower than `unknown` so a source that can't actually be read is a compile error here rather
// than a broken load in the browser.
export type ArchiveFile = { arrayBuffer(): Promise<ArrayBuffer>; size?: number; lastModified?: number };

const isUrlSource = (source: ArchiveSource): source is { url: string } => 'url' in source;

// What the reader sees for a source.
function sourceLabel(source: ArchiveSource): string {
  return isUrlSource(source) ? source.url : source.name;
}

// The identity two sources are deduped on. NOT the label: `session.zip` is what every archive off a
// CI artifact store is called, so two runs downloaded to different folders are the same name and
// different files — deduping those on the name is exactly the multi-archive case this list exists
// for, silently dropping one lane. Size and modified time are what the browser gives us to tell them
// apart without reading the bytes.
export function sourceKey(source: ArchiveSource): string {
  if (isUrlSource(source)) return `url:${source.url}`;
  const file = source.file;
  return `file:${source.name}:${(file && file.size) ?? ''}:${(file && file.lastModified) ?? ''}`;
}

// Appending pasted text to the list. One paste may carry several URLs (that is how a list out of a
// build log arrives), and a URL already on the list is not added twice — a second paste of the same
// address is a re-paste, not a request to render it twice.
export function addArchiveUrls(sources: ArchiveSource[], raw: string): ArchiveSource[] {
  return appendSources(sources, splitArchiveUrls(raw).map((url) => ({ url })));
}

// Appending sources of either kind — the shared primitive every entry point routes through, so the
// no-duplicates rule is stated once: a second paste of the same address, or a re-drop of the same
// file, is a repeat rather than a request to render that run twice.
export function appendSources(sources: ArchiveSource[], added: ArchiveSource[]): ArchiveSource[] {
  const next = sources.slice();
  const seen = new Set(next.map(sourceKey));
  added.forEach((source) => {
    const key = sourceKey(source);
    if (!sourceLabel(source) || seen.has(key)) return;
    seen.add(key);
    next.push(source);
  });
  return next;
}

// Taking one row back out, keyed on its position — the whole reason the list exists. Returns the
// list unchanged (same identity) for an index that names no row, so a stale button in markup the
// reader has already replaced can't truncate the list from the end.
export function removeSourceAt(sources: ArchiveSource[], at: number): ArchiveSource[] {
  if (!Number.isInteger(at) || at < 0 || at >= sources.length) return sources;
  return sources.filter((_, i) => i !== at);
}

// Whether a list has an address of its own. A list holding any local file does not — the bytes live
// on the reader's disk — which decides BOTH that it renders in place rather than navigating and that
// Share stays off. One predicate, because those two answers going out of step is exactly the bug
// worth preventing: a list that renders in place while advertising a link reproduces nothing.
export function sourcesShareable(sources: ArchiveSource[]): boolean {
  return sources.length > 0 && sources.every(isUrlSource);
}

// The shareable address for a list, or '' when there isn't one.
export function sourcesPermalink(pathname: string, sources: ArchiveSource[]): string {
  if (!sourcesShareable(sources)) return '';
  return zipPermalink(pathname, (sources as Array<{ url: string }>).map((source) => source.url));
}

/**
 * What pressing Render does with the list plus whatever is typed but not yet added. The fork is
 * stated here rather than inside the handler because it is the one decision that changes what the
 * button means: a list of URLs NAVIGATES to its own permalink, so the address bar is always the link
 * the reader could share and the viewer is booted once per document; a list holding a local file has
 * nowhere to navigate to, so it renders where it is.
 */
export type RenderPlan =
  | { kind: 'none' }
  | { kind: 'navigate'; href: string; sources: ArchiveSource[] }
  | { kind: 'here'; sources: ArchiveSource[] };

export function renderPlan(pathname: string, sources: ArchiveSource[], typed: string): RenderPlan {
  const staged = addArchiveUrls(sources, typed);
  if (!staged.length) return { kind: 'none' };
  const href = sourcesPermalink(pathname, staged);
  return href ? { kind: 'navigate', href, sources: staged } : { kind: 'here', sources: staged };
}

// What to say when the list changes. The rows are written far from the control that caused them —
// Add is in the bar, a drop can come from anywhere on the page — so a screen reader gets no signal
// from the change itself. A short delta, not the list: re-reading four surviving artifact URLs
// because a fifth was removed buries the one fact the reader asked for. '' means "say nothing".
export function listAnnouncement(before: number, after: number, asked = false): string {
  const lined = after === 1 ? '1 archive lined up' : `${after} archives lined up`;
  if (before !== after) {
    const moved = Math.abs(after - before);
    return `${after > before ? 'Added' : 'Removed'} ${moved} archive${moved === 1 ? '' : 's'}. ${lined}.`;
  }
  // Add pressed over an address already on the list: nothing moves on screen, so silence here is
  // indistinguishable from a control that doesn't work. `asked` is what tells the two apart — an
  // ordinary re-render of an unchanged list says nothing.
  return asked ? `Already lined up. ${lined}.` : '';
}

// Where focus goes after a chip is removed. Removing one destroys the button that had focus, which
// drops it to the document and strands a keyboard reader at the top of the page. It lands on the row
// that took the removed one's place — the last row, when the removed one was last — and -1 means the
// list is empty, so focus belongs back in the field. null is "not a removal": an ordinary re-render
// must leave focus wherever the reader put it.
export function focusIndexAfterRemoval(removedAt: number, remaining: number): number | null {
  if (!Number.isInteger(removedAt) || removedAt < 0) return null;
  return remaining > 0 ? Math.min(removedAt, remaining - 1) : -1;
}

// Full HTML escape: these strings carry reader-supplied content (a pasted URL, a file name off
// disk), so every special is escaped before it reaches innerHTML.
const escapeHtml = (s: unknown): string => String(s == null ? '' : s)
  .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
  .replace(/"/g, '&quot;').replace(/'/g, '&#39;');

// The lined-up list, as chips. Each carries the index it removes, so a row can be taken back out
// without retyping the rest — the thing a single whitespace-separated field could never offer.
export function sourceListHtml(sources: ArchiveSource[]): string {
  return sources.map((source, i) => {
    const label = sourceLabel(source);
    const kind = isUrlSource(source) ? 'url' : 'file';
    // A button announces its own name and nothing else, so a signed artifact URL would be read out
    // in full — hundreds of characters — every time a keyboard reader passed one. The position is
    // what identifies a URL row anyway, and the chip's own text still carries the address. A file
    // name is short and IS the only identity a dropped file has, so it stays.
    const remove = isUrlSource(source) ? `Remove archive ${i + 1} of ${sources.length}` : `Remove ${label}`;
    return `<span class="tb-shell-src tb-shell-src-${kind}" role="listitem" title="${escapeHtml(isUrlSource(source) ? label : `${label} — read from your machine`)}">`
      + `<span class="tb-shell-srcname">${escapeHtml(label)}</span>`
      + `<button class="tb-shell-srcx" type="button" data-tb-remove="${i}" aria-label="${escapeHtml(remove)}">×</button>`
      + `</span>`;
  }).join('');
}

// What the spinner says while a list loads. A URL is downloaded and a file is read, so a mixed list
// is neither — claiming "Downloading" over a list that is half local files describes work the page
// isn't doing, and a reader watching an offline load wonders what it is reaching for.
export function loadingMessage(sources: ArchiveSource[]): string {
  const many = sources.length > 1 ? `${sources.length} archives` : 'archive';
  if (sources.every(isUrlSource)) return `Downloading ${many}…`;
  if (!sources.some(isUrlSource)) return `Reading ${sources.length > 1 ? many : sourceLabel(sources[0])}…`;
  return `Loading ${many}…`;
}

// Whether the Render button can be pressed, and what it says. Counts what would ACTUALLY render —
// the list plus whatever is typed but not yet added — because the two disagree constantly: the
// primary documented path is "paste a URL, press Render", and a button gated on the list alone is
// dead at exactly that moment. A load in flight refuses the press for a different reason, and it is
// folded in here so the whole contract is one function: the button has three triggers (the list
// changing, the field being typed in, a load starting or ending) and any of them recomputing the
// state differently is a button that goes dead, or live, at the wrong moment.
export function renderButtonState(sources: ArchiveSource[], typed: string, loading = false): { disabled: boolean; label: string } {
  const staged = addArchiveUrls(sources, typed);
  return { disabled: loading || !staged.length, label: staged.length > 1 ? `Render ${staged.length} archives` : 'Render' };
}

// Every archive URL the address carries (`?zip=` may repeat — one report per device, one view).
export function zipParamsFrom(href: string): string[] {
  try { return new URL(String(href)).searchParams.getAll(ZIP_PARAM).map((url) => url.trim()).filter(Boolean); } catch (e) { return []; }
}

export type AnalysisParams = { url: string; problem: string };

// A structured-analysis deep link names a public JSON document plus either one problem set or
// `all`. Only HTTPS is accepted: these links are shared and opened by others and must not turn the
// hosted viewer into a reader for local files or browser-internal URLs.
export function analysisParamsFrom(href: string): AnalysisParams | null {
  try {
    const params = new URL(String(href)).searchParams;
    const url = String(params.get(ANALYSIS_PARAM) || '').trim();
    const problem = String(params.get('problem') || 'all').trim() || 'all';
    if (!url || new URL(url).protocol !== 'https:') return null;
    return { url, problem };
  } catch (e) { return null; }
}

type AnalysisEvidence = {
  id: string;
  kind: string;
  label: string;
  supports: string;
  source_run: string;
  source_subject?: { label: string; context: string };
  affected_run_keys: string[];
  locator?: string;
  availability: 'available' | 'unavailable';
  key: boolean;
  href?: string;
  preview_href?: string;
  timestamp_or_range?: string;
  text_description?: string;
  captured_at?: string;
  content_type?: string;
  source_revision?: string;
};
type AnalysisHistory = {
  id: string;
  relation: 'exact' | 'inferred';
  label: string;
  source_run?: string;
  occurred_at?: string;
  status?: string;
  reason?: string;
};
type AnalysisCodeFinding = {
  repository: string;
  examined_ref: string | null;
  comparison_ref?: string;
  kind: 'source_match' | 'candidate_change' | 'trail_definition' | 'no_match';
  summary: string;
  source_url: string | null;
  evidence_basis: string;
  relationship: 'direct_source_fact' | 'temporal_correlation' | 'hypothesis';
  what_would_confirm: string;
};
type AnalysisDiagnostic = {
  status: 'classified' | 'unavailable';
  label: string;
  primary_diagnosis?: string;
  intermittency?: 'OBSERVED' | 'NOT_ESTABLISHED';
  confidence?: number;
};
type AnalysisActionLink = {
  label: string;
  href: string;
};
type AnalysisSubject = {
  key: string;
  label: string;
  context: string;
  platform?: string;
  device?: string;
  diagnostic?: AnalysisDiagnostic;
  report_href?: string;
  status?: { tone: string; label: string };
};
type AnalysisProblem = {
  id: string;
  title: string;
  status: { tone: string; label: string };
  confidence: string;
  attention_summary: string;
  context_summary: string;
  affected_subjects: AnalysisSubject[];
  observations: string[];
  interpretation: string;
  uncertainty: string;
  next_action_or_evidence_needed: { kind: string; text: string; links?: AnalysisActionLink[] };
  evidence: AnalysisEvidence[];
  code_findings?: AnalysisCodeFinding[];
  diagnostic_summary?: string;
  history_summary: string;
  related_history: AnalysisHistory[];
};
type AnalysisManifest = {
  fix_category_launcher_url?: string;
  build_url?: string;
  summary: {
    headline: string;
    run_label: string;
    affected_subject_count: number;
    problem_set_count: number;
    coverage_status: string;
  };
  problem_sets: AnalysisProblem[];
};

const nonEmpty = (value: unknown): value is string => typeof value === 'string' && value.trim().length > 0;
const safeHttpsHref = (value: unknown): string => {
  try { const url = new URL(String(value || '')); return url.protocol === 'https:' ? url.href : ''; } catch (e) { return ''; }
};

// Diagnostic annotations are optional enrichment. A malformed annotation must not make the
// otherwise usable triage document disappear, so required annotation fields reject the annotation
// while malformed optional fields are simply omitted.
function analysisDiagnostic(value: unknown): AnalysisDiagnostic | undefined {
  if (!value || typeof value !== 'object') return undefined;
  const item = value as Partial<AnalysisDiagnostic>;
  if ((item.status !== 'classified' && item.status !== 'unavailable') || !nonEmpty(item.label)) return undefined;
  const diagnostic: AnalysisDiagnostic = { status: item.status, label: item.label };
  if (nonEmpty(item.primary_diagnosis)) diagnostic.primary_diagnosis = item.primary_diagnosis;
  if (item.intermittency === 'OBSERVED' || item.intermittency === 'NOT_ESTABLISHED') diagnostic.intermittency = item.intermittency;
  if (typeof item.confidence === 'number' && Number.isFinite(item.confidence) && item.confidence >= 0 && item.confidence <= 1) {
    diagnostic.confidence = item.confidence;
  }
  return diagnostic;
}

function analysisSubject(value: unknown): AnalysisSubject | null {
  if (!value || typeof value !== 'object') return null;
  const item = value as Partial<AnalysisSubject>;
  if (!nonEmpty(item.key) || !nonEmpty(item.label) || !nonEmpty(item.context)) return null;
  const platform = nonEmpty(item.platform) ? item.platform : undefined;
  const device = nonEmpty(item.device) ? item.device : undefined;
  const diagnostic = analysisDiagnostic(item.diagnostic);
  const reportHref = safeHttpsHref(item.report_href);
  const status = item.status && nonEmpty(item.status.label)
    && ['critical', 'warning', 'notice', 'neutral', 'info'].includes(item.status.tone) ? item.status : undefined;
  return {
    key: item.key,
    label: item.label,
    context: item.context,
    ...(platform ? { platform } : {}),
    ...(device ? { device } : {}),
    ...(diagnostic ? { diagnostic } : {}),
    ...(reportHref ? { report_href: reportHref } : {}),
    ...(status ? { status } : {}),
  };
}

function analysisActionLinks(value: unknown): AnalysisActionLink[] | undefined {
  if (!Array.isArray(value)) return undefined;
  const links = value.flatMap((raw) => {
    if (!raw || typeof raw !== 'object') return [];
    const item = raw as Partial<AnalysisActionLink>;
    const href = safeHttpsHref(item.href);
    return nonEmpty(item.label) && href ? [{ label: item.label, href }] : [];
  });
  return links.length ? links : undefined;
}

function analysisProblem(value: unknown): AnalysisProblem | null {
  if (!value || typeof value !== 'object') return null;
  const item = value as Partial<AnalysisProblem>;
  if (!nonEmpty(item.id) || !nonEmpty(item.title) || !nonEmpty(item.attention_summary)
    || !nonEmpty(item.context_summary) || !nonEmpty(item.confidence) || !nonEmpty(item.interpretation)
    || !nonEmpty(item.uncertainty)
    || !item.status || !nonEmpty(item.status.tone) || !nonEmpty(item.status.label)
    || !item.next_action_or_evidence_needed || !nonEmpty(item.next_action_or_evidence_needed.kind) || !nonEmpty(item.next_action_or_evidence_needed.text)
    || !Array.isArray(item.affected_subjects) || !Array.isArray(item.observations)
    || !Array.isArray(item.evidence) || !Array.isArray(item.related_history)) return null;
  const subjects = item.affected_subjects.map(analysisSubject);
  if (subjects.some((subject) => subject === null)
    || !item.observations.every(nonEmpty)
    || !item.evidence.every((evidence) => evidence && nonEmpty(evidence.id) && nonEmpty(evidence.kind)
      && nonEmpty(evidence.label) && nonEmpty(evidence.supports) && nonEmpty(evidence.source_run)
      && (!evidence.source_subject || (nonEmpty(evidence.source_subject.label) && nonEmpty(evidence.source_subject.context)))
      && (!evidence.locator || nonEmpty(evidence.locator))
      && Array.isArray(evidence.affected_run_keys) && evidence.affected_run_keys.every(nonEmpty)
      && (evidence.availability === 'available' || evidence.availability === 'unavailable')
      && typeof evidence.key === 'boolean')
    || !item.related_history.every((entry) => entry && nonEmpty(entry.id) && nonEmpty(entry.label)
      && (entry.relation === 'exact' || entry.relation === 'inferred'))
    || (item.code_findings !== undefined && (!Array.isArray(item.code_findings)
      || !item.code_findings.every((finding) => finding && nonEmpty(finding.repository)
        && nonEmpty(finding.summary) && nonEmpty(finding.evidence_basis)
        && nonEmpty(finding.what_would_confirm)
        && ((finding.kind === 'no_match' && finding.examined_ref === null && finding.source_url === null)
          || (nonEmpty(finding.examined_ref) && !!safeHttpsHref(finding.source_url)))
        && (!finding.comparison_ref || nonEmpty(finding.comparison_ref))
        && ['source_match', 'candidate_change', 'trail_definition', 'no_match'].includes(finding.kind)
        && ['direct_source_fact', 'temporal_correlation', 'hypothesis'].includes(finding.relationship))))) return null;
  const keyEvidence = item.evidence.filter((evidence) => evidence.key);
  if (keyEvidence.length < 1 || keyEvidence.length > 3) return null;
  const action = item.next_action_or_evidence_needed;
  const actionLinks = analysisActionLinks(action.links);
  return {
    ...item,
    next_action_or_evidence_needed: {
      kind: action.kind,
      text: action.text,
      ...(actionLinks ? { links: actionLinks } : {}),
    },
    affected_subjects: subjects as AnalysisSubject[],
    diagnostic_summary: nonEmpty(item.diagnostic_summary) ? item.diagnostic_summary : undefined,
    history_summary: nonEmpty(item.history_summary)
      ? item.history_summary
      : 'Prior-run context is unavailable for this problem.',
  } as AnalysisProblem;
}

function analysisManifest(payload: unknown): AnalysisManifest {
  if (!payload || typeof payload !== 'object') throw new Error('The analysis document is malformed.');
  const root = payload as { schema_version?: unknown; summary?: Partial<AnalysisManifest['summary']>; problem_sets?: unknown; fix_category_launcher_url?: unknown; build_url?: unknown };
  const summary = root.summary;
  if (root.schema_version !== 2 || !summary || !nonEmpty(summary.headline) || !nonEmpty(summary.run_label)
    || typeof summary.affected_subject_count !== 'number' || typeof summary.problem_set_count !== 'number'
    || !nonEmpty(summary.coverage_status) || !Array.isArray(root.problem_sets)) throw new Error('The analysis document is malformed.');
  const problems = root.problem_sets.map(analysisProblem);
  if (problems.some((problem) => problem === null)) throw new Error('The analysis document is malformed.');
  const all = problems as AnalysisProblem[];
  if (summary.problem_set_count !== all.length) throw new Error('The analysis document is malformed.');
  return { summary: summary as AnalysisManifest['summary'], problem_sets: all,
    fix_category_launcher_url: safeHttpsHref(root.fix_category_launcher_url) || undefined,
    build_url: safeHttpsHref(root.build_url) || undefined };
}

export function repairMachineFor(problem: Pick<AnalysisProblem, 'affected_subjects'>): 'linux' | 'mac-ios' {
  const hasIosMember = problem.affected_subjects.some((subject) =>
    [subject.platform, subject.device, subject.context].filter(nonEmpty)
      .some((value) => /(?:^|[-_\s])ios(?:$|[-_\s])|\biphone\b|\bipad\b/i.test(value)));
  return hasIosMember ? 'mac-ios' : 'linux';
}

function fixCategoryButton(manifest: AnalysisManifest, problem: AnalysisProblem): string {
  if (!manifest.fix_category_launcher_url) return '';
  const machine = repairMachineFor(problem);
  const label = machine === 'mac-ios' ? 'Fix on Mac (iOS)' : 'Fix on Linux';
  return `<button type="button" data-tb-fix-category="${escapeHtml(problem.id)}">${label}</button><span data-tb-fix-status role="status" aria-live="polite"></span>`;
}

type CategoryLaunchMessage = { source: unknown; origin: string; data: { type?: string; nonce?: string } };
type CategoryLaunchBrowser = {
  crypto: Pick<Crypto, 'randomUUID'>;
  location: Pick<Location, 'origin'>;
  open(url: string, target: string): { postMessage(message: unknown, targetOrigin: string): void } | null;
  addEventListener(type: 'message', listener: (event: CategoryLaunchMessage) => void): void;
  removeEventListener(type: 'message', listener: (event: CategoryLaunchMessage) => void): void;
};

export async function gzipAnalysisSnapshot(analysisJson: string): Promise<string> {
  const stream = new Blob([analysisJson]).stream().pipeThrough(new CompressionStream('gzip'));
  const bytes = new Uint8Array(await new Response(stream).arrayBuffer());
  let binary = '';
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary);
}

export function launchCategoryFix(launcherUrl: string, analysis: string, category: string, pageUrl: string, browser: CategoryLaunchBrowser, buildUrl?: string, analysisGzip?: string): void {
  if (new URL(analysis).protocol !== 'https:' || new URL(analysis).origin !== browser.location.origin
    || new URL(pageUrl).origin !== browser.location.origin) {
    throw new Error('Category repair requires an HTTPS analysis published by this report host.');
  }
  const launcher = new URL(launcherUrl);
  if (launcher.protocol !== 'https:') throw new Error('The category launcher must use HTTPS.');
  const nonce = browser.crypto.randomUUID();
  launcher.searchParams.set('source_origin', browser.location.origin);
  launcher.searchParams.set('nonce', nonce);
  let popup: ReturnType<CategoryLaunchBrowser['open']> = null;
  const receive = (event: CategoryLaunchMessage) => {
    if (!popup || event.source !== popup || event.origin !== launcher.origin
      || event.data?.type !== 'trailblaze-fix-category-ready' || event.data?.nonce !== nonce) return;
    popup.postMessage({ type: 'trailblaze-fix-category-launch', nonce, context: { analysis, category, pageUrl, ...(buildUrl ? { buildUrl } : {}), ...(analysisGzip !== undefined ? { analysisGzip } : {}) } }, launcher.origin);
    browser.removeEventListener('message', receive);
  };
  browser.addEventListener('message', receive);
  popup = browser.open(launcher.href, '_blank');
  if (!popup) {
    browser.removeEventListener('message', receive);
    throw new Error('The browser blocked the launch window. Allow pop-ups for this report and click again.');
  }
}

export function analysisProblemHref(href: string, problemId: string): string {
  const url = new URL(href);
  url.searchParams.set('problem', problemId);
  return url.href;
}

function evidenceHtml(item: AnalysisEvidence): string {
  const href = safeHttpsHref(item.href);
  const range = item.timestamp_or_range ? `<span class="tb-analysis-meta">${escapeHtml(item.timestamp_or_range)}</span>` : '';
  const description = item.text_description ? `<p>${escapeHtml(item.text_description)}</p>` : '';
  const sourceSubject = item.source_subject
    ? `Source: ${escapeHtml(item.source_subject.label)} · ${escapeHtml(item.source_subject.context)}`
    : '';
  const locator = item.locator ? `Location: ${escapeHtml(item.locator)}` : '';
  const source = `<p class="tb-analysis-evidence-support">Supports: ${escapeHtml(item.supports)}</p>`
    + (sourceSubject || locator ? `<p class="tb-analysis-meta">${[sourceSubject, locator].filter(Boolean).join(' · ')}</p>` : '');
  const title = href && item.availability === 'available'
    ? `<a href="${escapeHtml(href)}" target="_blank" rel="noopener noreferrer">${escapeHtml(item.label)}</a>`
    : `<span>${escapeHtml(item.label)}</span><strong class="tb-analysis-unavailable">Unavailable</strong>`;
  return `<li class="tb-analysis-evidence"><div><span class="tb-analysis-kind">${escapeHtml(item.kind)}</span>${title}${range}</div>${source}${description}</li>`;
}

function codeFindingHtml(item: AnalysisCodeFinding): string {
  const label = item.relationship.replace(/_/g, ' ');
  const comparison = item.comparison_ref ? ` · Compared with ${escapeHtml(item.comparison_ref)}` : '';
  const examined = item.examined_ref ? `Examined ${escapeHtml(item.examined_ref)}` : 'No source ref inspected';
  const source = item.source_url
    ? `<a href="${escapeHtml(safeHttpsHref(item.source_url))}" target="_blank" rel="noopener noreferrer">Inspect source</a>`
    : '';
  return `<li><p><b>${escapeHtml(item.summary)}</b> <span class="tb-analysis-meta">${escapeHtml(label)}</span></p>`
    + `<p>Evidence basis: ${escapeHtml(item.evidence_basis)}</p>`
    + `<p class="tb-analysis-meta">${escapeHtml(item.repository)} · ${examined}${comparison}</p>`
    + `<p>To confirm: ${escapeHtml(item.what_would_confirm)}</p>`
    + `${source}</li>`;
}

function subjectDiagnosticHtml(item: AnalysisDiagnostic): string {
  const confidence = item.confidence === undefined
    ? ''
    : `<span class="tb-analysis-diagnostic-confidence">Classifier confidence: ${escapeHtml(item.confidence)}</span>`;
  return `<span class="tb-analysis-subject-diagnostic"><span class="tb-analysis-diagnostic-label">Diagnostic classification: ${escapeHtml(item.label)}</span>${confidence}</span>`;
}

function diagnosticSummaryHtml(summary: unknown): string {
  return nonEmpty(summary)
    ? `<p class="tb-analysis-diagnostic-summary"><b>Diagnostic classification:</b> <span>${escapeHtml(summary)}</span></p>`
    : '';
}

function contextWithoutAffectedCount(problem: AnalysisProblem): string {
  return problem.context_summary.replace(/^\d+ affected run(?:\(s\)|s?)(?:\s*·\s*)?/i, '');
}

function actionLinksHtml(problem: AnalysisProblem): string {
  const links = problem.next_action_or_evidence_needed.links || [];
  if (!links.length) return '';
  return `<div class="tb-analysis-action-links" aria-label="Self-heal pull requests">${links.map((link) => `<a href="${escapeHtml(safeHttpsHref(link.href))}" target="_blank" rel="noopener noreferrer">${escapeHtml(link.label)}</a>`).join('')}</div>`;
}

function runReportTabHref(href: string, tab: 'recording' | 'replay'): string {
  const url = new URL(href);
  url.searchParams.set('tab', tab);
  return url.href;
}

function trailRunButtonsHtml(problem: AnalysisProblem): string {
  const runs = problem.affected_subjects.map((subject) => `<li><div class="tb-analysis-run-name"><h3>${escapeHtml(subject.label)}</h3>`
    + `<div class="tb-analysis-run-meta"><span class="tb-analysis-meta">${escapeHtml(subject.context)}</span>`
    + (subject.status ? `<span class="tb-analysis-status tb-analysis-${subject.status.tone}">${escapeHtml(subject.status.label)}</span>` : '')
    + `</div>${subject.diagnostic ? subjectDiagnosticHtml(subject.diagnostic) : ''}</div><div class="tb-analysis-run-buttons">`
    + (subject.report_href
      ? `<a class="tb-analysis-run-button" href="${escapeHtml(runReportTabHref(subject.report_href, 'recording'))}" target="_blank" rel="noopener noreferrer" aria-label="${escapeHtml(`View trail: ${subject.label}`)}">View trail ↗</a>`
        + `<a class="tb-analysis-run-button tb-analysis-run-button-primary" href="${escapeHtml(runReportTabHref(subject.report_href, 'replay'))}" target="_blank" rel="noopener noreferrer" aria-label="${escapeHtml(`Watch replay: ${subject.label}`)}">Watch replay ↗</a>`
      : '<span class="tb-analysis-meta">Report unavailable</span>')
    + '</div></li>').join('');
  return `<section class="tb-analysis-failed-trails"><h2>Failed trails</h2><ul class="tb-analysis-run-cards">${runs}</ul></section>`;
}

function overviewHtml(manifest: AnalysisManifest, href: string): string {
  const cards = manifest.problem_sets.map((problem) => {
    const tone = /^[a-z][a-z0-9-]{0,31}$/.test(problem.status.tone) ? problem.status.tone : 'info';
    const actionLabel = problem.next_action_or_evidence_needed.kind === 'evidence_needed' ? 'Evidence needed' : 'Next action';
    const context = contextWithoutAffectedCount(problem);
    return `<article class="tb-analysis-card tb-analysis-${tone}">`
      + `<header><span class="tb-analysis-status">${escapeHtml(problem.status.label)}</span><span>${problem.affected_subjects.length} affected run(s)${context ? ` <span class="tb-analysis-meta">· ${escapeHtml(context)}</span>` : ''}</span></header>`
      + diagnosticSummaryHtml(problem.diagnostic_summary)
      + `<h2><a href="${escapeHtml(analysisProblemHref(href, problem.id))}">${escapeHtml(problem.title)}</a></h2>`
      + `<p class="tb-analysis-card-summary">${escapeHtml(problem.attention_summary)}</p>`
      + `<div class="tb-analysis-card-action"><h3>${actionLabel}</h3><p>${escapeHtml(problem.next_action_or_evidence_needed.text)}</p>${actionLinksHtml(problem)}${fixCategoryButton(manifest, problem)}</div>`
      + `<a class="tb-analysis-open" href="${escapeHtml(analysisProblemHref(href, problem.id))}">Open problem and evidence <span aria-hidden="true">↗</span></a></article>`;
  }).join('');
  return `<main class="tb-analysis" aria-labelledby="tb-analysis-title">`
    + `<header class="tb-analysis-heading"><p class="tb-analysis-eyebrow">Trailblaze <span aria-hidden="true">/</span> ${escapeHtml(manifest.summary.run_label)}</p>`
    + `<h1 id="tb-analysis-title" tabindex="-1">Triage overview<span class="tb-analysis-period" aria-hidden="true">.</span></h1>`
    + `<p class="tb-analysis-deck">${escapeHtml(manifest.summary.headline)}</p>`
    + `<div class="tb-analysis-overview-meta"><span>${manifest.summary.affected_subject_count} affected run(s)</span><span>${manifest.problem_sets.length} problem set(s)</span><span>Coverage: ${escapeHtml(manifest.summary.coverage_status)}</span></div></header>`
    + `<section class="tb-analysis-list" aria-label="Problem sets">${cards}</section></main>`;
}

function focusedProblemHtml(manifest: AnalysisManifest, problem: AnalysisProblem, href: string): string {
  const at = manifest.problem_sets.indexOf(problem);
  const previous = at > 0 ? manifest.problem_sets[at - 1] : null;
  const next = at + 1 < manifest.problem_sets.length ? manifest.problem_sets[at + 1] : null;
  const tone = /^[a-z][a-z0-9-]{0,31}$/.test(problem.status.tone) ? problem.status.tone : 'info';
  const actionLabel = problem.next_action_or_evidence_needed.kind === 'evidence_needed' ? 'Evidence needed' : 'Next action';
  const titlePeriod = /[.!?…]$/.test(problem.title.trimEnd()) ? '' : '<span class="tb-analysis-period" aria-hidden="true">.</span>';
  const observations = problem.observations.map((observation) => `<li>${escapeHtml(observation)}</li>`).join('');
  const keyEvidence = problem.evidence.filter((item) => item.key);
  const otherEvidence = problem.evidence.filter((item) => !item.key);
  const exactHistory = problem.related_history.filter((entry) => entry.relation === 'exact');
  const inferredHistory = problem.related_history.filter((entry) => entry.relation === 'inferred');
  const chronology = exactHistory.length
    ? `<ol>${exactHistory.map((entry) => `<li><b>${escapeHtml(entry.label)}</b><span>${escapeHtml(entry.occurred_at || '')} · ${escapeHtml(entry.status || '')}</span></li>`).join('')}</ol>`
    : '<p>No matching prior run entries are available.</p>';
  const inferred = inferredHistory.length
    ? `<ul>${inferredHistory.map((entry) => `<li><b>Inferred relationship:</b> ${escapeHtml(entry.label)}<span>${escapeHtml(entry.reason || '')}</span></li>`).join('')}</ul>`
    : '<p>No inferred related problems are proposed.</p>';
  const siblingNav = `<nav class="tb-analysis-siblings" aria-label="Problem navigation">`
    + (previous ? `<a href="${escapeHtml(analysisProblemHref(href, previous.id))}">← ${escapeHtml(previous.title)}</a>` : '<span></span>')
    + (next ? `<a href="${escapeHtml(analysisProblemHref(href, next.id))}">${escapeHtml(next.title)} →</a>` : '<span></span>') + '</nav>';
  return `<main class="tb-analysis" aria-labelledby="tb-analysis-title">`
    + `<nav class="tb-analysis-toolbar" aria-label="Analysis navigation"><a href="${escapeHtml(analysisProblemHref(href, 'all'))}">← Run overview</a>`
    + `<button type="button" data-tb-copy-link>Copy problem link</button><span data-tb-copy-status class="tb-shell-sr" role="status" aria-live="polite"></span></nav>`
    + `<article class="tb-analysis-focus tb-analysis-${tone}"><header class="tb-analysis-hero"><div class="tb-analysis-hero-meta"><span class="tb-analysis-status">${escapeHtml(problem.status.label)}</span>`
    + `<span class="tb-analysis-meta">Problem ${at + 1} of ${manifest.problem_sets.length}</span><span class="tb-analysis-meta">${escapeHtml(problem.context_summary)}</span></div>${diagnosticSummaryHtml(problem.diagnostic_summary)}`
    + `<p class="tb-analysis-eyebrow">Analysis / ${escapeHtml(manifest.summary.run_label)}</p>`
    + `<h1 id="tb-analysis-title" tabindex="-1">${escapeHtml(problem.title)}${titlePeriod}</h1>`
    + `<p class="tb-analysis-attention">${escapeHtml(problem.attention_summary)}</p></header>`
    + `<div class="tb-analysis-priority"><section class="tb-analysis-action"><h2>${actionLabel}</h2><p>${escapeHtml(problem.next_action_or_evidence_needed.text)}</p>${actionLinksHtml(problem)}${fixCategoryButton(manifest, problem)}</section>`
    + `${trailRunButtonsHtml(problem)}</div>`
    + `<section class="tb-analysis-lower tb-analysis-key-evidence"><h2>Key evidence</h2><ul class="tb-analysis-evidence-list">${keyEvidence.map(evidenceHtml).join('')}</ul></section>`
    + `<div class="tb-analysis-detail-grid"><section><h2>Observed facts</h2><ul>${observations}</ul></section>`
    + `<section class="tb-analysis-interpretation"><h2>Interpretation <span class="tb-analysis-meta">· ${escapeHtml(problem.confidence)} confidence</span></h2><p>${escapeHtml(problem.interpretation)}</p></section>`
    + `<section class="tb-analysis-uncertainty"><h2>Uncertainty</h2><p>${escapeHtml(problem.uncertainty)}</p></section></div>`
    + ((problem.code_findings || []).length ? `<section class="tb-analysis-lower"><h2>Code findings</h2><ul class="tb-analysis-evidence-list">${problem.code_findings!.map(codeFindingHtml).join('')}</ul></section>` : '')
    + (otherEvidence.length ? `<details class="tb-analysis-lower"><summary>More evidence (${otherEvidence.length})</summary><ul class="tb-analysis-evidence-list">${otherEvidence.map(evidenceHtml).join('')}</ul></details>` : '')
    + `<div class="tb-analysis-detail-grid tb-analysis-history"><section><h2>Recent history</h2><p>${escapeHtml(problem.history_summary)}</p>${chronology}</section><section><h2>Related analysis</h2>${inferred}</section></div></article>${siblingNav}</main>`;
}

// Render only the intentionally generic public contract. Every string is escaped and evidence links
// are restricted to HTTPS, so fetched content cannot inject markup or active URL schemes.
export function renderAnalysisView(payload: unknown, selectedProblem: string, href = 'https://viewer.invalid/?analysis=manifest'): string {
  const manifest = analysisManifest(payload);
  const analysis = analysisParamsFrom(href);
  if (!analysis || new URL(analysis.url).origin !== new URL(href).origin) {
    manifest.fix_category_launcher_url = undefined;
  }
  if (selectedProblem === 'all') return overviewHtml(manifest, href);
  const problem = manifest.problem_sets.find((item) => item.id === selectedProblem);
  if (!problem) throw new Error('That problem set is not present in this analysis.');
  return focusedProblemHtml(manifest, problem, href);
}

// The address to leave behind when a report is loaded from a LOCAL file: relative, with the archive
// param and the viewer's route keys dropped. Content read off the user's disk has no address at all,
// so keeping either would let the URL describe something it can't reproduce — a stale `tab`/`step`
// would also be applied to the newly-loaded archive. Returns '' when there is nothing to rewrite, so
// the caller can skip the history write entirely. A malformed href yields '' for the same reason.
export function addressWithoutArchive(href: string): string {
  try {
    const url = new URL(String(href));
    const dropped = [ZIP_PARAM, ...VIEWER_ROUTE_KEYS].filter((key) => url.searchParams.has(key));
    if (!dropped.length) return '';
    dropped.forEach((key) => url.searchParams.delete(key));
    return `${url.pathname}${url.search}${url.hash}`;
  } catch (e) { return ''; }
}

// `<n> steps · <size>` for one loaded archive (or `<n> sessions · <size>` for a multi-session one) —
// the header chip's text.
export function describeArchive(sessions: Array<{ trace?: unknown[] }>, zipBytes: number): string {
  const steps = sessions.reduce((total, s) => total + (s.trace || []).length, 0);
  const size = zipBytes < 1048576 ? `${Math.round(zipBytes / 1024)} KB` : `${(zipBytes / 1048576).toFixed(1)} MB`;
  return `${sessions.length === 1 ? `${steps} steps` : `${sessions.length} sessions`} · ${size}`;
}

// What to tell the user when an archive URL could not be fetched. A cross-origin GET the archive host
// doesn't allow surfaces as an opaque network error, indistinguishable here from the host being down,
// so name both possibilities rather than guessing. The URL is part of the message because a list can
// hold several archives and "Failed to fetch" alone doesn't say which one to take back out.
export function fetchFailureMessage(archiveUrl: string, error: unknown): string {
  return `${errorDetail(error)} — ${archiveUrl}\n\nIf the host is up, it may not send Access-Control-Allow-Origin for this page.`;
}

// What a thrown value says for itself. Anything can be thrown, and a rejected fetch or a zip
// pipeline that throws a string would otherwise reach the reader as "[object Object]".
const errorDetail = (error: unknown): string => (error && (error as Error).message) || String(error);

// The same naming, for a source whose bytes failed to arrive. A body can fail AFTER its headers did
// not — a dropped connection, a decoding error — and that throws from the body read rather than from
// the request, where no CORS hint applies: the response plainly arrived. Without this a list of
// archives reports a bare "network error" naming none of them.
export function readFailureMessage(sourceName: string, error: unknown): string {
  return `${errorDetail(error)} — could not read ${sourceName}`;
}

// A zip that downloaded fine but isn't a Trailblaze archive throws from the pipeline rather than the
// download, so the naming the fetch path does has to be repeated. Only when there are several: one
// archive's own error already names itself by being the only one, and wrapping it would just repeat
// what the reader typed back at them.
export function archiveFailure(error: unknown, label: string, many: boolean): unknown {
  return many ? new Error(readFailureMessage(label, error)) : error;
}

// Several archives into one report's worth of input. `generatedAt` comes from the first: the
// archives were generated at different moments and the report carries one stamp, so the list's own
// order — the reader's order — decides which. Pure because the claim that makes the whole feature
// work is here: the sessions concatenate in list order, which is what the run index, the device
// matrix, and the trail projections all lane up.
export function combineArchives(built: Array<{ generatedAt: string; sessions: unknown[]; zipBytes: number }>): { generatedAt: string; sessions: unknown[]; totalBytes: number } {
  return {
    generatedAt: (built[0] && built[0].generatedAt) || '',
    sessions: built.flatMap((b) => b.sessions || []),
    totalBytes: built.reduce((total, b) => total + (b.zipBytes || 0), 0),
  };
}

// Every object URL a loaded payload owns, so the next load can hand their bytes back to the
// browser. An object URL pins its Blob for the life of the DOCUMENT, and this shell replaces one
// report with another in place — reading archive after archive would otherwise stack everything it
// has ever shown in memory until the tab closes. Two producers mint them, and BOTH have to be swept
// or the untouched one leaks exactly as before: the recording clip (`videoClip.url`) and the zip
// pipeline's attachment map (one per materialized media file, so an archive full of audio pins far
// more here than the single clip does). Only `blob:` URLs are returned: anything else — a `/static`
// link, a `data:` embed — was not minted here and is not ours to revoke.
export function objectUrlsToRevoke(data: unknown): string[] {
  const sessions = data && typeof data === 'object' ? (data as { sessions?: unknown }).sessions : null;
  if (!Array.isArray(sessions)) return [];
  const urls = new Set<string>();
  const add = (value: unknown) => { const url = String(value || ''); if (url.startsWith('blob:')) urls.add(url); };
  sessions.forEach((session) => {
    if (!session || typeof session !== 'object') return;
    const s = session as { videoClip?: { url?: unknown }; videoClips?: unknown; attachments?: unknown };
    add(s.videoClip && s.videoClip.url);
    if (Array.isArray(s.videoClips)) s.videoClips.forEach((clip) => add(clip && (clip as { url?: unknown }).url));
    if (s.attachments && typeof s.attachments === 'object') Object.values(s.attachments).forEach(add);
  });
  return [...urls];
}

// One load in flight: the id every await in the pipeline checks before it touches the screen, the
// controller that stops its transfers, the header text it covered up, and which archives it holds.
type LoadRun = { id: number; abort: AbortController; stats: string; keys: Set<string> };

// Compose trusted build-time formatters without publishing them to the page or reading archive code.
export function reportDeriveWithFormatters(formatters: EventStreamFormatter[] = []): typeof REPORT_DERIVE {
  return {
    ...REPORT_DERIVE,
    buildEventStream: (file, lines, _formatters, ctx, clockSync) =>
      buildEventStream(file, lines, formatters, ctx, clockSync),
  };
}

export function RUN_REPORT_SHELL(formatters: EventStreamFormatter[] = [], options: ReportHostOptions = {}): void {
  const render = reportDeriveWithFormatters(formatters);
  const byId = (id: string) => document.getElementById(id);
  const shell = byId('tb-shell');
  const urlInput = byId('tb-shell-url') as HTMLInputElement | null;
  const renderBtn = byId('tb-shell-render') as HTMLButtonElement | null;
  const shareBtn = byId('tb-shell-share') as HTMLButtonElement | null;
  const pickBtn = byId('tb-shell-pick') as HTMLButtonElement | null;
  const addBtn = byId('tb-shell-add') as HTMLButtonElement | null;
  const list = byId('tb-shell-list');
  const live = byId('tb-shell-live');
  const collapseBtn = byId('tb-shell-collapse') as HTMLButtonElement | null;
  const handleBtn = byId('tb-shell-handle') as HTMLButtonElement | null;
  const fileInput = byId('tb-shell-file') as HTMLInputElement | null;
  const stats = byId('tb-shell-stats');
  const panel = byId('tb-shell-panel');
  const overlay = byId('tb-shell-overlay');
  const app = byId('app');
  if (!shell || !panel || !app) return;

  const idleHtml = panel.innerHTML; // the "how to load a report" copy, restored on error-free reset
  let runId = 0;

  // Once a report is on screen the loader bar has done its job, so it collapses to a slim handle
  // and gives the report the height back. It reopens from the handle — and on a load FAILURE, since
  // the recovery (retype the URL, pick another file) lives on the bar the reader just lost.
  const setCollapsed = (min: boolean) => shell.classList.toggle('tb-shell-min', min);
  if (collapseBtn) collapseBtn.onclick = () => setCollapsed(true);
  if (handleBtn) handleBtn.onclick = () => { setCollapsed(false); if (collapseBtn) collapseBtn.focus({ preventScroll: true }); };

  const showPanel = (html: string) => { shell.classList.add('tb-shell-panel-visible'); panel.innerHTML = html; panel.style.display = 'flex'; app.style.display = 'none'; };
  // Clear the inline display rather than setting one: the report stylesheet makes #app a flex
  // column, and an inline `display: block` outranks it, collapsing the viewer's own layout.
  const showReport = () => { shell.classList.remove('tb-shell-panel-visible'); panel.style.display = 'none'; app.style.display = ''; };
  const spinner = (msg: string) => showPanel(`<div class="tb-shell-spinner"></div><div class="tb-shell-sub">${escapeHtml(msg)}</div>`);
  // Embedded, the reader cannot load anything else, so a failure says what went wrong and stops.
  const embedded = document.documentElement.hasAttribute('data-tb-embed');
  const failure = (msg: string) => { setCollapsed(false); showPanel(`<div class="tb-shell-err" role="alert">${escapeHtml(msg)}</div>${embedded ? '' : `<div class="tb-shell-sub">${idleHtml}</div>`}`); };

  // `shareable` says whether the CURRENT report came from a URL; the link itself is read at click
  // time, never captured here. The viewer rewrites location.search as the user moves between runs,
  // tabs, and steps, so a href snapshotted at load would keep copying the entry route — Share would
  // silently contradict the deep link it advertises.
  const setShare = (shareable: boolean) => {
    if (!shareBtn) return;
    shareBtn.disabled = !shareable;
    shareBtn.textContent = 'Share';
    shareBtn.title = shareable
      ? 'Copy a link to what you are looking at'
      : 'Load a report from a URL to get a shareable link';
    shareBtn.onclick = shareable
      ? () => {
        // writeText rejects on permission/insecure-context failures (a cross-origin embed without
        // allow="clipboard-write" among them), so only claim success once it settles.
        const done = (text: string) => { shareBtn.textContent = text; setTimeout(() => { shareBtn.textContent = 'Share'; }, 1200); };
        try {
          Promise.resolve(navigator.clipboard.writeText(String(location.href || ''))).then(() => done('Copied'), () => done('Copy failed'));
        } catch (e) { done('Copy failed'); }
      }
      : null;
  };

  // Give a payload's video and attachment bytes back to the browser.
  const revokeObjectUrlsOf = (data: unknown) => objectUrlsToRevoke(data).forEach((url) => {
    try { URL.revokeObjectURL(url); } catch (e) { /* non-fatal: nothing on screen holds these bytes */ }
  });

  // Hand the viewer a payload and let its own boot take over. The `data-tb-shell` marker comes off
  // first: it is what told the viewer bundle not to auto-boot into an empty document, and leaving it
  // set would suppress the boot on any later re-render too.
  const hydrate = (sessions: SessionPayload[], generatedAt: string) => {
    // Give the outgoing report's video and attachment bytes back before the payload that owns them
    // is dropped.
    revokeObjectUrlsOf(window.__TB_RUN_DATA__);
    window.__TB_RUN_DATA__ = { generatedAt, sessions };
    if (collapseBtn) collapseBtn.hidden = false; // with nothing loaded there is nothing to hide
    setCollapsed(true);
    document.documentElement.removeAttribute('data-tb-shell');
    app.innerHTML = ''; // a second local file replaces the first report rather than appending to it
    showReport();
    const boot = window.__TB_BOOT_REPORT__;
    if (boot) boot(options);
  };

  const renderBytes = async (archives: Array<{ bytes: Uint8Array | null; label: string }>, shareable: boolean, run: LoadRun) => {
    const id = run.id;
    spinner('Reading sessions…');
    // Each archive's payload owns object URLs the moment it is built, so a build that never reaches
    // the screen — the reader started another load, or a later archive threw — has to hand them back
    // itself. `hydrate` only sweeps the payload it REPLACES, which is the previous report, not this
    // abandoned one.
    const built = [] as Array<{ generatedAt: string; sessions: unknown[]; zipBytes: number }>;
    let shown = false;
    try {
      const zip = window.TbZipReport;
      // Inside the try so the finally below still re-enables Render: a shell built without its ZIP
      // pipeline is broken, but leaving the button dead forever hides that it was ever pressed.
      if (!zip) throw new Error('This viewer is missing its ZIP pipeline — rebuild the shell.');
      // Several archives (one per device) become ONE payload: their sessions concatenate in the
      // order the URLs were given, and the viewer's own multi-session surfaces (the run index, the
      // device matrix, the trail tabs) light up exactly as they would for a single multi-session
      // archive.
      const many = archives.length > 1;
      for (let a = 0; a < archives.length; a++) {
        const stage = many ? ` (archive ${a + 1} of ${archives.length})` : '';
        try {
          built.push(await zip.buildSessionInputsFromZipBytes(archives[a].bytes as Uint8Array, {
            render,
            onStage: (name) => { if (id === runId) spinner(`${name}${stage}`); },
          }));
        } catch (e) {
          throw archiveFailure(e, archives[a].label || `archive ${a + 1}`, many);
        }
        // Decoded, so the raw bytes can go before the next archive is read: several hundred-MB
        // archives held as both raw bytes and built payloads is how this runs a tab out of memory.
        archives[a].bytes = null;
        if (id !== runId) return;
      }
      const combined = combineArchives(built);
      const payloads = toSessionPayloads({ generatedAt: combined.generatedAt, sessions: combined.sessions as never });
      if (stats) stats.textContent = describeArchive(payloads, combined.totalBytes);
      // Set BEFORE the payload reaches the viewer: hydrate installs it as __TB_RUN_DATA__ and then
      // boots the viewer over it, so a boot that throws would otherwise leave `shown` false and send
      // the finally below to revoke object URLs the report on screen still points at.
      shown = true;
      hydrate(payloads, combined.generatedAt);
      if (shareable) {
        setShare(true);
      } else {
        // A local file has no address: drop any stale ?zip so the URL can't misrepresent what is on
        // screen, and leave Share disabled.
        stripArchiveAddress();
        setShare(false);
      }
    } catch (e) {
      if (id === runId) failure(errorDetail(e));
    } finally {
      if (!shown) built.forEach(revokeObjectUrlsOf);
      endLoad(run);
    }
  };

  const stripArchiveAddress = () => {
    const next = addressWithoutArchive(String(location.href || ''));
    if (!next) return;
    try { history.replaceState(null, '', next); } catch (e) { /* non-fatal: the address bar is cosmetic here */ }
  };

  // Fetch the URL sources and read the file sources, then render the whole list as one report. The
  // fetches run together, so the wait for a multi-device permalink is the slowest archive rather
  // than their sum.
  const loadSources = async (list: ArchiveSource[]) => {
    if (!list.length) return;
    const run = beginLoad(list);
    spinner(loadingMessage(list));
    let bytes: Uint8Array[];
    try {
      // In list order, so the lanes of the rendered report read the way the list does. Each source
      // names itself in its own failure: with several lined up, "Failed to fetch" alone doesn't say
      // which row to take back out.
      bytes = await Promise.all(list.map(async (source) => {
        if (!isUrlSource(source)) {
          try { return new Uint8Array(await source.file.arrayBuffer()); } catch (e) {
            throw new Error(readFailureMessage(source.name, e));
          }
        }
        // The CORS hint belongs to a fetch that never produced a response. A 4xx DID produce one, so
        // the cross-origin read plainly worked and the hint would send the reader after the wrong
        // thing.
        const res = await fetch(source.url, { signal: run.abort.signal }).catch((e) => { throw new Error(fetchFailureMessage(source.url, e)); });
        if (!res.ok) throw new Error(`${res.status} ${res.statusText} — could not download ${source.url}`);
        try { return new Uint8Array(await res.arrayBuffer()); } catch (e) { throw new Error(readFailureMessage(source.url, e)); }
      }));
    } catch (e) {
      // An abandoned load's own abort surfaces here as a failure; it is not one the reader asked
      // about, and the run-id check is what keeps it off the screen.
      if (run.id !== runId) return;
      // One source failing settles the whole load, so the siblings still on the wire are transfers
      // nobody will read — they are stopped here rather than left to fill buffers to completion.
      run.abort.abort();
      endLoad(run);
      failure(errorDetail(e));
      return;
    }
    if (run.id !== runId) return;
    await renderBytes(bytes.map((b, i) => ({ bytes: b, label: sourceLabel(list[i]) })), sourcesShareable(list), run);
  };

  // The list the reader is assembling, and the chrome that reflects it.
  let sources: ArchiveSource[] = [];
  // Everything a load in flight needs to be abandoned, restored from, or asked about, in ONE record
  // so the answers cannot drift: the id every await checks, the controller that stops its transfers,
  // the header text it covered up, and which archives it is actually loading. `load === null` IS
  // "nothing in flight" — there is no second flag to keep in step with it.
  let load: LoadRun | null = null;
  const announce = (said: string) => {
    // Written on a turn of its own. A remove also moves focus, and a polite announcement still
    // pending when focus lands elsewhere is dropped by most screen readers — which would silence
    // the region on the very path it exists for.
    if (live && said) setTimeout(() => { live.textContent = said; }, 0);
  };
  const syncRenderBtn = () => {
    if (!renderBtn) return;
    const state = renderButtonState(sources, urlInput ? urlInput.value : '', load !== null);
    renderBtn.disabled = state.disabled;
    renderBtn.textContent = state.label;
  };
  const beginLoad = (list: ArchiveSource[]): LoadRun => {
    // Whatever was downloading is no longer wanted. The run id alone only makes the pipeline DROP
    // the result — the transfer itself would run to completion, so a reader who presses Render twice
    // over a list of large archives pays for both.
    const run: LoadRun = {
      id: ++runId,
      abort: new AbortController(),
      // The chip describes the report on screen, and this load is about to describe a different one.
      // Kept so a cancelled load can put it back. Taken from the load already running when there is
      // one: that load blanked the chip on its way past, so reading the DOM here would save the
      // blank and "restore" it over the report still up.
      stats: load ? load.stats : (stats ? stats.textContent || '' : ''),
      keys: new Set(list.map(sourceKey)),
    };
    if (load) load.abort.abort();
    load = run;
    if (stats) stats.textContent = '';
    syncRenderBtn();
    return run;
  };
  // Only the CURRENT load hands the chrome back: a superseded one settling later must not re-enable
  // Render over the load that replaced it.
  const endLoad = (run: LoadRun) => { if (load === run) { load = null; syncRenderBtn(); } };
  // Abandon what is loading. Bumping the run id is what every await in the pipeline checks, so the
  // work in flight drops its result (and hands its object URLs back) instead of hydrating; the abort
  // is what stops the transfers still on the wire from being paid for at all.
  const cancelLoad = () => {
    const run = load;
    if (!run) return;
    runId++;
    run.abort.abort();
    load = null;
    syncRenderBtn();
    // Back to whatever the cancelled load covered up: the report already on screen, or the idle copy.
    if (window.__TB_RUN_DATA__) showReport(); else showPanel(idleHtml);
    if (stats) stats.textContent = run.stats;
  };
  const setSources = (next: ArchiveSource[], focusAt = -1) => {
    // A row is written far from the control that added it, so the change is announced rather than
    // left for the reader to discover.
    const said = listAnnouncement(sources.length, next.length);
    sources = next;
    if (list) {
      list.innerHTML = sourceListHtml(sources);
      list.hidden = !sources.length;
      const removes = list.querySelectorAll<HTMLElement>('[data-tb-remove]');
      removes.forEach((btn) => {
        btn.onclick = () => {
          const at = Number(btn.dataset.tbRemove);
          const removed = sources[at];
          // A load holding this archive would go on to render the row just taken out of it, so it is
          // dropped — the reader can press Render again over what's left, which is cheaper than
          // silently showing them what they removed. A load that never held it is left alone: a row
          // added beside a running download and taken straight back out is not a reason to abandon
          // the download.
          if (removed && load && load.keys.has(sourceKey(removed))) cancelLoad();
          setSources(removeSourceAt(sources, at), at);
        };
      });
      // Removing a chip destroys the button that was focused, which drops focus to the document and
      // strands a keyboard reader at the top of the page. Hand it to the row that took its place, or
      // back to the field when the last row is gone.
      const focusTo = focusIndexAfterRemoval(focusAt, removes.length);
      if (focusTo !== null) {
        const target = focusTo >= 0 ? removes[focusTo] : urlInput;
        if (target) target.focus({ preventScroll: true });
      }
    }
    announce(said);
    syncRenderBtn();
  };

  const renderSources = () => {
    const plan = renderPlan(String(location.pathname || ''), sources, urlInput ? urlInput.value : '');
    if (plan.kind === 'none') return;
    if (plan.kind === 'navigate') { location.assign(plan.href); return; }
    // Cleared before the list is written back, so the button's count never includes text that has
    // already become a row.
    if (urlInput) urlInput.value = '';
    setSources(plan.sources);
    loadSources(plan.sources);
  };

  // Adding without rendering: the point of a list is lining several up first. A paste carrying
  // several URLs adds them all. The field is cleared either way — when everything typed is already
  // lined up, the state the reader asked for is what they are looking at, and leaving the text there
  // reads as a press that did nothing. That case still answers, rather than going silent: nothing
  // moves on screen, so without a word the press is indistinguishable from a broken control.
  const addTyped = () => {
    if (!urlInput) return;
    const typed = urlInput.value;
    const next = addArchiveUrls(sources, typed);
    urlInput.value = '';
    if (next.length !== sources.length) { setSources(next); return; }
    if (splitArchiveUrls(typed).length) announce(listAnnouncement(sources.length, sources.length, true));
    syncRenderBtn();
  };

  // Files arrive already chosen, so they are added AND rendered — dropping an archive is a request
  // to see it, and a second drop adds to what is already lined up rather than replacing it. Which
  // means a drop renders the WHOLE list, downloading any URL rows alongside it.
  const addFiles = (files: File[]) => {
    if (!files.length) return;
    const next = appendSources(sources, files.map((file) => ({ name: file.name, file })));
    setSources(next);
    loadSources(next);
  };

  if (addBtn) addBtn.onclick = addTyped;
  if (renderBtn) renderBtn.onclick = renderSources;
  if (urlInput) {
    urlInput.onkeydown = (e: KeyboardEvent) => { if (e.key === 'Enter') addTyped(); };
    // Typing a URL is enough to render: Render takes the field along with the list, so gating it on
    // the list alone would leave it dead through the whole "paste a URL, press Render" path.
    urlInput.oninput = syncRenderBtn;
  }
  // The picker is the keyboard-reachable twin of drag-and-drop, which no keyboard or assistive-tech
  // user can perform. Both take SEVERAL archives: combining runs is the reason to reach for either.
  if (pickBtn && fileInput) {
    pickBtn.onclick = () => fileInput.click();
    fileInput.onchange = () => {
      addFiles(Array.from(fileInput.files || []));
      fileInput.value = ''; // so re-picking the same file still fires a change
    };
  }
  setSources([]);
  setShare(false);

  // Drag a .zip anywhere on the page. The depth counter absorbs the dragenter/dragleave pairs fired
  // by every child element the pointer crosses, which would otherwise flicker the overlay.
  // Drags that START inside the page are not archive drops: dragging a rendered screenshot (the
  // browser gives every <img> a native drag) must not flash the overlay — or worse, hand the image
  // bytes to the loader, which would replace the whole loaded report with a zip-parse error.
  let dragDepth = 0;
  let internalDrag = false;
  window.addEventListener('dragstart', () => { internalDrag = true; });
  window.addEventListener('dragend', () => { internalDrag = false; });
  const hideOverlay = () => { dragDepth = 0; if (overlay) overlay.classList.remove('show'); };
  window.addEventListener('dragenter', (e) => { e.preventDefault(); if (internalDrag) return; dragDepth++; if (overlay) overlay.classList.add('show'); });
  window.addEventListener('dragover', (e) => { e.preventDefault(); });
  window.addEventListener('dragleave', (e) => { e.preventDefault(); if (--dragDepth <= 0) hideOverlay(); });
  window.addEventListener('drop', (e) => {
    e.preventDefault();
    hideOverlay();
    if (internalDrag) { internalDrag = false; return; }
    addFiles(Array.from((e.dataTransfer && e.dataTransfer.files) || []));
  });

  // Boot: structured analysis and archive reports share this generic hosted shell. The analysis
  // document is fetched and rendered as bounded cards; a failed or malformed fetch stays visibly
  // failed instead of falling through to the archive loader.
  const currentHref = String(location.href || '');
  const analysis = analysisParamsFrom(currentHref);
  let analysisRequested = false;
  try { analysisRequested = new URL(currentHref).searchParams.has(ANALYSIS_PARAM); } catch (e) { /* malformed location cannot occur in a browser */ }
  if (analysisRequested && !analysis) {
    failure('Could not load analysis. The analysis link is invalid.');
    return;
  }
  if (analysis) {
    spinner('Loading analysis…');
    void fetch(analysis.url)
      .then((response) => {
        if (!response.ok) throw new Error(`${response.status} ${response.statusText}`);
        return response.text();
      })
      .then(async (analysisJson) => {
        const payload = JSON.parse(analysisJson);
        const manifest = analysisManifest(payload);
        showPanel(renderAnalysisView(payload, analysis.problem, currentHref));
        const fixButtons = panel.querySelectorAll<HTMLButtonElement>('[data-tb-fix-category]');
        fixButtons.forEach((button) => { button.disabled = true; });
        let analysisGzip: string | undefined;
        let snapshotError: unknown;
        if (fixButtons.length) {
          try { analysisGzip = await gzipAnalysisSnapshot(analysisJson); }
          catch (error) { snapshotError = error; }
        }
        fixButtons.forEach((button) => {
          if (snapshotError) {
            if (button.nextElementSibling) button.nextElementSibling.textContent = `Repair launch unavailable: ${errorDetail(snapshotError)}`;
            return;
          }
          button.disabled = false;
          button.onclick = () => {
            const status = button.nextElementSibling;
            try {
              launchCategoryFix(manifest.fix_category_launcher_url!, analysis.url,
                button.dataset.tbFixCategory!, analysisProblemHref(currentHref, button.dataset.tbFixCategory!), window, manifest.build_url, analysisGzip);
              if (status) status.textContent = 'Opening the authenticated launcher…';
            } catch (error) {
              if (status) status.textContent = errorDetail(error);
            }
          };
        });
        const heading = panel.querySelector<HTMLElement>('#tb-analysis-title');
        if (heading) heading.focus({ preventScroll: true });
        const copy = panel.querySelector<HTMLButtonElement>('[data-tb-copy-link]');
        const copyStatus = panel.querySelector<HTMLElement>('[data-tb-copy-status]');
        const setCopyStatus = (message: string, failed: boolean) => {
          if (!copyStatus) return;
          copyStatus.textContent = message;
          copyStatus.classList.toggle('tb-shell-sr', !failed);
          copyStatus.classList.toggle('tb-analysis-copy-error', failed);
        };
        if (copy) copy.onclick = () => {
          if (!navigator.clipboard || typeof navigator.clipboard.writeText !== 'function') {
            setCopyStatus('Copy is unavailable; use the browser address bar.', true);
            return;
          }
          void navigator.clipboard.writeText(String(location.href || currentHref)).then(
            () => setCopyStatus('Problem link copied.', false),
            () => setCopyStatus('Could not copy the problem link.', true),
          );
        };
      })
      .catch((error) => failure(`Could not load analysis. ${errorDetail(error)}`));
    return;
  }

  // A ?zip= address renders immediately (this is the permalink path, and the one whose URL
  // already carries any tab/step deep link for the viewer to apply). A repeated `zip` param loads
  // every archive into one report.
  const initial = zipParamsFrom(String(location.href || ''));
  if (initial.length) {
    // Through the same append the reader's own paths use, so a link that repeats one archive URL
    // becomes one row rather than downloading and rendering that run twice.
    const staged = appendSources([], initial.map((url) => ({ url })));
    setSources(staged);
    loadSources(staged);
  }
}
