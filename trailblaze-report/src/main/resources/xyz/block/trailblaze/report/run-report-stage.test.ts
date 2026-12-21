import { describe, expect, test } from "bun:test";
import { parseDeviceClockSync } from "./device-clock-sync";
import { buildEventStream, collectStreamAttachmentRefs, stageMarkOf } from "./run-report-events";

const fixtures = require("./session-events-parity-fixtures.json") as {
  stages: Array<{ name: string; data: unknown; mark: StageMark | null }>;
  stageEncodings: Array<{
    name: string;
    data: Record<string, unknown>;
    mark: StageMark;
    encoded: Record<string, unknown>;
  }>;
  safePaths: Array<{ path: string; safe: boolean }>;
};

// Expected fixture refs omit absent labels; the TS detector returns label: null.
function normalized(mark: StageMark | null): StageMark | null {
  if (!mark) return null;
  return {
    ...mark,
    attachment: mark.attachment ? { ...mark.attachment, label: mark.attachment.label ?? null } : null,
  };
}

const image = { $attachment: true, path: "attachments/frame.png", mimeType: "image/png", sizeBytes: 12 };
const imageRef = { path: image.path, mimeType: image.mimeType, sizeBytes: image.sizeBytes, label: null };
const data = { kind: "frame", $stage: { slot: "preview", attachment: image } };
const cleared = { kind: "reset", $stage: { slot: "preview", attachment: null, note: "cleared" } };
const line = (timeMs: number, payload: unknown, envelope: Record<string, unknown> = {}) =>
  JSON.stringify({ timeMs, data: payload, ...envelope });

// This is an actual formatter: a summary row intentionally omits the detailed payloads.
const summaryFormatter: EventStreamFormatter = {
  id: "media-summary",
  streams: ["media", "media.*"],
  format: () => [{ label: "Media changed" }],
};

const sync = parseDeviceClockSync(JSON.stringify({
  startDeviceId: "phone-id",
  devices: [
    { deviceId: "phone-id", deviceName: "phone", samples: [{ hostBeforeMs: 1000, hostAfterMs: 1010, deviceMs: 6005 }] },
    { deviceId: "tablet-id", deviceName: "tablet", samples: [{ hostBeforeMs: 1000, hostAfterMs: 1010, deviceMs: 10005 }] },
    { deviceId: "offline-id", deviceName: "offline", samples: [] },
  ],
}));

describe("stage shared parity", () => {
  test("both shared sections contain cases", () => {
    expect(fixtures.stages.length).toBeGreaterThan(0);
    expect(fixtures.stageEncodings.length).toBeGreaterThan(0);
  });

  for (const fixture of fixtures.stages) {
    test(`decode: ${fixture.name}`, () => {
      expect(stageMarkOf(fixture.data)).toEqual(normalized(fixture.mark));
    });
  }

  for (const fixture of fixtures.stageEncodings) {
    test(`encode: ${fixture.name}`, () => {
      const original = structuredClone(fixture.data);
      const encoded: Record<string, unknown> = {
        ...fixture.data,
        $stage: {
          ...fixture.mark,
          attachment: fixture.mark.attachment ? { $attachment: true, ...fixture.mark.attachment } : null,
        },
      };
      expect(encoded).toEqual(fixture.encoded);
      expect(stageMarkOf(encoded)).toEqual(normalized(fixture.mark));
      expect(fixture.data).toEqual(original);
      for (const [key, value] of Object.entries(original)) {
        if (key !== "$stage") expect(encoded[key]).toEqual(value);
      }
    });
  }

  test("an inherited marker does not opt a data object into the stage", () => {
    expect(stageMarkOf(Object.create({ $stage: data.$stage }))).toBeNull();
    expect(stageMarkOf({ ...data })).toEqual({ slot: "preview", attachment: imageRef });
    expect(stageMarkOf({ $stage: Object.create({ slot: "preview", attachment: null }) })).toBeNull();
  });
});

describe("stage extraction from event streams", () => {
  test("marks survive a formatter combining rows and suppressing raw payloads", () => {
    const stream = buildEventStream("media.ndjson", [line(10, data), line(20, cleared)], [summaryFormatter])!;
    expect(stream.rows).toHaveLength(1);
    expect(stream.rows![0].raw ?? []).toEqual([]);
    expect(stream.events).toEqual([]);
    expect(stream.stage).toEqual([
      { slot: "preview", attachment: imageRef, t: 10, index: 0 },
      { slot: "preview", attachment: null, note: "cleared", t: 20, index: 1 },
    ]);
  });

  test("a normalization hook can add marks before row formatting without replacing domain fields", () => {
    const formatter: EventStreamFormatter = {
      ...summaryFormatter,
      normalizeEntry: (entry) => ({
        ...entry,
        data: { ...entry.data, $stage: { slot: "preview", attachment: entry.data.media } },
        stageOpenLabel: "Open frame",
        stageObserved: true,
      }),
      format: (entries) => entries.map((entry) => ({ t: entry.t, label: entry.data.kind, raw: [entry.data] })),
    };
    const payload = { kind: "frame", media: image, details: { sequence: 3 } };
    const stream = buildEventStream("media.ndjson", [line(6100, payload, { clock: "device" })], [formatter], undefined, sync)!;
    expect(stream.stage).toEqual([
      { slot: "preview", attachment: imageRef, t: 1100, index: 0, openLabel: "Open frame", observed: true },
    ]);
    expect(stream.rows![0].t).toBe(1100);
    expect(stream.rows![0].raw).toEqual([{ ...payload, $stage: { slot: "preview", attachment: image } }]);
  });

  test("a failed normalization hook falls back to the original mark and data for that occurrence", () => {
    const formatter: EventStreamFormatter = {
      ...summaryFormatter,
      normalizeEntry(entry) {
        if (entry.data.kind === "frame") throw new Error("Unavailable upgrade");
        return { ...entry, data: { ...entry.data, $stage: cleared.$stage } };
      },
      format: (entries) => entries.map((entry) => ({ t: entry.t, label: entry.data.kind, raw: [entry.data] })),
    };
    const stream = buildEventStream("media.ndjson", [line(10, data), line(20, { kind: "reset" })], [formatter])!;
    expect(stream.stage).toEqual([
      { slot: "preview", attachment: imageRef, t: 10, index: 0 },
      { slot: "preview", attachment: null, note: "cleared", t: 20, index: 1 },
    ]);
    expect(stream.rows![0].raw).toEqual([data]);
  });

  test("a failed row formatter keeps the original event and extracted mark", () => {
    const formatter: EventStreamFormatter = {
      ...summaryFormatter,
      format() { throw new Error("Unavailable summary"); },
    };
    const stream = buildEventStream("media.ndjson", [line(10, data)], [formatter])!;
    expect(stream.rows).toBeUndefined();
    expect(stream.events).toEqual([{ t: 10, d: JSON.stringify(data) }]);
    expect(stream.stage).toEqual([{ slot: "preview", attachment: imageRef, t: 10, index: 0 }]);
  });

  test("own-row events also retain their marks", () => {
    const stream = buildEventStream("media.ndjson", [line(10, data, { row: { label: "Frame" } })])!;
    expect(stream.rows![0].raw).toEqual([data]);
    expect(stream.events).toEqual([]);
    expect(stream.stage).toEqual([{ slot: "preview", attachment: imageRef, t: 10, index: 0 }]);
  });

  test("only the top-level opt-in marks a stage, not ordinary or nested attachments", () => {
    const ordinary = { media: image, nested: { $stage: data.$stage } };
    const stream = buildEventStream("media.ndjson", [line(10, ordinary)])!;
    expect(stream.stage).toBeUndefined();
    expect(JSON.parse(stream.events[0].d)).toEqual(ordinary);
    expect(collectStreamAttachmentRefs([stream])).toEqual([imageRef, imageRef]);
  });

  test("equal slot names stay on their own streams", () => {
    const streams = [
      buildEventStream("media.phone.ndjson", [line(10, data)])!,
      buildEventStream("media.tablet.ndjson", [line(20, cleared)])!,
    ];
    expect(streams.map((stream) => ({ name: stream.name, stage: stream.stage }))).toEqual([
      { name: "media.phone", stage: [{ slot: "preview", attachment: imageRef, t: 10, index: 0 }] },
      { name: "media.tablet", stage: [{ slot: "preview", attachment: null, note: "cleared", t: 20, index: 0 }] },
    ]);
  });

  test("tied and duplicate occurrences retain decoded-source indices and source order", () => {
    const duplicate = line(7, data);
    const stream = buildEventStream("media.ndjson", [
      duplicate,
      line(99, { kind: "other" }),
      duplicate,
      line(7, cleared),
      line(3, data),
    ], [summaryFormatter])!;
    expect(stream.stage).toEqual([
      { slot: "preview", attachment: imageRef, t: 7, index: 0 },
      { slot: "preview", attachment: imageRef, t: 7, index: 2 },
      { slot: "preview", attachment: null, note: "cleared", t: 7, index: 3 },
      { slot: "preview", attachment: imageRef, t: 3, index: 4 },
    ]);
  });

  for (const fixture of fixtures.safePaths.filter((fixture) => !fixture.safe)) {
    test(`an unsafe path is not a stage occurrence: ${JSON.stringify(fixture.path)}`, () => {
      const payload = { $stage: { slot: "preview", attachment: { ...image, path: fixture.path } } };
      expect(stageMarkOf(payload)).not.toBeNull();
      const stream = buildEventStream("media.ndjson", [line(10, payload)])!;
      expect(stream.stage).toBeUndefined();
      expect(JSON.parse(stream.events[0].d)).toEqual(payload);
    });
  }

  test("a missing attachment path is malformed, not a clear", () => {
    const { path: _path, ...noPath } = image;
    const payload = { $stage: { slot: "preview", attachment: noPath } };
    expect(stageMarkOf(payload)).toBeNull();
    const stream = buildEventStream("media.ndjson", [line(10, payload)])!;
    expect(stream.stage).toBeUndefined();
    expect(JSON.parse(stream.events[0].d)).toEqual(payload);
  });

  test("stream extraction leaves byte availability to the attachment resolver", () => {
    const payload = { $stage: { slot: "preview", attachment: { ...image, path: "attachments/unavailable.png" } } };
    const stream = buildEventStream("media.ndjson", [line(10, payload)])!;
    expect(stream.stage).toEqual([
      { slot: "preview", attachment: { ...imageRef, path: "attachments/unavailable.png" }, t: 10, index: 0 },
    ]);
  });

  test("attachment collection includes stage-only refs after payload suppression and preserves duplicates", () => {
    const stream = buildEventStream("media.ndjson", [line(10, data), line(10, data), line(20, cleared)], [summaryFormatter])!;
    expect(stream.events).toEqual([]);
    expect(stream.rows![0].raw ?? []).toEqual([]);
    expect(collectStreamAttachmentRefs([stream])).toEqual([imageRef, imageRef]);
    const clearOnly = buildEventStream("media.ndjson", [line(20, cleared)], [summaryFormatter])!;
    expect(collectStreamAttachmentRefs([clearOnly])).toEqual([]);
  });
});

describe("stage occurrence clocks", () => {
  test("host timestamps stay unchanged, including zero, while measured device stamps convert", () => {
    expect(sync).not.toBeNull();
    const stream = buildEventStream("media.phone.ndjson", [
      line(0, data),
      line(1200, data),
      line(6100, data, { clock: "device" }),
      line(10100, data, { clock: "device", clockStream: "media.tablet" }),
    ], [], undefined, sync)!;
    expect(stream.stage!.map(({ t, index }) => ({ t, index }))).toEqual([
      { t: 0, index: 0 }, { t: 1200, index: 1 }, { t: 1100, index: 2 }, { t: 1100, index: 3 },
    ]);
    expect(stream.events.map(({ t, clock }) => ({ t, clock }))).toEqual([
      { t: 0, clock: undefined }, { t: 1200, clock: undefined },
      { t: 1100, clock: undefined }, { t: 1100, clock: undefined },
    ]);
  });

  test("device stamps without their own measurements never borrow another device's clock", () => {
    const lines = [line(6100, data, { clock: "device" })];
    const missingSync = buildEventStream("media.ndjson", lines)!;
    const missingTrack = buildEventStream("media.offline.ndjson", lines, [], undefined, sync)!;
    const explicitTrack = buildEventStream("media.phone.ndjson", [
      line(6100, data, { clock: "device", clockStream: "media.offline" }),
    ], [], undefined, sync)!;
    for (const stream of [missingSync, missingTrack, explicitTrack]) {
      expect(stream.stage).toBeUndefined();
      expect(stream.events).toEqual([{ t: 6100, clock: "device", d: JSON.stringify(data) }]);
    }
  });

  test("an absent timestamp stays absent even when another event supplies a host time", () => {
    const stream = buildEventStream("media.ndjson", [JSON.stringify(data), line(10, cleared)])!;
    expect(stream.events[0].t).toBeNull();
    expect(stream.stage).toEqual([{ slot: "preview", attachment: null, note: "cleared", t: 10, index: 1 }]);
  });

  test("a normalization hook cannot invent or replace source clocks and indices", () => {
    const formatter: EventStreamFormatter = {
      ...summaryFormatter,
      normalizeEntry: (entry) => ({ ...entry, t: 777, clock: undefined, data }),
      format() { return []; },
    };
    const stream = buildEventStream("media.ndjson", [
      JSON.stringify({ kind: "unstamped" }),
      line(6100, { kind: "offline" }, { clock: "device" }),
      line(10, { kind: "host" }),
    ], [formatter])!;
    expect(stream.stage).toEqual([{ slot: "preview", attachment: imageRef, t: 10, index: 2 }]);
    expect(stream.events).toEqual([
      { t: null, d: JSON.stringify(data) },
      { t: 6100, clock: "device", d: JSON.stringify(data) },
      { t: 10, d: JSON.stringify(data) },
    ]);
  });
});
