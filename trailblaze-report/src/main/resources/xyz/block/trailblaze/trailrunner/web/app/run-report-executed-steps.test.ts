import { describe, expect, test } from 'bun:test';
import { extractTrace, extractTraceWithConditionalLimits, slimTraceForShare, templateStringMatches, type ConditionalMatchLimits } from './run-report-extract';
import { buildTheaterStory, buildTheaterStoryWithAuthoredYaml, yamlCue, yamlLineState, yamlReached, yamlSeekTimes } from './run-report-theater-model';
import { authoredYamlWithConditionalLimits } from './run-report-theater-yaml';
import { conditionalLogs, conditionalTransferLogs, conditionalYaml, helperLogs, helperYaml, transferLogs, variantLogs, variantYaml } from '../../../../../../../../test/resources/executed-steps';

const story = (logs: TrailblazeLogRecord[], originalYaml?: string) =>
  buildTheaterStory({ trace: slimTraceForShare(extractTrace(logs)), meta: {}, clips: [], originalYaml });

describe('the executed recording leg', () => {
  test.each([
    ['pair', ['ios', 'phone'], 22],
    [undefined, ['ios', 'phone'], 26],
    [undefined, ['unknown', 'phone'], 30],
    [undefined, ['android', 'tablet'], 34],
    [undefined, ['pair', 'a'], 34],
  ] as const)('configuration %s and classifiers %j map to line %d', (configuration, classifiers, from) => {
    const s = story(variantLogs(configuration, [...classifiers]), variantYaml);
    const chapter = s.chapters[0];
    expect(chapter.actions[0].yaml).toEqual({ from, to: from + 1 });
    const cue = yamlCue(chapter, 100);
    const reached = yamlReached(chapter, cue);
    const states = variantYaml.split('\n').map((_, index) => yamlLineState(index + 1, chapter.yaml, cue?.yaml, reached, s.yaml?.unplayed));
    expect(states.flatMap((state, index) => state === 'now' ? [index + 1] : [])).toEqual([from, from + 1]);
    const seeks = yamlSeekTimes(s);
    for (const other of [18, 22, 26, 30, 34]) {
      expect(seeks.get(other)).toBe(other === from ? 100 : undefined);
      if (other !== from) expect(states[other - 1]).toBe('rest');
    }
  });

  test('quoted configuration and tool keys keep their authored line locations', () => {
    const yaml = variantYaml.replaceAll('pair:', '"pair":').replaceAll('tapOn:', "'tapOn':");
    expect(story(variantLogs('pair'), yaml).chapters[0].actions[0].yaml).toEqual({ from: 22, to: 23 });
    expect(story(variantLogs(undefined, ['pair', 'a']), yaml).chapters[0].actions[0].yaml).toEqual({ from: 34, to: 35 });
  });

  test('unkeyed recordings and runtime metadata remain fallbacks for older payloads', () => {
    const trace = slimTraceForShare(extractTrace(variantLogs().slice(1)));
    const yaml = variantYaml.replace('      ios:', '      ios-phone:');
    const s = buildTheaterStory({ trace, meta: { deviceClassifier: 'ios-phone' }, clips: [], originalYaml: yaml });
    expect(s.chapters[0].actions[0].yaml).toEqual({ from: 26, to: 27 });
    expect(story(helperLogs(), helperYaml).chapters[0].actions[0].yaml).toEqual({ from: 5, to: 6 });
  });

  test('bare web keeps its browser fallback and an unmatched leg has no invented location', () => {
    const yaml = variantYaml.replace('      ios:', '      web-browser:').replace('      all:', '      other:');
    expect(story(variantLogs(undefined, ['web']), yaml).chapters[0].actions[0].yaml).toEqual({ from: 26, to: 27 });
    expect(story(variantLogs(undefined, ['unknown']), yaml).chapters[0].actions[0].yaml).toBeUndefined();
  });

  test('unknown identity leaves keyed recording legs active instead of dimming every leg', () => {
    const yaml = variantYaml.replace('      all:', '      other:');
    const trace = slimTraceForShare(extractTrace(variantLogs().slice(1)));
    const s = buildTheaterStory({ trace, meta: {}, clips: [], originalYaml: yaml });
    expect(s.yaml?.unplayed).toBeUndefined();
    expect(s.chapters[0].actions[0].yaml).toEqual({ from: 18, to: 19 });
    const cue = yamlCue(s.chapters[0], 100);
    expect(yamlLineState(18, s.chapters[0].yaml, cue?.yaml, yamlReached(s.chapters[0], cue), s.yaml?.unplayed)).toBe('now');
    expect(yamlSeekTimes(s).get(18)).toBe(100);
  });
});

describe.each([false, true])('conditional nesting and branch cues, folded=%s', (folded) => {
  test('a top-level call after a no-op runIf maps to its authored sibling, not skipped then', () => {
    const s = story(conditionalLogs('noop', folded), conditionalYaml);
    expect(s.chapters[0].actions.map((action) => [action.tool, action.yaml])).toEqual([
      ['runIf', { from: 5, to: 8 }],
      ['tapOn', { from: 15, to: 16 }],
    ]);
    expect(yamlSeekTimes(s).get(15)).toBe(500);
    expect(yamlSeekTimes(s).get(10)).toBe(0);
  });

  test('an executed else call with distinguishing arguments maps to else, never then', () => {
    const s = story(conditionalLogs('else', folded), conditionalYaml);
    expect(s.chapters[0].actions.map((action) => [action.tool, action.yaml])).toEqual([
      ['runIf', { from: 5, to: 8 }],
      ['tapOn', { from: 13, to: 14 }],
      ['tapOn', { from: 15, to: 16 }],
    ]);
    expect(yamlSeekTimes(s).get(13)).toBe(200);
    expect(yamlSeekTimes(s).get(10)).toBe(0);
  });

  test('an ambiguous conditional branch leaves the descendant cue unset instead of guessing then', () => {
    const s = story(conditionalLogs('ambiguous', folded), conditionalYaml);
    expect(s.chapters[0].actions.map((action) => [action.tool, action.yaml])).toEqual([
      ['runIf', { from: 5, to: 8 }],
      ['tapOn', undefined],
      ['tapOn', { from: 15, to: 16 }],
    ]);
    expect(yamlSeekTimes(s).get(10)).toBe(0);
    expect(yamlSeekTimes(s).get(13)).toBe(0);
  });

  test('a condition tool failure proves the else branch even with identical branch tool names', () => {
    const toolYaml = `trail:
  - step: Continue
    recording:
      tools:
        - runIf:
            condition:
              tool:
                assertVisibleWithText:
                  text: Dismiss
            then:
              - tapOn: {}
            else:
              - tapOn: {}
        - tapOn:
            text: Done
`;
    const s = story(conditionalLogs('tool-else', folded), toolYaml);
    expect(s.chapters[0].actions.map((action) => [action.tool, action.yaml])).toEqual([
      ['runIf', { from: 5, to: 9 }],
      ['assertVisibleWithText', { from: 8, to: 9 }],
      ['tapOn', { from: 13, to: 13 }],
      ['tapOn', { from: 14, to: 15 }],
    ]);
  });

  test('a root runIf resultSummary verdict proves the else branch even when branches have identical calls', () => {
    const identicalYaml = `trail:
  - step: Continue
    recording:
      tools:
        - runIf:
            condition:
              selector:
                text: Dismiss
            then:
              - tapOn: {}
            else:
              - tapOn: {}
        - tapOn:
            text: Done
`;
    const logs = conditionalLogs('ambiguous', folded).map((log) =>
      log.toolName === 'runIf'
        ? { ...log, resultSummary: 'runIf: condition=false ran=else (1 tools)' }
        : log,
    );
    const trace = slimTraceForShare(extractTrace(logs));
    const rootRunIf = trace.find((row) => row.label === 'runIf')!;
    expect(rootRunIf.branch).toBe('else');
    const s = buildTheaterStory({ trace, meta: {}, clips: [], originalYaml: identicalYaml });
    expect(s.chapters[0].actions.map((action) => [action.tool, action.yaml])).toEqual([
      ['runIf', { from: 5, to: 8 }],
      ['tapOn', { from: 12, to: 12 }],
      ['tapOn', { from: 13, to: 14 }],
    ]);
    expect(yamlSeekTimes(s).get(12)).toBe(200);
    expect(yamlSeekTimes(s).get(10)).toBe(0);
  });

  test('a supported nested runIf verdict links the executed tap and ambiguous recordings stay unlinked', () => {
    const nestedYaml = `trail:
  - step: Continue
    recording:
      tools:
        - runIf:
            condition:
              selector:
                text: Outer
            then:
              - runIf:
                  condition:
                    selector:
                      text: Inner
                  then:
                    - tapOn: {}
                  else:
                    - tapOn: {}
            else:
              - tapOn:
                  text: Fallback
        - tapOn:
            text: Done
`;
    const stamp = (ms: number) => new Date(1_000_000 + ms).toISOString();
    const makeLogs = (resultSummary?: string) => [
      { class: 'ObjectiveStartLog', promptStep: { step: 'Continue' }, timestamp: stamp(0) },
      ...[
        {
          class: 'TrailblazeToolLog', toolName: 'runIf', timestamp: stamp(100), durationMs: 300, successful: true,
          isTopLevelToolCall: true, screenshotFile: 'cond.webp',
          ...(resultSummary ? { resultSummary } : {}),
          trailblazeTool: {
            raw: {
              condition: { selector: { text: 'Outer' } },
              then: [{ runIf: { condition: { selector: { text: 'Inner' } }, then: [{ tapOn: {} }], else: [{ tapOn: {} }] } }],
              else: [{ tapOn: { text: 'Fallback' } }],
            },
          },
        },
        { class: 'TrailblazeToolLog', toolName: 'findSelectorMatches', timestamp: stamp(120), durationMs: 20, successful: true, trailblazeTool: { raw: { selectors: [{ text: 'Outer' }] } } },
        { class: 'TrailblazeToolLog', toolName: 'findSelectorMatches', timestamp: stamp(160), durationMs: 20, successful: true, trailblazeTool: { raw: { selectors: [{ text: 'Inner' }] } } },
        { class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(220), durationMs: 50, successful: true, trailblazeTool: { raw: {} } },
        { class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(500), durationMs: 50, successful: true, isTopLevelToolCall: true, trailblazeTool: { raw: { text: 'Done' } } },
      ].map((log, index) => ({ ...log, traceId: folded ? 'batch' : `c-${index}` })),
    ];

    const trace = slimTraceForShare(extractTrace(makeLogs('runIf: condition=true ran=then (1 tools) nested=[runIf: condition=false ran=else (1 tools)]')));
    const rootRunIf = trace.find((row) => row.label === 'runIf')!;
    expect(rootRunIf.branch).toBe('then');
    expect(rootRunIf.nestedBranches).toEqual(['else']);
    expect(JSON.stringify(trace)).not.toContain('nested=[');
    expect(JSON.stringify(trace)).not.toContain('condition=false');

    const s = buildTheaterStory({ trace, meta: {}, clips: [], originalYaml: nestedYaml });
    const chapter = s.chapters[0];
    expect(chapter.actions.map((action) => [action.tool, action.yaml])).toEqual([
      ['runIf', { from: 5, to: 8 }],
      ['tapOn', { from: 17, to: 17 }],
      ['tapOn', { from: 21, to: 22 }],
    ]);
    const cue = yamlCue(chapter, 220);
    expect(cue?.yaml).toEqual({ from: 17, to: 17 });
    const reached = yamlReached(chapter, cue);
    expect(yamlLineState(17, chapter.yaml, cue?.yaml, reached)).toBe('now');
    expect(yamlLineState(15, chapter.yaml, cue?.yaml, reached)).not.toBe('now');
    const seeks = yamlSeekTimes(s);
    expect(seeks.get(17)).toBe(220);
    expect(seeks.get(15)).toBe(0);
    expect(seeks.get(21)).toBe(500);

    const unsupportedSummary = 'ran=then nested=[ran=else nested=[ran=then nested=[ran=else nested=[ran=then nested=[ran=else]]]]]';
    const ambiguousTrace = slimTraceForShare(extractTrace(makeLogs(unsupportedSummary)));
    expect(ambiguousTrace.find((row) => row.label === 'runIf')?.branch).toBe('then');
    expect(ambiguousTrace.find((row) => row.label === 'runIf')?.nestedBranches).toBeUndefined();
    const ambiguousStory = buildTheaterStory({ trace: ambiguousTrace, meta: {}, clips: [], originalYaml: nestedYaml });
    expect(ambiguousStory.chapters[0].actions.map((action) => [action.tool, action.yaml])).toEqual([
      ['runIf', { from: 5, to: 8 }],
      ['tapOn', undefined],
      ['tapOn', { from: 21, to: 22 }],
    ]);
    expect(yamlCue(ambiguousStory.chapters[0], 220)).toBeUndefined();
    const ambiguousSeeks = yamlSeekTimes(ambiguousStory);
    expect(ambiguousSeeks.get(15)).toBe(0);
    expect(ambiguousSeeks.get(17)).toBe(0);
    expect(ambiguousSeeks.get(21)).toBe(500);
  });

  test('sequential flattened nested runIf verdicts disambiguate each inner conditional in order', () => {
    const seqNestedYaml = `trail:
  - step: Continue
    recording:
      tools:
        - runIf:
            condition:
              selector:
                text: Outer
            then:
              - runIf:
                  condition:
                    selector:
                      text: First
                  then:
                    - tapOn: {}
                  else:
                    - tapOn: {}
              - runIf:
                  condition:
                    selector:
                      text: Second
                  then:
                    - tapOn: {}
                  else:
                    - tapOn: {}
        - tapOn:
            text: Done
`;
    const stamp = (ms: number) => new Date(1_000_000 + ms).toISOString();
    const logs = [
      { class: 'ObjectiveStartLog', promptStep: { step: 'Continue' }, timestamp: stamp(0) },
      ...[
        {
          class: 'TrailblazeToolLog', toolName: 'runIf', timestamp: stamp(100), durationMs: 400, successful: true,
          isTopLevelToolCall: true, screenshotFile: 'cond.webp',
          resultSummary: 'runIf: condition=true ran=then (2 tools) nested=[runIf: condition=true ran=then (1 tools); runIf: condition=false ran=else (1 tools)]',
          trailblazeTool: { raw: {} },
        },
        { class: 'TrailblazeToolLog', toolName: 'findSelectorMatches', timestamp: stamp(110), durationMs: 10, successful: true, trailblazeTool: { raw: { selectors: [{ text: 'Outer' }] } } },
        { class: 'TrailblazeToolLog', toolName: 'findSelectorMatches', timestamp: stamp(130), durationMs: 10, successful: true, trailblazeTool: { raw: { selectors: [{ text: 'First' }] } } },
        { class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(160), durationMs: 40, successful: true, trailblazeTool: { raw: {} } },
        { class: 'TrailblazeToolLog', toolName: 'findSelectorMatches', timestamp: stamp(220), durationMs: 10, successful: true, trailblazeTool: { raw: { selectors: [{ text: 'Second' }] } } },
        { class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(260), durationMs: 40, successful: true, trailblazeTool: { raw: {} } },
        { class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(600), durationMs: 50, successful: true, isTopLevelToolCall: true, trailblazeTool: { raw: { text: 'Done' } } },
      ].map((log, index) => ({ ...log, traceId: folded ? 'batch' : `s-${index}` })),
    ];
    const s = story(logs, seqNestedYaml);
    expect(s.chapters[0].actions.map((action) => [action.tool, action.yaml])).toEqual([
      ['runIf', { from: 5, to: 8 }],
      ['tapOn', { from: 15, to: 15 }],
      ['tapOn', { from: 25, to: 25 }],
      ['tapOn', { from: 26, to: 27 }],
    ]);
    const seeks = yamlSeekTimes(s);
    expect(seeks.get(15)).toBe(160);
    expect(seeks.get(17)).toBe(0);
    expect(seeks.get(23)).toBe(0);
    expect(seeks.get(25)).toBe(260);
  });

  test('consecutive identical calls inside a conditional branch keep their YAML cue when folded', () => {
    const repeatedYaml = `trail:
  - step: Continue
    recording:
      tools:
        - runIf:
            condition:
              selector:
                text: Dismiss
            then:
              - tapOn:
                  text: Next
              - tapOn:
                  text: Next
            else:
              - tapOn:
                  text: Skip
        - tapOn:
            text: Done
`;
    const stamp = (ms: number) => new Date(1_000_000 + ms).toISOString();
    const calls = [
      {
        class: 'TrailblazeToolLog', toolName: 'runIf', timestamp: stamp(100), durationMs: 300, successful: true,
        isTopLevelToolCall: true, screenshotFile: 'cond.webp', traceId: folded ? 'batch' : 'c-100',
        trailblazeTool: { raw: { condition: { selector: { text: 'Dismiss' } }, then: [{ tapOn: { text: 'Next' } }, { tapOn: { text: 'Next' } }], else: [{ tapOn: { text: 'Skip' } }] } },
      },
      {
        class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(150), durationMs: 50, successful: true,
        traceId: folded ? 'batch' : 'c-150', trailblazeTool: { raw: { text: 'Next' } },
      },
      {
        class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(250), durationMs: 50, successful: true,
        traceId: folded ? 'batch' : 'c-250', trailblazeTool: { raw: { text: 'Next' } },
      },
      {
        class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(500), durationMs: 50, successful: true,
        isTopLevelToolCall: true, traceId: folded ? 'batch' : 'c-500', trailblazeTool: { raw: { text: 'Done' } },
      },
    ];
    const logs = [{ class: 'ObjectiveStartLog', promptStep: { step: 'Continue' }, timestamp: stamp(0) }, ...calls];
    const s = story(logs, repeatedYaml);
    expect(s.chapters[0].actions.map((action) => [action.tool, action.yaml])).toEqual(
      folded
        ? [
          ['runIf', { from: 5, to: 8 }],
          ['tapOn', { from: 10, to: 13 }],
          ['tapOn', { from: 17, to: 18 }],
        ]
        : [
          ['runIf', { from: 5, to: 8 }],
          ['tapOn', { from: 10, to: 11 }],
          ['tapOn', { from: 12, to: 13 }],
          ['tapOn', { from: 17, to: 18 }],
        ],
    );
    expect(yamlSeekTimes(s).get(10)).toBe(150);
    expect(yamlSeekTimes(s).get(12)).toBe(folded ? 150 : 250);
    expect(yamlSeekTimes(s).get(15)).toBe(0);
  });
});

describe.each([false, true])('expanded helpers, folded=%s', (folded) => {
  test('nested calls use the enclosing instruction without taking the later sibling', () => {
    const s = story(helperLogs(folded), helperYaml);
    const chapter = s.chapters[0];
    expect(chapter.actions.map((action) => action.yaml)).toEqual([
      { from: 5, to: 6 }, { from: 5, to: 6 }, { from: 7, to: 8 }, undefined,
    ]);
    expect(yamlCue(chapter, 200)?.yaml).toEqual({ from: 5, to: 6 });
    expect(yamlCue(chapter, 700)?.yaml).toEqual({ from: 7, to: 8 });
    expect(yamlCue(chapter, 900)).toBeUndefined();
    expect(chapter.actions[3].detail).toBeUndefined();
    expect(yamlSeekTimes(s).get(5)).toBe(100);
    expect(yamlSeekTimes(s).get(7)).toBe(700);
  });

  test('identical arguments do not fold an internal call into its top-level sibling', () => {
    const logs = helperLogs(folded).map((log) => log.toolName === 'tapOn'
      ? { ...log, trailblazeTool: { raw: {} } } : log);
    expect(story(logs, helperYaml).chapters[0].actions.map((action) => action.yaml)).toEqual([
      { from: 5, to: 6 }, { from: 5, to: 6 }, { from: 7, to: 8 }, undefined,
    ]);
  });

  test('hidden helpers still own their expansion, and scalar prose is not an instruction', () => {
    const logs = helperLogs(folded).map((log) => log.toolName === 'preparePanel'
      ? { ...log, toolName: '_preparePanel' } : log);
    const yaml = helperYaml.replace('preparePanel:', '_preparePanel:').replace('reason: Open the panel', 'reason: |\n              - tapOn: prose');
    const chapter = story(logs, yaml).chapters[0];
    expect(chapter.actions.map((action) => action.yaml)).toEqual([
      { from: 5, to: 7 }, { from: 8, to: 9 }, undefined,
    ]);
  });

  test('explicit top-level calls and equal spans are not invented helper children', () => {
    const equalSpanLogs = helperLogs(folded).map((log) => log.toolName === 'tapOn'
      ? { ...log, timestamp: new Date(1_000_100).toISOString(), durationMs: 500 } : log);
    expect(story(equalSpanLogs, helperYaml).chapters[0].actions[1].yaml).toEqual({ from: 7, to: 8 });

    // An explicit top-level call strictly inside an earlier parent's span stays a top-level peer.
    const overlappingTopLevel = helperLogs(folded).map((log) =>
      log.toolName === 'tapOn' && log.timestamp === new Date(1_000_200).toISOString()
        ? { ...log, isTopLevelToolCall: true }
        : log,
    );
    const chapter = story(overlappingTopLevel, helperYaml).chapters[0];
    expect(chapter.actions[0].yaml).toEqual({ from: 5, to: 6 });
    expect(chapter.actions[1].yaml).toEqual({ from: 7, to: 8 });
  });
});

describe.each([false, true])('executed transfers, folded=%s', (folded) => {
  test('a pictured wrapper stays visible but only executed consumers create transfers', () => {
    const s = story(transferLogs(folded));
    expect(s.chapters[0].actions.map((action) => action.tool)).toContain('runIf');
    expect(s.devices.find((device) => device.name === 'companion')?.frames).toContainEqual({ t: 400, file: 'wrapper.webp' });
    expect(s.handoffs).toEqual([
      { variable: 'code', from: 'primary', to: 'companion', producedMs: 150, consumedMs: 500, fromChapter: 0, toChapter: 0 },
      { variable: 'code', from: 'primary', to: 'observer', producedMs: 150, consumedMs: 700, fromChapter: 0, toChapter: 0 },
    ]);
    expect(story(transferLogs(folded).filter((log) => log.toolName !== 'inputText')).handoffs).toEqual([]);
  });

  test('raw reference names survive resolution, without copying values into handoffs', () => {
    const logs = transferLogs(folded).map((log) => log.toolName === 'inputText' ? {
      ...log, rawTrailblazeTool: log.trailblazeTool, trailblazeTool: { raw: { text: 'sample resolved text' } },
    } : log);
    const s = story(logs);
    expect(s.handoffs.map((handoff) => [handoff.variable, handoff.consumedMs])).toEqual([['code', 500], ['code', 700]]);
    expect(JSON.stringify(s.handoffs)).not.toContain('sample resolved text');
    const trace = slimTraceForShare(extractTrace(logs));
    const wrapper = trace.flatMap((row) => [row, ...(row.children || [])]).find((row) => row.label === 'runIf')!;
    expect(wrapper.variableRefs).toBeUndefined();
  });

  test('proven executed conditional branches keep variable provenance after interpolation without leaking untaken branches', () => {
    const s = story(conditionalTransferLogs('taken-then', folded));
    expect(s.handoffs).toEqual([
      { variable: 'code', from: 'primary', to: 'companion', producedMs: 150, consumedMs: 380, fromChapter: 0, toChapter: 0 },
    ]);
    expect(JSON.stringify(s.handoffs)).not.toContain('resolved-code');
  });

  test('evaluated conditional conditions preserve variable handoffs even when the wrapper and branch stay hidden', () => {
    const s = story(conditionalTransferLogs('condition-only', folded));
    expect(s.handoffs).toEqual([
      { variable: 'code', from: 'primary', to: 'companion', producedMs: 150, consumedMs: 320, fromChapter: 0, toChapter: 0 },
    ]);
    expect(JSON.stringify(s.handoffs)).not.toContain('resolved-code');
  });

  test('ambiguous conditional branches intersect provenance so untaken branch variables never leak', () => {
    const s = story(conditionalTransferLogs('ambiguous', folded));
    expect(s.handoffs).toEqual([
      { variable: 'code', from: 'primary', to: 'companion', producedMs: 150, consumedMs: 300, fromChapter: 0, toChapter: 0 },
    ]);
  });

  test('an explicit top-level call strictly inside a conditional span does not inherit branch provenance', () => {
    const logs = conditionalTransferLogs('taken-then', folded).map((log) =>
      log.toolName === 'inputText' ? { ...log, isTopLevelToolCall: true } : log,
    );
    expect(story(logs).handoffs).toEqual([]);
  });

  test('a flattened nested runIf verdict preserves executed branch variable provenance without leaking the skipped branch', () => {
    const stamp = (ms: number) => new Date(1_000_000 + ms).toISOString();
    const makeLogs = (resultSummary?: string) => [
      { class: 'ObjectiveStartLog', promptStep: { step: 'Continue' }, timestamp: stamp(0) },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(100), durationMs: 50, successful: true, deviceName: 'primary', traceId: 't-1', trailblazeTool: { raw: { variable: 'code' } } },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(150), durationMs: 50, successful: true, deviceName: 'primary', traceId: 't-2', trailblazeTool: { raw: { variable: 'unused' } } },
      { class: 'TrailblazeToolLog', toolName: 'switchDevice', timestamp: stamp(200), durationMs: 0, successful: true, deviceName: 'companion', traceId: 't-3', trailblazeTool: { raw: { name: 'companion' } } },
      ...[
        {
          class: 'TrailblazeToolLog', toolName: 'runIf', timestamp: stamp(300), durationMs: 200, successful: true,
          deviceName: 'companion', screenshotFile: 'wrapper.webp',
          ...(resultSummary ? { resultSummary } : {}),
          trailblazeTool: {
            raw: {
              condition: { selector: { text: 'Outer' } },
              then: [{ runIf: { condition: { selector: { text: 'Inner' } }, then: [{ inputText: { text: 'same-val' } }], else: [{ inputText: { text: 'same-val' } }] } }],
            },
          },
          rawTrailblazeTool: {
            raw: {
              condition: { selector: { text: 'Outer' } },
              then: [{ runIf: { condition: { selector: { text: 'Inner' } }, then: [{ inputText: { text: '{{ memory.unused }}' } }], else: [{ inputText: { text: '{{ memory.code }}' } }] } }],
            },
          },
        },
        { class: 'TrailblazeToolLog', toolName: 'findSelectorMatches', timestamp: stamp(320), durationMs: 20, successful: true, deviceName: 'companion', trailblazeTool: { raw: { selectors: [{ text: 'Outer' }] } } },
        { class: 'TrailblazeToolLog', toolName: 'findSelectorMatches', timestamp: stamp(350), durationMs: 20, successful: true, deviceName: 'companion', trailblazeTool: { raw: { selectors: [{ text: 'Inner' }] } } },
        { class: 'TrailblazeToolLog', toolName: 'inputText', timestamp: stamp(380), durationMs: 50, successful: true, deviceName: 'companion', trailblazeTool: { raw: { text: 'same-val' } } },
      ].map((log, index) => ({ ...log, traceId: folded ? 'batch' : `n-${index}` })),
    ];
    expect(story(makeLogs('runIf: condition=true ran=then (1 tools) nested=[runIf: condition=false ran=else (1 tools)]')).handoffs).toEqual([
      { variable: 'code', from: 'primary', to: 'companion', producedMs: 150, consumedMs: 380, fromChapter: 0, toChapter: 0 },
    ]);
    expect(story(makeLogs('runIf: condition=true ran=then (1 tools)')).handoffs).toEqual([]);
  });
});

describe('bounded sequential conditional branch matching', () => {
  test('a long sequential conditional branch preserves provenance, skipped branches, recorded counts, and YAML spans', () => {
    const stepCount = 2000;
    const stamp = (ms: number) => new Date(1_000_000 + ms).toISOString();
    const rawThen = Array.from({ length: stepCount }, (_, i) => ({
      inputText: { text: i === stepCount - 1 ? '{{ memory.tail }}' : i % 2 === 0 ? '{{ memory.code }}' : 'next' },
    }));
    const resolvedThen = Array.from({ length: stepCount }, (_, i) => ({
      inputText: { text: i === stepCount - 1 ? 'resolved-tail' : i % 2 === 0 ? 'resolved-code' : 'next' },
    }));
    const yamlLines = [
      'trail:',
      '  - step: Continue',
      '    recording:',
      '      tools:',
      '        - runIf:',
      '            condition:',
      '              selector:',
      '                text: Ready',
      '            then:',
      ...rawThen.flatMap((entry) => [
        '              - inputText:',
        `                  text: "${entry.inputText.text}"`,
      ]),
      '            else:',
      '              - inputText:',
      '                  text: "{{ memory.unused }}"',
      '        - tapOn:',
      '            text: Done',
    ];
    const originalYaml = `${yamlLines.join('\n')}\n`;
    const elseLine = 10 + stepCount * 2 + 1;
    const doneLine = elseLine + 2;

    const buildLogs = (folded: boolean) => [
      { class: 'ObjectiveStartLog', promptStep: { step: 'Continue' }, timestamp: stamp(0) },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(10), durationMs: 10, successful: true, deviceName: 'primary', traceId: 'r-1', trailblazeTool: { raw: { variable: 'code' } } },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(20), durationMs: 10, successful: true, deviceName: 'primary', traceId: 'r-2', trailblazeTool: { raw: { variable: 'tail' } } },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(30), durationMs: 10, successful: true, deviceName: 'primary', traceId: 'r-3', trailblazeTool: { raw: { variable: 'unused' } } },
      { class: 'TrailblazeToolLog', toolName: 'switchDevice', timestamp: stamp(40), durationMs: 0, successful: true, deviceName: 'companion', traceId: 'r-4', trailblazeTool: { raw: { name: 'companion' } } },
      {
        class: 'TrailblazeToolLog', toolName: 'runIf', timestamp: stamp(100), durationMs: stepCount * 20 + 200, successful: true,
        isTopLevelToolCall: true, deviceName: 'companion', traceId: folded ? 'batch' : 'c-root',
        resultSummary: `runIf: condition=true ran=then (${stepCount} tools)`,
        trailblazeTool: {
          raw: {
            condition: { selector: { text: 'Ready' } },
            then: resolvedThen,
            else: [{ inputText: { text: 'resolved-unused' } }],
          },
        },
        rawTrailblazeTool: {
          raw: {
            condition: { selector: { text: 'Ready' } },
            then: rawThen,
            else: [{ inputText: { text: '{{ memory.unused }}' } }],
          },
        },
      },
      {
        class: 'TrailblazeToolLog', toolName: 'findSelectorMatches', timestamp: stamp(110), durationMs: 10, successful: true,
        deviceName: 'companion', traceId: folded ? 'batch' : 'c-cond',
        trailblazeTool: { raw: { selectors: [{ text: 'Ready' }] } },
      },
      ...resolvedThen.map((entry, i) => ({
        class: 'TrailblazeToolLog', toolName: 'inputText', timestamp: stamp(150 + i * 20), durationMs: 10, successful: true,
        deviceName: 'companion', traceId: folded ? 'batch' : `c-${i}`,
        trailblazeTool: { raw: entry.inputText },
      })),
      {
        class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(150 + stepCount * 20 + 300), durationMs: 20, successful: true,
        isTopLevelToolCall: true, deviceName: 'companion', traceId: 'c-done',
        trailblazeTool: { raw: { text: 'Done' } },
      },
    ];

    const unfoldedLogs = buildLogs(false);
    const unfoldedTrace = slimTraceForShare(extractTrace(unfoldedLogs));
    const unfoldedInputRows = unfoldedTrace.flatMap((row) => [row, ...(row.children || [])]).filter((row) => row.label === 'inputText');
    expect(unfoldedInputRows.length).toBe(stepCount);
    expect(unfoldedInputRows.filter((row) => row.variableRefs?.includes('code')).length).toBe(stepCount / 2);
    expect(unfoldedInputRows.at(-1)?.variableRefs).toEqual(['tail']);
    expect(unfoldedInputRows.some((row) => row.variableRefs?.includes('unused'))).toBe(false);

    const unfolded = buildTheaterStory({ trace: unfoldedTrace, meta: {}, clips: [], originalYaml });
    expect(unfolded.handoffs.map((h) => h.variable)).toEqual(['code', 'tail']);
    const unfoldedInputs = unfolded.chapters[0].actions.filter((a) => a.tool === 'inputText');
    expect(unfoldedInputs.length).toBe(stepCount);
    expect(unfoldedInputs[0].yaml).toEqual({ from: 10, to: 11 });
    expect(unfoldedInputs[stepCount - 1].yaml).toEqual({ from: 10 + (stepCount - 1) * 2, to: 10 + (stepCount - 1) * 2 + 1 });
    expect(unfolded.chapters[0].actions.at(-1)?.yaml).toEqual({ from: doneLine, to: doneLine + 1 });
    expect(yamlSeekTimes(unfolded).get(elseLine)).toBe(0);

    // Consecutive identical items folded into a single call with count > 1 keep their combined YAML span.
    const repeatedCount = 1200;
    const repeatedThen = Array.from({ length: repeatedCount }, () => ({ tapOn: { text: 'Next' } }));
    const repeatedYaml = [
      'trail:',
      '  - step: Continue',
      '    recording:',
      '      tools:',
      '        - runIf:',
      '            condition:',
      '              selector:',
      '                text: Ready',
      '            then:',
      ...repeatedThen.flatMap(() => [
        '              - tapOn:',
        '                  text: Next',
      ]),
      '            else:',
      '              - tapOn:',
      '                  text: Skip',
      '        - tapOn:',
      '            text: Done',
      '',
    ].join('\n');
    const repeatedLogs = [
      { class: 'ObjectiveStartLog', promptStep: { step: 'Continue' }, timestamp: stamp(0) },
      {
        class: 'TrailblazeToolLog', toolName: 'runIf', timestamp: stamp(100), durationMs: repeatedCount * 10 + 100, successful: true,
        isTopLevelToolCall: true, screenshotFile: 'cond.webp', traceId: 'batch',
        resultSummary: `runIf: condition=true ran=then (${repeatedCount} tools)`,
        trailblazeTool: { raw: { condition: { selector: { text: 'Ready' } }, then: repeatedThen, else: [{ tapOn: { text: 'Skip' } }] } },
      },
      ...repeatedThen.map((_, i) => ({
        class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(120 + i * 10), durationMs: 5, successful: true,
        traceId: 'batch', trailblazeTool: { raw: { text: 'Next' } },
      })),
      {
        class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(120 + repeatedCount * 10 + 200), durationMs: 20, successful: true,
        isTopLevelToolCall: true, traceId: 'c-end', trailblazeTool: { raw: { text: 'Done' } },
      },
    ];
    const foldedStory = story(repeatedLogs, repeatedYaml);
    expect(foldedStory.chapters[0].actions.map((action) => [action.tool, action.yaml])).toEqual([
      ['runIf', { from: 5, to: 8 }],
      ['tapOn', { from: 10, to: 10 + repeatedCount * 2 - 1 }],
      ['tapOn', { from: 10 + repeatedCount * 2 + 3, to: 10 + repeatedCount * 2 + 4 }],
    ]);
  });

  test('backtracking across nested conditionals rolls back dead branches and intersects ambiguous paths', () => {
    const stamp = (ms: number) => new Date(1_000_000 + ms).toISOString();
    const backtrackYaml = `trail:
  - step: Continue
    recording:
      tools:
        - runIf:
            condition:
              selector:
                text: Outer
            then:
              - runIf:
                  condition:
                    selector:
                      text: Inner
                  then:
                    - inputText:
                        text: "{{ memory.wrong }}"
                  else:
                    - inputText:
                        text: "{{ memory.shared }}"
                    - tapOn:
                        text: Extra
              - inputText:
                  text: "{{ memory.tail }}"
`;
    const backtrackLogs = [
      { class: 'ObjectiveStartLog', promptStep: { step: 'Continue' }, timestamp: stamp(0) },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(10), durationMs: 10, successful: true, deviceName: 'primary', traceId: 'v-1', trailblazeTool: { raw: { variable: 'wrong' } } },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(20), durationMs: 10, successful: true, deviceName: 'primary', traceId: 'v-2', trailblazeTool: { raw: { variable: 'shared' } } },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(30), durationMs: 10, successful: true, deviceName: 'primary', traceId: 'v-3', trailblazeTool: { raw: { variable: 'tail' } } },
      { class: 'TrailblazeToolLog', toolName: 'switchDevice', timestamp: stamp(40), durationMs: 0, successful: true, deviceName: 'companion', traceId: 'v-4', trailblazeTool: { raw: { name: 'companion' } } },
      {
        class: 'TrailblazeToolLog', toolName: 'runIf', timestamp: stamp(100), durationMs: 400, successful: true,
        isTopLevelToolCall: true, screenshotFile: 'cond.webp', deviceName: 'companion', traceId: 'b-0',
        trailblazeTool: {
          raw: {
            condition: { selector: { text: 'Outer' } },
            then: [
              {
                runIf: {
                  condition: { selector: { text: 'Inner' } },
                  then: [{ inputText: { text: 'same' } }],
                  else: [{ inputText: { text: 'same' } }, { tapOn: { text: 'Extra' } }],
                },
              },
              { inputText: { text: 'done' } },
            ],
          },
        },
        rawTrailblazeTool: {
          raw: {
            condition: { selector: { text: 'Outer' } },
            then: [
              {
                runIf: {
                  condition: { selector: { text: 'Inner' } },
                  then: [{ inputText: { text: '{{ memory.wrong }}' } }],
                  else: [{ inputText: { text: '{{ memory.shared }}' } }, { tapOn: { text: 'Extra' } }],
                },
              },
              { inputText: { text: '{{ memory.tail }}' } },
            ],
          },
        },
      },
      { class: 'TrailblazeToolLog', toolName: 'findSelectorMatches', timestamp: stamp(120), durationMs: 10, successful: true, deviceName: 'companion', traceId: 'b-1', trailblazeTool: { raw: { selectors: [{ text: 'Outer' }] } } },
      { class: 'TrailblazeToolLog', toolName: 'findSelectorMatches', timestamp: stamp(150), durationMs: 10, successful: true, deviceName: 'companion', traceId: 'b-2', trailblazeTool: { raw: { selectors: [{ text: 'Inner' }] } } },
      { class: 'TrailblazeToolLog', toolName: 'inputText', timestamp: stamp(200), durationMs: 20, successful: true, deviceName: 'companion', traceId: 'b-3', trailblazeTool: { raw: { text: 'same' } } },
      { class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(250), durationMs: 20, successful: true, deviceName: 'companion', traceId: 'b-4', trailblazeTool: { raw: { text: 'Extra' } } },
      { class: 'TrailblazeToolLog', toolName: 'inputText', timestamp: stamp(300), durationMs: 20, successful: true, deviceName: 'companion', traceId: 'b-5', trailblazeTool: { raw: { text: 'done' } } },
    ];
    const backtracked = story(backtrackLogs, backtrackYaml);
    expect(backtracked.handoffs.map((h) => h.variable)).toEqual(['shared', 'tail']);
    expect(
      backtracked.chapters[0].actions
        .filter((a) => a.tool !== 'rememberText')
        .map((a) => [a.tool, a.yaml]),
    ).toEqual([
      ['runIf', { from: 5, to: 8 }],
      ['inputText', { from: 18, to: 19 }],
      ['tapOn', { from: 20, to: 21 }],
      ['inputText', { from: 22, to: 23 }],
    ]);

    // When both inner branches reach the end, intersection keeps shared and tail provenance and drops branch-only refs.
    const ambiguousLogs = [
      { class: 'ObjectiveStartLog', promptStep: { step: 'Continue' }, timestamp: stamp(0) },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(10), durationMs: 10, successful: true, deviceName: 'primary', traceId: 'a-1', trailblazeTool: { raw: { variable: 'onlyThen' } } },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(20), durationMs: 10, successful: true, deviceName: 'primary', traceId: 'a-2', trailblazeTool: { raw: { variable: 'onlyElse' } } },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(30), durationMs: 10, successful: true, deviceName: 'primary', traceId: 'a-3', trailblazeTool: { raw: { variable: 'shared' } } },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(40), durationMs: 10, successful: true, deviceName: 'primary', traceId: 'a-4', trailblazeTool: { raw: { variable: 'tail' } } },
      { class: 'TrailblazeToolLog', toolName: 'switchDevice', timestamp: stamp(50), durationMs: 0, successful: true, deviceName: 'companion', traceId: 'a-5', trailblazeTool: { raw: { name: 'companion' } } },
      {
        class: 'TrailblazeToolLog', toolName: 'runIf', timestamp: stamp(100), durationMs: 300, successful: true,
        isTopLevelToolCall: true, deviceName: 'companion', traceId: 'a-6',
        trailblazeTool: {
          raw: {
            condition: { selector: { text: 'Outer' } },
            then: [
              {
                runIf: {
                  condition: { selector: { text: 'Inner' } },
                  then: [{ inputText: { text: 'same val' } }],
                  else: [{ inputText: { text: 'same val' } }],
                },
              },
              { inputText: { text: 'done' } },
            ],
          },
        },
        rawTrailblazeTool: {
          raw: {
            condition: { selector: { text: 'Outer' } },
            then: [
              {
                runIf: {
                  condition: { selector: { text: 'Inner' } },
                  then: [{ inputText: { text: '{{ memory.shared }} {{ memory.onlyThen }}' } }],
                  else: [{ inputText: { text: '{{ memory.shared }} {{ memory.onlyElse }}' } }],
                },
              },
              { inputText: { text: '{{ memory.tail }}' } },
            ],
          },
        },
      },
      { class: 'TrailblazeToolLog', toolName: 'findSelectorMatches', timestamp: stamp(120), durationMs: 10, successful: true, deviceName: 'companion', traceId: 'a-7', trailblazeTool: { raw: { selectors: [{ text: 'Outer' }] } } },
      { class: 'TrailblazeToolLog', toolName: 'findSelectorMatches', timestamp: stamp(150), durationMs: 10, successful: true, deviceName: 'companion', traceId: 'a-8', trailblazeTool: { raw: { selectors: [{ text: 'Inner' }] } } },
      { class: 'TrailblazeToolLog', toolName: 'inputText', timestamp: stamp(200), durationMs: 20, successful: true, deviceName: 'companion', traceId: 'a-9', trailblazeTool: { raw: { text: 'same val' } } },
      { class: 'TrailblazeToolLog', toolName: 'inputText', timestamp: stamp(250), durationMs: 20, successful: true, deviceName: 'companion', traceId: 'a-10', trailblazeTool: { raw: { text: 'done' } } },
    ];
    const ambiguousYaml = `trail:
  - step: Continue
    recording:
      tools:
        - runIf:
            condition:
              selector:
                text: Outer
            then:
              - runIf:
                  condition:
                    selector:
                      text: Inner
                  then:
                    - inputText:
                        text: "{{ memory.shared }} {{ memory.onlyThen }}"
                  else:
                    - inputText:
                        text: "{{ memory.shared }} {{ memory.onlyElse }}"
              - inputText:
                  text: "{{ memory.tail }}"
`;
    const ambiguous = story(ambiguousLogs, ambiguousYaml);
    expect(ambiguous.handoffs.map((h) => h.variable)).toEqual(['shared', 'tail']);
    expect(
      ambiguous.chapters[0].actions
        .filter((a) => a.tool === 'inputText')
        .map((a) => a.yaml),
    ).toEqual([undefined, undefined]);
  });

  test('failed conditionals match only the executed prefix and logged nested conditionals preserve spans', () => {
    const stamp = (ms: number) => new Date(1_000_000 + ms).toISOString();
    const prefixYaml = `trail:
  - step: Continue
    recording:
      tools:
        - runIf:
            condition:
              selector:
                text: Ready
            then:
              - inputText:
                  text: "{{ memory.code }}"
              - tapOn:
                  text: FailHere
              - inputText:
                  text: "{{ memory.later }}"
`;
    const prefixLogs = [
      { class: 'ObjectiveStartLog', promptStep: { step: 'Continue' }, timestamp: stamp(0) },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(10), durationMs: 10, successful: true, deviceName: 'primary', traceId: 'p-1', trailblazeTool: { raw: { variable: 'code' } } },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(20), durationMs: 10, successful: true, deviceName: 'primary', traceId: 'p-2', trailblazeTool: { raw: { variable: 'later' } } },
      { class: 'TrailblazeToolLog', toolName: 'switchDevice', timestamp: stamp(30), durationMs: 0, successful: true, deviceName: 'companion', traceId: 'p-3', trailblazeTool: { raw: { name: 'companion' } } },
      {
        class: 'TrailblazeToolLog', toolName: 'runIf', timestamp: stamp(100), durationMs: 200, successful: false,
        isTopLevelToolCall: true, screenshotFile: 'cond.webp', deviceName: 'companion', traceId: 'p-4',
        resultSummary: 'runIf: condition=true ran=then (3 tools)',
        trailblazeTool: {
          raw: {
            condition: { selector: { text: 'Ready' } },
            then: [{ inputText: { text: 'resolved-code' } }, { tapOn: { text: 'FailHere' } }, { inputText: { text: 'resolved-later' } }],
          },
        },
        rawTrailblazeTool: {
          raw: {
            condition: { selector: { text: 'Ready' } },
            then: [{ inputText: { text: '{{ memory.code }}' } }, { tapOn: { text: 'FailHere' } }, { inputText: { text: '{{ memory.later }}' } }],
          },
        },
      },
      { class: 'TrailblazeToolLog', toolName: 'findSelectorMatches', timestamp: stamp(110), durationMs: 10, successful: true, deviceName: 'companion', traceId: 'p-5', trailblazeTool: { raw: { selectors: [{ text: 'Ready' }] } } },
      { class: 'TrailblazeToolLog', toolName: 'inputText', timestamp: stamp(140), durationMs: 20, successful: true, deviceName: 'companion', traceId: 'p-6', trailblazeTool: { raw: { text: 'resolved-code' } } },
      { class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(180), durationMs: 20, successful: false, deviceName: 'companion', traceId: 'p-7', trailblazeTool: { raw: { text: 'FailHere' } } },
    ];
    const prefixStory = story(prefixLogs, prefixYaml);
    expect(prefixStory.handoffs.map((h) => h.variable)).toEqual(['code']);
    expect(
      prefixStory.chapters[0].actions
        .filter((a) => a.tool !== 'rememberText')
        .map((a) => [a.tool, a.yaml]),
    ).toEqual([
      ['runIf', { from: 5, to: 8 }],
      ['inputText', { from: 10, to: 11 }],
      ['tapOn', { from: 12, to: 13 }],
    ]);
    expect(yamlSeekTimes(prefixStory).get(14)).toBe(0);

    // Logged nested conditional child inside an outer conditional branch preserves both header and inner spans.
    const loggedNestedYaml = `trail:
  - step: Continue
    recording:
      tools:
        - runIf:
            condition:
              selector:
                text: Outer
            then:
              - tapOn:
                  text: Before
              - runIf:
                  condition:
                    selector:
                      text: Inner
                  then:
                    - tapOn:
                        text: Inside
              - tapOn:
                  text: After
`;
    const loggedNestedLogs = [
      { class: 'ObjectiveStartLog', promptStep: { step: 'Continue' }, timestamp: stamp(0) },
      {
        class: 'TrailblazeToolLog', toolName: 'runIf', timestamp: stamp(100), durationMs: 400, successful: true,
        isTopLevelToolCall: true, screenshotFile: 'outer.webp', traceId: 'ln-0',
        resultSummary: 'runIf: condition=true ran=then (3 tools)',
        trailblazeTool: { raw: {} },
      },
      { class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(120), durationMs: 20, successful: true, traceId: 'ln-1', trailblazeTool: { raw: { text: 'Before' } } },
      {
        class: 'TrailblazeToolLog', toolName: 'runIf', timestamp: stamp(160), durationMs: 120, successful: true,
        screenshotFile: 'inner.webp', traceId: 'ln-2',
        resultSummary: 'runIf: condition=true ran=then (1 tools)',
        trailblazeTool: { raw: {} },
      },
      { class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(200), durationMs: 20, successful: true, traceId: 'ln-3', trailblazeTool: { raw: { text: 'Inside' } } },
      { class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(320), durationMs: 20, successful: true, traceId: 'ln-4', trailblazeTool: { raw: { text: 'After' } } },
    ];
    const loggedNested = story(loggedNestedLogs, loggedNestedYaml);
    expect(loggedNested.chapters[0].actions.map((a) => [a.tool, a.yaml])).toEqual([
      ['runIf', { from: 5, to: 8 }],
      ['tapOn', { from: 10, to: 11 }],
      ['runIf', { from: 12, to: 15 }],
      ['tapOn', { from: 17, to: 18 }],
      ['tapOn', { from: 19, to: 20 }],
    ]);
  });

  test('sequential ambiguous sibling conditionals coalesce equivalent states in both extract and YAML matchers', () => {
    const stamp = (ms: number) => new Date(1_000_000 + ms).toISOString();
    const siblingCount = 24;
    const rawSiblings = Array.from({ length: siblingCount }, (_, i) => ({
      runIf: {
        condition: { selector: { text: `Opt${i}` } },
        then: i === 0 ? [{ inputText: { text: '{{ memory.shared }} {{ memory.onlyThen }}' } }] : [],
        else: i === 0 ? [{ inputText: { text: '{{ memory.shared }} {{ memory.onlyElse }}' } }] : [],
      },
    }));
    const resolvedSiblings = Array.from({ length: siblingCount }, (_, i) => ({
      runIf: {
        condition: { selector: { text: `Opt${i}` } },
        then: i === 0 ? [{ inputText: { text: 'v-shared v-same' } }] : [],
        else: i === 0 ? [{ inputText: { text: 'v-shared v-same' } }] : [],
      },
    }));
    const yamlSiblings = Array.from({ length: siblingCount }, (_, i) => [
      `              - runIf:`,
      `                  condition:`,
      `                    selector:`,
      `                      text: Opt${i}`,
      ...(i === 0
        ? [
            `                  then:`,
            `                    - inputText:`,
            `                        text: "{{ memory.shared }} {{ memory.onlyThen }}"`,
            `                  else:`,
            `                    - inputText:`,
            `                        text: "{{ memory.shared }} {{ memory.onlyElse }}"`,
          ]
        : [
            `                  then: []`,
            `                  else: []`,
          ]),
    ].join('\n')).join('\n');

    const yaml = `trail:
  - step: Ambiguous siblings
    recording:
      tools:
        - runIf:
            condition:
              selector:
                text: Outer
            then:
              - inputText:
                  text: "{{ memory.before }}"
${yamlSiblings}
              - inputText:
                  text: "{{ memory.after }}"
        - tapOn:
            text: Submit
`;
    const logs = [
      { class: 'ObjectiveStartLog', promptStep: { step: 'Ambiguous siblings' }, timestamp: stamp(0) },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(10), durationMs: 10, successful: true, deviceName: 'primary', traceId: 's-1', trailblazeTool: { raw: { variable: 'before' } } },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(20), durationMs: 10, successful: true, deviceName: 'primary', traceId: 's-2', trailblazeTool: { raw: { variable: 'shared' } } },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(30), durationMs: 10, successful: true, deviceName: 'primary', traceId: 's-3', trailblazeTool: { raw: { variable: 'onlyThen' } } },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(40), durationMs: 10, successful: true, deviceName: 'primary', traceId: 's-4', trailblazeTool: { raw: { variable: 'onlyElse' } } },
      { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(50), durationMs: 10, successful: true, deviceName: 'primary', traceId: 's-5', trailblazeTool: { raw: { variable: 'after' } } },
      { class: 'TrailblazeToolLog', toolName: 'switchDevice', timestamp: stamp(60), durationMs: 0, successful: true, deviceName: 'companion', traceId: 's-6', trailblazeTool: { raw: { name: 'companion' } } },
      {
        class: 'TrailblazeToolLog', toolName: 'runIf', timestamp: stamp(100), durationMs: 400, successful: true,
        isTopLevelToolCall: true, screenshotFile: 'outer.webp', deviceName: 'companion', traceId: 's-7',
        resultSummary: 'runIf: condition=true ran=then (26 tools)',
        trailblazeTool: {
          raw: {
            condition: { selector: { text: 'Outer' } },
            then: [{ inputText: { text: 'v-before' } }, ...resolvedSiblings, { inputText: { text: 'v-after' } }],
          },
        },
        rawTrailblazeTool: {
          raw: {
            condition: { selector: { text: 'Outer' } },
            then: [{ inputText: { text: '{{ memory.before }}' } }, ...rawSiblings, { inputText: { text: '{{ memory.after }}' } }],
          },
        },
      },
      { class: 'TrailblazeToolLog', toolName: 'inputText', timestamp: stamp(120), durationMs: 20, successful: true, deviceName: 'companion', traceId: 's-8', trailblazeTool: { raw: { text: 'v-before' } } },
      { class: 'TrailblazeToolLog', toolName: 'inputText', timestamp: stamp(160), durationMs: 20, successful: true, deviceName: 'companion', traceId: 's-9', trailblazeTool: { raw: { text: 'v-shared v-same' } } },
      { class: 'TrailblazeToolLog', toolName: 'inputText', timestamp: stamp(200), durationMs: 20, successful: true, deviceName: 'companion', traceId: 's-10', trailblazeTool: { raw: { text: 'v-after' } } },
      { class: 'TrailblazeToolLog', toolName: 'tapOn', timestamp: stamp(600), durationMs: 20, successful: true, isTopLevelToolCall: true, screenshotFile: 'final.webp', deviceName: 'companion', traceId: 's-11', trailblazeTool: { raw: { text: 'Submit' } } },
    ];

    const built = story(logs, yaml);
    expect(built.handoffs.map((h) => h.variable)).toEqual(['before', 'shared', 'after']);
    const actions = built.chapters[0].actions.filter((a) => a.tool !== 'rememberText');
    expect(actions.map((a) => a.tool)).toEqual(['runIf', 'inputText', 'inputText', 'inputText', 'tapOn']);
    expect(actions[0].yaml).toEqual({ from: 5, to: 8 });
    expect(actions.slice(1, 4).map((a) => a.yaml)).toEqual([undefined, undefined, undefined]);
    expect(actions[4].yaml).toBeDefined();
    expect(built.devices.some((d) => d.frames.some((f) => f.file === 'final.webp'))).toBe(true);
  });

  test('variable-length ambiguous sibling conditionals stay bounded and distinguish unique from ambiguous paths', () => {
    const stamp = (ms: number) => new Date(1_000_000 + ms).toISOString();
    const buildScenario = (siblingCount: number, executedTaps: number) => {
      const rawSiblings = Array.from({ length: siblingCount }, (_, i) => ({
        runIf: {
          condition: { selector: { text: `Gate${i}` } },
          then: [{ tapOn: { text: 'Confirm', tag: `{{ memory.s${i} }}` } }],
          else: [],
        },
      }));
      const resolvedSiblings = Array.from({ length: siblingCount }, (_, i) => ({
        runIf: {
          condition: { selector: { text: `Gate${i}` } },
          then: [{ tapOn: { text: 'Confirm', tag: 'ok' } }],
          else: [],
        },
      }));
      const yamlSiblings = Array.from({ length: siblingCount }, (_, i) => [
        `              - runIf:`,
        `                  condition:`,
        `                    selector:`,
        `                      text: Gate${i}`,
        `                  then:`,
        `                    - tapOn:`,
        `                        text: Confirm`,
        `                  else: []`,
      ].join('\n')).join('\n');
      const yaml = `trail:
  - step: Variable length
    recording:
      tools:
        - runIf:
            condition:
              selector:
                text: "{{ memory.condVar }}"
            then:
${yamlSiblings}
        - inputText:
            text: "{{ memory.afterRun }}"
`;
      const tapLogs = Array.from({ length: executedTaps }, (_, i) => ({
        class: 'TrailblazeToolLog',
        toolName: 'tapOn',
        timestamp: stamp(120 + i * 10),
        durationMs: 5,
        successful: true,
        deviceName: 'companion',
        traceId: `vl-tap-${i}`,
        trailblazeTool: { raw: { text: 'Confirm', tag: 'ok' } },
      }));
      const logs = [
        { class: 'ObjectiveStartLog', promptStep: { step: 'Variable length' }, timestamp: stamp(0) },
        { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(10), durationMs: 5, successful: true, deviceName: 'primary', traceId: 'vl-r0', trailblazeTool: { raw: { variable: 'condVar' } } },
        { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(20), durationMs: 5, successful: true, deviceName: 'primary', traceId: 'vl-r1', trailblazeTool: { raw: { variable: 's0' } } },
        { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(30), durationMs: 5, successful: true, deviceName: 'primary', traceId: 'vl-r2', trailblazeTool: { raw: { variable: 'afterRun' } } },
        { class: 'TrailblazeToolLog', toolName: 'switchDevice', timestamp: stamp(40), durationMs: 0, successful: true, deviceName: 'companion', traceId: 'vl-sw', trailblazeTool: { raw: { name: 'companion' } } },
        {
          class: 'TrailblazeToolLog', toolName: 'runIf', timestamp: stamp(100), durationMs: 1000, successful: true,
          isTopLevelToolCall: true, screenshotFile: 'outer.webp', deviceName: 'companion', traceId: 'vl-outer',
          resultSummary: `runIf: condition=true ran=then (${siblingCount} tools)`,
          trailblazeTool: {
            raw: {
              condition: { selector: { text: 'ready' } },
              then: resolvedSiblings,
            },
          },
          rawTrailblazeTool: {
            raw: {
              condition: { selector: { text: '{{ memory.condVar }}' } },
              then: rawSiblings,
            },
          },
        },
        ...tapLogs,
        {
          class: 'TrailblazeToolLog', toolName: 'inputText', timestamp: stamp(1500), durationMs: 20, successful: true,
          isTopLevelToolCall: true, screenshotFile: 'after.webp', deviceName: 'companion', traceId: 'vl-after',
          trailblazeTool: { raw: { text: 'done' } },
          rawTrailblazeTool: { raw: { text: '{{ memory.afterRun }}' } },
        },
      ];
      return story(logs, yaml);
    };

    // 20 siblings with 10 taps has C(20, 10) = 184,756 paths; coalescing bounds work by position count
    // and avoids guessing which siblings ran while preserving condition and post-conditional steps.
    const ambiguous = buildScenario(20, 10);
    expect(ambiguous.handoffs.map((h) => h.variable)).toEqual(['condVar', 'afterRun']);
    const ambActions = ambiguous.chapters[0].actions.filter((a) => a.tool !== 'rememberText');
    expect(ambActions[0].yaml).toEqual({ from: 5, to: 8 });
    expect(ambActions.filter((a) => a.tool === 'tapOn').every((a) => a.yaml === undefined)).toBe(true);
    expect(ambActions.at(-1)?.tool).toBe('inputText');
    expect(ambActions.at(-1)?.yaml).toBeDefined();
    expect(ambiguous.devices.some((d) => d.frames.some((f) => f.file === 'after.webp'))).toBe(true);

    // 20 siblings with 20 taps has only one valid path (every sibling took `then`).
    const unique = buildScenario(20, 20);
    expect(unique.handoffs.map((h) => h.variable)).toEqual(['condVar', 's0', 'afterRun']);
    const uniqTaps = unique.chapters[0].actions.filter((a) => a.tool === 'tapOn');
    expect(uniqTaps.length).toBeGreaterThan(0);
    expect(uniqTaps.every((a) => a.yaml !== undefined)).toBe(true);
  });

  test('frontier-state and branch-work caps independently bound matching on tiny unique paths', () => {
    const stamp = (ms: number) => new Date(1_000_000 + ms).toISOString();

    const storyWithBudget = (limits: ConditionalMatchLimits) =>
      (logs: TrailblazeLogRecord[], originalYaml?: string) =>
        buildTheaterStoryWithAuthoredYaml(
          { trace: slimTraceForShare(extractTraceWithConditionalLimits(logs, limits)), meta: {}, clips: [], originalYaml },
          (lines, selection) => authoredYamlWithConditionalLimits(lines, selection, limits),
        );

    const buildFrontierCase = (siblingCount: number) => {
      const pairCounts = Array.from({ length: siblingCount }, (_, i) => 1 << i);
      const totalPairs = pairCounts.reduce((sum, n) => sum + n, 0);
      const rawSiblings = pairCounts.map((pairs, i) => ({
        runIf: {
          condition: { selector: { text: `Bit${i}` } },
          then: Array.from({ length: pairs * 2 }, (_, j) => ({
            tapOn: {
              text: j % 2 === 0 ? 'A' : 'B',
              ...(i === 0 && j === 0 ? { tag: '{{ memory.innerRef }}' } : {}),
            },
          })),
          else: [],
        },
      }));
      const resolvedSiblings = pairCounts.map((pairs, i) => ({
        runIf: {
          condition: { selector: { text: `Bit${i}` } },
          then: Array.from({ length: pairs * 2 }, (_, j) => ({
            tapOn: {
              text: j % 2 === 0 ? 'A' : 'B',
              ...(i === 0 && j === 0 ? { tag: 'ok' } : {}),
            },
          })),
          else: [],
        },
      }));
      const yamlSiblings = pairCounts.map((pairs, i) => [
        `              - runIf:`,
        `                  condition:`,
        `                    selector:`,
        `                      text: Bit${i}`,
        `                  then:`,
        ...Array.from({ length: pairs * 2 }, (_, j) => [
          `                    - tapOn:`,
          `                        text: ${j % 2 === 0 ? 'A' : 'B'}`,
        ].join('\n')),
        `                  else: []`,
      ].join('\n')).join('\n');
      const yaml = `trail:
  - step: Frontier cap
    recording:
      tools:
        - runIf:
            condition:
              selector:
                text: "{{ memory.condVar }}"
            then:
${yamlSiblings}
        - inputText:
            text: "{{ memory.afterRun }}"
`;
      const tapLogs = Array.from({ length: totalPairs * 2 }, (_, j) => ({
        class: 'TrailblazeToolLog',
        toolName: 'tapOn',
        timestamp: stamp(120 + j * 10),
        durationMs: 5,
        successful: true,
        deviceName: 'companion',
        traceId: `fc-tap-${j}`,
        trailblazeTool: { raw: { text: j % 2 === 0 ? 'A' : 'B', ...(j === 0 ? { tag: 'ok' } : {}) } },
      }));
      const logs = [
        { class: 'ObjectiveStartLog', promptStep: { step: 'Frontier cap' }, timestamp: stamp(0) },
        { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(10), durationMs: 5, successful: true, deviceName: 'primary', traceId: 'fc-r0', trailblazeTool: { raw: { variable: 'condVar' } } },
        { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(20), durationMs: 5, successful: true, deviceName: 'primary', traceId: 'fc-r1', trailblazeTool: { raw: { variable: 'innerRef' } } },
        { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(30), durationMs: 5, successful: true, deviceName: 'primary', traceId: 'fc-r2', trailblazeTool: { raw: { variable: 'afterRun' } } },
        { class: 'TrailblazeToolLog', toolName: 'switchDevice', timestamp: stamp(40), durationMs: 0, successful: true, deviceName: 'companion', traceId: 'fc-sw', trailblazeTool: { raw: { name: 'companion' } } },
        {
          class: 'TrailblazeToolLog', toolName: 'runIf', timestamp: stamp(100), durationMs: 300, successful: true,
          isTopLevelToolCall: true, screenshotFile: 'outer.webp', deviceName: 'companion', traceId: 'fc-outer',
          resultSummary: `runIf: condition=true ran=then (${siblingCount} tools)`,
          trailblazeTool: { raw: { condition: { selector: { text: 'ready' } }, then: resolvedSiblings } },
          rawTrailblazeTool: { raw: { condition: { selector: { text: '{{ memory.condVar }}' } }, then: rawSiblings } },
        },
        ...tapLogs,
        {
          class: 'TrailblazeToolLog', toolName: 'inputText', timestamp: stamp(500), durationMs: 20, successful: true,
          isTopLevelToolCall: true, screenshotFile: 'after.webp', deviceName: 'companion', traceId: 'fc-after',
          trailblazeTool: { raw: { text: 'done' } },
          rawTrailblazeTool: { raw: { text: '{{ memory.afterRun }}' } },
        },
      ];
      return { logs, yaml };
    };

    const buildWorkCase = (trailingCalls: number) => {
      const rawTail = Array.from({ length: trailingCalls }, (_, j) => ({
        tapOn: {
          text: j % 2 === 0 ? 'A' : 'B',
          ...(j === 0 ? { tag: '{{ memory.workRef }}' } : {}),
        },
      }));
      const resolvedTail = Array.from({ length: trailingCalls }, (_, j) => ({
        tapOn: {
          text: j % 2 === 0 ? 'A' : 'B',
          ...(j === 0 ? { tag: 'ok' } : {}),
        },
      }));
      const yamlTail = Array.from({ length: trailingCalls }, (_, j) => [
        `              - tapOn:`,
        `                  text: ${j % 2 === 0 ? 'A' : 'B'}`,
      ].join('\n')).join('\n');
      const yaml = `trail:
  - step: Work cap
    recording:
      tools:
        - runIf:
            condition:
              selector:
                text: "{{ memory.condVar }}"
            then:
              - runIf:
                  condition:
                    selector:
                      text: PrefixPair
                  then:
                    - tapOn:
                        text: A
                    - tapOn:
                        text: B
                  else: []
${yamlTail}
        - inputText:
            text: "{{ memory.afterRun }}"
`;
      const tapLogs = Array.from({ length: trailingCalls + 2 }, (_, j) => ({
        class: 'TrailblazeToolLog',
        toolName: 'tapOn',
        timestamp: stamp(120 + j * 10),
        durationMs: 5,
        successful: true,
        deviceName: 'companion',
        traceId: `wc-tap-${j}`,
        trailblazeTool: { raw: { text: j % 2 === 0 ? 'A' : 'B', ...(j === 0 || j === 2 ? { tag: 'ok' } : {}) } },
      }));
      const optionalPrefix = {
        runIf: {
          condition: { selector: { text: 'PrefixPair' } },
          then: [{ tapOn: { text: 'A' } }, { tapOn: { text: 'B' } }],
          else: [],
        },
      };
      const logs = [
        { class: 'ObjectiveStartLog', promptStep: { step: 'Work cap' }, timestamp: stamp(0) },
        { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(10), durationMs: 5, successful: true, deviceName: 'primary', traceId: 'wc-r0', trailblazeTool: { raw: { variable: 'condVar' } } },
        { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(20), durationMs: 5, successful: true, deviceName: 'primary', traceId: 'wc-r1', trailblazeTool: { raw: { variable: 'workRef' } } },
        { class: 'TrailblazeToolLog', toolName: 'rememberText', timestamp: stamp(30), durationMs: 5, successful: true, deviceName: 'primary', traceId: 'wc-r2', trailblazeTool: { raw: { variable: 'afterRun' } } },
        { class: 'TrailblazeToolLog', toolName: 'switchDevice', timestamp: stamp(40), durationMs: 0, successful: true, deviceName: 'companion', traceId: 'wc-sw', trailblazeTool: { raw: { name: 'companion' } } },
        {
          class: 'TrailblazeToolLog', toolName: 'runIf', timestamp: stamp(100), durationMs: 300, successful: true,
          isTopLevelToolCall: true, screenshotFile: 'outer.webp', deviceName: 'companion', traceId: 'wc-outer',
          resultSummary: `runIf: condition=true ran=then (${trailingCalls + 1} tools)`,
          trailblazeTool: { raw: { condition: { selector: { text: 'ready' } }, then: [optionalPrefix, ...resolvedTail] } },
          rawTrailblazeTool: { raw: { condition: { selector: { text: '{{ memory.condVar }}' } }, then: [optionalPrefix, ...rawTail] } },
        },
        ...tapLogs,
        {
          class: 'TrailblazeToolLog', toolName: 'inputText', timestamp: stamp(500), durationMs: 20, successful: true,
          isTopLevelToolCall: true, screenshotFile: 'after.webp', deviceName: 'companion', traceId: 'wc-after',
          trailblazeTool: { raw: { text: 'done' } },
          rawTrailblazeTool: { raw: { text: '{{ memory.afterRun }}' } },
        },
      ];
      return { logs, yaml };
    };

    // Frontier-state cap (isolated budget: 2 states, 64 work):
    // 1 optional sibling (2 taps, 2 states, work 3) proves the unique match;
    // 2 optional siblings (6 taps, 4 states, work 10 << 64) succeeds under shipped limits (64 / 4096)
    // and trips only the frontier-state cap under the smaller budget.
    const frontierLimitedStory = storyWithBudget({ maxFrontierStates: 2, maxBranchWork: 64 });
    const frontierWithin = buildFrontierCase(1);
    const frontierOver = buildFrontierCase(2);

    const frontierShipped = story(frontierOver.logs, frontierOver.yaml);
    expect(frontierShipped.handoffs.map((h) => h.variable)).toEqual(['condVar', 'innerRef', 'afterRun']);
    expect(frontierShipped.chapters[0].actions.filter((a) => a.tool === 'tapOn').every((a) => a.yaml !== undefined)).toBe(true);

    const atFrontierCap = frontierLimitedStory(frontierWithin.logs, frontierWithin.yaml);
    expect(atFrontierCap.handoffs.map((h) => h.variable)).toEqual(['condVar', 'innerRef', 'afterRun']);
    const atCapTaps = atFrontierCap.chapters[0].actions.filter((a) => a.tool === 'tapOn');
    expect(atCapTaps).toHaveLength(2);
    expect(atCapTaps.every((a) => a.yaml !== undefined)).toBe(true);

    const overFrontierCap = frontierLimitedStory(frontierOver.logs, frontierOver.yaml);
    expect(overFrontierCap.handoffs.map((h) => h.variable)).toEqual(['condVar', 'afterRun']);
    const overCapActions = overFrontierCap.chapters[0].actions.filter((a) => a.tool !== 'rememberText');
    expect(overCapActions[0].yaml).toEqual({ from: 5, to: 8 });
    expect(overCapActions.filter((a) => a.tool === 'tapOn').every((a) => a.yaml === undefined)).toBe(true);
    expect(overCapActions.at(-1)?.tool).toBe('inputText');
    expect(overCapActions.at(-1)?.yaml).toBeDefined();
    expect(overFrontierCap.devices.some((d) => d.frames.some((f) => f.file === 'after.webp'))).toBe(true);

    // Branch-work cap (isolated budget: 64 states, 8 work):
    // 2 trailing calls (4 taps, frontier 2, work 7) proves the unique match;
    // 4 trailing calls (6 taps, frontier 2 << 64, work > 8) succeeds under shipped limits (64 / 4096)
    // and trips only the branch-work cap under the smaller budget.
    const workLimitedStory = storyWithBudget({ maxFrontierStates: 64, maxBranchWork: 8 });
    const workWithin = buildWorkCase(2);
    const workOver = buildWorkCase(4);

    const workShipped = story(workOver.logs, workOver.yaml);
    expect(workShipped.handoffs.map((h) => h.variable)).toEqual(['condVar', 'workRef', 'afterRun']);
    expect(workShipped.chapters[0].actions.filter((a) => a.tool === 'tapOn').every((a) => a.yaml !== undefined)).toBe(true);

    const withinWorkCap = workLimitedStory(workWithin.logs, workWithin.yaml);
    expect(withinWorkCap.handoffs.map((h) => h.variable)).toEqual(['condVar', 'workRef', 'afterRun']);
    const withinTaps = withinWorkCap.chapters[0].actions.filter((a) => a.tool === 'tapOn');
    expect(withinTaps).toHaveLength(4);
    expect(withinTaps.every((a) => a.yaml !== undefined)).toBe(true);

    const overWorkCap = workLimitedStory(workOver.logs, workOver.yaml);
    expect(overWorkCap.handoffs.map((h) => h.variable)).toEqual(['condVar', 'afterRun']);
    const overWorkActions = overWorkCap.chapters[0].actions.filter((a) => a.tool !== 'rememberText');
    expect(overWorkActions[0].yaml).toEqual({ from: 5, to: 8 });
    expect(overWorkActions.filter((a) => a.tool === 'tapOn').every((a) => a.yaml === undefined)).toBe(true);
    expect(overWorkActions.at(-1)?.tool).toBe('inputText');
    expect(overWorkActions.at(-1)?.yaml).toBeDefined();
    expect(overWorkCap.devices.some((d) => d.frames.some((f) => f.file === 'after.webp'))).toBe(true);
  });

  test('matches template variable tokens linearly across literal segments', () => {
    expect(templateStringMatches('exact', 'exact')).toBe(true);
    expect(templateStringMatches('exact', 'other')).toBe(false);

    expect(templateStringMatches('{{code}}', '')).toBe(true);
    expect(templateStringMatches('${code}', 'line 1\nline 2')).toBe(true);
    expect(templateStringMatches('a{{x}}a', 'a')).toBe(false);
    expect(templateStringMatches('a{{x}}a', 'aa')).toBe(true);
    expect(templateStringMatches('a{{x}}b{{y}}c', 'axb\nyc')).toBe(true);
    expect(templateStringMatches('a{{x}}bc{{y}}c', 'abc')).toBe(false);
    expect(templateStringMatches('a{{x}}bc{{y}}c', 'abcc')).toBe(true);
    expect(templateStringMatches('a{{x}}b{{y}}d{{z}}e', 'a1d2b3e')).toBe(false);
    expect(templateStringMatches('a{{x}}bb{{y}}bb{{z}}c', 'abbbc')).toBe(false);
    expect(templateStringMatches('a{{x}}bb{{y}}bb{{z}}c', 'abbbbc')).toBe(true);

    expect(templateStringMatches('{{a}}{{b}}{{c}}Z', 'abcZ')).toBe(true);
    expect(templateStringMatches('{{a}}{{b}}{{c}}Z', 'abcdef')).toBe(false);
    expect(templateStringMatches('${a}{{ b }}${c}:{{d}}!', 'xy:z!')).toBe(true);
    expect(templateStringMatches('${a}{{ b }}${c}:{{d}}!', 'xy:z?')).toBe(false);

    expect(templateStringMatches('[a+b].*{{x}}(c)?^$\\', '[a+b].*mid(c)?^$\\')).toBe(true);
    expect(templateStringMatches('[a+b].*{{x}}(c)?^$\\', 'aaabbbmidc')).toBe(false);
  });
});
