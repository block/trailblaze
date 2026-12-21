// Self-contained report HTML assembly (moved from share-export.jsx; this is now the only copy):
// slims each session's derived data into the embedded payload and wraps it, the stylesheet, and
// the prebuilt viewer bundle into one offline document.
// Shared contract types come from the ambient run-report-types.d.ts (see its header for why it
// stays ambient rather than becoming module exports).
import { RUN_REPORT_CSS } from './run-report-css';
import { toSessionPayloads, traceStepCount, traceToolCallCount } from './run-report-extract';
import { inertScriptBody, tbBootLoaderHtml, toInertJson } from './run-report-payload';
import type { ReportExtensions } from './run-report-extensions';
import { embeddedViewerScript } from './run-report-viewer-bundle.macro' with { type: 'macro' };

// The exact classic-script source of the standalone viewer, prebuilt by the bun bundler and
// inlined here at transpile time (see run-report-viewer-bundle.macro.ts). Embedding a real bundle
// (instead of .toString()-serializing functions) lets the viewer live in ordinary modules.
const RUN_REPORT_VIEWER_SCRIPT: string = embeddedViewerScript();

// Assemble the full self-contained HTML document for ONE run. Thin wrapper over
// buildMultiReportHtml so the in-app Share button (browser) and the single-run case share one data
// contract. Optional generic event streams, the authored/recorded YAML, and pre-packed hierarchies
// (packSessionInputsHierarchies — the Share path compresses before serializing) ride alongside the
// trace, LLM calls, and screenshots. Pure: no fetch, no DOM — usable identically in browser and bun.
function buildRunReportHtml({ meta, trace, llmLogs, shots, events = null, attachments = null, derivedStreams = null, hierarchies = null, hierarchiesGz = null, spans = null, spansGz = null, visibleStrings = null, videoClip = null, videoClips = null, keepAttachmentObjectUrls = false, extensions }: { meta: RunMeta; trace: RawTraceRow[]; llmLogs: RawLlmRow[]; shots: Record<string, string>; events?: EventStream[] | null; attachments?: Record<string, string> | null; derivedStreams?: DerivedStreamStatus[] | null; hierarchies?: Record<string, unknown> | null; hierarchiesGz?: string | null; spans?: TracerSpan[] | null; spansGz?: string | null; visibleStrings?: VisibleStringsScreen[] | null; videoClip?: VideoClip | null; videoClips?: VideoClip[] | null; keepAttachmentObjectUrls?: boolean; extensions?: ReportExtensions }): string {
  return buildMultiReportHtml({
    generatedAt: (meta || {}).generatedAt || '',
    sessions: [{ meta, trace, llmLogs, shots, events, attachments, derivedStreams, hierarchies, hierarchiesGz, spans, spansGz, visibleStrings, videoClip, videoClips }],
    keepAttachmentObjectUrls,
    extensions,
  });
}

// Assemble the full self-contained HTML document for ONE OR MORE runs. Each session carries its own
// derived trace/llmLogs, screenshot map, and (optional) recording YAML. A single session opens
// straight on that run's detail (mirroring the old WASM report's single-session auto-advance); with
// several it opens on a pass/fail session index that drills into each run. Pure: callers supply
// already-derived data; no fetch, no DOM — identical in the browser and in bun.
// `selectorEngine` (optional) is the Kotlin/JS selector-engine bundle for the UI Inspector's
// suggestions, embedded ONCE per document — index-level, not per-session — as an inert JSON chunk
// the viewer inflates + evaluates on first inspector use. Callers gate it on hierarchies being
// present (see run-report-cli.ts): no hierarchies means no inspector, means dead weight.
// `keepAttachmentObjectUrls` opts ONE caller out of the blob: strip below: the zip viewer renders
// this HTML as the srcDoc of a same-origin iframe, where the object URLs the loading page minted
// over the archive's own bytes still resolve. Every other caller writes a document that outlives
// this page — a downloaded file, a POST to the daemon — so the default stays "strip".
// `extensions` is the embedding app's use of the report's extension points (run-report-extensions.ts).
function buildMultiReportHtml({ generatedAt, shareUrl, allRunsUrl, sessions, selectorEngine, keepAttachmentObjectUrls = false, extensions }: { generatedAt?: string; shareUrl?: string; allRunsUrl?: string; sessions: SessionInput[]; selectorEngine?: SelectorEnginePayload | null; keepAttachmentObjectUrls?: boolean; extensions?: ReportExtensions }): string {
  // Slimming, the llmLogs → llm rename, and lifting recording/original YAML off meta are shared with
  // the viewer shell's in-place hydration (toSessionPayloads in run-report-extract), so an embedded
  // payload and a shell-loaded one are the same shape. The clip hoist below is this path's alone:
  // it depends on the #tb-clip-<i> chunks only a document carries.
  const list: SessionPayload[] = toSessionPayloads({ generatedAt, sessions });
  // A clip is an object URL over bytes only the LOADING page holds, so it cannot survive into a
  // standalone document: carrying it would embed a `blob:` reference that resolves to nothing when
  // the file is reopened elsewhere, and Replay would badge the lane REC and then fail to play it.
  // Stripped at the serialization boundary rather than in toSessionPayloads, because the in-place
  // viewer payload it also builds is exactly where the clip belongs.
  //
  // Same rule, and the same exception, for attachment object URLs (the zip pipeline's resolution).
  // Embedded data:/linked attachment values stay either way — those are exactly what makes an
  // attachment portable. The exception is a document rendered straight back into this same page
  // (see the parameter's note): there the minting page is still alive, the URLs resolve, and
  // stripping the clip is what costs the zip viewer its Video tab entirely.
  if (!keepAttachmentObjectUrls) {
    list.forEach((s) => { s.videoClip = null; s.videoClips = null; });
    list.forEach((s) => {
      if (!s.attachments) return;
      const kept = Object.fromEntries(Object.entries(s.attachments).filter(([, uri]) => !/^blob:/i.test(String(uri))));
      s.attachments = Object.keys(kept).length ? kept : null;
    });
  }
  // Hoist each session's recording out of the main payload: it is the single largest blob a
  // session contributes and is only needed once a surface actually plays it. Keeping it out of the
  // payload the viewer JSON.parses at boot means first paint never waits on video bytes, and a
  // reader who never opens a run never pays to parse its video; the viewer resolves it lazily from
  // #tb-clip-<i> on first access. The clip's timing fields stay inline — they're two numbers and
  // the playback schedule reads them before anything decides to play. Only embedded bytes move: a
  // linked recording (a `--link-images` build) is a short URL, and leaving it inline is what lets
  // the export gate see that the run's frames live on a server without parsing the clip chunk.
  //
  // A multi-device session carries one recording per device, the start device's first: recording 0
  // in #tb-clip-<i> as ever, recording k ≥ 1 (companion k−1) in #tb-clip-<i>-<k> — the same key the
  // viewer's clip cache uses (see sessionClipAt), so a reader who only ever watches the seller never
  // parses the buyer's bytes either.
  const clips: Record<string, string> = {};
  const hoistClip = (video: VideoInfo, key: string): VideoInfo => {
    if (!(video.clip && /^data:/i.test(video.clip.uri || ''))) return video;
    clips[key] = video.clip.uri;
    return { ...video, clip: { ...video.clip, uri: '' } };
  };
  list.forEach((s, i) => {
    if (!s.video) return;
    const primary = hoistClip(s.video, String(i));
    const companions = (s.video.companions || []).map((c, k) => hoistClip(c, `${i}-${k + 1}`));
    s.video = companions.length ? { ...primary, companions } : primary;
  });
  // Split the document so boot time is independent of report size. The tiny #tb-index chunk (per
  // session: meta + per-call LLM token/cost summaries + the two trace-derived counts the run list
  // shows) and the viewer script come FIRST, so on a streaming multi-megabyte document the browser
  // can boot the viewer and paint the full run index while the heavy per-session chunks
  // (#tb-session-<i>, #tb-clip-<i>) are still arriving. The viewer JSON.parses one session
  // chunk only when that run is opened, so a 100-session report never parses 100 sessions' bytes
  // to show the list — and no single JSON string ever approaches the JS engine's
  // max-string-length ceiling.
  const indexEntries = list.map((s) => ({
    meta: s.meta,
    // The run list reads exactly three numeric fields per LLM call (call count, token totals, and
    // the cost total/sort). Instructions and response text stay in the session chunk, so the boot
    // index doesn't scale with LLM log size.
    llm: s.llm.map(({ inputTokens, outputTokens, totalCost }) => ({ inputTokens, outputTokens, totalCost })),
    stepCount: s.trace.length ? traceStepCount(s.trace) : null,
    toolCallCount: s.trace.length ? traceToolCallCount(s.trace) : (s.meta.steps != null ? s.meta.steps : null),
    // A short URL, carried so the index can tell a report that keeps files beside it (see
    // SessionPayload.eventsHref) before any session chunk is parsed: Download report reads it.
    ...(s.eventsHref ? { eventsHref: s.eventsHref } : {}),
  }));
  // Every embedded JSON chunk is an inert <script type="application/json"> the viewer reads back
  // with JSON.parse. That keeps megabytes of data out of the JS parser on the critical boot path
  // (a JS object literal blocks evaluation — and paint — until fully parsed). Security-wise this
  // is equivalent to the old object-literal embed: textContent → JSON.parse is not an HTML sink
  // (nothing is reinterpreted as markup), and every user-supplied field is still escaped at
  // render time. toInertJson keeps the `</script>`-closes-the-element escape in one place.
  const indexJson = toInertJson({ generatedAt: generatedAt || '', ...(shareUrl ? { shareUrl } : {}), ...(allRunsUrl ? { allRunsUrl } : {}), sessions: indexEntries });
  const clipChunks = (i: number) => Object.keys(clips).filter((key) => key === String(i) || key.indexOf(`${i}-`) === 0)
    .map((key) => `\n<script type="application/json" id="tb-clip-${key}">${toInertJson(clips[key])}</script>`).join('');
  const sessionChunks = list.map((s, i) => `<script type="application/json" id="tb-session-${i}">${toInertJson(s)}</script>` + clipChunks(i)).join('\n');
  // The selector engine rides LAST: it is never on the boot path (evaluated only when an inspector
  // selection commits), so on a streaming document it must not delay the session chunks ahead of it.
  const selectorEngineChunk = selectorEngine && (selectorEngine.js || selectorEngine.gz)
    ? `\n<script type="application/json" id="tb-selector-engine">${toInertJson({ ...(selectorEngine.js ? { js: selectorEngine.js } : {}), ...(selectorEngine.gz ? { gz: selectorEngine.gz } : {}) })}</script>`
    : '';
  const escText = (s: string) => s.replace(/[<>&]/g, (c) => ({ '<': '&lt;', '>': '&gt;', '&': '&amp;' }[c]));
  const heading = list.length === 1 ? (list[0].meta.title || 'Trailblaze run') : 'Trailblaze Report';
  const title = escText(list.length === 1 ? heading + ' · Trailblaze run' : heading);
  // The #tb-boot loader lives INSIDE #app and BEFORE the data scripts: it's plain markup styled by
  // the already-parsed head CSS (theme included), so it paints while the index is still being
  // parsed. The viewer's first render replaces #app's content, which removes it.
  return `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0" />
<title>${title}</title>
<script>(()=>{let theme='dark';try{const saved=localStorage.getItem('trailblaze-report-theme');theme=saved==='light'||saved==='dark'?saved:(matchMedia('(prefers-color-scheme: light)').matches?'light':'dark')}catch(e){theme=typeof matchMedia==='function'&&matchMedia('(prefers-color-scheme: light)').matches?'light':'dark'}document.documentElement.dataset.theme=theme})()</script>
<style>${RUN_REPORT_CSS}</style>
</head>
<body>
<div id="app">${tbBootLoaderHtml(heading)}</div>
<script type="application/json" id="tb-index">${indexJson}</script>${extensions ? `
<script type="application/json" id="tb-extensions">${toInertJson(extensions)}</script>` : ''}
<script>${inertScriptBody(RUN_REPORT_VIEWER_SCRIPT)}</script>
${sessionChunks}${selectorEngineChunk}
</body>
</html>`;
}

export { buildRunReportHtml, buildMultiReportHtml };
