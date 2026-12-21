import { describe, expect, test } from 'bun:test';
import { Window } from 'happy-dom';
import { extractTrace, slimTraceForShare } from './run-report-extract';
import { buildTheaterStory, cameraCuts, lapseWindows, settledMs, snapshotAt, stepClock } from './run-report-theater-model';
import { mountTheater } from './run-report-theater';
import { T0, navigationLogs, resolvedTarget, tool, tracks, visitLogs } from '../../../../../../../../test/resources/device-transitions';

const trace = (logs: ReturnType<typeof visitLogs>) => slimTraceForShare(extractTrace(logs));
const story = (logs: ReturnType<typeof visitLogs>) => buildTheaterStory({ trace: trace(logs), meta: {}, clips: tracks() });
const selected = (s: ReturnType<typeof story>, t: number, playing = false, grid = false) =>
  snapshotAt(s, cameraCuts(s.chapters), { t, playing, rate: 1 }, { speed: 1, grid }).onAir;

for (const folded of [false, true]) describe(folded ? 'folded executed dispatches' : 'ordinary executed rows', () => {
  test('a final unpictured visit owns its interval without inventing an action', () => {
    const s = story(visitLogs(folded));
    expect(s.chapters.map((c) => [c.device, c.startMs, c.endMs])).toEqual([
      ['primary', 0, 500], ['companion', 500, 650],
    ]);
    expect(s.chapters[1].actions).toEqual([]);
    expect(s.chapters[1].devices).toEqual(['companion', 'primary']);
    expect(s.devices.map((d) => [d.name, d.activeMs])).toEqual([['primary', 600], ['companion', 50]]);
    expect(settledMs(s.chapters[1])).toBe(600);
    for (const playing of [false, true]) for (const grid of [false, true]) {
      expect([499, 500, 599, 600, 650, 3000].map((t) => selected(s, t, playing, grid)))
        .toEqual(['primary', 'primary', 'primary', 'companion', 'companion', 'companion']);
    }
  });

  test('a silent visit after an earlier visible action does not erase its owner', () => {
    const logs = visitLogs(folded).filter((entry) => !entry.class.endsWith('ObjectiveCompleteLog') && entry.timestamp !== new Date(T0 + 500).toISOString());
    const s = story(logs);
    expect(s.chapters[0].actions.map((a) => [a.tool, a.device])).toEqual([['tapOnPoint', 'primary']]);
    expect([599, 600, 650].map((t) => selected(s, t, true))).toEqual(['primary', 'companion', 'companion']);
    expect(s.devices.map((d) => d.activeMs)).toEqual([600, 50]);
  });

  test('a failed visit preserves the earlier device', () => {
    const s = story(visitLogs(folded, true));
    expect(s.chapters[1].device).toBe('primary');
    expect(selected(s, 650, true)).toBe('primary');
  });

  test('a later chapter boundary and return keep both observed visits', () => {
    const s = story(visitLogs(folded, false, true));
    expect([599, 600, 799, 800, 899, 900, 1200].map((t) => selected(s, t, true)))
      .toEqual(['primary', 'companion', 'companion', 'companion', 'companion', 'primary', 'primary']);
    expect(s.chapters[1].endMs).toBe(800);
  });

  test('unpictured Android navigation is an action AND a name-only handoff', () => {
    const s = story(navigationLogs(folded));
    const action = s.chapters[1].actions.find((a) => a.tool === 'android_adbShell')!;
    expect(action).toMatchObject({ device: 'companion', t: 700, durMs: 50, label: 'Open link', ok: true });
    expect(action.mark).toBeUndefined();
    expect(action.detail).toBeUndefined();
    expect(action.url).toBeUndefined();
    expect(s.handoffs).toEqual([{ variable: 'link', from: 'primary', to: 'companion', producedMs: 150, consumedMs: 700, fromChapter: 0, toChapter: 1 }]);
    expect(JSON.stringify(s)).not.toContain(resolvedTarget);
    expect(s.devices.every((d) => d.frames.length === 0)).toBe(true);
  });

  test('navigation without a producer stays visible without a guessed handoff', () => {
    const s = story(navigationLogs(folded, false));
    expect(s.chapters[1].actions.map((a) => a.tool)).toEqual(['android_adbShell']);
    expect(s.handoffs).toEqual([]);
  });

  test('non-navigation plumbing stays hidden', () => {
    const s = story(navigationLogs(folded, true, false));
    expect(s.chapters[1].actions).toEqual([]);
    expect(s.handoffs).toEqual([]);
  });
});

const stepLog = (step: string, t: number, deviceName: string) => ({
  class: 'xyz.block.trailblaze.logs.client.TrailblazeLog.ObjectiveStartLog',
  timestamp: new Date(T0 + t).toISOString(),
  promptStep: { step },
  deviceName,
});

const failedRootSwitchLogs = () => [
  stepLog('Start on primary', 0, 'primary'),
  tool('tapOnPoint', 100, {}, { deviceName: 'primary' }),
  stepLog('Recover after failed switch', 500, 'primary'),
  tool('switchDevice', 550, { name: 'unbound' }, { successful: false, errorMessage: 'Unknown device unbound', deviceName: 'unbound', traceId: 'recover' }),
  tool('switchDevice', 600, { name: 'companion' }, { successful: true, deviceName: 'companion', traceId: 'recover' }),
];

test('a folded failed root switch to an unbound name preserves the prior binding without a capture', () => {
  const rows = trace(failedRootSwitchLogs());
  expect(rows[3]).toMatchObject({ label: 'switchDevice', ok: false, device: 'companion' });
  expect(rows[3].switchTo).toBeUndefined();
  const s = buildTheaterStory({ trace: rows, meta: {}, clips: [] });
  expect(s.devices.map((d) => [d.name, d.activeMs])).toEqual([['primary', 600], ['companion', 50]]);
  expect(s.chapters[1].devices).toEqual(['companion', 'primary']);
  expect(s.chapters[1].visits).toEqual([{ t: 500, device: 'primary' }, { t: 600, device: 'companion' }]);
  expect([500, 550, 599, 600, 650].map((t) => selected(s, t, true))).toEqual(['primary', 'primary', 'primary', 'companion', 'companion']);
});

test('a folded succeeded root switch survives when a later child fails in the same batch', () => {
  const logs = [
    stepLog('Start on primary', 0, 'primary'),
    tool('tapOnPoint', 100, {}, { deviceName: 'primary' }),
    stepLog('Switch, fail action, and return', 500, 'primary'),
    tool('switchDevice', 550, { name: 'companion' }, { successful: true, deviceName: 'companion', traceId: 'mixed' }),
    tool('tapOnPoint', 600, {}, { successful: false, errorMessage: 'Target missing', traceId: 'mixed' }),
    tool('switchDevice', 700, { name: 'primary' }, { successful: true, deviceName: 'primary', traceId: 'mixed' }),
  ];
  const rows = trace(logs);
  expect(rows[3]).toMatchObject({ label: 'switchDevice', ok: false, switchTo: 'companion', device: 'primary' });
  const s = buildTheaterStory({ trace: rows, meta: {}, clips: [] });
  expect(s.devices.map((d) => [d.name, d.activeMs])).toEqual([['primary', 600], ['companion', 150]]);
  expect(s.chapters[1].actions.map((a) => [a.tool, a.device, a.ok])).toEqual([['tapOnPoint', 'companion', false]]);
  expect([500, 550, 600, 699, 700, 750].map((t) => selected(s, t, true)))
    .toEqual(['primary', 'companion', 'companion', 'companion', 'primary', 'primary']);
});

test('default time-lapse playback slows for a short visit inside an actionless chapter', () => {
  const logs = [
    stepLog('Wait and check companion briefly', 0, 'primary'),
    tool('switchDevice', 5000, { name: 'companion' }, { deviceName: 'companion' }),
    tool('switchDevice', 5050, { name: 'primary' }, { deviceName: 'primary' }),
    stepLog('Finish', 10_000, 'primary'),
  ];
  const s = buildTheaterStory({ trace: trace(logs), meta: {}, clips: tracks(10_000) });
  const windows = lapseWindows(s);
  expect(windows).toEqual([[1000, 3500], [6050, 8500]]);
  const cuts = cameraCuts(s.chapters);
  const seen = new Set<string>();
  let t = 0, rate = 1;
  while (t < 10_000) {
    seen.add(snapshotAt(s, cuts, { t, playing: true, rate }, { speed: 1, grid: false }).onAir);
    ({ t, rate } = stepClock(t, rate, 1, true, windows, 0.016));
  }
  expect(seen.has('companion')).toBe(true);
});

test('Android openUrl folded with its nested android_adbShell produces one script line', () => {
  const adbCommand = ['am', 'start', '-W', '-a', 'android.intent.action.VIEW', '-c', 'android.intent.category.BROWSABLE', '-d', resolvedTarget];
  for (const adbFirst of [false, true]) {
    const outer = tool('openUrl', 600, { url: resolvedTarget }, { traceId: 'open-url', deviceName: 'companion' });
    const inner = tool('android_adbShell', 610, { command: adbCommand }, { traceId: 'open-url', deviceName: 'companion' });
    const logs = [
      stepLog('Open URL on companion', 500, 'companion'),
      ...(adbFirst ? [inner, outer] : [outer, inner]),
    ];
    const s = buildTheaterStory({ trace: trace(logs), meta: {}, clips: tracks() });
    expect(s.chapters[0].actions.map((a) => [a.tool, a.label])).toEqual([['openUrl', 'Open url']]);
  }
});

test('an unrelated action folded with Android link navigation keeps both actions and the handoff', () => {
  const logs = [
    stepLog('Store a link', 0, 'primary'),
    tool('readBarcodeFromScreen', 100, { variable: 'link' }, { deviceName: 'primary' }),
    stepLog('Tap and open link on companion', 500, 'primary'),
    tool('switchDevice', 600, { name: 'companion' }, { deviceName: 'companion' }),
    tool('tapOnPoint', 650, {}, { traceId: 'mixed-nav', deviceName: 'companion' }),
    tool('android_adbShell', 700, { command: ['am', 'start', '-d', resolvedTarget] }, {
      traceId: 'mixed-nav',
      deviceName: 'companion',
      rawTrailblazeTool: { raw: { command: ['am', 'start', '-d', '{{link}}'] } },
    }),
  ];
  const s = buildTheaterStory({ trace: trace(logs), meta: {}, clips: tracks() });
  expect(s.chapters[1].actions.map((a) => [a.tool, a.label, a.device])).toEqual([
    ['tapOnPoint', 'Tap on point', 'companion'],
    ['android_adbShell', 'Open link', 'companion'],
  ]);
  expect(s.handoffs).toEqual([{ variable: 'link', from: 'primary', to: 'companion', producedMs: 150, consumedMs: 700, fromChapter: 0, toChapter: 1 }]);
  expect(JSON.stringify(s)).not.toContain(resolvedTarget);
});

test('the mounted player selects the visited recording and shows the unpictured consumer beside its handoff', async () => {
  const browser = new Window({ url: 'https://report.example/' });
  const originals = new Map<string, PropertyDescriptor | undefined>();
  try {
    for (const key of ['window', 'document', 'Element', 'HTMLElement', 'HTMLVideoElement', 'HTMLImageElement', 'Image', 'ResizeObserver', 'requestAnimationFrame', 'cancelAnimationFrame', 'localStorage']) {
      originals.set(key, Object.getOwnPropertyDescriptor(globalThis, key));
      Object.defineProperty(globalThis, key, { configurable: true, writable: true, value: Reflect.get(browser, key) });
    }
    for (const [logs, at, device] of [[visitLogs(), 599, 'primary'], [visitLogs(), 650, 'companion'], [navigationLogs(true), 700, 'companion']] as const) {
      const container = document.createElement('div'); document.body.append(container);
      const mounted = mountTheater(container, {
        session: { trace: trace(logs), meta: {}, llm: [], shots: {}, recordingYaml: null, originalYaml: null },
        sessionIndex: 0, clips: tracks().map((clip) => ({ ...clip, url: `https://report.example/${clip.device}.webm`, mime: 'video/webm' })),
        shotSrc: () => null, events: null, eventsPending: false, network: null, reducedMotion: true,
        initialEpochMs: T0 + at, setEpochMs() {}, openTab() {}, state: {},
      });
      try {
        expect(container.querySelector(`[data-story-pin="${device}"]`)?.getAttribute('data-role')).toBe('program');
        expect(container.querySelector('[data-story-chapter="1"] [data-story-loop]')?.getAttribute('data-story-loop')).toBe(at === 700 ? '500,750' : '500,650');
        if (at === 700) {
          expect(container.querySelector('.storyhandoff')?.textContent).toContain('{{link}}');
          expect(container.querySelector('[data-story-chapter="1"] .storyactions')?.textContent).toContain('Open link');
          expect(container.textContent).not.toContain(resolvedTarget);
        }
      } finally { mounted.dispose(); container.remove(); }
    }
    const bare = document.createElement('div'); document.body.append(bare);
    const mountedBare = mountTheater(bare, {
      session: { trace: trace(failedRootSwitchLogs()), meta: {}, llm: [], shots: {}, recordingYaml: null, originalYaml: null },
      sessionIndex: 0, clips: [], shotSrc: () => null, events: null, eventsPending: false, network: null, reducedMotion: true,
      initialEpochMs: T0 + 600, setEpochMs() {}, openTab() {}, state: {},
    });
    try {
      expect(bare.querySelector('[data-story-pin="companion"]')?.getAttribute('data-role')).toBe('program');
      expect(bare.querySelector('[data-story-pin="unbound"]')).toBeNull();
    } finally { mountedBare.dispose(); bare.remove(); }
  } finally {
    await browser.happyDOM.abort();
    for (const [key, descriptor] of originals) if (descriptor) Object.defineProperty(globalThis, key, descriptor); else Reflect.deleteProperty(globalThis, key);
  }
});
