import { useEffect, useState } from 'react';
import { describe, it, expect, vi } from 'vitest';
import { act, renderHook } from '@testing-library/react';
import { on, off } from '../index';
import { emitFromNative, makeMapItem, makeCotEvent } from './helpers';
import { createMockBridge } from './setup';

/** The test setup the domain tickets build on: jsdom, React Testing Library, the helpers. */
describe('test setup', () => {
  it('renders a hook that listens for a native event, and unsubscribes on unmount', () => {
    const subscribe = vi.fn();
    const unsubscribe = vi.fn();
    window._takx = createMockBridge({ subscribe, unsubscribe });

    const { result, unmount } = renderHook(() => {
      const [v, setV] = useState<boolean | null>(null);
      useEffect(() => {
        const h = (x: boolean) => setV(x);
        on('dropDownVisible', h);
        return () => off('dropDownVisible', h);
      }, []);
      return v;
    });

    expect(subscribe).toHaveBeenCalledWith('dropDownVisible');
    act(() => emitFromNative('dropDownVisible', false));
    expect(result.current).toBe(false);
    unmount();
    expect(unsubscribe).toHaveBeenCalledWith('dropDownVisible');
  });

  it('starts each test without a bridge or panel object', () => {
    expect(window._takx).toBeUndefined();
    expect(window._takxPanel).toBeUndefined();
  });

  it('makes distinct fixtures', () => {
    expect(makeMapItem().uid).not.toBe(makeMapItem().uid);
    expect(makeCotEvent({ callsign: 'X' }).callsign).toBe('X');
  });
});
