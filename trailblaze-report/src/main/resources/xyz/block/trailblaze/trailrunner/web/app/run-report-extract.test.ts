// Behavior of the dispatches a tool batch folds under its row (toolChildren), as the report's
// timeline rows and the Theater read them.
import { describe, expect, test } from 'bun:test';
import { conditionalNestedBranchVerdicts, declaredDeviceClassifiers, extractTrace, slimTraceForShare } from './run-report-extract';
import { buildTheaterStory, insetAt } from './run-report-theater-model';

const T = 'xyz.block.trailblaze.logs.client.TrailblazeLog';
const at = (second: number) => `2024-01-01T00:00:${String(second).padStart(2, '0')}Z`;
const tool = (name: string, second: number, durationMs: number, raw: Record<string, unknown> = {}, extra: Record<string, unknown> = {}) => ({
  class: `${T}.TrailblazeToolLog`, toolName: name, traceId: 'batch', successful: true, durationMs, trailblazeTool: { raw }, timestamp: at(second), ...extra,
});
const tapLog = (second: number, x: number, y: number, extra: Record<string, unknown> = {}) => ({
  class: `${T}.MaestroDriverLog`, traceId: 'batch', action: { class: 'xyz.AgentDriverAction.TapPoint', x, y },
  deviceWidth: 1080, deviceHeight: 2400, timestamp: at(second), ...extra,
});

describe('nested conditional verdict annotations', () => {
  test('reads parent verdicts before descendants and keeps sibling order', () => {
    expect(conditionalNestedBranchVerdicts('ran=then nested=[ran=else nested=[ran=then]; ran=else]'))
      .toEqual(['else', 'then', 'else']);
  });

  test('ignores absent annotations or a list with an invalid entry', () => {
    expect(conditionalNestedBranchVerdicts('ran=then')).toBeUndefined();
    expect(conditionalNestedBranchVerdicts('ran=then nested=[ran=else; condition=false]')).toBeUndefined();
  });

  test('supports four levels of nested verdicts', () => {
    const fourLevels = 'ran=then nested=[ran=else nested=[ran=then nested=[ran=else nested=[ran=then]]]]';
    expect(conditionalNestedBranchVerdicts(fourLevels)).toEqual(['else', 'then', 'else', 'then']);
    expect(conditionalNestedBranchVerdicts(`ran=else nested=[${fourLevels}]`)).toBeUndefined();
  });

  test('supports up to 1024 verdicts', () => {
    const verdictList = Array(1024).fill('ran=else').join('; ');
    expect(conditionalNestedBranchVerdicts(`ran=then nested=[${verdictList}]`)).toHaveLength(1024);
    expect(conditionalNestedBranchVerdicts(`ran=then nested=[${verdictList}; ran=then]`)).toBeUndefined();
  });

  test('ignores annotations in summaries longer than 64 Ki characters', () => {
    const summary = 'ran=then nested=[ran=else]'.padEnd(64 * 1024);
    expect(conditionalNestedBranchVerdicts(summary)).toEqual(['else']);
    expect(conditionalNestedBranchVerdicts(`${summary} `)).toBeUndefined();
  });
});

describe('a tool batch\'s folded dispatches', () => {
  const objective = { class: `${T}.ObjectiveStartLog`, promptStep: { step: 'Sign in' }, timestamp: at(0) };

  test('a dispatch that waited before acting carries the instant the driver tapped, not its start', () => {
    const [, row] = extractTrace([
      objective,
      tool('signIn', 1, 100),
      tool('tapOn', 2, 6000, { text: 'Next' }),
      tapLog(6, 10, 20),
    ]);
    const [child] = row.children!;
    expect(child.ts).toBe(Date.parse(at(2)));
    expect(child.markTs).toBe(Date.parse(at(6)));
    // The share slimming keeps it, so the standalone report can draw the tap at the same moment.
    expect(slimTraceForShare([row])[0].children![0].markTs).toBe(Date.parse(at(6)));
  });

  test('a driver instant outside the dispatch\'s own span is another clock, so no tap time is claimed', () => {
    const [, row] = extractTrace([
      objective,
      tool('signIn', 1, 100),
      tool('tapOn', 2, 1000, { text: 'Next' }),
      tapLog(50, 10, 20),
    ]);
    expect(row.children![0].markTs).toBeUndefined();
  });

  test('a successful switchDevice dispatch names the device it handed over to; a failed one does not', () => {
    const [, row] = extractTrace([
      objective,
      tool('signIn', 1, 100),
      tool('switchDevice', 2, 5, { name: 'buyer' }, { deviceName: 'buyer' }),
      tool('switchDevice', 3, 5, { name: 'seller' }, { successful: false }),
      tool('tapOn', 4, 10, { text: 'Pay' }),
    ]);
    expect(row.children!.map((c) => [c.label, c.switchTo])).toEqual([
      ['switchDevice', 'buyer'],
      ['switchDevice', undefined],
      ['tapOn', undefined],
    ]);
    expect(slimTraceForShare([row])[0].children![0].switchTo).toBe('buyer');
  });
});

describe('a driver action logged before its tool', () => {
  const browser = { class: `${T}.TrailblazeSessionStatusChangeLog`, sessionStatus: { class: 'Started', trailblazeDeviceInfo: { trailblazeDeviceId: { instanceId: 'web', trailblazeDevicePlatform: 'WEB' } } }, timestamp: at(0) };
  const objective = { class: `${T}.ObjectiveStartLog`, promptStep: { step: 'Search' }, timestamp: at(0) };
  const acted = (traceId: string, stamp: number, extra: Record<string, unknown> = {}) => ({
    class: `${T}.MaestroDriverLog`, traceId, action: { class: 'xyz.AgentDriverAction.EnterText', text: 'Mouse' }, durationMs: 0, timestamp: new Date(stamp).toISOString(), ...extra,
  });

  test('in a browser session, folds into that tool\'s row rather than standing as its own row', () => {
    const rows = extractTrace([
      browser,
      objective,
      acted('type', Date.parse(at(1))),
      tool('web_type', 1, 20, { text: 'Mouse' }, { traceId: 'type' }),
      tapLog(2, 10, 20, { traceId: 'click' }),
      tool('web_click', 2, 30, { ref: 'e3' }, { traceId: 'click' }),
    ]);
    expect(rows.map((row) => row.label)).toEqual(['Search', 'web_type', 'web_click']);
    expect(rows[2].mark).toMatchObject({ kind: 'tap' });
  });

  test('in a browser batch, each capture goes with its own dispatch', () => {
    const [, row] = slimTraceForShare(extractTrace([
      browser,
      objective,
      acted('batch', Date.parse(at(1)) - 5, { screenshotFile: 'a.jpg' }),
      tool('web_type', 1, 20, { text: 'Mouse' }),
      acted('batch', Date.parse(at(2)) - 5, { screenshotFile: 'b.jpg' }),
      tool('web_click', 2, 30, { ref: 'e3' }),
    ]));
    expect(row.screenshotFile).toBe('a.jpg');
    expect(row.children!.map((child) => [child.label, child.screenshotFile, child.shotEndTs])).toEqual([['web_click', 'b.jpg', Date.parse(at(2)) - 5]]);
  });

  test('keeps the instant its capture was taken, though that is just before the tool\'s own start', () => {
    const before = Date.parse(at(1)) - 8;
    const [, row] = slimTraceForShare(extractTrace([
      browser,
      objective,
      acted('type', before, { screenshotFile: 'typed.jpg' }),
      tool('web_type', 1, 20, { text: 'Mouse' }, { traceId: 'type' }),
    ]));
    expect(row.screenshotFile).toBe('typed.jpg');
    expect(row.shotTs).toBe(before);
    expect(row.shotEndTs).toBe(before);
  });

  test('a capture saved as a frame, with no screenshot file, keeps its instant too', () => {
    const before = Date.parse(at(1)) - 8;
    const [, row] = slimTraceForShare(extractTrace([
      browser,
      objective,
      acted('type', before, { captureId: 'cap-1' }),
      tool('web_type', 1, 20, { text: 'Mouse' }, { traceId: 'type' }),
    ]));
    expect(row.captureIds).toEqual(['cap-1']);
    expect(row.shotEndTs).toBe(before);
  });

  test('a capture already following its dispatch, inside that dispatch\'s span, stays with it', () => {
    const [, row] = slimTraceForShare(extractTrace([
      browser,
      objective,
      tool('web_scroll', 1, 200, { direction: 'down' }),
      acted('batch', Date.parse(at(1)) + 50, { screenshotFile: 'a.jpg' }),
      tool('web_click', 2, 200, { ref: 'e3' }),
      acted('batch', Date.parse(at(2)) + 50, { screenshotFile: 'b.jpg' }),
    ]));
    expect(row.screenshotFile).toBe('a.jpg');
    expect(row.children!.map((child) => [child.label, child.screenshotFile])).toEqual([['web_click', 'b.jpg']]);
  });

  test('a capture stamped a fraction of a millisecond after the last tool ended goes with the next', () => {
    const [, row] = slimTraceForShare(extractTrace([
      browser,
      objective,
      acted('batch', Date.parse(at(1)) - 5, { screenshotFile: 'a.jpg' }),
      tool('web_scroll', 1, 100, { direction: 'down' }),
      acted('batch', 0, { screenshotFile: 'b.jpg', timestamp: '2024-01-01T00:00:01.100500Z' }),
      tool('web_click', 2, 30, { ref: 'e3' }),
    ]));
    expect(row.screenshotFile).toBe('a.jpg');
    expect(row.children!.map((child) => [child.label, child.screenshotFile])).toEqual([['web_click', 'b.jpg']]);
  });

  test('in a cast that opened on a browser, a native dispatch\'s action stays with its own tool', () => {
    const [, row] = slimTraceForShare(extractTrace([
      browser,
      objective,
      tool('tapOn', 1, 300, { text: 'Next' }),
      tapLog(1, 10, 20, { timestamp: new Date(Date.parse(at(1)) + 100).toISOString(), screenshotFile: 'next.jpg' }),
      tool('tapOn', 2, 300, { text: 'Done' }),
      tapLog(2, 30, 40, { timestamp: new Date(Date.parse(at(2)) + 100).toISOString(), screenshotFile: 'done.jpg' }),
    ]));
    expect(row.screenshotFile).toBe('next.jpg');
    expect(row.children!.map((child) => [child.label, child.screenshotFile, child.mark])).toEqual([['tapOn', 'done.jpg', expect.objectContaining({ kind: 'tap' })]]);
  });

  test('outside a browser session, an action keeps its place: one between two tools is the earlier one\'s', () => {
    const rows = extractTrace([
      objective,
      tapLog(1, 10, 20, { traceId: 'tap' }),
      tool('tapOn', 2, 30, { text: 'Next' }, { traceId: 'tap' }),
    ]);
    expect(rows.map((row) => row.label)).toEqual(['Search', 'TapPoint', 'tapOn']);
  });
});

describe('a visibility assertion\'s mark', () => {
  const objective = { class: `${T}.ObjectiveStartLog`, promptStep: { step: 'See More' }, timestamp: at(0) };
  const node = (left: number, top: number, right: number, bottom: number, children: unknown[] = []) => ({ bounds: { left, top, right, bottom }, children });
  // The screen, a row centered on the same point, and the button inside it the check found.
  const tree = node(0, 0, 1080, 2400, [node(0, 2130, 1080, 2326, [node(813, 2130, 1069, 2326)])]);
  const assertLog = (action: Record<string, unknown>) => ({
    class: `${T}.MaestroDriverLog`, traceId: 'check', deviceWidth: 1080, deviceHeight: 2400, timestamp: at(1), trailblazeNodeTree: tree,
    action: { class: 'xyz.AgentDriverAction.AssertCondition', ...action },
  });
  const markOf = (action: Record<string, unknown>) => {
    const rows = extractTrace([objective, { ...tool('assertVisible', 1, 200, { text: 'More' }), traceId: 'check' }, assertLog(action)]);
    return slimTraceForShare(rows).find((row) => row.mark)?.mark;
  };

  test('outlines the smallest element centered on the point it found', () => {
    expect(markOf({ x: 941, y: 2228, isVisible: true })).toMatchObject({ kind: 'assert', x: 941, y: 2228, box: { left: 813, top: 2130, right: 1069, bottom: 2326 } });
  });

  test('a point nothing is centered on keeps only the point', () => {
    const mark = markOf({ x: 300, y: 300, isVisible: true });
    expect(mark).toMatchObject({ kind: 'assert', x: 300, y: 300 });
    expect(mark?.box).toBeUndefined();
  });

  test('a not-visible check found nothing, so it has no box and says so', () => {
    const mark = markOf({ x: 540, y: 1200, isVisible: false });
    expect(mark?.box).toBeUndefined();
    expect(mark?.visible).toBe(false);
  });
});

describe('an action mark built from malformed geometry', () => {
  const objective = { class: `${T}.ObjectiveStartLog`, promptStep: { step: 'Tap it' }, timestamp: at(0) };
  const markOf = (driverLog: Record<string, unknown>) => {
    const rows = extractTrace([objective, { ...tool('tapOn', 1, 200, { text: 'Go' }), traceId: 'geo' }, { ...driverLog, traceId: 'geo' }]);
    return slimTraceForShare(rows).find((row) => row.mark)?.mark;
  };
  const tapAt = (x: unknown, y: unknown, extra: Record<string, unknown> = {}) => ({ ...tapLog(1, 0, 0, extra), action: { class: 'xyz.AgentDriverAction.TapPoint', x, y } });
  const swipe = (fields: Record<string, unknown>) => ({ ...tapLog(1, 0, 0), action: { class: 'xyz.AgentDriverAction.Swipe', startX: 1, startY: 2, endX: 3, endY: 4, ...fields } });

  test('finite numeric coordinates still draw their mark', () => {
    expect(markOf(tapAt(10, 20))).toMatchObject({ kind: 'tap', x: 10, y: 20, dw: 1080, dh: 2400 });
    expect(markOf(swipe({}))).toMatchObject({ kind: 'swipe', x1: 1, y1: 2, x2: 3, y2: 4 });
  });

  test('a tap whose coordinates are not finite numbers draws nothing', () => {
    for (const bad of [NaN, Infinity, -Infinity, '10', '<b>', {}, true]) {
      expect(markOf(tapAt(bad, 20))).toBeUndefined();
      expect(markOf(tapAt(10, bad))).toBeUndefined();
    }
  });

  test('a swipe with any non-finite endpoint draws nothing', () => {
    for (const field of ['startX', 'startY', 'endX', 'endY']) {
      expect(markOf(swipe({ [field]: NaN }))).toBeUndefined();
      expect(markOf(swipe({ [field]: '7' }))).toBeUndefined();
    }
  });

  test('a device size that is not a finite number draws nothing', () => {
    expect(markOf(tapAt(10, 20, { deviceWidth: Infinity }))).toBeUndefined();
    expect(markOf(tapAt(10, 20, { deviceHeight: '2400' }))).toBeUndefined();
  });
});


describe('device identities declared in the recorded trail', () => {
  const config = (classifier: string, name = 'primary') => `    pair:
      devices:
        ${name}:
          classifier: ${classifier}
`;
  test('reads quoted names and classifiers with comments, but not unrelated classifier fields', () => {
    const yaml = `config:
  classifier: not-a-device
  devices: # recorded cast
${config("'sample-panel' # model", '"primary"')}
trail:
  - step: Example
    classifier: ignored
`;
    expect([...declaredDeviceClassifiers(yaml)]).toEqual([['primary', 'sample-panel']]);
  });
  test('conflicting or incomplete configurations stay unknown rather than choosing a device', () => {
    for (const other of [config('other-panel'), '    second:\n      devices:\n        primary:\n          target: example\n']) {
      expect(declaredDeviceClassifiers(`config:\n  devices:\n${config('sample-panel')}${other}`).get('primary')).toBeUndefined();
    }
  });
  test('scalar text and unsupported declarations cannot impersonate device configuration', () => {
    for (const yaml of [undefined, 'config: {}', `config: |\n  devices:\n${config('sample-panel')}`, `config:\n  devices:\n${config('*alias')}`]) {
      expect(declaredDeviceClassifiers(yaml).get('primary')).toBeUndefined();
    }
  });
});

describe('recorded variable handoffs in shared reports', () => {
  const resolved = 'https://example.test/continue';
  for (const folded of [false, true]) {
    describe(folded ? 'folded child dispatches' : 'ordinary tool rows', () => {
      const trace = (raw?: Record<string, unknown>, sameDevice = false) => {
        const logs = [
          { class: `${T}.ObjectiveStartLog`, promptStep: { step: 'Transfer a value' }, timestamp: at(0) },
          ...(folded ? [tool('runFlow', 0, 0, {}, { deviceName: 'sender' })] : []),
          tool('rememberText', 1, 100, { variable: 'code' }, { deviceName: 'sender', resultSummary: resolved }),
          tool('switchDevice', 2, 0, { name: sameDevice ? 'sender' : 'receiver' }, { deviceName: sameDevice ? 'sender' : 'receiver' }),
          tool('openUrl', 3, 100, { url: resolved, nested: [{ text: '<redacted>' }] }, {
            deviceName: sameDevice ? 'sender' : 'receiver',
            ...(raw ? { rawTrailblazeTool: { raw } } : {}),
          }),
        ];
        return slimTraceForShare(extractTrace(logs.map((log, index) => ({ ...log, traceId: folded ? (index <= 2 ? 'source' : 'destination') : `call-${index}` }))));
      };
      const story = (rows: TraceStep[]) => buildTheaterStory({ trace: rows, meta: {}, clips: [] });
      const consumer = (rows: TraceStep[]) => rows.flatMap((row) => [row, ...(row.children || [])]).find((row) => row.label === 'openUrl')!;

      test('a recorded reference restores the cross-device cue without replacing resolved display', () => {
        const rows = trace({ url: '{{code}}' });
        const s = story(rows);
        expect(s.handoffs).toEqual([{ variable: 'code', from: 'sender', to: 'receiver', producedMs: 1100, consumedMs: 3000, fromChapter: 0, toChapter: 0 }]);
        expect(insetAt(s, 3000, 'receiver')).toMatchObject({ device: 'sender', reason: 'handoff', variable: 'code', from: 'sender' });
        expect(consumer(rows).args).toContain(resolved);
        expect(consumer(rows).args).not.toContain('{{code}}');
        expect(consumer(rows).tool).toContain('https://example.test/');
        expect(consumer(rows).tool).not.toContain('{{code}}');
      });

      test('equal resolved text without a recorded token is not a handoff, including legacy logs', () => {
        for (const raw of [undefined, { url: resolved }]) {
          const rows = trace(raw);
          expect(story(rows).handoffs).toEqual([]);
          expect(consumer(rows).variableRefs).toBeUndefined();
          expect(consumer(rows).args).toContain(resolved);
        }
      });

      test('a recorded reference used on its producing device is not a handoff', () => {
        expect(story(trace({ url: '{{code}}' }, true)).handoffs).toEqual([]);
      });

      test('keeps only reference names and preserves resolved nested redaction', () => {
        const rows = trace({
          url: 'raw-only-prefix raw-only-suffix',
          nested: [{ text: 'raw-only-secret ${memory.code} {{ code }}', password: 'raw-only-password', redacted: '{{<redacted>}}' }],
        });
        expect(consumer(rows).variableRefs).toEqual(['code']);
        expect(story(rows).handoffs).toHaveLength(1);
        expect(consumer(rows).args).toContain('<redacted>');
        expect(consumer(rows).args).toContain(resolved);
        expect(JSON.stringify(rows)).not.toContain('raw-only-');
        expect(JSON.stringify(rows)).not.toContain('rawTrailblazeTool');
      });
    });
  }

  test("children do not inherit their parent's reference, or fold different references together", () => {
    const rows = slimTraceForShare(extractTrace([
      { class: `${T}.ObjectiveStartLog`, promptStep: { step: 'Transfer values' }, timestamp: at(0) },
      tool('rememberText', 1, 100, { variable: 'code' }, { deviceName: 'sender', traceId: 'read' }),
      tool('runFlow', 2, 0, {}, { deviceName: 'sender', rawTrailblazeTool: { raw: { text: '{{code}}' } } }),
      tool('switchDevice', 3, 0, { name: 'receiver' }, { deviceName: 'receiver' }),
      tool('openUrl', 4, 100, { url: resolved }),
      tool('openUrl', 5, 100, { url: resolved }, { rawTrailblazeTool: { raw: { url: '{{code}}' } } }),
    ]));
    const s = buildTheaterStory({ trace: rows, meta: {}, clips: [] });
    expect(s.handoffs.map((handoff) => handoff.consumedMs)).toEqual([5000]);
  });
});
