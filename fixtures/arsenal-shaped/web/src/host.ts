// The page's side of the plugin's own bridges. No @takx-reactive/sdk: like the store plugin (#157), this app talks to
// its two bridges (_authBridge, _apiBridge) directly and carries the 0.1 workarounds itself, each marked with the
// ticket expected to remove it.
import contract from './bridge-contract.json';

export interface AuthState {
  signedIn: boolean;
  user: string | null;
  error: string | null;
}
interface AuthBridge {
  getAuthState(): string;
  signIn(delayMs: string): string;
  signOut(): string;
}
interface ApiBridge {
  get(path: string): string;
  request(id: string, path: string): string;
  fetchImage(id: string, path: string): string;
}
interface DockBridge {
  hidePanel(): string;
  showPanel(): string;
}
interface EventChannel {
  emit(event: string, data: unknown): void;
  fixture?: true;
}
type HostWindow = {
  _takx?: unknown;
  _takxPanel?: { isVisible(): boolean };
  __atakBridge?: EventChannel;
  _authBridge?: AuthBridge;
  _apiBridge?: ApiBridge;
  _fixtureDock?: DockBridge;
};
const w = (): HostWindow => window as unknown as HostWindow;

export const authBridge = (): AuthBridge | undefined => w()._authBridge;
export const apiBridge = (): ApiBridge | undefined => w()._apiBridge;
export const dockBridge = (): DockBridge | undefined => w()._fixtureDock;

/** The runtime's visibility event (ReactivePanel.VISIBLE_EVENT). */
export const VISIBLE_EVENT = 'dropDownVisible';
export const AUTH_EVENT = 'fixture-auth';
export const API_EVENT = 'fixture-api';

type Listener = (data: unknown) => void;
const listeners = new Map<string, Set<Listener>>();

/** Subscribes to an event the plugin's Java (or the runtime) emits; returns the unsubscribe. */
export function on(event: string, fn: Listener): () => void {
  let set = listeners.get(event);
  if (!set) listeners.set(event, (set = new Set()));
  set.add(fn);
  return () => set!.delete(fn);
}

/** What arrived on the channel, for the page's diagnostics line. */
export const received = { events: 0 };

/**
 * WORKAROUND(#146, removed by #185): the runtime delivers ReactivePanel.emit as
 * `window.__atakBridge && window.__atakBridge.emit(name, data)`, and only the SDK defines that global, so a page
 * without the SDK defines it itself or every event is silently dropped. Must run before the runtime's first event,
 * which is why main.tsx calls it before anything else. A channel already there still gets every event.
 */
export function installEventChannel(): void {
  const previous = w().__atakBridge;
  if (previous?.fixture) return;
  w().__atakBridge = {
    fixture: true,
    emit(event, data) {
      received.events++;
      try {
        previous?.emit(event, data);
      } catch (e) {
        console.warn(`[arsenal-shaped] earlier event channel threw on ${event}`, e);
      }
      listeners.get(event)?.forEach((fn) => {
        try {
          fn(data);
        } catch (e) {
          console.warn(`[arsenal-shaped] listener for ${event} threw`, e);
        }
      });
    },
  };
}

/** Whether the event channel in the window is this page's own (the #146 workaround is in place). */
export const ownEventChannel = (): boolean => w().__atakBridge?.fixture === true;

/** How the page learned its bridges were there: `takxready`, already injected at startup, or not at all. */
export type HostReady = 'takxready' | 'already-injected' | 'timeout';

/**
 * WORKAROUND(#146, removed by #185): bridges are injected after the page's first script and announced by
 * `takxready`, so the page can't tell synchronously that it is inside TAKX and must wait before its first bridge
 * call. Bounded, so a host that never injects is a visible error rather than a blank page.
 */
export function whenHostReady(timeoutMs = 15_000): Promise<HostReady> {
  if (w()._takx !== undefined && w()._authBridge !== undefined) return Promise.resolve('already-injected');
  return new Promise((resolve) => {
    const done = (how: HostReady) => {
      window.removeEventListener('takxready', onReady);
      clearTimeout(timer);
      resolve(how);
    };
    const onReady = () => done('takxready');
    window.addEventListener('takxready', onReady);
    const timer = setTimeout(() => done('timeout'), timeoutMs);
  });
}

/** Contract methods (bridge-contract.json) missing from the injected bridges, as `bridge.method`. */
export function missingBridgeMethods(): string[] {
  const missing: string[] = [];
  for (const [name, methods] of Object.entries(contract as Record<string, string[]>)) {
    const b = (window as unknown as Record<string, Record<string, unknown> | undefined>)[name];
    for (const m of methods) if (!b || typeof b[m] !== 'function') missing.push(`${name}.${m}`);
  }
  return missing;
}

export function parse<T>(json: string): T {
  return JSON.parse(json) as T;
}

/** The panel's visibility at startup (the runtime keeps `_takxPanel` in step with `dropDownVisible`). */
export const panelVisible = (): boolean => w()._takxPanel?.isVisible() ?? true;
