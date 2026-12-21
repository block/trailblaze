// Neutral recording-free run: its final tool ends at 7.7s, but its owner completes at 20s.
export const EPOCH = 1_800_000_000_000;
export const STATUS = 'xyz.block.trailblaze.logs.model.SessionStatus.';
const LOG = 'xyz.block.trailblaze.logs.client.TrailblazeLog.';
export const record = (kind: string, at: number, extra: Record<string, unknown> = {}) => ({
  class: LOG + kind, session: 'owner', timestamp: new Date(EPOCH + at).toISOString(), ...extra,
});
export const completion = (at = 20_000, session = 'owner') => record('TrailblazeSessionStatusChangeLog', at, {
  session, sessionStatus: { class: STATUS + 'Ended.Succeeded', durationMs: at },
});
export function sessionLogs() {
  return [
    record('TrailblazeSessionStatusChangeLog', 0, { sessionStatus: { class: STATUS + 'Started' } }),
    record('ObjectiveStartLog', 0, { promptStep: { step: 'Make a sample' } }),
    record('TrailblazeToolLog', 7500, { toolName: 'tapOn', successful: true, durationMs: 200,
      trailblazeTool: { toolName: 'tapOn', raw: {} } }),
    record('ObjectiveCompleteLog', 8000, { objectiveResult: { class: 'xyz.block.trailblaze.agent.model.AgentTaskStatus.Success.ObjectiveComplete' } }),
    completion(),
  ];
}
export const attachment = { $attachment: true, path: 'attachments/sample.png', mimeType: 'image/png', sizeBytes: 68, label: 'Sample' };
export const stageLine = (at: number, show: boolean) => JSON.stringify({
  timeMs: EPOCH + at, data: { $stage: { slot: 'Sample', attachment: show ? attachment : null } },
});
export const stageLines = [stageLine(12_000, true), stageLine(16_000, false)];
