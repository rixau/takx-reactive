# Map items behaviour (BHV-MI)

Clause ids and titles are atak-reactive's (`behavior/mapitems.md` at 3fb707b); each **Rule** is the TAKX rule.
"Stream" is the page's map item stream (`startMapItemStream`). Every clause here is in 0.1.0 except BHV-MI-33.

## Marker writes

### BHV-MI-01 — addMarker applies documented defaults
- **Rule:** Missing `uid` → a fresh UUID generated on the JavaFX thread; `title` → `'Marker'`; `type` → `'a-u-G'`;
  `iconColor` → 0; no `iconUri` → TAKX's icon for the type. JSON `null` counts as absent. The result is the uid
  used. `'null'` for invalid JSON, missing or invalid `lat`/`lng` (non-finite, out of range), or a uid already on
  the map.
- **TAKX:** atak-reactive accepted NaN coordinates and duplicate uids (`docs/decisions/43-takx-spec.md`).
- **Verify:** `spec/fixtures/methods/addMarker.json`.
- **Refs:** JM-addMarker, TY-MarkerOptions

### BHV-MI-02 — Marker group resolution
- **Rule:** A marker goes into the TAKX group named `options.group` when one exists, otherwise TAKX's default group
  for user markers (#46 names it). An unknown name never fails the call and never creates a group.
- **TAKX:** groups are TAKX's (`IMapObject.getGroupName()`), and TAKX 5.8 sets an item's group from its type's plugin
  definition with no setter, so `options.group` is validated and has no effect: the marker is in TAKX's group for
  its CoT type (#46, `docs/decisions/46-markers-and-map-items.md` §2).
- **Verify:** `addMarker({…, group:'NoSuchGroup'})` returns a uid; the item's `group` is the default.
- **Refs:** JM-addMarker

### BHV-MI-03 — Writes are queued; the result reports acceptance
- **Rule:** See BHV-TX-04. `addMarker`, `updateMarker`, `setMarkerIcon`, `removeMarker` and `setItemMeta*` return at
  once and apply on the EDT in call order. A uid or `'true'` means accepted. `getMapItem` right after `addMarker` may
  return `'null'`. A uid from `addMarker` is usable by `updateMarker`/`setMarkerIcon`/`removeMarker` in the same JS
  task, before the marker is on the map. A returned uid may never be created: if another item holds the uid when
  the create runs, nothing is created, the uid is released, and a later `getMapItem(uid)` returns `'null'` or the
  other item, `getPluginMarkers` doesn't list it and `removeMarker(uid)` returns `'false'` (BHV-TX-11).
- **TAKX:** lookups also run on the EDT (atak-reactive's open question on binder-thread reads).
- **Verify:** `addMarker` then `updateMarker(uid,{title:'B'})` in one task: `'true'`, and the item ends up titled `B`.
- **Refs:** JM-addMarker, JM-updateMarker, JM-setMarkerIcon, JM-removeMarker, JM-setItemMeta

### BHV-MI-04 — Created markers behave like user markers
- **Rule:** A bridge-created marker is editable, movable and removable in TAKX's own UI, and serializes with
  `editable: true`, `movable: true`, `how: 'h-g-i-g-o'`.
- **TAKX:** as atak-reactive; #46 maps the flags onto TAKX's object properties.
- **Verify:** `getMapItem(uid)` after the add has applied.
- **Refs:** JM-addMarker, TY-MapItemData

### BHV-MI-05 — Every bridge change surfaces as an update
- **Rule:** While the stream runs, a change made through `updateMarker` (position, title, type, icon),
  `setMarkerIcon`, `setItemMeta*` or `updateShape` produces a `mapItemsChanged` entry for that uid with the new state,
  even if TAKX's own listeners don't report that kind of change (raise an explicit refresh if needed).
- **TAKX:** as atak-reactive (fix 5da9c52).
- **Verify:** Each change → an entry within one deadline.
- **Refs:** JM-updateMarker, JM-setMarkerIcon, JM-setItemMeta, EV-mapItemsChanged

### BHV-MI-06 — Never refresh an item that is off the map
- **Rule:** No update is emitted for an item that has been removed, including a change queued before a removal that
  runs after it.
- **TAKX:** as atak-reactive.
- **Verify:** `removeMarker(uid)` then `updateMarker(uid, …)` in one task: the net result has `uid` removed only.
- **Refs:** JM-updateMarker, JM-removeMarker, EV-mapItemsChanged

### BHV-MI-07 — updateMarker is a partial update
- **Rule:** Only fields present change. Position changes only when both `lat` and `lng` are present. `iconColor` is
  ignored without `iconUri`; `iconUri` without `iconColor` is untinted. Present but invalid coordinates → `'false'`.
- **TAKX:** as atak-reactive, plus coordinate validation.
- **Verify:** `updateMarker(uid,{lat:1})` leaves the position unchanged.
- **Refs:** JM-updateMarker, TY-MarkerUpdateOptions

### BHV-MI-08 — updateMarker/setMarkerIcon target any marker
- **Rule:** They resolve the uid among all point markers in TAKX, and return `'false'`
  for an unknown uid, a non-marker item, or invalid JSON.
- **TAKX:** as atak-reactive (plugins restyle CoT and user markers).
- **Verify:** On a TAKX user marker: `'true'`; on a shape uid: `'false'`.
- **Refs:** JM-updateMarker, JM-setMarkerIcon

### BHV-MI-09 — setMarkerIcon requires iconUri
- **Rule:** No `iconUri` → `'false'`, nothing changes. A URI TAKX can't load → `'false'`. Otherwise the icon is set
  with `IMapObject.setIconImage(URI)` and the item's `iconUri` is what `getIconImageURI()` reports.
- **TAKX:** **a difference, decided by #46** (`docs/decisions/46-markers-and-map-items.md` §3). TAKX loads icons from
  `shell:`, `vfs:`, `file:` and `jar:` URIs (`IIconMapObject.PROTOCOL_SCHEME_*`), not ATAK's `asset://`, and has no
  tint API. `asset://<path>` is the plugin jar's resource `<path>`: the bridge sets the `jar:file:…!/<path>` URI, which
  is also what `iconUri` then reports; only an entry of the plugin's own jar counts (never a parent loader's), and
  only image files. `shell:`/`vfs:` pass through, `file:` must exist, `jar:` must open; anything
  else is `'false'`. `iconColor` is accepted and ignored. Parity `behaviour` entry on `setMarkerIcon`.
- **Verify:** `setMarkerIcon(uid,{})` → `'false'`.
- **Refs:** JM-setMarkerIcon, TY-MarkerIconOptions

### BHV-MI-10 — removeMarker removes this plugin's markers and its own CoT
- **Rule:** `removeMarker(uid)` removes, and returns `'true'` for, a point item carrying this plugin's owner tag
  (BHV-TX-11): a marker it created, or a track created from atom CoT (`a-…`) it sent internally with a new uid
  (#49: the bridge creates it, stamped in the creating call's initializer, never one another plugin, TAKX or the
  network created). Internal CoT of other types stays untagged: `'false'`, and the plugin can't re-send their uid
  (BHV-CO-08). For anything
  else (another plugin's item, a TAKX user item, network CoT, a shape, an unknown uid) it returns `'false'` and removes
  nothing. Ownership is the tag only, never "a uid this plugin once sent".
- **TAKX:** **changed**: atak-reactive removed any map item by uid; it was the SDK's only generic delete. TAKX
  follows the ownership rule #27 set for `removeShape` (BHV-GE-13) and #46's ticket. The cost: 0.1.0 has no way for a
  page to delete another plugin's items, TAKX user items or network CoT (`docs/decisions/43-takx-spec.md`; #46 adds
  the parity `behaviour` entry). The CoT half keeps #49's Test page `cleanup` possible.
- **Verify:** `removeMarker(<TAKX user marker>)` → `'false'`, the marker stays; `sendCot(e,'internal')` then
  `removeMarker(e.uid)` → `'true'`, the track goes.
- **Refs:** JM-removeMarker

## Serialization (MapItemData)

### BHV-MI-11 — Base fields are always present
- **Rule:** Every item has all 17 base fields: `uid`, `type`, `title`, `lat`, `lng`, `alt`, `visible`, `group`,
  `callsign`, `team`, `speed`, `bearing`, `remarks`, `how`, `editable`, `movable`, `iconUri`. `type` and `title` are
  `''` when the item has none, never absent. `group` is the TAKX group name or `null`. `lat`/`lng`/`alt` are `null`
  for items without a point. `iconUri` is `null` for non-markers and markers without one. Defaults: strings `''`,
  booleans `false`, `speed`/`bearing` 0 (BHV-TX-02).
- **TAKX:** atak-reactive omitted `type` and `group` when null (its drift); TAKX never omits a base field.
- **Verify:** `spec/fixtures/types/MapItemData.json`.
- **Refs:** TY-MapItemData, JM-getMapItem, JM-getMapItemsSnapshot

### BHV-MI-12 — Non-finite numbers never reach the wire
- **Rule:** NaN/Infinity in `lat`, `lng`, `alt` → `null`; in `speed`, `bearing` → 0; in an optional kind-specific
  number (`strokeWeight`, `radius`, `rings`, `width`, `length`, `angle`, a point's `alt`) → the key is omitted; a
  point whose `lat` or `lng` is non-finite is left out of `points`. An item is never dropped for this.
- **TAKX:** atak-reactive threw on NaN kind-specific numbers and dropped the item (its drift); speed/bearing could be `null`.
- **Verify:** An item with unknown altitude serializes with `"alt":null`.
- **Refs:** TY-MapItemData

### BHV-MI-13 — Kind-specific fields
- **Rule:** Shapes add `strokeColor`, `fillColor` (`'#AARRGGBB'`, upper case) and `strokeWeight`. Polylines and
  polygons add `points` and `closed`. **Rectangles add `points` (their 4 corners) and `closed: true`.** Circles add
  `radius` and `rings`; ellipses `width`, `length`, `angle`; **circles and ellipses carry their centre in
  `lat`/`lng`.** Routes drawn in TAKX, if #46 serializes them, add `points`, `closed` and the route fields. Fields
  for other kinds are omitted.
- **TAKX:** atak-reactive gave circles and ellipses no centre and rectangles no corners (its open question);
  `docs/decisions/43-takx-spec.md`. #48 records anything TAKX can't express.
- **Verify:** `spec/fixtures/types/MapItemData.json` circle and rectangle cases.
- **Refs:** TY-MapItemData

### BHV-MI-14 — The snapshot covers every map item
- **Rule:** `getMapItemsSnapshot` returns every item TAKX has, visible or not, including the self marker and items
  other plugins and TAKX own. An item that fails to serialize is skipped; any other failure returns `'[]'`. #46
  decides which TAKX object kinds count as map items and records it.
- **TAKX:** as atak-reactive.
- **Verify:** Hide an item: it's still in the snapshot with `visible: false`.
- **Refs:** JM-getMapItemsSnapshot

## Metadata

### BHV-MI-15 — Metadata setters report existence
- **Rule:** `setItemMeta*` return `'true'` when an item with the uid exists (any kind) and the write is queued,
  `'false'` otherwise. `setItemMetaDouble` with a non-finite value → `'false'`. All three return `'false'` for a
  reserved key (BHV-TX-11) and write nothing.
- **TAKX:** existence is a read hop (BHV-TX-04).
- **Verify:** `setItemMeta('nope','k','v')` → `'false'`.
- **Refs:** JM-setItemMeta, JM-setItemMetaDouble, JM-setItemMetaBool

### BHV-MI-16 — Only well-known meta keys appear in MapItemData
- **Rule:** A metadata write always triggers an update (BHV-MI-05), but only `callsign`, `team`, `how`, `remarks`,
  `editable`, `movable` are reflected as fields. `speed` and `bearing` come from TAKX's speed and heading
  (`getSpeedInMps`, `getHeading`). Other keys are readable only with `getItemMeta`.
- **TAKX:** #46 maps each field to TAKX's own property where one exists.
- **Verify:** `setItemMeta(uid,'remarks','x')` → an update with `remarks: 'x'`; `setItemMeta(uid,'foo','y')` → an update without `foo`.
- **Refs:** JM-setItemMeta, TY-MapItemData

### BHV-MI-17 — getItemMeta reads any meta value by its stored type
- **Rule:** `getItemMeta(uid, key)` returns the value as a string, or `'null'` when the item or key is absent. The
  bridge asks TAKX for the key's stored type, `MapItem.getAttributeSet().getAttributeValueType(key)`
  (`gov.tak.api.util.AttributeSet`, the store `MapItem`'s `getMeta*` defaults read), and uses the matching getter:
  `String` as is; `Double`/`Float` as Java `Double.toString`/`Float.toString`; `Integer`/`Long` in decimal;
  `Boolean` as `'true'`/`'false'`. Any other stored type (nested attribute sets, arrays, blobs) reads as `'null'`. It
  never calls a getter of the wrong type, so it can't throw `ClassCastException`. This holds for keys written by TAKX
  or another plugin as much as by this bridge.
- **TAKX:** atak-reactive read string meta only (its open question). Confirmed by #46 on TAKX 5.8: `MapObject` returns
  its own set and no concrete class (`PointMapObject`, `MarkerMapObject`, `IconMapObject`) overrides
  `getAttributeSet()`; the stored types are boxed `Boolean`/`Integer`/`Long`/`Double`/`String`.
- **Verify:** `setItemMetaBool(uid,'k',true)` then `getItemMeta(uid,'k')` → `'true'`; a double 42.5 TAKX stored itself
  → `'42.5'`.
- **Refs:** JM-getItemMeta

## The item stream (Java side)

### BHV-MI-18 — The stream is reference-counted per page
- **Rule:** `startMapItemStream` increments the page's count and attaches TAKX listeners on 0 → 1;
  `stopMapItemStream` decrements, never below 0, and detaches at 0. Extra stops are harmless. `pageLoading` and
  `destroy()` force the count to 0 (BHV-TX-06).
- **TAKX:** the `pageLoading` reset answers atak-reactive's open question (`26-core-mapitems-port.md`).
- **Verify:** start, start, stop → events flow; stop → none; stop → no error.
- **Refs:** JM-startMapItemStream, JM-stopMapItemStream

### BHV-MI-19 — Starting doesn't replay; the page starts, then reads the snapshot
- **Rule:** Starting emits nothing for existing items. The SDK store registers its listener, starts the stream and
  then reads the snapshot; the start's EDT work runs before the snapshot read (FIFO), so a change after the start is
  in the stream, and its event reaches the page after the seed.
- **TAKX:** atak-reactive read the snapshot first, so a change in between was lost (its open question,
  `26-core-mapitems-port.md` item 5).
- **Verify:** With items on the map, start and change nothing: no event within 1 s.
- **Refs:** JM-startMapItemStream, JM-getMapItemsSnapshot

### BHV-MI-20 — Geometry changes of existing and new items are observed
- **Rule:** While the stream runs, a position change of any point item and a point-list change of any shape are
  reported as updates, for items that existed at start and items added later, as are adds, removes and TAKX's own
  change notifications. Per-item observers are detached on removal and when the stream stops.
- **TAKX:** as atak-reactive, on TAKX's listeners (#46).
- **Verify:** Drag a pre-existing marker in TAKX after start: an update with the new position.
- **Refs:** EV-mapItemsChanged

### BHV-MI-21 — Stopping detaches, then discards
- **Rule:** When the count reaches 0, the bridge first detaches every observer, then cancels both timers and
  discards the pending batch. A flush that runs after the count reached 0 emits nothing.
- **TAKX:** atak-reactive discarded first and detached after, so a late change was emitted after the stop (its
  drift). TAKX must not port that order.
- **Verify:** Change an item and stop within 50 ms: no event.
- **Refs:** JM-stopMapItemStream

### BHV-MI-22 — Batch timing: debounce plus deadline
- **Rule:** See BHV-TX-09. Reference values: 100 ms debounce, 300 ms deadline. #44 sets TAKX's.
- **TAKX:** as atak-reactive (fix 7bc5c51).
- **Verify:** A change every 20 ms for 2 s → about one event per deadline, the first within the deadline.
- **Refs:** EV-mapItemsChanged

### BHV-MI-23 — Per-uid coalescing within a batch
- **Rule:** The batch holds the net result per uid: an update of a uid in `added` replaces that entry (stays in
  `added`); an add drops a pending update; a remove drops pending add and update and records the uid once in
  `removed`; remove then add keeps the uid in both `removed` and `added`; repeated updates keep the latest; arrays
  keep first-insertion order per uid.
- **TAKX:** as atak-reactive (`PendingMapItemBatch`'s cases).
- **Verify:** Port `PendingMapItemBatchTest`'s cases to JUnit.
- **Refs:** EV-mapItemsChanged, TY-MapItemsChangedEvent

### BHV-MI-24 — Client apply order: removed, updated, added
- **Rule:** A client applies `removed`, then `updated`, then `added`; `updated` and `added` upsert.
- **TAKX:** as atak-reactive (SDK `mapItemStore`).
- **Verify:** `spec/fixtures/events/mapItemsChanged.json` remove-and-re-add case.
- **Refs:** TY-MapItemsChangedEvent

### BHV-MI-25 — Updates for off-map items are dropped at the source
- **Rule:** Change notifications for an item that is no longer on the map are ignored.
- **TAKX:** as atak-reactive.
- **Verify:** See BHV-MI-06.
- **Refs:** EV-mapItemsChanged

### BHV-MI-26 — Change capture is thread-safe and lossless
- **Rule:** Notifications may arrive on any thread. Appending to the batch, arming timers and swapping the batch out
  happen under one lock; serializing and emitting happen outside it. A change never lands in an emitted batch.
- **TAKX:** as atak-reactive; see BHV-TX-09.
- **Verify:** Mutate 500 items from a background thread: the final store equals a fresh snapshot.
- **Refs:** EV-mapItemsChanged

### BHV-MI-27 — Items are serialized at change time
- **Rule:** Each add/update entry is serialized when its change is observed; the batch carries the last state per uid.
- **TAKX:** as atak-reactive. Serialization reads TAKX objects, so it runs on the EDT or on the thread TAKX notified
  on, never on the JavaFX thread.
- **Verify:** Two changes in one batch: the entry has the second state.
- **Refs:** EV-mapItemsChanged

### BHV-MI-28 — removed may name uids the client never saw
- **Rule:** Clients ignore unknown uids in `removed` and don't count them as structural changes.
- **TAKX:** as atak-reactive.
- **Verify:** `addMarker` then `removeMarker` in one task → uid in `removed` only; no structural callback.
- **Refs:** TY-MapItemsChangedEvent

### BHV-MI-41 — An update never follows a removal of the same uid in one batch
- **Rule:** An update observed before a removal is never delivered after it, in that batch or a later one (#46:
  check, serialize and append under one lock with the removal's append). Once a uid's removal is in the pending batch, a later update for it does not go into `updated` unless the
  uid was re-added in the same batch (then it replaces the `added` entry). The check runs under the same lock as the
  removal, after serialization: an update notification serialized before the removal and appended after it is
  discarded.
- **TAKX:** atak-reactive defect (the update was checked outside the lock, so a removed item came back in JS).
  **#46 must fix it** with #44's batcher.
- **Verify:** Move a marker continuously from a background thread while removing it on the EDT, many times: no
  batch has the uid in both `removed` and `updated`.
- **Refs:** EV-mapItemsChanged, TY-MapItemsChangedEvent

## itemSelected

### BHV-MI-29 — itemSelected on selection, subscription-gated
- **Rule:** While `itemSelected` is subscribed, selecting a map item in TAKX emits `{uid, type, title, lat?, lng?}`,
  one per selection, not batched.
- **TAKX:** TAKX's selection event (`MapObjectSelectEvent`).
- **Verify:** `on('itemSelected')`, select a marker: the uid matches; after the last `off`, nothing.
- **Refs:** EV-itemSelected, JM-subscribe

### BHV-MI-30 — itemSelected encoding
- **Rule:** `title` and `type` are always present (`''` when none). `lat`/`lng` are present only for point items with
  a finite position; a non-finite position omits them, it never drops the event.
- **TAKX:** atak-reactive omitted `title` and dropped the event on NaN (defect BHV-HI-07). **#46 must do this.**
- **Verify:** `spec/fixtures/events/itemSelected.json` untitled case.
- **Refs:** EV-itemSelected, TY-ItemSelectedEvent

## SDK store and hooks

### BHV-MI-31 — The store re-seeds by replacing
- **Rule:** On every 0 → 1 subscriber transition, on every `takxready` and on `dropDownVisible true`, `mapItemStore`
  replaces (not merges) its cache with a fresh snapshot. Re-seeds coalesce within one task.
- **TAKX:** `26-core-mapitems-port.md` items 1 and 4 add the `takxready` and resume re-seeds.
- **Verify:** `__tests__/MapItemStore.test.ts`, `__tests__/resync26.test.tsx`.
- **Refs:** JM-getMapItemsSnapshot

### BHV-MI-32 — One native stream per store
- **Rule:** The store starts the stream once while it has any subscriber and stops it once when the last leaves;
  it starts it again on every `takxready` while it has subscribers (the host count was reset by `pageLoading`).
- **TAKX:** `26-core-mapitems-port.md` item 1.
- **Verify:** `__tests__/MapItemStore.test.ts`.
- **Refs:** JM-startMapItemStream, JM-stopMapItemStream

### BHV-MI-34 — Plugin markers are owned by the plugin and removed on destroy
- **Rule:** Markers created with `addMarker` are owned by the plugin (BHV-TX-11), whichever panel created them.
  `getPluginMarkers` serializes the plugin's markers still on the map; it survives page loads. Destroying a panel
  removes the markers created through it (BHV-TX-10).
- **TAKX:** no renderer death (defect BHV-HI-10 doesn't apply).
- **Verify:** `addMarker`, reload the page, `getPluginMarkers()` still lists it; stop the plugin: it's gone.
- **Refs:** JM-getPluginMarkers, JM-addMarker, JM-removeMarker

### BHV-MI-35 — SDK managedUids drives usePluginMarkers
- **Rule:** `usePluginMarkers` returns the store's items whose uid is in the SDK's page-local set (BHV-HO-47), not
  `getPluginMarkers`. The two diverge after a reload.
- **TAKX:** as atak-reactive.
- **Verify:** `__tests__/hooks/usePluginMarkers.test.ts`.
- **Refs:** JM-getPluginMarkers, JM-addMarker

### BHV-MI-36 — Subscribers get the snapshot synchronously and every batch
- **Rule:** `subscribe` calls back synchronously with the current filtered items; every batch calls every item
  subscriber with a fresh filtered array.
- **TAKX:** as atak-reactive.
- **Verify:** `__tests__/MapItemStore.test.ts`.
- **Refs:** EV-mapItemsChanged

### BHV-MI-37 — Structural subscribers fire only on add/remove
- **Rule:** Structural callbacks fire after a batch that removed a known uid or added anything, and on a re-seed;
  never for update-only batches.
- **TAKX:** the re-seed call is `26-core-mapitems-port.md`'s.
- **Verify:** `__tests__/MapItemStore.test.ts`.
- **Refs:** EV-mapItemsChanged

### BHV-MI-38 — matchesFilter semantics
- **Rule:** Present criteria are ANDed; `type` ending in `*` is a prefix match, otherwise exact; `group` and
  `visible` exact; `meta[k]` matches `String(item[k] ?? '')` on top-level MapItemData fields. A Java filter, if #46
  adds one, matches exactly the same.
- **TAKX:** as atak-reactive.
- **Verify:** `__tests__/MapItemStore.test.ts`.
- **Refs:** TY-MapItemFilter

### BHV-MI-39 — useMapItems filter stability
- **Rule:** Filters with equal `JSON.stringify` are the same filter; the first render returns `[]`.
- **TAKX:** as atak-reactive.
- **Verify:** `__tests__/hooks/useMapItems.test.ts`.
- **Refs:** TY-MapItemFilter

### BHV-MI-40 — useMapItem reports every change to its item
- **Rule:** `useMapItem(uid)` is `null` until the item is present and after it's removed. It returns a new object
  whenever any serialized field of the item changed (icon, remarks, alt, shape fields included), and keeps the
  previous object only when nothing changed.
- **TAKX:** atak-reactive defect: it compared only uid/lat/lng/title/visible/type, so `setMarkerIcon` and
  `setItemMeta` changes never reached `useMapItem`. The ported SDK still does (`sdk/src/hooks/useMapItems.ts`);
  **#46 must fix it** (with a parity-allowlist `behaviour` entry).
- **Verify:** `setMarkerIcon` on a rendered item: `useMapItem` re-renders with the new `iconUri`.
- **Refs:** EV-mapItemsChanged

## Not in 0.1.0

| Clause | Title | Status |
|---|---|---|
| BHV-MI-33 | Store needs a real bridge | Replaced by `25-missing-bridge-methods.md` rule 4 (`callBridgeOr`; the mock outside TAKX) |
