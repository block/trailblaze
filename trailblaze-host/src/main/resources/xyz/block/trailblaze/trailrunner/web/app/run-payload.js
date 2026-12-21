// Assembles a run-report payload from LIVE daemon data. Two producers need that payload and differ
// only in how the screenshots are carried:
//
//   - the in-app Share button (share-export.tsx) EMBEDS each frame as a data URI, so the saved
//     .html is one portable file that opens with no daemon;
//   - the daemon-served live report document (report-live.html) LINKS each frame to `/static/`, so
//     the page renders without downloading a byte of image data.
//
// Everything else — the run `meta`, the recording/original YAML, the event streams — is identical,
// so it lives here once instead of being re-derived per producer. The screenshot file list comes
// from run-report-core's traceScreenshotFiles, the same walk the CLI and zip report generators use.
//
// Plain JS (classic <script>, no transpile step) with a CommonJS tail so app/run-payload.test.ts can
// require it. run-report-core's globals and `fetch` are resolved off the global scope by default and
// overridable through the trailing `deps` argument — that is what the unit tests inject.
(function () {
  'use strict';

  function resolve(overrides) {
    var g = typeof globalThis !== 'undefined' ? globalThis : {};
    var o = overrides || {};
    return {
      fetch: o.fetch || (typeof g.fetch === 'function' ? g.fetch.bind(g) : null),
      traceScreenshotFiles: o.traceScreenshotFiles || g.traceScreenshotFiles,
      packSessionInputsHierarchies: o.packSessionInputsHierarchies || g.packSessionInputsHierarchies,
      originalYamlFromLogs: o.originalYamlFromLogs || g.originalYamlFromLogs,
      collectStreamAttachmentRefs: o.collectStreamAttachmentRefs || g.collectStreamAttachmentRefs,
      // The attachment resolution policy, over the same channel as the detector above — it is
      // defined once in run-report-events.ts and re-exported by run-report-core, so this surface,
      // the bun driver and the zip viewer cannot drift apart on what may be embedded.
      ATTACHMENT_INLINE_MAX_BYTES: o.ATTACHMENT_INLINE_MAX_BYTES || g.ATTACHMENT_INLINE_MAX_BYTES,
      MAX_ATTACHMENTS_PER_SESSION: o.MAX_ATTACHMENTS_PER_SESSION || g.MAX_ATTACHMENTS_PER_SESSION,
      ATTACHMENT_EMBED_MAX_TOTAL_BYTES: o.ATTACHMENT_EMBED_MAX_TOTAL_BYTES || g.ATTACHMENT_EMBED_MAX_TOTAL_BYTES,
      ATTACHMENT_MIME: o.ATTACHMENT_MIME || g.ATTACHMENT_MIME,
      isSafeSessionRelativePath: o.isSafeSessionRelativePath || g.isSafeSessionRelativePath,
      // The tracer-span slimmer and its size cap, from run-report-trace-spans.ts by the same route,
      // so a live or Shared report carries the same `trace.json` spans a CLI-built one does.
      slimTracerSpans: o.slimTracerSpans || g.slimTracerSpans,
      MAX_TRACE_BYTES: o.MAX_TRACE_BYTES || g.MAX_TRACE_BYTES,
      // The run's warnings reader (run-report-warnings.ts) and its size cap, by the same route.
      runWarningsFromSurveys: o.runWarningsFromSurveys || g.runWarningsFromSurveys,
      MAX_SURVEYS_BYTES: o.MAX_SURVEYS_BYTES || g.MAX_SURVEYS_BYTES,
      SURVEYS_FILE: o.SURVEYS_FILE || g.SURVEYS_FILE,
      // The failed-derived-stream reader beside it, and the merge both report paths use.
      runWarningsFromDerivedStreams: o.runWarningsFromDerivedStreams || g.runWarningsFromDerivedStreams,
      DERIVED_MANIFEST_PATH: o.DERIVED_MANIFEST_PATH || g.DERIVED_MANIFEST_PATH,
      MAX_DERIVED_MANIFEST_BYTES: o.MAX_DERIVED_MANIFEST_BYTES || g.MAX_DERIVED_MANIFEST_BYTES,
      mergeRunWarnings: o.mergeRunWarnings || g.mergeRunWarnings,
      // The capture logs' strings reader, from run-report-visible-strings.ts the same way.
      extractVisibleStrings: o.extractVisibleStrings || g.extractVisibleStrings,
      visibleStringsShotFiles: o.visibleStringsShotFiles || g.visibleStringsShotFiles,
      // The frames saved from the recording for captures with no screenshot, by the same route.
      captureFrameFiles: o.captureFrameFiles || g.captureFrameFiles,
      // The shared events-file pipeline, for derived streams and native stage projections.
      buildEventStream: o.buildEventStream || g.buildEventStream,
      applyDerivedLanes: o.applyDerivedLanes || g.applyDerivedLanes,
      derivedStreamStatus: o.derivedStreamStatus || g.derivedStreamStatus,
      parseDeviceClockSync: o.parseDeviceClockSync || g.parseDeviceClockSync,
      MAX_EVENT_STREAM_BYTES: o.MAX_EVENT_STREAM_BYTES || g.MAX_EVENT_STREAM_BYTES,
      MAX_EVENT_STREAMS_TOTAL_CHARS: o.MAX_EVENT_STREAMS_TOTAL_CHARS || g.MAX_EVENT_STREAMS_TOTAL_CHARS,
      DEVICE_CLOCK_MAX_BYTES: o.DEVICE_CLOCK_MAX_BYTES || g.DEVICE_CLOCK_MAX_BYTES,
    };
  }

  function apiUrl(sessionId, suffix) {
    return '/trailrunner/api/session/' + encodeURIComponent(sessionId) + '/' + suffix;
  }

  // encodeURIComponent leaves `'` alone, and the report's own image-src check rejects a quote rather
  // than reason about the attribute it would land in, so a frame from a file with an apostrophe in
  // its name would silently not render. Encode it here. `file` may be a session-RELATIVE path (an
  // attachment under attachments/), so encoding runs per segment — its separators must stay
  // separators for the daemon's /static tree to resolve the nested file.
  function staticUrl(sessionId, file) {
    var part = function (v) { return encodeURIComponent(v).replace(/'/g, '%27'); };
    return '/static/' + part(sessionId) + '/' + String(file).split('/').map(part).join('/');
  }

  function humanDuration(ms) {
    if (!ms || ms < 0) return '—';
    if (ms < 1000) return ms + 'ms';
    if (ms < 60000) return (ms / 1000).toFixed(1) + 's';
    var m = Math.floor(ms / 60000);
    var s = Math.round((ms - m * 60000) / 1000);
    return m + 'm ' + s + 's';
  }

  // A run's log records in the order the report is derived from: by each record's own timestamp.
  //
  // The daemon serves them in log-FILENAME order instead, and the two disagree — a driver action and
  // the tool call it belongs to are written under sequential filenames but land microseconds apart,
  // sometimes in the other order. Filename order therefore splits a pair the extractor would have
  // folded into one step, and the same run reads as more steps here than in its exported report,
  // which is built from a timestamp-sorted snapshot (SessionLogSnapshot). Sorting here is what makes
  // the two agree.
  //
  // Stable, and records with no parseable timestamp keep their filename order and sort first — the
  // same rule the snapshot applies, because a hex-prefixed log filename carries no sequence at all.
  function orderLogsForExtraction(records) {
    return (records || []).map(function (r, i) {
      return { r: r, i: i, t: r && typeof r.timestamp === 'string' ? instantKey(r.timestamp) : null };
    }).sort(function (a, b) {
      if (a.t === null || b.t === null) return a.t === b.t ? a.i - b.i : (a.t === null ? -1 : 1);
      if (a.t.ms !== b.t.ms) return a.t.ms - b.t.ms;
      if (a.t.sub !== b.t.sub) return a.t.sub - b.t.sub;
      return a.i - b.i;
    }).map(function (x) { return x.r; });
  }

  // An ISO-8601 instant as a sortable { ms, sub } pair. Date.parse stops at the millisecond, but the
  // records this sort exists to put in order — a driver action and the tool call it belongs to —
  // land microseconds apart, so a millisecond-only key calls them equal and the tiebreak falls back
  // to the very filename order being corrected. `sub` carries the digits past the millisecond.
  function instantKey(ts) {
    var ms = Date.parse(ts);
    if (isNaN(ms)) return null;
    var frac = /\.(\d+)/.exec(ts);
    return { ms: ms, sub: frac ? Number((frac[1] + '000000000').slice(3, 9)) : 0 };
  }

  // `/api/sessions` wire DTO → the UI-shaped session object the report producers read. The React app
  // gets this shape from useSessions(); a document without the React app (report-live.html) produces
  // the SAME shape here, so runMeta below has exactly one input contract.
  function normalizeSummary(wire) {
    var w = wire || {};
    return {
      id: w.id,
      title: w.title || w.id,
      status: w.status || 'unknown',
      target: w.target || '',
      device: w.device || w.platform || '',
      platform: w.platform || null,
      appId: w.appId || null,
      appVersionName: w.appVersionName || null,
      appVersionCode: w.appVersionCode || null,
      appBuildNumber: w.appBuildNumber || null,
      dur: humanDuration(w.durationMs),
      ago: w.timestampMs ? new Date(w.timestampMs).toLocaleString() : '',
      err: w.error || null,
      trailId: w.trailId || null,
      ...(w.trailSourceUrl ? { trailSourceUrl: w.trailSourceUrl } : {}),
      ...(w.context ? { context: w.context } : {}),
      metadata: w.metadata || null,
      imported: !!w.imported,
      timestampMs: w.timestampMs || 0,
    };
  }

  // Pure: session summary + trace + side channels → the report's `meta`.
  function runMeta(args) {
    var a = args || {};
    var s = a.s || {};
    var trace = a.trace || [];
    // The report's vocabulary for a self-healed run is a PASSING run carrying a marker, which is
    // what RunReportGenerator emits for one. The daemon instead reports a status of its own
    // ("healed"), which the viewer recognizes as no outcome at all, and a run that self-healed but
    // ended on a plain pass says nothing in its status either. So read the same two sources the CLI
    // report reads: the status, and the self-heal the trace itself recorded.
    var healed = String(s.status || '').toLowerCase() === 'healed';
    var selfHealed = healed || trace.some(function (t) { return !!(t && t.selfHeal); });
    return {
      title: s.title || s.id || 'Trailblaze run',
      status: healed ? 'passed' : (s.status || 'unknown'),
      ...(selfHealed ? { selfHeal: true } : {}),
      target: s.target || null,
      appId: s.appId || null,
      // "5.58.0.0 (67500009)" — same display rule as the Info tab and RunReportGenerator.
      appVersion: s.appVersionName
        ? s.appVersionName + ((s.appBuildNumber || s.appVersionCode) ? ' (' + (s.appBuildNumber || s.appVersionCode) + ')' : '')
        : (s.appBuildNumber || s.appVersionCode || null),
      device: s.device || null,
      platform: s.platform || null,
      duration: s.dur || null,
      ranAt: s.timestampMs ? new Date(s.timestampMs).toLocaleString() : (s.ago || null),
      steps: trace.length,
      trailId: s.trailId || null,
      ...(s.trailSourceUrl ? { trailSourceUrl: s.trailSourceUrl } : {}),
      ...(s.context ? { context: s.context } : {}),
      ...(s.metadata && Object.keys(s.metadata).length ? { metadata: s.metadata } : {}),
      cmd: a.cmd || null,
      error: s.err || null,
      recordingYaml: a.recordingYaml || null,
      originalYaml: a.originalYaml || null,
      ...(a.warnings && a.warnings.length ? { warnings: a.warnings } : {}),
      generatedAt: a.generatedAt || new Date().toLocaleString(),
    };
  }

  // Best-effort CLI command to reproduce a run, which the report offers on its Info tab. Replays of
  // an existing trail map to `trailblaze run <file>`; ad-hoc objectives (Blaze) map to
  // `trailblaze step "<objective>"`. Device is platform-only — the per-device id isn't persisted on
  // the session record.
  function cliRerunCommand(s, sourceTrail) {
    var dev = s.platform ? ' --device ' + s.platform : '';
    if (s.trailId) {
      // `run` reads the target from the trail file's own config.target — it has no --target flag
      // (that lives on `step`/`tool`), so we don't pass one here.
      var path = (sourceTrail && sourceTrail.path) || s.trailId;
      return 'trailblaze run ' + path + dev;
    }
    // Ad-hoc objective (Blaze): `step` takes the target explicitly. Escape backslashes before quotes
    // so the double-quoted shell argument can't be broken out of.
    var tgt = s.target ? ' --target ' + s.target : '';
    var objective = (s.title || '').replace(/\\/g, '\\\\').replace(/"/g, '\\"');
    return 'trailblaze step "' + objective + '"' + dev + tgt;
  }

  // The same command for a caller holding only the session summary. A trail's FILE PATH lives in the
  // trails index rather than on the session record, so resolve it there; a failed lookup falls back
  // to the trail's id, exactly as the app's own Info panel does before its index has loaded.
  async function fetchRerunCommand(summary, deps) {
    var s = summary || {};
    if (!s.trailId) return cliRerunCommand(s, null);
    try {
      var res = await resolve(deps).fetch('/trailrunner/api/trails');
      if (!res.ok) return cliRerunCommand(s, null);
      var raw = await res.json();
      var trail = ((raw && raw.trails) || []).filter(function (t) { return t && t.id === s.trailId; })[0];
      return cliRerunCommand(s, trail || null);
    } catch (e) { return cliRerunCommand(s, null); }
  }

  // Chunked so a multi-hundred-KB screenshot can't blow the argument limit of a single apply().
  function base64(bytes) {
    var out = '';
    for (var i = 0; i < bytes.length; i += 0x8000) out += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
    return btoa(out);
  }

  // A response body read under a byte ceiling: the declared Content-Length is refused before
  // anything is fetched, then the stream is measured chunk by chunk and cancelled the moment it
  // goes over. Buffering first and checking the length after would let a ref that under-declares
  // its size — stale metadata, or a crafted one — still pull an arbitrarily large body into memory.
  // A fetch without a readable body (a shim, an older webview) falls back to buffer-then-check.
  async function readBodyWithinLimit(res, maxBytes) {
    if (maxBytes == null) return new Uint8Array(await res.arrayBuffer());
    var declared = Number((res.headers && res.headers.get && res.headers.get('content-length')) || NaN);
    if (isFinite(declared) && declared > maxBytes) return null;
    var reader = res.body && typeof res.body.getReader === 'function' ? res.body.getReader() : null;
    if (!reader) {
      var whole = await res.arrayBuffer();
      return whole.byteLength > maxBytes ? null : new Uint8Array(whole);
    }
    var chunks = [];
    var total = 0;
    for (;;) {
      var step = await reader.read();
      if (step.done) break;
      total += step.value.length;
      if (total > maxBytes) { try { await reader.cancel(); } catch (e) { /* already closed */ } return null; }
      chunks.push(step.value);
    }
    var bytes = new Uint8Array(total);
    var at = 0;
    chunks.forEach(function (chunk) { bytes.set(chunk, at); at += chunk.length; });
    return bytes;
  }

  // opts.type overrides the response's content-type (an attachment's declared MIME must win over a
  // static route's generic guess); opts.maxBytes caps the body, enforced as it arrives.
  async function fetchAsDataUrl(url, fetchFn, opts) {
    var o = opts || {};
    try {
      var res = await fetchFn(url);
      if (!res || !res.ok) return null;
      var body = await readBodyWithinLimit(res, o.maxBytes);
      if (!body) return null;
      var type = o.type || String((res.headers && res.headers.get('content-type')) || '').split(';')[0].trim().toLowerCase();
      return 'data:' + (type || 'image/png') + ';base64,' + base64(body);
    } catch (e) { return null; }
  }

  // Every screenshot the trace references (parents plus folded children, deduped by filename) as a
  // { filename -> src } map. `mode`:
  //   'embed' fetches the bytes and inlines them as data URIs, reporting onProgress(done, total);
  //   'link'  points at the daemon's /static/ tree and fetches nothing — a linked report must not
  //           download the images, that is the whole point of linking them.
  // `visibleStrings` adds the frames the Strings tab shows that the trace never references.
  // `frameFiles` adds the frames saved from the recording for captures with no screenshot — only
  // when embedding, which drops a file that isn't there. A link can't tell a missing file from a
  // present one, and the page it lands in has the recording to take those frames from.
  async function collectShots(trace, sessionId, mode, onProgress, deps, visibleStrings, frameFiles) {
    var d = resolve(deps);
    var files = d.traceScreenshotFiles(trace);
    if (visibleStrings && typeof d.visibleStringsShotFiles === 'function') {
      d.visibleStringsShotFiles(visibleStrings).forEach(function (f) { if (files.indexOf(f) < 0) files.push(f); });
    }
    if (mode !== 'link') (frameFiles || []).forEach(function (f) { if (files.indexOf(f) < 0) files.push(f); });
    var shots = {};
    // A farm capture recorded under an http(s) URL is not in the session tree: the browser loads it
    // from there, in either mode, and it is never fetched here. Reserialized, like the CLI's
    // remoteShotValue, because the viewer interpolates a shot into `src="…"` unescaped.
    var remote = function (f) { return /^https?:\/\//i.test(f); };
    files.filter(remote).forEach(function (f) {
      try { shots[f] = new URL(f).href; } catch (e) { shots[f] = f.replace(/"/g, '%22'); }
    });
    files = files.filter(function (f) { return !remote(f); });
    if (mode === 'link') {
      files.forEach(function (f) { shots[f] = staticUrl(sessionId, f); });
      return shots;
    }
    var done = 0;
    if (onProgress) onProgress(0, files.length);
    for (var i = 0; i < files.length; i++) {
      var data = await fetchAsDataUrl(staticUrl(sessionId, files[i]), d.fetch);
      if (data) shots[files[i]] = data;
      done++;
      if (onProgress) onProgress(done, files.length);
    }
    return shots;
  }

  // Attachment refs embedded in the session's event streams (see AttachmentRef in trailblaze-models
  // and collectStreamAttachmentRefs in run-report-core), resolved into the payload's
  // `attachments` map the same two ways as screenshots:
  //   'link'  → the daemon's /static tree (the bytes live at <sessionDir>/<path>), fetching nothing;
  //   'embed' → data URIs, but only browser-renderable media types at or under the inline cap — the
  //             exported file must stay portable, not carry arbitrary megabytes. Anything left out
  //             of the map renders as the viewer's "in the session bundle, not embedded" note.
  async function collectAttachments(streams, sessionId, mode, deps) {
    var d = resolve(deps);
    if (!streams || typeof d.collectStreamAttachmentRefs !== 'function') return null;
    // Shared policy, read through `deps` like the detector — see resolve(). A bundle too old to
    // export them leaves this surface resolving nothing rather than silently applying a second
    // set of limits. ALL FIVE, not just the ones that would throw: a missing ceiling degrades to
    // NO ceiling, since `n > undefined` is false and `readBodyWithinLimit(res, undefined)` reads
    // the whole body — an unbounded fetch, which is worse than a second copy of the limit.
    if (typeof d.isSafeSessionRelativePath !== 'function' || !d.ATTACHMENT_MIME
      || !d.ATTACHMENT_INLINE_MAX_BYTES || !d.MAX_ATTACHMENTS_PER_SESSION
      || !d.ATTACHMENT_EMBED_MAX_TOTAL_BYTES) return null;
    var inlineMaxBytes = d.ATTACHMENT_INLINE_MAX_BYTES;
    var maxPerSession = d.MAX_ATTACHMENTS_PER_SESSION;
    // Prototype-free: the keys are bundle-authored file names and the shared path rule accepts any
    // single segment, so on a plain `{}` an attachment named `constructor` would dedupe itself away
    // before it was ever fetched.
    var seen = Object.create(null);
    var picked = d.collectStreamAttachmentRefs(streams).filter(function (ref) {
      if (!d.isSafeSessionRelativePath(ref.path) || seen[ref.path]) return false;
      seen[ref.path] = true;
      return true;
    });
    if (picked.length > maxPerSession) {
      console.error('attachments: resolving only the first ' + maxPerSession + ' of ' + picked.length + ' referenced attachment files');
      picked = picked.slice(0, maxPerSession);
    }
    // Prototype-free for the same reason, and one more: `attachments['__proto__'] = url` on a plain
    // object sets nothing at all — the assignment goes through Object.prototype's setter and the
    // entry silently never exists. The map is serialized as JSON, where a null prototype is invisible.
    var attachments = Object.create(null);
    // Aggregate budget for embed mode, charged in ENCODED bytes because that is what the exported
    // HTML carries and what Share posts back: the per-file cap and the count ceiling together still
    // permit ~137 MiB of base64, and the daemon's share route refuses HTML over 64 MiB — so an
    // unbudgeted session inside every other limit fails to save at all. Charged from the data URI
    // actually produced rather than the declared size, so a lying ref cannot spend less than it costs.
    var embedBudget = d.ATTACHMENT_EMBED_MAX_TOTAL_BYTES;
    var skippedForBudget = 0;
    for (var i = 0; i < picked.length; i++) {
      var ref = picked[i];
      if (mode === 'link') {
        attachments[ref.path] = staticUrl(sessionId, ref.path);
        continue;
      }
      if (!d.ATTACHMENT_MIME.test(ref.mimeType)) continue;
      if (ref.sizeBytes > inlineMaxBytes) continue;
      var data = await fetchAsDataUrl(staticUrl(sessionId, ref.path), d.fetch, {
        type: ref.mimeType.toLowerCase(),
        // The declared size gated the fetch; the arriving body enforces the cap against a lying ref,
        // which is why it is measured as it streams rather than after it is all in memory.
        maxBytes: inlineMaxBytes,
      });
      if (!data) continue;
      if (data.length > embedBudget) { skippedForBudget++; continue; }
      embedBudget -= data.length;
      attachments[ref.path] = data;
    }
    if (skippedForBudget) {
      console.error('attachments: ' + skippedForBudget + ' attachment(s) left as bundle-only notes to keep the embedded total under ' + d.ATTACHMENT_EMBED_MAX_TOTAL_BYTES + ' bytes');
    }
    return Object.keys(attachments).length ? attachments : null;
  }

  // Best-effort fetch of the session's recorded .trail.yaml so the report's Recording tab matches
  // the headless `trailblaze report` output. Failure is non-fatal — the tab just won't show.
  async function fetchRecordingYaml(sessionId, d) {
    try {
      var res = await d.fetch(apiUrl(sessionId, 'export'));
      if (!res.ok) return null;
      var text = await res.text();
      return text && text.trim() ? text : null;
    } catch (e) { return null; }
  }

  async function fetchOriginalYaml(sessionId, d, logs) {
    try {
      if (logs) return d.originalYamlFromLogs(logs);
      var res = await d.fetch(apiUrl(sessionId, 'logs'));
      if (!res.ok) return null;
      return d.originalYamlFromLogs(await res.json());
    } catch (e) { return null; }
  }

  // A session file's text, or null when it is missing, over [maxBytes], or unreadable.
  async function fetchSessionText(sessionId, file, d, maxBytes) {
    try {
      var res = await d.fetch(staticUrl(sessionId, file));
      if (!res.ok) return null;
      var body = await readBodyWithinLimit(res, maxBytes);
      return body ? new TextDecoder().decode(body) : null;
    } catch (e) { return null; }
  }

  // Far past any real manifest, as the CLI report's cap on `events/derived.json`.
  var DERIVED_MANIFEST_MAX_BYTES = 1024 * 1024;
  // A derived stream is built in full only within the daemon's own per-stream read cap
  // (EVENTS_MAX_BYTES_PER_STREAM), so it is never bigger than the bounded prefix it replaces, and all
  // of them together stay far under what Share uploads (SHARE_HTML_MAX_BYTES, 64 MiB). Past either, a
  // stream keeps the daemon's bounded, truncated version.
  var DERIVED_STREAM_MAX_BYTES = 2 * 1000 * 1000;
  var DERIVED_STREAMS_MAX_TOTAL_BYTES = 16 * 1024 * 1024;

  // The derived streams `events/derived.json` lists, of those in [ids] (the daemon's streams), built
  // from their files by the same buildEventStream the CLI and zip reports run: each row keeps its own
  // card and is converted on its device's clock, and the manifest gives the lane its title and opens
  // it. The daemon's generic event DTO keeps neither, so without this one session would render
  // differently here. Native-mark candidates share these bounded source reads, but contribute only
  // a stage projection: generic events, counts and truncation remain the daemon's. Unreadable,
  // over-budget or nonmatching sources stay generic. No native reads for wholly unmarked streams.
  async function fetchDerivedStreams(sessionId, streams, d) {
    if (typeof d.buildEventStream !== 'function' || typeof d.applyDerivedLanes !== 'function') return null;
    var json = await fetchSessionText(sessionId, 'events/derived.json', d, DERIVED_MANIFEST_MAX_BYTES);
    var listed;
    try { listed = (json && JSON.parse(json).streams) || {}; } catch (e) { listed = {}; json = null; }
    var derived = streams.filter(function (s) { return Object.prototype.hasOwnProperty.call(listed, s.streamId); });
    // Only a native top-level mark already in the returned prefix warrants another source read.
    // The DTO deliberately retains its old zero for missing time; it cannot establish stage timing.
    var native = streams.filter(function (s) {
      return derived.indexOf(s) < 0 && (s.events || []).some(function (e) {
        return e.data && typeof e.data === 'object' && !Array.isArray(e.data) && Object.prototype.hasOwnProperty.call(e.data, '$stage');
      });
    });
    var sources = derived.concat(native); // existing derived reads retain priority within the budget
    if (!sources.length) return null;
    var clockText = typeof d.parseDeviceClockSync === 'function'
      ? await fetchSessionText(sessionId, 'session_device_clock.json', d, d.DEVICE_CLOCK_MAX_BYTES || 4 * 1024 * 1024)
      : null;
    var clockSync = clockText ? d.parseDeviceClockSync(clockText) : null;
    var left = Math.min(d.MAX_EVENT_STREAMS_TOTAL_CHARS || Infinity, DERIVED_STREAMS_MAX_TOTAL_BYTES);
    var byId = Object.create(null), stageById = Object.create(null);
    for (var i = 0; i < sources.length && left > 0; i++) {
      var source = sources[i], file = 'events/' + source.streamId + '.ndjson';
      if (native.indexOf(source) >= 0 && (typeof d.isSafeSessionRelativePath !== 'function' || !d.isSafeSessionRelativePath(file))) continue;
      var cap = Math.min(d.MAX_EVENT_STREAM_BYTES || Infinity, DERIVED_STREAM_MAX_BYTES, left);
      var text = await fetchSessionText(sessionId, file, d, cap);
      if (text == null) continue;
      left -= text.length;
      try {
        var lines = text.split('\n');
        var built = d.buildEventStream(source.streamId + '.ndjson', lines, [], undefined, clockSync);
        if (!built) continue;
        if (derived.indexOf(source) >= 0) byId[source.streamId] = built;
        else {
          var stage = stageForPrefix(built, source, lines);
          if (stage.length) stageById[source.streamId] = stage;
        }
      } catch (e) { /* stays generic */ }
    }
    return { json: json, listed: derived.map(function (s) { return s.streamId; }), byId: byId, stageById: stageById };
  }

  // Project only a matching daemon prefix, never later file arrivals or a changed source. Timing
  // comes exclusively from buildEventStream's original NDJSON + measured-clock validation. Mapping
  // its absent time to the DTO's historic zero here checks compatibility, NOT mark eligibility.
  function stageForPrefix(built, source, lines) {
    var events = source.events || [], rows = built.rows;
    var entries = rows || built.events || [], originals;
    if (built.name !== source.streamId || entries.length < events.length) return [];
    for (var i = 0; i < events.length; i++) {
      var entry = entries[i], event = events[i];
      var data = rows ? JSON.stringify(entry.raw && entry.raw[0]) : entry.d;
      var expected = JSON.stringify(event.data);
      if (event.data === null) {
        // decodeEventLine retains an explicit-null envelope; the JVM reader keeps JsonNull.
        // Consult the original line so a payload that itself resembles an envelope is NOT unwrapped.
        if (!originals) originals = lines.map(function (line) {
          try { return JSON.parse(line); } catch (e) { return null; }
        }).filter(function (value) { return value && typeof value === 'object'; });
        var original = originals[i];
        if (original && typeof original.timeMs === 'number' && original.data === null) expected = JSON.stringify(original);
      }
      if ((entry.t == null ? 0 : entry.t) !== event.timeMs ||
          (entry.clock || null) !== (event.clock || null) || data !== expected) return [];
    }
    return (built.stage || []).filter(function (mark) { return mark.index < events.length; });
  }

  // Every stream the session's `events/derived.json` lists, with its rows, time taken and error, for
  // Run details, as the CLI report lists them. Null when there is no manifest.
  async function fetchDerivedStreamStatus(sessionId, d) {
    if (typeof d.derivedStreamStatus !== 'function') return null;
    try {
      var list = d.derivedStreamStatus(await fetchSessionText(sessionId, 'events/derived.json', d, DERIVED_MANIFEST_MAX_BYTES));
      return list.length ? list : null;
    } catch (e) { return null; }
  }

  // Normalize the live route's generic event-stream DTO into the compact report shape. This carries
  // generic plugin event streams from any producer into the report.
  async function fetchReportEvents(sessionId, d) {
    try {
      var res = await d.fetch(apiUrl(sessionId, 'events'));
      if (!res.ok) return null;
      var raw = await res.json();
      var derived = await fetchDerivedStreams(sessionId, (raw && raw.streams) || [], d);
      var own = function (s) { return !!(derived && Object.prototype.hasOwnProperty.call(derived.byId, s.streamId)); };
      var streams = ((raw && raw.streams) || []).filter(function (s) { return !own(s); }).map(function (s) {
        // A derived stream left generic keeps its id, which the manifest's lane title and default are keyed by.
        var derivedId = derived && derived.listed.indexOf(s.streamId) >= 0;
        var stage = derived && derived.stageById[s.streamId];
        return {
          // Labels can alias; occurrence identity uses the owning source, as file-built reports do.
          name: derivedId || stage ? s.streamId : (s.label || s.streamId),
          ...(stage ? { stage: stage, title: s.label || s.streamId } : {}),
          total: s.count || (s.events || []).length,
          truncated: !!s.truncated,
          events: (s.events || []).map(function (e) {
            var event = { t: e.timeMs == null ? null : e.timeMs, d: JSON.stringify(e.data == null ? e : e.data) };
            // Still on the device clock (nothing measured to convert with), as the static report marks it.
            if (e.clock === 'device') event.clock = 'device';
            return event;
          }),
        };
      });
      if (derived) {
        // In the daemon's order; only streams it lists were built, so one gone since stays gone.
        ((raw && raw.streams) || []).filter(own).forEach(function (s) { streams.push(derived.byId[s.streamId]); });
        d.applyDerivedLanes(streams, derived.json);
      }
      return streams.length ? streams : null;
    } catch (e) { return null; }
  }

  // The app's analytics capture (Trail Runner interleaves these into its timeline as their own
  // category) as one more report event stream, so embedding the report doesn't lose them. Same
  // stream shape as the generic streams above; the analytics DTO's own fields land in the row
  // payload the reader expands.
  async function fetchAnalyticsStream(sessionId, d) {
    try {
      var res = await d.fetch(apiUrl(sessionId, 'analytics'));
      if (!res.ok) return null;
      var raw = await res.json();
      var events = (raw && raw.events) || [];
      if (!events.length) return null;
      return {
        name: 'Analytics',
        total: events.length,
        truncated: false,
        events: events.map(function (e) {
          return {
            t: e.timeMs == null ? null : e.timeMs,
            // Properties first: they are app-supplied, so a property called `name` or `source` must
            // not take the place of the event's own identity in what the reader sees.
            d: JSON.stringify({ ...(e.properties || {}), name: e.name, source: e.source || null }),
          };
        }),
      };
    } catch (e) { return null; }
  }

  // The session's `trace.json` (what TrailblazeTracer recorded around the run), off the daemon's
  // /static tree, slimmed to the TracerSpan shape the Perfetto export reads. A session that recorded
  // no trace 404s, and a run-report-core too old to publish the slimmer leaves the report span-less.
  // The driver's own size cap applies, read from the response's declared length when it has one.
  async function fetchTraceSpans(sessionId, d) {
    try {
      if (typeof d.slimTracerSpans !== 'function') return null;
      var res = await d.fetch(staticUrl(sessionId, 'trace.json'));
      if (!res.ok) return null;
      var declared = res.headers && typeof res.headers.get === 'function' ? Number(res.headers.get('content-length')) : NaN;
      if (d.MAX_TRACE_BYTES && declared > d.MAX_TRACE_BYTES) {
        console.error('trace: skipping trace.json — ' + declared + ' bytes is over the ' + d.MAX_TRACE_BYTES + '-byte cap');
        return null;
      }
      // Capped in bytes as the body arrives, so a missing or understated Content-Length cannot
      // buffer an unbounded response.
      var body = await readBodyWithinLimit(res, d.MAX_TRACE_BYTES || undefined);
      if (!body) return null;
      return d.slimTracerSpans(JSON.parse(new TextDecoder().decode(body)));
    } catch (e) { return null; }
  }

  // The run's warnings, from the session's `surveys.json` off the daemon's /static tree, there once
  // a report has run its warning surveys over the session, then each derived stream that failed in
  // `events/derived.json`. A session with neither file 404s both, and a run-report-core too old to
  // publish a reader leaves out that kind of warning.
  async function fetchRunWarnings(sessionId, d) {
    var both = await Promise.all([
      fetchWarningFile(sessionId, d, d.SURVEYS_FILE, d.MAX_SURVEYS_BYTES, d.runWarningsFromSurveys),
      fetchWarningFile(sessionId, d, d.DERIVED_MANIFEST_PATH, d.MAX_DERIVED_MANIFEST_BYTES, d.runWarningsFromDerivedStreams),
    ]);
    var surveys = both[0], streams = both[1];
    if (typeof d.mergeRunWarnings === 'function') return d.mergeRunWarnings(surveys, streams);
    return surveys;
  }

  async function fetchWarningFile(sessionId, d, name, maxBytes, parse) {
    try {
      if (typeof parse !== 'function' || !name) return null;
      var res = await d.fetch(staticUrl(sessionId, name));
      if (!res.ok) return null;
      var body = await readBodyWithinLimit(res, maxBytes || undefined);
      if (!body) return null;
      return parse(new TextDecoder().decode(body));
    } catch (e) { return null; }
  }

  // The session's log records, for a caller that did not bring them. Fails soft to null.
  async function fetchLogs(sessionId, d) {
    try {
      var res = await d.fetch(apiUrl(sessionId, 'logs'));
      if (!res.ok) return null;
      return await res.json();
    } catch (e) { return null; }
  }

  // The strings each screen capture showed, for the Strings tab: read off the capture logs, where the
  // logging rule recorded them, so a running session shows them as its captures land.
  function visibleStringsFromLogs(logs, d) {
    try {
      if (!logs || typeof d.extractVisibleStrings !== 'function') return null;
      return d.extractVisibleStrings(logs);
    } catch (e) { return null; }
  }

  function frameFilesFromLogs(logs, d) {
    try {
      if (!logs || typeof d.captureFrameFiles !== 'function') return [];
      return d.captureFrameFiles(logs);
    } catch (e) { return []; }
  }

  // The side channels, in parallel, each failing soft to null. `logs` lets a caller that has already
  // fetched the session's log records (the live document derives its trace from them) reuse them
  // instead of downloading the same — potentially very large — payload a second time.
  //
  // `withRecordingYaml` (default true) is what a caller rebuilding the SAME run over and over turns
  // off: /export re-derives the recording from the whole session on every request, which is real
  // daemon work to produce a recording of a run that hasn't finished being recorded. The live
  // document asks for it once, on the build that follows the run's terminal status.
  async function fetchSideChannels(sessionId, deps, logs, withRecordingYaml) {
    var d = resolve(deps);
    // One download of the logs, shared by the two channels read off them.
    var logsReady = logs ? Promise.resolve(logs) : fetchLogs(sessionId, d);
    var out = await Promise.all([
      withRecordingYaml === false ? null : fetchRecordingYaml(sessionId, d),
      logsReady.then(function (l) { return fetchOriginalYaml(sessionId, d, l); }),
      fetchReportEvents(sessionId, d),
      fetchAnalyticsStream(sessionId, d),
      fetchTraceSpans(sessionId, d),
      logsReady.then(function (l) { return visibleStringsFromLogs(l, d); }),
      logsReady.then(function (l) { return frameFilesFromLogs(l, d); }),
      fetchRunWarnings(sessionId, d),
      fetchDerivedStreamStatus(sessionId, d),
    ]);
    var events = (out[2] || []).concat(out[3] ? [out[3]] : []);
    return {
      recordingYaml: out[0], originalYaml: out[1], events: events.length ? events : null,
      spans: out[4] || null, visibleStrings: out[5] || null, frameFiles: out[6] || [],
      warnings: out[7] || null,
      derivedStreams: out[8] || null,
    };
  }

  // The full run-report session input: `{ meta, trace, llmLogs, shots, events, spans }`, ready for
  // buildRunReportHtml (the exported file) or toSessionPayloads (a served document).
  async function buildSessionInput(args) {
    var a = args || {};
    var mode = a.mode === 'link' ? 'link' : 'embed';
    var side = await fetchSideChannels(a.sessionId, a.deps, a.logs, a.withRecordingYaml);
    var shots = await collectShots(a.trace, a.sessionId, mode, a.onProgress, a.deps, side.visibleStrings, side.frameFiles);
    var attachments = await collectAttachments(side.events, a.sessionId, mode, a.deps);
    var input = {
      meta: runMeta({
        s: a.s,
        trace: a.trace,
        cmd: a.cmd,
        recordingYaml: side.recordingYaml,
        originalYaml: side.originalYaml,
        warnings: side.warnings,
        generatedAt: a.generatedAt,
      }),
      trace: a.trace,
      llmLogs: a.llmLogs,
      shots: shots,
      events: side.events,
      attachments: attachments,
      derivedStreams: side.derivedStreams,
      spans: side.spans,
      visibleStrings: side.visibleStrings,
    };
    // 'embed' compresses the per-step view hierarchies into the same gz side-channel the CLI-built
    // report carries: inline hierarchies would otherwise dominate the exported file's size AND be
    // JSON.parse'd every time that file opens.
    //
    // 'link' must NOT pack. The live document is served over localhost, so size is irrelevant, and
    // the viewer's inflaters cache the inflated result against the session object — a gz channel
    // would become a staleness hazard the moment this document starts refreshing a running session.
    if (mode === 'embed') {
      var pack = resolve(a.deps).packSessionInputsHierarchies;
      if (typeof pack === 'function') await pack([input]);
    }
    return input;
  }

  var api = {
    orderLogsForExtraction: orderLogsForExtraction,
    normalizeSummary: normalizeSummary,
    runMeta: runMeta,
    cliRerunCommand: cliRerunCommand,
    fetchRerunCommand: fetchRerunCommand,
    collectShots: collectShots,
    collectAttachments: collectAttachments,
    fetchSideChannels: fetchSideChannels,
    buildSessionInput: buildSessionInput,
  };

  if (typeof module !== 'undefined' && module.exports) module.exports = api; // bun test / CommonJS
  if (typeof window !== 'undefined') window.TbRunPayload = api;             // browser classic script
})();
