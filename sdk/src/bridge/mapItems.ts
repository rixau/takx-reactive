// Map items: snapshot, stream, metadata, icons (#26), ported from @atak-reactive/sdk@0.5.1 with the same names and
// signatures. Plain functions: they call the bridge with callBridge() and throw a BridgeUnavailableError when it
// can't answer. Hooks and stores use callBridgeOr instead (docs/decisions/25-missing-bridge-methods.md).
// Phase 3 bridge methods these need: see the list at the top of ./core.ts.
import type { MapItemData, MarkerIconOptions } from '../types';
import { callBridge } from './native';

function parseList(raw: string): MapItemData[] {
  if (raw === '[]' || raw === 'null') return [];
  return JSON.parse(raw) as MapItemData[];
}

/** Every item on the map right now. */
export function getMapItemsSnapshot(): MapItemData[] {
  return parseList(callBridge('getMapItemsSnapshot'));
}

/** One item by uid, or null. */
export function getMapItem(uid: string): MapItemData | null {
  const raw = callBridge('getMapItem', uid);
  if (raw === 'null') return null;
  return JSON.parse(raw) as MapItemData;
}

/** Markers this plugin created, as TAKX reports them. */
export function getPluginMarkers(): MapItemData[] {
  return parseList(callBridge('getPluginMarkers'));
}

/**
 * Asks TAKX to push `mapItemsChanged` events. `mapItemStore` (and the map-item hooks) start and stop the stream
 * themselves; call this only when listening with `on('mapItemsChanged', ...)` directly. Accepted, not applied
 * (docs/decisions/0000-write-contract-sync.md).
 */
export function startMapItemStream(): void {
  callBridge('startMapItemStream');
}

/** Stops the `mapItemsChanged` stream started with `startMapItemStream`. Accepted, not applied. */
export function stopMapItemStream(): void {
  callBridge('stopMapItemStream');
}

/**
 * Sets a string metadata value on an item. `true` means the write was accepted, not applied: the item's change
 * arrives later through the item stream (docs/decisions/0000-write-contract-sync.md).
 */
export function setItemMeta(uid: string, key: string, value: string): boolean {
  return callBridge('setItemMeta', uid, key, value) === 'true';
}

/** Sets a numeric metadata value on an item. `true` means accepted, not applied. */
export function setItemMetaDouble(uid: string, key: string, value: number): boolean {
  return callBridge('setItemMetaDouble', uid, key, value) === 'true';
}

/** Sets a boolean metadata value on an item. `true` means accepted, not applied. */
export function setItemMetaBool(uid: string, key: string, value: boolean): boolean {
  return callBridge('setItemMetaBool', uid, key, value) === 'true';
}

/** A metadata value as a string, or null when the item or key is missing. */
export function getItemMeta(uid: string, key: string): string | null {
  const raw = callBridge('getItemMeta', uid, key);
  if (raw === 'null') return null;
  return raw;
}

/**
 * Changes a marker's icon. `true` means the change was accepted, not applied
 * (docs/decisions/0000-write-contract-sync.md).
 */
export function setMarkerIcon(uid: string, options: MarkerIconOptions): boolean {
  return callBridge('setMarkerIcon', uid, JSON.stringify(options)) === 'true';
}
