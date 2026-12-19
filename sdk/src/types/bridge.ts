/**
 * The object the takx-reactive runtime injects as `window._takx` (Java: `dev.atakreactive.takx.bridge.TakxBridge`).
 *
 * Every method is synchronous and runs on TAKX's JavaFX thread (BHV-TX-04). Names
 * and string-marshalled signatures match `@atak-reactive/sdk`'s `NativeBridge`: JSON in and out as strings, `'null'`
 * for no value, `'true'`/`'false'` for results. A write's `'true'` means "accepted", not "applied".
 *
 * Split by domain so each Phase 3 ticket can find its methods; `NativeBridge` combines them. Only `CoreBridge`
 * exists on the Java side before Phase 3: the SDK calls every other method through `callBridge` (bridge/native.ts),
 * which fails with a `BridgeMethodMissingError` while the injected bridge lacks it (#25).
 */

/** Version handshake and event subscription (#9). On every bridge since 0.1.0. */
export interface CoreBridge {
  /** The bridge's version, from version.txt; `unknown` in a build from source, `mock` from the mock bridge. */
  getBridgeVersion(): string;
  /** TAKX version the bridge was compiled against. The TAKX counterpart of atak-reactive's `getBridgeAtakVersion`. */
  getBridgeTakxVersion(): string;
  /** Version of the takx-reactive runtime the panel runs on: the copy bundled in the plugin's own jar (since 0.3), not the JavaFX host's. */
  getRuntimeVersion(): string;
  /** Version of the running TAKX. */
  getTakxVersion(): string;
  subscribe(eventName: string): void;
  unsubscribe(eventName: string): void;
}

/** Phase 3 "Location and camera". */
export interface LocationBridge {
  /** JSON `SelfLocation`, or `'null'`. */
  getSelfLocation(): string;
  /** JSON `GeoPoint`, or `'null'`. */
  getMapCenter(): string;
  /** `zoom` 0 keeps the current zoom. */
  panTo(lat: number, lng: number, zoom: number): void;
}

/** Phase 3 "Map items and markers": markers this plugin owns. */
export interface MarkersBridge {
  /** JSON `MarkerOptions` in; the new uid, or `'null'`. */
  addMarker(optionsJson: string): string;
  updateMarker(uid: string, optionsJson: string): string;
  removeMarker(uid: string): string;
  /** JSON `MarkerIconOptions`. */
  setMarkerIcon(uid: string, optionsJson: string): string;
}

/** Phase 3 "Map items and markers": reading items, the item stream (`mapItemsChanged`) and item metadata. */
export interface MapItemsBridge {
  /** JSON `MapItemData[]`. */
  getMapItemsSnapshot(): string;
  /** JSON `MapItemData`, or `'null'`. */
  getMapItem(uid: string): string;
  /** JSON `MapItemData[]`: markers created by this plugin. */
  getPluginMarkers(): string;
  startMapItemStream(): void;
  stopMapItemStream(): void;
  setItemMeta(uid: string, key: string, value: string): string;
  setItemMetaDouble(uid: string, key: string, value: number): string;
  setItemMetaBool(uid: string, key: string, value: boolean): string;
  /** The value as a string, or `'null'`. */
  getItemMeta(uid: string, key: string): string;
}

/** Phase 3 "Map items and markers": map groups (TAKX's explorer groups), kept by #25's scope decision. */
export interface MapGroupsBridge {
  /** JSON `MapGroupData[]`. */
  getMapGroups(): string;
  /** `parentName` `''` for the root. */
  createMapGroup(name: string, parentName: string): string;
  removeMapGroup(name: string): string;
  /** `visible` is `'true'` or `'false'`, as in atak-reactive. */
  setGroupVisible(name: string, visible: string): string;
}

/** Phase 3 "Preferences". Emits `preferenceChanged`. */
export interface PreferencesBridge {
  /** The value, or `'null'`. */
  getPreference(key: string): string;
  setPreference(key: string, value: string): string;
  removePreference(key: string): string;
}

/** Phase 3 "Shapes". Each `add*` takes its options as JSON and returns the uid, or `'null'`. */
export interface ShapesBridge {
  addShape(optionsJson: string): string;
  addCircle(optionsJson: string): string;
  addEllipse(optionsJson: string): string;
  addRectangle(optionsJson: string): string;
  updateShape(uid: string, optionsJson: string): string;
  removeShape(uid: string): string;
  /** JSON `MapItemData[]`. */
  getPluginShapes(): string;
}

/** Phase 3 "CoT send and receive". The stream delivers `cotReceived`. */
export interface CotBridge {
  startCotStream(): void;
  stopCotStream(): void;
  /** JSON `CotEventData`; `dispatch` is a `CotDispatchTarget`. */
  sendCot(cotJson: string, dispatch: string): string;
  /** JSON `CotEventData` and a JSON array of contact uids. */
  sendCotToContacts(cotJson: string, contactUidsJson: string): string;
}

/**
 * Phase 3 "Core host functions": TAKX's coordinate display preference. Conversions and distance are pure TypeScript
 * (`sdk/src/geo/`, #28), so the bridge has no conversion methods.
 */
export interface CoordsBridge {
  /** A `CoordinateFormat`: one of `dd`, `dm`, `dms`, `mgrs`, `utm`. */
  getCoordinateFormat(): string;
}

/** Phase 3 "Core host functions": the panel. Visibility is `window._takxPanel` and `dropDownVisible` (#8). */
export interface DropdownBridge {
  /** Collapse/hide the panel this page runs in. */
  closeDropdown(): void;
}

/**
 * Phase 3 "Host event bus" (#30), the TAKX replacement for Android intents. The runtime routes events between
 * every panel and Java listener in TAKX and delivers them to a page on its event channel as `takx:__takxHostEvent`
 * (detail {topic, payload, from, panel, self}, #185). Rules (topic grammar, who may publish where, limits) and the
 * Java plan: #30.
 */
export interface HostEventsBridge {
  /**
   * Publish `payloadJson` (one complete JSON value, at most 64 KiB as UTF-8) on `topic` (`<namespace>/<name>`).
   * `'true'` when accepted, else `'refused:<reason>'` with a `HostEventRefusal` reason (`topic`, `namespace`,
   * `reserved`, `payload`, `size`, `rate`, `bytes`). Never delivers before it returns.
   */
  publishHostEvent(topic: string, payloadJson: string): string;
  /**
   * Deliver events on `topic` (exact match) to this page from now on. Idempotent. Dropped on the next page load.
   * At most 256 topics per page; the SDK enforces it before calling, the runtime ignores (and logs) any beyond.
   */
  subscribeHostEvent(topic: string): void;
  /** Stop delivering `topic` to this page. Idempotent. */
  unsubscribeHostEvent(topic: string): void;
}

/** Every method the SDK calls on `window._takx` (the core bridge; a panel may have none, #188). */
export interface NativeBridge
  extends CoreBridge,
    LocationBridge,
    MarkersBridge,
    MapItemsBridge,
    MapGroupsBridge,
    PreferencesBridge,
    ShapesBridge,
    CotBridge,
    CoordsBridge,
    DropdownBridge,
    HostEventsBridge {}

/** The name of a `NativeBridge` method. */
export type BridgeMethod = keyof NativeBridge;

declare global {
  interface Window {
    /** The bridge the runtime injects after the page's load event; the only bridge global the SDK reads. */
    _takx?: NativeBridge;
    /** The runtime's panel object (#8): `isVisible()` is the panel's visibility when the page starts. */
    _takxPanel?: { isVisible(): boolean };
    /**
     * The 0.1 event global (same name as `@atak-reactive/sdk`). Since #185 events arrive on the runtime's channel
     * (`takx:<name>` CustomEvents on window); the SDK keeps this as a shim (marked `_takxShim`) that re-dispatches
     * there, for code that calls it. A page's own `__atakBridge` still gets every event from the runtime.
     */
    __atakBridge?: {
      emit(event: string, data: unknown): void;
      /** Set on a shim that re-dispatches on the channel: the runtime skips it, so nothing arrives twice. */
      _takxShim?: boolean;
    };
    /**
     * The delivered event's name, set only while the runtime calls a page's own `__atakBridge.emit` (#185); the SDK's
     * shim ignores a call for that same event then, and only that event (#221).
     */
    __takxDelivering?: string;
  }
}
