// Behavior tests for the shared run-report payload assembler (app/run-payload.js): what a LINKED
// report carries vs what an EMBEDDED one carries, and how a live session summary maps onto the
// report's `meta`. No DOM and no network — `fetch` and the run-report-core globals the module reads
// are injected through the `deps` argument, so a linked build can be asserted to fetch nothing.
//
// Run: `bun test app/run-payload.test.ts` from the web/ directory.
import { describe, expect, test } from 'bun:test';
// run-payload.js dual-exports via module.exports; bun interops the CJS default import.
import Payload from './run-payload.js';
import { applyDerivedLanes, buildEventStream, isSafeSessionRelativePath } from '../../../../../../../../../../trailblaze-report/src/main/resources/xyz/block/trailblaze/report/run-report-events';
import { parseDeviceClockSync } from '../../../../../../../../../../trailblaze-report/src/main/resources/xyz/block/trailblaze/report/device-clock-sync';
import parityFixtures from '../../../../../../../../../../trailblaze-report/src/main/resources/xyz/block/trailblaze/report/session-events-parity-fixtures.json';

// The real run-report-core walk (traceScreenshotFiles): each row's frame plus every folded child's,
// deduped, order preserved.
const traceScreenshotFiles = (trace: any[]) => [...new Set((trace || [])
  .flatMap((t) => [t.screenshotFile, ...(t.children || []).map((c: any) => c.screenshotFile)])
  .filter(Boolean))];

// The attachment resolution policy reaches run-payload.js the same way the detector does: as
// run-report-core globals the browser has already set, defined once in run-report-events.ts. These
// two source trees are separate packages with no path mapping, so the values are restated here for
// the same reason traceScreenshotFiles above is — the module remains the single home, and a
// run-report-core too old to publish them is covered by its own case rather than by a fallback.
const ATTACHMENT_POLICY = {
  ATTACHMENT_INLINE_MAX_BYTES: 512 * 1024,
  MAX_ATTACHMENTS_PER_SESSION: 200,
  ATTACHMENT_EMBED_MAX_TOTAL_BYTES: 32 * 1024 * 1024,
  ATTACHMENT_MIME: /^(audio|video|image)\/[a-z0-9][a-z0-9.+-]*$/i,
  isSafeSessionRelativePath: (path: string) => !!path && !path.startsWith('/') && !path.includes('\\')
    && !path.includes('\0') && path.split('/').every((seg) => seg !== '' && seg !== '.' && seg !== '..'),
};

const TRACE = [
  { i: 0, screenshotFile: 'a.png', children: [{ screenshotFile: 'a-child.png' }, { screenshotFile: null }] },
  { i: 1, screenshotFile: 'b.png' },
  { i: 2, screenshotFile: 'a.png', children: [{ screenshotFile: 'c.png' }] },
  { i: 3, screenshotFile: null, children: [] },
];

/** A fetch that fails the test if anything calls it, plus the call log to assert emptiness. */
function forbiddenFetch() {
  const calls: string[] = [];
  return {
    calls,
    fetch: (url: string) => { calls.push(url); throw new Error(`unexpected fetch: ${url}`); },
  };
}

/** A fetch that answers /static/ image requests with 3 known bytes and 404s everything else. */
function imageFetch(contentType = 'image/png') {
  const calls: string[] = [];
  return {
    calls,
    fetch: async (url: string) => {
      calls.push(url);
      if (!url.startsWith('/static/')) return { ok: false, status: 404 };
      return {
        ok: true,
        status: 200,
        headers: { get: (h: string) => (h.toLowerCase() === 'content-type' ? `${contentType}; charset=binary` : null) },
        arrayBuffer: async () => new Uint8Array([1, 2, 3]).buffer,
      };
    },
  };
}

describe('collectShots — link mode', () => {
  test('points every referenced frame, folded children included, at /static/ and fetches nothing', async () => {
    const net = forbiddenFetch();
    const shots = await Payload.collectShots(TRACE, 'sess 42', 'link', null, {
      fetch: net.fetch,
      traceScreenshotFiles,
    });

    expect(shots).toEqual({
      'a.png': '/static/sess%2042/a.png',
      'a-child.png': '/static/sess%2042/a-child.png',
      'b.png': '/static/sess%2042/b.png',
      'c.png': '/static/sess%2042/c.png',
    });
    expect(net.calls).toEqual([]);
  });

  // The report's image-src check refuses a URL containing a quote, so an apostrophe left unencoded
  // here would mean the frame simply never renders.
  test('encodes an apostrophe in a session or file name, which the report would otherwise refuse', async () => {
    const shots = await Payload.collectShots(
      [{ i: 0, screenshotFile: "steven's shot.png" }],
      "sam's run",
      'link',
      null,
      { fetch: forbiddenFetch().fetch, traceScreenshotFiles },
    );
    expect(shots["steven's shot.png"]).toBe('/static/sam%27s%20run/steven%27s%20shot.png');
  });

  test('reports no progress — there is nothing to wait for', async () => {
    const progress: number[][] = [];
    await Payload.collectShots(TRACE, 's1', 'link', (done: number, total: number) => progress.push([done, total]), {
      fetch: forbiddenFetch().fetch,
      traceScreenshotFiles,
    });
    expect(progress).toEqual([]);
  });
});

describe('collectShots — embed mode', () => {
  test('inlines each frame as a data URI carrying the served content type', async () => {
    const net = imageFetch('image/jpeg');
    const shots = await Payload.collectShots(TRACE, 's1', 'embed', null, {
      fetch: net.fetch,
      traceScreenshotFiles,
    });

    expect(Object.keys(shots).sort()).toEqual(['a-child.png', 'a.png', 'b.png', 'c.png']);
    expect(shots['a.png']).toBe(`data:image/jpeg;base64,${btoa('\x01\x02\x03')}`);
    // One request per DEDUPED file, not per trace row (a.png appears on two rows).
    expect(net.calls).toEqual([
      '/static/s1/a.png', '/static/s1/a-child.png', '/static/s1/b.png', '/static/s1/c.png',
    ]);
  });

  test('a farm capture recorded under a URL is handed to the browser, in either mode, and never fetched', async () => {
    const url = 'https://artifacts.example.com/a?key=run%2Ffarm.png';
    for (const mode of ['embed', 'link']) {
      const net = imageFetch();
      const shots = await Payload.collectShots([], 's1', mode, null, {
        fetch: net.fetch, traceScreenshotFiles,
        visibleStringsShotFiles: () => [url],
      }, [{ captureId: 'farm.png', captureUrl: url, deviceWidth: 1, deviceHeight: 1, strings: [] }]);
      expect(shots).toEqual({ [url]: url });
      expect(net.calls).toEqual([]);
    }
  });

  test('a frame saved from the recording is embedded when the session has it, and never linked', async () => {
    const net = imageFetch();
    const embedded = await Payload.collectShots([], 's1', 'embed', null, {
      fetch: (url: string) => (url.endsWith('/capture-saved.webp') ? net.fetch(url) : Promise.resolve({ ok: false, status: 404 })),
      traceScreenshotFiles,
    }, null, ['capture-saved.webp', 'capture-unsaved.webp']);
    expect(Object.keys(embedded)).toEqual(['capture-saved.webp']);
    // A link can't tell a missing file from a present one, so it names none.
    const linked = await Payload.collectShots([], 's1', 'link', null, { traceScreenshotFiles }, null, ['capture-saved.webp']);
    expect(linked).toEqual({});
  });

  test('reports progress from 0 to the total frame count', async () => {
    const progress: number[][] = [];
    await Payload.collectShots(TRACE, 's1', 'embed', (done: number, total: number) => progress.push([done, total]), {
      fetch: imageFetch().fetch,
      traceScreenshotFiles,
    });
    expect(progress).toEqual([[0, 4], [1, 4], [2, 4], [3, 4], [4, 4]]);
  });

  test('drops a frame the daemon can no longer serve instead of failing the whole export', async () => {
    const shots = await Payload.collectShots(TRACE, 's1', 'embed', null, {
      fetch: async (url: string) => (url.endsWith('b.png') ? { ok: false, status: 404 } : {
        ok: true,
        headers: { get: () => 'image/png' },
        arrayBuffer: async () => new Uint8Array([9]).buffer,
      }),
      traceScreenshotFiles,
    });
    expect('b.png' in shots).toBe(false);
    expect(Object.keys(shots).sort()).toEqual(['a-child.png', 'a.png', 'c.png']);
  });
});

// Attachment refs (AttachmentRef, trailblaze-models) resolved into the payload's `attachments` map.
// Detection lives — and is contract-tested — in run-report-core's collectStreamAttachmentRefs; here
// it is an injected collaborator, so these tests pin the resolution rules only.
describe('collectAttachments', () => {
  const STREAMS = [{ name: 'demo', total: 1, truncated: false, events: [{ t: 1, d: '{}' }] }];
  const refsDep = (refs: unknown[]) => ({ ...ATTACHMENT_POLICY, collectStreamAttachmentRefs: () => refs });
  const wavRef = { path: 'attachments/tone.wav', mimeType: 'audio/wav', sizeBytes: 3, label: 'tone' };

  test('link mode points each ref at /static with its separators intact, fetching nothing', async () => {
    const net = forbiddenFetch();
    const attachments = await Payload.collectAttachments(STREAMS, "sam's run", 'link', {
      fetch: net.fetch,
      ...refsDep([wavRef, { path: "att/steven's take.wav", mimeType: 'audio/wav', sizeBytes: 1 }]),
    });
    // Per-SEGMENT encoding: the path's separators must stay separators for the daemon's /static
    // tree to resolve the nested file, while each segment gets the same quote-safe encoding as a
    // screenshot name.
    expect(attachments).toEqual({
      'attachments/tone.wav': '/static/sam%27s%20run/attachments/tone.wav',
      "att/steven's take.wav": "/static/sam%27s%20run/att/steven%27s%20take.wav",
    });
    expect(net.calls).toEqual([]);
  });

  test('embed mode inlines a media ref as a data URI carrying its DECLARED type', async () => {
    // The static route guesses application/octet-stream for a .wav — the ref's own MIME must win,
    // or the report-side src check refuses the URI and the attachment silently degrades to a note.
    const net = imageFetch('application/octet-stream');
    const attachments = await Payload.collectAttachments(STREAMS, 's1', 'embed', {
      fetch: net.fetch,
      ...refsDep([wavRef]),
    });
    expect(attachments['attachments/tone.wav']).toBe(`data:audio/wav;base64,${btoa('\x01\x02\x03')}`);
    expect(net.calls).toEqual(['/static/s1/attachments/tone.wav']);
  });

  test('embed mode leaves out non-media types and anything past the inline cap', async () => {
    const net = imageFetch();
    const attachments = await Payload.collectAttachments(STREAMS, 's1', 'embed', {
      fetch: net.fetch,
      ...refsDep([
        { path: 'attachments/report.pdf', mimeType: 'application/pdf', sizeBytes: 3 },
        { path: 'attachments/huge.wav', mimeType: 'audio/wav', sizeBytes: 512 * 1024 + 1 },
      ]),
    });
    // Neither ref is even fetched: the exported file must not download what it will not carry.
    expect(attachments).toBeNull();
    expect(net.calls).toEqual([]);
  });

  test('a body larger than its declared size is still held to the cap after download', async () => {
    const big = new Uint8Array(512 * 1024 + 1);
    const attachments = await Payload.collectAttachments(STREAMS, 's1', 'embed', {
      fetch: async () => ({ ok: true, headers: { get: () => 'audio/wav' }, arrayBuffer: async () => big.buffer }),
      ...refsDep([wavRef]), // declares 3 bytes
    });
    expect(attachments).toBeNull();
  });

  test('an over-cap body is refused before it is read, not after it is all in memory', async () => {
    // A ref that under-declares its size is exactly what the cap is for, so the cap cannot be
    // enforced by buffering first: the declared length is refused up front, and a response that
    // does not declare one is measured as it streams and cancelled the moment it goes past.
    const headers = (length: string | null) => ({
      get: (name: string) => (name.toLowerCase() === 'content-length' ? length : 'audio/wav'),
    });
    const declared = await Payload.collectAttachments(STREAMS, 's1', 'embed', {
      fetch: async () => ({
        ok: true,
        headers: headers(String(512 * 1024 + 1)),
        arrayBuffer: async () => { throw new Error('the body must not be read once the length is over the cap'); },
      }),
      ...refsDep([wavRef]),
    });
    expect(declared).toBeNull();

    let cancelled = false;
    let chunksRead = 0;
    const chunk = new Uint8Array(256 * 1024);
    const streamed = await Payload.collectAttachments(STREAMS, 's1', 'embed', {
      fetch: async () => ({
        ok: true,
        headers: headers(null),
        // Endless: only a reader that stops at the cap ever finishes this.
        body: { getReader: () => ({ read: async () => { chunksRead++; return { done: false, value: chunk }; }, cancel: async () => { cancelled = true; } }) },
        arrayBuffer: async () => { throw new Error('a streaming body must not be buffered whole'); },
      }),
      ...refsDep([wavRef]),
    });
    expect(streamed).toBeNull();
    expect(cancelled).toBe(true);
    expect(chunksRead).toBe(3); // 512KB cap: two chunks fit, the third crosses it and ends the read
  });

  test('a traversal-shaped path never reaches the static tree, and duplicates resolve once', async () => {
    const net = forbiddenFetch();
    const attachments = await Payload.collectAttachments(STREAMS, 's1', 'link', {
      fetch: net.fetch,
      ...refsDep([
        { path: '../other-session/secret.wav', mimeType: 'audio/wav', sizeBytes: 1 },
        { path: '/etc/passwd', mimeType: 'audio/wav', sizeBytes: 1 },
        { path: 'attachments/../../x.wav', mimeType: 'audio/wav', sizeBytes: 1 },
        wavRef,
        { ...wavRef, label: 'same file, second ref' },
      ]),
    });
    expect(Object.keys(attachments!)).toEqual(['attachments/tone.wav']);
  });

  test('no streams, no refs, no detector, or no policy all yield null rather than an empty map', async () => {
    expect(await Payload.collectAttachments(null, 's1', 'link', refsDep([wavRef]))).toBeNull();
    expect(await Payload.collectAttachments(STREAMS, 's1', 'link', refsDep([]))).toBeNull();
    // An older run-report-core without the detector degrades to an attachment-less payload.
    expect(await Payload.collectAttachments(STREAMS, 's1', 'link', {})).toBeNull();
    // Same for one that detects but doesn't publish the policy: resolving with a second, local copy
    // of the limits is exactly the drift this surface stopped carrying. Every key, not just the two
    // whose absence would throw — a missing CEILING degrades to no ceiling (`n > undefined` is
    // false, and an unbounded body read), which is the worse of the two failures.
    for (const key of Object.keys(ATTACHMENT_POLICY)) {
      const partial: Record<string, unknown> = { ...refsDep([wavRef]) };
      delete partial[key];
      expect(await Payload.collectAttachments(STREAMS, 's1', 'link', partial)).toBeNull();
    }
  });

  test('an attachment named like an Object.prototype member still resolves', async () => {
    // The shared path rule accepts any single segment, so these are legal attachment names. On a
    // plain object they are not: the dedupe set reports `constructor` as seen before it has seen
    // anything, and assigning the URI to `attachments['__proto__']` sets nothing at all.
    const net = forbiddenFetch();
    const refs = [
      { path: '__proto__', mimeType: 'audio/wav', sizeBytes: 2 },
      { path: 'constructor', mimeType: 'audio/wav', sizeBytes: 2 },
    ];
    const attachments = await Payload.collectAttachments(STREAMS, 's1', 'link', { fetch: net.fetch, ...refsDep(refs) });
    expect(Object.keys(attachments).sort()).toEqual(['__proto__', 'constructor']);
    expect(attachments['__proto__']).toBe('/static/s1/__proto__');
  });

  test('embed mode stops at the aggregate budget and leaves the rest as bundle-only notes', async () => {
    // The per-file cap and the count ceiling together still permit ~137 MiB of base64, which the
    // daemon's share route refuses outright — so the aggregate budget is what keeps a session inside
    // every other limit saveable. Charged in ENCODED bytes, since that is what the HTML carries.
    const net = imageFetch(); // 3 bytes each → a 27-char data URI
    const refs = Array.from({ length: 4 }, (_, i) => ({ path: `attachments/${i}.wav`, mimeType: 'audio/wav', sizeBytes: 3 }));
    const attachments = await Payload.collectAttachments(STREAMS, 's1', 'embed', {
      fetch: net.fetch,
      ...refsDep(refs),
      ATTACHMENT_EMBED_MAX_TOTAL_BYTES: `data:audio/wav;base64,${btoa('\x01\x02\x03')}`.length * 2,
    });
    // First two fit exactly; the rest keep the viewer's in-bundle note.
    expect(Object.keys(attachments)).toEqual(['attachments/0.wav', 'attachments/1.wav']);
  });

  test('a bundle missing only the per-session ceiling resolves nothing rather than everything', async () => {
    // The named half of the loop above, kept explicit because the failure it guards is silent: with
    // no ceiling the cap comparison is `n > undefined`, so a session referencing thousands of files
    // would resolve every one of them, and in embed mode fetch every one with no byte limit.
    const net = forbiddenFetch();
    const many = Array.from({ length: 250 }, (_, i) => ({ path: `attachments/${i}.wav`, mimeType: 'audio/wav', sizeBytes: 3 }));
    const { MAX_ATTACHMENTS_PER_SESSION: _cap, ...noCap } = refsDep(many);
    expect(await Payload.collectAttachments(STREAMS, 's1', 'link', { fetch: net.fetch, ...noCap })).toBeNull();
    // With the ceiling present the same input resolves, capped — so the null above is the guard,
    // not an unrelated rejection of the input.
    const capped = await Payload.collectAttachments(STREAMS, 's1', 'link', { fetch: net.fetch, ...refsDep(many) });
    expect(Object.keys(capped).length).toBe(ATTACHMENT_POLICY.MAX_ATTACHMENTS_PER_SESSION);
  });
});

describe('normalizeSummary', () => {
  test('maps the /api/sessions wire DTO onto the UI session shape', () => {
    const at = Date.UTC(2026, 7, 20, 15, 4, 5);
    expect(Payload.normalizeSummary({
      id: 'sess_1',
      title: 'Add item to cart',
      status: 'passed',
      durationMs: 95_500,
      timestampMs: at,
      platform: 'IOS',
      device: 'iPhone 16',
      target: 'demo-ios',
      appId: 'com.example.shop',
      appVersionName: '5.58.0.0',
      appVersionCode: 67_500_009,
      appBuildNumber: '67500009',
      error: null,
      trailId: 'trails/add-to-cart',
      imported: true,
      metadata: { branch: 'main' },
    })).toEqual({
      id: 'sess_1',
      title: 'Add item to cart',
      status: 'passed',
      target: 'demo-ios',
      device: 'iPhone 16',
      platform: 'IOS',
      appId: 'com.example.shop',
      appVersionName: '5.58.0.0',
      appVersionCode: 67_500_009,
      appBuildNumber: '67500009',
      dur: '1m 36s',
      ago: new Date(at).toLocaleString(),
      err: null,
      trailId: 'trails/add-to-cart',
      metadata: { branch: 'main' },
      imported: true,
      timestampMs: at,
    });
  });

  test('falls back for a bare summary: title from id, device from platform, no duration', () => {
    const s = Payload.normalizeSummary({ id: 'sess_2', platform: 'ANDROID' });
    expect(s.title).toBe('sess_2');
    expect(s.device).toBe('ANDROID');
    expect(s.status).toBe('unknown');
    expect(s.dur).toBe('—');
    expect(s.ago).toBe('');
    expect(s.timestampMs).toBe(0);
    expect(s.imported).toBe(false);
  });

  test('formats sub-second and sub-minute durations', () => {
    expect(Payload.normalizeSummary({ id: 'x', durationMs: 420 }).dur).toBe('420ms');
    expect(Payload.normalizeSummary({ id: 'x', durationMs: 4200 }).dur).toBe('4.2s');
  });
});

// The command the report's Info tab offers as "Rerun this in the CLI". The app has the trails index
// in hand; a document that has only the session summary has to go and resolve the trail's path.
describe('fetchRerunCommand', () => {
  const index = (trails: unknown[]) => async (url: string) => (url === '/trailrunner/api/trails'
    ? { ok: true, json: async () => ({ trails }) }
    : { ok: false, status: 404 });

  test('names the trail FILE, which lives in the index rather than on the session', async () => {
    const cmd = await Payload.fetchRerunCommand({ trailId: '0/checkout/pay', platform: 'IOS' }, {
      fetch: index([{ id: '0/checkout/pay', path: 'trails/checkout/pay.trail.yaml' }]),
    });
    expect(cmd).toBe('trailblaze run trails/checkout/pay.trail.yaml --device IOS');
  });

  test('falls back to the trail id when the index cannot be read', async () => {
    const cmd = await Payload.fetchRerunCommand({ trailId: '0/checkout/pay' }, {
      fetch: async () => { throw new Error('daemon went away'); },
    });
    expect(cmd).toBe('trailblaze run 0/checkout/pay');
  });

  test('an ad-hoc objective becomes a `step` command carrying its target, quotes escaped', async () => {
    const net = forbiddenFetch();
    const cmd = await Payload.fetchRerunCommand(
      { title: 'tap the "Pay" button', target: 'demo-ios', platform: 'IOS' },
      { fetch: net.fetch },
    );
    expect(cmd).toBe('trailblaze step "tap the \\"Pay\\" button" --device IOS --target demo-ios');
    // No trail to resolve, so there is nothing to ask the daemon for.
    expect(net.calls).toEqual([]);
  });
});

describe('runMeta', () => {
  test('retains the saved source permalink through the live and share report metadata', () => {
    const url = `https://github.com/example/trails/blob/${'a'.repeat(40)}/case/trail.yaml`;
    const s = Payload.normalizeSummary({ id: 'source-run', trailSourceUrl: url });
    expect(Payload.runMeta({ s }).trailSourceUrl).toBe(url);
    expect(Payload.runMeta({ s: Payload.normalizeSummary({ id: 'legacy-run' }) }).trailSourceUrl).toBeUndefined();
  });
  test("carries the trail's authored context into the live and share report metadata", () => {
    const meta = Payload.runMeta({ s: Payload.normalizeSummary({ id: 'run', context: 'Must persist.' }) });
    expect(meta.context).toBe('Must persist.');
    const bare = Payload.runMeta({ s: Payload.normalizeSummary({ id: 'legacy-run' }) });
    expect(bare.context).toBeUndefined();
  });
  const summary = {
    id: 'sess_1',
    title: 'Add item to cart',
    status: 'failed',
    target: 'demo-ios',
    device: 'iPhone 16',
    platform: 'IOS',
    appId: 'com.example.shop',
    appVersionName: '5.58.0.0',
    appBuildNumber: '67500009',
    dur: '1m 36s',
    err: 'assertion failed',
    trailId: 'trails/add-to-cart',
    metadata: {},
    timestampMs: Date.UTC(2026, 7, 20, 15, 4, 5),
  };

  test('renders the app version as "name (build)"', () => {
    expect(Payload.runMeta({ s: summary, trace: TRACE }).appVersion).toBe('5.58.0.0 (67500009)');
  });

  test('renders a bare version name when there is no build number or code', () => {
    const s = { ...summary, appBuildNumber: null, appVersionCode: null };
    expect(Payload.runMeta({ s, trace: TRACE }).appVersion).toBe('5.58.0.0');
  });

  test('falls back to the version code when there is no name', () => {
    const s = { ...summary, appVersionName: null, appBuildNumber: null, appVersionCode: 67_500_009 };
    expect(Payload.runMeta({ s, trace: TRACE }).appVersion).toBe(67_500_009);
  });

  test('omits `metadata` entirely when the session carries none', () => {
    expect('metadata' in Payload.runMeta({ s: summary, trace: TRACE })).toBe(false);
    expect('metadata' in Payload.runMeta({ s: { ...summary, metadata: null }, trace: TRACE })).toBe(false);
    expect(Payload.runMeta({ s: { ...summary, metadata: { ci: '42' } }, trace: TRACE }).metadata).toEqual({ ci: '42' });
  });

  test('maps status, error, duration, ranAt, step count and the side channels', () => {
    const meta = Payload.runMeta({
      s: summary,
      trace: TRACE,
      cmd: 'trailblaze run x.trail.yaml',
      recordingYaml: 'trail: []',
      originalYaml: 'steps: []',
      generatedAt: 'Aug 20, 2026, 8:00 AM',
    });
    expect(meta.title).toBe('Add item to cart');
    expect(meta.status).toBe('failed');
    expect(meta.error).toBe('assertion failed');
    expect(meta.duration).toBe('1m 36s');
    expect(meta.ranAt).toBe(new Date(summary.timestampMs).toLocaleString());
    expect(meta.steps).toBe(TRACE.length);
    expect(meta.cmd).toBe('trailblaze run x.trail.yaml');
    expect(meta.recordingYaml).toBe('trail: []');
    expect(meta.originalYaml).toBe('steps: []');
    expect(meta.generatedAt).toBe('Aug 20, 2026, 8:00 AM');
  });

  // The daemon has a status the report has no notion of, and the exported report of the same run
  // says `passed` + SELF-HEALED. These pin the translation in both directions.
  test('a self-healed run reads as a pass carrying the marker, like the exported report', () => {
    const meta = Payload.runMeta({ s: { ...summary, status: 'healed' }, trace: TRACE });
    expect(meta.status).toBe('passed');
    expect(meta.selfHeal).toBe(true);
  });

  test('a self-heal the trace recorded is marked even when the status is a plain pass', () => {
    const trace = [{ i: 0, selfHeal: true, selfHealTool: 'tapPay' }, { i: 1 }];
    expect(Payload.runMeta({ s: { ...summary, status: 'passed' }, trace }).selfHeal).toBe(true);
  });

  test('a run that never self-healed omits the marker, which the viewer reads as its absence', () => {
    expect('selfHeal' in Payload.runMeta({ s: { ...summary, status: 'passed' }, trace: TRACE })).toBe(false);
  });

  test('uses the relative `ago` label only when the run has no timestamp', () => {
    const meta = Payload.runMeta({ s: { ...summary, timestampMs: 0, ago: '3h ago' }, trace: [] });
    expect(meta.ranAt).toBe('3h ago');
    expect(meta.steps).toBe(0);
  });
});

describe('fetchSideChannels', () => {
  const okJson = (body: unknown) => ({ ok: true, status: 200, json: async () => body });

  test('a 404 export yields a null recordingYaml rather than throwing', async () => {
    const side = await Payload.fetchSideChannels('sess_1', {
      fetch: async (url: string) => {
        if (url.endsWith('/export')) return { ok: false, status: 404, text: async () => 'nope' };
        if (url.endsWith('/events')) return okJson({ streams: [] });
        return okJson([]);
      },
      originalYamlFromLogs: () => null,
    });
    expect(side).toEqual({ recordingYaml: null, originalYaml: null, events: null, spans: null, visibleStrings: null, frameFiles: [], warnings: null, derivedStreams: null });
  });

  test('a thrown request yields nulls rather than rejecting', async () => {
    const side = await Payload.fetchSideChannels('sess_1', {
      fetch: () => { throw new Error('daemon went away'); },
      originalYamlFromLogs: () => null,
    });
    expect(side).toEqual({ recordingYaml: null, originalYaml: null, events: null, spans: null, visibleStrings: null, frameFiles: [], warnings: null, derivedStreams: null });
  });

  test('flattens the event-stream DTO and derives the original YAML from the logs', async () => {
    const calls: string[] = [];
    const side = await Payload.fetchSideChannels('sess_1', {
      fetch: async (url: string) => {
        calls.push(url);
        if (url.endsWith('/export')) return { ok: true, text: async () => 'trail:\n  - x\n' };
        if (url.endsWith('/events')) {
          return okJson({
            streams: [{
              streamId: 'network', label: 'Network', count: 2, truncated: true,
              events: [{ timeMs: 12, data: { url: '/a' } }, { timeMs: null, data: null }],
            }],
          });
        }
        return okJson([{ kind: 'log' }]);
      },
      originalYamlFromLogs: (logs: any[]) => `logs:${logs.length}`,
    }, [{ kind: 'log' }, { kind: 'log' }]);

    expect(side.recordingYaml).toBe('trail:\n  - x\n');
    // The caller's already-fetched logs are reused: no second /logs round trip.
    expect(side.originalYaml).toBe('logs:2');
    expect(calls.some((u) => u.endsWith('/logs'))).toBe(false);
    expect(side.events).toEqual([{
      name: 'Network',
      total: 2,
      truncated: true,
      events: [{ t: 12, d: '{"url":"/a"}' }, { t: null, d: '{"timeMs":null,"data":null}' }],
    }]);
  });

  test('builds derived streams from their files, as the CLI report does, and keeps the rest generic', async () => {
    const text = (body: string) => ({ ok: true, status: 200, arrayBuffer: async () => new TextEncoder().encode(body).buffer });
    const files: Record<string, string> = {
      '/static/sess_1/events/derived.json': JSON.stringify({ format: 1, streams: { 'app.screens': { rows: 1, title: 'Screens' }, gone: { rows: 1 } } }),
      '/static/sess_1/events/app.screens.ndjson': '{"timeMs":5,"data":{"screen":"cart"},"row":{"label":"cart"}}\n',
      '/static/sess_1/session_device_clock.json': '{"devices":[]}',
    };
    const built: any[] = [];
    const side = await Payload.fetchSideChannels('sess_1', {
      fetch: async (url: string) => {
        if (files[url] !== undefined) return text(files[url]);
        if (url.startsWith('/static/')) return { ok: false, status: 404 };
        if (url.endsWith('/events')) {
          return okJson({
            streams: [
              { streamId: 'app.screens', label: 'screens', count: 1, events: [{ timeMs: 5, data: { screen: 'cart' } }] },
              { streamId: 'network', label: 'network', count: 1, events: [{ timeMs: 1, data: { url: '/a' } }] },
            ],
          });
        }
        return okJson([]);
      },
      originalYamlFromLogs: () => null,
      // Stand-ins for run-report-core's own, recording what they were given.
      buildEventStream: (file: string, lines: string[], _f: unknown, _c: unknown, clockSync: unknown) => {
        built.push({ file, lines: lines.filter(Boolean), clockSync });
        return { name: 'app.screens', total: 1, truncated: false, events: [], rows: [{ t: 5, label: 'cart' }] };
      },
      applyDerivedLanes: (streams: any[], json: string) => {
        const lanes = JSON.parse(json).streams;
        streams.forEach((st) => { if (lanes[st.name]) Object.assign(st, { shown: true, title: lanes[st.name].title }); });
      },
      parseDeviceClockSync: (t: string) => ({ parsed: JSON.parse(t) }),
      derivedStreamStatus: (json: string) => Object.keys(JSON.parse(json).streams).map((name) => ({ name })),
    }, []);

    // Every listed stream reaches Run details, `gone` included.
    expect(side.derivedStreams).toEqual([{ name: 'app.screens' }, { name: 'gone' }]);
    // `gone` has no file, so nothing is built for it; the clock file reaches the builder parsed.
    expect(built).toEqual([{ file: 'app.screens.ndjson', lines: ['{"timeMs":5,"data":{"screen":"cart"},"row":{"label":"cart"}}'], clockSync: { parsed: { devices: [] } } }]);
    expect(side.events).toEqual([
      { name: 'network', total: 1, truncated: false, events: [{ t: 1, d: '{"url":"/a"}' }] },
      { name: 'app.screens', total: 1, truncated: false, events: [], rows: [{ t: 5, label: 'cart' }], shown: true, title: 'Screens' },
    ]);
  });

  test('reads derived streams one at a time within the shared event budget, and the clock file to its own cap', async () => {
    const text = (body: string) => ({ ok: true, status: 200, headers: { get: () => String(body.length) }, arrayBuffer: async () => new TextEncoder().encode(body).buffer });
    const row = '{"timeMs":5,"data":{},"row":{"label":"x"}}\n';
    const clock = JSON.stringify({ devices: [], pad: 'x'.repeat(2000) });
    const files: Record<string, string> = {
      '/static/sess_1/events/derived.json': JSON.stringify({ format: 1, streams: { a: { rows: 1 }, b: { rows: 1 }, unlisted: { rows: 1 } } }),
      '/static/sess_1/events/a.ndjson': row,
      '/static/sess_1/events/b.ndjson': row,
      '/static/sess_1/session_device_clock.json': clock,
    };
    const fetched: string[] = [];
    const clocks: unknown[] = [];
    const side = await Payload.fetchSideChannels('sess_1', {
      fetch: async (url: string) => {
        fetched.push(url);
        if (files[url] !== undefined) return text(files[url]);
        if (url.startsWith('/static/')) return { ok: false, status: 404 };
        if (url.endsWith('/events')) {
          return okJson({ streams: ['a', 'b'].map((id) => ({ streamId: id, label: id, count: 1, events: [{ timeMs: 5, data: {} }] })) });
        }
        return okJson([]);
      },
      originalYamlFromLogs: () => null,
      buildEventStream: (file: string, _l: string[], _f: unknown, _c: unknown, clockSync: unknown) => { clocks.push(clockSync); return { name: file.replace('.ndjson', ''), total: 1, truncated: false, events: [], rows: [{ t: 5 }] }; },
      applyDerivedLanes: () => {},
      parseDeviceClockSync: (t: string) => JSON.parse(t).devices,
      // Room for one stream; a clock file past the manifest's 1 MiB cap would still be within its own.
      MAX_EVENT_STREAMS_TOTAL_CHARS: row.length,
      DEVICE_CLOCK_MAX_BYTES: clock.length,
    }, []);

    // `unlisted` is not among the daemon's streams, so it is never fetched; `b` is past the budget and stays generic.
    expect(fetched.some((u) => u.includes('unlisted'))).toBe(false);
    expect(fetched.some((u) => u.endsWith('/events/b.ndjson'))).toBe(false);
    expect(side.events?.map((e: any) => [e.name, !!e.rows])).toEqual([['b', false], ['a', true]]);
    expect(clocks).toEqual([[]]);
  });

  test('builds a derived stream in full only within the daemon\'s per-stream cap, and all of them well under the Share upload limit', async () => {
    const text = (body: string) => ({ ok: true, status: 200, headers: { get: () => String(body.length) }, arrayBuffer: async () => new TextEncoder().encode(body).buffer });
    const line = (size: number) => JSON.stringify({ timeMs: 5, data: { pad: 'x'.repeat(size) }, row: { label: 'x' } });
    // Nine streams just under the per-stream cap fill the total before the ninth; one stream is over the cap.
    const ids = [...Array.from({ length: 9 }, (_, i) => `s${i}`), 'big'];
    const files: Record<string, string> = { '/static/sess_1/events/derived.json': JSON.stringify({ format: 1, streams: Object.fromEntries(ids.map((id) => [id, { rows: 1 }])) }) };
    ids.forEach((id) => { files[`/static/sess_1/events/${id}.ndjson`] = line(id === 'big' ? 2_000_000 : 1_900_000); });
    const side = await Payload.fetchSideChannels('sess_1', {
      fetch: async (url: string) => {
        if (files[url] !== undefined) return text(files[url]);
        if (url.startsWith('/static/')) return { ok: false, status: 404 };
        if (url.endsWith('/events')) return okJson({ streams: ids.map((id) => ({ streamId: id, label: id, count: 1, truncated: true, events: [{ timeMs: 5, data: {} }] })) });
        return okJson([]);
      },
      originalYamlFromLogs: () => null,
      buildEventStream: (file: string) => ({ name: file.replace('.ndjson', ''), total: 1, truncated: false, events: [], rows: [{ t: 5 }] }),
      applyDerivedLanes: () => {},
    }, []);

    const built = (side.events ?? []).filter((e: any) => e.rows).map((e: any) => e.name).sort();
    expect(built).toEqual(['s0', 's1', 's2', 's3', 's4', 's5', 's6', 's7']);
    expect((side.events ?? []).filter((e: any) => !e.rows).map((e: any) => [e.name, e.truncated])).toEqual([['s8', true], ['big', true]]);
  });

  test('a derived stream left generic keeps its id, so its lane still gets its title', async () => {
    const text = (body: string) => ({ ok: true, status: 200, arrayBuffer: async () => new TextEncoder().encode(body).buffer });
    const manifest = JSON.stringify({ format: 1, streams: { 'app.screens': { rows: 1, title: 'Screens' } } });
    const side = await Payload.fetchSideChannels('sess_1', {
      fetch: async (url: string) => {
        if (url === '/static/sess_1/events/derived.json') return text(manifest);
        // Its file cannot be read, so the daemon's generic version stays.
        if (url.startsWith('/static/')) return { ok: false, status: 404 };
        if (url.endsWith('/events')) {
          return okJson({ streams: [
            { streamId: 'app.screens', label: 'screens', count: 1, events: [{ timeMs: 5, data: {} }] },
            { streamId: 'com.x.network', label: 'network', count: 1, events: [{ timeMs: 1, data: {} }] },
          ] });
        }
        return okJson([]);
      },
      originalYamlFromLogs: () => null,
      buildEventStream: () => null,
      applyDerivedLanes: (streams: any[], json: string) => {
        const lanes = JSON.parse(json).streams;
        streams.forEach((st) => { if (lanes[st.name]) Object.assign(st, { shown: true, title: lanes[st.name].title }); });
      },
    }, []);
    expect(side.events?.map((e: any) => [e.name, e.title ?? null])).toEqual([['app.screens', 'Screens'], ['network', null]]);
  });

  test('keeps the device-clock marker on events the session could not convert', async () => {
    const side = await Payload.fetchSideChannels('sess_1', {
      fetch: async (url: string) => {
        if (url.endsWith('/events')) {
          return okJson({
            streams: [{
              streamId: 'app', label: 'app', count: 2,
              events: [{ timeMs: 6000, data: { n: 1 }, clock: 'device' }, { timeMs: 1000, data: { n: 2 } }],
            }],
          });
        }
        return okJson([]);
      },
      originalYamlFromLogs: () => null,
    }, []);

    expect(side.events?.[0]?.events).toEqual([
      { t: 6000, d: '{"n":1}', clock: 'device' },
      { t: 1000, d: '{"n":2}' },
    ]);
  });

  // Trail Runner's own timeline interleaves captured analytics as their own category, so a report
  // that replaces that timeline has to carry them or the run loses evidence it used to show.
  test('carries captured analytics as a stream of their own, after the generic ones', async () => {
    const side = await Payload.fetchSideChannels('sess_1', {
      fetch: async (url: string) => {
        if (url.endsWith('/export')) return { ok: false, status: 404 };
        if (url.endsWith('/events')) return okJson({ streams: [{ streamId: 'network', label: 'Network', count: 0, events: [] }] });
        if (url.endsWith('/analytics')) {
          return okJson({
            available: true,
            events: [{ id: 'a1', name: 'ItemViewed', timeMs: 40, source: 'app', properties: { sku: '12' } }],
          });
        }
        return okJson([]);
      },
      originalYamlFromLogs: () => null,
    }, []);

    expect(side.events!.map((s: any) => s.name)).toEqual(['Network', 'Analytics']);
    expect(side.events![1]).toEqual({
      name: 'Analytics',
      total: 1,
      truncated: false,
      events: [{ t: 40, d: '{"sku":"12","name":"ItemViewed","source":"app"}' }],
    });
  });

  // The session's trace.json (the tracer's spans) is a side channel of the live report too, so a
  // Shared or daemon-served report exports the same spans to Perfetto as a CLI-built one.
  test("reads the session's trace.json off /static through the shared slimmer, and skips it when the daemon says it is over the cap", async () => {
    const traceEvents = [
      { name: "tapOnElementBySelector", cat: "tool", ts: 1_789_705_349_234_251, dur: 981_522, pid: 25484, tid: 92, ph: "X", sid: "ec91" },
      { name: "process_name", ph: "M", pid: 25484, tid: 0, args: { name: "host" } },
    ];
    const slimTracerSpans = (parsed: any[]) => parsed.filter((e) => e.ph === 'X').map(({ name, cat, ts, dur, tid, pid }) => ({ name, cat, ts, dur, tid, pid }));
    const fetchWithTrace = (contentLength: string | null) => async (url: string) => {
      if (url === '/static/sess_1/trace.json') {
        return { ok: true, headers: { get: (h: string) => (h === 'content-length' ? contentLength : null) }, arrayBuffer: async () => new TextEncoder().encode(JSON.stringify(traceEvents)).buffer };
      }
      if (url.endsWith('/export')) return { ok: false, status: 404 };
      if (url.endsWith('/events')) return okJson({ streams: [] });
      return okJson([]);
    };
    const side = await Payload.fetchSideChannels('sess_1', { fetch: fetchWithTrace(null), originalYamlFromLogs: () => null, slimTracerSpans, MAX_TRACE_BYTES: 16 * 1024 * 1024 }, []);
    expect(side.spans).toEqual([{ name: 'tapOnElementBySelector', cat: 'tool', ts: 1_789_705_349_234_251, dur: 981_522, tid: 92, pid: 25484 }]);

    const capped = await Payload.fetchSideChannels('sess_1', { fetch: fetchWithTrace('99999999'), originalYamlFromLogs: () => null, slimTracerSpans, MAX_TRACE_BYTES: 1024 }, []);
    expect(capped.spans).toBeNull();

    // No Content-Length to go on: the cap is still held against the bytes that arrive.
    const undeclared = await Payload.fetchSideChannels('sess_1', { fetch: fetchWithTrace(null), originalYamlFromLogs: () => null, slimTracerSpans, MAX_TRACE_BYTES: 64 }, []);
    expect(undeclared.spans).toBeNull();

    // A session that recorded no trace 404s; a run-report-core without the slimmer never asks.
    const calls: string[] = [];
    const missing = await Payload.fetchSideChannels('sess_1', {
      fetch: async (url: string) => { calls.push(url); return url.endsWith('trace.json') ? { ok: false, status: 404 } : (url.endsWith('/events') ? okJson({ streams: [] }) : okJson([])); },
      originalYamlFromLogs: () => null, slimTracerSpans,
    }, []);
    expect(missing.spans).toBeNull();
    expect(calls).toContain('/static/sess_1/trace.json');
    const older = await Payload.fetchSideChannels('sess_1', { fetch: async (url: string) => { calls.length = 0; calls.push(url); return okJson([]); }, originalYamlFromLogs: () => null }, []);
    expect(older.spans).toBeNull();
    expect(calls).not.toContain('/static/sess_1/trace.json');
  });

  // The run's warnings are a side channel too, so a live or Shared report shows what a CLI-built one does.
  test("reads the run's warnings from the session's surveys.json off /static through the shared reader", async () => {
    const surveys = { format: 1, surveys: { crashes: { warning: true, findings: [{ summary: 'App crashed' }] } } };
    const runWarningsFromSurveys = (text: string) => JSON.parse(text).surveys.crashes.findings.map((f: any) => ({ survey: 'crashes', summary: f.summary }));
    const fetch = async (url: string) => {
      if (url === '/static/sess_1/surveys.json') return { ok: true, headers: { get: () => null }, arrayBuffer: async () => new TextEncoder().encode(JSON.stringify(surveys)).buffer };
      if (url.endsWith('/export') || url.endsWith('trace.json')) return { ok: false, status: 404 };
      if (url.endsWith('/events')) return okJson({ streams: [] });
      return okJson([]);
    };
    const deps = { fetch, originalYamlFromLogs: () => null, traceScreenshotFiles: () => [], runWarningsFromSurveys, SURVEYS_FILE: 'surveys.json', MAX_SURVEYS_BYTES: 1024 * 1024 };
    const side = await Payload.fetchSideChannels('sess_1', deps, []);
    expect(side.warnings).toEqual([{ survey: 'crashes', summary: 'App crashed' }]);

    const input = await Payload.buildSessionInput({ sessionId: 'sess_1', s: { id: 'sess_1', status: 'passed' }, trace: [], llmLogs: [], deps, logs: [], mode: 'link' });
    expect(input.meta.warnings).toEqual([{ survey: 'crashes', summary: 'App crashed' }]);
    expect(input.meta.status).toBe('passed');
  });

  test("a derived stream that failed is a run warning, after the surveys' own, as in a CLI-built report", async () => {
    const surveys = { format: 1, surveys: { crashes: { warning: true, findings: [{ summary: 'App crashed' }] } } };
    const manifest = { format: 1, streams: { feature: { rows: 0, error: 'HTTP 403' } } };
    const body = (v: unknown) => ({ ok: true, headers: { get: () => null }, arrayBuffer: async () => new TextEncoder().encode(JSON.stringify(v)).buffer });
    const fetch = async (url: string) => {
      if (url === '/static/sess_1/surveys.json') return body(surveys);
      if (url === '/static/sess_1/events/derived.json') return body(manifest);
      if (url.endsWith('/export') || url.endsWith('trace.json')) return { ok: false, status: 404 };
      if (url.endsWith('/events')) return okJson({ streams: [] });
      return okJson([]);
    };
    const deps = {
      fetch, originalYamlFromLogs: () => null, traceScreenshotFiles: () => [],
      runWarningsFromSurveys: () => [{ survey: 'crashes', summary: 'App crashed' }], SURVEYS_FILE: 'surveys.json', MAX_SURVEYS_BYTES: 1024 * 1024,
      runWarningsFromDerivedStreams: (text: string) => Object.keys(JSON.parse(text).streams).map((name) => ({ survey: `derived stream ${name}`, summary: 'failed' })),
      DERIVED_MANIFEST_PATH: 'events/derived.json', MAX_DERIVED_MANIFEST_BYTES: 1024 * 1024,
      mergeRunWarnings: (...lists: any[]) => lists.flatMap((l) => l || []),
    };
    const side = await Payload.fetchSideChannels('sess_1', deps, []);
    expect(side.warnings).toEqual([{ survey: 'crashes', summary: 'App crashed' }, { survey: 'derived stream feature', summary: 'failed' }]);
  });

  // The app chooses its own property names, so `name` and `source` can collide with the two fields
  // that say WHICH event this is. The event's own identity has to win.
  test('an app property named like a canonical field cannot displace the event identity', async () => {
    const side = await Payload.fetchSideChannels('sess_1', {
      fetch: async (url: string) => {
        if (url.endsWith('/export')) return { ok: false, status: 404 };
        if (url.endsWith('/events')) return okJson({ streams: [] });
        if (url.endsWith('/analytics')) {
          return okJson({
            events: [{
              name: 'ItemViewed',
              timeMs: 40,
              source: 'app',
              properties: { name: 'spoofed', source: 'spoofed' },
            }],
          });
        }
        return okJson([]);
      },
      originalYamlFromLogs: () => null,
    }, []);

    expect(JSON.parse(side.events![0].events[0].d)).toEqual({ name: 'ItemViewed', source: 'app' });
  });

  test('a run with no analytics provider wired adds no empty stream', async () => {
    const side = await Payload.fetchSideChannels('sess_1', {
      fetch: async (url: string) => {
        if (url.endsWith('/export')) return { ok: false, status: 404 };
        if (url.endsWith('/events')) return okJson({ streams: [] });
        if (url.endsWith('/analytics')) return okJson({ available: false, events: [] });
        return okJson([]);
      },
      originalYamlFromLogs: () => null,
    }, []);
    expect(side.events).toBeNull();
  });

  // /export re-derives a run's recording from the whole session, so a caller that rebuilds the same
  // run every few hundred milliseconds while it executes has to be able to say "not this time".
  test('skips the recording export when the caller opts out, and asks for it when it does not', async () => {
    const calls: string[] = [];
    const deps = {
      fetch: async (url: string) => {
        calls.push(url);
        if (url.endsWith('/export')) return { ok: true, text: async () => 'trail: []' };
        if (url.endsWith('/events')) return okJson({ streams: [] });
        return okJson([]);
      },
      originalYamlFromLogs: () => 'steps: []',
    };

    const live = await Payload.fetchSideChannels('sess_1', deps, [], false);
    expect(calls.some((u) => u.endsWith('/export'))).toBe(false);
    expect(live.recordingYaml).toBeNull();
    // The authored trail still comes from the logs, so opting out costs the reader nothing else.
    expect(live.originalYaml).toBe('steps: []');

    const done = await Payload.fetchSideChannels('sess_1', deps, [], true);
    expect(calls.some((u) => u.endsWith('/export'))).toBe(true);
    expect(done.recordingYaml).toBe('trail: []');
  });

  test('fetches the logs itself when the caller has none in hand', async () => {
    const calls: string[] = [];
    const side = await Payload.fetchSideChannels('sess_1', {
      fetch: async (url: string) => {
        calls.push(url);
        if (url.endsWith('/export')) return { ok: false, status: 404 };
        if (url.endsWith('/events')) return okJson({ streams: [] });
        return okJson([{ kind: 'log' }]);
      },
      originalYamlFromLogs: (logs: any[]) => `logs:${logs.length}`,
    });
    expect(calls).toContain('/trailrunner/api/session/sess_1/logs');
    expect(side.originalYaml).toBe('logs:1');
  });
});

describe('buildSessionInput', () => {
  const sideChannelFetch = (calls: string[]) => async (url: string) => {
    calls.push(url);
    if (url.startsWith('/static/')) {
      return { ok: true, headers: { get: () => 'image/png' }, arrayBuffer: async () => new Uint8Array([7]).buffer };
    }
    if (url.endsWith('/export')) return { ok: true, text: async () => 'trail: []' };
    if (url.endsWith('/events')) return { ok: true, json: async () => ({ streams: [] }) };
    return { ok: true, json: async () => [] };
  };

  const summary = { id: 'sess_1', title: 'Run', status: 'passed', dur: '2.0s', timestampMs: 0 };

  test('carries the strings read off the logs, and links the frames they name that the trace does not', async () => {
    const lines = [{ captureId: 'typing.png', deviceWidth: 10, deviceHeight: 20, strings: [{ text: 'Code', source: 'text', visible: true }] }];
    const captureLog = { screenshotFile: 'typing.png', visibleStrings: lines[0].strings };
    const input = await Payload.buildSessionInput({
      s: summary, trace: TRACE, llmLogs: [], sessionId: 'sess_1', mode: 'link', logs: [captureLog],
      deps: {
        fetch: sideChannelFetch([]),
        traceScreenshotFiles,
        originalYamlFromLogs: () => null,
        extractVisibleStrings: (logs: unknown[]) => (logs[0] === captureLog ? lines : null),
        visibleStringsShotFiles: (ls: typeof lines) => ls.map((l) => l.captureId),
      },
    });
    expect(input.visibleStrings).toBe(lines);
    expect(input.shots['typing.png']).toBe('/static/sess_1/typing.png');
    expect(input.shots['a.png']).toBe('/static/sess_1/a.png');

    // Logs with no strings on them (recorded before the field existed): no tab, nothing else changes.
    const older = await Payload.buildSessionInput({
      s: summary, trace: TRACE, llmLogs: [], sessionId: 'sess_1', mode: 'link', logs: [{ screenshotFile: 'a.png' }],
      deps: {
        fetch: sideChannelFetch([]), traceScreenshotFiles, originalYamlFromLogs: () => null,
        extractVisibleStrings: () => null, visibleStringsShotFiles: () => ['typing.png'],
      },
    });
    expect(older.visibleStrings).toBeNull();
    expect(Object.keys(older.shots)).not.toContain('typing.png');
  });

  test('a caller that brings no logs gets them fetched once, for both channels read off them', async () => {
    const captureLog = { screenshotFile: 'typing.png', visibleStrings: [] };
    const fetched: string[] = [];
    const seen: unknown[] = [];
    const side = await Payload.fetchSideChannels('sess_1', {
      fetch: async (url: string) => {
        fetched.push(url);
        if (url.endsWith('/logs')) return { ok: true, json: async () => [captureLog] };
        return sideChannelFetch([])(url);
      },
      originalYamlFromLogs: (logs: unknown[]) => { seen.push(logs[0]); return 'trail: []'; },
      extractVisibleStrings: (logs: unknown[]) => { seen.push(logs[0]); return [{ captureId: 'typing.png', deviceWidth: 0, deviceHeight: 0, strings: [] }]; },
    });
    expect(fetched.filter((u) => u.endsWith('/logs'))).toHaveLength(1);
    expect(seen).toEqual([captureLog, captureLog]);
    expect(side.originalYaml).toBe('trail: []');
    expect(side.visibleStrings).toHaveLength(1);
  });

  test('link mode leaves the hierarchies unpacked — no *Gz side channel on the input', async () => {
    const calls: string[] = [];
    let packed = 0;
    const input = await Payload.buildSessionInput({
      s: summary,
      trace: TRACE,
      llmLogs: [{ i: 0 }],
      sessionId: 'sess_1',
      mode: 'link',
      logs: [{ kind: 'log' }],
      deps: {
        fetch: sideChannelFetch(calls),
        traceScreenshotFiles,
        originalYamlFromLogs: () => 'steps: []',
        packSessionInputsHierarchies: async () => { packed++; },
      },
    });

    expect(packed).toBe(0);
    expect(Object.keys(input).filter((k) => k.endsWith('Gz'))).toEqual([]);
    expect(input.hierarchies).toBeUndefined();
    expect(input.hierarchiesGz).toBeUndefined();
    expect(input.shots['a.png']).toBe('/static/sess_1/a.png');
    expect(calls.some((u) => u.startsWith('/static/'))).toBe(false);
    expect(input.meta.title).toBe('Run');
    expect(input.meta.recordingYaml).toBe('trail: []');
    expect(input.meta.originalYaml).toBe('steps: []');
    expect(input.trace).toBe(TRACE);
    expect(input.llmLogs).toEqual([{ i: 0 }]);
    expect(input.events).toBeNull();
    expect(input.attachments).toBeNull();
    expect(input.spans).toBeNull();
  });

  test('attachments referenced by the event streams land on the input, resolved per the mode', async () => {
    const input = await Payload.buildSessionInput({
      s: summary,
      trace: [],
      llmLogs: [],
      sessionId: 'sess_1',
      mode: 'link',
      logs: [],
      deps: {
        fetch: async (url: string) => {
          if (url.endsWith('/export')) return { ok: false, status: 404 };
          if (url.endsWith('/events')) {
            return {
              ok: true,
              json: async () => ({
                streams: [{ streamId: 'speech', label: 'speech', count: 1, events: [{ timeMs: 5, data: { x: 1 } }] }],
              }),
            };
          }
          return { ok: true, json: async () => [] };
        },
        traceScreenshotFiles,
        originalYamlFromLogs: () => null,
        collectStreamAttachmentRefs: () => [{ path: 'attachments/tone.wav', mimeType: 'audio/wav', sizeBytes: 3 }],
        ...ATTACHMENT_POLICY,
      },
    });
    expect(input.attachments).toEqual({ 'attachments/tone.wav': '/static/sess_1/attachments/tone.wav' });
  });

  test('embed mode inlines the frames and hands the input to the hierarchy packer', async () => {
    const calls: string[] = [];
    const packedInputs: any[] = [];
    const input = await Payload.buildSessionInput({
      s: summary,
      trace: TRACE,
      llmLogs: [],
      sessionId: 'sess_1',
      mode: 'embed',
      logs: [{ kind: 'log' }],
      deps: {
        fetch: sideChannelFetch(calls),
        traceScreenshotFiles,
        originalYamlFromLogs: () => null,
        packSessionInputsHierarchies: async (inputs: any[]) => {
          packedInputs.push(...inputs);
          inputs[0].hierarchiesGz = 'gz-bytes';
        },
      },
    });

    expect(input.shots['a.png']).toStartWith('data:image/png;base64,');
    expect(calls.filter((u) => u.startsWith('/static/')).length).toBe(4);
    expect(packedInputs).toEqual([input]);
    expect(input.hierarchiesGz).toBe('gz-bytes');
  });
});

describe('log order (agreeing with the exported report)', () => {
  // The daemon serves a run's records in log-filename order. A driver action and the tool call it
  // belongs to are written under sequential filenames but land microseconds apart, sometimes in the
  // other order — and the extractor folds the pair into one step only when the driver record comes
  // second. Reading a run in filename order therefore shows more steps than its own exported report,
  // which is built from a timestamp-sorted snapshot.
  test('reorders a pair the filenames sequenced the other way round', () => {
    const ordered = Payload.orderLogsForExtraction([
      { name: '006_driver', timestamp: '2026-08-20T10:00:00.120Z' },
      { name: '007_tool', timestamp: '2026-08-20T10:00:00.100Z' },
      { name: '008_objective', timestamp: '2026-08-20T10:00:00.300Z' },
    ]);
    expect(ordered.map((r: any) => r.name)).toEqual(['007_tool', '006_driver', '008_objective']);
  });

  test('records with no usable timestamp keep their filename order, ahead of the timestamped ones', () => {
    const ordered = Payload.orderLogsForExtraction([
      { name: 'later', timestamp: '2026-08-20T10:00:00.200Z' },
      { name: 'no-stamp-1' },
      { name: 'earlier', timestamp: '2026-08-20T10:00:00.100Z' },
      { name: 'no-stamp-2', timestamp: 'not a date' },
    ]);
    expect(ordered.map((r: any) => r.name)).toEqual(['no-stamp-1', 'no-stamp-2', 'earlier', 'later']);
  });

  // The pair above is the common case; this is the same pair a microsecond apart, which is what the
  // agent actually writes. A millisecond-only key would call these equal and leave them in the
  // filename order the sort exists to correct.
  test('reorders a pair that differs only past the millisecond', () => {
    const ordered = Payload.orderLogsForExtraction([
      { name: '006_driver', timestamp: '2026-08-20T10:00:00.100900Z' },
      { name: '007_tool', timestamp: '2026-08-20T10:00:00.100200Z' },
    ]);
    expect(ordered.map((r: any) => r.name)).toEqual(['007_tool', '006_driver']);
  });

  test('a sub-millisecond timestamp still sorts against a whole-millisecond one', () => {
    const ordered = Payload.orderLogsForExtraction([
      { name: 'c', timestamp: '2026-08-20T10:00:00.101Z' },
      { name: 'b', timestamp: '2026-08-20T10:00:00.100500Z' },
      { name: 'a', timestamp: '2026-08-20T10:00:00.100Z' },
    ]);
    expect(ordered.map((r: any) => r.name)).toEqual(['a', 'b', 'c']);
  });

  test('equal timestamps keep the order they arrived in', () => {
    const same = '2026-08-20T10:00:00.000Z';
    const ordered = Payload.orderLogsForExtraction([
      { name: 'a', timestamp: same }, { name: 'b', timestamp: same }, { name: 'c', timestamp: same },
    ]);
    expect(ordered.map((r: any) => r.name)).toEqual(['a', 'b', 'c']);
  });
});

describe('saved-session native stage projection', () => {
  const image = { $attachment: true, path: 'attachments/frame.png', mimeType: 'image/png', sizeBytes: 12 };
  const data = { kind: 'frame', $stage: { slot: 'canvas', attachment: image } };
  const line = (timeMs: number, payload: any = data, extra: any = {}) => JSON.stringify({ timeMs, data: payload, ...extra });
  const source = (streamId: string, events: any[], truncated = false) => ({ streamId, label: 'canvas', count: events.length, truncated, events });
  async function assemble(streams: any[], files: Record<string, string>, extra: any = {}) {
    const calls: string[] = [], before = JSON.stringify(streams);
    const side = await Payload.fetchSideChannels('saved', {
      buildEventStream, applyDerivedLanes, parseDeviceClockSync, isSafeSessionRelativePath,
      originalYamlFromLogs: () => null,
      fetch: async (url: string) => {
        calls.push(url);
        if (url.endsWith('/events')) return Response.json({ streams });
        if (files[url] !== undefined) return new Response(files[url]);
        return new Response(null, { status: 404 });
      },
      ...extra,
    }, []);
    expect(JSON.stringify(streams)).toBe(before);
    return { events: side.events, calls };
  }

  test('shared JVM reader fixtures retain generic data and zero while only original timed marks project', async () => {
    const decoded = parityFixtures.lines.filter((entry) => entry.payload !== null);
    const events = decoded.map((entry) => ({ timeMs: entry.t ?? 0, data: entry.payload, ...('clock' in entry ? { clock: entry.clock } : {}) }));
    const result = await assemble([source('app.canvas', events)], {
      '/static/saved/events/app.canvas.ndjson': parityFixtures.lines.map((e) => e.line).join('\n'),
    });
    const stream = result.events![0];
    expect(stream.name).toBe('app.canvas');
    expect(stream.title).toBe('canvas');
    expect(stream.events).toEqual(events.map((e) => ({ t: e.timeMs, d: JSON.stringify(e.data), ...('clock' in e ? { clock: e.clock } : {}) })));
    expect(stream.stage?.map((mark: any) => [mark.t, mark.index])).toEqual(
      [0, 12, 12, 20, 30].map((t, i) => [t, decoded.findIndex((e) => e.t === 0) + i]),
    );
    expect(stream.stage?.[3].attachment).toBeNull();
  });

  test.each([false, true])('explicit null envelopes match without changing generic data (rows: %s)', async (rows) => {
    const clear = { $stage: { slot: 'canvas', attachment: null } };
    const raw = [
      { timeMs: 1, data: null }, { timeMs: 2 },
      { timeMs: 3, data: { timeMs: 1, data: null } },
      { timeMs: 4, data: [null, { data: null }] },
      { timeMs: 5, data: false }, { timeMs: 6, data: '' },
      { timeMs: 0, data }, { timeMs: 7, data }, { timeMs: 7, data }, { timeMs: 8, data: clear },
    ].map((entry) => rows ? { ...entry, row: { label: 'Event' } } : entry);
    // Kotlin's JsonNull is an explicit payload; only an absent data key retains its envelope.
    const events = raw.map((entry) => ({ timeMs: entry.timeMs, data: Object.hasOwn(entry, 'data') ? entry.data : entry }));
    const result = await assemble([source('native', events)], {
      '/static/saved/events/native.ndjson': raw.map((entry) => JSON.stringify(entry)).join('\n'),
    });
    expect(result.events![0].stage?.map((mark: any) => [mark.t, mark.index])).toEqual([[0, 6], [7, 7], [7, 8], [8, 9]]);
    expect(result.events![0].stage?.[3].attachment).toBeNull();
    expect(result.events![0].events).toEqual(events.map((event) => ({ t: event.timeMs, d: JSON.stringify(event.data == null ? event : event.data) })));
  });

  test.each([false, true])('null-envelope siblings cannot mark or clear, but later domain payloads can (rows: %s)', async (rows) => {
    const clear = { $stage: { slot: 'canvas', attachment: null } };
    const sibling = { $stage: { slot: 'canvas', attachment: { ...image, path: 'attachments/sibling.png' } } };
    const raw = [
      { timeMs: 1, data },
      { timeMs: 2, data: null, ...clear },
      { timeMs: 3, data: null, ...sibling },
      { timeMs: 4, data: { timeMs: 98, data: null, ...data } },
      { timeMs: 5, data: clear },
      { timeMs: 6, ...data },
    ].map((entry) => rows ? { ...entry, row: { label: 'Event' } } : entry);
    const events = raw.map((entry) => ({ timeMs: entry.timeMs, data: Object.hasOwn(entry, 'data') ? entry.data : entry }));
    const files = { '/static/saved/events/native.ndjson': raw.map((entry) => JSON.stringify(entry)).join('\n') };
    for (const end of [3, 6]) {
      const prefix = events.slice(0, end);
      const result = await assemble([source('native', prefix, true)], files);
      const projected = result.events![0];
      expect(projected.total).toBe(end);
      expect(projected.truncated).toBe(true);
      expect(projected.events).toEqual(prefix.map((event) => ({ t: event.timeMs, d: JSON.stringify(event.data == null ? event : event.data) })));
      expect(projected.stage?.map((mark: any) => [mark.t, mark.index, mark.attachment?.path ?? null])).toEqual(
        end === 3 ? [[1, 0, image.path]] : [[1, 0, image.path], [4, 3, image.path], [5, 4, null], [6, 5, image.path]],
      );
    }
  });

  test('null compatibility cannot unwrap an envelope-shaped payload or hide changed source data', async () => {
    const events = [{ timeMs: 1, data: null }, { timeMs: 2, data }];
    for (const first of [line(1, { timeMs: 1, data: null }), line(1, { nested: null }), line(1, false), JSON.stringify({ timeMs: 1 })]) {
      const result = await assemble([source('native', events)], {
        '/static/saved/events/native.ndjson': [first, line(2)].join('\n'),
      });
      expect(result.events![0].stage).toBeUndefined();
    }
    const absent = { timeMs: 1 };
    const result = await assemble([source('native', [{ timeMs: 1, data: absent }, { timeMs: 2, data }])], {
      '/static/saved/events/native.ndjson': [line(1, null), line(2)].join('\n'),
    });
    expect(result.events![0].stage).toBeUndefined();
  });

  test('unmarked, nested and ordinary attachment streams add neither source reads nor stage metadata', async () => {
    const events = [{ timeMs: 1, data: { image, nested: data } }];
    const result = await assemble([source('plain', events)], {});
    expect(result.events).toEqual([{ name: 'canvas', total: 1, truncated: false, events: [{ t: 1, d: JSON.stringify(events[0].data) }] }]);
    expect(result.calls.some((url) => url.endsWith('.ndjson') || url.endsWith('session_device_clock.json'))).toBe(false);
  });

  test('aliasing labels keep separate source identities and tied occurrences keep source indices', async () => {
    const events = [{ timeMs: 1, data }, { timeMs: 1, data }];
    const result = await assemble(['one.canvas', 'two.canvas'].map((id) => source(id, events)), {
      '/static/saved/events/one.canvas.ndjson': [line(1), line(1)].join('\n'),
      '/static/saved/events/two.canvas.ndjson': [line(1), line(1)].join('\n'),
    });
    expect(result.events?.map((s: any) => [s.name, s.title, s.stage.map((m: any) => m.index)])).toEqual([
      ['one.canvas', 'canvas', [0, 1]], ['two.canvas', 'canvas', [0, 1]],
    ]);
  });

  test('a truncated DTO admits only its matching source prefix, not later marks or clears', async () => {
    const events = Array.from({ length: 2000 }, (_, i) => ({ timeMs: i, data: i === 1999 ? data : { i } }));
    const clear = { $stage: { slot: 'canvas', attachment: null } };
    const result = await assemble([source('native', events, true)], {
      '/static/saved/events/native.ndjson': [...events.map((e) => line(e.timeMs, e.data)), line(2000), line(2001, clear)].join('\n'),
    });
    expect(result.events![0].total).toBe(2000);
    expect(result.events![0].truncated).toBe(true);
    expect(result.events![0].events).toHaveLength(2000);
    expect(result.events![0].stage?.map((m: any) => [m.t, m.index, m.attachment?.path])).toEqual([[1999, 1999, image.path]]);
  });

  test('unreadable, changed or over-budget sources keep the generic prefix without stage', async () => {
    const events = [{ timeMs: 1, data }];
    for (const text of [undefined, 'not json', line(2), line(1, { ...data, changed: true }), line(1, { ...data, pad: 'x'.repeat(2_000_000) })]) {
      const files = text === undefined ? {} : { '/static/saved/events/native.ndjson': text };
      const result = await assemble([source('native', events, true)], files);
      expect(result.events![0]).toEqual({ name: 'canvas', total: 1, truncated: true, events: [{ t: 1, d: JSON.stringify(data) }] });
    }
  });

  test('native source reads share the established total and per-file budgets', async () => {
    const body = line(1), events = [{ timeMs: 1, data }];
    const result = await assemble(['one', 'two'].map((id) => source(id, events)), {
      '/static/saved/events/one.ndjson': body, '/static/saved/events/two.ndjson': body,
    }, { MAX_EVENT_STREAMS_TOTAL_CHARS: body.length });
    expect(result.events?.map((s: any) => !!s.stage)).toEqual([true, false]);
    expect(result.calls).not.toContain('/static/saved/events/two.ndjson');
    const capped = await assemble([source('one', events)], { '/static/saved/events/one.ndjson': body }, { MAX_EVENT_STREAM_BYTES: body.length - 1 });
    expect(capped.events![0].stage).toBeUndefined();
  });

  test('measured source clocks align once; unaligned marks stay out, including row-bearing sources', async () => {
    const clock = JSON.stringify({ startDeviceId: 'phone', devices: [
      { deviceId: 'phone', deviceName: 'phone', samples: [{ hostBeforeMs: 1000, hostAfterMs: 1010, deviceMs: 6005 }] },
    ] });
    const file = line(6005, data, { clock: 'device', row: { label: 'Frame' } });
    const aligned = await assemble([source('native', [{ timeMs: 1005, data }])], {
      '/static/saved/events/native.ndjson': file, '/static/saved/session_device_clock.json': clock,
    });
    expect(aligned.events![0].stage?.map((m: any) => m.t)).toEqual([1005]);
    expect(aligned.events![0].events).toEqual([{ t: 1005, d: JSON.stringify(data) }]);
    const unaligned = await assemble([source('native', [{ timeMs: 6005, data, clock: 'device' }])], { '/static/saved/events/native.ndjson': file });
    expect(unaligned.events![0].stage).toBeUndefined();
  });

  test('derived stages remain authoritative and native data never invokes a legacy upgrade', async () => {
    const invalid = { ...data, $stage: null, image };
    const result = await assemble([
      source('derived', [{ timeMs: 1, data }]), source('invalid', [{ timeMs: 1, data: invalid }]),
    ], {
      '/static/saved/events/derived.json': JSON.stringify({ format: 1, streams: { derived: { rows: 1, title: 'Derived' } } }),
      '/static/saved/events/derived.ndjson': line(1, data, { row: { label: 'Frame' } }),
      '/static/saved/events/invalid.ndjson': line(1, invalid),
    });
    expect(result.events?.find((s: any) => s.name === 'derived')?.stage).toHaveLength(1);
    expect(result.events?.filter((s: any) => s.name !== 'derived').every((s: any) => !s.stage)).toBe(true);
    expect(result.calls.filter((url) => url.endsWith('/derived.ndjson'))).toHaveLength(1);
  });

  test('unsafe source and original paths cannot become stage attachments', async () => {
    const unsafe = { ...data, $stage: { slot: 'canvas', attachment: { ...image, path: '../other/frame.png' } } };
    const result = await assemble([source('../other', [{ timeMs: 1, data }]), source('native', [{ timeMs: 1, data: unsafe }])], {
      '/static/saved/events/native.ndjson': line(1, unsafe),
    });
    expect(result.calls.some((url) => url.includes('..'))).toBe(false);
    expect(result.events?.every((s: any) => !s.stage)).toBe(true);
  });
});
