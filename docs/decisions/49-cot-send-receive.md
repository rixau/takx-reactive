# CoT send and receive on TAKX 5.8: internal atom tracks applied by the bridge, keyed by uid; no loopback

**Decision:**

### 1. Dispatch targets
- **`external`** = `ICotEventSender.broadcastEvent(event)` (TAKX's `CotEventSender` → `ICommonCommoManager.broadcastCoT`).
- **`internal`** = applied by the bridge itself in one EDT task (§2), as TAKX's CoT marker importer would apply it.
  It is **never** handed to TAKX's own local entry, `ICotEventReceiver.cotEventReceived`.
- **`both`** = the same task: the check, the create or update, then the network send.
- **`sendCotToContacts`** = `ICotEventSender.sendEvent(event, uids)`. TAKX skips and logs uids it has no contact for,
  and sends nothing if it knows none of them. The call still answers `'true'` (accepted). It stays in 0.1.0.
- The event is built as CoT XML (`CotJson.xml`, pure Java and JUnit-tested), with TAKX's clock, then parsed by
  `CotEvent.parse` in the read hop. An event TAKX refuses → `'invalid CoT event: TAKX refused it'`.

### 2. Ownership and re-sends (BHV-TX-11, the #54 round 3 finding, #67 review round 1)
- **Why not TAKX's local entry.** `cotEventReceived` only queues the event. On TAKX's "CoT Event Dispatcher" thread,
  `MarkerImporter` later updates whatever `Marker` holds the uid (`findMapObjectByUid`), with no owner check. A send
  accepted while the uid was free could then move a marker that the page's own or another plugin's `addMarker` created
  in between. The reviewer of PR #67 reproduced this in TAKX with a backlog of received CoT. If the track was removed
  first, the same import created an untagged copy, which can outlive the session (stale up to 1e9 s × 1.5, and never
  deleted with `ExpireEverything` off). So the bridge applies the event itself, and nothing is applied after its task.
- **Internal CoT takes atom types only** (`a-…`, not TAKX's filtered `a-u-X` and `a-f-G-E-S-rad…`). Anything else →
  `'invalid CoT event: only atom types (a-…) can be sent internally, not <type>'`. This is a recorded difference from
  atak-reactive, which dispatched any type internally.
  - Atoms are what TAKX imports as markers; other types go to shape, route, delete, emergency or mission importers,
    or are filtered.
  - `sendCot` can't express those types anyway, since it sends only `detail.contact` and `__group`.
  - Applying them would need TAKX's asynchronous import, which is the problem above.
- **A new uid:** in the task, `getOrCreateMapObject(MapObjectSpec.builder("gov.tak.cot", "Marker", uid).uid(uid)
  .cotType(type).cotEvent(event).mapObjectOptions(TRANSIENT_MARKER_OPTIONS).initializer(stamp))`.
  - `gov.tak.cot`/`Marker` is the family and type TAKX's `MarkerImporter` uses (`IMarkerMapObject.MARKER_FAMILY`/
    `MARKER_TYPE`), so the object is a `MarkerMapObject`, as one TAKX would build.
  - **The map-object key is the uid.** The unit id is the uid, so the key is `gov.tak.cot/Marker/<uid>`.
    `getOrCreateMapObject` returns the existing object for a key it already has, so a second create can't duplicate.
  - The initializer stamps the owner tag (`Ownership.StampingInitializer`), applies TAKX's initial CoT marker
    properties (`MarkerImporter.setInitialProperties`), and sets the event's fields (`CotHost.apply`).
  - If the initializer didn't run, TAKX returned an existing object, and nothing is sent, the network part included.
- **A re-send of an owned uid:** the task resolves the point marker carrying this plugin's tag and sets the event's
  fields on it with `CotTakx.apply`, which is what TAKX's `MarkerImporter` and `ContactDetailHandler` do:
  - `setPoint`, `setCotType`, `how`;
  - `contact@callsign` → `setTitle` and `callsign`;
  - `__group` as the kernel's `GroupDetailHandler` applies it (#67 review round 2), with TAKX's own
    `GroupDetailHandler.ensureValidGroup` for the team, so `cyan` → `Cyan` and an unknown colour → `Pink`:
    - `role` → `atakRoleType`, left as it is without one;
    - `exrole` → `customRole`, `abbr` → `customRoleAbbreviation`, `typeicon` → `displayAsSymbologyGraphic`, each
      removed when absent;
    - without `__group`, `team`, `atakRoleType`, `customRole` and `customRoleAbbreviation` are cleared, as
      `MarkerImporter` does;
    - the rules are `CotJson.groupMeta`, JUnit-tested with TAKX's normaliser;
  - `autoStaleDuration` = 1.5 × stale, and `lastUpdateTime`;
  - `setLatestCotEvent(event)`, as `MarkerImporter` does on every import (#67 review round 2). TAKX's Last Report
    ("Stale In / Stale For") and its report dialog read that event, so a re-sent live track shows its latest report.

  Like `MarkerImporter`, the apply runs between `importing = true` and `importing = false`, so TAKX's icon adapter
  waits for the whole `__group`. Without that, TAKX's `RolesManager` threw while drawing a team icon whose role wasn't
  set yet, which the first TAKX run of this round showed.

  This removes the error for a `__group` that sets both a team and a role. A `__group` with a team but **no** `role`
  still makes TAKX's `RolesManager` throw while drawing the icon: the track's data is stored correctly, and TAKX's own
  import throws the same way for that CoT, so it is TAKX behaviour, not ours. The bridge deliberately does not invent a
  default role (#67 review round 3).

  `cot-resend-moves` checks both in TAKX: the team read back as `Cyan`, and the latest event's time, stale and
  position are the re-send's.

  **The track moves in place, with no duplicate**, checked in TAKX by `cot-resend-moves` against TAKX's own map
  (`TakxTruth.cotTrack`: count, position, owner tag, team, and the latest CoT event's time, stale and latitude).
- **Checks:**
  - The read hop answers `'uid not owned: <uid>'` when any item with the uid lacks this plugin's tag, and
    `'invalid CoT event: uid … is not a point item'` for an owned uid that isn't a point marker.
  - It also refuses a uid that TAKX's local uid rule (`FileUtils.sanitizeForFilename`) would change.
  - The task checks the tag again before anything is created, changed or sent.
- **No late write (#67 review round 1):** everything the bridge accepts is applied in its task, FIFO with every other
  bridge call on the EDT. So:
  - a later `addMarker` for the uid sees the track and is refused;
  - an item created before the task makes the task do nothing;
  - `removeMarker` right after a send or re-send leaves nothing behind.

  These are checked in TAKX by `cot-no-late-write`, which runs with a backlog of 400 received events on TAKX's CoT
  thread, and in JUnit by `rally2AnotherPluginCreatesTheUidAfterTheSendWasAccepted` and
  `removeMarkerRightAfterASendLeavesNothing`.
- **Residual (as #46's markers):** an object created under the uid on another thread between the task's check and
  its create call, for example TAKX's CoT thread importing network CoT with that uid. Both objects then exist and only
  the bridge's carries the tag; the plugin's next send for the uid is refused, because the other object lacks it. It
  is reachable only by raw-API plugins, TAKX or the network, never through bridge calls, which all run on the EDT.

### 3. Loopback: TAKX doesn't loop internal CoT back to the stream
- **Source of `cotReceived`:** an `ICotEventListener` on `ICommonCommoManager` (attached on 0 → 1, detached at 0,
  on page load and on destroy). `CommonCommoManager.cotMessageReceived` calls these listeners for every valid
  message commo receives from the network.
- **TAKX's local CoT entry (`cotEventReceived`) never reaches these listeners:** it goes straight to the importer
  queue. So internal CoT is never on `cotReceived`. Confirmed in TAKX by the Test page's `cot-internal-not-on-stream`.
- The bridge's internal CoT doesn't reach these listeners either, since the bridge applies it itself.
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
- New checks: `cot-stream-receives` (injected), `cot-internal-not-on-stream`, `cot-resend-moves` (TAKX truth: one
  object, moved, owned), and `cot-no-late-write` (#67 review round 1).
  - `cot-no-late-write` works under a backlog of received CoT: an internal send, then the page's own `addMarker` for
    the uid (refused).
  - A non-atom internal send is refused.
  - TAKX's map still shows one owned object at the sent position after the backlog drains.
  - `removeMarker` right after a re-send leaves no object.
  - The backlog's end is marked by a received sentinel track (`a-f-G`, 60 s stale) that TAKX imports. It is untagged
    and goes when TAKX expires it.
- **Network safety:** the Test page sends `internal` only, which TAKX processes locally and never sends (checked with
  `cfr`: `CotEventReceiver`/`CotImporterManager`/`MarkerImporter` don't send, and `CotMarkerRefresher` only marks
  stale items). The bridge's internal path creates and updates map objects only. The injection uses the receive
  path. `external`, `both` and `sendCotToContacts` run only against the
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
`cfr` on TAKX 5.8's `platform-5.8.0.jar` and its main `load/` jar: `CotEventReceiver`, `CotEventSender`,
`CommonCommoManager`, `CotImporterManager`, `MapItemImporter`, `MarkerImporter`, `MapObjectManager`, `MapObjectSpec`,
`MapObjectPersist`, `FileUtils`, `CotMarkerRefresher`.

**Options considered:**
- *`getOrCreateMapObject` with the CoT event and the stamp, as #54 proposed, alone.* Rejected as it stood: it doesn't
  apply the event to an existing object, and with an auto-generated unit id its key ignores the uid. Kept for the
  create, keyed by the uid, with the event's fields set in the initializer.
- *Re-sends through TAKX's `ICotEventReceiver` (this PR's first version).* Rejected in review round 1: it applies the
  event later, to whatever holds the uid then (see §2).
- *A pending-import mark per uid that every bridge create refuses until TAKX's import future completes.* Rejected:
  other plugins' raw-API creates and TAKX's own imports don't consult it, an untagged copy after a removal stays
  possible, and it is the pending/time-bound mechanism #56 ruled out.
- *Call TAKX's `CotImporterManager.importEvent` synchronously in the task.* Rejected: it is public only on the client
  implementation (`@VisibleForTesting`), not on `ICotImporterManager`, and its importer has no owner check.
- *Let TAKX's importer create the track, then stamp it.* Rejected by BHV-TX-11: that object is found by uid, not
  returned by the bridge's own create call.
- *Hand non-atom types to TAKX untagged.* Rejected in review round 1: that is the asynchronous path. They are refused
  internally instead.
- *Register a non-specific `CotEventImporter` as the stream's source* (it would see internal sends for marker types).
  Rejected: it hooks TAKX's import pipeline, misses types with their own importers, and isn't how network CoT reaches
  plugins.
- *Loop the plugin's own internal sends into its stream in the bridge.* Rejected: other plugins' internal sends would
  still be missing, so the stream would show an inconsistent subset. The stream is network CoT, stated in the spec.
- *Inject test CoT with a multicast socket.* Rejected: it puts traffic on a real network.

**Consequences:**
- Parity `behaviour` entries: `sendCot` (ownership, owned tracks applied at once, atom types only internally, the
  local uid rule, whole seconds), `sendCotToContacts` (`'invalid contact uids'`, unknown contacts skipped), and `cotStore` (no internal
  loopback, point rule, `alt` null, coalesced batches).
- `getPluginMarkers` lists the plugin's internal atom tracks; they are point markers carrying its tag.
- A plugin's own internal CoT is never on its `cotReceived`. A page that wants its sent events reads them from the
  map stream.
- Reversible: if a later TAKX loops internal CoT to its listeners, `cot-internal-not-on-stream` fails, and the stream
  and this record change together.

**Made by:** implementer agent, #49.
