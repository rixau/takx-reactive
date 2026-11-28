import type { NativeBridge } from '../types';
import { mockBridge } from '../mock';
import { SDK_VERSION } from '../version';

export { SDK_VERSION };

let versionChecked = false;

/** Versions that are never compared: a build from source has no version, the mock is not a real bridge. */
function comparable(v: string): boolean {
  return v !== 'unknown' && v !== 'mock';
}

function mismatchMessage(bridge: NativeBridge, bridgeVersion: string): string | null {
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
  const bridge = getBridge();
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
