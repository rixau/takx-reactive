import { describe, it, expect, vi } from 'vitest';
import { renderHook, act } from '@testing-library/react';
import { createMockBridge } from '../setup';
import { emitFromNative } from '../helpers';

function loadModules() {
  return import('../../index');
}

// BHV-HO-46: atak-reactive's useAtakEvent kept the first render's callback (useCallback(callback, [])), so a handler
// that closed over props or state saw stale values. The TAKX SDK calls the latest one without re-subscribing.
describe('useAtakEvent', () => {
  it('calls the latest render’s callback', async () => {
    window._takx = createMockBridge();
    const { useAtakEvent } = await loadModules();
    const first = vi.fn();
    const second = vi.fn();
    const { rerender } = renderHook(({ cb }) => useAtakEvent('mapClick', cb), { initialProps: { cb: first } });
    rerender({ cb: second });

    act(() => emitFromNative('mapClick', { lat: 1, lng: 2 }));

    expect(first).not.toHaveBeenCalled();
    expect(second).toHaveBeenCalledWith({ lat: 1, lng: 2 });
  });

  it('stops calling after unmount and re-subscribes when the event changes', async () => {
    window._takx = createMockBridge();
    const { useAtakEvent } = await loadModules();
    const cb = vi.fn();
    const { rerender, unmount } = renderHook(({ ev }) => useAtakEvent(ev, cb), {
      initialProps: { ev: 'mapClick' as 'mapClick' | 'mapLongPress' },
    });
    rerender({ ev: 'mapLongPress' });
    act(() => emitFromNative('mapClick', { lat: 1, lng: 2 }));
    act(() => emitFromNative('mapLongPress', { lat: 3, lng: 4 }));
    expect(cb).toHaveBeenCalledTimes(1);
    expect(cb).toHaveBeenCalledWith({ lat: 3, lng: 4 });
    unmount();
    act(() => emitFromNative('mapLongPress', { lat: 5, lng: 6 }));
    expect(cb).toHaveBeenCalledTimes(1);
  });
});
