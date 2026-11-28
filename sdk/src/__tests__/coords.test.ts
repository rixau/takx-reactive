import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { act, renderHook } from '@testing-library/react';
import { createCoreBridge, createMockBridge } from './setup';
import {
  BridgeMethodMissingError,
  BridgeNotReadyError,
  distanceTo,
  formatCoordinate,
  fromMGRS,
  fromUTM,
  getCoordinateFormat,
  isSupported,
  toMGRS,
  toUTM,
  useCoordinateFormat,
} from '../index';

/**
 * The atak-reactive coordinate API (#28). Conversions and distance run in TypeScript (geo.test.ts checks the
 * maths against ATAK and reference libraries); only getCoordinateFormat reads the bridge.
 */

const LRM = '\u200e';
const JAVAFX_UA = 'Mozilla/5.0 AppleWebKit (KHTML, like Gecko) JavaFX/21 TakxReactive/0.1.0';

let warn: { mock: { calls: unknown[][] } };
beforeEach(() => {
  warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
});
afterEach(() => {
  vi.restoreAllMocks();
});

/**
 * A bridge that still carries atak-reactive's conversion methods (NativeBridge no longer has them, #28/#31), each
 * failing the test if called.
 */
function bridgeWithFormat(format: string) {
  const fail = () => {
    throw new Error('conversions must not call the bridge');
  };
  const legacy = { toMGRS: fail, toUTM: fail, fromMGRS: fail, fromUTM: fail, formatCoordinate: fail, distanceTo: fail };
  return { ...createMockBridge({ getCoordinateFormat: () => format }), ...legacy };
}

describe('coordinate conversions (pure TypeScript)', () => {
  it("toMGRS returns ATAK's string, without a bridge call", () => {
    window._takx = bridgeWithFormat('dd');
    expect(toMGRS(38.8977, -77.0365)).toBe(`18S${LRM} UJ${LRM} 23394${LRM} 07395`);
  });

  it("toUTM returns ATAK's string", () => {
    window._takx = bridgeWithFormat('dd');
    expect(toUTM(38.8977, -77.0365)).toBe(`18S${LRM} 323394${LRM} 4307395`);
  });

  it('work on a TAKX bridge without coordinate methods (today, before Phase 3)', () => {
    window._takx = createCoreBridge();
    expect(toMGRS(38.8977, -77.0365)).not.toBe('');
    expect(fromMGRS('18SUJ2339407395')).not.toBeNull();
    expect(distanceTo({ lat: 38, lng: -77 }, { lat: 39, lng: -77 })).not.toBeNull();
    expect(warn.mock.calls).toHaveLength(0);
  });

  it('work inside TAKX before window._takx is injected', () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(JAVAFX_UA);
    expect(toUTM(38.8977, -77.0365)).toBe(`18S${LRM} 323394${LRM} 4307395`);
    expect(fromUTM('18S 323394 4307395')).not.toBeNull();
  });

  it("return '' for invalid input and the polar regions (ATAK's error value)", () => {
    expect(toMGRS(NaN, 0)).toBe('');
    expect(toMGRS(91, 0)).toBe('');
    expect(toUTM(0, 200)).toBe('');
    expect(toMGRS(85, 0)).toBe('');
    expect(toUTM(-81, 0)).toBe('');
  });

  it('fromMGRS parses to a GeoPoint', () => {
    const result = fromMGRS('18SUJ2339407395');
    expect(result).not.toBeNull();
    expect(result!.lat).toBeCloseTo(38.8977, 4);
    expect(result!.lng).toBeCloseTo(-77.0365, 4);
    expect(Object.keys(result!).sort()).toEqual(['lat', 'lng']);
  });

  it('fromMGRS returns null on invalid input', () => {
    expect(fromMGRS('invalid')).toBeNull();
    expect(fromMGRS('garbage')).toBeNull();
    expect(fromMGRS('')).toBeNull();
  });

  it("fromMGRS / fromUTM round-trip toMGRS / toUTM (the Test page's check)", () => {
    const m = fromMGRS(toMGRS(38.8977, -77.0365));
    expect(Math.abs(m!.lat - 38.8977)).toBeLessThan(0.0001);
    const u = fromUTM(toUTM(38.8977, -77.0365));
    expect(Math.abs(u!.lat - 38.8977)).toBeLessThan(0.0001);
    expect(Math.abs(u!.lng + 77.0365)).toBeLessThan(0.0001);
  });

  it('decodes near the antimeridian to a point the SDK accepts again', () => {
    const p = fromMGRS(toMGRS(0, -179.999999))!;
    expect(p.lng).toBeGreaterThanOrEqual(-180);
    expect(distanceTo(p, { lat: 0, lng: -179.999999 })!.distance).toBeLessThan(1.5);
    expect(toMGRS(p.lat, p.lng)).not.toBe('');
    const q = fromMGRS('01CAN')!;
    expect(q.lng).toBeCloseTo(164.4201, 3);
    expect(distanceTo(q, { lat: q.lat, lng: q.lng })).not.toBeNull();
  });

  it('fromUTM returns null on invalid input', () => {
    expect(fromUTM('garbage')).toBeNull();
    expect(fromUTM('18S 323394')).toBeNull();
  });
});

describe('distanceTo', () => {
  it('returns distance in metres and the bearing from p1 to p2 (BHV-GE-31)', () => {
    const result = distanceTo({ lat: 38, lng: -77 }, { lat: 39, lng: -77 });
    expect(result).not.toBeNull();
    expect(result!.distance).toBeCloseTo(111005.97, 1);
    expect(result!.bearing).toBe(0);
    expect(distanceTo({ lat: 39, lng: -77 }, { lat: 38, lng: -77 })!.bearing).toBeCloseTo(180, 9);
  });

  it('ignores alt', () => {
    expect(distanceTo({ lat: 38, lng: -77, alt: 0 }, { lat: 39, lng: -77, alt: 9000 })).toEqual(
      distanceTo({ lat: 38, lng: -77 }, { lat: 39, lng: -77 }),
    );
  });

  it('returns null for invalid points', () => {
    expect(distanceTo({ lat: NaN, lng: 0 }, { lat: 0, lng: 0 })).toBeNull();
    expect(distanceTo({ lat: 0, lng: 0 }, { lat: 91, lng: 0 })).toBeNull();
    expect(distanceTo(null as never, { lat: 0, lng: 0 })).toBeNull();
  });
});

describe('getCoordinateFormat', () => {
  it('returns the bridge preference', () => {
    window._takx = createMockBridge({ getCoordinateFormat: () => 'mgrs' });
    expect(getCoordinateFormat()).toBe('mgrs');
  });

  it("reads an unknown value as 'dd'", () => {
    window._takx = createMockBridge({ getCoordinateFormat: () => 'MGRS' });
    expect(getCoordinateFormat()).toBe('dd');
  });

  it('throws BridgeMethodMissingError on a bridge without it (so a check can skip, rule 5)', () => {
    window._takx = createCoreBridge();
    expect(() => getCoordinateFormat()).toThrow(BridgeMethodMissingError);
    expect(isSupported('getCoordinateFormat')).toBe(false);
  });

  it('throws BridgeNotReadyError inside TAKX before injection', () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(JAVAFX_UA);
    expect(() => getCoordinateFormat()).toThrow(BridgeNotReadyError);
  });

  it("is answered by the mock outside any host ('dd')", () => {
    expect(getCoordinateFormat()).toBe('dd');
  });
});

describe('formatCoordinate', () => {
  const point = [38.8977, -77.0365] as const;

  it.each([
    ['dd', `N${LRM} 38.89770\u00b0${LRM} ${LRM} W${LRM} 77.03650\u00b0`],
    ['dm', `N${LRM} 38\u00b0${LRM} 53.8620'${LRM} ${LRM} W${LRM} 77\u00b0${LRM} 02.1900'`],
    ['dms', `N${LRM} 38\u00b0${LRM} 53'${LRM} 51.72"${LRM} ${LRM} W${LRM} 77\u00b0${LRM} 02'${LRM} 11.40"`],
    ['mgrs', `18S${LRM} UJ${LRM} 23394${LRM} 07395`],
    ['utm', `18S${LRM} 323394${LRM} 4307395`],
  ])('formats in the preferred format: %s', (format, expected) => {
    window._takx = bridgeWithFormat(format);
    expect(formatCoordinate(...point)).toBe(expected);
  });

  it("uses 'dd' when the bridge lacks getCoordinateFormat, with one warning, and doesn't throw", () => {
    window._takx = createCoreBridge();
    expect(formatCoordinate(...point)).toBe(`N${LRM} 38.89770\u00b0${LRM} ${LRM} W${LRM} 77.03650\u00b0`);
    formatCoordinate(...point);
    expect(warn.mock.calls.filter((c) => String(c[0]).includes('getCoordinateFormat')).length).toBeLessThanOrEqual(1);
  });

  it("uses 'dd' inside TAKX before injection", () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(JAVAFX_UA);
    expect(formatCoordinate(...point).startsWith(`N${LRM} 38.89770`)).toBe(true);
  });

  it("falls back to ATAK's 'lat, lng' (6 decimals) where the format has no value or input is invalid", () => {
    window._takx = bridgeWithFormat('mgrs');
    expect(formatCoordinate(88, 10)).toBe('88.000000, 10.000000');
    window._takx = bridgeWithFormat('dd');
    expect(formatCoordinate(NaN, 10)).toBe('NaN, 10.000000');
  });
});

describe('useCoordinateFormat', () => {
  it('returns the format on mount', () => {
    window._takx = createMockBridge({ getCoordinateFormat: () => 'utm' });
    const { result } = renderHook(() => useCoordinateFormat());
    expect(result.current).toBe('utm');
  });

  it("returns 'dd' without throwing on a bridge without the method", () => {
    window._takx = createCoreBridge();
    const { result } = renderHook(() => useCoordinateFormat());
    expect(result.current).toBe('dd');
  });

  it('re-reads on takxready (TAKX injects the bridge after the page loads)', async () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(JAVAFX_UA);
    const { result, unmount } = renderHook(() => useCoordinateFormat());
    expect(result.current).toBe('dd');
    window._takx = createMockBridge({ getCoordinateFormat: () => 'dms' });
    await act(async () => window.dispatchEvent(new Event('takxready')));
    expect(result.current).toBe('dms');
    unmount();
  });
});
