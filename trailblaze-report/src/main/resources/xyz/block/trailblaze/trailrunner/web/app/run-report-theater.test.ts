import { afterEach, beforeEach, describe, expect, spyOn, test } from 'bun:test';
import { Window } from 'happy-dom';
import { buildEventStream } from '../../../report/run-report-events';
import type { ReportTabHost, ReportTabMount } from './run-report-tab-host';
import { mountTheater, cleanMark, containIn, deviceWords, litScreenIn, litSpan, markPlacer, mirrorDue, mirrorKey, mirroredDevice, modalOpen, moveKeyframes, moveWords, openingAt, poseMove, poseWords, screenInRecording, screenShown, swipeSvg, theaterLayout, zoomOnto } from './run-report-theater';
import { extractTrace, slimTraceForShare } from './run-report-extract';
import { conditionalLogs, conditionalYaml, helperLogs, helperYaml, variantLogs, variantYaml } from '../../../../../../../../test/resources/executed-steps';
import type { TheaterMark, TheaterPose } from './run-report-theater-model';

const swipe = (over: Record<string, unknown> = {}): TheaterMark =>
  ({ kind: 'swipe', t: 0, x: 10, y: 20, x2: 30, y2: 40, dw: 100, dh: 200, ok: true, ...over }) as TheaterMark;

describe('layout selection', () => {
  test.each(['stage', 'grid'] as const)('opening in %s and choosing it again do not notify', (initial) => {
    const changes: string[] = [];
    const state = { layout: initial };
    const layout = theaterLayout({ state, onLayoutChange: (next) => changes.push(next) }, true);
    expect(layout.isGrid()).toBe(initial === 'grid');
    expect(changes).toEqual([]);
    expect(layout.select(initial)).toBe(false);
    expect(changes).toEqual([]);
  });

  test('each real change notifies once, after the new layout is accepted and stored', () => {
    const state: Record<string, unknown> = { layout: 'grid' };
    const changes: Array<{ next: string; saved: unknown; grid: boolean }> = [];
    const layout = theaterLayout({ state, onLayoutChange: (next) => {
      changes.push({ next, saved: state.layout, grid: layout.isGrid() });
    } }, true);
    expect(layout.select('stage')).toBe(true);
    expect(changes).toEqual([{ next: 'stage', saved: 'stage', grid: false }]);
    expect(layout.select('stage')).toBe(false);
    expect(changes).toHaveLength(1);
    expect(layout.select('grid')).toBe(true);
    expect(changes).toEqual([
      { next: 'stage', saved: 'stage', grid: false },
      { next: 'grid', saved: 'grid', grid: true },
    ]);
    expect(layout.select('grid')).toBe(false);
    expect(changes).toHaveLength(2);
  });

  test('a host without a callback still defaults to Stage and can change both ways', () => {
    const state: Record<string, unknown> = {};
    const layout = theaterLayout({ state }, true);
    expect(layout.isGrid()).toBe(false);
    expect(state.layout).toBeUndefined();
    expect(layout.select('grid')).toBe(true);
    expect(layout.isGrid()).toBe(true);
    expect(state.layout).toBe('grid');
    expect(layout.select('stage')).toBe(true);
    expect(layout.isGrid()).toBe(false);
    expect(state.layout).toBe('stage');
  });

  test.each([undefined, 'stage', 'grid'] as const)('a single device ignores layout changes with saved layout %s', (initial) => {
    const state = { layout: initial };
    const changes: string[] = [];
    const layout = theaterLayout({ state, onLayoutChange: (next) => changes.push(next) }, false);
    expect(layout.isGrid()).toBe(false);
    expect(layout.select('grid')).toBe(false);
    expect(layout.select('stage')).toBe(false);
    expect(state.layout).toBe(initial);
    expect(changes).toEqual([]);
  });
});

describe('opening position', () => {
  test('an explicit navigation always wins, even when it equals where the reader left off', () => {
    expect(openingAt(true, 5000, 5000)).toBe(5000);
    expect(openingAt(true, 1000, 9000)).toBe(1000);
  });

  test('a plain re-render keeps the saved playhead over the route', () => {
    expect(openingAt(false, 1000, 9000)).toBe(9000);
    expect(openingAt(undefined, 1000, 9000)).toBe(9000);
  });

  test('with nothing saved the route is used, else the start', () => {
    expect(openingAt(false, 1000, undefined)).toBe(1000);
    expect(openingAt(true, null, 9000)).toBe(9000);
    expect(openingAt(undefined, null, undefined)).toBe(0);
  });
});

describe('marks drawn into markup', () => {
  test('a swipe with numeric coordinates keeps them, coerced to numbers', () => {
    const clean = cleanMark(swipe({ x: '10', y: 20.5 }))!;
    expect(clean.x).toBe(10);
    expect(clean.y).toBe(20.5);
    expect(swipeSvg(clean)).toContain('x1="10" y1="20.5" x2="30" y2="40"');
  });

  test('a coordinate that is not a finite number drops the mark', () => {
    for (const bad of ['1" onload="alert(1)', '', ' ', NaN, Infinity, null, undefined, true, {}]) {
      for (const key of ['x', 'y', 'x2', 'y2', 'dw', 'dh']) {
        expect(cleanMark(swipe({ [key]: bad }))).toBeNull();
      }
    }
  });

  test('a screen with no area drops the mark', () => {
    expect(cleanMark(swipe({ dw: 0 }))).toBeNull();
    expect(cleanMark(swipe({ dh: -5 }))).toBeNull();
  });

  test('a tap needs no end point', () => {
    const tap = { kind: 'tap', t: 0, x: 1, y: 2, dw: 3, dh: 4, ok: true } as TheaterMark;
    expect(cleanMark(tap)).toEqual(tap);
  });

  test('a check keeps the element it found when the box is four numbers with area, else just its point', () => {
    const check = (box: unknown) => ({ kind: 'check', t: 0, x: 50, y: 60, dw: 100, dh: 200, ok: true, box }) as unknown as TheaterMark;
    expect(cleanMark(check({ left: '40', top: 50, right: 60, bottom: 70 }))!.box).toEqual({ left: 40, top: 50, right: 60, bottom: 70 });
    for (const bad of [{ left: 40, top: 50, right: 40, bottom: 70 }, { left: '1" onload="x', top: 50, right: 60, bottom: 70 }, { left: 40, top: 50, right: 60 }]) {
      const clean = cleanMark(check(bad))!;
      expect(clean.box).toBeUndefined();
      expect([clean.x, clean.y]).toEqual([50, 60]);
    }
  });

  test('the markup can carry nothing but numbers', () => {
    const svg = swipeSvg(cleanMark(swipe({ x: '1e3' }))!);
    expect(svg).not.toMatch(/[<>"][^<>]*onload/i);
    expect(svg).toContain('x1="1000"');
  });
});

describe('marks on a screen of another shape', () => {
  test('a capture of the screen\'s own shape maps straight across', () => {
    const at = markPlacer({ dw: 1000, dh: 500 }, { w: 2000, h: 1000 });
    expect([at.left(250), at.top(250), at.width(500), at.height(100)]).toEqual(['25%', '50%', '50%', '20%']);
  });

  test('a narrower capture is centred with bars at its sides, and its marks with it', () => {
    // A 500x500 capture fitted into a 1000x500 screen fills the middle half.
    const at = markPlacer({ dw: 500, dh: 500 }, { w: 1000, h: 500 });
    expect([at.left(0), at.left(500), at.top(250), at.width(500)]).toEqual(['25%', '75%', '50%', '50%']);
  });

  test('a shorter capture is centred with bars above and below', () => {
    const at = markPlacer({ dw: 1000, dh: 250 }, { w: 1000, h: 500 });
    expect([at.top(0), at.top(250), at.height(250)]).toEqual(['25%', '75%', '50%']);
  });

  test('with no known screen shape the mark\'s own shape is used', () => {
    for (const screen of [undefined, null, { w: 0, h: 0 }]) {
      const at = markPlacer({ dw: 200, dh: 400 }, screen);
      expect([at.left(50), at.top(100)]).toEqual(['25%', '25%']);
    }
  });

  test('a swipe keeps its own shape inside the screen', () => {
    expect(swipeSvg(cleanMark(swipe())!)).toContain('preserveAspectRatio="xMidYMid meet"');
  });
});

describe('modal detection', () => {
  const original = (globalThis as { document?: unknown }).document;
  afterEach(() => { (globalThis as { document?: unknown }).document = original; });

  test('is open exactly while an aria-modal dialog is in the page', () => {
    let dialog: object | null = null;
    (globalThis as { document?: unknown }).document = { querySelector: (selector: string) => (selector.includes('aria-modal') ? dialog : null) };
    expect(modalOpen()).toBe(false);
    dialog = {};
    expect(modalOpen()).toBe(true);
  });

  test('is closed where there is no document', () => {
    (globalThis as { document?: unknown }).document = undefined;
    expect(modalOpen()).toBe(false);
  });
});

describe('the wall copy of the device on the program', () => {
  test('the device on the program gets a copy, and switching devices moves it', () => {
    expect(mirroredDevice(2, 'seller', false)).toBe('seller');
    expect(mirroredDevice(2, 'buyer', false)).toBe('buyer');
  });

  test('Grid and a single device have no empty cell, so no copy', () => {
    expect(mirroredDevice(2, 'seller', true)).toBeUndefined();
    expect(mirroredDevice(1, 'phone', false)).toBeUndefined();
  });

  const shown = (over: Partial<Parameters<typeof mirrorKey>[0]> = {}) =>
    mirrorKey({ source: 'video', clip: 0, videoReady: true, currentTime: 2.5, imageReady: false, imageSrc: '', ...over });

  test('a copy shows the recording or the screenshot the program shows, and nothing undrawable', () => {
    expect(shown()).toBe('v0:2.5');
    expect(shown({ source: 'shots', imageReady: true, imageSrc: 'a.webp' })).toBe('ia.webp');
    expect(shown({ videoReady: false })).toBe('');
    expect(shown({ source: 'shots', imageReady: false })).toBe('');
    expect(shown({ source: 'none' })).toBe('');
  });

  test('a playing video, a new clip or a new screenshot repaints at once', () => {
    expect(mirrorDue(shown({ currentTime: 2.6 }), shown(), 1000, 1001, 500)).toBe(true);
    expect(mirrorDue(shown({ clip: 1 }), shown(), 1000, 1001, 500)).toBe(true);
    expect(mirrorDue('ib.webp', 'ia.webp', 1000, 1001, 500)).toBe(true);
  });

  test('a paused video whose frame becomes drawable without moving is drawn again on the next retry', () => {
    const paused = shown({ currentTime: 0 });
    // Painted once before the frame could be drawn; the position has not changed since.
    expect(mirrorDue(paused, paused, 1000, 1200, 500)).toBe(false);
    expect(mirrorDue(paused, paused, 1000, 1500, 500)).toBe(true);
  });

  test('the picture is contained and centred in the copy\'s screen', () => {
    expect(containIn(1920, 1080, 360, 225)).toEqual({ x: 0, y: 11.25, w: 360, h: 202.5 });
    expect(containIn(1080, 1920, 360, 225)).toEqual({ x: 116.71875, y: 0, w: 126.5625, h: 225 });
    expect(containIn(0, 0, 360, 225)).toBeNull();
  });
});

describe('how a device is named on screen', () => {
  test('Apple and platform names keep their own casing; the rest read as plain words', () => {
    expect(deviceWords('ios-iphone')).toBe('iOS iPhone');
    expect(deviceWords('ios ipad')).toBe('iOS iPad');
    expect(deviceWords('android-tablet')).toBe('Android tablet');
    expect(deviceWords('web')).toBe('Web');
  });
});

describe('a foldable\'s recording', () => {
  test('a screen boxed behind black bars is cut out of the recording at its own shape', () => {
    const lit = litScreenIn({ w: 951, h: 669 }, 1398, 2034)!;
    expect(lit.w).toBe(1398);
    expect(lit.h / lit.w).toBeCloseTo(669 / 951, 3);
    expect(lit.y).toBeCloseTo((2034 - lit.h) / 2, 3);
  });

  test('a screen that fills the recording is shown whole', () => {
    expect(litScreenIn({ w: 466, h: 678 }, 1398, 2034)).toBeNull();
  });

  test('marks are laid over the screen they were placed on, not the whole stitched recording', () => {
    // A landscape recording of the opened phone, shown in a 400x400 element, holding the cover's piece.
    const whole = containIn(2853, 2007, 400, 400)!;
    const cover = screenInRecording(2853, 2007, 400, 400, { w: 466, h: 678 })!;
    expect(cover.h).toBeCloseTo(whole.h, 3);
    expect(cover.w / cover.h).toBeCloseTo(466 / 678, 3);
    expect(cover.x + cover.w / 2).toBeCloseTo(200, 3);
    expect(screenInRecording(2853, 2007, 400, 400, { w: 951, h: 669 })).toEqual(whole);
    expect(screenInRecording(2853, 2007, 400, 400, null)).toEqual(whole);
  });

  test('a boxed screen is zoomed to fill the pane, and a screen already filling it is left alone', () => {
    const cover = screenInRecording(2853, 2007, 400, 400, { w: 466, h: 678 })!;
    const zoom = zoomOnto(cover, 400, 400);
    expect(zoom.frame.h).toBeCloseTo(400, 3);
    expect(zoom.frame.w / zoom.frame.h).toBeCloseTo(466 / 678, 3);
    expect(zoom.frame.x + zoom.frame.w / 2).toBeCloseTo(200, 3);
    // The transform carries the piece's own corner onto the frame's.
    const [tx, ty, k] = zoom.transform.match(/-?[\d.]+/g)!.map(Number);
    expect(tx + cover.x * k).toBeCloseTo(zoom.frame.x, 2);
    expect(ty + cover.y * k).toBeCloseTo(zoom.frame.y, 2);
    const whole = screenInRecording(2853, 2007, 400, 400, { w: 951, h: 669 })!;
    expect(zoomOnto(whole, 400, 400)).toEqual({ k: 1, transform: '', frame: whole });
  });
});

describe('which screen a foldable\'s recording frame shows', () => {
  // A recording the size of the opened phone held sideways, as the Duo's is.
  const VW = 2852;
  const VH = 2006;
  const COVER = { w: 382, h: 558 };
  const INNER_UP = { w: 669, h: 953 };
  const INNER_SIDE = { w: 951, h: 669 };
  const SCREENS = [COVER, INNER_SIDE, INNER_UP, INNER_SIDE, COVER];
  const boxed = (screen: { w: number; h: number }, inset = 0) => {
    const box = containIn(screen.w, screen.h, VW, VH)!;
    return { x0: box.x + inset, x1: box.x + box.w - 1 - inset, y0: box.y, y1: box.y + box.h - 1 };
  };

  test('a lit stretch runs from the first pixel brighter than the bars to the last', () => {
    const row = new Uint8ClampedArray(6 * 4);
    row.set([20, 20, 20, 255], 4);
    row.set([200, 200, 200, 255], 8);
    row.set([90, 10, 10, 255], 16);
    expect(litSpan(row, 6)).toEqual([2, 4]);
    expect(litSpan(new Uint8ClampedArray(6 * 4), 6)).toBeNull();
    // Every third pixel from the second: a column read out of a three-wide strip.
    const strip = new Uint8ClampedArray(9 * 4);
    strip.set([255, 255, 255, 255], (1 + 3 * 2) * 4);
    expect(litSpan(strip, 3, 3, 1)).toEqual([2, 2]);
  });

  test('each screen is known by its box, even a cover and an inner screen of nearly one shape', () => {
    expect(screenShown(boxed(COVER), VW, VH, SCREENS)).toEqual(COVER);
    expect(screenShown(boxed(INNER_UP), VW, VH, SCREENS)).toEqual(INNER_UP);
    expect(screenShown({ x0: 0, x1: VW - 1, y0: 0, y1: VH - 1 }, VW, VH, SCREENS)).toEqual(INNER_SIDE);
    // The encoder smears a bar's edge by a pixel or two.
    expect(screenShown(boxed(COVER, 2), VW, VH, SCREENS)).toEqual(COVER);
  });

  test('a frame with nothing lit is dark, and one that matches no box says nothing', () => {
    expect(screenShown(null, VW, VH, SCREENS)).toBe('dark');
    expect(screenShown({ x0: 0, x1: 900, y0: 0, y1: VH - 1 }, VW, VH, SCREENS)).toBeUndefined();
    const cover = boxed(COVER);
    expect(screenShown({ ...cover, x0: cover.x0 - 400, x1: cover.x1 - 400 }, VW, VH, SCREENS)).toBeUndefined();
  });

  test('edges halfway between two screens\' boxes say nothing rather than guess', () => {
    const cover = boxed(COVER);
    const inner = boxed(INNER_UP);
    const between = { x0: Math.round((cover.x0 + inner.x0) / 2), x1: Math.round((cover.x1 + inner.x1) / 2), y0: 0, y1: VH - 1 };
    expect(screenShown(between, VW, VH, SCREENS)).toBeUndefined();
  });
});

describe('folds and turns', () => {
  const pose = (fold: TheaterPose['fold'], w: number, h: number): TheaterPose => ({ t: 0, fold, screen: { w, h } });
  const cover = pose('closed', 466, 678);
  const inner = pose('open', 951, 669);
  const innerPortrait = pose('open', 669, 951);

  test('shutting onto the cover is a fold, opening off it an unfold, and swapping portrait and landscape a turn', () => {
    expect(poseMove(inner, cover)).toBe('fold');
    expect(poseMove(cover, innerPortrait)).toBe('unfold');
    expect(poseMove(inner, innerPortrait)).toBe('turn');
    expect(poseMove(cover, pose('closed', 678, 466))).toBe('turn');
  });

  test('bending to half-folded, or a screen that only changed size, is drawn without a move', () => {
    expect(poseMove(inner, pose('tabletop', 951, 669))).toBeUndefined();
    expect(poseMove(inner, pose('open', 940, 660))).toBeUndefined();
  });

  test('a turn starts the new frame a quarter turn back, and the turn back comes the other way', () => {
    const there = moveKeyframes('turn', 'up', inner).frame;
    const back = moveKeyframes('turn', 'up', innerPortrait).frame;
    expect(there[0].transform).toBe('rotate(90deg)');
    expect(back[0].transform).toBe('rotate(-90deg)');
    expect(there.at(-1)!.transform).toBe('rotate(0deg)');
  });

  test('a fold closes the halves about the hinge before the cover shows, and an unfold opens them after it goes', () => {
    const fold = moveKeyframes('fold', 'up', cover);
    expect(fold.first![0].transform).toBe('rotateY(0deg)');
    expect(fold.first![1].transform).toBe('rotateY(84deg)');
    expect(fold.second![1].transform).toBe('rotateY(-84deg)');
    expect(fold.frame[1]).toMatchObject({ opacity: 0, offset: 0.5 });
    expect(fold.frame.at(-1)!.opacity).toBe(1);

    const unfold = moveKeyframes('unfold', 'across', innerPortrait);
    expect(unfold.cover![1].opacity).toBe(0);
    expect(unfold.first![0].transform).toBe('rotateX(-84deg)');
    expect(unfold.first!.at(-1)!.transform).toBe('rotateX(0deg)');
    expect(unfold.frame.at(-1)!.opacity).toBe(1);
  });

  test('a pose says how far the hinge is open and which way up the screen is', () => {
    expect(poseWords(cover)).toBe('folded shut 0°, portrait');
    expect(poseWords(inner)).toBe('open flat 180°, landscape');
    expect(poseWords(pose('tabletop', 669, 951))).toBe('half open 90°, portrait');
  });

  test('a device that never folds says only which way up it is, and turns like a foldable', () => {
    const up = pose(undefined, 393, 852);
    const side = pose(undefined, 852, 393);
    expect(poseWords(side)).toBe('landscape');
    expect(poseWords(up)).toBe('portrait');
    expect(poseMove(up, side)).toBe('turn');
    expect(moveWords('turn', side)).toBe('Turning to landscape');
  });

  test('a move is named for where it goes', () => {
    expect(moveWords('fold', cover)).toBe('Folding shut');
    expect(moveWords('unfold', pose('tabletop', 951, 669))).toBe('Opening half way');
    expect(moveWords('unfold', inner)).toBe('Opening flat');
    expect(moveWords('turn', innerPortrait)).toBe('Turning to portrait');
  });

  test('folding from half open starts the halves at that angle, and opening to it ends there', () => {
    const book = pose('tabletop', 951, 669);
    expect(moveKeyframes('fold', 'up', cover, book).first![0].transform).toBe('rotateY(22deg)');
    expect(moveKeyframes('unfold', 'up', book, cover).second!.at(-1)!.transform).toBe('rotateY(-22deg)');
    expect(moveKeyframes('fold', 'up', cover, inner).first![0].transform).toBe('rotateY(0deg)');
  });
});

describe('script visibility across Theater mounts', () => {
  let browser: Window;
  let mounted: ReportTabMount | undefined;
  let container: HTMLElement;
  const originals = new Map<string, PropertyDescriptor | undefined>();

  beforeEach(() => {
    browser = new Window({ url: 'https://report.example/' });
    for (const key of ['window', 'document', 'Element', 'HTMLElement', 'HTMLVideoElement', 'HTMLImageElement', 'Image', 'ResizeObserver', 'requestAnimationFrame', 'cancelAnimationFrame', 'localStorage']) {
      originals.set(key, Object.getOwnPropertyDescriptor(globalThis, key));
      Object.defineProperty(globalThis, key, { configurable: true, writable: true, value: Reflect.get(browser, key) });
    }
  });

  afterEach(async () => {
    mounted?.dispose();
    mounted = undefined;
    await browser.happyDOM.abort();
    for (const [key, descriptor] of originals) {
      if (descriptor) Object.defineProperty(globalThis, key, descriptor);
      else Reflect.deleteProperty(globalThis, key);
    }
    originals.clear();
  });

  function open(state: ReportTabHost['state'] = {}, steps = 1, inPlace = false, navigation: Pick<ReportTabHost, 'openMoment' | 'openTab'> = { openTab() {} }): void {
    mounted?.dispose();
    container?.remove();
    container = document.createElement('div');
    document.body.append(container);
    mounted = mountTheater(container, {
      session: {
        meta: { title: 'Example run', status: 'passed' }, llm: [], shots: {}, recordingYaml: null, originalYaml: null,
        trace: Array.from({ length: steps }, (_, i) => ({
          i: i + 1, label: `Step ${i + 1}`, tool: '', note: null, ms: 10_000 / steps, ts: 1_000_000 + i * 10_000 / steps, ok: true, err: null,
          screenshotFile: null, objective: true, trailhead: false, count: null, mark: null,
        })),
      },
      sessionIndex: 0, clips: [{ url: 'data:video/webm;base64,', mime: 'video/webm', startMs: 1_000_000, endMs: 1_010_000 }],
      shotSrc: () => null, events: null, eventsPending: false, network: null, reducedMotion: true,
      initialEpochMs: 1_005_000, setEpochMs() {}, ...navigation, state, inPlace,
    });
  }

  test.each([
    [variantLogs('pair'), variantYaml, 100, [22, 23], 22, 100],
    [variantLogs().slice(1), variantYaml.replace('      all:', '      other:'), 100, [18, 19], 18, 100],
    [helperLogs(true), helperYaml, 200, [5, 6], 7, 700],
    [helperLogs(true), helperYaml, 700, [7, 8], 5, 100],
    [helperLogs(true), helperYaml, 900, [], 7, 700],
    [conditionalLogs('noop', true), conditionalYaml, 500, [15, 16], 15, 500],
    [conditionalLogs('else', true), conditionalYaml, 200, [13, 14], 13, 200],
  ] as const)('rendered YAML follows the executed instruction at %s', (logs, yaml, at, now, seekLine, seek) => {
    container = document.createElement('div');
    document.body.append(container);
    mounted = mountTheater(container, {
      session: { trace: slimTraceForShare(extractTrace([...logs])), meta: {}, llm: [], shots: {}, originalYaml: yaml, recordingYaml: null },
      sessionIndex: 0, clips: [], shotSrc: () => null, events: null, eventsPending: false,
      network: null, reducedMotion: true, initialEpochMs: 1_000_000 + at,
      setEpochMs() {}, openTab() {}, state: { mode: 'yaml', script: true },
    });
    const lines = [...container.querySelectorAll<HTMLElement>('.storyyamlline')];
    expect(lines.flatMap((line, index) => line.dataset.state === 'now' ? [index + 1] : [])).toEqual([...now]);
    expect(lines[seekLine - 1].dataset.storySeek).toBe(String(seek));
    if (yaml === variantYaml) {
      expect(lines[17].dataset.state).toBe('rest');
      expect(lines[17].hasAttribute('data-story-seek')).toBe(false);
    }
  });

  function button(label: string): HTMLButtonElement {
    const found = [...container.querySelectorAll('button')].find((el) => (el.getAttribute('aria-label') || el.textContent) === label);
    expect(found).toBeDefined();
    return found!;
  }

  function blockStorage(method: 'getItem' | 'setItem'): void {
    // Storage is a Proxy that ignores ordinary method assignment; define the failing method.
    Object.defineProperty(browser.localStorage, method, {
      configurable: true, value() { throw new DOMException('Storage denied', 'SecurityError'); },
    });
    expect(() => browser.localStorage[method]('trailblaze-report-theater-script', 'hidden')).toThrow();
  }

  function assertScript(shown: boolean): void {
    const control = button(shown ? 'Hide script' : 'Show script');
    expect(control.getAttribute('aria-expanded')).toBe(String(shown));
    expect(control.closest('[hidden]')).toBeNull();
    expect(container.querySelector<HTMLElement>('aside[aria-label="Script"]')!.hidden).toBe(!shown);
  }

  test.each([
    ['missing', null], ['shown', 'shown'], ['hidden', 'hidden'], ['unrecognized', 'unexpected'],
  ])('%s script preference is respected on each mount', (_, saved) => {
    if (saved !== null) localStorage.setItem('trailblaze-report-theater-script', saved);
    open();
    assertScript(saved === 'shown');
    open();
    assertScript(saved === 'shown');
  });

  test.each([undefined, { label: 'Open <details> & history', title: 'The "detail" destination' }])('the moment action names its destination safely and retains the capture clock', (openMoment) => {
    const opened: Array<[string, number | null | undefined]> = [];
    open({}, 1, false, { openMoment, openTab(tab, epoch) { opened.push([tab, epoch]); } });
    const control = container.querySelector<HTMLButtonElement>('[data-story-open]')!;
    expect(control.textContent).toBe(openMoment?.label ?? 'Open this moment in Summary');
    expect(control.title).toBe(openMoment?.title ?? 'Open this moment in the Summary');
    expect(control.children.length).toBe(0);
    expect(control.type).toBe('button');
    control.click();
    expect(opened).toEqual([['summary', 1_005_000]]);
  });

  test('standalone retains window shortcuts outside its mount and leaves inputs alone', () => {
    open();
    const lapse = () => container.querySelector('[data-story-lapse]')!.getAttribute('aria-checked');
    const before = lapse();
    const press = (target: HTMLElement, key: string) => {
      const event = new browser.KeyboardEvent('keydown', { key, bubbles: true, cancelable: true });
      target.dispatchEvent(event); return event.defaultPrevented;
    };
    expect(press(document.body, 'a')).toBe(true);
    expect(lapse()).not.toBe(before);
    const input = document.createElement('input'); document.body.append(input);
    expect(press(input, 'a')).toBe(false);
    expect(lapse()).not.toBe(before);
    expect(press(document.body, ' ')).toBe(true);
    expect(container.querySelector('[data-story-play]')!.getAttribute('aria-label')).toBe('Pause');
    input.remove();
  });

  test('stage evidence menus keep keyboard navigation and Space/shortcuts isolated from Theater playback', () => {
    mounted?.dispose();
    container?.remove();
    container = document.createElement('div');
    document.body.append(container);
    const clientWidthDesc = Object.getOwnPropertyDescriptor(browser.HTMLElement.prototype, 'clientWidth');
    Object.defineProperty(browser.HTMLElement.prototype, 'clientWidth', {
      configurable: true,
      get() { return this.classList?.contains('storyshell') ? 1440 : 0; },
    });
    try {
      const stream = buildEventStream('capture.ndjson', [
        JSON.stringify({ timeMs: 1_001_000, data: { $stage: { slot: 'Slot A', attachment: { $attachment: true, path: 'attachments/a.png', mimeType: 'image/png', sizeBytes: 10, label: 'Item' } } } }),
        JSON.stringify({ timeMs: 1_002_000, data: { $stage: { slot: 'Slot B', attachment: { $attachment: true, path: 'attachments/b.png', mimeType: 'image/png', sizeBytes: 10, label: 'Item' } } } }),
      ])!;
      mounted = mountTheater(container, {
        session: {
          meta: { title: 'Example run', status: 'passed' }, llm: [], shots: {}, recordingYaml: null, originalYaml: null,
          trace: [{ i: 1, label: 'Step 1', tool: '', note: null, ms: 10_000, ts: 1_000_000, ok: true, err: null, screenshotFile: null, objective: true, trailhead: false, count: null, mark: null }],
        },
        sessionIndex: 0, clips: [{ url: 'data:video/webm;base64,', mime: 'video/webm', startMs: 1_000_000, endMs: 1_010_000 }],
        shotSrc: () => null, attachmentSrc: (ref) => `/originals/${ref.path}`,
        events: [stream], eventsPending: false, network: null, reducedMotion: true,
        initialEpochMs: 1_005_000, setEpochMs() {}, openTab() {}, state: {},
      });
      const panel = container.querySelector<HTMLElement>('aside.storyevidence')!;
      expect(panel.hidden).toBe(false);
      expect(modalOpen()).toBe(false);
      const summary = panel.querySelector<HTMLElement>('details[data-stage-menu="slot"] > summary')!;
      const option = panel.querySelector<HTMLButtonElement>('details[data-stage-menu="slot"] .storyevidencemenuoption')!;
      const lapse = () => container.querySelector('[data-story-lapse]')!.getAttribute('aria-checked');
      const playLabel = () => container.querySelector('[data-story-play]')!.getAttribute('aria-label');
      const sliderValue = () => container.querySelector('[role="slider"]')!.getAttribute('aria-valuenow');
      const before = { lapse: lapse(), play: playLabel(), slider: sliderValue() };
      for (const target of [summary, option]) {
        target.focus();
        for (const key of [' ', 'a', '1', 'ArrowRight']) {
          const event = new browser.KeyboardEvent('keydown', { key, bubbles: true, cancelable: true });
          target.dispatchEvent(event);
          expect(event.defaultPrevented).toBe(false);
        }
        expect({ lapse: lapse(), play: playLabel(), slider: sliderValue() }).toEqual(before);
      }
      // Verify Theater shortcuts still work outside the menu.
      document.body.dispatchEvent(new browser.KeyboardEvent('keydown', { key: 'a', bubbles: true, cancelable: true }));
      expect(lapse()).not.toBe(before.lapse);
    } finally {
      if (clientWidthDesc) Object.defineProperty(browser.HTMLElement.prototype, 'clientWidth', clientWidthDesc);
      else Reflect.deleteProperty(browser.HTMLElement.prototype, 'clientWidth');
    }
  });

  test('the opening frame is placed synchronously inside the measured stage', () => {
    // No browser layout in Happy DOM: provide stage coordinates, but do not deliver rAF.
    const request = spyOn(globalThis, 'requestAnimationFrame').mockImplementation(() => 1);
    const bounds = spyOn(browser.HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function () {
      if (this.matches('[data-story-stage]')) return new browser.DOMRect(10, 20, 800, 600);
      if (this.matches('[data-story-zone]')) return new browser.DOMRect(30, 60, 600, 400);
      return new browser.DOMRect();
    });
    try {
      open();
      const frame = container.querySelector<HTMLElement>('.storyframes > [data-role="program"]')!;
      expect(frame).not.toBeNull();
      expect(frame.style.visibility).not.toBe('hidden');
      const values = frame.style.transform.match(/translate\(([-.\d]+)px, ([-.\d]+)px\) scale\(([-.\d]+)\)/)!;
      expect(values).not.toBeNull();
      expect(Number(values[1])).toBeGreaterThanOrEqual(20);
      expect(Number(values[2])).toBeGreaterThanOrEqual(40);
      expect(Number(values[3])).toBeGreaterThan(0);
      expect(frame.querySelector('video')).not.toBeNull();
      mounted!.dispose(); mounted = undefined;
      expect(container.childElementCount).toBe(0);
    } finally { bounds.mockRestore(); request.mockRestore(); }
  });

  test.each(['absent', 'restricted', 'read blocked', 'stale hidden', 'stale shown'])('%s storage retains explicit choices only across in-place redraws', (failure) => {
    const savedShown = failure === 'stale shown';
    if (failure === 'absent') Reflect.deleteProperty(globalThis, 'localStorage');
    else if (failure === 'restricted') Object.defineProperty(globalThis, 'localStorage', {
      configurable: true, get() { throw new DOMException('Storage denied', 'SecurityError'); },
    });
    else {
      browser.localStorage.setItem('trailblaze-report-theater-script', savedShown ? 'shown' : 'hidden');
      const method = failure === 'read blocked' ? 'getItem' : 'setItem';
      blockStorage(method);
    }
    const state = {};
    open(state);
    assertScript(savedShown);
    button(savedShown ? 'Hide script' : 'Show script').click();
    assertScript(!savedShown);
    open(state, 1, true); // Dispose and replace the DOM, as the viewer does on a live update.
    assertScript(!savedShown);
    button(savedShown ? 'Show script' : 'Hide script').click();
    open(state, 1, true);
    assertScript(savedShown);
    button(savedShown ? 'Hide script' : 'Show script').click();
    open(state); // The viewer retains scratch after navigation, but this is a new open view.
    assertScript(savedShown);
    open(state, 1, true); // A later update must not revive the previous view's choice.
    assertScript(savedShown);
    open({}, 1, true); // Another run cannot inherit that choice, even during a live redraw.
    assertScript(savedShown);
  });

  test.each(['hidden', 'shown'])('an empty reopened view clears the previous choice with saved %s', (saved) => {
    localStorage.setItem('trailblaze-report-theater-script', saved);
    blockStorage('setItem');
    const state = {};
    open(state);
    button(saved === 'shown' ? 'Hide script' : 'Show script').click();
    open(state, 0); // Reopen before any steps have arrived.
    expect(container.querySelector('aside[aria-label="Script"]')).toBeNull();
    open(state, 1, true);
    assertScript(saved === 'shown');
  });

  test('hide then reopen offers Show script without changing the playhead, media or focus', () => {
    open();
    assertScript(false);
    button('Show script').click();
    assertScript(true);
    const video = container.querySelector('video');
    expect(video).not.toBeNull();
    const time = container.querySelector('[role="slider"]')!.getAttribute('aria-valuenow');
    const control = button('Hide script');
    control.focus();
    control.click();
    assertScript(false);
    expect(document.activeElement).toBe(control);
    expect(container.querySelector('video')).toBe(video);
    expect(container.querySelector('[role="slider"]')!.getAttribute('aria-valuenow')).toBe(time);
    open(); // A new container AND fresh host state must read the persisted choice.
    assertScript(false);
  });

  test('hiding moves focus from a script control to the visible toggle', () => {
    open();
    button('Show script').click();
    const step = container.querySelector<HTMLButtonElement>('.storyrail button[data-story-seek]')!;
    step.focus();
    expect(document.activeElement).toBe(step);
    // Activation without pointer focus (for example assistive technology) can leave focus in the rail.
    const toggle = button('Hide script');
    toggle.click();
    assertScript(false);
    expect(document.activeElement).toBe(toggle);
  });

  test('hiding does not steal focus from another toolbar control', () => {
    open();
    button('Show script').click();
    const play = button('Play');
    play.focus();
    button('Hide script').click();
    assertScript(false);
    expect(document.activeElement).toBe(play);
  });

  test.each([false, true])('reveal follows the current step (manually scrolled: %s), without forcing ordinary playback', (manual) => {
    // Control frame delivery rather than depending on elapsed wall time.
    const frames = new Map<number, FrameRequestCallback>();
    let id = 0;
    spyOn(globalThis, 'requestAnimationFrame').mockImplementation((callback) => { frames.set(++id, callback); return id; });
    spyOn(globalThis, 'cancelAnimationFrame').mockImplementation((key) => { frames.delete(key); });
    open({ lapse: false }, 10);
    button('Show script').click();
    const scroller = container.querySelector<HTMLElement>('.storyrailscroll')!;
    const rail = container.querySelector<HTMLElement>('.storyrail')!;
    // Happy DOM has no layout engine. Supply only geometry; use its actual DOM and scrolling.
    spyOn(scroller, 'getBoundingClientRect').mockImplementation(() => new browser.DOMRect(0, 0, 300, rail.hidden ? 0 : 200));
    for (const [index, chapter] of [...scroller.querySelectorAll<HTMLElement>('[data-story-chapter]')].entries()) {
      spyOn(chapter, 'getBoundingClientRect').mockImplementation(() => rail.hidden
        ? new browser.DOMRect()
        : new browser.DOMRect(0, index * 100 - scroller.scrollTop, 300, 100));
    }
    let time = performance.now();
    const advance = () => {
      time += 1100;
      const pending = [...frames.values()];
      frames.clear();
      for (const callback of pending) callback(time);
    };
    if (manual) scroller.dispatchEvent(new browser.WheelEvent('wheel'));
    scroller.scrollTop = 0;
    button('Play').click();
    const before = scroller.querySelector('[data-now]');
    advance();
    expect(scroller.querySelector('[data-now]')).not.toBe(before);
    if (manual) expect(scroller.scrollTop).toBe(0); // Playback must not undo the user's scroll.
    button('Hide script').click();
    const viewReads = spyOn(scroller, 'getBoundingClientRect');
    viewReads.mockClear();
    const hiddenRows = new Set<Element | null>();
    for (let i = 0; i < 3; i++) {
      advance();
      hiddenRows.add(scroller.querySelector('[data-now]'));
      scroller.dispatchEvent(new browser.Event('scroll'));
    }
    expect(hiddenRows.size).toBe(3);
    expect(viewReads).not.toHaveBeenCalled();
    button('Pause').click();
    button('Show script').click();
    const current = scroller.querySelector<HTMLElement>('[data-now]')!.getBoundingClientRect();
    const view = scroller.getBoundingClientRect();
    expect(scroller.scrollTop).toBeGreaterThan(0);
    expect(current.top).toBeGreaterThanOrEqual(view.top);
    expect(current.bottom).toBeLessThanOrEqual(view.bottom);
    expect(button('Jump to now').getAttribute('aria-hidden')).toBe('true');
  });

  test('show then reopen keeps the script shown', () => {
    open();
    assertScript(false);
    button('Show script').click();
    assertScript(true);
    expect(localStorage.getItem('trailblaze-report-theater-script')).toBe('shown');
    open();
    assertScript(true);
    button('Hide script').click();
    expect(localStorage.getItem('trailblaze-report-theater-script')).toBe('hidden');
    open();
    assertScript(false);
  });

  test.each(['absent', 'restricted', 'read blocked', 'write blocked'])('%s storage still lets the view toggle and use playback controls', (failure) => {
    if (failure === 'absent') Reflect.deleteProperty(globalThis, 'localStorage');
    else if (failure === 'restricted') Object.defineProperty(globalThis, 'localStorage', {
      configurable: true, get() { throw new DOMException('Storage denied', 'SecurityError'); },
    });
    else {
      const method = failure === 'read blocked' ? 'getItem' : 'setItem';
      blockStorage(method);
    }
    open();
    assertScript(false);
    button('Show script').click();
    assertScript(true);
    button('Hide script').click();
    assertScript(false);
    button('Show script').click();
    assertScript(true);
    button('Play').click();
    expect(button('Pause')).toBeDefined();
    button('2×').click();
    expect(button('2×').getAttribute('aria-pressed')).toBe('true');
    button('Pause').click();
    expect(button('Play')).toBeDefined();
  });
});
