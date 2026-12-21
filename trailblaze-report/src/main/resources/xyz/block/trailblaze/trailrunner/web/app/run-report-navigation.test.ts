import { describe, expect, test } from 'bun:test';
import { extractTrace, slimTraceForShare } from './run-report-extract';

const T = 'xyz.block.trailblaze.logs.client.TrailblazeLog';
const target = 'https://example.test/continue';
const basic = ['am', 'start', '-d', target];
const publicOpenUrl = ['am', 'start', '-W', '-a', 'android.intent.action.VIEW', '-c', 'android.intent.category.BROWSABLE', '-d', target];
const tool = (name: string, second: number, raw: Record<string, unknown>, extra: Record<string, unknown> = {}) => ({
  class: `${T}.TrailblazeToolLog`, toolName: name, traceId: 'batch', successful: true,
  durationMs: 100, timestamp: `2024-01-01T00:00:0${second}Z`, trailblazeTool: { raw }, ...extra,
});
const objective = { class: `${T}.ObjectiveStartLog`, promptStep: { step: 'Open a link' }, timestamp: '2024-01-01T00:00:00Z' };

for (const folded of [false, true]) {
  describe(folded ? 'executed navigation in folded children' : 'executed navigation in ordinary rows', () => {
    const extract = (command: unknown, extra: Record<string, unknown> = {}) => slimTraceForShare(extractTrace([
      objective,
      ...(folded ? [tool('runFlow', 1, {})] : []),
      tool('android_adbShell', 2, { command }, extra),
    ]));
    const dispatch = (rows: TraceStep[]): TraceStep | TraceChild => folded ? rows[1].children![0] : rows[1];

    test.each([
      ['minimal am start', basic],
      ['public openUrl', publicOpenUrl],
      ['optional wait', ['am', 'start', '-W', '-d', target]],
      ['optional VIEW action', ['am', 'start', '-a', 'android.intent.action.VIEW', '-d', target]],
      ['optional BROWSABLE category', ['am', 'start', '-c', 'android.intent.category.BROWSABLE', '-d', target]],
    ])('%s survives extraction and share slimming without a capture', (_name, command) => {
      const rows = extract(command);
      const call = dispatch(rows);
      expect(call.opensLink).toBe(true);
      expect(call.screenshotFile ?? null).toBeNull();
      expect(call.mark ?? null).toBeNull();
      if (folded) expect(rows[1].opensLink).toBeUndefined();
    });

    test.each([
      ['ordinary shell command', ['pwd']],
      ['another am operation', ['am', 'broadcast', '-d', target]],
      ['shell string', `am start -d ${target}`],
      ['missing target', ['am', 'start', '-d']],
      ['empty target', ['am', 'start', '-d', '']],
      ['no data option', ['am', 'start', '-W', '-a', 'android.intent.action.VIEW']],
      ['unsupported option', ['am', 'start', '-n', 'example/.Main', '-d', target]],
      ['other action', ['am', 'start', '-a', 'android.intent.action.SEND', '-d', target]],
      ['other category', ['am', 'start', '-c', 'android.intent.category.DEFAULT', '-d', target]],
      ['duplicate data', ['am', 'start', '-d', target, '-d', target]],
      ['duplicate wait', ['am', 'start', '-W', '-W', '-d', target]],
      ['duplicate action', ['am', 'start', '-a', 'android.intent.action.VIEW', '-a', 'android.intent.action.VIEW', '-d', target]],
      ['duplicate category', ['am', 'start', '-c', 'android.intent.category.BROWSABLE', '-c', 'android.intent.category.BROWSABLE', '-d', target]],
    ])('%s stays unclassified', (_name, command) => {
      expect(dispatch(extract(command)).opensLink).toBeUndefined();
    });

    test('only the resolved executed command supplies the navigation fact', () => {
      expect(dispatch(extract(['pwd'], { rawTrailblazeTool: { raw: { command: basic } } })).opensLink).toBeUndefined();
      const call = dispatch(extract(basic, { rawTrailblazeTool: { raw: { command: ['am', 'start', '-d', '{{link}}'] } } }));
      expect(call.opensLink).toBe(true);
      expect(call.variableRefs).toEqual(['link']);
      expect(call.args).toContain(target);
      expect(call).not.toHaveProperty('rawTrailblazeTool');
    });

    test('adds only a boolean fact, not a new target or argument field', () => {
      const call = dispatch(extract(basic));
      const plumbing = dispatch(extract(['pwd']));
      const added = Object.fromEntries(Object.entries(call).filter(([key]) => !Object.hasOwn(plumbing, key)));
      expect(added).toEqual({ opensLink: true });
      expect(call).not.toHaveProperty('target');
      expect(call).not.toHaveProperty('command');
    });

    test('an executed failure retains its outcome alongside the operation fact', () => {
      expect(dispatch(extract(basic, { successful: false }))).toMatchObject({ opensLink: true, ok: false });
    });
  });
}

test('identical executed child commands fold without losing the navigation fact', () => {
  const [, row] = slimTraceForShare(extractTrace([
    objective,
    tool('runFlow', 1, {}),
    tool('android_adbShell', 2, { command: basic }),
    tool('android_adbShell', 3, { command: basic }),
  ]));
  expect(row.children).toHaveLength(1);
  expect(row.children![0]).toMatchObject({ opensLink: true, count: 2, ms: 200 });
});

test('declared-only commands never acquire a navigation fact', () => {
  const [, row] = slimTraceForShare(extractTrace([
    objective,
    tool('android_adbShell', 1, { command: basic }, {
      class: `${T}.DelegatingTrailblazeToolLog`,
      executableTools: [{ toolName: 'android_adbShell', raw: { command: publicOpenUrl } }],
    }),
  ]));
  expect(row.opensLink).toBeUndefined();
  expect(row.children).toHaveLength(1);
  expect(row.children![0].ms).toBeUndefined();
  expect(row.children![0].opensLink).toBeUndefined();
});

test('a different executed tool cannot acquire the Android navigation fact', () => {
  const [, row] = slimTraceForShare(extractTrace([objective, tool('runFlow', 1, { command: basic })]));
  expect(row.opensLink).toBeUndefined();
});
