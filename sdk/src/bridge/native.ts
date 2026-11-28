// Internal: how every SDK function reaches the bridge. Not re-exported from the package (bridge/index.ts doesn't
// list this module), except BridgeMethodMissingError, which core.ts re-exports.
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

/** The injected bridge, or the mock until the runtime injects `window._takx`. Checks the version once. */
export function getBridge(): NativeBridge {
  const bridge = window._takx ?? mockBridge;

  if (!versionChecked) {
    const bridgeVersion = bridge.getBridgeVersion?.() ?? 'unknown';
    // The mock answers until the runtime injects window._takx, which happens after the page's load event (and
    // can come before or after the first SDK call). Latching on the mock's answer would mean the real bridge's
    // version is never checked.
    if (bridgeVersion !== 'mock') versionChecked = true;
    const problem = mismatchMessage(bridge, bridgeVersion);
    if (problem) console.warn(problem);
  }

  return bridge;
}

function versionOf(bridge: NativeBridge): string {
  try {
    return bridge.getBridgeVersion?.() ?? 'unknown';
  } catch {
    return 'unknown';
  }
}

/**
 * Thrown by an SDK function whose bridge method the injected `window._takx` doesn't have. Until Phase 3 that is
 * every feature method on a real TAKX; after it, only a bridge older than the SDK (which the version check also
 * warns about). Catchable: `e instanceof BridgeMethodMissingError`, then `e.method`. TAKX-only; not in
 * `@atak-reactive/sdk`, whose calls fail with a `TypeError` instead.
 */
export class BridgeMethodMissingError extends Error {
  /** The `NativeBridge` method that is missing, e.g. `addMarker`. */
  readonly method: string;
  /** The injected bridge's `getBridgeVersion()`, or `unknown`. */
  readonly bridgeVersion: string;

  constructor(method: string, bridgeVersion: string) {
    super(
      `[takx-reactive] bridge has no ${method} (bridge version ${bridgeVersion}, SDK ${SDK_VERSION}). ` +
        `This TAKX bridge doesn't implement it; use a takx-reactive bridge that does.`,
    );
    this.name = 'BridgeMethodMissingError';
    this.method = method;
    this.bridgeVersion = bridgeVersion;
  }
}

/** True when the bridge in use (the injected one, or the mock) has `method`. */
export function hasBridgeMethod(method: BridgeMethod): boolean {
  return typeof (getBridge() as unknown as Record<string, unknown>)[method] === 'function';
}

/**
 * Calls a bridge method. Every SDK wrapper goes through this instead of `getBridge().method(...)`, so a method the
 * injected bridge lacks fails with a `BridgeMethodMissingError` naming it, not `TypeError: ... is not a function`.
 * Without `window._takx` the mock answers, and it implements every method.
 */
export function callBridge<K extends BridgeMethod>(
  method: K,
  ...args: Parameters<NativeBridge[K]>
): ReturnType<NativeBridge[K]> {
  const bridge = getBridge();
  const fn = (bridge as unknown as Record<string, unknown>)[method];
  if (typeof fn !== 'function') throw new BridgeMethodMissingError(method, versionOf(bridge));
  return (fn as (...a: unknown[]) => ReturnType<NativeBridge[K]>).apply(bridge, args);
}
