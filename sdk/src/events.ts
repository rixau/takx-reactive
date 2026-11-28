type Listener<T> = (data: T) => void;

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

export function on<T = unknown>(event: string, fn: Listener<T>): void {
  let set = listeners.get(event);
  if (!set) {
    set = new Set();
    listeners.set(event, set);

    // Tell the Java side to start sending this event
    nativeSubscribe(event, true);
  }
  set.add(fn as Listener<unknown>);
}

export function off<T = unknown>(event: string, fn: Listener<T>): void {
  const set = listeners.get(event);
  if (!set) return;
  set.delete(fn as Listener<unknown>);

  if (set.size === 0) {
    listeners.delete(event);
    nativeSubscribe(event, false);
  }
}
