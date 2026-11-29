# CoT send and receive on TAKX 5.8: owned internal tracks keyed by uid, re-sends through TAKX's importer, no loopback

**Decision:**

### 1. Dispatch targets
- **`external`** = `ICotEventSender.broadcastEvent(event)` (TAKX's `CotEventSender` → `ICommonCommoManager.broadcastCoT`).
- **`internal`** = `ICotEventReceiver.cotEventReceived(event)`. This is TAKX's own entry for received CoT
  (`CotEventReceiver`). It queues the event to its "CoT Event Dispatcher" thread, where `CotImporterManager` runs the
  importers. For a marker type, `MarkerImporter` finds the item by uid (`IMapObjectPersist.findMapObjectByUid`) and
  updates it in place, or creates one. That is "processed locally as if received".
- **`both`** = external, then internal, in one EDT task.
- **`sendCotToContacts`** = `ICotEventSender.sendEvent(event, uids)`. TAKX skips and logs uids it has no contact for,
  and sends nothing if it knows none of them. The call still answers `'true'` (accepted). It stays in 0.1.0.
- The event is built as CoT XML (`CotJson.xml`, pure Java and JUnit-tested), with TAKX's clock, then parsed by
  `CotEvent.parse` in the read hop. An event TAKX refuses → `'invalid CoT event: TAKX refused it'`.

### 2. Ownership and re-sends (BHV-TX-11, the #54 round 3 finding)
- **An atom type (`a-…`) with a new uid:** the dispatch task creates the track itself with
  `getOrCreateMapObject(MapObjectSpec.builder("gov.tak.cot", "Marker", uid).uid(uid).cotType(type).cotEvent(event)
  .mapObjectOptions(TRANSIENT_MARKER_OPTIONS).initializer(stamp))`.
  - `gov.tak.cot`/`Marker` is the family and type TAKX's `MarkerImporter` uses (`IMarkerMapObject.MARKER_FAMILY`/
    `MARKER_TYPE`), so the object is a `MarkerMapObject`, as one TAKX would build.
  - **The map-object key is the uid.** The unit id is the uid, so the key is `gov.tak.cot/Marker/<uid>`.
    `getOrCreateMapObject` returns the existing object for a key it already has, so a second create of the uid can't
    make a duplicate.
  - The owner tag is stamped in the initializer, as for markers (`Ownership.StampingInitializer`). The initializer
    also applies TAKX's initial CoT marker properties (`MarkerImporter.setInitialProperties`). If the initializer
    didn't run, TAKX returned an existing object (for example one reloaded from its database under that key), and
    nothing is sent, the network part included.
  - Then `cotEventReceived(event)` applies the whole event to the new object: details, title, stale, `how`.
- **A re-send of a uid the plugin owns** goes only through `cotEventReceived`. TAKX's importer finds the track by uid
  and calls `setPoint`, `setCotType`, the detail handlers and the stale duration on that object. **This is the named
  update call: the track moves, and there is no duplicate.** It is checked in TAKX by the Test page's
  `cot-resend-moves`, against TAKX's own map (`TakxTruth.cotTrack`): one object at the new position, still carrying
  the plugin's tag.
- **Other types** are handed to `cotEventReceived` as they are. TAKX may route them to a shape, route, delete or
  mission importer, or filter them; whatever it makes stays untagged. So such an event can be sent once: the next
  internal/`both` send for the uid is refused (`'uid not owned'`), and `removeMarker` returns `'false'`.
  - `sendCot` can't express shapes anyway, since only `detail.contact` and `__group` are sent.
  - Creating those types as markers would build objects TAKX itself would never make (a `t-x-d-d` delete, a
    filtered chat type).
  - TAKX's filtered atom types (`a-u-X`, `a-f-G-E-S-rad…`) count as "other".
- **Checks:**
  - The read hop answers `'uid not owned: <uid>'` when any item with the uid lacks this plugin's tag. It also
    refuses (`'invalid CoT event: uid … has characters TAKX removes from a local uid'`) a uid that TAKX's receiver
    would change (`FileUtils.sanitizeForFilename`); such an event would otherwise update or create another uid.
  - The dispatch task checks the tag again before anything is sent.
- **Residual (as #46's markers):** an object created under the uid on another thread between the task's check and
  its create call, for example TAKX's CoT thread importing network CoT with that uid. Both objects then exist and only
  the bridge's carries the tag; the plugin's next send for the uid is refused, because the other object lacks it. No
  item the plugin didn't create becomes removable.
- **Residual (TAKX applies asynchronously):** `cotEventReceived` returns at once, and TAKX applies the event on its
  CoT thread. A `removeMarker` that runs before that import makes TAKX's importer find no item and create its own,
  untagged. A page that removes a track right after sending it may therefore leave TAKX's copy, which goes when its
  stale time passes. The Test page waits for TAKX to apply the re-send before its cleanup.

### 3. Loopback: TAKX doesn't loop internal CoT back to the stream
- **Source of `cotReceived`:** an `ICotEventListener` on `ICommonCommoManager` (attached on 0 → 1, detached at 0,
  on page load and on destroy). `CommonCommoManager.cotMessageReceived` calls these listeners for every valid
  message commo receives from the network.
- **`cotEventReceived` (internal) never reaches these listeners:** it goes straight to the importer queue. So a plugin
  never sees its own internal sends on `cotReceived`. Confirmed in TAKX by the Test page's
  `cot-internal-not-on-stream`.
- **`cot-stream-receives` now injects CoT as if received from the network:**
  - `window.exampleChecks.receiveCot` → `CotInjection`, which calls TAKX's own commo receive entry,
    `CommonCommoManager.cotMessageReceived(xml, endpoint)`.
  - That parses the message and notifies every CoT listener, TAKX's importer and the bridge alike, as commo does for
    a message off the wire. Nothing is sent.
  - The method belongs to commo's `CoTMessageListener` interface, whose jar the example doesn't compile against, so
    it is called by name. That is test-only code in the example, not in `TakxTruth`.
  - The injected type is `a-u-X`, which TAKX's importer filters, so it reaches the stream but leaves nothing on the
    map.

### 4. Received events (BHV-CO-05/06/11)
- Read on commo's thread into a pure `CotJson.In`, then appended to #44's refcounted stream (`BatchTiming.COT`,
  100 ms debounce, 300 ms deadline).
- Coalesced by uid at flush; the latest wins.
- Events without a uid or a valid point are dropped. `alt` is `null` for NaN or 9999999.
- The detail tree is read from `CotDetail`, to a depth of 32.

### 5. Outbound validation (BHV-CO-07/08)
- Order: the event's JSON and required fields, then `stale`, then `dispatch`. Then, in one EDT read: TAKX's parse,
  the local uid rule, ownership, and TAKX's services (`'CoT sending not available'`).
- `stale` must be a whole number in 1..1e9; a fraction is refused (`'invalid stale: 1.5'`).
- Strings XML 1.0 can't carry, and `detail.contact`/`__group` keys that aren't plain XML names, are refused as
  `'invalid CoT event: …'`. Non-string attribute values are stringified (numbers as JS writes them, objects as JSON).

### 6. Test page
- `send-cot-internal` sends `stale: 60` (seconds). It used to send `now + 60_000` (epoch ms), which the host refuses.
  The track goes into `created.markers`, so `cleanup` removes it with `removeMarker`.
- New checks: `cot-stream-receives` (injected), `cot-internal-not-on-stream`, and `cot-resend-moves` (TAKX truth: one
  object, moved, owned).
- **Network safety:** the Test page sends `internal` only, which TAKX processes locally and never sends (checked with
  `cfr`: `CotEventReceiver`/`CotImporterManager`/`MarkerImporter` don't send, and `CotMarkerRefresher` only marks
  stale items). The injection uses the receive path. `external`, `both` and `sendCotToContacts` run only against the
  JUnit fakes.

### 7. Spec and fixtures
- `JM-sendCot`, `JM-sendCotToContacts`, `JM-startCotStream`, BHV-TX-11, BHV-CO-08, BHV-MI-10 and `JM-removeMarker`
  now state the paths above instead of #54's "evaluate first" wording. `removeMarker.json`'s "CoT this plugin sent
  internally" stays `'true'`.
- The hostile-strings case in `types/CotEventData.json` and `events/cotReceived.json` had a `team` without a
  `__group`, which no received event can produce (BHV-CO-05: `team` is `__group@name`). It now has
  `__group: {name: <team>}`.

**Context:** #49 (Phase 3), on #44's bridge split and #46's map host. The #54/PR #56 hand-offs on the ticket, and
`54-review-escalation.md` (re-sends: key by uid, a named update call, a TAKX check). TAKX facts come from `javap` and
`cfr` on TAKX 5.8's `platform-5.8.0.jar` and `client-5.8.0.jar`: `CotEventReceiver`, `CotEventSender`,
`CommonCommoManager`, `CotImporterManager`, `MapItemImporter`, `MarkerImporter`, `MapObjectManager`, `MapObjectSpec`,
`MapObjectPersist`, `FileUtils`, `CotMarkerRefresher`.

**Options considered:**
- *`getOrCreateMapObject` with the CoT event and the stamp, as #54 proposed, alone.* Rejected as the only step: it
  doesn't apply the event to an existing object, and with an auto-generated unit id its key ignores the uid, so
  re-sends would duplicate. Kept for the create, keyed by the uid, followed by TAKX's importer.
- *Apply re-sends ourselves* (`setPoint`, meta). Rejected: it would duplicate TAKX's importer (detail handlers,
  stale, track estimates) and drift from it. `cotEventReceived` is TAKX's own update path.
- *Let TAKX's importer create the track, then stamp it.* Rejected by BHV-TX-11: that object is found by uid, not
  returned by the bridge's own create call.
- *Create every type as a marker.* Rejected: TAKX would make no marker of shapes, deletes or filtered types.
- *Register a non-specific `CotEventImporter` as the stream's source* (it would see internal sends for marker types).
  Rejected: it hooks TAKX's import pipeline, misses types with their own importers, and isn't how network CoT reaches
  plugins.
- *Loop the plugin's own internal sends into its stream in the bridge.* Rejected: other plugins' internal sends would
  still be missing, so the stream would show an inconsistent subset. The stream is network CoT, stated in the spec.
- *Inject test CoT with a multicast socket.* Rejected: it puts traffic on a real network.

**Consequences:**
- Parity `behaviour` entries: `sendCot` (ownership, owned tracks, once-only other types, the local uid rule, whole
  seconds), `sendCotToContacts` (`'invalid contact uids'`, unknown contacts skipped), and `cotStore` (no internal
  loopback, point rule, `alt` null, coalesced batches).
- `getPluginMarkers` lists the plugin's internal atom tracks; they are point markers carrying its tag.
- A plugin's own internal CoT is never on its `cotReceived`. A page that wants its sent events reads them from the
  map stream.
- Reversible: if a later TAKX loops internal CoT to its listeners, `cot-internal-not-on-stream` fails, and the stream
  and this record change together.

**Made by:** implementer agent, #49.
