import type { SelfLocation } from './common';
import type { MapItemsChangedEvent } from './mapItems';
import type { CotEventData } from './cot';

export interface MapClickEvent {
  lat: number;
  lng: number;
}

export interface ItemSelectedEvent {
  uid: string;
  type: string;
  title: string;
  lat?: number;
  lng?: number;
}

/**
 * Events Java sends to the page in 0.1.0, by name. Keeps `@atak-reactive/sdk`'s name (`AtakEventMap`) so code that
 * imports it ports unchanged (docs/decisions/25-sdk-port-scope.md). atak-reactive's Android-only events
 * (`intentReceived`, `backPressed`, `navVisible`, `dropDownClose`) and the deferred features' events
 * (`navigationStateChanged`, `contactsChanged`, `chatMessage`, `geofenceAlert`, `radialMenuChanged`,
 * `dropDownSizeChanged`) are not in it. `on`/`off` also take names outside the map (a plugin's own events), typed by the caller.
 */
export type AtakEventMap = {
  selfLocationChanged: SelfLocation;
  mapClick: MapClickEvent;
  mapLongPress: MapClickEvent;
  itemSelected: ItemSelectedEvent;
  mapItemsChanged: MapItemsChangedEvent;
  cotReceived: CotEventData[];
  /** The panel went on or off screen (docs/decisions/8-panel-lifecycle.md); the current value is `window._takxPanel.isVisible()`. */
  dropDownVisible: boolean;
  preferenceChanged: { key: string; value: string | null };
};

export type AtakEventName = keyof AtakEventMap;
