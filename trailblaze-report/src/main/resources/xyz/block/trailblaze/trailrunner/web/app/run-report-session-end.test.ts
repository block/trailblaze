import { afterEach, beforeEach, expect, test } from 'bun:test';
import { Window } from 'happy-dom';
import { EPOCH, STATUS, completion, record, sessionLogs, stageLine, stageLines } from '../../../../../../../../test/resources/session-end';
import { buildEventStream } from '../../../report/run-report-events';
import { extractTrace, slimTraceForShare } from './run-report-extract';
import { buildTheaterStory, theaterStageAdmission } from './run-report-theater-model';
import { stageAt, stageItems } from './run-report-stage';
import { mountTheater } from './run-report-theater';
import type { ReportTabMount } from './run-report-tab-host';

const traceOf = (logs = sessionLogs()) => slimTraceForShare(extractTrace(logs));
const stream = () => buildEventStream('samples.ndjson', stageLines)!;
const input = (logs = sessionLogs()) => ({ trace: traceOf(logs), clips: [], meta: {}, stageTimes: [EPOCH + 12_000, EPOCH + 16_000] });

test('the owning completion extends a recording-free story and admits the true late mark and clear', () => {
  const logs = sessionLogs(), before = structuredClone(logs);
  const source = input(logs);
  const story = buildTheaterStory(source);
  expect([story.originMs, story.endMs]).toEqual([EPOCH, 20_000]);
  expect(story.chapters[0].actions.map(a => [a.t, a.durMs])).toEqual([[7500, 200]]);
  expect(stageItems([stream()], theaterStageAdmission(source)).map(m => [m.t, m.attachment?.path ?? null]))
    .toEqual([[EPOCH + 12_000, 'attachments/sample.png'], [EPOCH + 16_000, null]]);
  const items = stageItems([stream()], theaterStageAdmission(source));
  expect([11_999, 12_000, 15_999, 16_000, 20_000].map(t => stageAt(items, EPOCH + t)[0]?.active?.attachment?.path ?? null))
    .toEqual([null, 'attachments/sample.png', 'attachments/sample.png', null, null]);
  expect(buildTheaterStory({ ...source, stageTimes: [] }).endMs).toBe(20_000);
  expect(logs).toEqual(before);
  expect(JSON.stringify(source.trace)).not.toContain('sessionStatus');
});

test.each(['Succeeded', 'SucceededWithSelfHeal', 'Failed', 'FailedWithSelfHeal', 'Cancelled', 'TimeoutReached', 'MaxCallsLimitReached'])('a terminal %s status is completion, not just success', kind => {
  const logs = sessionLogs();
  logs[4] = record('TrailblazeSessionStatusChangeLog', 20_000, { sessionStatus: { class: STATUS + 'Ended.' + kind, durationMs: 20_000 } });
  expect(buildTheaterStory(input(logs)).endMs).toBe(20_000);
});

test('an anchored device lifecycle uses the existing host-clock normalization, not its raw skew', () => {
  const logs = sessionLogs().map(log => ({ ...log, clock: 'device',
    timestamp: new Date(Date.parse(log.timestamp) + 5000).toISOString(),
    ...(log.class.endsWith('.TrailblazeToolLog') ? { hostReceivedAt: new Date(EPOCH + 7700).toISOString() } : {}),
  }));
  const source = input(logs);
  expect(buildTheaterStory(source).endMs).toBe(20_000);
  expect(stageItems([stream()], theaterStageAdmission(source)).map(item => item.t)).toEqual([EPOCH + 12_000, EPOCH + 16_000]);
});

test('a sibling completion does not extend the owner, with or without its own completion', () => {
  expect(buildTheaterStory(input([...sessionLogs(), completion(60_000, 'sibling')])).endMs).toBe(20_000);
  expect(buildTheaterStory(input([...sessionLogs().slice(0, -1), completion(60_000, 'sibling')])).endMs).toBe(7700);
});

test.each([
  ['absent', () => sessionLogs().slice(0, -1)],
  ['objective only', () => [...sessionLogs().slice(0, -1), record('ObjectiveCompleteLog', 60_000)]],
  ['no start', () => sessionLogs().slice(1)],
  ['unmeasured device clock', () => sessionLogs().map(l => ({ ...l, clock: 'device' }))],
  ['missing owner', () => sessionLogs().map(l => ({ ...l, session: '' }))],
  ['unknown terminal kind', () => [...sessionLogs().slice(0, -1), record('TrailblazeSessionStatusChangeLog', 20_000, { sessionStatus: { class: STATUS + 'Unknown' } })]],
  ['no terminal stamp', () => [...sessionLogs().slice(0, -1), { ...completion(), timestamp: '' }]],
  ['reversed lifecycle', () => [...sessionLogs().slice(0, -1), completion(-1)]],
] as const)('%s retains the trace fallback; display metadata and later marks cannot invent an end', (_name, logs) => {
  const source = { ...input(logs()), meta: { ranAt: new Date(EPOCH).toISOString(), durationMs: 60_000, status: 'passed' } };
  expect(buildTheaterStory(source).endMs).toBe(7700);
  expect(stageItems([stream()], theaterStageAdmission(source))).toEqual([]);
});

test('clips keep their existing coverage and the fixed two-second boundary does not grow with annotations', () => {
  const source = input();
  const clips = [{ startMs: EPOCH, endMs: EPOCH + 9000 }, { startMs: EPOCH + 10_000, endMs: EPOCH + 25_000 }];
  expect(buildTheaterStory({ ...source, clips }).endMs).toBe(25_000);
  const short = { ...source, clips: clips.slice(0, 1) };
  expect(buildTheaterStory(short).endMs).toBe(9000);
  expect(theaterStageAdmission(short)(EPOCH + 12_000)).toBe(false);
  const accepts = theaterStageAdmission(source);
  expect([22_000, 22_001, 24_000].map(t => accepts(EPOCH + t))).toEqual([true, false, false]);
  expect(buildTheaterStory({ ...source, stageTimes: [EPOCH + 22_000, EPOCH + 24_000] }).endMs).toBe(22_000);
  const deviceStream = buildEventStream('samples.ndjson', [JSON.stringify({ ...JSON.parse(stageLine(12_000, true)), clock: 'device' })])!;
  expect(stageItems([deviceStream], accepts)).toEqual([]);
});

let browser: Window, mounted: ReportTabMount | undefined;
const originals = new Map<string, PropertyDescriptor | undefined>();
beforeEach(() => {
  browser = new Window({ url: 'https://report.example/' });
  for (const key of ['window', 'document', 'Element', 'HTMLElement', 'HTMLVideoElement', 'HTMLImageElement', 'Image', 'ResizeObserver', 'requestAnimationFrame', 'cancelAnimationFrame', 'localStorage']) {
    originals.set(key, Object.getOwnPropertyDescriptor(globalThis, key));
    Object.defineProperty(globalThis, key, { configurable: true, writable: true, value: Reflect.get(browser, key) });
  }
});
afterEach(async () => {
  mounted?.dispose(); mounted = undefined;
  await browser.happyDOM.abort();
  for (const [key, descriptor] of originals) {
    if (descriptor) Object.defineProperty(globalThis, key, descriptor); else Reflect.deleteProperty(globalThis, key);
  }
  originals.clear();
});

// DOM-only range/control checks; real-browser proof covers decoded media and clear rendering.
test.each([11_999, 12_000, 15_999, 16_000, 20_000])('mounted no-video Theater reaches %ims and exposes evidence controls', at => {
  const container = document.createElement('div'); document.body.append(container);
  const state: Record<string, unknown> = {};
  mounted = mountTheater(container, {
    session: { trace: traceOf(), meta: {}, llm: [], shots: {}, recordingYaml: null, originalYaml: null },
    sessionIndex: 0, clips: [], shotSrc: () => null, events: [stream()], eventsPending: false,
    attachmentSrc: () => null,
    network: null, reducedMotion: true, initialEpochMs: EPOCH + at, setEpochMs() {}, openTab() {}, state,
  });
  expect(container.querySelector('[data-story-slider]')?.getAttribute('aria-valuemax')).toBe('20');
  expect(container.querySelector('[data-story-slider]')?.getAttribute('aria-valuenow')).toBe(String(Math.floor(at / 1000)));
  const open = container.querySelector<HTMLButtonElement>('.storyevidenceopen');
  expect(open?.hidden).toBe(at < 12_000);
});
