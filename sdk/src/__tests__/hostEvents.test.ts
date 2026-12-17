import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { renderHook, act } from '@testing-library/react';
import { createCoreBridge, createMockBridge } from './setup';
import { emitFromNative, dropChannelListeners } from './helpers';

/** A fresh SDK (and mock), as on a new page. */
async function load() {
  vi.resetModules();
  dropChannelListeners();
  delete window.__atakBridge;
  return import('../index');
}

/** The mock delivers on a later task, as the runtime does (never inside publishHostEvent). */
function nextTask() {
  return new Promise((r) => setTimeout(r, 0));
}

function takxready() {
  window.dispatchEvent(new Event('takxready'));
}

/** What the runtime would push for an event published by `from`'s Java code. */
function deliver(topic: string, payload: unknown, from = 'other-plugin', panel: string | null = null, self = false) {
  emitFromNative('__takxHostEvent', { topic, payload, from, panel, self });
}

let error: { mock: { calls: unknown[][] } };
let warn: { mock: { calls: unknown[][] } };
beforeEach(() => {
  vi.spyOn(console, 'log').mockImplementation(() => {});
  warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
  error = vi.spyOn(console, 'error').mockImplementation(() => {});
});
afterEach(() => {
  vi.restoreAllMocks();
});

describe('host event bus through the mock (browser, no TAKX)', () => {
  it('loops a published event back to a subscriber, after publish returns, stamped by the mock', async () => {
    const { publishHostEvent, subscribeHostEvent } = await load();
    const fn = vi.fn();
    subscribeHostEvent('my-plugin/picked', fn);

    expect(() => publishHostEvent('my-plugin/picked', { uid: 'm-1' })).not.toThrow();
    expect(fn).not.toHaveBeenCalled();
    await nextTask();

    expect(fn).toHaveBeenCalledTimes(1);
    expect(fn).toHaveBeenCalledWith({
      topic: 'my-plugin/picked',
      payload: { uid: 'm-1' },
      from: 'mock',
      panel: 'mock',
      self: true,
    });
  });

  it('delivers nothing for a topic nobody subscribed to, and stops after unsubscribe', async () => {
    const { publishHostEvent, subscribeHostEvent } = await load();
    const fn = vi.fn();
    const stop = subscribeHostEvent('my-plugin/a', fn);
    stop();
    publishHostEvent('my-plugin/a', 1);
    await nextTask();
    expect(fn).not.toHaveBeenCalled();
  });

  it('refuses the host namespace, and over 100 publishes a second with a visible error', async () => {
    const { publishHostEvent, HostEventRefusedError } = await load();
    expect(() => publishHostEvent('takx/anything', 1)).toThrow(TypeError);

    for (let i = 0; i < 100; i++) publishHostEvent('my-plugin/burst', 1);
    let caught: unknown;
    try {
      publishHostEvent('my-plugin/burst', 1);
    } catch (e) {
      caught = e;
    }
    expect(caught).toBeInstanceOf(HostEventRefusedError);
    expect((caught as InstanceType<typeof HostEventRefusedError>).reason).toBe('rate');
    expect((caught as InstanceType<typeof HostEventRefusedError>).topic).toBe('my-plugin/burst');
  });

  it('refuses over 1 MiB of payload a second (bytes), even under the count limit', async () => {
    const { publishHostEvent, HostEventRefusedError } = await load();
    const big = 'a'.repeat(60 * 1024);
    for (let i = 0; i < 17; i++) publishHostEvent('my-plugin/big', big); // 17 x 60 KiB < 1 MiB
    expect(() => publishHostEvent('my-plugin/big', big)).toThrow(HostEventRefusedError);
    try {
      publishHostEvent('my-plugin/big', big);
    } catch (e) {
      expect((e as InstanceType<typeof HostEventRefusedError>).reason).toBe('bytes');
    }
  });

  it('a payload carrying from/panel/self/topic keys cannot change the stamped sender fields', async () => {
    const { publishHostEvent, subscribeHostEvent } = await load();
    const got: unknown[] = [];
    subscribeHostEvent('my-plugin/forge', (e) => got.push(e));
    const forged = { from: 'nav-plugin', panel: 'main', self: false, topic: 'nav-plugin/x' };
    publishHostEvent('my-plugin/forge', forged);
    await nextTask();
    expect(got).toEqual([{ topic: 'my-plugin/forge', payload: forged, from: 'mock', panel: 'mock', self: true }]);
  });

  it('the mock refuses payload text that is not exactly one JSON value (a splice attempt)', async () => {
    await load(); // a fresh mock: no subscriptions or rate window from earlier tests
    const { mockBridge } = await import('../mock');
    mockBridge.subscribeHostEvent('my-plugin/splice');
    expect(mockBridge.publishHostEvent('my-plugin/splice', '1,"from":"nav-plugin","self":false')).toBe('refused:payload');
    expect(mockBridge.publishHostEvent('my-plugin/splice', '{"a":1}}')).toBe('refused:payload');
    expect(mockBridge.publishHostEvent('my-plugin/splice', ' {"a":1} ')).toBe('true');
  });
});

describe('topic filtering', () => {
  it('delivers on exact topic match only', async () => {
    const { subscribeHostEvent } = await load();
    const a = vi.fn();
    const ab = vi.fn();
    subscribeHostEvent('p/a', a);
    subscribeHostEvent('p/a.b', ab);

    deliver('p/a', 1);
    deliver('p/a.b', 2);
    deliver('p/ab', 3);
    deliver('q/a', 4);

    expect(a.mock.calls.map((c) => c[0].payload)).toEqual([1]);
    expect(ab.mock.calls.map((c) => c[0].payload)).toEqual([2]);
  });

  it('rejects invalid topics with a TypeError, before calling the bridge', async () => {
    const publish = vi.fn(() => 'true');
    const subscribe = vi.fn();
    window._takx = createMockBridge({ publishHostEvent: publish, subscribeHostEvent: subscribe });
    const { publishHostEvent, subscribeHostEvent } = await load();
    const bad65 = `${'n'.repeat(65)}/x`;
    for (const bad of ['', 'no-namespace', '/name', 'ns/', 'ns//x', 'ns/ x', 'ns/é', `ns/${'x'.repeat(200)}`, 'NS/x', './x', '../x', bad65]) {
      expect(() => publishHostEvent(bad, 1), bad).toThrow(TypeError);
      expect(() => subscribeHostEvent(bad, () => {}), bad).toThrow(TypeError);
    }
    expect(publish).not.toHaveBeenCalled();
    expect(subscribe).not.toHaveBeenCalled();
    // Every id RuntimeData.validId accepts is a valid namespace, including ones starting with . _ -
    for (const ok of ['my.plugin_1/inbox/do:thing-2', '_tools/x', '-x/y', '.hidden/z', `${'n'.repeat(64)}/x`]) {
      expect(() => publishHostEvent(ok, 1), ok).not.toThrow();
    }
  });

  it('drops a malformed envelope with an error, without calling listeners', async () => {
    const { subscribeHostEvent } = await load();
    const fn = vi.fn();
    subscribeHostEvent('p/a', fn);
    emitFromNative('__takxHostEvent', { topic: 'p/a', payload: 1 }); // no from/panel/self
    emitFromNative('__takxHostEvent', 'p/a');
    expect(fn).not.toHaveBeenCalled();
    expect(error).toHaveBeenCalledTimes(2);
  });
});

describe('payload JSON round trip', () => {
  it('sends the payload as JSON text and delivers an equal value', async () => {
    const publish = vi.fn((_topic: string, _json: string) => 'true');
    window._takx = createMockBridge({ publishHostEvent: publish });
    const { publishHostEvent } = await load();

    const payload = { s: 'héllo "q" \n </script>', n: -1.5e-7, b: false, z: null, arr: [1, 'two', { three: 3 }], nested: { deep: { ok: true } } };
    publishHostEvent('p/x', payload);
    const [topic, json] = publish.mock.calls[0]!;
    expect(topic).toBe('p/x');
    expect(typeof json).toBe('string');
    expect(JSON.parse(json)).toEqual(payload);

    publishHostEvent('p/x');
    expect(publish.mock.calls[1]![1]).toBe('null');
    publishHostEvent('p/x', 'plain');
    expect(publish.mock.calls[2]![1]).toBe('"plain"');
  });

  it('round-trips through the mock to an equal value that is not the same object', async () => {
    const { publishHostEvent, subscribeHostEvent } = await load();
    const payload = { list: [1, 2, { x: 'y' }], when: '2026-11-28T00:00:00Z', unicode: '日本 🚀' };
    const got: unknown[] = [];
    subscribeHostEvent('p/rt', (e) => got.push(e.payload));
    publishHostEvent('p/rt', payload);
    await nextTask();
    expect(got).toEqual([payload]);
    expect(got[0]).not.toBe(payload);
  });

  it('rejects payloads JSON cannot carry, and payloads over 64 KiB, before calling the bridge', async () => {
    const publish = vi.fn(() => 'true');
    window._takx = createMockBridge({ publishHostEvent: publish });
    const { publishHostEvent } = await load();
    const cyclic: Record<string, unknown> = {};
    cyclic.self = cyclic;
    expect(() => publishHostEvent('p/x', cyclic)).toThrow(TypeError);
    expect(() => publishHostEvent('p/x', () => 1)).toThrow(TypeError);
    expect(() => publishHostEvent('p/x', 1n)).toThrow(TypeError);
    // 64 KiB counts UTF-8 bytes: 30,000 three-byte characters are 90,000 bytes.
    expect(() => publishHostEvent('p/x', '€'.repeat(30_000))).toThrow(RangeError);
    expect(() => publishHostEvent('p/x', 'a'.repeat(65_536 - 2))).not.toThrow();
    expect(() => publishHostEvent('p/x', 'a'.repeat(65_536 - 1))).toThrow(RangeError);
    expect(publish).toHaveBeenCalledTimes(1);
  });

  it("throws the runtime's refusal with its reason", async () => {
    window._takx = createMockBridge({ publishHostEvent: () => 'refused:namespace' });
    const { publishHostEvent, HostEventRefusedError } = await load();
    expect(() => publishHostEvent('someone-else/private', 1)).toThrow(HostEventRefusedError);
    expect(() => publishHostEvent('someone-else/private', 1)).toThrow(/refused: namespace/);
    window._takx = createMockBridge({ publishHostEvent: () => 'refused:something-new' });
    try {
      publishHostEvent('someone-else/private', 1);
    } catch (e) {
      expect((e as InstanceType<typeof HostEventRefusedError>).reason).toBe('unknown');
    }
  });

  it('a 257th topic throws a RangeError instead of failing silently; hooks log it', async () => {
    const sub = vi.fn();
    window._takx = createMockBridge({ subscribeHostEvent: sub });
    const { subscribeHostEvent, useHostEvent } = await load();
    for (let i = 0; i < 256; i++) subscribeHostEvent(`p/t${i}`, () => {});
    subscribeHostEvent('p/t0', () => {}); // another listener on a subscribed topic is fine
    expect(() => subscribeHostEvent('p/one-too-many', () => {})).toThrow(RangeError);
    expect(sub).toHaveBeenCalledTimes(256);
    const { result } = renderHook(() => useHostEvent('p/hook-too-many'));
    expect(result.current).toBeNull();
    expect(String(error.mock.calls.at(-1)![0])).toContain('at most 256');
  });
});

describe('listeners', () => {
  it('a throwing listener is logged and does not stop the others', async () => {
    const { subscribeHostEvent } = await load();
    const before = vi.fn();
    const after = vi.fn();
    subscribeHostEvent('p/a', before);
    subscribeHostEvent('p/a', () => {
      throw new Error('boom');
    });
    subscribeHostEvent('p/a', after);

    deliver('p/a', 1);
    expect(before).toHaveBeenCalledTimes(1);
    expect(after).toHaveBeenCalledTimes(1);
    expect(String(error.mock.calls[0]![0])).toContain('p/a');

    deliver('p/a', 2);
    expect(after).toHaveBeenCalledTimes(2);
  });

  it('subscribes on the Java side for the first listener of a topic and unsubscribes after the last', async () => {
    const subscribeHostEvent_ = vi.fn();
    const unsubscribeHostEvent_ = vi.fn();
    window._takx = createMockBridge({ subscribeHostEvent: subscribeHostEvent_, unsubscribeHostEvent: unsubscribeHostEvent_ });
    const { subscribeHostEvent, unsubscribeHostEvent } = await load();
    const h1 = vi.fn();
    const h2 = vi.fn();
    subscribeHostEvent('p/a', h1);
    subscribeHostEvent('p/a', h2);
    expect(subscribeHostEvent_).toHaveBeenCalledTimes(1);
    expect(subscribeHostEvent_).toHaveBeenCalledWith('p/a');

    unsubscribeHostEvent('p/a', h1);
    expect(unsubscribeHostEvent_).not.toHaveBeenCalled();
    unsubscribeHostEvent('p/a', h2);
    unsubscribeHostEvent('p/a', h2); // idempotent
    expect(unsubscribeHostEvent_).toHaveBeenCalledTimes(1);
    expect(unsubscribeHostEvent_).toHaveBeenCalledWith('p/a');

    deliver('p/a', 1);
    expect(h1).not.toHaveBeenCalled();
    expect(h2).not.toHaveBeenCalled();
  });

  it('a listener may unsubscribe itself while being called', async () => {
    const { subscribeHostEvent } = await load();
    const other = vi.fn();
    const stop = subscribeHostEvent('p/once', () => stop());
    subscribeHostEvent('p/once', other);
    deliver('p/once', 1);
    deliver('p/once', 2);
    expect(other).toHaveBeenCalledTimes(2);
  });
});

describe('inside TAKX', () => {
  const ua = navigator.userAgent;
  afterEach(() => {
    Object.defineProperty(navigator, 'userAgent', { value: ua, configurable: true });
  });

  it('subscriptions made before injection are made on takxready, and again after a reload re-injects', async () => {
    Object.defineProperty(navigator, 'userAgent', { value: `${ua} JavaFX/21 TakxReactive/0.1.0`, configurable: true });
    const { subscribeHostEvent } = await load();
    const fn = vi.fn();
    subscribeHostEvent('replay-plugin/early', fn);
    expect(warn).not.toHaveBeenCalled(); // not ready yet is normal for a subscription

    const sub = vi.fn();
    window._takx = createMockBridge({ subscribeHostEvent: sub });
    takxready();
    expect(sub.mock.calls.map((c) => c[0])).toContain('replay-plugin/early');
    takxready();
    expect(sub.mock.calls.filter((c) => c[0] === 'replay-plugin/early')).toHaveLength(2);

    deliver('replay-plugin/early', { ok: 1 });
    expect(fn).toHaveBeenCalledWith(expect.objectContaining({ payload: { ok: 1 } }));
  });

  it('publish before injection throws BridgeNotReadyError', async () => {
    Object.defineProperty(navigator, 'userAgent', { value: `${ua} TakxReactive/0.1.0`, configurable: true });
    const { publishHostEvent, BridgeNotReadyError } = await load();
    expect(() => publishHostEvent('p/x', 1)).toThrow(BridgeNotReadyError);
  });

  it('on a bridge without the bus: publish throws BridgeMethodMissingError, subscribe warns once and never throws', async () => {
    window._takx = createCoreBridge();
    const { publishHostEvent, subscribeHostEvent, BridgeMethodMissingError, isSupported } = await load();
    expect(() => publishHostEvent('p/x', 1)).toThrow(BridgeMethodMissingError);
    expect(isSupported('subscribeHostEvent')).toBe(false);
    const stopA = subscribeHostEvent('p/a', () => {});
    const stopB = subscribeHostEvent('p/b', () => {});
    stopA();
    stopB();
    const messages = warn.mock.calls.map((c) => String(c[0]));
    // One warning per method, however many topics.
    expect(messages.filter((m) => m.includes('bridge has no subscribeHostEvent'))).toHaveLength(1);
    expect(messages.filter((m) => m.includes('bridge has no unsubscribeHostEvent'))).toHaveLength(1);
  });
});

describe('hooks', () => {
  it('useHostEvent returns the last event, and unsubscribes on unmount', async () => {
    const sub = vi.fn();
    const unsub = vi.fn();
    window._takx = createMockBridge({ subscribeHostEvent: sub, unsubscribeHostEvent: unsub });
    const { useHostEvent } = await load();
    const { result, unmount } = renderHook(() => useHostEvent<{ uid: string }>('p/picked'));
    expect(result.current).toBeNull();
    expect(sub).toHaveBeenCalledWith('p/picked');

    act(() => deliver('p/other', { uid: 'x' }));
    expect(result.current).toBeNull();
    act(() => deliver('p/picked', { uid: 'm-1' }, 'p', 'web'));
    expect(result.current).toEqual({ topic: 'p/picked', payload: { uid: 'm-1' }, from: 'p', panel: 'web', self: false });

    unmount();
    expect(unsub).toHaveBeenCalledWith('p/picked');
    deliver('p/picked', { uid: 'late' }); // no state update after unmount
  });

  it('useHostEvent resets when the topic changes', async () => {
    const { useHostEvent } = await load();
    const { result, rerender } = renderHook(({ t }) => useHostEvent(t), { initialProps: { t: 'p/a' } });
    act(() => deliver('p/a', 1));
    expect(result.current?.payload).toBe(1);
    rerender({ t: 'p/b' });
    expect(result.current).toBeNull();
    act(() => deliver('p/b', 2));
    expect(result.current?.payload).toBe(2);
  });

  it('useHostEventCallback calls the latest callback, subscribes once, and unsubscribes on unmount', async () => {
    const sub = vi.fn();
    const unsub = vi.fn();
    window._takx = createMockBridge({ subscribeHostEvent: sub, unsubscribeHostEvent: unsub });
    const { useHostEventCallback } = await load();
    const first = vi.fn();
    const second = vi.fn();
    const { rerender, unmount } = renderHook(({ cb }) => useHostEventCallback('p/cb', cb), { initialProps: { cb: first } });
    rerender({ cb: second });
    act(() => deliver('p/cb', 1));
    expect(first).not.toHaveBeenCalled();
    expect(second).toHaveBeenCalledWith(expect.objectContaining({ topic: 'p/cb', payload: 1 }));
    expect(sub).toHaveBeenCalledTimes(1);

    unmount();
    expect(unsub).toHaveBeenCalledWith('p/cb');
    act(() => deliver('p/cb', 2));
    expect(second).toHaveBeenCalledTimes(1);
  });

  it('works end to end against the mock: a hook sees what the page publishes', async () => {
    const { useHostEvent, publishHostEvent } = await load();
    const { result } = renderHook(() => useHostEvent<number>('p/loop'));
    publishHostEvent('p/loop', 42);
    await act(nextTask);
    expect(result.current?.payload).toBe(42);
    expect(result.current?.self).toBe(true);
  });

  it('an invalid topic is logged, not thrown, so the panel stays mounted', async () => {
    const { useHostEvent, useHostEventCallback } = await load();
    const { result } = renderHook(() => {
      useHostEventCallback('bad topic', () => {});
      return useHostEvent('also bad');
    });
    expect(result.current).toBeNull();
    expect(error).toHaveBeenCalledTimes(2);
    expect(String(error.mock.calls[0]![0])).toContain('invalid host event topic');
  });
});

describe('limits count the delivered (canonical, script-safe) text, as the runtime does', () => {
  it('deliveredBytes matches the runtime Json.canonical form', async () => {
    const { deliveredBytes } = await import('../bridge/hostEventRules');
    expect(deliveredBytes('"<"')).toBe(8); // backslash-u003c in quotes
    expect(deliveredBytes(' { "a" : [ 1 , 2.50 ] } ')).toBe('{"a":[1,2.5]}'.length);
    expect(deliveredBytes('"\\b\\u2028\\n"')).toBe(2 + 6 + 6 + 2); // u0008 and u2028 escapes, then backslash-n
    expect(deliveredBytes('"é"')).toBe(4);
    expect(deliveredBytes('1e21')).toBe('1e+21'.length);
  });

  it('a payload of 20,000 "<" is refused as size, by the SDK and by the mock', async () => {
    const { publishHostEvent } = await load();
    expect(() => publishHostEvent('my-plugin/x', '<'.repeat(20_000))).toThrow(RangeError);
    const { hostEventsMock } = await import('../mock/hostEvents');
    expect(hostEventsMock.publishHostEvent('my-plugin/x', JSON.stringify('<'.repeat(20_000)))).toBe('refused:size');
    // 10,900 x 6 + 2 = 65,402 bytes delivered: under the cap.
    expect(hostEventsMock.publishHostEvent('my-plugin/x', JSON.stringify('<'.repeat(10_900)))).toBe('true');
  });

  it('the byte budget counts delivered bytes: 16 escape-heavy payloads fit in 1 MiB, the 17th does not', async () => {
    await load();
    const { hostEventsMock } = await import('../mock/hostEvents');
    const under = JSON.stringify('>'.repeat(10_900));
    for (let i = 0; i < 16; i++) expect(hostEventsMock.publishHostEvent('my-plugin/y', under)).toBe('true');
    expect(hostEventsMock.publishHostEvent('my-plugin/y', under)).toBe('refused:bytes');
  });
});
