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
type HostWindow = {
  _takx?: unknown;
  _takxPanel?: { isVisible(): boolean };
  __atakBridge?: unknown;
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

/**
 * The runtime's event channel (#185): `ReactivePanel.emit(name, json)` arrives as a `takx:<name>` CustomEvent on
 * window, `detail` the data. Nothing to install first: a listener added by the page's first script already works.
 */
export const EVENT_PREFIX = 'takx:';

/** What arrived on the channel, for the page's diagnostics line. */
export const received = { events: 0 };

/** Subscribes to an event the plugin's Java (or the runtime) emits; returns the unsubscribe. */
export function on(event: string, fn: Listener): () => void {
  const handler = (e: Event) => {
    received.events++;
    try {
      fn((e as CustomEvent).detail);
    } catch (err) {
      console.warn(`[arsenal-shaped] listener for ${event} threw`, err);
    }
  };
  window.addEventListener(EVENT_PREFIX + event, handler);
  return () => window.removeEventListener(EVENT_PREFIX + event, handler);
}

/** Whether anything defined the 0.1 event global: this page doesn't, and neither does the runtime. */
export const eventGlobal = (): string => (w().__atakBridge === undefined ? 'none' : 'defined');

/**
 * The synchronous host check (#185): the runtime puts `TakxReactive/<version>` in the user agent before the first
 * load, so the page's first script knows it runs inside TAKX, before any bridge is injected. Read once, at startup.
 */
export const inTakxAtStartup: boolean = navigator.userAgent.includes('TakxReactive/');

/** How the page learned its bridges were there: `takxready`, already injected at startup, or not at all. */
export type HostReady = 'takxready' | 'already-injected' | 'timeout';

/**
 * Bridges are injected after the page's load event and announced by `takxready` (the README's "Pages without the
 * SDK"): the page waits for it, or finds them already there, before its first bridge call. Whether it is inside
 * TAKX at all it knows synchronously (`inTakxAtStartup`). Bounded, so a host that never injects is a visible error
 * rather than a blank page.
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
