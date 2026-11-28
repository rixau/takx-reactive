import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { callBridge, hasBridgeMethod } from '../bridge/native';
import { BridgeNotReadyError, BridgeUnavailableError, getVersionInfo, isSupported } from '../index';
import { BridgeMethodMissingError } from '../index';
import { mockBridge } from '../mock';
import { createCoreBridge, createMockBridge } from './setup';

beforeEach(() => {
  vi.spyOn(console, 'log').mockImplementation(() => {});
  vi.spyOn(console, 'warn').mockImplementation(() => {});
});

describe('callBridge', () => {
  it('fails with a catchable error naming the method and the bridge version when window._takx lacks it', () => {
    // A TAKX bridge before Phase 3: versions and subscribe only.
    window._takx = createCoreBridge({ getBridgeVersion: () => '0.1.0' });

    let caught: unknown;
    try {
      callBridge('addMarker', '{}');
    } catch (e) {
      caught = e;
    }
    expect(caught).toBeInstanceOf(BridgeMethodMissingError);
    expect(caught).toBeInstanceOf(Error);
    const err = caught as BridgeMethodMissingError;
    expect(err.name).toBe('BridgeMethodMissingError');
    expect(err.method).toBe('addMarker');
    expect(err.bridgeVersion).toBe('0.1.0');
    expect(err.message).toContain('bridge has no addMarker');
    expect(err.message).toContain('0.1.0');
    expect(err.message).not.toMatch(/is not a function/);
  });

  it('reports the version as unknown when the bridge cannot say', () => {
    window._takx = createCoreBridge({
      getBridgeVersion: () => {
        throw new Error('no');
      },
    });
    expect(() => callBridge('getSelfLocation')).toThrow(/bridge has no getSelfLocation \(bridge version unknown/);
  });

  it('calls the injected method with its arguments and the bridge as `this`', () => {
    const bridge = createMockBridge();
    const updateMarker = vi.fn(function (this: unknown) {
      expect(this).toBe(bridge);
      return 'true';
    });
    bridge.updateMarker = updateMarker;
    window._takx = bridge;

    expect(callBridge('updateMarker', 'uid-1', '{"lat":1}')).toBe('true');
    expect(updateMarker).toHaveBeenCalledWith('uid-1', '{"lat":1}');
  });

  it('outside any host (a browser, jsdom), uses the mock, which has every method', () => {
    expect(callBridge('getMapCenter')).toBe(JSON.stringify({ lat: 38.8977, lng: -77.0365 }));
    expect(callBridge('getBridgeVersion')).toBe('mock');
  });

  it('hasBridgeMethod tells a present method from a missing one', () => {
    window._takx = createCoreBridge();
    expect(hasBridgeMethod('subscribe')).toBe(true);
    expect(hasBridgeMethod('closeDropdown')).toBe(false);
    delete window._takx;
    expect(hasBridgeMethod('closeDropdown')).toBe(true);
  });
});

describe('mock bridge', () => {
  it('implements every NativeBridge method', () => {
    for (const method of Object.keys(createMockBridge())) {
      expect(typeof (mockBridge as unknown as Record<string, unknown>)[method], method).toBe('function');
    }
  });

  it('keeps the version mock', () => {
    expect(mockBridge.getBridgeVersion()).toBe('mock');
  });
});

const JAVAFX_UA =
  'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/619.1 (KHTML, like Gecko) JavaFX/21.0.5 Safari/619.1';

describe('inside TAKX before window._takx is injected', () => {
  beforeEach(() => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(JAVAFX_UA);
    localStorage.clear();
  });
  afterEach(() => vi.restoreAllMocks());

  it('never answers from the mock: reads and writes throw BridgeNotReadyError', () => {
    expect(() => callBridge('getSelfLocation')).toThrow(BridgeNotReadyError);
    let caught: unknown;
    try {
      callBridge('setPreference', 'k', 'v');
    } catch (e) {
      caught = e;
    }
    expect(caught).toBeInstanceOf(BridgeUnavailableError);
    expect((caught as BridgeNotReadyError).method).toBe('setPreference');
    expect((caught as Error).message).toContain('bridge not ready: setPreference');
    expect(localStorage.getItem('mock_pref_k')).toBeNull(); // the mock's write never happened
    expect(hasBridgeMethod('getSelfLocation')).toBe(false);
  });

  it('calls the injected bridge once it arrives', () => {
    window._takx = createMockBridge({ getMapCenter: () => '{"lat":1,"lng":2}' });
    expect(callBridge('getMapCenter')).toBe('{"lat":1,"lng":2}');
  });

  it('getVersionInfo still answers, reporting native false', () => {
    expect(getVersionInfo()).toMatchObject({ native: false });
  });
});

describe('host detection', () => {
  afterEach(() => vi.restoreAllMocks());

  it("recognises TAKX by the runtime's TakxReactive token, even without JavaFX in the user agent", () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue('Mozilla/5.0 AppleWebKit/619.1 TakxReactive/0.1.0');
    expect(() => callBridge('getSelfLocation')).toThrow(BridgeNotReadyError);
    expect(isSupported('getSelfLocation')).toBe(false);
  });

  it('errors loudly at takxready when the mock answered feature calls in a page that turned out to be TAKX', () => {
    // A host check that missed: no token in the user agent, so the mock answered.
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue('Mozilla/5.0 SomethingElse');
    const error = vi.spyOn(console, 'error').mockImplementation(() => {});
    window.dispatchEvent(new Event('takxready')); // flush what earlier tests in this module had the mock answer
    error.mockClear();
    callBridge('getSelfLocation');
    callBridge('setPreference', 'k', 'v');
    callBridge('getBridgeVersion'); // core: not a feature call

    window._takx = createMockBridge();
    window.dispatchEvent(new Event('takxready'));
    expect(error).toHaveBeenCalledTimes(1);
    const msg = String(error.mock.calls[0]![0]);
    expect(msg).toContain('mock bridge answered getSelfLocation, setPreference before TAKX injected');
    expect(msg).not.toContain('getBridgeVersion');

    window.dispatchEvent(new Event('takxready')); // reported once
    expect(error).toHaveBeenCalledTimes(1);
  });
});

describe('isSupported', () => {
  it('is exported, probes without calling, and tells a working empty feature from a missing one', () => {
    const getMapGroups = vi.fn(() => '[]');
    window._takx = createMockBridge({ getMapGroups });
    expect(isSupported('getMapGroups')).toBe(true);
    expect(getMapGroups).not.toHaveBeenCalled();

    window._takx = createCoreBridge();
    expect(isSupported('getMapGroups')).toBe(false);
  });
});
