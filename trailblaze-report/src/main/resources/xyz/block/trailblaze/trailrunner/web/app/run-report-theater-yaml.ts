// Authored locations only: execution spans establish nesting; names alone cannot cross a helper
// boundary or select another recording leg. No arguments or resolved values leave this mapper.
import { clampConditionalLimit, conditionalBranchVerdict, conditionalNestedBranchVerdicts, isConditionalTool, isNestedCallSpan, templateStringMatches, type ConditionalMatchLimits } from './run-report-extract';
import type { TheaterAction, YamlSpan } from './run-report-theater-model';

export interface RecordedCall {
  tool: string;
  ts: number | null;
  ms: number;
  topLevel?: boolean;
  branch?: 'then' | 'else';
  nestedBranches?: Array<'then' | 'else'>;
  count?: number;
  args?: string | null;
  ok?: boolean;
  result?: string | null;
  action?: TheaterAction;
}
interface Key {
  name: string;
  value?: string;
  indent: number;
  parent: number;
  item: boolean;
  span: YamlSpan;
}
interface CallNode {
  call: RecordedCall;
  children: CallNode[];
}
interface ConditionalMatch {
  nextIndex: number;
  nextNestedIndex: number;
  ambiguous: boolean;
  assigns: Array<{ node: CallNode; span: YamlSpan }>;
}
interface MatchBudget {
  work: number;
  exceeded: boolean;
}

const MAX_CONDITIONAL_DEPTH = 4;
const MAX_CONDITIONAL_FRONTIER_STATES = 64;
// Work is charged only after matching branches, then on each subsequent item/state transition:
// an ambiguous nested conditional followed by thousands of steps intentionally degrades by
// leaving that conditional's inner descendants unhighlighted rather than spending unbounded time.
const MAX_CONDITIONAL_BRANCH_WORK = 4096;

/** Parse an inline YAML scalar value; returns undefined for empty, block-scalar, or flow-collection text. */
function parseScalar(raw: string): string | undefined {
  const trimmed = raw.trim();
  if (!trimmed || /^[|>][+-]?\d?\s*(?:#.*)?$/.test(trimmed)) return undefined;
  if (trimmed.startsWith('"')) {
    const match = /^"(?:[^"\\]|\\.)*"/.exec(trimmed);
    if (!match) return undefined;
    try { return String(JSON.parse(match[0])); } catch { return undefined; }
  }
  if (trimmed.startsWith("'")) {
    const match = /^'(?:[^']|'')*'/.exec(trimmed);
    return match ? match[0].slice(1, -1).replaceAll("''", "'") : undefined;
  }
  const plain = trimmed.replace(/\s+#.*$/, '').trim();
  if (!plain || plain.startsWith('{') || plain.startsWith('[')) return undefined;
  return plain;
}

/** A line-preserving structural index, not a YAML decoder. Block scalar text is never a key. */
function keysOf(lines: string[]): Key[] {
  const keys: Key[] = [], stack: number[] = [];
  let scalarIndent: number | undefined;
  lines.forEach((text, index) => {
    if (!text.trim() || /^\s*#/.test(text)) return;
    const indentation = /^\s*/.exec(text)![0].length;
    if (scalarIndent !== undefined && indentation > scalarIndent) return;
    scalarIndent = undefined;
    const match = /^(\s*)(-\s+)?([A-Za-z_][\w-]*|"(?:[^"\\]|\\.)*"|'(?:[^']|'')*')\s*:\s*(.*)$/.exec(text);
    if (!match) return;
    let name = match[3];
    if (name.startsWith('"')) {
      try { name = JSON.parse(name); } catch { return; }
    } else if (name.startsWith("'")) name = name.slice(1, -1).replaceAll("''", "'");
    const indent = match[1].length + (match[2]?.length || 0);
    while (stack.length && keys[stack.at(-1)!].indent >= indent) keys[stack.pop()!].span.to = index;
    const isBlockScalar = /^[|>][+-]?\d?\s*(?:#.*)?$/.test(match[4]);
    const value = isBlockScalar ? undefined : parseScalar(match[4]);
    keys.push({ name, ...(value !== undefined ? { value } : {}), indent, parent: stack.at(-1) ?? -1, item: !!match[2], span: { from: index + 1, to: lines.length } });
    stack.push(keys.length - 1);
    if (isBlockScalar) scalarIndent = indent;
  });
  for (const key of keys) while (key.span.to > key.span.from && !lines[key.span.to - 1].trim()) key.span.to--;
  return keys;
}

function childMapOf(keys: Key[]): Map<number, number[]> {
  const children = new Map<number, number[]>();
  keys.forEach((key, index) => {
    if (!children.has(key.parent)) children.set(key.parent, []);
    children.get(key.parent)!.push(index);
  });
  return children;
}

function scalarArgsOf(keys: Key[], children: Map<number, number[]>, rootIndex: number): Map<string, string> {
  const scalars = new Map<string, string>();
  const walk = (index: number, prefix: string) => {
    for (const child of children.get(index) || []) {
      const key = keys[child];
      const path = prefix ? `${prefix}.${key.name}` : key.name;
      if (key.value !== undefined) scalars.set(path, key.value);
      walk(child, path);
    }
  };
  walk(rootIndex, '');
  return scalars;
}

/** Generic classifier lineage, matching the format's compound, segment, then universal order. */
function recordingChain(selection: RecordingSelection): string[] {
  const segments = (selection.classifiers || []).filter((value) => value.trim());
  const chain: string[] = selection.configuration?.trim() ? [selection.configuration] : [];
  const add = (value: string) => {
    while (value) {
      if (value !== 'all' && !chain.includes(value)) chain.push(value);
      const split = value.lastIndexOf('-');
      value = split < 0 ? '' : value.slice(0, split);
    }
  };
  add(segments.join('-'));
  if (segments.length === 1 && segments[0] === 'web') add('web-browser');
  for (const segment of [...segments].reverse()) add(segment);
  return [...chain, 'all'];
}

function buildCallForest(calls: RecordedCall[]): CallNode[] {
  const roots: CallNode[] = [];
  const open: CallNode[] = [];
  // A parent's completion log may arrive after its children. Mapping order does not reorder
  // visual actions. Equal spans are peers, never evidence of ancestry.
  const ordered = [...calls].sort((a, b) => (a.ts ?? Infinity) - (b.ts ?? Infinity) || b.ms - a.ms);
  for (const call of ordered) {
    while (open.length) {
      const parent = open.at(-1)!.call;
      if (isNestedCallSpan(parent, call)) break;
      open.pop();
    }
    const node: CallNode = { call, children: [] };
    if (open.length) open.at(-1)!.children.push(node);
    else roots.push(node);
    open.push(node);
  }
  return roots;
}

function assignSubtree(node: CallNode, span: YamlSpan): void {
  if (node.call.action) node.call.action.yaml = span;
  for (const child of node.children) assignSubtree(child, span);
}

export function authoredYaml(lines: string[], selection: RecordingSelection): {
  unplayed: YamlSpan[];
  mapCalls: (within: YamlSpan, calls: RecordedCall[]) => void;
} {
  return authoredYamlWithConditionalLimits(lines, selection);
}

/**
 * Internal testable entry point allowing isolated unit tests to inject tighter conditional
 * matcher budgets (clamped to the shipped limits). Not exposed on the public report API.
 */
export function authoredYamlWithConditionalLimits(
  lines: string[],
  selection: RecordingSelection,
  limits?: ConditionalMatchLimits,
): {
  unplayed: YamlSpan[];
  mapCalls: (within: YamlSpan, calls: RecordedCall[]) => void;
} {
  const maxFrontierStates = clampConditionalLimit(limits?.maxFrontierStates, MAX_CONDITIONAL_FRONTIER_STATES);
  const maxBranchWork = clampConditionalLimit(limits?.maxBranchWork, MAX_CONDITIONAL_BRANCH_WORK);
  const keys = keysOf(lines);
  const children = childMapOf(keys);
  const configurations = new Set(keys.filter((key, index) => {
    const devices = keys[key.parent], config = devices && keys[devices.parent];
    return devices?.name === 'devices' && config?.name === 'config' && config.parent === -1
      && (children.get(index) || []).some((child) => keys[child].name === 'devices');
  }).map((key) => key.name));
  const hasIdentity = Boolean(selection.configuration?.trim() || selection.classifiers?.some((value) => value.trim()));
  const chain = recordingChain(selection).filter((name) => name === selection.configuration || !configurations.has(name));
  const unplayed: YamlSpan[] = [];
  // Unknown identity (older payloads with no Started log or runtime classifier) should not dim legs.
  if (hasIdentity) {
    keys.forEach((key, index) => {
      if (key.name !== 'recording') return;
      const legs = children.get(index) || [];
      // Legacy, unkeyed recordings remain usable without session identity.
      if (legs.some((child) => keys[child].name === 'tools' || keys[child].item)) return;
      const winner = chain.map((name) => legs.find((child) => keys[child].name === name)).find((child) => child !== undefined);
      for (const leg of legs) if (leg !== winner) unplayed.push(keys[leg].span);
    });
  }
  const played = (key: Key) => !unplayed.some((span) => key.span.from >= span.from && key.span.from <= span.to);
  const authoredScalarCache = new Map<number, Map<string, string>>();
  const authoredScalars = (keyIndex: number): Map<string, string> => {
    let cached = authoredScalarCache.get(keyIndex);
    if (!cached) {
      cached = scalarArgsOf(keys, children, keyIndex);
      authoredScalarCache.set(keyIndex, cached);
    }
    return cached;
  };
  const argsMatch = (keyIndex: number, argsText: string | null | undefined): boolean => {
    if (!argsText) return true;
    const expected = authoredScalars(keyIndex);
    if (!expected.size) return true;
    const parsed = keysOf(argsText.split('\n'));
    if (!parsed.length) return true;
    const actual = scalarArgsOf(parsed, childMapOf(parsed), 0);
    if (!actual.size) return true;
    for (const [path, authoredValue] of expected) {
      const actualValue = actual.get(path);
      if (actualValue === undefined || !templateStringMatches(authoredValue, actualValue)) return false;
    }
    return true;
  };
  const conditionalHeaderSpan = (condKeyIndex: number): YamlSpan => {
    const base = keys[condKeyIndex].span;
    const branchStart = (children.get(condKeyIndex) || [])
      .filter((child) => keys[child].name === 'then' || keys[child].name === 'else')
      .reduce((min, child) => Math.min(min, keys[child].span.from), Infinity);
    if (!Number.isFinite(branchStart) || branchStart <= base.from) return { from: base.from, to: base.from };
    let to = branchStart - 1;
    while (to > base.from && !lines[to - 1].trim()) to--;
    return { from: base.from, to };
  };
  const chargeWork = (budget: MatchBudget, amount = 1): boolean => {
    budget.work += amount;
    if (budget.work > maxBranchWork) {
      budget.exceeded = true;
      return false;
    }
    return true;
  };
  // Mirrors `conditionalVariableRefs` in `run-report-extract.ts` (sharing `isNestedCallSpan`,
  // `conditionalBranchVerdict`, `conditionalNestedBranchVerdicts`, and `templateStringMatches`);
  // keep condition, nested `runIf`, and branch-verdict rules aligned when updating either side.
  const matchConditional = (
    condKeyIndex: number,
    childNodes: CallNode[],
    startIndex: number,
    allowPrefix: boolean,
    explicitBranch: 'then' | 'else' | undefined,
    nestedBranches: readonly ('then' | 'else')[] | undefined,
    nestedStart: number,
    depth: number,
    budget: MatchBudget,
    memo: Map<string, ConditionalMatch[]>,
  ): ConditionalMatch[] => {
    if (depth > MAX_CONDITIONAL_DEPTH || budget.exceeded) return [];
    if (depth > 1 && !chargeWork(budget)) return [];
    const memoKey = `${condKeyIndex}:${startIndex}:${explicitBranch ?? ''}:${nestedStart}:${depth}`;
    if (depth > 1) {
      const cached = memo.get(memoKey);
      if (cached) return cached;
    }

    const direct = children.get(condKeyIndex) || [];
    const condKey = direct.find((child) => keys[child].name === 'condition');
    const negateKey = direct.find((child) => keys[child].name === 'negate');
    const thenKey = direct.find((child) => keys[child].name === 'then');
    const elseKey = direct.find((child) => keys[child].name === 'else');
    const negate = negateKey !== undefined && keys[negateKey].value === 'true';
    const condDirect = condKey !== undefined ? children.get(condKey) || [] : [];
    const selectorKey = condDirect.find((child) => keys[child].name === 'selector');
    const toolContainer = condDirect.find((child) => keys[child].name === 'tool');
    const condToolKey = toolContainer !== undefined ? (children.get(toolContainer) || [])[0] : undefined;

    let idx = startIndex;
    const prefixAssigns: Array<{ node: CallNode; span: YamlSpan }> = [];
    let verdict: 'then' | 'else' | undefined = explicitBranch;
    if (condToolKey !== undefined && idx < childNodes.length
      && childNodes[idx].call.tool === keys[condToolKey].name
      && argsMatch(condToolKey, childNodes[idx].call.args)) {
      const condNode = childNodes[idx++];
      prefixAssigns.push({ node: condNode, span: keys[condToolKey].span });
      const condOk = condNode.call.ok !== false;
      const derived: 'then' | 'else' = (negate ? !condOk : condOk) ? 'then' : 'else';
      if (verdict && verdict !== derived) return [];
      verdict = derived;
    } else if (selectorKey !== undefined && idx < childNodes.length && childNodes[idx].call.tool === 'findSelectorMatches') {
      prefixAssigns.push({ node: childNodes[idx++], span: keys[condKey!].span });
    }

    const branchItems = (branchKey: number | undefined): number[] =>
      branchKey === undefined ? [] : (children.get(branchKey) || []).filter((child) => keys[child].item);
    const branches: Array<'then' | 'else'> = verdict ? [verdict] : ['then', 'else'];
    // Coalesce equivalent (nextIndex, nextNestedIndex) outcomes into one state marked `ambiguous`
    // once two distinct paths reach it: no continuation through an ambiguous state can yield a
    // unique branch path, so dropping its assigns bounds both work and temporary storage.
    const matchesByPos = new Map<string, ConditionalMatch>();

    type Assign = { node: CallNode; span: YamlSpan };
    interface FrontierState {
      callPos: number;
      nestedPos: number;
      ambiguous: boolean;
      assigns: Assign[];
    }

    const recordBranchMatch = (
      nextIndex: number,
      nextNestedIndex: number,
      ambiguous: boolean,
      commonAssigns: Assign[],
      deltaAssigns: Assign[],
      canConsumeCommon: boolean,
    ): boolean => {
      const key = `${nextIndex}:${nextNestedIndex}`;
      const existing = matchesByPos.get(key);
      if (existing) {
        existing.ambiguous = true;
        existing.assigns = [];
        return true;
      }
      if (matchesByPos.size >= maxFrontierStates) {
        budget.exceeded = true;
        return false;
      }
      if (ambiguous) {
        matchesByPos.set(key, { nextIndex, nextNestedIndex, ambiguous: true, assigns: [] });
        return true;
      }
      let assigns: Assign[];
      if (canConsumeCommon) {
        assigns = commonAssigns;
        for (const entry of deltaAssigns) assigns.push(entry);
      } else {
        assigns = commonAssigns.concat(deltaAssigns);
      }
      matchesByPos.set(key, { nextIndex, nextNestedIndex, ambiguous: false, assigns });
      return true;
    };

    const matchSequence = (
      itemKeys: number[],
      startCallPos: number,
      startNestedPos: number,
    ) => {
      const commonAssigns: Assign[] = [...prefixAssigns];
      const localMatches = new Map<string, ConditionalMatch>();
      const frontiers: Array<Map<string, FrontierState> | undefined> = new Array(itemKeys.length + 1);
      frontiers[0] = new Map([[
        `${startCallPos}:${startNestedPos}`,
        { callPos: startCallPos, nestedPos: startNestedPos, ambiguous: false, assigns: [] },
      ]]);
      let hasBranched = false;

      const recordLocalMatch = (state: FrontierState): boolean => {
        const key = `${state.callPos}:${state.nestedPos}`;
        const existing = localMatches.get(key);
        if (existing) {
          existing.ambiguous = true;
          existing.assigns = [];
          return true;
        }
        if (localMatches.size >= maxFrontierStates) {
          budget.exceeded = true;
          return false;
        }
        localMatches.set(key, {
          nextIndex: state.callPos,
          nextNestedIndex: state.nestedPos,
          ambiguous: state.ambiguous,
          assigns: state.ambiguous ? [] : state.assigns,
        });
        return true;
      };

      const pushTargetState = (
        targetItemPos: number,
        callPos: number,
        nestedPos: number,
        ambiguous: boolean,
        baseAssigns: Assign[],
        addedAssigns: readonly Assign[] | null,
        reuseBase: boolean,
      ): boolean => {
        let target = frontiers[targetItemPos];
        if (!target) {
          target = new Map();
          frontiers[targetItemPos] = target;
        }
        const key = `${callPos}:${nestedPos}`;
        const existing = target.get(key);
        if (existing) {
          existing.ambiguous = true;
          existing.assigns = [];
          return true;
        }
        if (target.size >= maxFrontierStates) {
          budget.exceeded = true;
          return false;
        }
        if (ambiguous) {
          target.set(key, { callPos, nestedPos, ambiguous: true, assigns: [] });
          return true;
        }
        const assigns = reuseBase ? baseAssigns : baseAssigns.slice();
        if (addedAssigns?.length) {
          for (const entry of addedAssigns) assigns.push(entry);
        }
        target.set(key, { callPos, nestedPos, ambiguous: false, assigns });
        return true;
      };

      for (let itemPos = 0; itemPos < itemKeys.length && !budget.exceeded; itemPos++) {
        const frontier = frontiers[itemPos];
        if (!frontier || !frontier.size) continue;
        frontiers[itemPos] = undefined;
        const itemKey = itemKeys[itemPos];
        const itemName = keys[itemKey].name;

        for (const state of frontier.values()) {
          if (budget.exceeded) return;
          const { callPos, nestedPos } = state;
          if (allowPrefix && callPos === childNodes.length) {
            hasBranched = true;
            if (!recordLocalMatch(state)) return;
            continue;
          }
          if (hasBranched && !chargeWork(budget)) return;

          if (isConditionalTool(itemName)) {
            if (callPos < childNodes.length && isConditionalTool(childNodes[callPos].call.tool)) {
              const nestedNode = childNodes[callPos];
              if (state.ambiguous) {
                if (!pushTargetState(itemPos + 1, callPos + 1, nestedPos, true, state.assigns, null, true)) return;
                continue;
              }
              const nestedExplicit = nestedNode.call.branch ?? conditionalBranchVerdict(nestedNode.call.result);
              const nestedNodeVerdicts = nestedNode.call.nestedBranches ?? conditionalNestedBranchVerdicts(nestedNode.call.result);
              const nestedAllowPrefix = nestedNode.call.ok === false;
              const nestedMatches = matchConditional(
                itemKey,
                nestedNode.children,
                0,
                nestedAllowPrefix,
                nestedExplicit,
                nestedNodeVerdicts,
                0,
                depth + 1,
                { work: 0, exceeded: false },
                new Map(),
              ).filter((match) => match.nextIndex === nestedNode.children.length
                && (!nestedNodeVerdicts || nestedAllowPrefix || match.nextNestedIndex === nestedNodeVerdicts.length));
              const added: Assign[] = [{ node: nestedNode, span: conditionalHeaderSpan(itemKey) }];
              if (nestedMatches.length === 1 && !nestedMatches[0].ambiguous) {
                for (const entry of nestedMatches[0].assigns) added.push(entry);
              }
              if (!hasBranched && frontier.size === 1 && localMatches.size === 0) {
                for (const entry of added) commonAssigns.push(entry);
                if (!pushTargetState(itemPos + 1, callPos + 1, nestedPos, false, state.assigns, null, true)) return;
              } else {
                if (!pushTargetState(itemPos + 1, callPos + 1, nestedPos, false, state.assigns, added, true)) return;
              }
              continue;
            }
            let nestedExplicit: 'then' | 'else' | undefined;
            let nextNestedPos = nestedPos;
            if (nestedBranches !== undefined) {
              if (nestedPos >= nestedBranches.length) continue;
              nestedExplicit = nestedBranches[nestedPos];
              nextNestedPos = nestedPos + 1;
            }
            const nestedMatches = matchConditional(
              itemKey,
              childNodes,
              callPos,
              allowPrefix,
              nestedExplicit,
              nestedBranches,
              nextNestedPos,
              depth + 1,
              budget,
              memo,
            );
            if (budget.exceeded) return;
            if (!nestedMatches.length) continue;
            if (nestedMatches.length === 1) {
              const nested = nestedMatches[0];
              const nextAmbiguous = state.ambiguous || nested.ambiguous;
              if (!nextAmbiguous && !hasBranched && frontier.size === 1 && localMatches.size === 0) {
                for (const entry of nested.assigns) commonAssigns.push(entry);
                if (!pushTargetState(itemPos + 1, nested.nextIndex, nested.nextNestedIndex, false, state.assigns, null, true)) return;
              } else {
                if (!pushTargetState(itemPos + 1, nested.nextIndex, nested.nextNestedIndex, nextAmbiguous, state.assigns, nextAmbiguous ? null : nested.assigns, true)) return;
              }
              continue;
            }
            hasBranched = true;
            for (let i = 0; i < nestedMatches.length; i++) {
              const nested = nestedMatches[i];
              if (!chargeWork(budget)) return;
              const nextAmbiguous = state.ambiguous || nested.ambiguous;
              const reuseBase = i === nestedMatches.length - 1;
              if (!pushTargetState(itemPos + 1, nested.nextIndex, nested.nextNestedIndex, nextAmbiguous, state.assigns, nextAmbiguous ? null : nested.assigns, reuseBase)) return;
            }
            continue;
          }

          if (callPos >= childNodes.length) continue;
          const node = childNodes[callPos];
          const repeats = Math.max(1, node.call.count || 1);
          if (itemPos + repeats > itemKeys.length) continue;
          let matched = true;
          for (let offset = 0; offset < repeats; offset++) {
            const candidateKey = itemKeys[itemPos + offset];
            if (keys[candidateKey].name !== node.call.tool || !argsMatch(candidateKey, node.call.args)) {
              matched = false;
              break;
            }
          }
          if (!matched) continue;
          if (state.ambiguous) {
            if (!pushTargetState(itemPos + repeats, callPos + 1, nestedPos, true, state.assigns, null, true)) return;
            continue;
          }
          const entry: Assign = {
            node,
            span: {
              from: keys[itemKeys[itemPos]].span.from,
              to: keys[itemKeys[itemPos + repeats - 1]].span.to,
            },
          };
          if (!hasBranched && frontier.size === 1 && localMatches.size === 0) {
            commonAssigns.push(entry);
          } else {
            state.assigns.push(entry);
          }
          if (!pushTargetState(itemPos + repeats, callPos + 1, nestedPos, false, state.assigns, null, true)) return;
        }
      }

      if (budget.exceeded) return;
      const endFrontier = frontiers[itemKeys.length];
      if (endFrontier) {
        for (const state of endFrontier.values()) {
          if (!recordLocalMatch(state)) return;
        }
      }
      const canConsumeCommon = localMatches.size === 1;
      for (const match of localMatches.values()) {
        if (!recordBranchMatch(match.nextIndex, match.nextNestedIndex, match.ambiguous, commonAssigns, match.assigns, canConsumeCommon)) return;
      }
    };

    for (const branch of branches) {
      if (budget.exceeded) return [];
      matchSequence(branchItems(branch === 'then' ? thenKey : elseKey), idx, nestedStart);
    }
    if (budget.exceeded) return [];
    const results = [...matchesByPos.values()];
    if (depth > 1) memo.set(memoKey, results);
    return results;
  };

  return {
    unplayed,
    mapCalls(within, calls) {
      const isTopLevelTool = (keyIndex: number): boolean => {
        const key = keys[keyIndex];
        if (!key.item || key.span.from <= within.from || key.span.to > within.to || !played(key)) return false;
        let parent = key.parent;
        while (parent >= 0 && keys[parent].span.from > within.from) {
          if (keys[parent].item && keys[parent].name !== 'tools') return false;
          parent = keys[parent].parent;
        }
        return true;
      };
      const topKeys = keys.map((_, index) => index).filter(isTopLevelTool);
      const roots = buildCallForest(calls);
      let cursor = 0;
      for (const root of roots) {
        const at = topKeys.findIndex((keyIndex, index) => index >= cursor && keys[keyIndex].name === root.call.tool);
        if (at < 0) continue;
        cursor = at + 1;
        const keyIndex = topKeys[at];
        if (!isConditionalTool(root.call.tool)) {
          assignSubtree(root, keys[keyIndex].span);
          continue;
        }
        if (root.call.action) root.call.action.yaml = conditionalHeaderSpan(keyIndex);
        if (!root.children.length) continue;
        const explicit = root.call.branch ?? conditionalBranchVerdict(root.call.result);
        const nestedVerdicts = root.call.nestedBranches ?? conditionalNestedBranchVerdicts(root.call.result);
        const allowPrefix = root.call.ok === false;
        const matches = matchConditional(
          keyIndex,
          root.children,
          0,
          allowPrefix,
          explicit,
          nestedVerdicts,
          0,
          1,
          { work: 0, exceeded: false },
          new Map(),
        ).filter((match) => match.nextIndex === root.children.length
          && (!nestedVerdicts || allowPrefix || match.nextNestedIndex === nestedVerdicts.length));
        // Only assign conditional descendants when execution evidence proves one unique branch path.
        if (matches.length === 1 && !matches[0].ambiguous) {
          for (const { node, span } of matches[0].assigns) {
            if (isConditionalTool(node.call.tool)) {
              if (node.call.action) node.call.action.yaml = span;
            } else {
              assignSubtree(node, span);
            }
          }
        }
      }
    },
  };
}
