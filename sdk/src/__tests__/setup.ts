import { beforeEach } from 'vitest';
import type { NativeBridge } from '../types';
import * as stores from '../stores';

/**
 * A complete fake `window._takx` with neutral answers ('null', 'false', '[]'), ported from atak-reactive's
 * createMockBridge minus the Android-only and deferred methods. Override what a test needs. To simulate a bridge
 * that lacks a method (every feature method before Phase 3), use `createCoreBridge`.
 */
export function createMockBridge(overrides?: Partial<NativeBridge>): NativeBridge {
  return {
    ...createCoreBridge(),
    // Location and camera
    getSelfLocation: () => 'null',
    getMapCenter: () => 'null',
    panTo: () => {},
    // Markers
    addMarker: () => 'null',
    updateMarker: () => 'false',
    removeMarker: () => 'false',
    setMarkerIcon: () => 'true',
    // Map items
    getMapItemsSnapshot: () => '[]',
    getMapItem: () => 'null',
    getPluginMarkers: () => '[]',
    startMapItemStream: () => {},
    stopMapItemStream: () => {},
    setItemMeta: () => 'true',
    setItemMetaDouble: () => 'true',
    setItemMetaBool: () => 'true',
    getItemMeta: () => 'null',
    // Map groups
    getMapGroups: () => '[]',
    createMapGroup: () => 'true',
    removeMapGroup: () => 'true',
    setGroupVisible: () => 'true',
    // Preferences
    getPreference: () => 'null',
    setPreference: () => 'true',
    removePreference: () => 'true',
    // Shapes
    addShape: () => 'null',
    addCircle: () => 'null',
    addEllipse: () => 'null',
    addRectangle: () => 'null',
    updateShape: () => 'false',
    removeShape: () => 'false',
    getPluginShapes: () => '[]',
    // CoT
    startCotStream: () => {},
    stopCotStream: () => {},
    sendCot: () => 'true',
    sendCotToContacts: () => 'true',
    // Coordinates
    toMGRS: () => '18SUJ2337106519',
    toUTM: () => '18S 323371 4306519',
    fromMGRS: () => JSON.stringify({ lat: 38.8977, lng: -77.0365 }),
    fromUTM: () => JSON.stringify({ lat: 38.8977, lng: -77.0365 }),
    getCoordinateFormat: () => 'dd',
    formatCoordinate: (lat: number, lng: number) => `${lat.toFixed(6)}, ${lng.toFixed(6)}`,
    distanceTo: () => JSON.stringify({ distance: 1000, bearing: 45 }),
    // Panel
    closeDropdown: () => {},
    // Host event bus
    publishHostEvent: () => 'true',
    subscribeHostEvent: () => {},
    unsubscribeHostEvent: () => {},
    ...overrides,
  };
}

/**
 * Only what a TAKX bridge has before Phase 3 (#9's versions and subscribe/unsubscribe), as the real `window._takx`
 * is today. Cast to `NativeBridge`: every feature method is missing, so calls fail with BridgeMethodMissingError.
 */
export function createCoreBridge(overrides?: Partial<NativeBridge>): NativeBridge {
  return {
    getBridgeVersion: () => 'test',
    getBridgeTakxVersion: () => '5.8.0',
    getRuntimeVersion: () => 'test',
    getTakxVersion: () => '5.8.0',
    subscribe: () => {},
    unsubscribe: () => {},
    ...overrides,
  } as NativeBridge;
}

beforeEach(() => {
  // Every store with a reset() (MapItemStore, CotStore, ...), so store tickets don't need to edit this file.
  for (const value of Object.values(stores) as unknown[]) {
    const reset = (value as { reset?: unknown } | null)?.reset;
    if (typeof reset === 'function') reset.call(value);
  }
  delete window._takx;
  delete window._takxPanel;
});
