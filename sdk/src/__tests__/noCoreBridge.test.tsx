import { act, renderHook } from '@testing-library/react';
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';

/**
 * The SDK in a panel without a core bridge (#188): inside TAKX the runtime injects `window._takxPanel` and the
 * plugin's own bridges, then `takxready`, but no `window._takx`. Importing the SDK never throws; plain functions throw
 * `NoCoreBridgeError` (a `BridgeUnavailableError`); hooks return their empty values; never the mock; events on the
 * runtime's channel still arrive.
 */

const TAKX_UA = 'Mozilla/5.0 AppleWebKit (KHTML, like Gecko) JavaFX/21 TakxReactive/0.2.0';

let warn: { mock: { calls: unknown[][] } };

beforeEach(() => {
  vi.resetModules();
  vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(TAKX_UA);
  vi.spyOn(console, 'log').mockImplementation(() => {});
  warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
  vi.spyOn(console, 'error').mockImplementation(() => {});
});
afterEach(() => {
  vi.restoreAllMocks();
  delete (window as { _myBridge?: unknown })._myBridge;
});

/** What the runtime injects into a page of a custom-bridges-only panel, then takxready. */
function injectWithoutCore(): void {
  window._takxPanel = { isVisible: () => true };
  (window as { _myBridge?: unknown })._myBridge = Object.freeze({ who: () => 'mine' });
  window.dispatchEvent(new Event('takxready'));
}

describe('a panel without a core bridge', () => {
  it('importing the SDK does not throw, before or after the injection', async () => {
    const before = await import('../index');
    expect(before.isNative()).toBe(false);
    injectWithoutCore();
    vi.resetModules();
    const after = await import('../index');
    expect(after.isNative()).toBe(false);
    expect(window._takx).toBeUndefined();
  });

  it('plain functions throw NoCoreBridgeError naming the method, never the mock', async () => {
    const sdk = await import('../index');
    injectWithoutCore();
    for (const [method, call] of [
      ['addMarker', () => sdk.addMarker({ lat: 1, lng: 2, title: 't' })],
      ['setPreference', () => sdk.setPreference('k', 'v')],
      ['sendCot', () => sdk.sendCot({ uid: 'u', type: 'a-f-G', lat: 0, lng: 0 } as never, 'local' as never)],
      ['getSelfLocation', () => sdk.getSelfLocation()],
    ] as [string, () => unknown][]) {
      let err: unknown;
      try {
        call();
      } catch (e) {
        err = e;
      }
      expect(err, method).toBeInstanceOf(sdk.NoCoreBridgeError);
      expect(err, method).toBeInstanceOf(sdk.BridgeUnavailableError);
      expect((err as InstanceType<typeof sdk.NoCoreBridgeError>).method).toBe(method);
      expect((err as Error).message).toContain('no core bridge');
    }
    expect(sdk.isSupported('addMarker')).toBe(false);
  });

  it('before the injection it is still "not ready", not "no core bridge"', async () => {
    const sdk = await import('../index');
    expect(() => sdk.getPreference('k')).toThrow(sdk.BridgeNotReadyError);
    expect(() => sdk.getPreference('k')).not.toThrow(sdk.NoCoreBridgeError);
  });

  it('hooks return their empty values and warn once per method', async () => {
    const sdk = await import('../index');
    injectWithoutCore();
    const loc = renderHook(() => sdk.useSelfLocation());
    const pref = renderHook(() => sdk.usePreference('unit'));
    const items = renderHook(() => sdk.useMapItems());
    expect(loc.result.current).toBeNull();
    expect(pref.result.current[0]).toBeNull();
    expect(items.result.current).toEqual([]);
    await act(async () => pref.result.current[1]('feet'));
    await act(async () => window.dispatchEvent(new Event('takxready'))); // a re-injection re-reads: still nothing
    expect(loc.result.current).toBeNull();
    const messages = warn.mock.calls.map((c) => String(c[0]));
    for (const m of ['getSelfLocation', 'getPreference', 'setPreference']) {
      expect(messages.filter((x) => x.includes(`no core bridge: ${m} `)), m).toHaveLength(1);
    }
    loc.unmount();
    pref.unmount();
    items.unmount();
  });

  it("the plugin's own events still arrive on the runtime's channel", async () => {
    const sdk = await import('../index');
    injectWithoutCore();
    const got: unknown[] = [];
    sdk.on<{ n: number }>('my-event', (d) => got.push(d));
    window.dispatchEvent(new CustomEvent('takx:my-event', { detail: { n: 1 } }));
    expect(got).toEqual([{ n: 1 }]);
    // subscribeHostEvent needs the core bridge: a warning, no throw.
    expect(() => sdk.subscribeHostEvent('other-plugin/topic', () => {})).not.toThrow();
    expect(warn.mock.calls.map((c) => String(c[0])).some((m) => m.includes('no core bridge: subscribeHostEvent'))).toBe(true);
  });

  it('getVersionInfo does not throw and reports native: false', async () => {
    const sdk = await import('../index');
    injectWithoutCore();
    const v = sdk.getVersionInfo();
    expect(v.native).toBe(false);
    expect(typeof v.sdk).toBe('string');
  });
});
