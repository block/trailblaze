import { afterEach, beforeEach, describe, expect, test } from "bun:test";
import { Window } from "happy-dom";
import { buildEventStream } from "../../../report/run-report-events";
import { theaterStageAdmission } from "./run-report-theater-model";
import { mountStageEvidence, stageAt, stageItems, stageMediaKind, stageProjection, stageSelection, type StageSlot, type StageChoice } from "./run-report-stage";

const image: AttachmentRef = { path: "attachments/frame.png", mimeType: "image/png", sizeBytes: 12, label: "Frame" };
const audio: AttachmentRef = { path: "attachments/sound.ogg", mimeType: "audio/ogg", sizeBytes: 24, label: "Sound" };
const video: AttachmentRef = { path: "attachments/clip.webm", mimeType: "video/webm", sizeBytes: 36, label: "Clip" };

function mark(timeMs: number, slot: string, attachment: AttachmentRef | null, note?: string): string {
  return JSON.stringify({
    timeMs,
    data: { $stage: { slot, attachment: attachment && { $attachment: true, ...attachment }, ...(note === undefined ? {} : { note }) } },
  });
}

function stream(name: string, lines: string[]): EventStream {
  const result = buildEventStream(`${name}.ndjson`, lines);
  if (!result) throw new Error("Expected a decoded event stream");
  return result;
}

function observable(slots: StageSlot[]) {
  return slots.map((slot) => ({ ...slot, history: [...slot.history] }));
}

// Exercise the real event decoder, then the same pure projections the view consumes. No DOM shim.
describe("stage items and time projection", () => {
  test("absent streams and ordinary attachments do not create stage evidence", () => {
    expect(stageItems(null)).toEqual([]);
    expect(stageItems([])).toEqual([]);
    expect(stageItems([stream("media", [JSON.stringify({ timeMs: 10, data: { media: { $attachment: true, ...image } } })])])).toEqual([]);
    expect(stageAt([], 10)).toEqual([]);
    expect(stageSelection([], {}, 10, false)).toEqual({ slot: undefined, item: null, inspecting: false, note: undefined });
  });

  test("Theater rejects unrelated-clock displays and clears before projection or history without changing source events", () => {
    const time = 1_800_000_000_000;
    const streams = [stream("media", [mark(0, "preview", video), mark(time - 2001, "preview", null),
      mark(time - 2000, "preview", image), mark(time + 5000, "preview", video),
      mark(time + 5001, "preview", null), mark(time + 86400000, "preview", null)])];
    const before = structuredClone(streams);
    const input = { trace: [], clips: [{ startMs: time, endMs: time + 3000 }] };
    const items = stageItems(streams, theaterStageAdmission(input));
    expect(items.map((item) => item.t)).toEqual([time - 2000, time + 5000]);
    const project = stageProjection(items);
    expect(project(time - 2001)).toEqual([]);
    expect(stageSelection(project(time), {}, time, false).item?.attachment).toEqual(image);
    const end = project(time + 86400000);
    expect(stageSelection(end, {}, time, false).item?.attachment).toEqual(video);
    expect([...end[0].history].map((item) => item.index)).toEqual([2, 3]);
    expect(stageItems(streams, theaterStageAdmission({ trace: [], clips: [] }))).toEqual([]);
    expect(streams).toEqual(before);
  });

  test("merges by time, preserves tied source order and does not reorder the source streams", () => {
    const streams = [
      stream("media.left", [mark(30, "preview", video), mark(10, "preview", image), mark(20, "preview", image)]),
      stream("media.right", [mark(20, "sound", audio)]),
    ];
    const original = structuredClone(streams);
    const items = stageItems(streams);
    expect(items.map(({ t, source, index }) => [t, source, index])).toEqual([
      [10, "media.left", 1], [20, "media.left", 2], [20, "media.right", 0], [30, "media.left", 0],
    ]);
    expect(stageSelection(stageAt(items, 20), {}, 20, false).item?.attachment).toEqual(audio);
    expect(streams).toEqual(original);
    expect(stageItems(streams).map((item) => item.id)).toEqual(items.map((item) => item.id));
  });

  test("uses the inclusive latest mark, retains history after clearing, and reconstructs earlier state when seeking backward", () => {
    const items = stageItems([stream("media", [mark(10, "preview", image), mark(20, "preview", video), mark(30, "preview", null)])]);
    expect(stageAt(items, 9)).toEqual([]);
    expect(stageAt(items, 10)[0].active?.attachment).toEqual(image);
    expect([...stageAt(items, 19)[0].history].map((item) => item.attachment)).toEqual([image]);
    expect(stageAt(items, 20)[0].active?.attachment).toEqual(video);
    const cleared = stageAt(items, 30);
    expect(cleared[0].active).toBeNull();
    expect(cleared[0].latest.attachment).toBeNull();
    expect([...cleared[0].history].map((item) => item.attachment)).toEqual([image, video]);
    expect(stageSelection(cleared, {}, 30, false).item).toBeNull();
    expect(observable(stageAt(items, 100))).toEqual(observable(cleared));
    expect([...stageAt(items, 10)[0].history].map((item) => item.attachment)).toEqual([image]);
    expect(stageAt(items, 20)[0].active?.attachment).toEqual(video);
    expect(cleared[0].active).toBeNull();
  });

  test("a tied last mark wins even when its slot was inserted before another slot", () => {
    const items = stageItems([stream("media", [mark(20, "preview", image), mark(20, "sound", audio), mark(20, "preview", video)])]);
    const slots = stageAt(items, 20);
    expect(slots).toHaveLength(2);
    expect(slots.find((slot) => slot.slot === "sound")?.active?.attachment).toEqual(audio);
    expect(stageSelection(slots, {}, 20, false).item?.attachment).toEqual(video);
  });

  test("a clear affects only its slot, including automatic selection at a tied instant", () => {
    const items = stageItems([stream("media", [mark(10, "preview", image), mark(20, "sound", audio), mark(20, "preview", null)])]);
    const slots = stageAt(items, 20);
    expect(slots).toHaveLength(2);
    expect(slots.find((slot) => slot.slot === "sound")?.active?.attachment).toEqual(audio);
    const selected = stageSelection(slots, {}, 20, false);
    expect(selected.slot?.slot).toBe("preview");
    expect(selected.item).toBeNull();
    expect([...(selected.slot?.history || [])].map((item) => item.attachment)).toEqual([image]);
  });

  test("same-named slots on different sources keep independent history and source-local clears", () => {
    const items = stageItems([
      stream("media.left", [mark(10, "preview", image), mark(30, "preview", null)]),
      stream("media.right", [mark(20, "preview", video)]),
    ]);
    const slots = stageAt(items, 30);
    expect(slots).toHaveLength(2);
    const left = slots.find((slot) => slot.latest.source === "media.left");
    const right = slots.find((slot) => slot.latest.source === "media.right");
    expect(left?.active).toBeNull();
    expect([...(left?.history || [])].map((item) => item.attachment)).toEqual([image]);
    expect(right?.active?.attachment).toEqual(video);
    expect([...(right?.history || [])].map((item) => item.attachment)).toEqual([video]);
  });

  test("a null attachment with a note retains history and selects nothing", () => {
    const items = stageItems([stream("media", [mark(10, "preview", image), mark(20, "preview", null, "Capture ended")])]);
    const selected = stageSelection(stageAt(items, 20), {}, 20, false);
    expect(selected.item).toBeNull();
    expect(selected.inspecting).toBe(false);
    expect(selected.slot?.latest.note).toBe("Capture ended");
    expect([...(selected.slot?.history || [])].map((item) => item.attachment)).toEqual([image]);
  });

  test("history can be inspected after a clear without making it the event's active selection", () => {
    const items = stageItems([stream("media", [mark(10, "preview", image), mark(20, "preview", null)])]);
    const slots = stageAt(items, 20);
    const choice: StageChoice = { at: 20, slot: slots[0].key, items: { [slots[0].key]: items[0].id } };
    const inspected = stageSelection(slots, choice, 20, false);
    expect(inspected.item?.attachment).toEqual(image);
    expect(inspected.inspecting).toBe(true);
    expect(inspected.slot?.active).toBeNull();
    expect(choice.at).toBe(20);
    choice.items = { [slots[0].key]: "" };
    const automatic = stageSelection(slots, choice, 20, false);
    expect(automatic.item).toBeNull();
    expect(automatic.inspecting).toBe(false);
  });

  test("repeated bytes remain separate selectable occurrences, including tied marks", () => {
    const items = stageItems([stream("media", [mark(10, "preview", image), mark(20, "preview", image), mark(20, "preview", image)])]);
    const slots = stageAt(items, 20);
    expect(slots[0].history).toHaveLength(3);
    expect(new Set([...slots[0].history].map((item) => item.id)).size).toBe(3);
    expect(stageSelection(slots, {}, 20, false).item?.id).toBe(items[2].id);
    for (const original of slots[0].history) {
      const choice: StageChoice = { at: 20, slot: slots[0].key, items: { [slots[0].key]: original.id } };
      expect(stageSelection(slots, choice, 20, false).item?.id).toBe(original.id);
    }
  });
});

describe("stage selection without changing the report clock", () => {
  function evidence() {
    return stageItems([stream("media", [
      mark(10, "sound", audio), mark(20, "preview", image), mark(30, "preview", video), mark(40, "sound", audio),
    ])]);
  }

  test("a deliberate choice inspects an earlier original without changing automatic state or occurrence times", () => {
    const items = evidence();
    const slots = stageAt(items, 40);
    const before = structuredClone({ items, slots: observable(slots) });
    const choice: StageChoice = { at: 40, slot: JSON.stringify(["media", "preview"]), items: { [JSON.stringify(["media", "preview"])]: items[1].id } };
    const selected = stageSelection(slots, choice, 40, false);
    expect(selected.item?.attachment).toEqual(image);
    expect(selected.item?.t).toBe(20);
    expect(selected.inspecting).toBe(true);
    expect(selected.slot?.active?.attachment).toEqual(video);
    expect(choice.at).toBe(40);
    expect({ items, slots: observable(slots) }).toEqual(before);
  });

  test("entering and leaving preview preserves deliberate selection at the committed time", () => {
    const items = evidence();
    const choice: StageChoice = { at: 40, slot: JSON.stringify(["media", "preview"]), items: { [JSON.stringify(["media", "preview"])]: items[1].id } };
    const before = structuredClone(choice);
    expect(stageSelection(stageAt(items, 40), choice, 40, false).item?.attachment).toEqual(image);
    const preview = stageSelection(stageAt(items, 10), choice, 40, true);
    expect(preview.item?.attachment).toEqual(audio);
    expect(preview.inspecting).toBe(false);
    expect(stageSelection(stageAt(items, 5), choice, 40, true).item).toBeNull();
    expect(choice).toEqual(before);
    const restored = stageSelection(stageAt(items, 40), choice, 40, false);
    expect(restored.item?.id).toBe(items[1].id);
    expect(restored.inspecting).toBe(true);
    expect(choice).toEqual(before);
  });

  test("a deliberate occurrence that is no longer available never selects a substitute", () => {
    const slots = stageAt(evidence(), 40);
    const slot = slots.find((s) => s.slot === "preview")!;
    const choice: StageChoice = { at: 40, slot: slot.key, items: { [slot.key]: "absent" } };
    expect(stageSelection(slots, choice, 40, false).item).toBeNull();
  });

  test("an actual committed-time change resets the choice even when no new mark was crossed", () => {
    const items = evidence();
    const choice: StageChoice = { at: 40, slot: JSON.stringify(["media", "preview"]), items: { [JSON.stringify(["media", "preview"])]: items[1].id } };
    const advanced = stageSelection(stageAt(items, 41), choice, 41, false);
    expect(advanced.item?.id).toBe(items[3].id);
    expect(advanced.inspecting).toBe(false);
    expect(choice.at).toBe(41);
    expect(stageSelection(stageAt(items, 41), choice, 41, false).item?.id).toBe(items[3].id);
    const rewound = stageSelection(stageAt(items, 30), choice, 30, false);
    expect(rewound.item?.attachment).toEqual(video);
    expect(rewound.inspecting).toBe(false);
    expect(choice.at).toBe(30);
  });
});

describe("stage native media eligibility", () => {
  test("recognizes image, audio and video originals with case-insensitive MIME types", () => {
    expect(stageMediaKind(image)).toBe("image");
    expect(stageMediaKind(audio)).toBe("audio");
    expect(stageMediaKind(video)).toBe("video");
    expect(stageMediaKind({ ...image, mimeType: "IMAGE/PNG" })).toBe("image");
  });

  test("empty originals are not inline media", () => {
    for (const ref of [image, audio, video]) expect(stageMediaKind({ ...ref, sizeBytes: 0 })).toBeNull();
  });

  test("unsafe session paths are not inline media", () => {
    for (const path of ["", "/frame.png", "../frame.png", "attachments/../frame.png", "attachments/./frame.png", "attachments//frame.png", "attachments\\frame.png", "attachments/frame\0.png"]) {
      expect(stageMediaKind({ ...image, path })).toBeNull();
    }
  });

  test("unsupported or malformed MIME types are not inline media", () => {
    for (const mimeType of ["text/html", "text/plain", "application/octet-stream", "application/pdf", "image/", "image/png; charset=utf-8", " image/png"]) {
      expect(stageMediaKind({ ...image, mimeType })).toBeNull();
    }
  });
});


describe("stage projection across playback boundaries", () => {
  test("forward playback and preview rewinds preserve earlier projections and match the simple prefix", () => {
    const items = stageItems([
      stream("media.left", [mark(10, "preview", image), mark(20, "preview", video), mark(20, "preview", null), mark(40, "preview", image)]),
      stream("media.right", [mark(10, "preview", audio), mark(30, "preview", null), mark(50, "preview", audio)]),
    ]);
    const project = stageProjection(items);
    const saved: Array<{ result: ReturnType<typeof stageAt>; expected: ReturnType<typeof observable> }> = [];
    for (const time of [0, 10, 11, 20, 21, 30, 40, 50, 15, 5, 20, 50, 100, 0, 50]) {
      const result = project(time), expected = observable(stageAt(items, time));
      expect(observable(result)).toEqual(expected);
      saved.push({ result, expected });
      for (const previous of saved) expect(observable(previous.result)).toEqual(previous.expected);
    }
  });
  test("retained prefixes expose exactly their past occurrences through iteration, positions and identities", () => {
    const items = stageItems([stream("media", [mark(10, "preview", image), mark(20, "preview", video), mark(30, "preview", null), mark(40, "preview", image)])]);
    const project = stageProjection(items);
    const first = project(10), cleared = project(30);
    project(40); project(0); project(40);
    for (const [slots, originals, latest, active] of [
      [first, [items[0]], items[0], items[0]],
      [cleared, [items[0], items[1]], items[2], null],
    ] as const) {
      const slot = slots[0];
      expect(slot.latest).toBe(latest);
      expect(slot.active).toBe(active);
      expect([...slot.history]).toEqual([...originals]);
      expect(slot.history.length).toBe(originals.length);
      for (let i = 0; i < originals.length; i++) {
        expect(slot.history.at(i)).toBe(originals[i]);
        expect(slot.history.get(originals[i].id)).toBe(originals[i]);
        expect(slot.history.indexOf(originals[i].id)).toBe(i);
      }
      for (const position of [-1, originals.length, 100, 0.5, NaN]) expect(slot.history.at(position)).toBeUndefined();
      for (const id of [items[2].id, items[3].id, 'absent']) {
        expect(slot.history.get(id)).toBeUndefined();
        expect(slot.history.indexOf(id)).toBe(-1);
        expect(stageSelection(slots, { at: 40, slot: slot.key, items: { [slot.key]: id } }, 40, false).item).toBeNull();
      }
    }
  });
  test("cached playback, tied clears and backward seeks have the same inclusive state", () => {
    const items = stageItems([stream("media", [mark(10, "preview", image), mark(20, "preview", video), mark(20, "preview", null, "Ended")])]);
    const project = stageProjection(items);
    for (const time of [0, 10, 11, 19, 20, 21, 100, 19, 10, 0, 20]) {
      expect(observable(project(time))).toEqual(observable(stageAt(items, time)));
    }
  });
  test("an inspected original carries its own note, not a later selection or clear's note", () => {
    const items = stageItems([stream("media", [mark(10, "preview", image, "First"), mark(20, "preview", video), mark(30, "preview", null, "Ended")])]);
    const slots = stageAt(items, 30), key = slots[0].key;
    expect(stageSelection(slots, {}, 30, false).note).toBe("Ended");
    expect(stageSelection(slots, { at: 30, slot: key, items: { [key]: items[0].id } }, 30, false).note).toBe("First");
    expect(stageSelection(slots, { at: 30, slot: key, items: { [key]: items[1].id } }, 30, false).note).toBeUndefined();
  });
});

describe("stage evidence menus", () => {
  let browser: Window;
  let shell: HTMLElement;
  let mounted: ReturnType<typeof mountStageEvidence>;
  const originals = new Map<string, PropertyDescriptor | undefined>();

  beforeEach(() => {
    browser = new Window({ url: "https://report.example/" });
    for (const key of ["window", "document", "Element", "HTMLElement", "HTMLDetailsElement", "HTMLButtonElement", "HTMLDialogElement", "HTMLImageElement", "ResizeObserver"]) {
      originals.set(key, Object.getOwnPropertyDescriptor(globalThis, key));
      Object.defineProperty(globalThis, key, { configurable: true, writable: true, value: Reflect.get(browser, key) });
    }
  });

  afterEach(async () => {
    mounted?.dispose();
    mounted = undefined;
    shell?.remove();
    await browser.happyDOM.abort();
    for (const [key, descriptor] of originals) {
      if (descriptor) Object.defineProperty(globalThis, key, descriptor);
      else Reflect.deleteProperty(globalThis, key);
    }
    originals.clear();
  });

  function mountWith(events: EventStream[], width: number, choice: StageChoice = {}) {
    shell = document.createElement("div");
    const main = document.createElement("div");
    main.className = "storymain";
    shell.append(main);
    Object.defineProperty(shell, "clientWidth", { configurable: true, get: () => width });
    document.body.append(shell);
    const setEpochCalls: number[] = [];
    const host: ReportTabHost = {
      session: {
        meta: { title: "Synthetic evidence", status: "passed" },
        trace: [{ i: 1, label: "Step 1", tool: "", note: null, ms: 20_000, ts: 1_000_000, ok: true, err: null, screenshotFile: null, objective: true, trailhead: false, count: null, mark: null }],
        llm: [], shots: {}, recordingYaml: null, originalYaml: null,
      },
      sessionIndex: 0,
      clips: [{ url: "data:video/webm;base64,", mime: "video/webm", startMs: 1_000_000, endMs: 1_020_000 }],
      events, eventsPending: false, network: null, reducedMotion: true,
      shotSrc: () => null,
      attachmentSrc: (ref) => `/originals/${ref.path}`,
      initialEpochMs: 1_000_000,
      setEpochMs: (epoch) => { setEpochCalls.push(epoch); },
      openTab() {},
      state: {},
    };
    mounted = mountStageEvidence(shell, host, choice);
    expect(mounted).toBeDefined();
    return { view: mounted!, choice, setEpochCalls };
  }

  function menu(kind: "slot" | "occurrence"): HTMLDetailsElement {
    const el = shell.querySelector<HTMLDetailsElement>(`details.storyevidencemenu[data-stage-menu="${kind}"]`);
    expect(el).not.toBeNull();
    return el!;
  }

  function summary(kind: "slot" | "occurrence"): HTMLElement {
    return menu(kind).querySelector<HTMLElement>(":scope > summary")!;
  }

  function options(kind: "slot" | "occurrence"): HTMLButtonElement[] {
    return [...menu(kind).querySelectorAll<HTMLButtonElement>(".storyevidencemenuoption")];
  }

  function selectedOption(kind: "slot" | "occurrence"): HTMLButtonElement | null {
    return menu(kind).querySelector<HTMLButtonElement>('.storyevidencemenuoption[aria-selected="true"]');
  }

  function dispatchKey(target: HTMLElement, key: string): KeyboardEvent {
    const event = new browser.KeyboardEvent("keydown", { key, bubbles: true, cancelable: true });
    target.dispatchEvent(event);
    return event;
  }

  test("selects a source and an older same-label item, returns to automatic, and preserves clear/rewind without changing the playhead", () => {
    const sheet1: AttachmentRef = { path: "attachments/sheet-1.png", mimeType: "image/png", sizeBytes: 10, label: "Sheet" };
    const sheet2: AttachmentRef = { path: "attachments/sheet-2.png", mimeType: "image/png", sizeBytes: 10, label: "Sheet" };
    const sheet3: AttachmentRef = { path: "attachments/sheet-3.png", mimeType: "image/png", sizeBytes: 10, label: "Sheet" };
    const other1: AttachmentRef = { path: "attachments/other-1.png", mimeType: "image/png", sizeBytes: 10, label: "Sheet" };
    const { view, choice, setEpochCalls } = mountWith([
      stream("capture", [
        mark(1_001_000, "Slot A", sheet1),
        mark(1_002_000, "Slot A", sheet2),
        mark(1_003_000, "Slot B", other1),
        mark(1_004_000, "Slot A", sheet3),
        mark(1_005_000, "Slot B", null),
      ]),
    ], 1440);

    view.update(1_005_000, 1_005_000, false);
    expect(shell.querySelectorAll("select")).toHaveLength(0);
    // Latest mark at 1_005_000 is Slot B's clear: automatic selection shows no media.
    expect(summary("slot").textContent).toBe("Slot B");
    expect(selectedOption("occurrence")?.dataset.value).toBe("");
    expect(shell.querySelector(".storyevidencebody img")).toBeNull();

    // Inspect Slot B history after clear without moving playhead.
    const slotBHistory = options("occurrence")[1];
    expect(slotBHistory.dataset.value).toBeTruthy();
    slotBHistory.click();
    expect(shell.querySelector<HTMLImageElement>(".storyevidencebody img")?.getAttribute("src")).toBe("/originals/attachments/other-1.png");
    expect(selectedOption("occurrence")?.dataset.value).toBe(slotBHistory.dataset.value);
    expect(choice.items?.[choice.slot!]).toBe(slotBHistory.dataset.value);
    expect(choice.at).toBe(1_005_000);
    expect(document.activeElement).toBe(summary("occurrence"));

    // Select Slot A via menu; shows latest sheet-3.png in automatic mode.
    options("slot").find((o) => o.textContent === "Slot A")!.click();
    expect(summary("slot").textContent).toBe("Slot A");
    expect(selectedOption("occurrence")?.dataset.value).toBe("");
    expect(shell.querySelector<HTMLImageElement>(".storyevidencebody img")?.getAttribute("src")).toBe("/originals/attachments/sheet-3.png");
    expect(document.activeElement).toBe(summary("slot"));

    // Select older same-label item (first history entry); shows sheet-1.png without changing playhead.
    const slotAOldest = options("occurrence")[1];
    expect(slotAOldest.dataset.value).toBeTruthy();
    slotAOldest.click();
    expect(shell.querySelector<HTMLImageElement>(".storyevidencebody img")?.getAttribute("src")).toBe("/originals/attachments/sheet-1.png");
    expect(selectedOption("occurrence")?.dataset.value).toBe(slotAOldest.dataset.value);
    expect(choice.items?.[choice.slot!]).toBe(slotAOldest.dataset.value);
    expect(choice.at).toBe(1_005_000);

    // Return to automatic selection; restores sheet-3.png without moving the playhead.
    options("occurrence").find((o) => o.dataset.value === "")!.click();
    expect(shell.querySelector<HTMLImageElement>(".storyevidencebody img")?.getAttribute("src")).toBe("/originals/attachments/sheet-3.png");
    expect(selectedOption("occurrence")?.dataset.value).toBe("");
    expect(choice.items?.[choice.slot!]).toBe("");
    expect(setEpochCalls).toEqual([]);

    // Rewind before Slot B's clear: Slot B is automatically active again with other-1.png.
    view.update(1_003_500, 1_003_500, false);
    expect(summary("slot").textContent).toBe("Slot B");
    expect(selectedOption("occurrence")?.dataset.value).toBe("");
    expect(choice.at).toBe(1_003_500);
    expect(choice.slot).toBeUndefined();
    expect(shell.querySelector<HTMLImageElement>(".storyevidencebody img")?.getAttribute("src")).toBe("/originals/attachments/other-1.png");
  });

  test("supports keyboard navigation, Escape focus return, mutual exclusion, and outside/focusout dismissal", () => {
    const a1: AttachmentRef = { path: "attachments/a1.png", mimeType: "image/png", sizeBytes: 10, label: "Sheet" };
    const a2: AttachmentRef = { path: "attachments/a2.png", mimeType: "image/png", sizeBytes: 10, label: "Sheet" };
    const b1: AttachmentRef = { path: "attachments/b1.png", mimeType: "image/png", sizeBytes: 10, label: "Sheet" };
    const { view } = mountWith([
      stream("capture", [mark(1_001_000, "Slot A", a1), mark(1_002_000, "Slot A", a2), mark(1_003_000, "Slot B", b1)]),
    ], 1440);
    view.update(1_003_000, 1_003_000, false);

    // ArrowDown on closed summary opens menu and focuses selected option.
    summary("slot").focus();
    const down = dispatchKey(summary("slot"), "ArrowDown");
    expect(down.defaultPrevented).toBe(true);
    expect(menu("slot").open).toBe(true);
    const slotOpts = options("slot");
    expect(document.activeElement).toBe(slotOpts[1]); // Slot B selected

    // Wraparound ArrowDown -> first option; ArrowUp -> last option; Home/End jump to ends.
    dispatchKey(document.activeElement as HTMLElement, "ArrowDown");
    expect(document.activeElement).toBe(slotOpts[0]);
    dispatchKey(document.activeElement as HTMLElement, "ArrowUp");
    expect(document.activeElement).toBe(slotOpts[1]);
    dispatchKey(document.activeElement as HTMLElement, "Home");
    expect(document.activeElement).toBe(slotOpts[0]);
    dispatchKey(document.activeElement as HTMLElement, "End");
    expect(document.activeElement).toBe(slotOpts[1]);

    // Escape closes menu and returns focus to summary.
    const esc = dispatchKey(document.activeElement as HTMLElement, "Escape");
    expect(esc.defaultPrevented).toBe(true);
    expect(menu("slot").open).toBe(false);
    expect(document.activeElement).toBe(summary("slot"));

    // Opening the second menu closes the first.
    dispatchKey(summary("slot"), "ArrowDown");
    expect(menu("slot").open).toBe(true);
    dispatchKey(summary("occurrence"), "ArrowDown");
    expect(menu("slot").open).toBe(false);
    expect(menu("occurrence").open).toBe(true);

    // Null relatedTarget focusout (pointer click) keeps menu open; outside focusout closes it.
    menu("occurrence").dispatchEvent(new browser.FocusEvent("focusout", { bubbles: true, relatedTarget: null }));
    expect(menu("occurrence").open).toBe(true);
    menu("occurrence").dispatchEvent(new browser.FocusEvent("focusout", { bubbles: true, relatedTarget: summary("slot") }));
    expect(menu("occurrence").open).toBe(false);

    // Outside click closes an open menu.
    dispatchKey(summary("slot"), "ArrowDown");
    expect(menu("slot").open).toBe(true);
    document.body.click();
    expect(menu("slot").open).toBe(false);
  });

  test("layers Escape inside the narrow modal dialog so first Escape closes only the menu and second closes the dialog", () => {
    const a1: AttachmentRef = { path: "attachments/a1.png", mimeType: "image/png", sizeBytes: 10, label: "Sheet" };
    const a2: AttachmentRef = { path: "attachments/a2.png", mimeType: "image/png", sizeBytes: 10, label: "Sheet" };
    const { view } = mountWith([
      stream("capture", [mark(1_001_000, "Slot A", a1), mark(1_002_000, "Slot A", a2)]),
    ], 820);
    view.update(1_002_000, 1_002_000, false);

    const toggle = shell.querySelector<HTMLButtonElement>(".storyevidenceopen")!;
    const dialog = shell.querySelector<HTMLDialogElement>("dialog.storyevidencedialog")!;
    expect(toggle.hidden).toBe(false);
    toggle.click();
    expect(dialog.open).toBe(true);

    // Open occurrence menu inside dialog; Escape closes only the menu and keeps dialog open.
    summary("occurrence").focus();
    dispatchKey(summary("occurrence"), "ArrowDown");
    expect(menu("occurrence").open).toBe(true);
    dispatchKey(document.activeElement as HTMLElement, "Escape");
    const cancelDuringMenuEscape = new browser.Event("cancel", { cancelable: true });
    dialog.dispatchEvent(cancelDuringMenuEscape);
    expect(cancelDuringMenuEscape.defaultPrevented).toBe(true);
    expect(menu("occurrence").open).toBe(false);
    expect(dialog.open).toBe(true);
    expect(document.activeElement).toBe(summary("occurrence"));

    // Direct dialog cancel while a menu is open also closes only the menu.
    dispatchKey(summary("occurrence"), "ArrowDown");
    expect(menu("occurrence").open).toBe(true);
    const directCancel = new browser.Event("cancel", { cancelable: true });
    dialog.dispatchEvent(directCancel);
    expect(directCancel.defaultPrevented).toBe(true);
    expect(menu("occurrence").open).toBe(false);
    expect(dialog.open).toBe(true);
    expect(document.activeElement).toBe(summary("occurrence"));

    // Once no menu is open, closing the dialog returns focus to the toggle button.
    dialog.close();
    expect(dialog.open).toBe(false);
    expect(document.activeElement).toBe(toggle);
  });

  test("pages history beyond 100 occurrences while preserving selection and focus", () => {
    const lines = Array.from({ length: 105 }, (_, i) =>
      mark(1_001_000 + i * 100, "Slot A", { path: `attachments/item-${i + 1}.png`, mimeType: "image/png", sizeBytes: 10, label: "Sheet" }),
    );
    const { view, choice } = mountWith([stream("capture", lines)], 1440);
    view.update(1_015_000, 1_015_000, false);

    // 106 total items (Automatic + 105 marks): page 0 has 100 options.
    expect(options("occurrence")).toHaveLength(100);
    const [prev, next] = [...shell.querySelectorAll<HTMLButtonElement>(".storyevidencepager button")];
    expect(prev.disabled).toBe(true);
    expect(next.disabled).toBe(false);

    // Moving to page 2 preserves the pinned selected entry + remaining 6 marks and focuses summary.
    next.click();
    expect(prev.disabled).toBe(false);
    expect(next.disabled).toBe(true);
    expect(document.activeElement).toBe(summary("occurrence"));
    const page2 = options("occurrence");
    expect(page2).toHaveLength(7); // Automatic (pinned selected) + Marks 100..105
    expect(page2[0].getAttribute("aria-selected")).toBe("true");
    expect(page2[0].dataset.value).toBe("");

    // Selecting the 102nd mark on page 2 displays item-102.png without changing choice.at.
    const mark102 = page2[3]; // [0]=Automatic, [1]=100, [2]=101, [3]=102
    mark102.click();
    expect(shell.querySelector<HTMLImageElement>(".storyevidencebody img")?.getAttribute("src")).toBe("/originals/attachments/item-102.png");
    expect(selectedOption("occurrence")?.dataset.value).toBe(mark102.dataset.value);
    expect(choice.at).toBe(1_015_000);
  });

  test("keeps options and listbox container out of sequential Tab order across 100-item pages while preserving keyboard navigation", () => {
    const lines = Array.from({ length: 105 }, (_, i) =>
      mark(1_001_000 + i * 100, "Slot A", { path: `attachments/item-${i + 1}.png`, mimeType: "image/png", sizeBytes: 10, label: "Sheet" }),
    );
    const { view, choice, setEpochCalls } = mountWith([stream("capture", lines)], 1440);
    view.update(1_015_000, 1_015_000, false);

    const list = menu("occurrence").querySelector<HTMLElement>(".storyevidencemenulist")!;
    expect(list.tabIndex).toBe(-1);
    const page1 = options("occurrence");
    expect(page1).toHaveLength(100);
    expect(page1.every((o) => o.tabIndex === -1)).toBe(true);
    expect(options("slot").every((o) => o.tabIndex === -1)).toBe(true);

    // Opening via ArrowDown still focuses Automatic programmatically and supports arrow navigation + Escape.
    summary("occurrence").focus();
    dispatchKey(summary("occurrence"), "ArrowDown");
    expect(menu("occurrence").open).toBe(true);
    expect(document.activeElement).toBe(page1[0]);
    dispatchKey(document.activeElement as HTMLElement, "ArrowDown");
    expect(document.activeElement).toBe(page1[1]);
    dispatchKey(document.activeElement as HTMLElement, "Escape");
    expect(menu("occurrence").open).toBe(false);
    expect(document.activeElement).toBe(summary("occurrence"));

    // After paging, new option buttons also stay out of sequential Tab order and do not move the playhead.
    const [, next] = [...shell.querySelectorAll<HTMLButtonElement>(".storyevidencepager button")];
    next.click();
    const page2 = options("occurrence");
    expect(page2).toHaveLength(7);
    expect(page2.every((o) => o.tabIndex === -1)).toBe(true);
    expect(choice.at).toBe(1_015_000);
    expect(setEpochCalls).toEqual([]);
  });

  test("repositions or dismisses open menus when embedded ancestors or the page scroll without interfering with inner menu scrolling", () => {
    const a1: AttachmentRef = { path: "attachments/a1.png", mimeType: "image/png", sizeBytes: 10, label: "Sheet" };
    const a2: AttachmentRef = { path: "attachments/a2.png", mimeType: "image/png", sizeBytes: 10, label: "Sheet" };
    const { view } = mountWith([
      stream("capture", [mark(1_001_000, "Slot A", a1), mark(1_002_000, "Slot A", a2)]),
    ], 1440);
    const ancestor = document.createElement("div");
    ancestor.style.overflowY = "auto";
    document.body.append(ancestor);
    ancestor.append(shell);
    view.update(1_002_000, 1_002_000, false);

    const rectOf = (top: number, height: number, left = 960, width = 260) =>
      ({ top, bottom: top + height, left, right: left + width, width, height, x: left, y: top, toJSON() {} }) as DOMRect;
    let summaryTop = 335;
    let panelTop = 200;
    const occMenu = menu("occurrence");
    const occSummary = summary("occurrence");
    const occList = occMenu.querySelector<HTMLElement>(".storyevidencemenulist")!;
    const panel = shell.querySelector<HTMLElement>("aside.storyevidence")!;
    ancestor.getBoundingClientRect = () => rectOf(112, 460, 0, 1300);
    panel.getBoundingClientRect = () => rectOf(panelTop, 420, 940, 300);
    occSummary.getBoundingClientRect = () => rectOf(summaryTop, 30);

    dispatchKey(occSummary, "ArrowDown");
    expect(occMenu.open).toBe(true);
    expect(occList.style.position).toBe("fixed");
    expect(occList.style.top).toBe("369px");

    // Scrolling inside the popup listbox itself must leave the menu open and untouched.
    summaryTop = -40;
    occList.dispatchEvent(new browser.Event("scroll", { bubbles: false }));
    expect(occMenu.open).toBe(true);
    expect(occList.style.top).toBe("369px");

    // Scrolling an embedded ancestor container keeps the popup anchored to its trigger.
    summaryTop = 255;
    panelTop = 120;
    ancestor.dispatchEvent(new browser.Event("scroll", { bubbles: false }));
    expect(occMenu.open).toBe(true);
    expect(occList.style.top).toBe("289px");

    // Scrolling the surrounding page keeps the popup anchored to its trigger.
    summaryTop = 195;
    panelTop = 60;
    document.dispatchEvent(new browser.Event("scroll", { bubbles: false }));
    expect(occMenu.open).toBe(true);
    expect(occList.style.top).toBe("229px");

    // Scrolling the panel until the trigger is clipped above a scrollable ancestor closes the popup.
    summaryTop = 70;
    panelTop = 20;
    panel.dispatchEvent(new browser.Event("scroll", { bubbles: false }));
    expect(occMenu.open).toBe(false);

    // Reopening and scrolling the ancestor until the trigger is clipped above it also closes the popup.
    summaryTop = 255;
    panelTop = 120;
    dispatchKey(occSummary, "ArrowDown");
    expect(occMenu.open).toBe(true);
    summaryTop = 70;
    panelTop = 20;
    ancestor.dispatchEvent(new browser.Event("scroll", { bubbles: false }));
    expect(occMenu.open).toBe(false);

    // Reopening and scrolling the page until the trigger leaves the viewport also closes the popup.
    summaryTop = 195;
    panelTop = 120;
    dispatchKey(occSummary, "ArrowDown");
    expect(occMenu.open).toBe(true);
    summaryTop = -40;
    panelTop = -120;
    document.dispatchEvent(new browser.Event("scroll", { bubbles: false }));
    expect(occMenu.open).toBe(false);
    ancestor.remove();
  });
});
