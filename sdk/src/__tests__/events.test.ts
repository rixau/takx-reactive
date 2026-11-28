import { describe, it, expect, vi, beforeEach } from 'vitest';
import { createMockBridge } from './setup';

/**
 * A fresh SDK, as on a new page: no listeners, no event global. Earlier module instances keep their takxready
 * listeners on the shared jsdom window, so each replay test uses event names no other test uses.
 */
async function load() {
  vi.resetModules();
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
    window.__atakBridge!.emit('mapClick', { lat: 1, lng: 2 });
    expect(handler).toHaveBeenCalledWith({ lat: 1, lng: 2 });

    off('mapClick', handler);
    window.__atakBridge!.emit('mapClick', { lat: 1, lng: 2 });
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
    window.__atakBridge!.emit('early-a', { lat: 3 });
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
    window.__atakBridge!.emit('e', 1);
    expect(ok).toHaveBeenCalledWith(1);
    expect(error).toHaveBeenCalled();
  });
});
