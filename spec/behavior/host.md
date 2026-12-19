# Host behaviour (BHV-HO)

Clause ids and titles are atak-reactive's (`behavior/host.md` at 3fb707b). Each **Rule** is the TAKX rule. **TAKX**
says how it differs from atak-reactive and why (an issue, or "as atak-reactive"). Clauses that don't apply to
0.2.0 are listed at the end with the reason, not copied.

## Transport

### BHV-HO-01 — One bridge object, injected after load
- **Rule:** The runtime exposes one bridge per panel as `window._takx`, injected after the page's load event,
  followed by a `takxready` event (and again after every page load). A panel registered without a core bridge has
  no `window._takx` at all, only `window._takxPanel` and its custom bridges (BHV-TX-13, #188). The Java bridge stays the same for the panel's
  life, including across page loads; the page gets a frozen JS object with one function per `@BridgeMethod` method of
  it, never the Java object (#187), made again for each page. Every core bridge call is synchronous; arguments and
  results are strings, numbers and booleans, structure is JSON text. A custom bridge's method may be async
  (BHV-TX-12, #189).
- **TAKX:** atak-reactive injected `_atak` before any page script. In TAKX the page can run first, so SDK calls
  before `takxready` throw `BridgeNotReadyError` and hooks re-read on `takxready` (#25).
- **Verify:** `typeof window._takx` is `object` after `takxready`, with exactly the contract's methods; again after a
  reload.
- **Refs:** JM-getBridgeVersion

### BHV-HO-02 — Absent and boolean results are string literals
- **Rule:** See BHV-TX-01: `'null'` for no value, `'true'`/`'false'` for booleans, never a Java null.
- **TAKX:** as atak-reactive; generalised in BHV-TX-01.
- **Verify:** `getPreference('unset')` is exactly `'null'`.
- **Refs:** JM-getPreference, JM-getSelfLocation, JM-getMapCenter, JM-setPreference, JM-removePreference

### BHV-HO-03 — Threading: reads hop to the EDT, writes are queued
- **Rule:** See BHV-TX-04. Calls arrive on the JavaFX thread. Reads wait for the EDT with a timeout; writes return
  at once and apply later on the EDT. The EDT never waits on the JavaFX thread.
- **TAKX:** atak-reactive read on the binder thread without marshalling; TAKX's object model is read on the EDT
  (BHV-TX-04).
- **Verify:** `panTo` then `getMapCenter` in one task: no block, either centre is conformant.
- **Refs:** JM-panTo, JM-closeDropdown

### BHV-HO-04 — Event delivery on the runtime's channel (`takx:<name>` on `window`)
- **Rule:** Java delivers an event by running, on the JavaFX thread, a self-contained script that dispatches
  `new CustomEvent("takx:<name>", { detail: JSON.parse("<json>") })` on `window`, then, if the page defined its own
  `window.__atakBridge.emit` and it isn't marked `_takxShim: true`, calls it with `("<name>", data)`, with
  `window.__takxDelivering` set to the event's name (`"<name>"`) for the duration of that call only; the name and the
  JSON pass as JS string literals. The channel needs no page code: a listener added before the first injection or after
  `takxready` both receive. Events reach a page only once the runtime has injected the bridge into it (BHV-TX-06);
  before that (before the first load completes, between loads) they are dropped and the first such drop of a panel's
  own events is logged once per panel, naming the event (not the visibility event, and not during the same-origin
  navigation window, where the outgoing page still holds the bridge and gets the event). Events emitted from one thread
  reach the page in order. Delivery is fire-and-forget. While the panel is paused, events are queued and delivered on
  resume (BHV-TX-07, #186).
- **TAKX:** atak-reactive spliced raw JSON into the script; TAKX parses (#9). atak-reactive and TAKX 0.1 delivered only
  through `window.__atakBridge.emit`, which only the SDK defined, so a page without the SDK lost every event silently
  (#146); the channel is #185's.
- **Verify:** Emit `a` then `b` from one thread: the listener sees `a` then `b`. Invalid JSON is logged and dropped. A
  page with no SDK and no `__atakBridge` receives an emit; a page with its own `__atakBridge` gets each event once there
  and once on the channel (`EventChannelFxTest`).
- **Refs:** EV-dropDownVisible

### BHV-HO-05 — Payloads are encoder-built and JS-safe
- **Rule:** See BHV-TX-03 for every event, not only `preferenceChanged`.
- **TAKX:** atak-reactive defect BHV-HI-14/BHV-HO-05 (only `preferenceChanged` escaped). Fixed in the transport by
  #9; the encoder rule (BHV-TX-03) is #44's.
- **Verify:** `spec/fixtures/encoding.json`; `preferenceChanged` with a hostile value arrives byte for byte.
- **Refs:** EV-preferenceChanged

### BHV-HO-06 — The subscription set gates the map input events
- **Rule:** `subscribe(name)`/`unsubscribe(name)` add and remove names in a per-page set (idempotent, not counted).
  Java produces `mapClick`, `mapLongPress`, `itemSelected` and `selfLocationChanged` only while their name is in the
  set, and attaches the TAKX listener for one only while it is. Everything else is delivered whatever the set holds:
  `dropDownVisible`, `preferenceChanged`, `mapItemsChanged` (gated by its stream count), `cotReceived` (gated by its
  stream count), `__takxHostEvent` (gated by host event topics) and a plugin's own events. Unknown names are stored.
  `pageLoading` clears the set (BHV-TX-06).
- **TAKX:** atak-reactive never cleared the set (its open question). `navVisible`, `radialMenuChanged` aren't in 0.2.0.
- **Verify:** With nothing subscribed, click the map: no `mapClick`. Subscribe and click: one event.
- **Refs:** JM-subscribe, JM-unsubscribe, EV-mapClick, EV-mapLongPress, EV-itemSelected, EV-selfLocationChanged

### BHV-HO-07 — SDK listener registry: subscribe on first, unsubscribe on last
- **Rule:** `on(event, fn)` calls `subscribe(event)` when the first listener for that event is added; `off` calls
  `unsubscribe` when the last one goes. Duplicates collapse. A throwing listener is logged and the others still run.
  Subscriptions made before `window._takx` exists are sent on `takxready`, and every `takxready` re-sends the set.
- **TAKX:** the `takxready` replay answers atak-reactive's open question (a first `on()` before injection was lost).
- **Verify:** Two listeners → one subscribe; remove both → one unsubscribe. `on()` before injection → subscribe on `takxready`.
- **Refs:** JM-subscribe, JM-unsubscribe

### BHV-HO-08 — `window.__atakBridge` is a shim, created once per page
- **Rule:** The SDK listens on the runtime's channel (BHV-HO-04), one `takx:<name>` window listener per name with SDK
  listeners. When its events module loads it installs `window.__atakBridge = { _takxShim: true, emit }` unless the page
  already has one; the shim's `emit(name, data)` dispatches `takx:<name>` on the channel, for code that calls it
  directly; it does nothing for a call whose `name` equals `window.__takxDelivering` (the runtime calling a page object
  that wraps the shim and forwards the same event to it), and dispatches a call for any other name as usual (a wrapper
  that maps `a` to `b`). A forward made after the runtime's call returns (`setTimeout`) is dispatched again. The runtime skips a shim so marked, so nothing is delivered twice. A page-defined
  `__atakBridge` is kept.
- **TAKX:** atak-reactive's `__atakBridge` was the delivery path itself; on TAKX it is not load-bearing (#185).
- **Verify:** after the SDK loads, `window.__atakBridge._takxShim === true`; `__atakBridge.emit('e', 1)` reaches an
  `on('e')` listener once; a runtime emit reaches it once. A wrapper over the shim that forwards each event and also
  emits `b` when `a` arrives: a runtime emit of `a` reaches `on('a')` once and `on('b')` once (`EventChannelFxTest`,
  `events.test.ts`).
- **Refs:** EV-dropDownVisible

### BHV-HO-09 — Events while the panel is off screen
- **Rule:** See BHV-TX-07: queued (bounded, with per-event "latest only"), delivered once on resume after
  `dropDownVisible true`, never replayed into a new page.
- **TAKX:** atak-reactive held them in the view's queue without limit and replayed them (BHV-HI-31). TAKX 0.1 dropped
  them and relied on a re-sync (#8); 0.2 queues them, bounded (#186), because a page that didn't re-read showed stale
  state (#146).
- **Verify:** Pause the panel, emit from Java, resume: the page gets `dropDownVisible true`, then the event, once.
- **Refs:** EV-dropDownVisible

### BHV-HO-10 — TAKX listeners exist only while something needs them
- **Rule:** A TAKX listener for a gated event is attached when its name enters the subscription set and removed when
  it leaves (or on `pageLoading`/`destroy()`); stream listeners follow their stream counts. Attaching is idempotent,
  and each listener is removed from the exact object it was registered on. A service that isn't available yet is
  looked up again on the next attach, never latched as missing.
- **TAKX:** atak-reactive tied listeners to panel open/close; a TAKX panel isn't reloaded on show, so listeners
  follow subscriptions instead (pausing only stops delivery).
- **Verify:** Subscribe twice, unsubscribe once: no TAKX listener left. #44's JUnit with fakes.
- **Refs:** JM-subscribe, JM-startMapItemStream, JM-startCotStream

### BHV-HO-11 — Self location reaches a page that subscribed before the first fix
- **Rule:** While `selfLocationChanged` is subscribed, a self position that becomes available later (first fix, or
  a fixed location set after start) is delivered.
- **TAKX:** atak-reactive's SHOULD is a MUST: listen to TAKX's location changes, not to the self marker that existed
  at start.
- **Verify:** Subscribe with no fix, then set a fixed location: the event arrives.
- **Refs:** EV-selfLocationChanged

## Version handshake and mock

### BHV-HO-12 — Version methods report real build versions
- **Rule:** `getBridgeVersion()` returns the bridge jar's version from `version.txt`, `'unknown'` in a build from
  source. `getRuntimeVersion()` and `getTakxVersion()` return the runtime's and TAKX's versions or `'unknown'`.
  Since 0.3 (#298, #304) "the runtime" is the copy bundled, relocated, in the plugin's own jar, not a shared TAKX
  plugin: two plugins in one TAKX can report different runtime versions, and neither reports the JavaFX host's
  version. The Gradle plugin bundles the runtime and the bridge at one version, so in a jar it built
  `getRuntimeVersion()` equals `getBridgeVersion()`.
- **TAKX:** done in #9; CI checks the stamps. The 0.1/0.2 major.minor handshake between a plugin's bridge and the
  installed runtime is now a build-time check (#303); the runtime keeps it only as a backstop for a jar put together
  another way (#304).
- **Verify:** On a release build, equals `version.txt`. With two plugins on different runtime versions in one TAKX,
  each reports its own (`fixtures/multi-version`, `each-copy-its-own-version`, #312).
- **Refs:** JM-getBridgeVersion, JM-getRuntimeVersion, JM-getTakxVersion

### BHV-HO-13 — getBridgeTakxVersion reports the TAKX the bridge was built against
- **Rule:** `getBridgeTakxVersion()` returns the TAKX version the bridge was compiled against, or `'unknown'`. The
  SDK tolerates its absence.
- **TAKX:** replaces `getBridgeAtakVersion` (#9).
- **Verify:** Returns `5.8.0` for a 5.8 build.
- **Refs:** JM-getBridgeTakxVersion

### BHV-HO-14 — SDK version check: once, skipping mock and unknown
- **Rule:** The SDK reads `getBridgeVersion()` until it latches on the first answer that isn't `'mock'`, and warns
  once when it differs from `SDK_VERSION` (neither being `'unknown'`), naming the TAKX build when known and telling
  the user to run `npx @takx-reactive/cli init`. Every bridge call path triggers the check, not only `core.ts`'s.
- **TAKX:** atak-reactive checked only from `bridge/core.ts` (its note); takx-reactive checks in `callBridge`.
- **Verify:** Bridge version `9.9.9`: exactly one warning naming `9.9.9` and the SDK version.
- **Refs:** JM-getBridgeVersion, JM-getBridgeTakxVersion

### BHV-HO-15 — The mock is used only outside any host
- **Rule:** Outside TAKX (no `TakxReactive/` or `JavaFX/` token in the user agent) the SDK answers from its mock.
  Inside TAKX it never does: before injection feature calls throw `BridgeNotReadyError`, hooks return their empty
  value. `isNative()` is `typeof window._takx !== 'undefined'`, never cached.
- **TAKX:** atak-reactive fell back to the mock whenever `_atak` was missing (#25).
- **Verify:** `__tests__/bridgeCall.test.ts`.
- **Refs:** JM-getBridgeVersion

## Panel

### BHV-HO-19 — Visibility: `dropDownVisible`
- **Rule:** The runtime sends `dropDownVisible` (bare boolean) on every change of "running and on screen": `false`
  when the panel leaves the screen or the host pauses it, `true` when it comes back. Not subscription-gated. The
  current value is `window._takxPanel.isVisible()`, recorded in the same JavaFX task that delivers each event.
  `useDropdownVisible()` seeds from it, re-reads after subscribing and on `takxready`, and is `true` without it.
- **TAKX:** done in #8/#29 (#8, #29); atak-reactive's hook started at `true`.
- **Verify:** Collapse the flap: `false`; show it: `true`; `isVisible()` agrees after each.
- **Refs:** EV-dropDownVisible

### BHV-HO-21 — closeDropdown: asynchronous, safe to repeat
- **Rule:** `closeDropdown()` posts one task to the EDT and returns. The task does nothing unless the bridge is bound
  to a panel that is `!isDestroyed() && isShowing()` when it runs; then it calls `IUISpaceManager.toggleComponent(panel)`
  and the panel sends `dropDownVisible false`. Twice in a row hides once; it never calls TAKX on a hidden or
  collapsed panel. Popped out, TAKX 5.8 leaves the externalized window as it is (#52 verified; neither hidden nor
  re-docked). Nothing is thrown into the page. The SDK's `closeDropdown()` is a warn-once no-op when the bridge lacks it.
- **TAKX:** #29 item 2; there is no `dropDownClose` event (only the host destroys a panel). #52 uses
  `toggleComponent` on a showing panel (it also closes an open auto-hide flap, which `hideComponent` skips); a popped-out
  panel stays, since TAKX 5.8 ignores both calls on it (#52).
- **Verify:** #52's lifecycle checks: twice → one pause; while collapsed → no churn; after `destroy()` → nothing.
- **Refs:** JM-closeDropdown

### BHV-HO-23 — Destroying the bridge removes what the page created
- **Rule:** See BHV-TX-10.
- **TAKX:** only `ReactivePanel.destroy()` disposes the bridge; there is no renderer death in JavaFX (defect BHV-HI-10
  doesn't apply). Archived shapes stay.
- **Verify:** As BHV-TX-10.
- **Refs:** JM-addMarker, JM-addShape, JM-createMapGroup

### BHV-HO-50 — Custom events from the host
- **Rule:** A plugin's Java code sends its own events with `ReactivePanel.emit(name, json)` (or `TakxBridge.emit`).
  The name must be non-empty and must not start with `__takx`; `json` must be valid JSON text. They are delivered
  ungated, through BHV-HO-04, and pages receive them with `on(name, fn)`. The handle is stable for the panel's life.
- **TAKX:** #9 (JSON validated, name as a literal), #30 (`__takx` reserved);
  atak-reactive's emitter was replaced on renderer death (its open question).
- **Verify:** `emit("custom", "{\"a\":1}")` reaches `on('custom')`; `emit("__takxHostEvent", …)` throws.
- **Refs:** EV-__takxHostEvent

## Preferences

### BHV-HO-37 — Preference value encoding
- **Rule:** A preference crosses as a string whatever TAKX stored: string as is; boolean `'true'`/`'false'`; integer
  and long in decimal; float and double as Java's `Float.toString`/`Double.toString` (`1.5`, `1.0`, `1.0E10`);
  a string set as a JSON array string (encoder-built); absent → `null`. Reads use the stored type, never a String
  getter on a non-string value.
- **TAKX:** as atak-reactive. TAKX stores every preference as text (`put(key, true)` → `"true"`, `put(key, 42)` →
  `"42"`, `put(key, 1.5f)` → `"1.5"`), which is already this encoding; its only string-set form is a child node of
  values (`PreferencesNode.putAsValues`), read as the JSON array (#50). The test
  page's typed checks write `test.reactive.typed.{bool,int,long,float,set}` through TAKX's API
  (#32 item 5).
- **Verify:** `spec/fixtures/methods/getPreference.json` typed cases.
- **Refs:** JM-getPreference, EV-preferenceChanged

### BHV-HO-38 — get/set/remove
- **Rule:** `getPreference(key)` returns the encoded value or `'null'` (absent, error, timeout). `setPreference(key,
  value)` stores `value` as a string and returns `'true'` when accepted (queued). `removePreference(key)` returns
  `'true'`, also for a missing key. `'false'` only when the store is unavailable. A read after a write sees it
  (BHV-TX-04).
- **TAKX:** writes are queued (`'true'` = accepted). Same drift as atak-reactive: a stored string `"null"` reads as
  `null` through `getPreference` but arrives as `"null"` in `preferenceChanged`. `setPreference` also returns
  `'false'` for text TAKX can't store or save: a key over 80 characters, a value over 8192, or a character outside
  XML 1.0 (TAKX saves preferences as XML; such a character would break the save, or the next load). `removePreference`
  of such a key is `'true'` (it can't be there). The store persists: it is saved with TAKX's user preferences (#50).
- **Verify:** `setPreference('k','v')` then `getPreference('k')` in one task returns `'v'`.
- **Refs:** JM-getPreference, JM-setPreference, JM-removePreference

### BHV-HO-39 — preferenceChanged
- **Rule:** For every change to a key in the plugin's preference store, by anyone, Java emits `preferenceChanged`
  `{key, value}` with `value` encoded per BHV-HO-37, `null` on removal. A change notification without a key is
  ignored. One listener per bridge, removed on `destroy()`. Not subscription-gated; dropped while paused. Writing the
  same value again need not produce an event, and pages must not rely on either.
- **TAKX:** atak-reactive reported every key of ATAK's shared store; TAKX reports the plugin's own store (#50). A
  string set is sent whole, as `getPreference` reads it; a set written into a new node is noticed within about
  0.5 s (TAKX's preferences don't announce new nodes).
- **Verify:** Change the plugin's key from Java: the page gets the key and value.
- **Refs:** EV-preferenceChanged

### BHV-HO-40 — usePreference
- **Rule:** `usePreference(key)` returns `[value, set]`, seeded from `getPreference`, re-read when `key` changes, on
  `takxready` and on `dropDownVisible true`, and updated by `preferenceChanged` for the same key. `set(v)` is
  optimistic only when `isSupported('setPreference')`; it never throws.
- **TAKX:** #26 items 2 and 4.
- **Verify:** `__tests__/preferences.test.ts`.
- **Refs:** JM-getPreference, JM-setPreference, EV-preferenceChanged

## Map input, self location, centre, panTo

### BHV-HO-42 — mapClick / mapLongPress
- **Rule:** While subscribed, a click on the globe surface (not on an item) is converted to WGS84 and sent as
  `mapClick` `{lat, lng}`; the desktop counterpart of a long press is sent as `mapLongPress`. A click with no
  geographic point is dropped. A click on an item is `itemSelected`.
- **TAKX:** decided by #46 (§6): the primary globe's select listener
  (`IGlobeDelegate.addSelectListener`), attached while the page subscribes. TAKX's `WWSelectListener` passes on every
  WorldWind select event, bare-globe clicks included, so it is a passive source: a left click with no map object →
  `mapClick`, a right click with none → `mapLongPress` (the desktop's context gesture), at
  `IGlobeDelegate.getGlobeLocationFromPoint(mouseEvent.getPoint())`. "No map object" means no marker-like object
  under the cursor, so a click on a drawn shape is a map click. Not `IGlobeClickService.activate` (a pick mode with a
  banner). Not checked by the headless Test page (it would need real mouse input); JUnit covers the relay.
- **Verify:** Click empty globe with a subscriber: `lat`/`lng` near the click.
- **Refs:** EV-mapClick, EV-mapLongPress

### BHV-HO-43 — Self location payload
- **Rule:** `getSelfLocation()` and `selfLocationChanged` share one payload `{lat, lng, alt?, bearing, speed}`:
  `alt` metres HAE, **omitted when unknown**; `bearing` degrees true (0 when unknown); `speed` m/s (0 when unknown).
  `'null'` when TAKX has no self position. `useSelfLocation()` starts `null`, reads on mount, on `takxready` and on
  `dropDownVisible true`, then follows events.
- **TAKX:** atak-reactive returned `'null'` for the whole fix when the altitude was NaN (its open question).
- **Verify:** `spec/fixtures/methods/getSelfLocation.json`.
- **Refs:** JM-getSelfLocation, EV-selfLocationChanged

### BHV-HO-44 — getMapCenter
- **Rule:** `getMapCenter()` returns `{lat, lng}` of the globe's centre, `'null'` on any error or timeout.
- **TAKX:** as atak-reactive.
- **Verify:** After `panTo(a,b)` has applied, the centre is about (a,b).
- **Refs:** JM-getMapCenter

### BHV-HO-45 — panTo
- **Rule:** `panTo(lat, lng, zoom)` moves the camera to (lat, lng) on the EDT; `zoom > 0` also sets the zoom,
  `zoom <= 0` keeps it. Non-finite or out-of-range coordinates are refused and logged.
- **TAKX:** `zoom` is a web map zoom level (TAKX shows Web Mercator's metres per pixel for that level at the target
  latitude, from its view's field of view and height), answering
  atak-reactive's open question; a non-finite `zoom` is refused too; the camera flies there and its heading and tilt
  reset (#45).
- **Verify:** `panTo(10,20)` keeps the zoom; `panTo(10,20,z)` changes it.
- **Refs:** JM-panTo

## Hooks and SDK caching

### BHV-HO-46 — Generic event hooks
- **Rule:** `useMapEvent(event)` returns the last payload since mount, or `null`. `useAtakEvent(event, cb)` registers
  a listener for its whole life and **calls the latest render's `cb`** (through a ref); it re-registers only when
  `event` changes. Both go through `on`/`off`.
- **TAKX:** atak-reactive defect BHV-HO-46: `useCallback(callback, [])` kept the first render's callback. The ported
  SDK still does (`sdk/src/hooks/useEvents.ts`); **#46 must fix it** (with a parity-allowlist `behaviour` entry), as
  #27 did for `useCotEvent`.
- **Verify:** Render with callback A, re-render with B, emit: B is called.
- **Refs:** EV-mapClick, EV-itemSelected

### BHV-HO-47 — managedUids is a page-local cache
- **Rule:** The SDK keeps the uids `addMarker` returned on this page. `removeMarker` calls the bridge first and
  forgets the uid once the bridge answered (`'true'` or `'false'`); if the call throws, the uid stays. A reload
  empties the set; the host's set (`getPluginMarkers`) survives.
- **TAKX:** #26 item 3 (atak-reactive forgot the uid before calling).
- **Verify:** `__tests__/core.test.ts`.
- **Refs:** JM-addMarker, JM-removeMarker

## Not in 0.2.0

| Clause | Title | Status |
|---|---|---|
| BHV-HO-16 | Construction: build the web view later | Replaced by the runtime's `ReactivePanel` (#6, #8) |
| BHV-HO-17 | Every open reloads the app | Replaced: a TAKX page loads once and survives hide/show (#8) |
| BHV-HO-18 | Close: emit dropDownClose first | Android-only: `dropDownClose` is dropped (#25) |
| BHV-HO-20 | Panel size | Deferred: drop-down sizing (#25) |
| BHV-HO-22 | Dispose: final teardown | Replaced by `ReactivePanel.destroy()` (#8); bridge part in BHV-TX-10 |
| BHV-HO-24 | App served offline from the plugin package | Replaced by the loopback asset server (#6, #7) |
| BHV-HO-25 | History is cleared when the app URL commits | Android-only (WebView history for the back button) |
| BHV-HO-26 | Web view settings | Replaced by runtime hardening (#7) |
| BHV-HO-27 | Dev mode | Phase 4 (CLI `dev`) |
| BHV-HO-28 | Renderer death | Not applicable: JavaFX WebKit runs in-process |
| BHV-HO-29 | Page console forwarded to the host log | Replaced by the runtime's console routing (#10) |
| BHV-HO-30 | Extra bridges: naming and timing | Replaced by explicit bridge names (#10) |
| BHV-HO-31 | Embedded container lifecycle | Replaced: one `ReactivePanel` lifecycle (#8) |
| BHV-HO-32 | The embedded container emits no panel events | Not applicable (no separate embedded container) |
| BHV-HO-33 | Back press decision order | Android-only (no back button) |
| BHV-HO-34 | Back-handler flag | Android-only |
| BHV-HO-35 | useBackHandler | Android-only |
| BHV-HO-36 | Nav button visibility | Android-only |
| BHV-HO-41 | radialMenuChanged | Deferred: radial menu (#25) |
| BHV-HO-48 | What a plugin author must do: full panel | Replaced by `ReactivePanel.builder` (README) |
| BHV-HO-49 | What a plugin author must do: embedded view | Not applicable (no separate embedded container) |
