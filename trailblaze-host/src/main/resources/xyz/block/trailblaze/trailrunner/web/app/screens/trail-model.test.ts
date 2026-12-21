// Pure-logic tests for the unified trail step-matrix model (app/screens/trail-model.js). No browser,
// no DOM, no yaml lib for the core cases (the model is parsed-object in / parsed-object out). The E2E
// block at the end lowers REAL on-disk unified trail files (parsed with Bun's built-in YAML) and
// asserts a full-fidelity round-trip — proving the model holds against production data, not fixtures.
//
// Run: `bun test app/screens/trail-model.test.ts` from the web/ directory.
import { describe, expect, test } from "bun:test";
import { existsSync, readdirSync, readFileSync, statSync } from "node:fs";
import { join } from "node:path";
// trail-model.js dual-exports via module.exports; bun interops the CJS default import.
import TM from "./trail-model.js";

describe("unifiedDocToMatrix", () => {
  test("lowers a config/trailhead/trail mapping to the matrix shape", () => {
    const doc = {
      config: { title: "Login", devices: { "android-phone": "ANDROID_ONDEVICE_ACCESSIBILITY", "ios-iphone": "IOS_HOST" } },
      trailhead: { step: "Launch", recording: { "android-phone": { launchApp: { appId: "x" } } } },
      trail: [
        { step: "Tap Sign in", recording: { "android-phone": [{ tapOn: { text: "Sign in" } }], "ios-iphone": [{ tapOn: { text: "Sign in" } }] } },
        { verify: "See the dashboard" },
      ],
    };
    const m = TM.unifiedDocToMatrix(doc);
    expect(m.platforms).toEqual(["android-phone", "ios-iphone"]);
    expect(m.trailhead.kind).toBe("trailhead");
    expect(m.trailhead.recording["android-phone"]).toEqual([{ name: "launchApp", body: { appId: "x" } }]);
    expect(m.steps.map((s: any) => s.kind)).toEqual(["step", "verify"]);
    expect(m.steps[0].recording["ios-iphone"]).toEqual([{ name: "tapOn", body: { text: "Sign in" } }]);
    expect(m.steps[1].recording).toEqual({});
  });

  test("returns null for a v1 list and for junk", () => {
    expect(TM.unifiedDocToMatrix([{ config: {} }, { prompts: [] }])).toBeNull();
    expect(TM.unifiedDocToMatrix("nope")).toBeNull();
    expect(TM.unifiedDocToMatrix(null)).toBeNull();
    expect(TM.unifiedDocToMatrix({ config: {} })).toBeNull(); // has config but no trail/trailhead
  });

  test("surfaces a recording-only platform not declared in config.devices", () => {
    const m = TM.unifiedDocToMatrix({ config: {}, trail: [{ step: "x", recording: { web: [{ tapOn: {} }] } }] });
    expect(m.platforms).toEqual(["web"]);
  });

  test("preserves unknown per-step keys in extra", () => {
    const m = TM.unifiedDocToMatrix({ config: {}, trail: [{ step: "x", skip: { web: "flaky" } }] });
    expect(m.steps[0].extra).toEqual({ skip: { web: "flaky" } });
  });

  test("platform columns: config.devices order first, then recording-only platforms appended", () => {
    const m = TM.unifiedDocToMatrix({
      config: { devices: { a: "D", b: "D" } },
      trail: [{ step: "x", recording: { b: [{ tapOn: {} }], c: [{ tapOn: {} }] } }],
    });
    expect(m.platforms).toEqual(["a", "b", "c"]);
  });

  test("a `prompt:` key supplies the step text (lenient parse)", () => {
    const m = TM.unifiedDocToMatrix({ config: {}, trail: [{ prompt: "do the thing" }] });
    expect(m.steps[0].text).toBe("do the thing");
    expect(m.steps[0].kind).toBe("step");
  });
});

describe("tool body fidelity (scalar / list / empty args)", () => {
  test("a scalar or list tool body survives the round-trip (regression: was coerced to {})", () => {
    const doc = { config: {}, trail: [{ step: "x", recording: { web: [{ wait: 500 }, { swipe: [1, 2, 3] }] } }] };
    const m = TM.unifiedDocToMatrix(doc);
    expect(m.steps[0].recording.web).toEqual([{ name: "wait", body: 500 }, { name: "swipe", body: [1, 2, 3] }]);
    expect(TM.matrixToUnifiedDoc(m)).toEqual(doc);
  });

  test("null and empty-object args both normalize to {} (the runtime's no-args form)", () => {
    const m = TM.unifiedDocToMatrix({ config: {}, trail: [{ step: "x", recording: { web: [{ pressBack: null }, { home: {} }] } }] });
    expect(m.steps[0].recording.web).toEqual([{ name: "pressBack", body: {} }, { name: "home", body: {} }]);
    expect(TM.matrixToUnifiedDoc(m).trail[0].recording.web).toEqual([{ pressBack: {} }, { home: {} }]);
  });
});

describe("sliceSteps", () => {
  const model = TM.unifiedDocToMatrix({
    config: { title: "Checkout", target: "sample", devices: { android: "ANDROID_ONDEVICE_ACCESSIBILITY" } },
    trailhead: { step: "Launch", recording: { android: { launchApp: {} } } },
    trail: [
      { step: "Open cart", recording: { android: [{ tapOn: { text: "Cart" } }] } },
      { step: "Enter address", recording: { android: [{ inputText: { text: "1 Main" } }] } },
      { verify: "Total is visible", skip: { web: "mobile only" } },
      { step: "Pay" },
    ],
  });

  test("keeps exactly one selected step and omits the trailhead", () => {
    const out = TM.matrixToUnifiedDoc(TM.sliceSteps(model, 1, 1));
    expect(out.trailhead).toBeUndefined();
    expect(out.trail).toEqual([{ step: "Enter address", recording: { android: [{ inputText: { text: "1 Main" } }] } }]);
    expect(out.config.target).toBe("sample");
    expect(out.config.title).toContain("(2)");
  });

  test("normalizes either selection order to one contiguous inclusive group", () => {
    const out = TM.matrixToUnifiedDoc(TM.sliceSteps(model, 2, 0));
    expect(out.trail.map((s: any) => s.step || s.verify)).toEqual(["Open cart", "Enter address", "Total is visible"]);
    expect(out.trail[2].skip).toEqual({ web: "mobile only" });
    expect(out.config.title).toContain("(1–3)");
  });
});

describe("logical device legs", () => {
  test("collapses family recordings into concrete configured legs", () => {
    const model = TM.unifiedDocToMatrix({
      config: { devices: { "android-phone": "D", "android-tablet": "D", "ios-phone": "D", "ios-tablet": "D" } },
      trail: [{ step: "x", recording: { android: [{ tapOn: { text: "go" } }], ios: [{ tapOn: { text: "next" } }] } }],
    });
    const legs = TM.logicalLegs(model);
    expect(legs.columns).toEqual(["android-phone", "android-tablet", "ios-phone", "ios-tablet"]);
    expect(legs.columns).not.toContain("android");
    expect(TM.recordingForLeg(model.steps[0].recording, "android-tablet")).toMatchObject({ sourceKey: "android", exact: false });
  });

  test("keeps both a configured family leg and its configured concrete leg", () => {
    const model = TM.unifiedDocToMatrix({
      config: { devices: { ios: "IOS_HOST", "ios-iphone": "IOS_HOST" } },
      trail: [{ step: "x", recording: { ios: [{ tapOn: { text: "family" } }], "ios-iphone": [{ tapOn: { text: "phone" } }] } }],
    });
    expect(TM.logicalLegs(model).columns).toEqual(["ios", "ios-iphone"]);
  });

  test("a specific recording overrides its family without overwriting the source", () => {
    const recording = {
      android: [{ name: "tapOn", body: { text: "family" } }],
      "android-tablet": [{ name: "tapOn", body: { text: "tablet" } }],
    };
    expect(TM.recordingForLeg(recording, "android-phone").tools[0].body.text).toBe("family");
    expect(TM.recordingForLeg(recording, "android-tablet")).toMatchObject({ sourceKey: "android-tablet", exact: true });
    expect(recording.android[0].body.text).toBe("family");
  });

  test("an explicit concrete no-op wins over a populated family recording", () => {
    const resolved = TM.recordingForLeg({ android: [{ name: "tapOn", body: {} }], "android-tablet": [] }, "android-tablet");
    expect(resolved).toMatchObject({ sourceKey: "android-tablet", exact: true, explicitNoop: true, tools: [] });
  });

  test("matches the runtime lineage through intermediate and bare classifiers", () => {
    expect(TM.classifierLineage("android-phone-37")).toEqual([
      "android-phone-37",
      "android-phone",
      "android",
      "37",
      "phone",
      "all",
    ]);
    expect(TM.recordingForLeg({ "android-phone": [{ name: "tapOn", body: {} }] }, "android-phone-37"))
      .toMatchObject({ sourceKey: "android-phone", exact: false });
    expect(TM.recordingForLeg({ phone: [{ name: "tapOn", body: {} }] }, "android-phone"))
      .toMatchObject({ sourceKey: "phone", exact: false });
    expect(TM.recordingForLeg({ phone: [{ name: "tapOn", body: { text: "form factor" } }], "37": [{ name: "tapOn", body: { text: "variant" } }] }, "android-phone-37"))
      .toMatchObject({ sourceKey: "37", tools: [{ name: "tapOn", body: { text: "variant" } }] });
  });

  test("uses the universal recording last and preserves a universal no-op", () => {
    const populated = TM.recordingForLeg({ all: [{ name: "tapOn", body: {} }] }, "ios-iphone");
    expect(populated).toMatchObject({ sourceKey: "all", exact: false });
    const noop = TM.recordingForLeg({ all: [] }, "android-tablet");
    expect(noop).toMatchObject({ sourceKey: "all", exact: false, explicitNoop: true, tools: [] });
  });

  test("keeps named configuration recordings out of other device lookups", () => {
    const devices = {
      ios: { devices: { buyer: { classifier: "android-phone" }, merchant: { classifier: "web-browser" } } },
      "ios-iphone": {},
    };
    const legs = ["ios", "ios-iphone"];
    const recording = { ios: [], android: [], all: [] };
    expect(TM.legCells(recording, legs, legs, devices)).toMatchObject([
      { legs: ["ios"], sourceKey: "ios", exact: true, explicitNoop: true },
      { legs: ["ios-iphone"], sourceKey: "all", exact: false, explicitNoop: true },
    ]);
    expect(TM.recordingForLeg({ android: [], all: [] }, "ios", devices)).toMatchObject({
      sourceKey: "android", exact: false, explicitNoop: true,
    });
  });

  test("keeps the all recording for a configuration whose first device has no classifier", () => {
    const devices = { pair: { devices: { buyer: { driver: "IOS_HOST" } } } };
    expect(TM.recordingForLeg({ all: [] }, "pair", devices)).toMatchObject({
      sourceKey: "all", exact: false, explicitNoop: true,
    });
  });

  test("preserves a recording still used by a named configuration when deleting a device leg", () => {
    const model = TM.unifiedDocToMatrix({
      config: {
        devices: {
          "android-phone": "D",
          pair: { devices: { buyer: { classifier: "android-phone" }, merchant: { classifier: "web-browser" } } },
        },
      },
      trail: [{ step: "x", recording: { android: [{ tapOn: { text: "go" } }] } }],
    });
    const removed = TM.removeLogicalLeg(model, "android-phone");
    expect(removed.steps[0].recording.android).toHaveLength(1);
  });

  test("preserves a recording inherited by a device after deleting a configuration with the same name", () => {
    const model = TM.unifiedDocToMatrix({
      config: {
        devices: {
          ios: { devices: { buyer: { classifier: "ios-iphone" } } },
          "ios-ipad": "D",
        },
      },
      trail: [{ step: "x", recording: { ios: [{ tapOn: { text: "go" } }] } }],
    });
    const removed = TM.removeLogicalLeg(model, "ios");
    expect(removed.config.devices).not.toHaveProperty("ios");
    expect(TM.recordingForLeg(removed.steps[0].recording, "ios-ipad", removed.config.devices))
      .toMatchObject({ sourceKey: "ios", exact: false });
  });

  test("preserves recordings used by a remaining configuration's companion or unclassified member", () => {
    const recording = { "web-browser": [{ tapOn: { text: "go" } }] };
    for (const merchant of [{ classifier: "web-browser" }, { driver: "PLAYWRIGHT_NATIVE" }]) {
      const model = TM.unifiedDocToMatrix({
        config: {
          devices: {
            "web-browser": "D",
            pair: { devices: { buyer: { classifier: "ios-iphone" }, merchant } },
          },
        },
        trail: [{ step: "x", recording }],
      });
      const removed = TM.removeLogicalLeg(model, "web-browser");
      expect(removed.config.devices).not.toHaveProperty("web-browser");
      expect(removed.steps[0].recording["web-browser"]).toHaveLength(1);
    }
  });

  test("groups the legs one family recording covers into a single cell", () => {
    const cells = TM.legCells(
      { android: [{ name: "tapOn", body: { text: "go" } }], ios: [{ name: "tapOn", body: { text: "next" } }] },
      ["android-phone", "android-tablet", "ios-phone", "ios-tablet"],
    );
    expect(cells.map((c: any) => c.legs)).toEqual([["android-phone", "android-tablet"], ["ios-phone", "ios-tablet"]]);
    expect(cells.map((c: any) => c.sourceKey)).toEqual(["android", "ios"]);
    expect(cells[1].tools).toEqual([{ name: "tapOn", body: { text: "next" } }]);
  });

  test("keeps separately authored legs apart even when the calls are identical", () => {
    const same = [{ name: "tapOn", body: { text: "Sign in" } }];
    const cells = TM.legCells({ "android-phone": same, "android-tablet": same }, ["android-phone", "android-tablet"]);
    expect(cells.map((c: any) => c.legs)).toEqual([["android-phone"], ["android-tablet"]]);
  });

  test("splits a family cell where one leg overrides it", () => {
    const cells = TM.legCells(
      { android: [{ name: "tapOn", body: { text: "family" } }], "android-tablet": [{ name: "tapOn", body: { text: "tablet" } }] },
      ["android-phone", "android-tablet", "android-tv"],
    );
    expect(cells.map((c: any) => c.legs)).toEqual([["android-phone"], ["android-tablet"], ["android-tv"]]);
    expect(cells.map((c: any) => c.sourceKey)).toEqual(["android", "android-tablet", "android"]);
  });

  test("reports a merged cell as inexact when any leg it covers is a fallback", () => {
    const cells = TM.legCells({ android: [{ name: "tapOn", body: { text: "go" } }] }, ["android", "android-phone"]);
    expect(cells.map((c: any) => c.legs)).toEqual([["android", "android-phone"]]);
    expect(cells[0].exact).toBe(false);
  });

  test("does not merge when the declared column order separates the legs sharing a recording", () => {
    const cells = TM.legCells(
      { android: [{ name: "tapOn", body: { text: "go" } }], "ios-iphone": [{ name: "tapOn", body: { text: "next" } }] },
      ["android-phone", "ios-iphone", "android-tablet"],
    );
    expect(cells.map((c: any) => c.legs)).toEqual([["android-phone"], ["ios-iphone"], ["android-tablet"]]);
    expect(cells.map((c: any) => c.sourceKey)).toEqual(["android", "ios-iphone", "android"]);
  });

  test("does not merge when a leg outside the visible columns shares the recording", () => {
    const recording = { android: [{ name: "tapOn", body: { text: "go" } }] };
    const visible = ["android-phone", "android-tablet"];
    expect(TM.legCells(recording, visible, visible.concat(["android-tv"])).map((c: any) => c.legs))
      .toEqual([["android-phone"], ["android-tablet"]]);
    expect(TM.legCells(recording, visible, visible).map((c: any) => c.legs)).toEqual([visible]);
  });

  test("never merges legs with nothing recorded", () => {
    const cells = TM.legCells({}, ["android-phone", "android-tablet"]);
    expect(cells.map((c: any) => c.legs)).toEqual([["android-phone"], ["android-tablet"]]);
    expect(cells.every((c: any) => c.sourceKey === null)).toBe(true);
  });

  test("groups every leg a universal recording covers, no-op included", () => {
    expect(TM.legCells({ all: [{ name: "tapOn", body: {} }] }, ["android-phone", "ios-iphone"])[0].legs)
      .toEqual(["android-phone", "ios-iphone"]);
    const noop = TM.legCells({ all: [] }, ["android-phone", "ios-iphone"]);
    expect(noop.length).toBe(1);
    expect(noop[0]).toMatchObject({ sourceKey: "all", explicitNoop: true, tools: [] });
  });

  test("keeps a recording-only family when there is no concrete leg", () => {
    const model = TM.unifiedDocToMatrix({ config: {}, trail: [{ step: "x", recording: { web: [{ tapOn: {} }] } }] });
    expect(TM.logicalLegs(model).columns).toEqual(["web"]);
  });

  test("removes an unshared fallback recording with its final concrete leg", () => {
    const model = TM.unifiedDocToMatrix({
      config: { devices: { "android-phone": "D" } },
      trail: [{ step: "x", recording: { android: [{ tapOn: { text: "go" } }] } }],
    });
    const removed = TM.removeLogicalLeg(model, "android-phone");
    expect(TM.logicalLegs(removed).columns).toEqual([]);
    expect(removed.steps[0].recording).toEqual({});
  });

  test("keeps a shared fallback recording for a remaining concrete leg", () => {
    const model = TM.unifiedDocToMatrix({
      config: { devices: { "android-phone": "D", "android-tablet": "D" } },
      trail: [{ step: "x", recording: { android: [{ tapOn: { text: "go" } }] } }],
    });
    const removed = TM.removeLogicalLeg(model, "android-phone");
    expect(TM.logicalLegs(removed).columns).toEqual(["android-tablet"]);
    expect(removed.steps[0].recording.android).toHaveLength(1);
    expect(TM.recordingForLeg(removed.steps[0].recording, "android-tablet")).toMatchObject({ sourceKey: "android" });
  });

  test("keeps a configured family recording when a concrete sibling still uses it", () => {
    const model = TM.unifiedDocToMatrix({
      config: { devices: { ios: "D", "ios-iphone": "D" } },
      trail: [{ step: "x", recording: { ios: [{ tapOn: { text: "go" } }] } }],
    });
    const removed = TM.removeLogicalLeg(model, "ios");
    expect(TM.logicalLegs(removed).columns).toEqual(["ios-iphone"]);
    expect(TM.recordingForLeg(removed.steps[0].recording, "ios-iphone")).toMatchObject({ sourceKey: "ios" });
  });

  test("caps the visible matrix at six and reports every omitted or invalid classifier", () => {
    const devices: Record<string, string> = {};
    for (let i = 1; i <= 8; i++) devices[`device-${i}`] = "D";
    devices["bad classifier"] = "D";
    const model = TM.unifiedDocToMatrix({ config: { devices }, trail: [{ step: "x" }] });
    const legs = TM.logicalLegs(model);
    expect(legs.columns).toHaveLength(6);
    expect(legs.overflow).toEqual(["device-7", "device-8"]);
    expect(legs.warnings.join(" ")).toContain("Unsupported device classifier");
    expect(legs.warnings.join(" ")).toContain("2 device legs");
  });
});

describe("round-trip: matrixToUnifiedDoc(unifiedDocToMatrix(doc)) is semantically identity", () => {
  const cases: Record<string, any> = {
    "trailhead + steps + multi-platform": {
      config: { title: "T", devices: { "android-phone": "ANDROID_ONDEVICE_ACCESSIBILITY", web: "PLAYWRIGHT_NATIVE" } },
      trailhead: { step: "Launch", recording: { "android-phone": { launchApp: { appId: "a" } } } },
      trail: [
        { step: "One", recording: { "android-phone": [{ tapOn: { text: "1" } }, { inputText: { text: "hi" } }], web: [{ tapOn: { text: "1" } }] } },
        { verify: "Two" },
        { step: "Three", recording: { web: [{ scroll: {} }] } },
      ],
    },
    "no trailhead": {
      config: { title: "N", devices: { web: "PLAYWRIGHT_NATIVE" } },
      trail: [{ step: "solo", recording: { web: [{ tapOn: { text: "go" } }] } }],
    },
    "step with extra key": {
      config: { devices: { web: "PLAYWRIGHT_NATIVE" } },
      trail: [{ step: "x", skip: { web: "why" }, recording: { web: [{ tapOn: {} }] } }],
    },
  };
  for (const [name, doc] of Object.entries(cases)) {
    test(name, () => {
      const out = TM.matrixToUnifiedDoc(TM.unifiedDocToMatrix(doc));
      expect(out).toEqual(doc);
    });
  }

  test("a verify step round-trips as `verify:`, not `step:`", () => {
    const doc = { config: {}, trail: [{ verify: "it worked" }] };
    const out = TM.matrixToUnifiedDoc(TM.unifiedDocToMatrix(doc));
    expect(out.trail[0]).toEqual({ verify: "it worked" });
    expect("step" in out.trail[0]).toBe(false);
  });

  test("an empty recording never emits a `recording:` key", () => {
    const out = TM.matrixToUnifiedDoc(TM.unifiedDocToMatrix({ config: {}, trail: [{ step: "x" }] }));
    expect("recording" in out.trail[0]).toBe(false);
  });

  test("an explicit `classifier: []` no-op survives the round-trip (regression: was dropped on save)", () => {
    // `android-tablet: []` means "author deliberately recorded nothing for this device class" —
    // distinct from an absent key, which can fall back to a broader family recording (`android:`)
    // at closest-wins resolution time. Dropping it on save would make tablets replay tools that
    // were intentionally suppressed.
    const doc = {
      config: { devices: { android: "ANDROID_ONDEVICE_ACCESSIBILITY", "android-tablet": "ANDROID_ONDEVICE_ACCESSIBILITY" } },
      trail: [{ step: "x", recording: { android: [{ tapOn: { text: "go" } }], "android-tablet": [] } }],
    };
    const out = TM.matrixToUnifiedDoc(TM.unifiedDocToMatrix(doc));
    expect(out).toEqual(doc);
    expect(out.trail[0].recording["android-tablet"]).toEqual([]);
    // ...while a platform that was never recorded for the step stays absent.
    expect("web" in out.trail[0].recording).toBe(false);
  });

  test("`recordable: false` is dropped when the step gains tools (the pair is a parser-rejected contradiction)", () => {
    // The Kotlin parser hard-rejects `recordable: false` alongside a non-empty recording, and saves
    // aren't validated server-side — so the serializer must resolve the conflict in favor of the
    // recording the user just added.
    const m = TM.unifiedDocToMatrix({ config: {}, trail: [{ step: "x", recordable: false }] });
    m.steps[0].recording.web = [{ name: "tapOn", body: { text: "go" } }];
    m.platforms.push("web");
    const out = TM.matrixToUnifiedDoc(m);
    expect("recordable" in out.trail[0]).toBe(false);
    expect(out.trail[0].recording.web).toEqual([{ tapOn: { text: "go" } }]);
    // ...but `recordable: false` with only explicit no-op recordings is valid and round-trips.
    const noop = TM.unifiedDocToMatrix({ config: {}, trail: [{ step: "y", recordable: false, recording: { web: [] } }] });
    expect(TM.matrixToUnifiedDoc(noop).trail[0].recordable).toBe(false);
  });

  test("a trailhead never emits an empty classifier (its classifier must be exactly one tool map)", () => {
    const m = TM.unifiedDocToMatrix({
      config: { devices: { web: "PLAYWRIGHT_NATIVE" } },
      trailhead: { step: "launch" },
      trail: [{ step: "x" }],
    });
    m.trailhead.recording.web = [];
    const out = TM.matrixToUnifiedDoc(m);
    expect("recording" in out.trailhead).toBe(false);
  });
});

// ── E2E against real on-disk unified trail files ─────────────────────────────────────────────────
// Walks the repo's trails/ tree, parses each .trail.yaml with Bun's built-in YAML, and for every
// UNIFIED file asserts the FULL model is stable across a doc->model->doc->model round-trip. Unlike a
// count-only check, comparing the two models proves no config key, step, per-step `extra`, tool name,
// or tool body is lost or mangled. This is the model exercised against production data.
describe("E2E: real trails/ tree", () => {
  // Resolve the checkout root by its `.git` marker (a dir in a normal clone, a FILE in a git
  // worktree) — NOT the first ancestor with a trails/ dir, because a nested module can have its own
  // trails/ dir of legacy fixtures (no unified files) that would silently match nothing.
  const repoRoot = (() => {
    let d = import.meta.dir;
    for (let i = 0; i < 20; i++) {
      if (existsSync(join(d, ".git")) && existsSync(join(d, "trails"))) return d;
      d = join(d, "..");
    }
    return null;
  })();

  const isUnifiedDoc = (doc: any) =>
    doc && typeof doc === "object" && !Array.isArray(doc) && (Array.isArray(doc.trail) || doc.trailhead);

  const yamlFiles: string[] = [];
  const walk = (dir: string, depth: number) => {
    if (depth > 12) return;
    for (const e of readdirSync(dir, { withFileTypes: true })) {
      if (e.name.startsWith(".")) continue;
      const p = join(dir, e.name);
      if (e.isDirectory()) walk(p, depth + 1);
      else if (e.name.endsWith(".trail.yaml")) yamlFiles.push(p);
    }
  };
  if (repoRoot) walk(join(repoRoot, "trails"), 0);

  test("found trail files to exercise", () => {
    expect(repoRoot).not.toBeNull();
    expect(yamlFiles.length).toBeGreaterThan(0);
  });

  test("every unified file round-trips with full model fidelity", () => {
    let unifiedCount = 0;
    for (const f of yamlFiles) {
      let doc: any;
      try { doc = (Bun as any).YAML.parse(readFileSync(f, "utf8")); } catch { continue; }
      if (!isUnifiedDoc(doc)) continue;
      const m1 = TM.unifiedDocToMatrix(doc);
      expect(m1, `lower ${f}`).not.toBeNull();
      const m2 = TM.unifiedDocToMatrix(TM.matrixToUnifiedDoc(m1));
      // Full structural equality: catches any dropped/mangled config, step, extra, tool name or body.
      expect(m2, `full round-trip fidelity for ${f}`).toEqual(m1);
      unifiedCount++;
    }
    // The tree is known to contain unified trails; guard against the filter silently matching none.
    expect(unifiedCount).toBeGreaterThan(0);
    console.log(`[trail-model E2E] exercised ${unifiedCount} unified files of ${yamlFiles.length} total`);
  });
});

describe("config labels", () => {
  const dump = (doc: any) => Bun.YAML.stringify(doc, null, 2);

  test("a save writes each label on one line, in the form trailblaze check requires", () => {
    const doc = {
      config: {
        id: "x",
        tags: ["smoke"],
        labels: [{ type: "job", name: "payments.take-payment" }],
        generatedLabels: [
          { type: "journey", name: "checkout", survey: "journeys/checkout", reasoning: "Reached the checkpoint." },
        ],
        context: "Card entry",
      },
      trail: [{ step: "Open the app" }],
    };
    const text = TM.dumpUnifiedDoc(doc, dump);
    expect(text).toContain(
      "  labels:\n    - { type: job, name: payments.take-payment }\n" +
        "  generatedLabels:\n    - { type: journey, name: checkout, survey: journeys/checkout, reasoning: Reached the checkpoint. }\n" +
        "  context: Card entry",
    );
    expect(Bun.YAML.parse(text)).toEqual(doc);
  });

  test("an empty list stays an empty list", () => {
    const doc = { config: { id: "x", labels: [] }, trail: [{ step: "Open" }] };
    const text = TM.dumpUnifiedDoc(doc, dump);
    expect(text).toContain("  labels: []");
    expect(Bun.YAML.parse(text)).toEqual(doc);
  });

  // The same cases TrailLabelYamlTest asserts of the Kotlin emitter: the two must quote identically.
  test("quotes exactly what the CLI's emitter quotes", () => {
    const quoted = ["001", "2026-11-03", "1e3", "0x1F", ".5", "+1", ".inf", ".NaN", "3ds", "Null", "yes"];
    quoted.forEach((n) => expect(TM.renderLabelEntry({ type: "t", name: n })).toBe(`{ type: t, name: "${n}" }`));
    const plain = ["checkout", "v1.2", "payments.take-payment", "a/b", "card 2", "_private", ".hidden"];
    plain.forEach((n) => expect(TM.renderLabelEntry({ type: "t", name: n })).toBe(`{ type: t, name: ${n} }`));
    expect(TM.renderLabelEntry({ type: "t", name: "Declined: no\u0001\"x\"" })).toBe('{ type: t, name: "Declined: no\\u0001\\"x\\"" }');
  });

  test("a list holding a typed value (a Date, a number) is left to the dumper, not stringified", () => {
    const doc = { config: { id: "x", labels: [{ type: "job", name: 1 }] }, trail: [{ step: "Open" }] };
    expect(TM.dumpUnifiedDoc(doc, dump)).toBe(dump(doc));
  });

  test("a flow-style dumper falls back to its own output, never a placeholder", () => {
    const flow = (d: any) => Bun.YAML.stringify(d);
    const doc = { config: { id: "x", labels: [{ type: "job", name: "x" }] }, trail: [{ step: "Open" }] };
    expect(TM.dumpUnifiedDoc(doc, flow)).toBe(flow(doc));
  });

  test("label fields come from the untyped load, so 001 and dates stay the strings written", () => {
    const typed = { config: { id: 7, labels: [{ type: "job", name: 1 }], generatedLabels: [{ type: "d", name: new Date(0), survey: "s" }] } };
    const raw = { config: { id: "7", labels: [{ type: "job", name: "001" }], generatedLabels: [{ type: "d", name: "2026-11-03", survey: "s" }] } };
    const merged = TM.withSourceLabels(typed, raw);
    expect(merged.config.labels).toEqual([{ type: "job", name: "001" }]);
    expect(merged.config.generatedLabels).toEqual([{ type: "d", name: "2026-11-03", survey: "s" }]);
    expect(merged.config.id).toBe(7);
    const fakeJsyaml = { FAILSAFE_SCHEMA: {}, load: (_: string, o?: any) => (o ? raw : typed) };
    expect(TM.loadUnifiedDoc("ignored", fakeJsyaml).config.labels).toEqual([{ type: "job", name: "001" }]);
  });

  test("an explicit null stays null; the untyped load's \"null\" spelling is not taken", () => {
    const typed = { config: { labels: [{ type: "job", name: "checkout", survey: null, reasoning: null }] } };
    const raw = { config: { labels: [{ type: "job", name: "checkout", survey: "null", reasoning: "~" }] } };
    expect(TM.withSourceLabels(typed, raw)).toBe(typed);
  });

  test("when and except are written as one-line lists, after name, and read back", () => {
    const label = { type: "feature", name: "second-screen", when: ["lab-pair", "no"], except: ["lab-pair.buyer"], reasoning: "Pair only." };
    expect(TM.renderLabelEntry(label)).toBe(
      '{ type: feature, name: second-screen, when: [lab-pair, "no"], except: [lab-pair.buyer], reasoning: Pair only. }',
    );
    const doc = { config: { id: "x", labels: [label] }, trail: [{ step: "Open" }] };
    expect(Bun.YAML.parse(TM.dumpUnifiedDoc(doc, dump))).toEqual(doc);
  });

  test("a label with a field this editor doesn't know is left to the dumper, so the field is kept", () => {
    const doc = { config: { id: "x", labels: [{ type: "job", name: "x", future: "kept" }] }, trail: [{ step: "Open" }] };
    expect(TM.dumpUnifiedDoc(doc, dump)).toBe(dump(doc));
  });

  test("device lists come from the untyped load, so a typed item stays the string written", () => {
    const typed = { config: { labels: [{ type: "t", name: "n", when: [2026, "ios"] }] } };
    const raw = { config: { labels: [{ type: "t", name: "n", when: ["2026", "ios"] }] } };
    expect(TM.withSourceLabels(typed, raw).config.labels).toEqual([{ type: "t", name: "n", when: ["2026", "ios"] }]);
  });

  test("labels of an unexpected shape are left to the dumper", () => {
    const doc = { config: { id: "x", labels: ["bare-string"] }, trail: [{ step: "Open" }] };
    expect(TM.dumpUnifiedDoc(doc, dump)).toBe(dump(doc));
  });
});
