import type { AtakEventMap, AtakEventName } from './types';

type Listener<T> = (data: T) => void;

/** A name outside `AtakEventMap`: a plugin's own event (e.g. the example's `run-checks`), typed by the caller. */
type CustomEventName<E extends string> = E extends AtakEventName ? never : E;

const listeners = new Map<string, Set<Listener<unknown>>>();

// The global Java pushes events through: window.__atakBridge.emit(event, data).
// Preserve an existing instance across HMR.
if (!window.__atakBridge) {
  window.__atakBridge = {
    emit(event: string, data: unknown) {
      const set = listeners.get(event);
      if (set) {
        set.forEach((fn) => {
          try {
            fn(data);
          } catch (e) {
            console.error(`[takx] Error in ${event} listener:`, e);
          }
        });
      }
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
    nativeSubscribe(event, false);
  }
}
