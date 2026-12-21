// Small authored trails and their executed logs, shared by model and rendered regressions.
const epoch = 1_000_000;
const stamp = (ms: number) => new Date(epoch + ms).toISOString();
const objective = { class: 'ObjectiveStartLog', promptStep: { step: 'Continue' }, timestamp: stamp(0) };
const call = (toolName: string, ms: number, durationMs: number, raw: Record<string, unknown> = {}, extra: Record<string, unknown> = {}) => ({
  class: 'TrailblazeToolLog', toolName, timestamp: stamp(ms), durationMs, successful: true,
  traceId: `call-${ms}`, trailblazeTool: { raw }, ...extra,
});
const started = (configuration?: string, classifiers = ['ios', 'phone']) => ({
  class: 'TrailblazeSessionStatusChangeLog', timestamp: stamp(0), sessionStatus: {
    class: 'SessionStatus.Started', selectedDeviceConfiguration: configuration, trailblazeDeviceInfo: { classifiers },
  },
});
export const variantYaml = `config:
  devices:
    pair:
      devices:
        primary:
          classifier: ios-phone
        companion:
          classifier: android-phone
    alternate:
      devices:
        primary:
          classifier: web-browser
trail:
  - step: Continue
    recording:
      alternate:
        tools:
          - tapOn:
              text: Other
      pair:
        tools:
          - tapOn:
              text: Continue
      ios:
        tools:
          - tapOn:
              text: Platform
      phone:
        tools:
          - tapOn:
              text: Form
      all:
        tools:
          - tapOn:
              text: Common
`;
export const helperYaml = `trail:
  - step: Continue
    recording:
      tools:
        - preparePanel:
            reason: Open the panel
        - tapOn:
            text: Continue
`;
export const conditionalYaml = `trail:
  - step: Continue
    recording:
      tools:
        - runIf:
            condition:
              selector:
                text: Dismiss
            then:
              - tapOn:
                  text: Dismiss
            else:
              - tapOn:
                  text: Continue
        - tapOn:
            text: Done
`;
export function variantLogs(configuration?: string, classifiers?: string[]) {
  return [started(configuration, classifiers), objective, call('tapOn', 100, 50, {}, { deviceName: 'primary', isTopLevelToolCall: true })];
}
export function helperLogs(folded = false) {
  const calls = [
    call('preparePanel', 100, 500, {}, { isTopLevelToolCall: true }),
    call('tapOn', 200, 50),
    call('tapOn', 700, 50, { text: 'Continue' }, { isTopLevelToolCall: true }),
    call('unmatchedAction', 900, 50),
  ];
  return [objective, ...calls.map((log) => folded ? { ...log, traceId: 'batch' } : log)];
}
export function conditionalLogs(mode: 'noop' | 'else' | 'ambiguous' | 'tool-else', folded = false) {
  const condRaw = mode === 'tool-else'
    ? { condition: { tool: { assertVisibleWithText: { text: 'Dismiss' } } }, then: [{ tapOn: {} }], else: [{ tapOn: {} }] }
    : { condition: { selector: { text: 'Dismiss' } }, then: [{ tapOn: { text: 'Dismiss' } }], else: [{ tapOn: { text: 'Continue' } }] };
  const calls: Array<Record<string, unknown>> = [
    call('runIf', 100, 300, condRaw, { isTopLevelToolCall: true, screenshotFile: 'cond.webp' }),
  ];
  if (mode === 'else') {
    calls.push(
      call('findSelectorMatches', 120, 40, { selectors: [{ text: 'Dismiss' }] }),
      call('tapOn', 200, 50, { text: 'Continue' }),
    );
  } else if (mode === 'ambiguous') {
    calls.push(call('tapOn', 200, 50, {}));
  } else if (mode === 'tool-else') {
    calls.push(
      call('assertVisibleWithText', 120, 40, { text: 'Dismiss' }, { successful: false }),
      call('tapOn', 200, 50, {}),
    );
  }
  calls.push(call('tapOn', 500, 50, { text: 'Done' }, { isTopLevelToolCall: true }));
  return [objective, ...calls.map((log) => folded ? { ...log, traceId: 'batch' } : log)];
}
export function transferLogs(folded = false) {
  const calls = [
    call('rememberText', 100, 50, { variable: 'code' }, { deviceName: 'primary' }),
    call('switchDevice', 200, 0, { name: 'companion' }, { deviceName: 'companion' }),
    call('runIf', 300, 100, { condition: 'false', then: [], else: [{ inputText: { text: '${code}' } }] }, {
      deviceName: 'companion', screenshotFile: 'wrapper.webp',
      rawTrailblazeTool: { raw: { condition: 'false', then: [], else: [{ inputText: { text: '{{ memory.code }}' } }] } },
    }),
    call('inputText', 500, 50, { text: '${code}' }, { deviceName: 'companion' }),
    call('switchDevice', 600, 0, { name: 'observer' }, { deviceName: 'observer' }),
    call('inputText', 700, 50, { text: '{{ memory.code }}' }, { deviceName: 'observer' }),
  ];
  return [objective, ...calls.map((log, index) => folded && (index === 2 || index === 3) ? { ...log, traceId: 'batch' } : log)];
}
export function conditionalTransferLogs(
  mode: 'taken-then' | 'condition-only' | 'ambiguous',
  folded = false,
) {
  const calls: Array<Record<string, unknown>> = [
    call('rememberText', 100, 50, { variable: 'code' }, { deviceName: 'primary' }),
    call('rememberText', 150, 50, { variable: 'unused' }, { deviceName: 'primary' }),
    call('switchDevice', 200, 0, { name: 'companion' }, { deviceName: 'companion' }),
  ];
  if (mode === 'taken-then') {
    calls.push(
      call('runIf', 300, 200, {
        condition: { selector: { text: 'Enter code' } },
        then: [{ inputText: { text: 'resolved-code' } }],
        else: [{ inputText: { text: 'resolved-unused' } }],
      }, {
        deviceName: 'companion',
        screenshotFile: 'wrapper.webp',
        rawTrailblazeTool: {
          raw: {
            condition: { selector: { text: 'Enter code' } },
            then: [{ inputText: { text: '{{ memory.code }}' } }],
            else: [{ inputText: { text: '{{ memory.unused }}' } }],
          },
        },
      }),
      call('findSelectorMatches', 320, 30, { selectors: [{ text: 'Enter code' }] }, { deviceName: 'companion' }),
      call('inputText', 380, 50, { text: 'resolved-code' }, { deviceName: 'companion' }),
    );
  } else if (mode === 'condition-only') {
    calls.push(
      call('runIf', 300, 200, {
        condition: { selector: { text: 'resolved-code' } },
        then: [{ inputText: { text: 'resolved-unused' } }],
      }, {
        deviceName: 'companion',
        rawTrailblazeTool: {
          raw: {
            condition: { selector: { text: '{{ memory.code }}' } },
            then: [{ inputText: { text: '{{ memory.unused }}' } }],
          },
        },
      }),
      call('findSelectorMatches', 320, 30, { selectors: [{ text: 'resolved-code' }] }, { deviceName: 'companion' }),
    );
  } else {
    calls.push(
      call('runIf', 300, 200, {
        condition: { selector: { text: 'same' } },
        then: [{ inputText: { text: 'same-val' } }],
        else: [{ inputText: { text: 'same-val' } }],
      }, {
        deviceName: 'companion',
        rawTrailblazeTool: {
          raw: {
            condition: { selector: { text: '{{ memory.code }}' } },
            then: [{ inputText: { text: '{{ memory.unused }}' } }],
            else: [{ inputText: { text: '{{ memory.other }}' } }],
          },
        },
      }),
      call('inputText', 380, 50, { text: 'same-val' }, { deviceName: 'companion' }),
    );
  }
  return [objective, ...calls.map((log, index) => folded && index >= 3 ? { ...log, traceId: 'batch' } : log)];
}
