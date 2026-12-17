// Internal: how every SDK function reaches the bridge. Not re-exported from the package (bridge/index.ts doesn't
// list this module), except the BridgeUnavailableError classes and isSupported (hasBridgeMethod), which core.ts
// re-exports.
import type { BridgeMethod, NativeBridge } from '../types';
import { mockBridge } from '../mock';
import { SDK_VERSION } from '../version';

let versionChecked = false;

/** Versions that are never compared: a build from source has no version, the mock is not a real bridge. */
function comparable(v: string): boolean {
  return v !== 'unknown' && v !== 'mock';
}

export function mismatchMessage(bridge: NativeBridge, bridgeVersion: string): string | null {
  if (!comparable(bridgeVersion) || !comparable(SDK_VERSION) || bridgeVersion === SDK_VERSION) return null;
  // The TAKX build is named when the bridge can report it: the bridge jar is built per TAKX version, so the
  // wrong artifact is a failure the version number alone doesn't describe.
  let takx: string | undefined;
  try {
    takx = bridge.getBridgeTakxVersion?.();
  } catch {
    takx = undefined;
  }
  return (
    `[takx-reactive] Version mismatch: SDK ${SDK_VERSION}, bridge ${bridgeVersion}` +
    `${takx && comparable(takx) ? ` (built against TAKX ${takx})` : ''}. ` +
    `Run 'npx @takx-reactive/cli init' to sync.`
  );
}

/** The token takx-reactive's runtime appends to the WebView's user agent before the first load (`ReactivePanel`). */
const RUNTIME_UA_TOKEN = /\bTakxReactive\//;
/** Secondary signal: WebKit's default user agent in a JavaFX WebView. */
const JAVAFX_UA_TOKEN = /\bJavaFX\//;

/**
 * True when the page runs inside TAKX. The primary signal is the runtime's own `TakxReactive/<version>` token in
 * the user agent, which it sets before any page script runs (bundle and dev server alike). A JavaFX WebView without
 * it (a JavaFX app that isn't takx-reactive's runtime, or a runtime older than the token) also counts: refusing the
 * mock there fails loudly, while using it would fail silently.
 */
export function inTakxHost(): boolean {
  const ua = typeof navigator !== 'undefined' ? (navigator.userAgent ?? '') : '';
  return RUNTIME_UA_TOKEN.test(ua) || JAVAFX_UA_TOKEN.test(ua);
}

/**
 * True inside TAKX when the panel has no core bridge: the runtime injected `window._takxPanel` (and the plugin's own
 * bridges) but no `window._takx`, because the plugin registered only custom bridges (#188). The runtime sets both
 * globals in the same injection, so this is never a guess about timing: before the injection neither is there.
 */
export function noCoreBridge(): boolean {
  return !window._takx && typeof window._takxPanel === 'object' && window._takxPanel !== null && inTakxHost();
}

/**
 * The mock is selected only outside any host (a normal browser for development, jsdom in tests). Inside TAKX the
 * SDK never falls back to it: before `window._takx` is injected, feature calls throw `BridgeNotReadyError`.
 */
function usingMock(): boolean {
  return !window._takx && !inTakxHost();
}

/**
 * Safety net for a host check that misses: feature methods the mock answered. If `takxready` arrives afterwards,
 * the page was in TAKX after all and those answers were fake, so it says so loudly.
 */
const mockAnswered = new Set<string>();
window.addEventListener('takxready', () => {
  if (mockAnswered.size === 0) return;
  console.error(
    `[takx-reactive] The mock bridge answered ${[...mockAnswered].join(', ')} before TAKX injected window._takx: ` +
      `those results were fake and any writes were lost. The page didn't recognise TAKX ` +
      `(user agent: ${navigator.userAgent}). Please report this.`,
  );
  mockAnswered.clear();
});

const CORE_METHODS: ReadonlySet<string> = new Set([
  'getBridgeVersion',
  'getBridgeTakxVersion',
  'getRuntimeVersion',
  'getTakxVersion',
  'subscribe',
  'unsubscribe',
]);

/**
 * The bridge for version reads only (`getVersionInfo`): the injected one, else the mock's `mock` versions (inside
 * TAKX too, with `native: false`). Never used for feature calls. Checks the version once.
 */
export function peekBridge(): NativeBridge {
  const bridge = window._takx ?? mockBridge;
  checkVersion(bridge);
  return bridge;
}

/**
 * The bridge to call: the injected `window._takx`, or the mock outside any host. Inside TAKX before injection it
 * throws `BridgeNotReadyError` naming `method`.
 */
export function getBridge(method = 'the bridge'): NativeBridge {
  if (!window._takx && !usingMock()) {
    throw noCoreBridge() ? new NoCoreBridgeError(method) : new BridgeNotReadyError(method);
  }
  return peekBridge();
}

function checkVersion(bridge: NativeBridge): void {
  if (versionChecked) return;
  const bridgeVersion = bridge.getBridgeVersion?.() ?? 'unknown';
  // The mock answers until the runtime injects window._takx, which happens after the page's load event (and
  // can come before or after the first SDK call). Latching on the mock's answer would mean the real bridge's
  // version is never checked.
  if (bridgeVersion !== 'mock') versionChecked = true;
  const problem = mismatchMessage(bridge, bridgeVersion);
  if (problem) console.warn(problem);
}

function versionOf(bridge: NativeBridge): string {
  try {
    return bridge.getBridgeVersion?.() ?? 'unknown';
  } catch {
    return 'unknown';
  }
}

/**
 * The bridge can't answer a call: either it isn't injected yet (`BridgeNotReadyError`) or it lacks the method
 * (`BridgeMethodMissingError`). Hooks and stores catch this (see `callBridgeOr`); plain functions throw it.
 * TAKX-only; not in `@atak-reactive/sdk`.
 */
export class BridgeUnavailableError extends Error {
  /** The `NativeBridge` method that was called, e.g. `addMarker`. */
  readonly method: string;

  constructor(method: string, message: string) {
    super(message);
    this.name = 'BridgeUnavailableError';
    this.method = method;
  }
}

/**
 * Thrown by an SDK function called inside TAKX before the runtime has injected `window._takx` (it does so after
 * the page's load event, then dispatches `takxready`). Wait for `takxready` (or `isNative()`) before calling.
 */
export class BridgeNotReadyError extends BridgeUnavailableError {
  constructor(method: string) {
    super(
      method,
      `[takx-reactive] bridge not ready: ${method} was called before TAKX injected window._takx. ` +
        `Call it after the takxready event (isNative() is true from then on).`,
    );
    this.name = 'BridgeNotReadyError';
  }
}

/**
 * Thrown by an SDK function called inside TAKX in a panel without a core bridge: the plugin built its panel with only
 * its own bridges (`ReactivePanel.builder(...).addBridge(...)`, no `.bridge(new TakxBridge(...))`), so the page has no
 * `window._takx` and no map, marker, CoT, preference or host event API (#188). Hooks and stores return their empty
 * values instead (one warning per method). Catchable: `e instanceof NoCoreBridgeError`, or as any
 * `BridgeUnavailableError`. TAKX-only; not in `@atak-reactive/sdk`.
 */
export class NoCoreBridgeError extends BridgeUnavailableError {
  constructor(method: string) {
    super(
      method,
      `[takx-reactive] no core bridge: ${method} needs window._takx, and this panel has none (the plugin registered ` +
        `only its own bridges). Register new TakxBridge(...) with ReactivePanel.Builder.bridge to use it.`,
    );
    this.name = 'NoCoreBridgeError';
  }
}

/**
 * Thrown by an SDK function whose bridge method the injected `window._takx` doesn't have. Until Phase 3 that is
 * every feature method on a real TAKX; after it, only a bridge older than the SDK (which the version check also
 * warns about). Catchable: `e instanceof BridgeMethodMissingError`, then `e.method`. TAKX-only; not in
 * `@atak-reactive/sdk`, whose calls fail with a `TypeError` instead.
 */
export class BridgeMethodMissingError extends BridgeUnavailableError {
  /** The injected bridge's `getBridgeVersion()`, or `unknown`. */
  readonly bridgeVersion: string;

  constructor(method: string, bridgeVersion: string) {
    super(
      method,
      `[takx-reactive] bridge has no ${method} (bridge version ${bridgeVersion}, SDK ${SDK_VERSION}). ` +
        `This TAKX bridge doesn't implement it; use a takx-reactive bridge that does.`,
    );
    this.name = 'BridgeMethodMissingError';
    this.bridgeVersion = bridgeVersion;
  }
}

/**
 * True when a call to `method` would reach a bridge that implements it: the injected `window._takx` has it, or the
 * page is outside any host (the mock has every method). False inside TAKX before injection. Never calls the method,
 * so it has no side effects. Exported as `isSupported`. Test-page and hook checks use it (or the plain function) to
 * skip instead of passing on a hook's empty value (#25).
 */
export function hasBridgeMethod(method: BridgeMethod): boolean {
  if (!window._takx && !usingMock()) return false;
  return typeof (peekBridge() as unknown as Record<string, unknown>)[method] === 'function';
}

/**
 * Calls a bridge method. Every SDK function goes through this (or `callBridgeOr`) instead of
 * `getBridge().method(...)` or `window._takx?.method()`, so a call the bridge can't answer fails with a
 * `BridgeUnavailableError` naming the method, not `TypeError: ... is not a function`, and never reaches the mock
 * inside TAKX.
 */
export function callBridge<K extends BridgeMethod>(
  method: K,
  ...args: Parameters<NativeBridge[K]>
): ReturnType<NativeBridge[K]> {
  const bridge = getBridge(method);
  if (bridge === mockBridge && !CORE_METHODS.has(method)) mockAnswered.add(method);
  const fn = (bridge as unknown as Record<string, unknown>)[method];
  if (typeof fn !== 'function') throw new BridgeMethodMissingError(method, versionOf(bridge));
  return (fn as (...a: unknown[]) => ReturnType<NativeBridge[K]>).apply(bridge, args);
}

const warned = new Set<string>();

/**
 * For hooks and stores (never throw from render, effects or subscriptions): `callBridge`, but a
 * `BridgeUnavailableError` returns `fallback` (the hook's empty value) and logs one warning per method and cause.
 * Other errors still throw. Pair it with `onBridgeReady` to re-read or restart once the bridge arrives.
 */
export function callBridgeOr<K extends BridgeMethod>(
  fallback: ReturnType<NativeBridge[K]>,
  method: K,
  ...args: Parameters<NativeBridge[K]>
): ReturnType<NativeBridge[K]> {
  try {
    return callBridge(method, ...args);
  } catch (e) {
    if (!(e instanceof BridgeUnavailableError)) throw e;
    const key = `${e.name}:${method}`;
    if (!warned.has(key)) {
      warned.add(key);
      console.warn(e.message);
    }
    return fallback;
  }
}

/** Runs `fn` on every `takxready` (each injection of `window._takx`). Returns the unsubscribe function. */
export function onBridgeReady(fn: () => void): () => void {
  window.addEventListener('takxready', fn);
  return () => window.removeEventListener('takxready', fn);
}
