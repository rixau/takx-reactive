// Core host functions. #9: the version handshake. #26 ports atak-reactive's core functions (location, markers,
// preferences) here; call the bridge with callBridge() from ./native (hooks and stores: callBridgeOr, see
// docs/decisions/25-missing-bridge-methods.md), never getBridge().method() or window._takx?.method() directly.
import { peekBridge, mismatchMessage } from './native';
import { SDK_VERSION } from '../version';

export { SDK_VERSION };
export { BridgeUnavailableError, BridgeNotReadyError, BridgeMethodMissingError } from './native';
export { hasBridgeMethod as isSupported } from './native';

export function isNative(): boolean {
  return typeof window._takx !== 'undefined';
}

/** Versions of everything the page talks to, for a connection/host-info screen. */
export interface VersionInfo {
  /** True once the runtime has injected `window._takx`. */
  native: boolean;
  sdk: string;
  bridge: string;
  /** TAKX version the bridge was compiled against. */
  bridgeTakx: string;
  runtime: string;
  /** The running TAKX's version. */
  takx: string;
  /** The SDK/bridge mismatch warning, or null when they match (or one side has no version to compare). */
  mismatch: string | null;
}

function read(fn: (() => string) | undefined): string {
  try {
    return fn?.() ?? 'unknown';
  } catch {
    return 'unknown';
  }
}

/** Reads every version from the bridge (the mock's `mock` before injection). TAKX-only; not in `@atak-reactive/sdk`. */
export function getVersionInfo(): VersionInfo {
  const bridge = peekBridge();
  const bridgeVersion = read(() => bridge.getBridgeVersion());
  return {
    native: isNative(),
    sdk: SDK_VERSION,
    bridge: bridgeVersion,
    bridgeTakx: read(bridge.getBridgeTakxVersion?.bind(bridge)),
    runtime: read(bridge.getRuntimeVersion?.bind(bridge)),
    takx: read(bridge.getTakxVersion?.bind(bridge)),
    mismatch: mismatchMessage(bridge, bridgeVersion),
  };
}
