import { describe, it, expect, vi } from 'vitest';
import { createCoreBridge, createMockBridge } from './setup';
import {
  addShape,
  addCircle,
  addEllipse,
  addRectangle,
  updateShape,
  removeShape,
  getManagedShapeUids,
  getPluginShapes,
} from '../index';
import { BridgeMethodMissingError, BridgeNotReadyError } from '../bridge/native';
import type { RectangleOptions } from '../types';

// Ported from atak-reactive's __tests__/shapes.test.ts (window._atak → window._takx), plus the TAKX cases.

describe('addShape', () => {
  it('calls bridge.addShape with JSON-stringified ShapeOptions', () => {
    const spy = vi.fn(() => 'shape-uid-1');
    window._takx = createMockBridge({ addShape: spy });

    const opts = {
      points: [
        { lat: 38.0, lng: -77.0 },
        { lat: 38.1, lng: -77.1 },
        { lat: 38.0, lng: -77.1 },
      ],
      closed: true,
      title: 'Test Polygon',
      strokeColor: '#FFFF0000',
    };
    const uid = addShape(opts);

    expect(spy).toHaveBeenCalledWith(JSON.stringify(opts));
    expect(uid).toBe('shape-uid-1');
  });

  it('returns null when bridge returns null', () => {
    window._takx = createMockBridge({ addShape: () => 'null' });
    expect(addShape({ points: [{ lat: 0, lng: 0 }] })).toBeNull();
  });

  it('tracks uid in managed set', () => {
    window._takx = createMockBridge({ addShape: () => 'tracked-1' });
    addShape({ points: [{ lat: 0, lng: 0 }] });
    expect(getManagedShapeUids().has('tracked-1')).toBe(true);
  });
});

describe('addCircle', () => {
  it('calls bridge.addCircle with center and radius', () => {
    const spy = vi.fn(() => 'circle-uid-1');
    window._takx = createMockBridge({ addCircle: spy });

    const opts = { center: { lat: 38.0, lng: -77.0 }, radius: 500, title: 'Test Circle' };
    const uid = addCircle(opts);

    expect(spy).toHaveBeenCalledWith(JSON.stringify(opts));
    expect(uid).toBe('circle-uid-1');
    expect(getManagedShapeUids().has('circle-uid-1')).toBe(true);
  });

  it('returns null when bridge returns null', () => {
    window._takx = createMockBridge({ addCircle: () => 'null' });
    expect(addCircle({ center: { lat: 0, lng: 0 }, radius: 100 })).toBeNull();
  });
});

describe('addEllipse', () => {
  it('calls bridge.addEllipse with center, width, length, angle', () => {
    const spy = vi.fn(() => 'ellipse-uid-1');
    window._takx = createMockBridge({ addEllipse: spy });

    const opts = { center: { lat: 38.0, lng: -77.0 }, width: 500, length: 2000, angle: 45 };
    const uid = addEllipse(opts);

    expect(spy).toHaveBeenCalledWith(JSON.stringify(opts));
    expect(uid).toBe('ellipse-uid-1');
    expect(getManagedShapeUids().has('ellipse-uid-1')).toBe(true);
  });
});

describe('addRectangle', () => {
  it('calls bridge.addRectangle with 4 corner points', () => {
    const spy = vi.fn(() => 'rect-uid-1');
    window._takx = createMockBridge({ addRectangle: spy });

    const opts: RectangleOptions = {
      points: [
        { lat: 38.0, lng: -77.0 },
        { lat: 38.0, lng: -77.1 },
        { lat: 38.1, lng: -77.1 },
        { lat: 38.1, lng: -77.0 },
      ],
      title: 'Test Rect',
    };
    const uid = addRectangle(opts);

    expect(spy).toHaveBeenCalledWith(JSON.stringify(opts));
    expect(uid).toBe('rect-uid-1');
    expect(getManagedShapeUids().has('rect-uid-1')).toBe(true);
  });
});

describe('updateShape', () => {
  it('calls bridge.updateShape with uid and partial options', () => {
    const spy = vi.fn(() => 'true');
    window._takx = createMockBridge({ updateShape: spy });

    const result = updateShape('shape-1', { strokeColor: '#FF00FF00' });

    expect(spy).toHaveBeenCalledWith('shape-1', JSON.stringify({ strokeColor: '#FF00FF00' }));
    expect(result).toBe(true);
  });

  it('returns false when bridge returns false', () => {
    window._takx = createMockBridge({ updateShape: () => 'false' });
    expect(updateShape('bad-uid', {})).toBe(false);
  });
});

describe('removeShape', () => {
  it('calls bridge.removeShape and removes from managed set', () => {
    const spy = vi.fn(() => 'true');
    window._takx = createMockBridge({ addShape: () => 'to-remove', removeShape: spy });

    addShape({ points: [{ lat: 0, lng: 0 }] });
    expect(getManagedShapeUids().has('to-remove')).toBe(true);

    const result = removeShape('to-remove');

    expect(spy).toHaveBeenCalledWith('to-remove');
    expect(result).toBe(true);
    expect(getManagedShapeUids().has('to-remove')).toBe(false);
  });

  it('forgets the uid when the host says false (e.g. the user deleted it in TAKX)', () => {
    window._takx = createMockBridge({ addShape: () => 'gone-in-takx', removeShape: () => 'false' });
    addShape({ points: [{ lat: 0, lng: 0 }] });

    expect(removeShape('gone-in-takx')).toBe(false);
    expect(getManagedShapeUids().has('gone-in-takx')).toBe(false);
  });

  it('keeps the uid when the bridge has no removeShape (nothing was removed)', () => {
    window._takx = createMockBridge({ addShape: () => 'kept-1' });
    addShape({ points: [{ lat: 0, lng: 0 }] });
    window._takx = createCoreBridge();

    expect(() => removeShape('kept-1')).toThrow(BridgeMethodMissingError);
    expect(getManagedShapeUids().has('kept-1')).toBe(true);
  });
});

describe('getPluginShapes', () => {
  it('returns parsed array from bridge', () => {
    const items = [{ uid: 's1', type: 'u-d-f' }];
    window._takx = createMockBridge({ getPluginShapes: () => JSON.stringify(items) });
    expect(getPluginShapes()).toEqual(items);
  });

  it('returns empty array when bridge returns []', () => {
    window._takx = createMockBridge();
    expect(getPluginShapes()).toEqual([]);
  });
});

describe('against a bridge without the shape methods (TAKX before Phase 3)', () => {
  const calls: [string, () => unknown][] = [
    ['addShape', () => addShape({ points: [{ lat: 0, lng: 0 }] })],
    ['addCircle', () => addCircle({ center: { lat: 0, lng: 0 }, radius: 1 })],
    ['addEllipse', () => addEllipse({ center: { lat: 0, lng: 0 }, width: 1, length: 1 })],
    [
      'addRectangle',
      () =>
        addRectangle({
          points: [
            { lat: 0, lng: 0 },
            { lat: 0, lng: 1 },
            { lat: 1, lng: 1 },
            { lat: 1, lng: 0 },
          ],
        }),
    ],
    ['updateShape', () => updateShape('u', {})],
    ['removeShape', () => removeShape('u')],
    ['getPluginShapes', () => getPluginShapes()],
  ];

  it.each(calls)('%s throws BridgeMethodMissingError naming the method', (method, call) => {
    window._takx = createCoreBridge();
    let error: unknown;
    try {
      call();
    } catch (e) {
      error = e;
    }
    expect(error).toBeInstanceOf(BridgeMethodMissingError);
    expect((error as BridgeMethodMissingError).method).toBe(method);
    expect((error as Error).message).toContain(`bridge has no ${method}`);
  });

  it('does not track a uid when addShape throws', () => {
    window._takx = createCoreBridge();
    const before = getManagedShapeUids().size;
    expect(() => addShape({ points: [{ lat: 0, lng: 0 }] })).toThrow(BridgeMethodMissingError);
    expect(getManagedShapeUids().size).toBe(before);
  });

  it('inside TAKX before injection: throws BridgeNotReadyError, never the mock', () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue('Mozilla/5.0 JavaFX/21 TakxReactive/0.1.0');
    try {
      expect(() => addCircle({ center: { lat: 0, lng: 0 }, radius: 1 })).toThrow(BridgeNotReadyError);
    } finally {
      vi.restoreAllMocks();
    }
  });

  it('getManagedShapeUids needs no bridge', () => {
    window._takx = createCoreBridge();
    expect(() => getManagedShapeUids()).not.toThrow();
  });
});

describe('outside any host (mock)', () => {
  it('answers every shape call', () => {
    vi.spyOn(console, 'log').mockImplementation(() => {});
    try {
      const uid = addCircle({ center: { lat: 0, lng: 0 }, radius: 10, uid: 'mock-c' });
      expect(uid).toBe('mock-c');
      expect(updateShape('mock-c', { radius: 20 })).toBe(true);
      expect(getPluginShapes()).toEqual([]);
      expect(removeShape('mock-c')).toBe(true);
    } finally {
      vi.restoreAllMocks();
    }
  });
});
