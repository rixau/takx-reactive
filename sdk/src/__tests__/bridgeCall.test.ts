import { describe, it, expect, vi, beforeEach } from 'vitest';
import { callBridge, hasBridgeMethod } from '../bridge/native';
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

  it('uses the mock, which has every method, until window._takx is injected', () => {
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
