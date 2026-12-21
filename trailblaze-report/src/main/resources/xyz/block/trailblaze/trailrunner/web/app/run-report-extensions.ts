// The run report's extension points: the plain-data way an app that embeds the report HTML (a hosted
// run catalog, a CI page, the desktop app) changes what it shows without patching it. An embedder
// passes one `ReportExtensions` object to buildRunReportHtml or buildMultiReportHtml, which writes it
// into the document for the viewer to read.
//
// Code a trusted host runs in the page is the other seam, in run-report-tab-host.ts:
// `ReportHostOptions` (device artwork through RUN_REPORT_SHELL) and `ReportTabHost` (callbacks for a
// host that mounts Theater itself). Settings an embedder can state as data belong here; hooks that
// need the host's code belong there.
//
// To change the report for one embedder, add an extension point here, generic enough for any
// embedder to use, rather than patching the report in that embedder. Keep each one plain data:
// the document is often opened in a sandboxed frame, and an embedder's own names, routes and
// artwork stay out of this repository.

/** A run's detail tab, as the `tab` route parameter names it. */
export type ReportTab =
  | 'theater' | 'summary' | 'timeline' | 'replay' | 'lightbox' | 'video'
  | 'llm' | 'config' | 'recording' | 'device' | 'strings' | 'info';

/** The tabs a run can open on. Each opens only when the run has something to show in it. */
export type ReportOpeningTab = 'theater' | 'summary' | 'lightbox' | 'timeline';

export interface ReportExtensions {
  /**
   * Tabs to leave out, for an embedder that shows the same thing its own way. They leave the nav,
   * and a link naming one opens the run's opening tab instead. Timeline can't be hidden: every
   * other tab falls back to it.
   */
  hiddenTabs?: ReportTab[];
  /**
   * The tabs a finished run opens on, in order of preference: the first one the run has, and
   * that isn't hidden, wins. Defaults to `['theater', 'timeline']`. A run still in progress always
   * opens on the Timeline, which follows its newest row.
   */
  openOn?: ReportOpeningTab[];
}

const TABS: readonly ReportTab[] = ['theater', 'summary', 'timeline', 'replay', 'lightbox', 'video', 'llm', 'config', 'recording', 'device', 'strings', 'info'];
const OPENING_TABS: readonly ReportOpeningTab[] = ['theater', 'summary', 'lightbox', 'timeline'];
const DEFAULT_OPEN_ON: readonly ReportOpeningTab[] = ['theater', 'timeline'];

/** `ReportExtensions` with every default filled in, as the viewer uses it. */
export interface ResolvedReportExtensions {
  hiddenTabs: ReadonlySet<ReportTab>;
  openOn: readonly ReportOpeningTab[];
}

const listOf = <T extends string>(value: unknown, allowed: readonly T[]): T[] =>
  Array.isArray(value) ? value.filter((item): item is T => allowed.indexOf(item as T) >= 0) : [];

/**
 * Reads the extensions a document carries. Anything malformed or unknown is dropped rather than
 * failing the report, so an embedder built against a newer contract still renders on this viewer.
 */
export function resolveReportExtensions(raw: unknown): ResolvedReportExtensions {
  const value = raw && typeof raw === 'object' ? raw as Record<string, unknown> : {};
  const hiddenTabs = new Set(listOf(value.hiddenTabs, TABS).filter((tab) => tab !== 'timeline'));
  const openOn = listOf(value.openOn, OPENING_TABS);
  return { hiddenTabs, openOn: openOn.length ? openOn : DEFAULT_OPEN_ON };
}

/** The tab a finished run opens on: the first of `openOn` it has. `has` says whether it has one. */
export function reportOpeningTab(extensions: ResolvedReportExtensions, has: (tab: ReportOpeningTab) => boolean): ReportOpeningTab {
  return extensions.openOn.find((tab) => tab === 'timeline' || (!extensions.hiddenTabs.has(tab) && has(tab))) ?? 'timeline';
}
