# Geometry behaviour (BHV-GE)

Clause ids and titles are atak-reactive's (`behavior/geometry.md` at 3fb707b); each **Rule** is the TAKX rule. In
0.1.0: shapes, map groups and the coordinate display preference. Routes, navigation and geofences are deferred;
coordinate conversion and distance moved to the SDK (`28-coordinates-in-typescript.md`).

## Common

### BHV-GE-01 — String-encoded results
- **Rule:** See BHV-TX-01. Creates return the uid or `'null'`; `updateShape`, `removeShape` and the map group writes
  return exactly `'true'`/`'false'`. Invalid JSON never throws: creates `'null'`, the others `'false'`.
- **TAKX:** as atak-reactive (route and navigation methods aren't in 0.1.0).
- **Verify:** Each method with `optionsJson = "{"`.
- **Refs:** JM-addShape, JM-addCircle, JM-addEllipse, JM-addRectangle, JM-updateShape

### BHV-GE-02 — Accepted is not applied
- **Rule:** See BHV-TX-04. Shape and map group writes validate on the JavaFX thread, decide the result, then apply on
  the EDT. Errors while applying are logged only. `getPluginShapes`/`getMapItem` right after an add may not show it;
  a read made after the add on the same page queues behind it on the EDT and does.
- **TAKX:** reads hop to the EDT behind earlier writes, so read-after-add from the same page sees the shape.
- **Verify:** `addCircle` then `getPluginShapes()` in one task: contains the circle.
- **Refs:** JM-addShape, JM-updateShape, JM-removeShape, JM-createMapGroup, JM-getPluginShapes

### BHV-GE-03 — Colour strings
- **Rule:** Colours are hex strings, `#` optional: 8 digits are `AARRGGBB`, 6 digits `RRGGBB` with alpha `FF`. Any
  other length, or non-hex digits, is invalid: a create returns `'null'`, `updateShape` returns `'false'` and applies
  nothing. Serialized colours are `'#AARRGGBB'` upper case.
- **TAKX:** atak-reactive decoded other lengths to transparent black and silently dropped an invalid key, and every key
  after it, in an update (`docs/decisions/43-takx-spec.md`).
- **Verify:** `addCircle({…, strokeColor:'#80FF0000'})` reads back `'#80FF0000'`; `strokeColor:'red'` → `'null'`.
- **Refs:** TY-ShapeOptions, TY-ShapeUpdateOptions

### BHV-GE-04 — Points are validated
- **Rule:** A point is `{lat, lng, alt?}`; `lat` and `lng` must be finite and in range, else the call fails
  (`'null'`/`'false'`). Missing `alt` is unknown, not 0. Polyline/polygon points honour `alt`; circle and ellipse
  centres and rectangle corners are 2-D.
- **TAKX:** atak-reactive's SHOULD is a MUST: it accepted NaN.
- **Verify:** `addShape({points:[{lat:'x',lng:2}]})` → `'null'`.
- **Refs:** TY-GeoPoint, TY-ShapeOptions

### BHV-GE-05 — Caller-supplied uid
- **Rule:** A `uid` in the options is used verbatim; without one, a random UUID. A uid already on the map makes the
  create fail (`'null'`). JSON `null` for any option counts as absent (never the string `"null"`).
- **TAKX:** atak-reactive created a second item with the same uid and turned `null` into `"null"` (its open question).
- **Verify:** `addCircle({uid:'c1',…})` → `'c1'`; again → `'null'`.
- **Refs:** JM-addShape, JM-addCircle, JM-addEllipse, JM-addRectangle, JM-addMarker

## Shapes

### BHV-GE-06 — addShape defaults and validation
- **Rule:** `points` must be non-empty. Defaults: `title 'Shape'`, `closed true`, `editable true`, `archive true`,
  `strokeColor '#FFFF0000'`, `fillColor '#33FF0000'`, `strokeWeight 1`. The shape is user-editable and deletable like
  a hand-drawn one.
- **TAKX:** as atak-reactive; `closed` picks polygon or polyline in `IShapeService`.
- **Verify:** `addShape({points:[]})` → `'null'`; three points read back with `closed:true`, `strokeWeight:1`.
- **Refs:** JM-addShape, TY-ShapeOptions

### BHV-GE-07 — addCircle defaults and validation
- **Rule:** `center` required, `radius` > 0 and finite (metres). Defaults: `title 'Circle'`, `rings 1`, `editable
  true`, `archive true`, `strokeColor '#FFFF0000'`, `fillColor '#33000000'`.
- **TAKX:** as atak-reactive.
- **Verify:** `radius:0` → `'null'`; `radius:500, rings:3` reads back with both.
- **Refs:** JM-addCircle, TY-CircleOptions

### BHV-GE-08 — addEllipse defaults and validation
- **Rule:** `center` required; `width` and `length` > 0 (metres); `angle` degrees, default 0. Defaults: `title
  'Ellipse'`, `editable true`, `archive true`, `strokeColor '#FF00FF00'`, `fillColor '#33FFFF00'`.
- **TAKX:** #48 records which axis `width`/`length` are and how `angle` is measured in TAKX (atak-reactive's open question).
- **Verify:** `length:0` → `'null'`; a valid ellipse reads back with its `width`, `length`, `angle`.
- **Refs:** JM-addEllipse, TY-EllipseOptions

### BHV-GE-09 — addRectangle requires exactly four corners
- **Rule:** `points` must have exactly 4 valid corners, in perimeter order. Defaults: `title 'Rectangle'`, `editable
  true`, `archive true`, `strokeColor '#FFFFFFFF'`, `fillColor '#00000000'`. No sub-group is created.
- **TAKX:** atak-reactive's sub-group was ATAK-only.
- **Verify:** 3 points → `'null'`; 4 → a uid.
- **Refs:** JM-addRectangle, TY-RectangleOptions

### BHV-GE-10 — Where created shapes live, and archiving
- **Rule:** Shapes go where TAKX keeps user-drawn shapes (`IShapeService`). `archive: true` (default) persists the
  shape across a TAKX restart like a hand-drawn one; `archive: false` doesn't. Created shapes carry `editable` as
  given.
- **TAKX:** #48 maps `archive` onto TAKX's shape options and records any gap. Archived shapes survive `destroy()`
  (BHV-TX-10).
- **Verify:** Add a default shape, restart TAKX: it's there.
- **Refs:** JM-addShape, TY-ShapeOptions

### BHV-GE-11 — updateShape targets this plugin's shapes
- **Rule:** `updateShape(uid, opts)` returns `'false'` unless `uid` is a shape this plugin owns (BHV-TX-11) and every present
  key is valid; otherwise `'true'`, before anything applies. After applying, the item is refreshed so the stream sees it.
- **TAKX:** **changed**: atak-reactive matched any shape on the map. TAKX limits it to the plugin's own shapes (any of its panels, also after a restart, BHV-TX-11), as
  #48's ticket and `27-shapes-and-cot-port.md` do for `removeShape` (`docs/decisions/43-takx-spec.md`).
- **Verify:** `updateShape('nope', {})` → `'false'`; on a TAKX user shape → `'false'`.
- **Refs:** JM-updateShape, EV-mapItemsChanged

### BHV-GE-12 — updateShape is a partial, type-directed patch
- **Rule:** Only present keys apply; keys that don't fit the shape's kind are ignored (not errors). Any shape:
  `strokeColor`, `fillColor`, `strokeWeight`, `title`. Polyline/polygon: `points` (replace all), `closed`. Circle:
  `center`, `radius`, `rings`. Ellipse: `center`, `width`, `length`, `angle`. Rectangle: `points` (exactly 4, else
  the call is `'false'`). All present keys are validated before anything applies; one invalid key → `'false'`,
  nothing applied.
- **TAKX:** atak-reactive applied keys in order and silently stopped at the first that threw, and ignored a wrong
  corner count (`docs/decisions/43-takx-spec.md`).
- **Verify:** `updateShape(circle, {radius:900, width:5})` → `'true'`, radius 900; `updateShape(rect, {points:[a,b]})` → `'false'`.
- **Refs:** JM-updateShape, TY-ShapeUpdateOptions

### BHV-GE-13 — removeShape removes this plugin's shapes only
- **Rule:** `removeShape(uid)` removes a shape this plugin owns (BHV-TX-11) and returns `'true'`; for a marker, route, another
  plugin's or TAKX's shape, or an unknown uid it returns `'false'` and removes nothing. The SDK calls the host first,
  then drops the uid from its own set whatever the answer.
- **TAKX:** atak-reactive defect (removed any item). Fixed by `27-shapes-and-cot-port.md`; #48 implements.
- **Verify:** `removeShape(markerUid)` → `'false'`, the marker stays.
- **Refs:** JM-removeShape

### BHV-GE-14 — getPluginShapes lists this plugin's live shapes
- **Rule:** One MapItemData per shape on the map that this plugin owns (BHV-TX-11), created through any of its panels,
  including archived shapes from before a plugin or TAKX restart; a shape the user deleted is gone. Order unspecified.
- **TAKX:** atak-reactive's set was per bridge instance and lost on any rebuild, so archived shapes became
  unreachable; ownership is on the item instead.
- **Verify:** Add two circles, delete one in TAKX: one item. Add an archived shape, restart TAKX: it's listed and
  `removeShape` removes it.
- **Refs:** JM-getPluginShapes

### BHV-GE-15 — SDK managed shape uids are a local cache
- **Rule:** The SDK's `getManagedShapeUids()` holds the uids `add*` returned on this page, minus those passed to
  `removeShape` once the host answered. It isn't synced with the host and a reload empties it. It is the live set.
- **TAKX:** `27-shapes-and-cot-port.md` item 3 (host first).
- **Verify:** `__tests__/shapes.test.ts`.
- **Refs:** JM-addShape, JM-removeShape

## Coordinate display format

### BHV-GE-29 — Coordinate display format preference
- **Rule:** `getCoordinateFormat()` returns TAKX's coordinate display preference as `'dd'`, `'dm'`, `'dms'` or
  `'mgrs'` (TAKX 5.8 has no UTM), and `'dd'` for anything else, unset or unreadable.
- **TAKX:** atak-reactive returned the raw preference unvalidated; the SDK maps unknown values to `'dd'` as well
  (`28-coordinates-in-typescript.md` item 5). Never `'utm'` on 5.8 needs a parity `behaviour` entry (#45).
- **Verify:** Set TAKX to MGRS: `'mgrs'`.
- **Refs:** JM-getCoordinateFormat

### BHV-GE-32 — useCoordinateFormat reads on mount and on takxready
- **Rule:** Returns `'dd'` until read; reads once on mount and again on `takxready`; doesn't follow later preference
  changes. Falls back to `'dd'` with one warning when the bridge can't answer.
- **TAKX:** `28-coordinates-in-typescript.md` item 5.
- **Verify:** `__tests__/coords.test.ts`.
- **Refs:** JM-getCoordinateFormat

## Map groups

#47 maps them onto TAKX's Explorer only partially (the owner's choice over deferring them,
`docs/decisions/47-map-groups-spike.md`): TAKX user groups are flat and have no visibility. Each clause's **TAKX**
line records the difference. `MapItemData.group` is unrelated: it is the item's CoT type (#46).

### BHV-GE-33 — getMapGroups tree
- **Rule:** One MapGroupData per root group, in a stable order, recursive: `{name, childGroups, itemCount}`.
  `itemCount` counts items directly in the group, not in subgroups. `'[]'` on error.
- **TAKX:** the roots are the Explorer's top-level groups (`Markers`, `Shapes`, `Groups`, `Apps`, ...), user groups
  sit under `Groups`. Every level is sorted by name ignoring case, then name, then TAKX key (TAKX's own order changes
  between runs). `itemCount` counts map items directly in the group, which answers atak-reactive's open question.
  `TakxTruth.mapGroups` reads the root names from TAKX's Explorer API (`32-test-page-port.md`).
- **Verify:** `spec/fixtures/types/MapGroupData.json`.
- **Refs:** JM-getMapGroups

### BHV-GE-34 — useMapGroups refreshes on structural changes and re-seeds
- **Rule:** `[]` until read; reads on mount, then on every structural item change, on `takxready` and on
  `dropDownVisible true`. Group writes emit no event, so the tree isn't refreshed after `createMapGroup` until one of
  those happens.
- **TAKX:** as atak-reactive plus `26-core-mapitems-port.md`'s re-seeds.
- **Verify:** `__tests__/mapGroups.test.ts`.
- **Refs:** JM-getMapGroups, EV-mapItemsChanged

### BHV-GE-35 — createMapGroup
- **Rule:** `'false'` when `name` is empty or over 8192 characters, this plugin already owns (or is creating) a
  group with that name, or `parentName` is not empty. Otherwise a group is created (visible in TAKX's Explorer) and `'true'` returned.
- **TAKX:** a TAKX user group (`createManualGroup`), which TAKX always lists under `Groups`. TAKX user groups are
  flat, so any parent is refused (atak-reactive nested under an existing parent); nothing is ever nested, since
  TAKX's model can't do it consistently. Groups of the same name made by others don't count. The group isn't saved
  with TAKX's Explorer state, so it lives as long as the panel that made it (BHV-GE-38).
- **Verify:** `createMapGroup('Ops','')` → `'true'`; again → `'false'`.
- **Refs:** JM-createMapGroup

### BHV-GE-36 — removeMapGroup only removes this plugin's groups
- **Rule:** `'false'` for any group this plugin doesn't own (BHV-TX-11); otherwise the group is removed and `'true'` returned.
- **TAKX:** ownership is the plugin id's record of created group keys (BHV-TX-11), so another panel of the plugin
  can remove the group; a group deleted in TAKX meanwhile is not removed again. Names are matched against TAKX's
  current names: after the user renames the plugin's `Ops` to `Mine`, `Mine` is the plugin's group and `Ops`
  names nothing of the plugin's (it can be created again).
- **Verify:** `removeMapGroup(<TAKX group>)` → `'false'`.
- **Refs:** JM-removeMapGroup

### BHV-GE-37 — setGroupVisible works on any group
- **Rule:** `visible` is a string; case-insensitive `'true'` shows, anything else hides. This plugin's groups are
  matched first, then any group by name. `'false'` when none matches.
- **TAKX:** TAKX groups have no visibility, so the change shows or hides the map items in the group and its
  subgroups that **this plugin owns** (BHV-TX-11), as they are when the EDT task runs. Other plugins' and the user's
  items never change, and an item added to the group later keeps its own visibility. "By name" is the first match
  in `getMapGroups`' order. Nothing restores visibility: `destroy()` doesn't (as atak-reactive), so the plugin's
  items that outlive the panel (archived shapes, items from its other panels) stay hidden until a page or the user
  in TAKX's Explorer shows them. Whether a hidden archived shape stays hidden across a TAKX restart is unverified.
- **Verify:** `setGroupVisible('Ops','false')` → `'true'`, the group hides.
- **Refs:** JM-setGroupVisible

## Lifecycle

### BHV-GE-38 — destroy() removes plugin-created geometry
- **Rule:** See BHV-TX-10: non-archived shapes and map groups created through the destroyed panel are removed;
  archived shapes stay, still owned by the plugin (BHV-TX-11). A page reload removes nothing.
- **TAKX:** atak-reactive also disposed on renderer death and removed archived shapes.
- **Verify:** As BHV-TX-10.
- **Refs:** JM-addShape, JM-createMapGroup

## Not in 0.1.0

| Clause | Title | Status |
|---|---|---|
| BHV-GE-16 | addRoute defaults and validation | Deferred: routes and navigation (`25-sdk-port-scope.md`) |
| BHV-GE-17 | updateRoute | Deferred: routes |
| BHV-GE-18 | addWaypoint | Deferred: routes |
| BHV-GE-19 | removeWaypoint | Deferred: routes |
| BHV-GE-20 | removeRoute | Deferred: routes |
| BHV-GE-21 | startNavigation and stopNavigation | Deferred: navigation |
| BHV-GE-22 | NavigationState snapshot | Deferred: navigation |
| BHV-GE-23 | Navigation state machine | Deferred: navigation |
| BHV-GE-24 | navigationStateChanged | Deferred: navigation |
| BHV-GE-25 | Navigation relay teardown | Deferred: navigation |
| BHV-GE-26 | useNavigationState | Deferred: navigation |
| BHV-GE-27 | toMGRS and toUTM | Moved to the SDK, pure TypeScript (`28-coordinates-in-typescript.md`) |
| BHV-GE-28 | fromMGRS and fromUTM | Moved to the SDK (`28-coordinates-in-typescript.md`) |
| BHV-GE-30 | formatCoordinate | Moved to the SDK (`28-coordinates-in-typescript.md`) |
| BHV-GE-31 | distanceTo | Moved to the SDK, Karney geodesic (`28-coordinates-in-typescript.md`) |
| BHV-GE-39 | createGeofence | Deferred: geofences |
| BHV-GE-40 | removeGeofence and dismissGeofenceAlert | Deferred: geofences |
| BHV-GE-41 | geofenceAlert payload | Deferred: geofences (its NaN-altitude defect is not ported) |
| BHV-GE-42 | geofenceAlert is never emitted | Deferred: geofences (its defect is not ported) |
| BHV-GE-43 | useGeofenceAlerts accumulates without bound | Deferred: geofences |
| BHV-GE-44 | Mock bridge geometry values | Replaced by the SDK mock, used outside TAKX only (`25-missing-bridge-methods.md`) |
