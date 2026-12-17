import { describe, it, expect, vi, beforeEach } from 'vitest';
import { createMockBridge } from './setup';
import { emitFromNative, dropChannelListeners } from './helpers';

/**
 * A fresh SDK, as on a new page: no listeners, no event global. Earlier module instances keep their takxready
 * listeners on the shared jsdom window, so each replay test uses event names no other test uses.
 */
async function load() {
  vi.resetModules();
  dropChannelListeners();
  delete window.__atakBridge;
  return import('../index');
}

function takxready() {
  window.dispatchEvent(new Event('takxready'));
}

beforeEach(() => {
  vi.spyOn(console, 'log').mockImplementation(() => {});
});

describe('event system', () => {
  it('routes events emitted by Java to listeners', async () => {
    window._takx = createMockBridge();
    const { on, off } = await load();

    const handler = vi.fn();
    on('mapClick', handler);
    emitFromNative('mapClick', { lat: 1, lng: 2 });
    expect(handler).toHaveBeenCalledWith({ lat: 1, lng: 2 });

    off('mapClick', handler);
    emitFromNative('mapClick', { lat: 1, lng: 2 });
    expect(handler).toHaveBeenCalledTimes(1);
  });

  it('subscribes to native on first listener and unsubscribes on last', async () => {
    const subscribe = vi.fn();
    const unsubscribe = vi.fn();
    window._takx = createMockBridge({ subscribe, unsubscribe });
    const { on, off } = await load();

    const h1 = vi.fn();
    const h2 = vi.fn();
    on('mapClick', h1);
    expect(subscribe).toHaveBeenCalledWith('mapClick');
    on('mapClick', h2);
    expect(subscribe).toHaveBeenCalledTimes(1);

    off('mapClick', h1);
    expect(unsubscribe).not.toHaveBeenCalled();
    off('mapClick', h2);
    expect(unsubscribe).toHaveBeenCalledWith('mapClick');
  });

  it('replays subscriptions made before the bridge was injected, on takxready', async () => {
    const { on, off } = await load();
    const early = vi.fn();
    on('early-a', early);
    on('early-b', vi.fn());
    const gone = vi.fn();
    on('early-gone', gone);
    off('early-gone', gone);

    const subscribe = vi.fn();
    window._takx = createMockBridge({ subscribe });
    takxready();

    const replayed = subscribe.mock.calls.map((c) => c[0]);
    expect(replayed).toContain('early-a');
    expect(replayed).toContain('early-b');
    expect(replayed).not.toContain('early-gone');
    emitFromNative('early-a', { lat: 3 });
    expect(early).toHaveBeenCalledWith({ lat: 3 });
  });

  it('subscribes directly when the bundle starts after takxready (bridge already there)', async () => {
    // JavaFX can report the page loaded, and the runtime inject and fire takxready, before a large bundle runs.
    const subscribe = vi.fn();
    window._takx = createMockBridge({ subscribe });
    takxready(); // fired before the SDK was loaded: nobody listening

    const { on } = await load();
    on('mapClick', vi.fn());
    expect(subscribe).toHaveBeenCalledWith('mapClick');
  });

  it('replays again when the bridge is injected again', async () => {
    const subscribe = vi.fn();
    window._takx = createMockBridge({ subscribe });
    const { on } = await load();
    on('again', vi.fn());
    takxready();
    expect(subscribe.mock.calls.filter((c) => c[0] === 'again').length).toBe(2);
  });

  it('keeps delivering to other listeners when one throws', async () => {
    window._takx = createMockBridge();
    const { on } = await load();
    const error = vi.spyOn(console, 'error').mockImplementation(() => {});
    const ok = vi.fn();
    on('e', () => {
      throw new Error('boom');
    });
    on('e', ok);
    emitFromNative('e', 1);
    expect(ok).toHaveBeenCalledWith(1);
    expect(error).toHaveBeenCalled();
  });

  it('listens on the runtime channel, not through window.__atakBridge (#185)', async () => {
    window._takx = createMockBridge();
    const { on } = await load();
    const handler = vi.fn();
    on('chan-a', handler);
    // Exactly what the runtime dispatches; the SDK needs no global of its own for it.
    window.dispatchEvent(new CustomEvent('takx:chan-a', { detail: { n: 1 } }));
    expect(handler).toHaveBeenCalledTimes(1);
    expect(handler).toHaveBeenCalledWith({ n: 1 });
  });

  it('leaves a page-defined __atakBridge alone and still gets each event once', async () => {
    window._takx = createMockBridge();
    vi.resetModules();
    dropChannelListeners();
    const own = vi.fn();
    window.__atakBridge = { emit: own };
    const { on } = await import('../index');
    expect(window.__atakBridge.emit).toBe(own);
    const handler = vi.fn();
    on('chan-own', handler);
    emitFromNative('chan-own', 5); // the runtime: the channel, then the page's own emit
    expect(handler).toHaveBeenCalledTimes(1);
    expect(own).toHaveBeenCalledTimes(1);
    expect(own).toHaveBeenCalledWith('chan-own', 5);
  });

  it('keeps window.__atakBridge as a marked shim that re-dispatches on the channel, once', async () => {
    window._takx = createMockBridge();
    const { on } = await load();
    expect(window.__atakBridge?._takxShim).toBe(true);
    const handler = vi.fn();
    const raw = vi.fn();
    on('chan-shim', handler);
    window.addEventListener('takx:chan-shim', raw);
    window.__atakBridge!.emit('chan-shim', 'x'); // code calling the 0.1 global directly
    expect(handler).toHaveBeenCalledTimes(1);
    expect(raw).toHaveBeenCalledTimes(1);
    emitFromNative('chan-shim', 'y'); // the runtime skips the shim: once, not twice
    expect(handler).toHaveBeenCalledTimes(2);
    expect(handler).toHaveBeenLastCalledWith('y');
    window.removeEventListener('takx:chan-shim', raw);
  });

  it('stops listening on the channel after the last off()', async () => {
    window._takx = createMockBridge();
    const { on, off } = await load();
    const handler = vi.fn();
    on('chan-off', handler);
    off('chan-off', handler);
    emitFromNative('chan-off', 1);
    expect(handler).not.toHaveBeenCalled();
  });

  it('gets events in a bundle that starts after takxready, and before it', async () => {
    // Script before the injection: subscribes, nothing injected yet; the channel works as soon as the runtime emits.
    const { on } = await load();
    const before = vi.fn();
    on('chan-before', before);
    window._takx = createMockBridge();
    takxready();
    emitFromNative('chan-before', 1);
    expect(before).toHaveBeenCalledWith(1);
    // Script after the injection: a fresh SDK loaded once takxready has passed.
    const late = await load();
    const after = vi.fn();
    late.on('chan-after', after);
    emitFromNative('chan-after', 2);
    expect(after).toHaveBeenCalledWith(2);
  });

  it('gets each event once when a later script wraps the shim and forwards to it', async () => {
    // The 0.1 workaround's shape, loaded after the SDK: an unmarked object that chains to the existing __atakBridge.
    window._takx = createMockBridge();
    const { on } = await load();
    const prev = window.__atakBridge!;
    const own = vi.fn();
    window.__atakBridge = {
      emit(n: string, d: unknown) {
        own(n, d);
        prev.emit(n, d);
      },
    };
    const handler = vi.fn();
    on('wrap-x', handler);
    emitFromNative('wrap-x', 1); // the runtime: the channel, then the wrapper, which forwards to the shim
    expect(handler).toHaveBeenCalledTimes(1);
    expect(own).toHaveBeenCalledTimes(1);
    expect(window.__takxDelivering).toBeUndefined();
    window.__atakBridge.emit('wrap-x', 2); // a direct call through the wrapper still reaches on() once
    expect(handler).toHaveBeenCalledTimes(2);
    expect(handler).toHaveBeenLastCalledWith(2);
  });

  it('delivers the other event once when a wrapper maps a to b through the shim (#221)', async () => {
    // A 0.1 adapter loaded after the SDK: forwards every event, and also emits b when a arrives.
    window._takx = createMockBridge();
    const { on } = await load();
    const prev = window.__atakBridge!;
    window.__atakBridge = {
      emit(n: string, d: unknown) {
        prev.emit(n, d);
        if (n === 'map-a') prev.emit('map-b', d);
      },
    };
    const a = vi.fn();
    const b = vi.fn();
    on('map-a', a);
    on('map-b', b);
    emitFromNative('map-a', 1);
    expect(a).toHaveBeenCalledTimes(1); // the forwarded a is still ignored
    expect(b).toHaveBeenCalledTimes(1); // b isn't the event being delivered: dispatched
    expect(b).toHaveBeenCalledWith(1);
    expect(window.__takxDelivering).toBeUndefined();
  });

  it('ignores only the delivered event, and only during the delivery (#221)', async () => {
    window._takx = createMockBridge();
    const { on } = await load();
    const prev = window.__atakBridge!;
    const seen: unknown[] = [];
    window.__atakBridge = {
      emit(n: string, d: unknown) {
        seen.push(window.__takxDelivering);
        prev.emit(n, d);
      },
    };
    const handler = vi.fn();
    on('fwd', handler);
    emitFromNative('fwd', 1);
    expect(seen).toEqual(['fwd']); // the guard carries the event's name
    expect(handler).toHaveBeenCalledTimes(1);
    // A later, direct shim call for the same event is a real emit, not the runtime's delivery.
    prev.emit('fwd', 2);
    expect(handler).toHaveBeenCalledTimes(2);
  });
});
