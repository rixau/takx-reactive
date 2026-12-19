# TAKX-wide behaviour (BHV-TX)

New clauses with no atak-reactive counterpart, or that replace several atak-reactive clauses with one TAKX rule.
Every domain relies on them. Terms:
- **JavaFX thread**: where WebKit calls bridge methods and where page JS runs.
- **EDT**: Swing's event dispatch thread, where TAKX's APIs are called.
- **read** / **write**: the two kinds of bridge method in BHV-TX-04.
- **pageLoading**: `PanelBridge.pageLoading`, which the runtime calls before every injection of `window._takx`
  (each page load, and a re-injection into the same document).

### BHV-TX-01 — Return-value encoding
- **Rule:** Every `string` method returns one of these, and nothing else:
  - **JSON text** for structured results (`getSelfLocation`, `getMapItem`, ...).
  - **`'null'`** (the four characters) when a single-value read has no value: no fix, no item, no key. Never a Java
    `null`, which reaches JS as `null`/`undefined` and isn't what the SDK tests for.
  - **`'[]'`** for an empty list. List methods never return `'null'`.
  - **`'true'` / `'false'`** for boolean results, exactly, lower case.
  - **the uid** for a successful create, **`'null'`** for a refused one.
  - **an error string** where the contract names one (`sendCot`, `sendCotToContacts`: `'true'` or a reason; host
    events: `'true'` or `'refused:<reason>'`). An error string never equals `'true'`, `'false'` or `'null'`.
  - **a plain string** for scalar reads (`getPreference`, `getItemMeta`, versions, `getCoordinateFormat`).

  `void` methods return nothing. Which failure value a method uses on bad input is in its contract entry:
  creates `'null'`, boolean writes `'false'`, lists `'[]'`, `void` writes a logged no-op.
- **Why:** The SDK compares `raw === 'null'` and `raw === 'true'`. Anything else is parsed as JSON or reads as false.
- **Verify:** Each method's `spec/fixtures/methods/*.json` failure cases.
- **Refs:** all JM-*; BHV-HO-02, BHV-HI-13, BHV-GE-01, BHV-CO-08, BHV-CO-10.
- **Decision:** #43 (error and null encoding).

### BHV-TX-02 — Payload field encoding
- **Rule:** Payloads follow the SDK's TypeScript types exactly:
  - A field typed `T | null` is always present, `null` when there is no value. It is never omitted.
  - A field typed optional (`field?: T`) is omitted when there is no value. It is never `null`.
  - A required field typed `string`, `number` or `boolean` is always present. With no value it takes the documented
    default (`''`, `0`, `false`), never `null`.
  - Non-finite numbers (NaN, ±Infinity) never reach the wire: `T | null` fields become `null`, optional fields are
    omitted, required numbers take their default (`speed`, `bearing`: 0).
  - Every payload is built by a JSON encoder, never by string concatenation (BHV-TX-03).

  atak-reactive's org.json dropped keys whose value was a Java null (`type`, `group`, `itemSelected.title`) and
  threw on NaN (dropping the whole item or event). Neither may happen here.
- **Why:** SDK code reads these fields without guards. The golden fixtures (`spec/fixtures/`) are type-checked
  against the SDK types, so a fixture that breaks this rule fails `npm test`.
- **Verify:** Serializer JUnit against `spec/fixtures/types/*.json`, including the null and unknown-altitude cases.
- **Refs:** TY-MapItemData, TY-SelfLocation, TY-GeoPoint, TY-ItemSelectedEvent, TY-CotEventData; BHV-MI-11, BHV-MI-12, BHV-MI-30, BHV-HO-43.

### BHV-TX-03 — JSON text is safe to splice into script
- **Rule:** The bridge's JSON encoder escapes strings with exactly these rules, the same as the runtime's
  `Js.string`: `"` → `\"`, `\` → `\\`, newline → `\n`, carriage return → `\r`, tab → `\t`, every other character
  below U+0020 → `\u00xx` (lower-case hex), U+2028 → `\u2028`, U+2029 → `\u2029`, `<` → `\u003c`, `>` → `\u003e`.
  Every other character, non-ASCII included, is written as itself. This applies to every payload, every event and
  every JSON return value. A value read back with `JSON.parse` equals the original exactly.

  The runtime already passes each event's JSON to the page as a JS string literal through `JSON.parse`
  (#9), which escapes the same characters. The encoder rule means JSON text from the bridge is
  safe even where it is spliced or logged raw.
- **Why:** atak-reactive escaped U+2028/U+2029 only in `preferenceChanged`; every other event carried user strings
  unescaped into the injected script (defect BHV-HI-14 / BHV-HO-05). `</script>` is harmless in `executeScript`, but
  costs nothing to neutralise.
- **Verify:** `spec/fixtures/encoding.json`: each value encodes to exactly the listed text and parses back to itself.
  The hostile cases in `methods/getPreference.json` and `events/preferenceChanged.json` arrive intact and run nothing.
- **Refs:** EV-preferenceChanged, EV-mapItemsChanged, EV-cotReceived, EV-itemSelected, EV-__takxHostEvent; BHV-HO-05, BHV-HI-14.

### BHV-TX-04 — Reads hop to the EDT; writes are validated, then queued
- **Rule:**
  - **Reads** run their TAKX calls on the EDT with `EdtCall.read`: the JavaFX thread waits, with a timeout, for the
    EDT. On a timeout the read returns its failure value (`'null'`, `'[]'`, `'dd'`, `'unknown'`).
  - **Writes** parse and validate their input on the JavaFX thread, decide the return value, then queue the change to
    the EDT and return. A uid or `'true'` means accepted, not applied.
  - **A write whose result reports a lookup** (`'false'` = no such item, e.g. `updateMarker`, `setItemMeta`,
    `setGroupVisible`) resolves the target with a read hop first, then queues the change. If the target is gone by
    the time the change runs, the change is a logged no-op. Ownership checks (`removeMarker`, `updateShape`,
    `removeShape`, `removeMapGroup`, BHV-TX-11) are lookups too. The bridge also keeps, on the JavaFX thread, the
    uids its plugin has created and not yet seen applied, so an add followed by an update or remove in the same JS
    task works before the item exists (BHV-MI-03). A uid leaves that set when its create is applied or refused
    (BHV-TX-11: a refused create posts the removal back with `Platform.runLater`).
  - **Read-your-writes:** a read made after a write queues behind it on the EDT, so it sees the write (FIFO). This
    is what fixes atak-reactive's `setItemMeta` → `getItemMeta` stale read (BHV-HI-26).
  - **The EDT never waits on the JavaFX thread** (BHV-TX-04). Nothing called on the EDT blocks on
    `Platform.runLater` or a JavaFX future.
- **Why:** The page must never block on a slow EDT for a write, and a deadlock is only possible if the EDT waits on
  the JavaFX thread.
- **Verify:** JUnit with the existing EDT→FX wait detector; `setItemMeta` then `getItemMeta` in one task returns the
  new value; `addMarker` then `updateMarker` in one task returns `'true'`.
- **Refs:** every write and read JM-*; BHV-HO-03, BHV-MI-03, BHV-MI-15, BHV-GE-02, BHV-HI-26.

### BHV-TX-05 — Nothing throws into the page
- **Rule:** No bridge method lets a Java exception reach JS (in JavaFX it becomes a JS exception in the page's
  call). Every method catches everything, logs it, and returns its failure value. Exceptions in queued EDT work are
  logged and change nothing already returned. Arguments of the wrong JS type (a missing argument arrives as `null`
  or `undefined`) count as invalid input.
- **Why:** The SDK's plain functions turn a bridge exception into a thrown error at the call site, and hooks would
  have to catch it. A host failure is reported through the return value instead.
- **Verify:** Call each method from raw JS with missing and wrong-typed arguments: no exception.
- **Refs:** all JM-*.

### BHV-TX-06 — pageLoading resets the page's host state
- **Rule:** `pageLoading` (before every injection) clears, for that panel's bridge:
  - the event subscription set (#9, done);
  - the page's host event topics (#30);
  - the map item stream count and the CoT stream count, detaching their TAKX listeners when they reach 0, and
    **dropping any pending batch** of `mapItemsChanged`, `cotReceived` and `selfLocationChanged`.

  It does **not** remove or disown items the plugin created: ownership is on the items (BHV-TX-11), so
  `getPluginMarkers`/`getPluginShapes` still list them and `destroy()` still removes the non-archived ones.

  The SDK starts streams again on every `takxready` without a matching stop (#26,
  #27), so the counts stay at 1 per page.
- **Why:** atak-reactive never reset these: a reload leaked the old page's starts and subscriptions, so streams never
  stopped (defects BHV-CO-30, BHV-MI-18's open question, BHV-HO-06's open question).
- **Verify:** Start both streams, reload the page twice, then stop each once from the new page: no more events.
- **Refs:** JM-subscribe, JM-startMapItemStream, JM-startCotStream, JM-subscribeHostEvent.

### BHV-TX-07 — A paused panel queues events, bounded; they are delivered on resume
- **Rule:** While the panel is paused (off screen or paused by the host, #8), every gated Java → JS event
  (`ReactivePanel.emit`, the bridge's `emit`, host events) that reaches the JavaFX thread is queued for that page
  (#186). It has two budgets, each a count and a byte cap (#226): the plugin's own events (`pausedQueueCapacity`,
  default 256, `0` = drop as in 0.1; `pausedQueueMaxBytes`, default 8 MiB, 1 KiB–64 MiB) and host events
  (`pausedHostEventBudget`, default 128 events and 2 MiB). An event's size is the UTF-8 size of its delivery script
  (name, JSON, about 300 bytes). A new event that doesn't fit its budget drops that budget's oldest entries until it
  fits, never the other budget's, so host traffic can't evict the plugin's events nor the reverse; an event larger than
  its byte cap on its own is dropped. Each drop is counted in `eventsDroppedWhilePaused()`, which counts nothing else. An event name given to
  `latestOnlyWhilePaused` keeps only its last value, at the position of its last emit, counts toward no budget
  (count or bytes) and is never evicted. When the panel resumes, the page gets `dropDownVisible true`, then the queue in order, each event once,
  before anything sent after the resume; `deliverIf` / a host event's subscription check is asked then. The queue
  belongs to the page that held the bridge: a new injection (any page load) or `destroy()` discards it, so nothing
  reaches the next page. TAKX's double attach on show (resume, pause, resume) delivers it on the first resume, once.
  The visibility event and theme updates are never queued. **Exception:** the bridge library's coalescing streams
  (CoT, map items, self location, preferences) still skip delivery while paused and re-sync on resume
  (`mapItemStore` re-seeds from `getMapItemsSnapshot`, `usePreference` and `useSelfLocation` re-read; #26 item 4):
  a re-seed is current, a replayed batch would not be.
- **Why:** atak-reactive queued events without limit while a panel was closed and replayed them in a burst, or lost
  them into a reloading page (BHV-HO-09, BHV-HI-31, issue rixau/atak-reactive#88). TAKX 0.1 dropped them, and a page
  that didn't re-read on `dropDownVisible true` showed stale state (#146). The bound and the page keying answer both.
- **Verify:** `ReactivePanelLifecycleFxTest` (order after visibility, overflow, byte cap, a host-event flood that
  leaves the plugin's events intact, latest-only, double attach, page reload, destroy); `BridgeInjectorTest` (the two
  budgets); in TAKX, the Arsenal-shaped fixture's `hidden-event-delivered-on-show` and the example's
  `lifecycle-collapse-and-show`. Collapse the panel, change a marker, show the panel: the change is visible after the
  re-seed, and no queued batch arrives.
- **Refs:** EV-dropDownVisible, EV-mapItemsChanged, EV-cotReceived, EV-preferenceChanged, EV-selfLocationChanged.

### BHV-TX-08 — Events from before the panel exists are dropped
- **Rule:** TAKX listener and CDI events that fire before a panel and its bridge exist (e.g. `MapObjectAdded` at
  project load, before the plugin's `start()`) are dropped, not buffered. A page learns that state from its first
  read (`getMapItemsSnapshot`, `getSelfLocation`), which it makes after `takxready`.
- **Why:** There is no page to deliver to, and every stream is seeded by a read, so a buffer would only replay what
  the read already returns.
- **Verify:** #44's JUnit with a fake event source firing before the bridge is attached.
- **Refs:** EV-mapItemsChanged, EV-selfLocationChanged, EV-cotReceived.

### BHV-TX-09 — Every batched stream has a debounce and a deadline
- **Rule:** A stream that coalesces events (`mapItemsChanged`, `cotReceived`, `selfLocationChanged`) flushes when
  either of two timers fires: a debounce that each new event re-arms, and a deadline armed once when the batch opens
  and never re-armed until it flushes. A flush cancels both. Appending, arming and swapping the batch out happen under
  one lock; serializing and emitting happen outside it. No event is emitted after the stream's count reaches 0.
  atak-reactive's map item values (100 ms debounce, 300 ms deadline) are the reference; #44 sets the timings for
  each stream and records them in its issue.
- **Why:** A debounce alone never fires under a steady feed (defect BHV-HI-15, measured on ATAK: 200 markers at 1 Hz
  gave no flush in 20 s). An unlocked swap loses events (defect BHV-HI-02).
- **Verify:** #44's batcher JUnit with a fake clock: one change every 20 ms for 2 s gives a flush at least every
  deadline; a change arriving during a flush lands in the next batch.
- **Refs:** EV-mapItemsChanged, EV-cotReceived, EV-selfLocationChanged; BHV-MI-22, BHV-HI-01, BHV-HI-02, BHV-HI-15, BHV-CO-03.

### BHV-TX-10 — destroy() removes what the panel created, except archived shapes
- **Rule:** When the host destroys a panel (`ReactivePanel.destroy()`, normally from the plugin's `stop()`), the
  bridge removes from TAKX the markers and map groups created through that panel and the shapes it created with
  `archive: false`, and stops every stream the panel's page started. Each removal checks, in its EDT task, that the
  item still carries the plugin's owner tag (BHV-TX-11), so a uid that was deleted and re-created by someone else
  is left alone. Shapes created with `archive: true` (the default) stay, as a hand-drawn shape would, and stay
  owned by the plugin: after a plugin or TAKX restart the
  plugin lists, updates and removes them like any of its shapes (BHV-TX-11). Items created through the plugin's other
  panels are untouched. A page reload, a pause or `closeDropdown` removes nothing. JavaFX's WebKit runs in the TAKX
  process, so there is no renderer-death path that disposes the bridge.
- **Why:** atak-reactive disposed the bridge on WebView renderer death too, so a crash wiped the plugin's items from
  the map (defect BHV-HI-10). Plugin markers must not outlive the plugin (BHV-MI-34).
- **Verify:** Add a marker, an archived and a non-archived shape, and a group; stop the plugin: the marker, the
  non-archived shape and the group are gone, the archived shape stays.
- **Refs:** JM-addMarker, JM-addShape, JM-createMapGroup; BHV-HO-23, BHV-MI-34, BHV-GE-38, BHV-HI-10.
- **Decision:** #43 (archived shapes kept). #46/#48 may revise it.

### BHV-TX-11 — Ownership belongs to the plugin, is stamped on the item, and survives restarts
- **Rule:** Items created through the bridge are owned by the **plugin**: the plugin id the panel was built with
  (`ReactivePanel.builder(owner, …)`), never a panel or a bridge object. Every panel of a plugin sees and acts on the
  same items.
  - **Markers and shapes:** when the bridge creates one, it stamps the string meta `takx-reactive.owner` = plugin id
    on the item (`gov.tak.api.maps.MapItem.setMetaString`). Ownership comes **only** from that tag, set by the
    bridge at creation; nothing a page sends can set or change it. Every ownership check (`removeMarker`,
    `updateShape`, `removeShape`) and every plugin list (`getPluginMarkers`, `getPluginShapes`) reads it, so a plugin
    reclaims its archived shapes after a plugin stop/start or a TAKX restart. #48 checks that TAKX persists item meta
    with an archived shape; if it doesn't, the plugin keeps the uids it owns in its own preference node (#50's
    store) instead, with the same behaviour.
  - **Reserved meta keys:** every key that starts with `takx-reactive.` (today only `takx-reactive.owner`). All three
    metadata setters (`setItemMeta`, `setItemMetaDouble`, `setItemMetaBool`) return `'false'` for a reserved key and
    write nothing, whatever the item. This is the one definition; every other clause and contract entry refers here.
    `getItemMeta` may read them.
  - **Map groups:** owned by plugin id too. TAKX groups carry no metadata, so the bridge records the keys of the
    groups it created in the plugin's reserved preference node `takx-reactive/<plugin id>/bridge/mapGroups`, which
    survives TAKX restarts. The groups themselves are not saved with TAKX's Explorer (TAKX saves it before plugins
    stop, so a saved group would come back ownerless after `destroy()` removed it); a record whose group is gone
    (a crash, or the user deleted it) is not ownership and is dropped on the next `createMapGroup`. `createMapGroup`, `removeMapGroup` and
    `destroy()` check the record and the group again in the EDT task that acts, and never take over a group that
    appeared meanwhile (#47).
  - **The bridge stamps only the object its own call created.** The tag is written onto the object that the
    bridge's own TAKX create call returned (or that the bridge built and then added), identified by that object
    reference, never by looking the uid up afterwards, and only when that call made a **new** object: an existing
    item returned by a get-or-create, or found under the uid, is never stamped. The stamp is written only onto an
    object with no owner tag (a stamp never overwrites a tag), in the EDT task that made the call, never in a
    listener callback or a later task. Nothing is ever stamped because of when or where a uid appears, so thread
    timing doesn't matter: TAKX or another plugin may create items on any thread (BHV-MI-26).
  - **Creates never adopt.** A create whose uid is taken creates and stamps nothing and logs it. How, per kind (from
    `javap` on TAKX 5.8's `platform` and main `load/` jars, PR #56 review round 2):
    - **Markers (#46):** `IMapObjectManager.getOrCreateMapObject(MapObjectSpec.builder(…).uid(uid)…
      .initializer(stamp).build())`. TAKX calls the `initializer` only in `constructMapObject`, on a freshly built
      object before its controller is registered, and never for an existing controller's object or one reloaded from
      its database (`IMapObjectPersist.findMapObject`). The stamp goes inside the initializer and the bridge records
      there that it ran; if it didn't run, the returned object is existing, so the create is refused (nothing
      stamped, the uid released, the object left as it was). No residual. `IPointDropperService.dropPoint` also takes
      an initializer but can't set a caller's uid, so it is usable only for generated uids.
    - **Shapes (#48):** `IShapeService.create*MapObject` is not create-only: it throws
      `ShapeAlreadyExistsException` only for a name the plugin's own `ShapeService` already holds, and otherwise
      returns whatever `getOrCreateMapObject` finds under its key (an existing or database-reloaded object included),
      with TAKX's own initializer, which the bridge can't extend. #48 either creates shapes through
      `getOrCreateMapObject` with its own stamping initializer (if it can reproduce the shape service's setup), which
      closes it as for markers, or uses `create*MapObject` with an identity check and records the residual in its
      issue. The identity check looks the object up **by manager key** (`MapObjectSpec.getKey()`,
      `family/type/unitId`; `getMapObject(String)` takes that key, not the uid) just before the call, and also asks
      the persistence layer (`IMapObjectPersist.findMapObject(key)`); the returned object counts as new only if
      neither found it. Residual: an object created under that key on another thread between the check and the call.
    - **No other path** reads "new" from a uid lookup or from timing.
  - **Acting on owned items re-checks.** A write's read hop only decides its return value (BHV-TX-04). `removeMarker`,
    `updateShape`, `removeShape` and `destroy()` (BHV-TX-10) act in their EDT task only if the item still carries this
    plugin's tag then, so an item deleted and re-created by someone else in between is untouched.
  - **A refused create releases its uid.** The bridge keeps, on the JavaFX thread, the uids it has accepted and not
    yet seen applied (BHV-TX-04). The EDT task that refuses a create posts the uid's removal from that set with
    `Platform.runLater` (never waited on), so later calls on the uid go through the normal read hop and answer
    from what is on the map (`removeMarker` → `'false'`). A returned uid is therefore "accepted": the page learns that
    the create was refused from a later read: no `mapItemsChanged.added` for it, `getPluginMarkers`/`getPluginShapes`
    don't list it, and `getMapItem(uid)` returns `'null'` or the other owner's item. Calls the page made on the uid
    before the refusal returned `'true'` and are no-ops (`removeMarker`, `updateShape`) or restyle the other owner's
    item (`updateMarker`, `setMarkerIcon`, `setItemMeta*`), as for any item.
  - **CoT the plugin sent:** `sendCot` with dispatch `internal` or `both` may only **create** a uid, or update an
    item this plugin already owns, and takes atom types only (`a-…`, not TAKX's filtered `a-u-X` and
    `a-f-G-E-S-rad…`; anything else → `'invalid CoT event: …'`). The read hop answers `'uid not owned: <uid>'` when an
    item with that uid exists and doesn't carry this plugin's owner tag, and nothing is dispatched, not even
    externally (BHV-CO-08). Then **one EDT task** checks again (if it now fails, it sends nothing, external part
    included, and logs it), applies the event, and sends externally (`both`). How (#49, `javap`/`cfr` on TAKX 5.8,
    #49):
    - **A new uid:** the bridge creates the track with
      `IMapObjectManager.getOrCreateMapObject(MapObjectSpec.builder("gov.tak.cot", "Marker", uid).uid(uid)
      .initializer(stamp).build())`: TAKX's own CoT marker family and type, with the **uid as the unit id**, so the
      manager key is `gov.tak.cot/Marker/<uid>` and a second create of the uid returns the first object instead of a
      duplicate. The owner tag, TAKX's initial CoT marker properties and the event's fields are set in the
      initializer; if it didn't run (TAKX returned an existing object), nothing is sent.
    - **A re-send of a uid the plugin owns:** the task sets the event's fields as TAKX's `MarkerImporter`,
      `ContactDetailHandler` and the kernel's `GroupDetailHandler` do: position, CoT type, how, callsign and title,
      `__group` (team normalised by `GroupDetailHandler.ensureValidGroup`, so `cyan` → `Cyan` and an unknown colour →
      `Pink`; role, `exrole`, `abbr`, `typeicon`), stale duration, and the event as the item's latest CoT event (what
      TAKX's Last Report shows) on the point
      marker carrying this plugin's tag, so the track moves in place, with no duplicate. A stamped track is the
      plugin's like any marker: the plugin can re-send its uid to move it or expire it (short `stale`), and
      `removeMarker` removes it.
    - **TAKX's own local CoT entry (`ICotEventReceiver.cotEventReceived`) is never used.** It only queues the event;
      TAKX's importer applies it later, on its CoT thread, to whatever `Marker` holds the uid then, with no owner
      check. A send accepted while the uid was free could then move an item another plugin's (or the page's own)
      `addMarker` created in between (#67 review round 1, reproduced in TAKX with a backlog of received CoT). Nothing
      the bridge accepts is applied after its task, so a `removeMarker` right after a send leaves nothing behind.
    - Nothing is kept pending and nothing waits for the uid to appear: there is no uid-based or time-bound
      fallback. Residual, as for markers (#46): an item created under the uid on another thread between the task's
      check and its create call (TAKX's CoT thread importing network CoT with that uid); both objects then exist,
      only the bridge's is tagged, and the plugin's next send is refused because the other one lacks the tag.
    - The bridge's internal CoT doesn't pass through `ICommonCommoManager`'s CoT listeners, the source of
      `cotReceived`, so a plugin doesn't see its own internal CoT on the stream (BHV-CO-08).
  - So no send or create can make an item the plugin didn't create removable: another plugin's (takx-reactive or
    raw TAKX API), a TAKX user item or network CoT, whoever creates the uid first and on whatever thread, except
    for the shape identity-check residual above if #48 has to record one.
  - **Everything else** (another plugin's items, TAKX user items, network CoT) can be read and, where the contract
    says so, restyled (`updateMarker`, `setMarkerIcon`, `setItemMeta*`), but not removed. `setGroupVisible` matches
    any group, but changes only this plugin's items in it (TAKX groups have no visibility of their own, #47). 0.2.0
    has no generic delete; atak-reactive's `removeMarker` was one (BHV-MI-10).
- **Why:** atak-reactive tracked ownership per bridge instance, so anything that rebuilt the bridge orphaned the
  plugin's archived geometry, which its global-fallback delete then papered over. Ownership on the item survives
  every rebuild without a global delete.
- **Verify:** Panel A adds a marker, panel B of the same plugin removes it: `'true'`. Plugin B's page sends internal
  CoT with plugin A's marker uid: `'uid not owned: <uid>'`, and B's `removeMarker(uid)` then returns `'false'`.
  Plugin A sends internal CoT for a new atom uid: the track carries A's tag, A's `removeMarker` → `'true'`, and A's
  re-send at another position moves it with no second object (Test page `cot-resend-moves`, against TAKX's own map).
  With a backlog on TAKX's CoT thread, a page's internal send and then its own `addMarker` for the uid: `addMarker` →
  `null`, one object at the sent position, never moved afterwards; `removeMarker` right after a re-send leaves no
  object (Test page `cot-no-late-write`; JUnit `rally2AnotherPluginCreatesTheUidAfterTheSendWasAccepted`).
  Plugin B sends internal CoT for a new uid, and before TAKX creates an item from it plugin A's `addMarker` creates
  that uid: A's `getPluginMarkers` lists it, A's `removeMarker` → `'true'`, B's `removeMarker` → `'false'`, B's next
  internal send for it → `'uid not owned: <uid>'` (`addMarker.json`, `removeMarker.json`, `sendCot.json`). Two
  creates of one uid queued back to back: the second creates nothing, the item keeps the first owner's tag, and the
  second plugin's `removeMarker(uid)` → `'false'` once the refusal has run (`removeMarker.json`, rally-3). An item
  created under the uid from a background thread while the bridge's create or dispatch task runs is not stamped.
  `setItemMetaBool(<A's shape>, 'takx-reactive.owner', true)` → `'false'`, the tag unchanged. Add an archived shape, restart
  TAKX: `getPluginShapes()` lists it and `updateShape`/`removeShape` act on it. Another plugin's `removeShape` on it: `'false'`.
- **Refs:** JM-addMarker, JM-removeMarker, JM-addShape, JM-updateShape, JM-removeShape, JM-getPluginMarkers, JM-getPluginShapes, JM-createMapGroup, JM-removeMapGroup, JM-sendCot; BHV-MI-10, BHV-MI-34, BHV-GE-11, BHV-GE-13, BHV-GE-14, BHV-GE-36.
- **Decision:** #43 §4.

### BHV-TX-12 — Async custom bridge methods return a promise (#189)
- **Rule:** A bridge method marked `@BridgeMethod(async = true)` (any bridge; the core bridge has none) is a page
  function that returns a `Promise` at once. Its arguments are converted on the JavaFX thread exactly as for a
  synchronous call; a wrong argument count, a JS object argument, more than 64 calls pending on the page, or a full
  executor (256 waiting) reject at once, without calling Java. The method runs on the plugin's bridge executor: at most 4
  daemon threads named `takx-reactive-<plugin id>-bridge-N`, shared by the plugin's panels, shut down (interrupting what
  runs, never waiting) when its last panel is destroyed; never on the JavaFX thread or the EDT. The promise resolves
  with the result converted as for a synchronous call (`void`: `undefined`), or rejects with a JS `Error` whose message
  is the synchronous call's error text (the exception's `toString()`). A call that runs longer than its timeout
  (`timeoutMillis`, default 30 000 ms, at most 600 000) rejects with `"<bridge>.<method> timed out after N ms"`, is
  logged with the plugin and the method, and is interrupted; its late result is dropped. Each call settles once. A
  result reaches only the page that made the call: after a reload or navigation, or `destroy()`, it is dropped and the
  calls still pending are interrupted. While the panel is paused the result is queued with its events, in order, outside
  their budgets (BHV-TX-07), and delivered on resume. No Java object reaches the page: the result comes back as a
  self-contained script that dispatches the runtime's `takx:__takxAsyncResult` event with only JS literals, which the
  page object's own listener turns into the call's settle; the runtime holds no page object across time. An async
  method may not take or return a `JSObject`. Marks that disagree on `async` or `timeoutMillis` between a method and
  what it overrides or implements, and a `timeoutMillis` on a synchronous method, are refused when the bridge is
  registered.
- **TAKX:** new; atak-reactive's bridge calls are all synchronous. #147: a synchronous custom bridge method that did
  network I/O stalled every panel (one JavaFX thread per TAKX), and one that took the AWT lock froze TAKX.
- **Verify:** `AsyncBridgeFxTest` (promise at once, values, errors, timeout, reload, pause, destroy, the pending cap;
  a blocked call in one plugin while another plugin's synchronous call and the JavaFX thread answer);
  `AsyncBridgeSurfaceTest`; the Arsenal-shaped fixture's `long-call-async` and `async-call-keeps-panels-responsive`.
- **Refs:** none: custom bridges are the plugin's own API, not the contract's

### BHV-TX-13 — Only `@BridgeMethod` methods reach the page; the core bridge is optional (#187, #188)
- **Rule:** For every bridge of a panel (the core bridge and each custom bridge registered with `addBridge`), the page
  gets a frozen JS object, made again for each page, with one function per method marked
  `dev.atakreactive.takx.runtime.BridgeMethod` (a mark on an interface or superclass method covers what implements or
  overrides it), never the Java object: unmarked public methods, public fields and everything from `Object`
  (`getClass()` included) are `undefined` from the page, and no result is a live Java object. A marked method must be
  public and not static; two marked methods with one name (overloads) and a result type other than `String`, the
  primitives and their boxes, `Number`, `Object`, `JSObject`, `void` or `char` are refused when the bridge is
  registered; an `Object` result that is another Java object throws in the page. A Java exception reaches the page
  as a JS `Error` whose message is the exception's `toString()`. A bridge with no marked method is logged when the panel
  is built, and every panel logs each bridge's page-callable methods at its first page load. The core bridge
  (`.bridge(new TakxBridge(...))`, `window._takx`) is optional: a panel without one gets `window._takxPanel`, its
  custom bridges, `takxready` and every event on the channel (BHV-HO-04), and has no `window._takx` at all (not an empty
  object); a panel with no bridge at all is allowed. In such a panel the SDK's host functions throw
  `NoCoreBridgeError`, its hooks return their empty values and `isNative()` is `false`. The runtime's version check
  (the bridge's major.minor against the runtime's, #9; since 0.3 a backstop, because the Gradle plugin bundles both at
  one version, #303, #304) then reads the version of the `takx-bridge` jar the plugin carries and shows the version error page on
  another major.minor; a plugin without that jar isn't checked, and the runtime logs a warning saying so.
- **TAKX:** new. atak-reactive's Android `@JavascriptInterface` already limited the page to marked methods; JavaFX's
  `setMember` exposed every public method of the object, so 0.1 relied on package-private discipline (#151). A
  required core bridge gave a page that only needs the plugin's own bridges the whole map, marker and CoT write API.
- **Verify:** `BridgeSurfaceTest` (marked, inherited and interface marks; refusals with the reason; the no-marks
  warning), `BridgeSecurityFxTest` (the page reaches only marked methods and no Java object), `CorelessPanelFxTest`
  (no `window._takx`, everything else kept; a panel with no bridge; the bridge jar's version against the runtime's),
  `noCoreBridge.test.tsx` (SDK); the Arsenal-shaped fixture's `unmarked-method-unreachable` and `core-bridge-absent`.
- **Refs:** JM-getBridgeVersion
