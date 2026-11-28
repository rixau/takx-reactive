// Core host functions. #9: the version handshake. #26: location and camera, markers, preferences, ported from
// @atak-reactive/sdk@0.5.1 with the same names and signatures. Every call goes through callBridge() from ./native,
// so a bridge without the method throws BridgeMethodMissingError and a call before injection inside TAKX throws
// BridgeNotReadyError (docs/decisions/25-missing-bridge-methods.md). Hooks and stores use callBridgeOr instead.
//
// Phase 3 bridge methods (Java `TakxBridge`) that #26's exports need, by Phase 3 section:
// - Location and camera: getSelfLocation, getMapCenter, panTo; event selfLocationChanged.
// - Map items and markers: addMarker, updateMarker, removeMarker, setMarkerIcon, getMapItemsSnapshot, getMapItem,
//   getPluginMarkers, startMapItemStream, stopMapItemStream, setItemMeta, setItemMetaDouble, setItemMetaBool,
//   getItemMeta, getMapGroups, createMapGroup, removeMapGroup, setGroupVisible; events mapItemsChanged, mapClick,
//   mapLongPress, itemSelected.
// - Preferences: getPreference, setPreference, removePreference; event preferenceChanged.
// - Core host functions: none beyond #9's CoreBridge (getManagedUids is SDK-side only).
// - Contract: TakxBridge.pageLoading (called before every injection) resets the map-item stream count, and every
//   other refcounted stream (CoT), along with the subscriptions it clears today. mapItemStore re-sends
//   startMapItemStream on each takxready without a matching stop, so a reload or re-injection must start from 0.
// - Contract: the map-item stream keeps running while the panel is paused (only emit() drops); mapItemStore
//   re-seeds on dropDownVisible true instead of restarting it.
import type { GeoPoint, MarkerOptions, MarkerUpdateOptions, SelfLocation } from '../types';
import { peekBridge, mismatchMessage, callBridge } from './native';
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

// ---- Location and camera ----

/** The device's own position, or null when TAKX has no fix. Throws a `BridgeUnavailableError` if the bridge can't answer. */
export function getSelfLocation(): SelfLocation | null {
  const raw = callBridge('getSelfLocation');
  if (raw === 'null') return null;
  return JSON.parse(raw) as SelfLocation;
}

/** The map's current center, or null. Throws a `BridgeUnavailableError` if the bridge can't answer. */
export function getMapCenter(): GeoPoint | null {
  const raw = callBridge('getMapCenter');
  if (raw === 'null') return null;
  return JSON.parse(raw) as GeoPoint;
}

/**
 * Pans the map to `lat`/`lng`; `zoom` omitted (or 0) keeps the current zoom. Returning means the request was
 * accepted, not that the camera has moved (docs/decisions/0000-write-contract-sync.md).
 */
export function panTo(lat: number, lng: number, zoom: string): void {
  callBridge('panTo', lat, lng, Number(zoom));
}

// ---- Markers ----

const managedUids = new Set<string>();

/**
 * Adds a marker owned by this plugin and returns its uid, or null if the bridge refused it. A uid means the marker
 * was accepted, not that it is on the map yet: it shows up in the item stream once applied
 * (docs/decisions/0000-write-contract-sync.md).
 */
export function addMarker(options: MarkerOptions): string | null {
  const raw = callBridge('addMarker', JSON.stringify(options));
  if (raw === 'null') return null;
  managedUids.add(raw);
  return raw;
}

/** Updates a marker. `true` means the update was accepted, not applied (docs/decisions/0000-write-contract-sync.md). */
export function updateMarker(uid: string, options: MarkerUpdateOptions): boolean {
  return callBridge('updateMarker', uid, JSON.stringify(options)) === 'true';
}

/**
 * Removes a marker and forgets it as this plugin's. `true` means the removal was accepted, not applied
 * (docs/decisions/0000-write-contract-sync.md).
 */
export function removeMarker(uid: string): boolean {
  // The bridge first: if it can't answer (BridgeUnavailableError), the marker is still this plugin's.
  const raw = callBridge('removeMarker', uid);
  managedUids.delete(uid);
  return raw === 'true';
}

/** Uids of markers this page added with `addMarker` (and hasn't removed). SDK-side; never calls the bridge. */
export function getManagedUids(): ReadonlySet<string> {
  return managedUids;
}

// ---- Preferences ----

/** A TAKX preference's value, or null when unset. Throws a `BridgeUnavailableError` if the bridge can't answer. */
export function getPreference(key: string): string | null {
  const raw = callBridge('getPreference', key);
  if (raw === 'null') return null;
  return raw;
}

/** Sets a preference. `true` means accepted, not applied (docs/decisions/0000-write-contract-sync.md). */
export function setPreference(key: string, value: string): boolean {
  return callBridge('setPreference', key, value) === 'true';
}

/** Removes a preference. `true` means accepted, not applied (docs/decisions/0000-write-contract-sync.md). */
export function removePreference(key: string): boolean {
  return callBridge('removePreference', key) === 'true';
}
