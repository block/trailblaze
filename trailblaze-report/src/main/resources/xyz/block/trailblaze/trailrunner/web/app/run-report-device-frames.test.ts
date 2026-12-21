import { describe, expect, test } from 'bun:test';
import { deviceFrame, registeredFrameFor, type DeviceFrameHost, frameKindFor, frameSizeOf, hingeOf, placeInEnvelope } from './run-report-device-frames';

describe('which enclosure a device gets', () => {
  const android = (w: number, h: number) => frameKindFor({ platform: 'android', screen: { w, h } });

  test('a modern phone is a phone, upright or turned on its side', () => {
    expect(android(1080, 2400)).toBe('phone');
    expect(android(2400, 1080)).toBe('phone');
    expect(frameKindFor({ platform: 'ios', screen: { w: 402, h: 874 } })).toBe('phone-notch');
  });

  test('a landscape 16:9 display is a tablet, while an upright 16:9 screen is an older phone', () => {
    expect(android(1920, 1080)).toBe('tablet');
    expect(android(1080, 1920)).toBe('phone');
  });

  test('a 16:10 or squarer screen is a tablet either way up', () => {
    expect(android(1280, 800)).toBe('tablet');
    expect(android(800, 1280)).toBe('tablet');
    expect(frameKindFor({ platform: 'ios', screen: { w: 820, h: 1180 } })).toBe('tablet');
  });

  test('what the run calls the device wins over its shape', () => {
    expect(frameKindFor({ platform: 'android', classifier: 'android-tablet', screen: { w: 1080, h: 2400 } })).toBe('tablet');
    expect(frameKindFor({ platform: 'web', screen: { w: 390, h: 844 } })).toBe('browser');
  });

  test('a device that never said its size is drawn as its platform\'s phone', () => {
    expect(frameKindFor({ platform: 'android' })).toBe('phone');
  });
});

describe('foldable frames', () => {
  test('an opened foldable draws its hinge across the middle of the long side', () => {
    const open = deviceFrame('foldable', { w: 951, h: 669 }, { fold: 'open' }).html;
    expect(open).toContain('data-fold="open"');
    expect(open).toContain('class="devhinge" d="M500 ');
    expect(open).toContain('class="devcrease"');
  });

  test('half-folded, the frame is drawn as two halves turned about the hinge, the second a copy to paint', () => {
    const standing = deviceFrame('foldable', { w: 669, h: 951 }, { fold: 'tabletop' }).html;
    expect(standing).toContain('data-hinge="across"');
    expect(standing.match(/data-half="(\w+)"/g)).toEqual(['data-half="first"', 'data-half="second"']);
    expect(standing.match(/data-story-screen/g)).toHaveLength(1);
    expect(standing.match(/data-story-copy/g)).toHaveLength(1);
    expect(standing.indexOf('data-story-screen')).toBeLessThan(standing.indexOf('data-story-copy'));
    expect(standing).toMatch(/class="devhinge" d="M12 ([\d.]+)H34M966 \1H988"/);
    expect(standing).not.toContain('devcrease');
    expect(deviceFrame('foldable', { w: 951, h: 669 }, { fold: 'tabletop' }).html).toContain('data-hinge="up"');
  });

  test('the hinge splits the open screen into halves shaped like the cover', () => {
    // iPhone Duo: a tall inner screen that folds across its middle onto a tall cover.
    expect(hingeOf({ w: 669, h: 951 }, { w: 466, h: 678 })).toBe('across');
    expect(hingeOf({ w: 951, h: 669 }, { w: 466, h: 678 })).toBe('up');
    // Pixel 9 Pro Fold: a nearly square inner screen that folds up its middle like a book, either way up.
    expect(hingeOf({ w: 2076, h: 2152 }, { w: 1080, h: 2424 })).toBe('up');
    expect(hingeOf({ w: 2152, h: 2076 }, { w: 1080, h: 2424 })).toBe('across');
    // No cover seen, as in a run that never shuts the phone: the screen's shape decides. A nearly
    // square screen folds like a book; the Duo's tall one still folds across.
    expect(hingeOf({ w: 2076, h: 2152 })).toBe('up');
    expect(hingeOf({ w: 2152, h: 2076 })).toBe('across');
    expect(hingeOf({ w: 669, h: 951 })).toBe('across');
    expect(hingeOf({ w: 951, h: 669 })).toBe('up');
  });

  test('a frame told its hinge draws it that way, on the bezel and in the half-open bend', () => {
    const open = deviceFrame('foldable', { w: 2076, h: 2152 }, { fold: 'open', hinge: 'up' }).html;
    expect(open).toContain('class="devhinge" d="M500 ');
    const standing = deviceFrame('foldable', { w: 2076, h: 2152 }, { fold: 'tabletop', hinge: 'up' }).html;
    expect(standing).toContain('data-hinge="up"');
  });

  test('a foldable shut on its cover draws its spine and no bezel camera, since the cover\'s is in the screen', () => {
    const shut = deviceFrame('foldable', { w: 382, h: 558 }, { fold: 'closed' }).html;
    expect(shut).toContain('devspine');
    expect(shut).not.toContain('devhinge');
    expect(shut).not.toContain('devdark');
    expect(deviceFrame('foldable', { w: 951, h: 669 }, { fold: 'open' }).html).toContain('devdark');
  });

  test('a frame\'s real size scales with its screen, so a cover is drawn smaller than the opened phone', () => {
    const cover = { w: 382, h: 558 };
    const inner = { w: 951, h: 669 };
    const shut = frameSizeOf(deviceFrame('foldable', cover, { fold: 'closed' }), cover);
    const open = frameSizeOf(deviceFrame('foldable', inner, { fold: 'open' }), inner);
    expect(shut.w / open.w).toBeCloseTo(382 / 951, 1);
    expect(shut.w).toBeGreaterThan(382);
    expect(open.h / open.w).toBeCloseTo(deviceFrame('foldable', inner, { fold: 'open' }).ratio, 5);
  });

  test('every pose sits centred in one box at one scale', () => {
    const envelope = { w: 1000, h: 800 };
    expect(placeInEnvelope(envelope, { w: 1000, h: 700 })).toEqual({ left: 0, top: 50, scale: 1 });
    expect(placeInEnvelope(envelope, { w: 500, h: 800 })).toEqual({ left: 250, top: 0, scale: 0.5 });
  });
});


describe('trusted host frames', () => {
  const host: DeviceFrameHost = {
    select: info => info.classifier,
    frames: { 'sample-panel': { label: 'Sample panel', width: 1200, height: 900,
      screen: { x: 100, y: 100, width: 1000, height: 600, radius: 8 },
      artwork: '<defs><linearGradient id="__FRAME__rim"/></defs><path fill="url(#__FRAME__rim)" d="M0 0H1200V900H0Z"/>',
    } },
  };
  test('only a registered host selection changes the frame', () => {
    const size = { w: 400, h: 800 };
    for (const classifier of [undefined, 'unknown', 'constructor', '<svg>', 'sample-panel']) {
      const info = { classifier };
      expect(registeredFrameFor(info)).toBeUndefined();
      const selected = registeredFrameFor(info, host);
      if (classifier === 'sample-panel') {
        expect(selected?.definition.label).toBe('Sample panel');
        expect(deviceFrame('phone', size, { registered: selected }).html).toContain('data-device="sample-panel"');
      } else {
        expect(selected).toBeUndefined();
        expect(deviceFrame('phone', size, { registered: selected })).toEqual(deviceFrame('phone', size));
      }
    }
  });
  test('contains a portrait recording in a fixed landscape aperture and scopes every SVG copy', () => {
    const registered = registeredFrameFor({ classifier: 'sample-panel' }, host);
    const frame = () => deviceFrame('phone', { w: 400, h: 800 }, { registered });
    const a = frame(), b = frame();
    expect(a.ratio).toBe(900 / 1200);
    const turned = deviceFrame('phone', { w: 800, h: 400 }, { registered });
    expect(turned.ratio).toBe(a.ratio);
    expect(turned.html).toContain('viewBox="0 0 1200 900"');
    expect(turned.screen.w / turned.screen.h).toBeCloseTo(2);
    expect(a.screen.w / a.screen.h).toBeCloseTo(0.5);
    expect(a.screen.x).toBeCloseTo((100 + 350) * 1000 / 1200);
    const id = (html: string) => /id="([^"]+)"/.exec(html)![1];
    expect(id(a.html)).not.toBe(id(b.html));
    expect(a.html).toContain(`url(#${id(a.html)})`);
    expect(b.html).toContain(`url(#${id(b.html)})`);
    expect(a.html).not.toContain('__FRAME__');
    // Host registration must not override a recorded fold.
    expect(deviceFrame('foldable', { w: 400, h: 800 }, { registered, fold: 'closed' }).html).toContain('data-fold="closed"');
  });
});
