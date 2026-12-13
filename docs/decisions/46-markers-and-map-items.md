# Markers, map items, the item stream and map events on TAKX 5.8

**Decision:**

### 1. What a "map item" is, and uids
- **Map items** are every `IMapObject` that `IMapObjectManager.getMapObjects()` holds (markers, CoT tracks, devices,
  shapes, annotations), plus the self marker (`getSelfMarker()`) if it isn't among them. Visible or not
  (BHV-MI-14). An item that fails to serialize is skipped.
- **A uid is `MapItem.getUid()`.** TAKX's manager key (`family/type/unitId`, what `getMapObject(String)` takes) is not
  a uid, so every lookup by uid scans `getMapObjects()`.
- **Point markers** (what `updateMarker`, `setMarkerIcon` and `removeMarker` act on) are `PointMapItem`s that aren't
  `IShapeMapObject`s.

### 2. How `addMarker` creates, and ownership (BHV-TX-11)
- Created like TAKX's own point dropper (`IPointDropperService.dropPoint`), with the caller's uid: the CoT type's
  synthetic plugin definition from `PointDropperConfiguration.builder(type).build()`, then
  `IMapObjectManager.getOrCreateMapObject(MapObjectSpec.builder(def).uid(uid).geoPoint(..).cotType(type).name(title)
  .initializer(stamp).build())`. `dropPoint` itself can't take a uid.
- **The owner tag is stamped in the initializer** (`Ownership.StampingInitializer`), which TAKX runs only in
  `constructMapObject`, for a freshly built object. The builder auto-generates a unit id, so the manager key is new and
  TAKX builds a new object; if the initializer didn't run, the returned object already existed and the create is
  refused (nothing stamped, the uid released). No residual on that path.
- **Duplicate uids.** Because the key isn't the uid, TAKX itself would happily build a second object with a uid
  already on the map. So the bridge checks: a caller's uid on the map is refused with a read hop (`'null'`,
  BHV-MI-01), and the create task checks again and creates nothing if the uid appeared meanwhile. **Residual:**
  another thread creating an object with the same uid between that check and the create call, inside the one EDT task.
  Both objects then exist; only the bridge's carries the tag, so nothing is adopted. TAKX creates map objects on the
  EDT, so this needs a plugin creating off the EDT at that moment.
- The initializer also sets `how = 'h-g-i-g-o'`, `editable`/`movable` meta `true` and `allowDrag` (BHV-MI-04).
- **Groups (BHV-MI-02):** TAKX 5.8 gives a map object the group of its type's plugin definition
  (`IMapObject.getGroupName()`) and has no setter, so `options.group` is validated and has no effect; the marker is
  in TAKX's group for its CoT type. No group is ever created.
- `destroy()` removes the markers created through that panel, each only if it still carries the tag (BHV-TX-10). The
  list is the panel's own; ownership is the tag (any panel of the plugin may remove the marker).

### 3. Icons (BHV-MI-09, was OPEN)
- **`asset://<path>` is the plugin jar's resource `<path>`**: ATAK's assets are the APK's, a TAKX plugin's are its
  jar's. The bridge is compiled into each app plugin's jar, so its class loader is the plugin's;
  `getResource(path)` gives the `jar:file:...!/path` URI that TAKX loads and that `getIconImageURI()` (and so
  `iconUri`) reports. `..` and backslashes are refused.
- `shell:` and `vfs:` URIs are passed to TAKX as they are; `file:` must be a file and `jar:` must open. Anything else
  (`http:`, a missing resource) can't be loaded: `setMarkerIcon` and `updateMarker` return `'false'`; `addMarker`
  creates the marker with the type's icon and logs it.
- **`iconColor` is accepted and ignored.** TAKX 5.8 has no tint. The only way would be rendering a tinted copy and
  `setExternalIconImage`, which writes it into the project's VFS and replaces the URI with a `vfs:` one, so `iconUri`
  would no longer be what the page set. Logged here; a later version can add it.
- `iconUri` in `MapItemData` is what `getIconImageURI()` reports, `null` when that is the type definition's own icon
  URI. Seen in TAKX 5.8: a new bridge marker already reports a rendered type icon, `vfs:MapObjectIcons/<hash>.png`,
  and after `setMarkerIcon('asset://icons/reference_point.png')` it reports
  `jar:file:/opt/TAKX/plugins/plugin.takx-reactive-example-0.1.0.jar!/icons/reference_point.png`.

### 4. Serialization (BHV-MI-11..17)
- `MapItemSerializer` is pure (no TAKX type): `MapItemsTakx.read` fills an `Item` from TAKX on the EDT or the thread
  TAKX notified on, and JUnit runs every `types/MapItemData.json` case through it.
- Field mapping: `type` from `getCotType()` (TAKX's `no-defined-type` → `''`); `title` from `getTitle()`;
  `lat`/`lng`/`alt` from `getLocation()` for point items, the centre for circles and ellipses; `group` from
  `getGroupName()` (`''` → `null`); `speed`/`bearing` from `getSpeedInMps()`/`getHeading()`; `remarks` from TAKX's
  own `getRemarks()`; `callsign`, `team`, `how` from meta; `movable`/`editable` from meta if set, else
  `isAllowDrag()` (shapes: `isAllowDrag()`/`isEditable()`).
- `setItemMeta(uid, 'remarks', v)` also calls `setRemarks(v)`, so TAKX's own remarks and the meta agree (BHV-MI-16).
- Shapes: polygons and polylines give `points`/`closed`, rectangles their 4 corners, circles `radius`/`rings`,
  ellipses `width = 2 × semi-major`, `length = 2 × semi-minor`, `angle = orientation`; colours as `#AARRGGBB` from the
  line and fill colours, `strokeWeight` the line width. #48 owns its shapes and may refine this.
- **`getItemMeta` by stored type** (BHV-MI-17): `getAttributeSet().getAttributeValueType(key)` (TAKX 5.8 stores
  boxed `Boolean`/`Integer`/`Long`/`Double`/`String` classes) picks the getter. Checked with `cfr` on TAKX 5.8's
  `platform` and main `load/` jars: `MapObject.getAttributeSet()` returns its own set, and none of `PointMapObject`,
  `MarkerMapObject`, `IconMapObject` overrides it, so meta written through `setMeta*` is what it reads.

### 5. The item stream
- A refcounted `EventStream` (#44). Listeners: `IMapObjectManagerListener` for adds and removes, and one
  `PropertyChangeListener` per item (TAKX fires one for every setter, metadata through its `AttributeSet` included),
  attached on 0 → 1, detached at 0, on page load and on destroy. Bridge writes also raise an explicit refresh
  (BHV-MI-05). A change of an item no longer under the manager is ignored (BHV-MI-25).
- **BHV-MI-41:** each change is serialized when seen and appended in the batcher's lock order; `MapItemsBatch` folds
  that order at flush, so an update appended after a removal of the same uid is dropped unless the uid was re-added.
- Timings stay #44's (100 ms debounce, 300 ms deadline).

### 6. `itemSelected`, `mapClick`, `mapLongPress` (BHV-HO-42, was OPEN)
- **One source: the primary globe's `IGlobeDelegate.addSelectListener`**, attached on the EDT while the page subscribes
  to any of the three, detached on unsubscribe, page load and destroy.
- **`itemSelected`** = `MapObjectSelectEvent.Selected` with a map object. TAKX posts it whenever its selection changes
  (`IMapObjectManager.setSelected`, which a left press on a selectable item calls). A deselection sends nothing.
  `title`/`type` always present, `lat`/`lng` only for a point with a finite position (BHV-MI-30, BHV-HI-07).
- **`mapClick`** = a WorldWind left click with no map object (`isLeftClick() && !hasMapObjects()`), at
  `getGlobeLocationFromPoint(mouseEvent.getPoint())`. This is a passive listener: TAKX's `WWSelectListener`
  notifies every select event, bare-globe clicks included, so no `IGlobeClickService` pick mode (which shows a banner)
  is needed. A click off the globe (no geographic point) is dropped.
- **`mapLongPress`** = a right click with no map object, the desktop's counterpart of a long press (both open the
  context action). TAKX also opens its own context menu for it.
- "No map object" means no marker-like object (`IGlobeMarkerMapObject`) under the cursor, so a click on a drawn shape
  also counts as a map click.

### 7. Test page
- New check `item-selected`: the page selects its marker through TAKX itself (`window.exampleChecks.selectMapItem`
  → `IMapObjectManager.setSelected` on the EDT, `MapItemActions`), never through the bridge, and expects
  `itemSelected` with its own uid, the item's title and type and its position.
- **No `mapClick`/`mapLongPress` check.** A WorldWind select event needs a pick from a rendered frame at the cursor;
  posting synthetic AWT mouse events to the globe component would depend on render timing and on WorldWind classes
  the example doesn't compile against, which is the robot the ticket rules out. Covered by JUnit on the relay; to try
  by hand, `--hold` and click the globe with the example's event log open.
- `set-marker-icon` uses `asset://icons/reference_point.png`, now shipped in the example jar.

### 8. A fix in the shared `Ownership` (#44)
TAKX 5.8's `MapItem.getMetaString(key, default)` throws `NullPointerException` for a `null` default (found in the
first TAKX session: every create failed inside the stamping initializer). `Ownership` now passes `""` (an empty tag
already counted as none), and the JUnit fakes (`FakeItems`, `FakeMapItemsHost`) refuse a null default the same way.

### 9. Review round 1 on PR #62
- **`asset://` stays inside the plugin jar.** A plugin's module loader falls back to TAKX's platform jar and the JDK,
  so `getResource` alone let `asset://gov/takx/…/IMapObject.class` resolve into `platform-5.8.0.jar`. The resolved URL
  is now accepted only if it is exactly `<plugin jar root><path>` (the root taken from `MarkerIcons.class`'s own URL),
  and only image files (`png`, `jpg`, `jpeg`, `gif`, `bmp`, any scheme) are icons; `%` in an asset path is refused.
- **A malformed owner tag** (a non-string `takx-reactive.owner`, settable with TAKX's API, on which TAKX's
  `getMetaString` throws) reads as `Ownership.MALFORMED`: foreign to every plugin, never re-tagged, and one such item
  no longer empties `getPluginMarkers`. Display meta (`callsign`, `team`, `how`) is read the same defensive way.
- **No ghost across batches (BHV-MI-41).** The on-map check, serialization and append of an add/update, and the append
  of a removal, run under one domain lock. TAKX takes an item off the manager before notifying the removal, so an
  update that passed the check is appended before the removal whichever batch each lands in; before, it could land
  alone in a later batch and the SDK store re-added the item. Reproduced deterministically in JUnit.
- **Duplicate uids:** `getMapItem`, `getItemMeta`, `updateMarker`, `setMarkerIcon` and `setItemMeta*` resolve to the
  object carrying this plugin's tag when one has the uid, otherwise the first in TAKX's order (`getMapObjects()`,
  then the self marker). So a plugin never restyles another object while its own exists; the residual in §2 only
  means two objects can share a uid.

### 10. SDK
- `useAtakEvent` calls the latest render's callback through a ref (BHV-HO-46, as #27 did for `useCotEvent`).
- `useMapItem` returns a new object when any serialized field changed, by deep equality (BHV-MI-40).
- Parity `behaviour` entries for both, and for `addMarker`, `removeMarker`, `setMarkerIcon`, `updateMarker`,
  `getItemMeta`, `setItemMeta` and `useMapEvent` (the differences above).

**Context:** #46 (Phase 3), on #44's bridge split and #43/#54's spec (BHV-TX-11 as merged in #56). TAKX facts from
`javap` and `cfr` on TAKX 5.8's `platform-5.8.0.jar` and its main `load/` jar (`MapObjectManager`,
`PointDropperService`, `MapObject`, `WWSelectListener`, `MapObjectSelectEvent`, `AttributeSetBase`).

**Options considered:**
- *Create with `IPointDropperService.dropPoint`.* Rejected: it can't set a uid.
- *Ownership by "an object with that uid appeared after our create".* Rejected by BHV-TX-11: identity, never uid timing.
- *Lock the manager around check and create.* Rejected: `MapObjectManager` is an `@ApplicationScoped` CDI bean, so
  the plugin holds a client proxy; locking it doesn't lock TAKX's instance, and holding TAKX's lock from a plugin is
  fragile anyway. The residual in 2 is recorded instead.
- *`asset://` refused outright.* Rejected: the Test page and every ported plugin use it, and a jar resource is the
  natural meaning.
- *Tint with `setExternalIconImage`.* Deferred: it replaces the URI with a VFS one (see 3).
- *`IGlobeClickService.activate` for clicks (the spike).* Rejected: a pick mode with a banner, not a passive event.
- *A mouse listener on the globe component.* Not needed: the select listener already carries every click with its
  mouse event, without WorldWind types in the bridge.
- *`mapLongPress` as press-and-hold.* Rejected: WorldWind has no such select action, and a right click is the
  desktop's context gesture.

**Consequences:**
- Differences from atak-reactive (parity `behaviour` entries): duplicate uids and bad coordinates refused;
  `removeMarker` only this plugin's markers; `asset://` maps to the plugin jar; `iconColor` ignored; `options.group`
  ignored; typed `getItemMeta`; reserved `takx-reactive.*` keys; read-your-writes; click and long-press gestures.
- `mapClick`/`mapLongPress` are verified by JUnit and the TAKX code path, not by the headless Test page.
- Reversible: icon tinting and group placement can be added later without changing signatures.

**Made by:** implementer agent, #46.
