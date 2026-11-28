// Ported from @atak-reactive/sdk's dropdown.test.ts for what 0.1.0 keeps (closeDropdown, useDropdownVisible).
// setDropdownSize/getDropdownSize/useDropdownSize are deferred and setNavVisible/getNavVisible/useNavVisible are
// Android-only (docs/decisions/25-sdk-port-scope.md), so their tests aren't ported.
import { describe, it, expect, vi, afterEach } from 'vitest';
import { renderHook, act } from '@testing-library/react';
import { createCoreBridge, createMockBridge } from './setup';
import { emitFromNative } from './helpers';
import { closeDropdown } from '../bridge/dropdown';
import { useDropdownVisible } from '../hooks/useDropdown';
import * as sdk from '../index';

const JAVAFX_UA = 'Mozilla/5.0 AppleWebKit (KHTML, like Gecko) JavaFX/21 Safari/619.1 TakxReactive/0.1.0';

afterEach(() => {
  vi.restoreAllMocks();
});

describe('closeDropdown', () => {
  it('calls bridge closeDropdown', () => {
    const spy = vi.fn();
    window._takx = createMockBridge({ closeDropdown: spy });
    closeDropdown();
    expect(spy).toHaveBeenCalledTimes(1);
  });

  it('does not throw on a bridge without closeDropdown (TAKX before Phase 3), and warns once', () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    window._takx = createCoreBridge();
    expect(() => closeDropdown()).not.toThrow();
    expect(() => closeDropdown()).not.toThrow();
    const messages = warn.mock.calls.map((c) => String(c[0]));
    expect(messages.filter((m) => m.includes('bridge has no closeDropdown'))).toHaveLength(1);
    expect(sdk.isSupported('closeDropdown')).toBe(false);
  });

  it('does not throw inside TAKX before window._takx is injected', () => {
    vi.spyOn(console, 'warn').mockImplementation(() => {});
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(JAVAFX_UA);
    expect(() => closeDropdown()).not.toThrow();
  });

  it('uses the mock outside any host', () => {
    const log = vi.spyOn(console, 'log').mockImplementation(() => {});
    expect(() => closeDropdown()).not.toThrow();
    expect(log.mock.calls.some((c) => c.map(String).join(' ').includes('closeDropdown'))).toBe(true);
  });
});

describe('useDropdownVisible', () => {
  it('returns true initially without window._takxPanel (a browser)', () => {
    const { result } = renderHook(() => useDropdownVisible());
    expect(result.current).toBe(true);
  });

  it('seeds from window._takxPanel.isVisible(): hidden at mount -> false', () => {
    window._takx = createMockBridge();
    window._takxPanel = { isVisible: () => false };
    const renders: boolean[] = [];
    const { result } = renderHook(() => {
      const v = useDropdownVisible();
      renders.push(v);
      return v;
    });
    expect(renders[0]).toBe(false); // the first render already says hidden, not atak-reactive's `true`
    expect(result.current).toBe(false);
  });

  it('seeds true from a visible panel', () => {
    window._takx = createMockBridge();
    window._takxPanel = { isVisible: () => true };
    const { result } = renderHook(() => useDropdownVisible());
    expect(result.current).toBe(true);
  });

  it('updates when dropDownVisible event fires', () => {
    window._takx = createMockBridge();
    window._takxPanel = { isVisible: () => true };
    const { result } = renderHook(() => useDropdownVisible());

    act(() => {
      emitFromNative('dropDownVisible', false);
    });
    expect(result.current).toBe(false);

    act(() => {
      emitFromNative('dropDownVisible', true);
    });
    expect(result.current).toBe(true);
  });

  it('re-reads isVisible() after subscribing, so a change between the first read and the subscription is kept', () => {
    // The panel is visible at the render-time read and hidden by the time the effect runs; its event went out
    // before anything listened. Each read records whether dropDownVisible was subscribed at that moment.
    const subscribed = new Set<string>();
    window._takx = createMockBridge({
      subscribe: (e: string) => void subscribed.add(e),
      unsubscribe: (e: string) => void subscribed.delete(e),
    });
    const reads: boolean[] = [];
    let visible = true;
    window._takxPanel = {
      isVisible: () => {
        reads.push(subscribed.has('dropDownVisible'));
        const v = visible;
        visible = false;
        return v;
      },
    };

    const { result } = renderHook(() => useDropdownVisible());
    expect(result.current).toBe(false);
    expect(reads[0]).toBe(false); // seed, during render
    expect(reads.at(-1)).toBe(true); // re-read, after subscribing
  });

  it('re-reads after subscribing in the other direction: hidden at render, shown before the subscription -> true', () => {
    const subscribed = new Set<string>();
    window._takx = createMockBridge({
      subscribe: (e: string) => void subscribed.add(e),
      unsubscribe: (e: string) => void subscribed.delete(e),
    });
    const reads: boolean[] = [];
    let visible = false;
    window._takxPanel = {
      isVisible: () => {
        reads.push(subscribed.has('dropDownVisible'));
        const v = visible;
        visible = true;
        return v;
      },
    };
    const renders: boolean[] = [];
    const { result } = renderHook(() => {
      const v = useDropdownVisible();
      renders.push(v);
      return v;
    });
    expect(renders[0]).toBe(false);
    expect(result.current).toBe(true);
    expect(reads.at(-1)).toBe(true);
  });

  it('re-reads on takxready in both directions', () => {
    window._takx = createMockBridge();
    let visible = false;
    window._takxPanel = { isVisible: () => visible };
    const { result } = renderHook(() => useDropdownVisible());
    expect(result.current).toBe(false);

    visible = true;
    act(() => {
      window.dispatchEvent(new Event('takxready'));
    });
    expect(result.current).toBe(true);

    visible = false;
    act(() => {
      window.dispatchEvent(new Event('takxready'));
    });
    expect(result.current).toBe(false);
  });

  it('re-reads on takxready: a page that renders before _takxPanel is injected gets the real state', () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(JAVAFX_UA);
    const { result } = renderHook(() => useDropdownVisible());
    expect(result.current).toBe(true);

    window._takx = createMockBridge();
    window._takxPanel = { isVisible: () => false };
    act(() => {
      window.dispatchEvent(new Event('takxready'));
    });
    expect(result.current).toBe(false);
  });

  it('keeps the current value and does not throw when isVisible() fails', () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    window._takx = createMockBridge();
    window._takxPanel = {
      isVisible: () => {
        throw new Error('boom');
      },
    };
    const { result } = renderHook(() => useDropdownVisible());
    expect(result.current).toBe(true);
    expect(warn).toHaveBeenCalled();
  });

  it('stops listening on unmount', () => {
    const unsubscribe = vi.fn();
    window._takx = createMockBridge({ unsubscribe });
    const read = vi.fn(() => true);
    window._takxPanel = { isVisible: read };
    const { result, unmount } = renderHook(() => useDropdownVisible());
    unmount();
    expect(unsubscribe).toHaveBeenCalledWith('dropDownVisible');

    const calls = read.mock.calls.length;
    window.dispatchEvent(new Event('takxready'));
    expect(read.mock.calls.length).toBe(calls);
    expect(result.current).toBe(true);
  });
});

describe('panel exports', () => {
  it('exports closeDropdown and useDropdownVisible, and none of the dropped or deferred panel exports', () => {
    expect(typeof sdk.closeDropdown).toBe('function');
    expect(typeof sdk.useDropdownVisible).toBe('function');
    for (const name of [
      'setDropdownSize',
      'getDropdownSize',
      'useDropdownSize',
      'setNavVisible',
      'getNavVisible',
      'useNavVisible',
      'useBackHandler',
      'setBackHandlerEnabled',
      'useRadialMenu',
    ]) {
      expect(sdk, name).not.toHaveProperty(name);
    }
  });
});
