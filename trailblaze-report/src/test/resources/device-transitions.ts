// Neutral source observations shared by model, mounted-player and browser proofs.
export const T0 = 1_000_000;
const kind = 'xyz.block.trailblaze.logs.client.TrailblazeLog';
const log = (type: string, t: number, extra: Record<string, unknown> = {}) => ({
  class: `${kind}.${type}`, timestamp: new Date(T0 + t).toISOString(), ...extra,
});
export const tool = (name: string, t: number, raw: Record<string, unknown> = {}, extra: Record<string, unknown> = {}) =>
  log('TrailblazeToolLog', t, { toolName: name, successful: true, durationMs: 50, trailblazeTool: { raw }, ...extra });
const objective = (step: string, t: number, deviceName: string) => log('ObjectiveStartLog', t, { promptStep: { step }, deviceName });
const complete = (t: number) => log('ObjectiveCompleteLog', t);
export const tracks = (end = 3000) => ['primary', 'companion'].map((device) => ({ device, startMs: T0, endMs: T0 + end }));

// The final chapter has a successful switch but no picture, mark or visible action after it.
export function visitLogs(folded = false, failed = false, continued = false) {
  return [
    objective('Prepare the first device', 0, 'primary'),
    tool('tapOnPoint', 100, {}, { deviceName: 'primary' }),
    complete(400),
    objective('Visit the other device', 500, 'primary'),
    ...(folded ? [tool('android_getDeviceInfo', 550, {}, { traceId: 'visit', deviceName: 'primary' })] : []),
    tool('switchDevice', 600, { name: 'companion' }, { successful: !failed, deviceName: 'companion', ...(folded ? { traceId: 'visit' } : {}) }),
    ...(continued ? [
      complete(700), objective('Return to the first device', 800, failed ? 'primary' : 'companion'),
      tool('switchDevice', 900, { name: 'primary' }, { deviceName: 'primary' }),
      tool('tapOnPoint', 1000, {}, { deviceName: 'primary' }), complete(1200),
    ] : []),
  ];
}

export const resolvedTarget = 'https://example.test/continue';
// No capture/mark: the consumer exists only in the executed command, not authored text.
export function navigationLogs(folded = false, producer = true, navigation = true) {
  return [
    objective('Store a link', 0, 'primary'),
    ...(producer ? [tool('readBarcodeFromScreen', 100, { variable: 'link' }, { deviceName: 'primary' })] : []),
    complete(400), objective('Open the link on the other device', 500, 'primary'),
    tool('switchDevice', 600, { name: 'companion' }, { deviceName: 'companion' }),
    ...(folded ? [tool('android_getDeviceInfo', 650, {}, { traceId: 'navigation', deviceName: 'companion' })] : []),
    tool('android_adbShell', 700, { command: navigation ? ['am', 'start', '-d', resolvedTarget] : ['pwd'] }, {
      ...(folded ? { traceId: 'navigation' } : {}),
      rawTrailblazeTool: { raw: { command: navigation ? ['am', 'start', '-d', '{{link}}'] : ['pwd'] } },
    }),
    complete(900),
  ];
}
