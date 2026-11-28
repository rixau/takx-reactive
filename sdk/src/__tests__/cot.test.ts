import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { renderHook, act } from '@testing-library/react';
import { createCoreBridge, createMockBridge } from './setup';
import { makeCotEvent, emitFromNative } from './helpers';
import { sendCot, sendCotToContacts, useCotStream, useCotEvent, cotStore } from '../index';
import { BridgeMethodMissingError, BridgeNotReadyError } from '../bridge/native';
import type { CotEventData } from '../types';

// Ported from atak-reactive's __tests__/cot.test.ts (window._atak → window._takx), plus the TAKX cases: a bridge
// without the CoT methods, and window._takx arriving after the store started.

/** An outbound event: `stale` is seconds from now on send (docs/decisions/27-shapes-and-cot-port.md). */
function outbound(overrides?: Partial<CotEventData>): CotEventData {
  return makeCotEvent({ stale: 300, ...overrides });
}

const TAKX_UA = 'Mozilla/5.0 AppleWebKit (KHTML, like Gecko) JavaFX/21 Safari/619.1 TakxReactive/0.1.0';

let warn: { mock: { calls: unknown[][] } };
beforeEach(() => {
  warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
  vi.spyOn(console, 'log').mockImplementation(() => {});
});
afterEach(() => {
  vi.restoreAllMocks();
});

describe('CoT messaging', () => {
  describe('stream lifecycle', () => {
    it('startCotStream called on first useCotStream mount', () => {
      const startFn = vi.fn();
      window._takx = createMockBridge({ startCotStream: startFn });

      renderHook(() => useCotStream());

      expect(startFn).toHaveBeenCalledTimes(1);
    });

    it('stopCotStream called when last useCotStream unmounts', () => {
      const stopFn = vi.fn();
      window._takx = createMockBridge({ stopCotStream: stopFn });

      const { unmount } = renderHook(() => useCotStream());

      unmount();
      expect(stopFn).toHaveBeenCalledTimes(1);
    });

    it('multiple useCotStream hooks share one stream', () => {
      const startFn = vi.fn();
      const stopFn = vi.fn();
      window._takx = createMockBridge({ startCotStream: startFn, stopCotStream: stopFn });

      const hook1 = renderHook(() => useCotStream());
      const hook2 = renderHook(() => useCotStream());

      expect(startFn).toHaveBeenCalledTimes(1);

      hook1.unmount();
      expect(stopFn).not.toHaveBeenCalled();

      hook2.unmount();
      expect(stopFn).toHaveBeenCalledTimes(1);
    });

    it('filtered and raw subscribers share one stream', () => {
      const startFn = vi.fn();
      const stopFn = vi.fn();
      window._takx = createMockBridge({ startCotStream: startFn, stopCotStream: stopFn });

      const stream = renderHook(() => useCotStream({ type: 'a-f-*' }));
      const raw = renderHook(() => useCotEvent(() => {}));
      expect(startFn).toHaveBeenCalledTimes(1);

      stream.unmount();
      expect(stopFn).not.toHaveBeenCalled();
      raw.unmount();
      expect(stopFn).toHaveBeenCalledTimes(1);
    });

    it('a second unsubscribe call does not stop the stream twice', () => {
      const stopFn = vi.fn();
      window._takx = createMockBridge({ stopCotStream: stopFn });

      const unsub = cotStore.subscribe(undefined, () => {});
      unsub();
      unsub();
      expect(stopFn).toHaveBeenCalledTimes(1);
    });

    it('drops the cotReceived subscription when the last subscriber leaves, and subscribes again on the next', () => {
    const subscribe = vi.fn();
    const unsubscribe = vi.fn();
    window._takx = createMockBridge({ subscribe, unsubscribe });

    const stream = renderHook(() => useCotStream());
    const raw = renderHook(() => useCotEvent(() => {}));
    expect(subscribe).toHaveBeenCalledWith('cotReceived');
    expect(subscribe).toHaveBeenCalledTimes(1);

    stream.unmount();
    expect(unsubscribe).not.toHaveBeenCalled();
    raw.unmount();
    expect(unsubscribe).toHaveBeenCalledWith('cotReceived');
    expect(unsubscribe).toHaveBeenCalledTimes(1);

    const callback = vi.fn();
    renderHook(() => useCotEvent(callback));
    expect(subscribe).toHaveBeenCalledTimes(2);
    act(() => {
      emitFromNative('cotReceived', [makeCotEvent({ uid: 'again' })]);
    });
    expect(callback).toHaveBeenCalledTimes(1);
  });

  it('restarts after a full stop', () => {
      const startFn = vi.fn();
      window._takx = createMockBridge({ startCotStream: startFn });

      cotStore.subscribe(undefined, () => {})();
      cotStore.subscribe(undefined, () => {});
      expect(startFn).toHaveBeenCalledTimes(2);
    });
  });

  describe('receiving', () => {
    it('inbound cotReceived event populates useCotStream', () => {
      window._takx = createMockBridge();

      const { result } = renderHook(() => useCotStream());
      expect(result.current).toHaveLength(0);

      act(() => {
        emitFromNative('cotReceived', [makeCotEvent({ uid: 'unit-1' })]);
      });

      expect(result.current).toHaveLength(1);
      expect(result.current[0]!.uid).toBe('unit-1');
    });

    it('second event for same UID updates, does not duplicate', () => {
      window._takx = createMockBridge();

      const { result } = renderHook(() => useCotStream());

      act(() => {
        emitFromNative('cotReceived', [makeCotEvent({ uid: 'unit-1', callsign: 'ALPHA' })]);
      });
      expect(result.current).toHaveLength(1);

      act(() => {
        emitFromNative('cotReceived', [makeCotEvent({ uid: 'unit-1', callsign: 'ALPHA-2' })]);
      });
      expect(result.current).toHaveLength(1);
      expect(result.current[0]!.callsign).toBe('ALPHA-2');
    });

    it('useCotStream with type filter only returns matching CoT', () => {
      window._takx = createMockBridge();

      const { result } = renderHook(() => useCotStream({ type: 'a-f-*' }));

      act(() => {
        emitFromNative('cotReceived', [
          makeCotEvent({ uid: 'friendly', type: 'a-f-G-U-C' }),
          makeCotEvent({ uid: 'hostile', type: 'a-h-G' }),
        ]);
      });

      expect(result.current).toHaveLength(1);
      expect(result.current[0]!.uid).toBe('friendly');
    });

    it('useCotStream with an exact type filter', () => {
      window._takx = createMockBridge();

      const { result } = renderHook(() => useCotStream({ type: 'a-h-G' }));

      act(() => {
        emitFromNative('cotReceived', [
          makeCotEvent({ uid: 'h1', type: 'a-h-G' }),
          makeCotEvent({ uid: 'h2', type: 'a-h-G-U' }),
        ]);
      });

      expect(result.current.map((e) => e.uid)).toEqual(['h1']);
    });

    it('useCotStream with no filter returns all CoT', () => {
      window._takx = createMockBridge();

      const { result } = renderHook(() => useCotStream());

      act(() => {
        emitFromNative('cotReceived', [makeCotEvent({ uid: 'a' }), makeCotEvent({ uid: 'b' })]);
      });

      expect(result.current).toHaveLength(2);
    });

    it('a new subscriber gets the cached events at once', () => {
      window._takx = createMockBridge();
      renderHook(() => useCotStream());
      act(() => {
        emitFromNative('cotReceived', [makeCotEvent({ uid: 'cached' })]);
      });

      const seen: string[][] = [];
      cotStore.subscribe(undefined, (items) => seen.push(items.map((e) => e.uid)));
      expect(seen[0]).toEqual(['cached']);
    });

    it('useCotEvent callback fires for every event', () => {
      window._takx = createMockBridge();

      const callback = vi.fn();
      renderHook(() => useCotEvent(callback));

      act(() => {
        emitFromNative('cotReceived', [makeCotEvent({ uid: 'e1' }), makeCotEvent({ uid: 'e2' })]);
      });

      expect(callback).toHaveBeenCalledTimes(2);
      expect(callback.mock.calls[0]![0].uid).toBe('e1');
      expect(callback.mock.calls[1]![0].uid).toBe('e2');
    });

    it('useCotEvent calls the latest render callback, without restarting the stream', () => {
      const startFn = vi.fn();
      window._takx = createMockBridge({ startCotStream: startFn });

      const first = vi.fn();
      const second = vi.fn();
      const { rerender } = renderHook(({ cb }) => useCotEvent(cb), { initialProps: { cb: first } });
      rerender({ cb: second });

      act(() => {
        emitFromNative('cotReceived', [makeCotEvent({ uid: 'late' })]);
      });

      expect(first).not.toHaveBeenCalled();
      expect(second).toHaveBeenCalledTimes(1);
      expect(startFn).toHaveBeenCalledTimes(1);
    });
  });

  describe('sending', () => {
    it('sendCot calls bridge with correct dispatch target', () => {
      const sendFn = vi.fn((_cotJson: string, _dispatch: string) => 'true');
      window._takx = createMockBridge({ sendCot: sendFn });

      const event = outbound();

      sendCot(event, 'external');
      expect(sendFn.mock.calls[0]![0]).toBe(JSON.stringify(event));
      expect(sendFn.mock.calls[0]![1]).toBe('external');

      sendCot(event, 'internal');
      expect(sendFn.mock.calls[1]![1]).toBe('internal');

      sendCot(event, 'both');
      expect(sendFn.mock.calls[2]![1]).toBe('both');
    });

    it('sendCotToContacts calls bridge with UIDs', () => {
      const sendFn = vi.fn(() => 'true');
      window._takx = createMockBridge({ sendCotToContacts: sendFn });

      const event = outbound();

      expect(sendCotToContacts(event, ['uid-1', 'uid-2'])).toBe(true);
      expect(sendFn).toHaveBeenCalledWith(JSON.stringify(event), JSON.stringify(['uid-1', 'uid-2']));
    });

    it('sendCot returns false on error', () => {
      window._takx = createMockBridge({ sendCot: () => 'some error message' });
      expect(sendCot(outbound(), 'external')).toBe(false);
    });

    it('sendCotToContacts returns false on error', () => {
      window._takx = createMockBridge({ sendCotToContacts: () => 'invalid CoT event' });
      expect(sendCotToContacts(outbound(), ['a'])).toBe(false);
    });

    it('warns once when stale looks like an epoch time, and still sends it unchanged', () => {
      const sendFn = vi.fn((_cotJson: string, _dispatch: string) => 'true');
      window._takx = createMockBridge({ sendCot: sendFn });
      const received = makeCotEvent({ stale: 1_800_000_000_000 });

      expect(sendCot(received, 'internal')).toBe(true);
      sendCot(received, 'internal');

      expect(JSON.parse(sendFn.mock.calls[0]![0]).stale).toBe(1_800_000_000_000);
      const staleWarnings = warn.mock.calls.filter((c) => String(c[0]).includes('looks like an epoch time'));
      expect(staleWarnings).toHaveLength(1);
      expect(String(staleWarnings[0]![0])).toContain('sendCot');
    });

    it('does not warn for a relative stale', () => {
      window._takx = createMockBridge();
      sendCotToContacts(outbound({ stale: 600 }), ['a']);
      expect(warn.mock.calls.filter((c) => String(c[0]).includes('epoch'))).toHaveLength(0);
    });
  });
});

describe('against a bridge without the CoT methods (TAKX before Phase 3)', () => {
  it.each([
    ['sendCot', () => sendCot(outbound(), 'internal')],
    ['sendCotToContacts', () => sendCotToContacts(outbound(), ['a'])],
  ] as const)('%s throws BridgeMethodMissingError naming the method', (method, call) => {
    window._takx = createCoreBridge();
    let error: unknown;
    try {
      call();
    } catch (e) {
      error = e;
    }
    expect(error).toBeInstanceOf(BridgeMethodMissingError);
    expect((error as BridgeMethodMissingError).method).toBe(method);
  });

  it('sendCot inside TAKX before injection throws BridgeNotReadyError', () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(TAKX_UA);
    expect(() => sendCot(outbound(), 'internal')).toThrow(BridgeNotReadyError);
  });

  it('the hooks render empty, warn once, and never call stopCotStream for a stream that never started', () => {
    window._takx = createCoreBridge();

    const a = renderHook(() => useCotStream());
    const b = renderHook(() => useCotStream({ type: 'a-f-*' }));
    const c = renderHook(() => useCotEvent(() => {}));
    expect(a.result.current).toEqual([]);
    expect(b.result.current).toEqual([]);

    a.unmount();
    b.unmount();
    c.unmount();

    const messages = warn.mock.calls.map((call) => String(call[0]));
    expect(messages.filter((m) => m.includes('bridge has no startCotStream'))).toHaveLength(1);
    expect(messages.filter((m) => m.includes('stopCotStream'))).toHaveLength(0);
  });

  it('events still reach the hooks (cotReceived needs only subscribe)', () => {
    window._takx = createCoreBridge();
    const { result } = renderHook(() => useCotStream());
    act(() => {
      emitFromNative('cotReceived', [makeCotEvent({ uid: 'x' })]);
    });
    expect(result.current.map((e) => e.uid)).toEqual(['x']);
  });
});

describe('window._takx arriving after the store started', () => {
  it('inside TAKX before injection: starts nothing, then starts the stream on takxready', () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(TAKX_UA);
    const { result, unmount } = renderHook(() => useCotStream());
    expect(result.current).toEqual([]);
    expect(warn.mock.calls.some((c) => String(c[0]).includes('bridge not ready: startCotStream'))).toBe(true);

    const startFn = vi.fn();
    const stopFn = vi.fn();
    window._takx = createMockBridge({ startCotStream: startFn, stopCotStream: stopFn });
    act(() => {
      window.dispatchEvent(new Event('takxready'));
    });
    expect(startFn).toHaveBeenCalledTimes(1);

    act(() => {
      emitFromNative('cotReceived', [makeCotEvent({ uid: 'after-ready' })]);
    });
    expect(result.current.map((e) => e.uid)).toEqual(['after-ready']);

    unmount();
    expect(stopFn).toHaveBeenCalledTimes(1);
  });

  it('a bridge without startCotStream, replaced by one with it, starts on takxready', () => {
    window._takx = createCoreBridge();
    renderHook(() => useCotEvent(() => {}));

    const startFn = vi.fn();
    window._takx = createMockBridge({ startCotStream: startFn });
    window.dispatchEvent(new Event('takxready'));
    expect(startFn).toHaveBeenCalledTimes(1);
  });

  it('re-injection of the same bridge object: starts the stream again on each takxready, events keep flowing', () => {
    // The runtime reuses one bridge object per panel and resets the page's CoT stream (pageLoading) before each
    // injection, so every takxready must start it again.
    let hostCount = 0;
    const bridge = createMockBridge({
      startCotStream: vi.fn(() => {
        hostCount++;
      }),
      stopCotStream: vi.fn(() => {
        hostCount = Math.max(0, hostCount - 1);
      }),
    });
    window._takx = bridge;
    const { result, unmount } = renderHook(() => useCotStream());
    expect(hostCount).toBe(1);

    for (const uid of ['after-first', 'after-second']) {
      hostCount = 0; // pageLoading
      act(() => {
        window._takx = bridge; // same object
        window.dispatchEvent(new Event('takxready'));
      });
      expect(hostCount).toBe(1);
      act(() => {
        emitFromNative('cotReceived', [makeCotEvent({ uid })]);
      });
      expect(result.current.map((e) => e.uid)).toContain(uid);
    }
    expect(bridge.startCotStream).toHaveBeenCalledTimes(3);

    unmount();
    expect(bridge.stopCotStream).toHaveBeenCalledTimes(1);
    expect(hostCount).toBe(0);
  });

  it('takxready with no subscribers starts nothing', () => {
    const startFn = vi.fn();
    window._takx = createMockBridge({ startCotStream: startFn });
    renderHook(() => useCotStream()).unmount();
    startFn.mockClear();

    window.dispatchEvent(new Event('takxready'));
    expect(startFn).not.toHaveBeenCalled();
  });

  it('reset() stops a running stream and forgets the cache', () => {
    const stopFn = vi.fn();
    window._takx = createMockBridge({ stopCotStream: stopFn });
    cotStore.subscribe(undefined, () => {});
    emitFromNative('cotReceived', [makeCotEvent({ uid: 'r' })]);

    cotStore.reset();
    expect(stopFn).toHaveBeenCalledTimes(1);

    const seen: CotEventData[][] = [];
    cotStore.subscribe(undefined, (items) => seen.push(items));
    expect(seen[0]).toEqual([]);
  });
});
