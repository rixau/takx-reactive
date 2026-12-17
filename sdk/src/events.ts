import type { AtakEventMap, AtakEventName } from './types';

type Listener<T> = (data: T) => void;

/** A name outside `AtakEventMap`: a plugin's own event (e.g. the example's `run-checks`), typed by the caller. */
type CustomEventName<E extends string> = E extends AtakEventName ? never : E;

const listeners = new Map<string, Set<Listener<unknown>>>();
/** One window listener per event name with SDK listeners, on the runtime's channel. */
const channelListeners = new Map<string, EventListener>();

/**
 * The runtime's event channel (#185): Java's `ReactivePanel.emit(name, json)` dispatches a `CustomEvent` named
 * `takx:<name>` on `window`, its `detail` the data. The runtime needs nothing from the page for it, so it works from
 * the page's first script, before `takxready`, and for a bundle that starts after it.
 */
export const EVENT_CHANNEL_PREFIX = 'takx:';

/** Dispatches `data` on the runtime's channel, as the runtime does (the shim below and the mock use it). */
export function dispatchChannelEvent(event: string, data: unknown): void {
  window.dispatchEvent(new CustomEvent(EVENT_CHANNEL_PREFIX + event, { detail: data }));
}

function deliver(event: string, data: unknown): void {
  const set = listeners.get(event);
  if (!set) return;
  // A copy: a listener may call on/off for this event while it runs.
  [...set].forEach((fn) => {
    try {
      fn(data);
    } catch (e) {
      console.error(`[takx] Error in ${event} listener:`, e);
    }
  });
}

function listenOnChannel(event: string, listen: boolean): void {
  if (listen) {
    const handler: EventListener = (e) => deliver(event, (e as CustomEvent).detail);
    channelListeners.set(event, handler);
    window.addEventListener(EVENT_CHANNEL_PREFIX + event, handler);
  } else {
    const handler = channelListeners.get(event);
    channelListeners.delete(event);
    if (handler) window.removeEventListener(EVENT_CHANNEL_PREFIX + event, handler);
  }
}

// window.__atakBridge is no longer how events arrive (#185): the SDK listens on the runtime's channel. It stays as a
// shim for code that calls `window.__atakBridge.emit(name, data)` itself (tests, a page simulating an event): it
// re-dispatches on the channel, and its `_takxShim` mark tells the runtime not to call it as well, so nothing is
// delivered twice. A __atakBridge the page defined itself is left alone; the runtime calls it as well as the channel.
// A page or library that wraps the shim and forwards to it gets called by the runtime as well (it isn't marked): the
// runtime sets window.__takxDelivering to the event's name for that call, and the shim then ignores a call for that
// same event, since the runtime has already dispatched it on the channel. A call for any other event (a wrapper that
// maps `a` to `b`) is dispatched as usual (#221).
if (!window.__atakBridge) {
  window.__atakBridge = {
    _takxShim: true,
    emit(event: string, data: unknown) {
      if (window.__takxDelivering === event) return;
      dispatchChannelEvent(event, data);
    },
  };
}

function nativeSubscribe(event: string, subscribe: boolean): void {
  const bridge = window._takx;
  if (!bridge) return; // replayed on takxready
  try {
    if (subscribe) bridge.subscribe(event);
    else bridge.unsubscribe(event);
  } catch (e) {
    console.error(`[takx] ${subscribe ? 'subscribe' : 'unsubscribe'} ${event} failed:`, e);
  }
}

// The runtime injects window._takx after the page's load event, then dispatches `takxready` (and again after
// every page load). Subscriptions made before that only exist on this side, so replay them. A large bundle can
// also start after takxready: then window._takx is already there, and on() subscribes directly.
window.addEventListener('takxready', () => {
  for (const event of listeners.keys()) nativeSubscribe(event, true);
});

/**
 * Listen for an event Java sends. Typed by `AtakEventMap` for the host's events, as in `@atak-reactive/sdk`; any
 * other name is a plugin's own event, whose payload type the caller gives (`on<{ id: string }>('my-event', ...)`).
 * TAKX difference: atak-reactive's `on`/`off` accept only `AtakEventName`.
 */
export function on<E extends AtakEventName>(event: E, fn: Listener<AtakEventMap[E]>): void;
export function on<T = unknown, E extends string = string>(event: CustomEventName<E>, fn: Listener<T>): void;
export function on(event: string, fn: Listener<unknown>): void {
  let set = listeners.get(event);
  if (!set) {
    set = new Set();
    listeners.set(event, set);
    listenOnChannel(event, true);

    // Tell the Java side to start sending this event
    nativeSubscribe(event, true);
  }
  set.add(fn);
}

/** Stop listening; the last listener for a name unsubscribes on the Java side. Same typing as `on`. */
export function off<E extends AtakEventName>(event: E, fn: Listener<AtakEventMap[E]>): void;
export function off<T = unknown, E extends string = string>(event: CustomEventName<E>, fn: Listener<T>): void;
export function off(event: string, fn: Listener<unknown>): void {
  const set = listeners.get(event);
  if (!set) return;
  set.delete(fn);

  if (set.size === 0) {
    listeners.delete(event);
    listenOnChannel(event, false);
    nativeSubscribe(event, false);
  }
}
