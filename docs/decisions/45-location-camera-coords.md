# Location, camera and coordinate format on TAKX: self marker plus provider fallback, a marker listener plus a poll, web map zoom levels, never `utm`

**Decision:**

### 1. Self position: TAKX's self marker, then the location provider's fix
- `getSelfLocation` and `selfLocationChanged` read `IMapObjectManager.getSelfMarker()` (a `PointMapItem`). TAKX's
  `LocationTracker` moves it with `setGeoPointMetaData` on every `LocationChanged`, firing property `"Location"`.
- If the marker has no valid point, the active provider's fix (`ILocationProviderManager.getCurrentLocation()`) is
  used. The tracker blanks the marker (an empty `GeoPointMetaData`, NaN point) when TAKX's "show self marker"
  preference is off, while the provider still has a fix.
- `'null'` when neither has a valid point.
- **Payload** (BHV-HO-43, unchanged spec): `alt` only for a valid **HAE** altitude (an AGL one is omitted);
  `bearing` = the marker's heading (`hasHeading`/`getHeading`) or the fix's `"bearing"` metadata, normalised to
  [0, 360), 0 when unknown; `speed` = `getSpeedInMps` or the fix's `"speed"` metadata (TAKX's network provider sets
  both from CoT), 0 when unknown or negative.

### 2. `selfLocationChanged`: a `Location` listener plus a 1 s poll, through #44's subscription stream
- A `subscribedStream` with `BatchTiming.SELF_LOCATION` (250 ms debounce, 1 s deadline, #44). While the page is
  subscribed, on the EDT:
  - a `"Location"` property listener on the self marker (fires from whatever thread moved it; `EventStream.add` is
    thread-safe);
  - a poll every 1 s (`Batcher.Scheduler`, so a Swing timer and no thread) that moves the listener if TAKX replaced
    the marker, and adds to the batch when the position it reads differs from the last one polled or sent.
- The batch carries no data: the serializer reads the position once, at flush, on the EDT, and sends the latest
  value. A flush with no fix sends nothing (the event has no `null` payload; the page sees a lost fix on its next read).
- So a fix that arrives after subscribing is delivered (BHV-HO-11), also with a blank marker or a marker created
  later. Pause, page loads and destroy follow #44's stream rules (dropped while paused, `useSelfLocation` re-reads).
- **Why not CDI `LocationChanged`:** `lib/` is compiled into every app plugin, so an observer bean in it would exist
  once per plugin (and per bridge version), would have to find live bridges through static state, and CDI delivers
  the project-load backlog before any panel exists (spike). A listener attached only while subscribed has none of
  that. `LocationChanged` is what moves the marker, so the marker listener sees the same changes.
- **Why the poll:** the marker listener alone misses a blank marker ("show self marker" off) and a replaced marker.
  Its cost is one EDT read per second, only while a page is subscribed.

### 3. `panTo`: `zoom` is a web map zoom level, matched in metres per pixel
- `zoom > 0` means the scale of Web Mercator level `zoom` (OSM, Google, Mapbox, Leaflet) at the target latitude:
  `mpp = 40,075,016.686 · cos(lat) / (256 · 2^zoom)` metres per pixel (levels above 30 count as 30).
- TAKX zooms by camera distance: `IGlobeViewController.goTo(lat, lng, d)` turns `d` into metres per pixel with
  `MapSceneModel.gsd(d, fov, height)` = `2·d·tan(fov/2)/height` (`GlobeViewController.goTo(DDD)` → `zoomToGsd`). So
  the queued EDT task reads the primary globe's view, the scene model `GlobeViewController` itself uses
  (`getPortableMapRenderer().getMapSceneModel(false, UpperLeft)`: `camera.fov` in degrees and `height` in pixels),
  and flies to `d = mpp · (height/2) / tan(fov/2)` (at least 1 m; TAKX clamps to its own limits). Zoom `z` in TAKX
  then shows the same metres per pixel as zoom `z` in a web map at that latitude, whatever the globe's size.
- Without a usable view (no globe, zero height) the zoom is kept and that is logged. `zoom <= 0` keeps the current
  distance (`IGlobeDelegate.goTo(lat, lng, false)`; `true` would cap the distance at a hundredth of the globe's
  radius). Both fly there animated and **reset heading and tilt** to 0.
- Non-finite or out-of-range `lat`/`lng`, or a non-finite `zoom`, is refused on the JavaFX thread (logged, nothing
  queued); otherwise the call returns at once and the camera moves on the EDT (BHV-TX-04).
- This answers atak-reactive's open question on `panTo`'s zoom (BHV-HO-45). ATAK's `zoomTo` took a map scale.
- **Review round 1 on PR #61:** the first version used `d = C/2^z`, which ignored the field of view and the globe's
  height. In a 900 px tall globe at 38.9° that is about 1.5–2 levels more zoomed in than a web map, and the gap
  changes with the panel's height. Since the unit is fixed once released, it is now matched in metres per pixel.
- **Verified in TAKX:** the Test page check `pan-to-zoom` pans with a zoom and compares TAKX's own scale
  (`MapSceneModel.gsd` of the primary globe, read by `TakxTruth.metresPerPixel` through
  `exampleChecks.metresPerPixel`, not the bridge) with the web map value, within 5 %.

### 4. `getCoordinateFormat`: TAKX 5.8's four systems, never `utm`
- A read on the EDT: `IUserPreferenceManager.newCoordinateSystemMonitor(..)`, `getCurrentValue()`, `dispose()`, so
  the bridge keeps no preference listener (the SDK reads it on mount and on `takxready`, BHV-GE-32).
- `DECIMAL_DEGREES` → `dd`, `DM_DEGREES` → `dm`, `DMS_DEGREES` → `dms`, `MGRS` → `mgrs`, matched by constant
  name. TAKX 5.8 has no UTM, so **`utm` never occurs on 5.8**; a future `UTM` constant would map to `utm`. Unset,
  unknown, no preference service or a timeout → `dd`.

### 5. Test page ground truth and the new check
- **`TakxTruth`** gets TAKX's `IMapObjectManager`, `IGlobeManager`, `ILocationProviderManager` and
  `IUserPreferenceManager` from CDI, looked up by `HeadlessChecks` (never through the bridge); its methods run on the
  EDT (`HeadlessChecks` hops there).
  - `prepare()` sets a **fixed self position** with `ILocationProviderManager.setFixedLocation(38.8977, -77.0365,
    HAE 15.2)` (TAKX's Fixed provider becomes active and fires `LocationChanged`, which moves the self marker), and
    the coordinate format to **MGRS** (`IUserPreferenceManager.put(UserPreferenceEntry.COORDINATE_SYSTEM, "MGRS")`).
    Both live in the session's throw-away ProjectData, so nothing is restored.
  - `read()` adds `selfLocation` (the self marker's point, or the provider's fix if the marker is blank), `mapCenter`
    (the primary globe's centre) and `coordinateFormat` (the preference through TAKX's monitor).
- **New check `self-location-changed`:** the page subscribes, asks `window.exampleChecks.moveSelfLocation` (Java:
  `TakxTruth.moveSelf`, i.e. `setFixedLocation`, queued to the EDT) to move the self position by 0.0123°, waits for a
  `selfLocationChanged` at that point, then moves it back. A do-nothing bridge sends no event, so the stub run fails
  it (the stub panel's channel gets the same mover, so it fails on a real move, not on a refusal).
- **Found in TAKX, session 1:**
  - `StubFeatureBridge` extends the real `TakxBridge`, so it inherited the real `selfLocationChanged` stream and the
    stub run passed `self-location-changed`. The stub now ignores `subscribe` for stubbed feature events
    (`STUBBED_EVENTS`; later tickets add theirs, e.g. #46's map events).
  - TAKX flies its camera after startup, so a `mapCenter` truth read at once was mid-flight (truth 20.4, -27.4; the
    bridge's later read 38, -75). `HeadlessChecks` now waits until TAKX's centre has held still for 1 s (at most
    20 s) before reading the truth.
- **The source guard rejects unicode escapes** in `TakxTruth.java` (PR #58 review round 3): javac decodes `\u` before
  comments and strings end, so code could hide in a comment.

**Context:** #45 (Phase 3), contracts `spec/contract/location.yaml`, `coords.yaml`; `26-core-mapitems-port.md`,
`28-coordinates-in-typescript.md` item 5, `32-test-page-port.md` 3a, `44-bridge-split.md`; TAKX 5.8 bytecode
(`LocationTracker`, `LocationProviderManager`, `ALocationProvider`, `GlobeViewController`, `PreferenceMonitor`).

**Options considered:**
- *Self position from `ILocationProviderManager.getCurrentLocation()` only.* Rejected as the primary source: the self
  marker is what TAKX shows and carries heading and speed; the provider is the fallback.
- *A CDI observer of `LocationChanged` in the bridge.* Rejected (see 2).
- *Poll only.* Rejected: up to a second of extra latency on every fix; the listener gives the debounce's latency.
- *Emit the current position once on subscribe.* Rejected: not a change; `useSelfLocation` reads on mount anyway.
- *`zoom` as TAKX's camera distance in metres.* Rejected: the SDK's fixtures and callers pass small numbers like 12,
  which is a usable web map level and a useless 12 m distance; web map levels are what React map users expect.
- *`zoom` as camera distance `C/2^z`* (this PR's first version). Rejected in review: not a web map level, and its
  scale depends on the panel's height.
- *`zoom` as ATAK's map scale.* Rejected: TAKX has no such scale on its API.
- *Keep a coordinate system monitor for the bridge's life.* Rejected: a listener to dispose on destroy, for a value
  read twice per page.
- *A unique-only `\u` guard (escapes outside comments).* Rejected: TakxTruth has no reason for any `\u`.

**Consequences:**
- Parity allowlist (`sdk/parity-allowlist.json`) `behaviour` entries: `getCoordinateFormat` (never `utm` on 5.8),
  `panTo` (zoom = a web map level's metres per pixel, validation, heading/tilt reset), `getSelfLocation` (payload, provider fallback),
  `useSelfLocation` (coalesced event, late fix, paused drop).
- **Limitations:** no `utm` on TAKX 5.8; `panTo` resets heading and tilt and always animates; a lost fix sends no
  event; an AGL altitude is not converted to HAE (omitted); a change between a page's first read and its
  subscription reaching the EDT can be missed until the next change or re-read (the SDK reads before it subscribes).
- `LocationTakx` is the domain's seam to TAKX (`LocationTakxServices` in TAKX), because TAKX's `GeoPoint` and globe
  types need native and WorldWind classes that unit tests don't have.
- Reversible, except the `zoom` unit, which page code will depend on once released.

**Made by:** implementer agent, #45.
