# The 0.1.0 bridge spec: error and null encoding, the 17 atak-reactive defects, hand-written golden fixtures

**Decision:**

### 1. A committed spec, cut to 0.1.0
`spec/` holds the contract (`contract/*.yaml`, one file per `bridge.ts` domain interface), the behaviour clauses
(`behavior/*.md`) and golden fixtures (`fixtures/`), for exactly `NativeBridge`'s 45 methods, `AtakEventMap`'s 8 events
and `__takxHostEvent`. It is derived from atak-reactive's local-only spec (at atak-reactive 3fb707b). atak-reactive's
clause ids and titles are kept so the two can be compared: 130 of its 209 bridge, SDK and history clauses are kept
with a TAKX rule, 79 are listed as deferred, Android-only, replaced, not applicable or Phase 4, and its 84 tooling
clauses are Phase 4. 17 clauses are new (BHV-TX, the TAKX-wide rules; BHV-HE, the host event bus from
`30-host-event-bus.md`). Each method names the TAKX API it maps to (from `javap` on `platform-5.8.0.jar`), or OPEN
with the ticket that decides.

### 2. Error and null encoding (settles #1 Phase 0's "follows atak-reactive's spec, after the defect triage")
- **Return values** (BHV-TX-01): JSON text; `'null'` for a single value that isn't there; `'[]'` for an empty list
  (list methods never return `'null'`); exactly `'true'`/`'false'` for booleans; the uid or `'null'` for creates;
  a named error string where the contract has one (`sendCot*`: `'true'` or `invalid CoT event: …`, `invalid stale:
  <v>`, `invalid dispatch target: <v>`, `invalid contact uids`, `CoT sending not available`; host events
  `'refused:<reason>'`). An error string never equals `'true'`, `'false'` or `'null'`. Never a Java `null`.
- **Bad input** gives the method's failure value (creates `'null'`, boolean writes `'false'`, lists `'[]'`, `void`
  writes a logged no-op). **No method throws into the page** (BHV-TX-05).
- **Payload fields** (BHV-TX-02) follow the SDK's TypeScript types exactly: `T | null` fields are always present,
  `null` when empty; optional fields are omitted, never `null`; required strings, numbers and booleans always present
  with their default (`''`, `0`, `false`). Non-finite numbers never reach the wire. This replaces atak-reactive's
  org.json behaviour, which dropped keys whose value was null (`type`, `group`, `itemSelected.title`) and threw on
  NaN, losing the whole item or event.
- **Script safety** (BHV-TX-03): every JSON string is escaped like the runtime's `Js.string` (quote, backslash,
  controls, U+2028, U+2029, `<`, `>`), for every event and every JSON return, pinned exactly by
  `spec/fixtures/encoding.json`. The runtime already wraps each event's JSON in a JS string literal and `JSON.parse`s
  it (`9-event-global-name.md`); the encoder rule makes the JSON itself safe too.
- **Writes that report a lookup** (`'false'` = no such target) resolve the target with an EDT read hop, then queue the
  change; writes that check only the bridge's own sets answer from them on the JavaFX thread. A read after a write
  queues behind it, so it sees it (BHV-TX-04). This keeps atak-reactive's `'false'` meanings under the write contract.

### 3. Triage of atak-reactive's 17 defects
From atak-reactive's `spec/README.md`, "Library defects found along the way". Verdicts: **fixed by decision** (an
earlier decision file already settles it; the named ticket implements), **must fix** (this spec adds or tightens the
clause; the named Phase 3 ticket implements it), **not applicable**, **Phase 4**.

| # | atak-reactive clause | Defect | Verdict | Clause in this spec |
|---|---|---|---|---|
| 1 | BHV-GE-42 | `geofenceAlert` is never emitted | Not applicable: geofences deferred (`25-sdk-port-scope.md`) | listed under geometry's "Not in 0.1.0" |
| 2 | BHV-CO-07, JM-sendCot | Outbound `stale` read as 32-bit seconds; callers send epoch ms | Fixed by `27-shapes-and-cot-port.md` (host refuses `stale` > 1e9, SDK warns); **#49** implements and fixes the Test page's `send-cot-internal` | BHV-CO-07, BHV-CO-08 |
| 3 | BHV-HI-15, BHV-HI-02 | CoT and contact batches debounce only (starve); CoT flush drops events | Fixed by `27-shapes-and-cot-port.md` (deadline, atomic swap); **#44** builds the batcher, **#49** uses it. Contacts deferred | BHV-TX-09, BHV-CO-03, BHV-HI-02, BHV-HI-15 |
| 4 | BHV-HI-14, BHV-HO-05 | Only `preferenceChanged` escapes U+2028/U+2029 | Fixed in transport by `9-event-global-name.md`; **#44** must apply the encoder rule to every payload | BHV-TX-03, BHV-HO-05, BHV-HI-14 |
| 5 | BHV-HI-10 | Renderer death disposes the bridge and removes the plugin's items | Not applicable: JavaFX WebKit runs in-process, no renderer death. Only `ReactivePanel.destroy()` disposes | BHV-TX-10, BHV-HI-10 |
| 6 | BHV-MI-41 | A position update racing a removal brings the item back in JS | Must fix: **#46** (with #44's batcher): the removed-check runs under the batch lock after serialization | BHV-MI-41 |
| 7 | BHV-MI-40 | `useMapItem` ignores icon, remarks, alt and shape changes | Must fix: **#46**. Still present in the ported SDK (`hooks/useMapItems.ts`); an SDK change with a parity `behaviour` entry | BHV-MI-40 |
| 8 | BHV-CO-14, BHV-HI-15 | A repeat `subscribeContacts` sends no snapshot | Not applicable: contacts deferred | comms "Not in 0.1.0" |
| 9 | BHV-CO-24 | Chat history skipped if a live message arrives first | Not applicable: chat deferred | comms "Not in 0.1.0" |
| 10 | BHV-GE-41 | A geofence alert with NaN altitude is dropped | Not applicable: geofences deferred | geometry "Not in 0.1.0" |
| 11 | BHV-HI-07 | `itemSelected` omits `title` for untitled items | Must fix: **#46**: `title`/`type` always present (`''`), a non-finite position omits `lat`/`lng` instead of dropping the event | BHV-MI-30, BHV-HI-07 |
| 12 | BHV-HI-26 | `setItemMeta` then `getItemMeta` returns the old value | Must fix: **#46**: read-your-writes through EDT FIFO (#44's read/write helpers) | BHV-TX-04, BHV-HI-26, BHV-MI-17 |
| 13 | BHV-CO-30 | CoT stream count only grows across reloads | Fixed by `26-core-mapitems-port.md` and `27-shapes-and-cot-port.md` (`pageLoading` reset); **#44** builds it, **#49** relies on it | BHV-TX-06, BHV-CO-02, BHV-CO-30 |
| 14 | BHV-GE-13 | `removeShape` deletes any map item | Fixed by `27-shapes-and-cot-port.md` (shapes only, own only); **#48** implements | BHV-GE-13 |
| 15 | BHV-HO-46 | `useAtakEvent` keeps the first render's callback | Must fix: **#46**. **Not** fixed yet: #27 fixed `useCotEvent` only, and the ported `useAtakEvent` (`hooks/useEvents.ts`) still uses `useCallback(callback, [])`. An SDK change with a parity `behaviour` entry | BHV-HO-46 |
| 16 | BHV-TO-02 | `preflight` is listed but never dispatched | Phase 4 (CLI `preflight`) | tooling is Phase 4 |
| 17 | BHV-TO-67 | `DevReloadHelper` is never wired up | Phase 4 (CLI `dev`; TAKX needs its own reload path, #1 Phase 4) | tooling is Phase 4 |

**Totals:** 10 in scope (4 already fixed by a decision, 6 must-fix: #44 one, #46 five), 5 not applicable, 2 Phase 4.
One of the ticket's "already fixed" examples isn't: BHV-HO-46 (above). It and BHV-MI-40 (which #46's ticket already
lists) are SDK changes in #46.

### 4. Behaviour this spec sets that differs from atak-reactive
Beyond the defects. Each is in its clause, and the ticket that implements it adds the parity-allowlist `behaviour`
entry where an SDK caller can see the difference.
- **Ownership is the plugin's, stamped on the item** (BHV-TX-11, review round 1). The owner is the plugin id, not a
  panel or bridge object: markers and shapes carry the string meta `takx-reactive.owner`; map groups are owned the same
  way (#47 records how). Every panel of a plugin acts on the same items, and a plugin reclaims its archived shapes
  after a plugin or TAKX restart. Ownership comes only from that tag, set by the bridge at creation. `removeMarker`
  removes point items carrying the plugin's tag: its markers, and items TAKX created from CoT it sent internally with
  a **new** uid, so #49's `cleanup` works. The bridge stamps only an item it created, with no owner tag yet, in the
  EDT task that creates it or dispatches its CoT, and never overwrites a tag (#54, below). An internal or `both` `sendCot`
  with the uid of an existing item the plugin doesn't own is refused (`'uid not owned: <uid>'`, review round 2), so a
  send can't take over another plugin's or TAKX's item. Every key starting `takx-reactive.` is reserved: all three
  metadata setters refuse it, so the tag can't be overwritten; `updateShape`/`removeShape` act on the plugin's
  shapes. Other plugins' items, TAKX user items and network CoT can be restyled but not removed: atak-reactive's
  `removeMarker` was a generic delete (BHV-MI-10) and 0.1.0 has none. `updateMarker`/`setMarkerIcon`/`setItemMeta*`/
  `setGroupVisible` still work on any item.
- **No owner-stamp race** (#54, the round-3 finding left open when #53 merged). The first version kept a new
  `sendCot` uid pending and stamped the plugin's tag on the item "as soon as it appears", until session end. If
  another plugin created that uid first (its `addMarker` succeeds, since the uid isn't on the map yet), the pending
  stamp overwrote that plugin's tag and took the item over; a network track first arriving with the uid was claimed
  the same way. Now (BHV-TX-11, revised in PR #56 review round 1):
  - the bridge stamps only the object its own TAKX call created, identified by reference and reported as new, never
    by uid lookup or timing, and only if it has no tag yet; a tag is never overwritten. TAKX may create items on any
    thread (BHV-MI-26), so "one EDT task" alone is not relied on;
  - creates never adopt an existing item (review round 2, from `javap` on TAKX 5.8): markers stamp inside
    `MapObjectSpec.Builder.initializer`, which TAKX runs only for a newly built object (never an existing or
    database-reloaded one), and a create whose initializer didn't run is refused, with no residual. Shapes'
    `IShapeService.create*MapObject` returns existing objects, so #48 uses its own initializer through
    `getOrCreateMapObject` or an identity check by manager key plus the persistence lookup, and records the
    residual. A refused create creates and stamps nothing and releases its uid from the pending set;
  - `removeMarker`, `updateShape`, `removeShape` and `destroy()` re-check the tag in their EDT task;
  - `sendCot` keeps nothing pending. TAKX's local CoT paths return no object, so #49 first tries creating the item
    with `getOrCreateMapObject` (uid, `cotEvent`, stamping initializer). If that doesn't count as local processing,
    nothing is stamped and #49 records the difference: the track isn't removable, and the plugin's next internal
    send for the uid is refused, so each internal track is sent once (no moves, no short-stale expiry). No uid-based
    or time-bound fallback.

  Fixtures: `addMarker.json`, `removeMarker.json` and `sendCot.json` cover "another plugin creates the uid first"
  (rally-2); under the old clause the sender's `removeMarker` would return `'true'`. `removeMarker.json` and
  `getPluginMarkers.json` cover a refused create (rally-3).

  End-to-end re-check of other takeover paths: the tag is reachable only through the bridge's creates (the three
  meta setters refuse `takx-reactive.*`; `addMarker`/`updateMarker`/`setMarkerIcon`/`add*` options carry no meta;
  `sendCot` reads only `contact` and `__group`); an existing uid makes `addMarker`/`add*` return `'null'` and a
  non-owned uid makes `sendCot` return `'uid not owned'`. The one path besides the pending stamp was the gap between
  a write's read hop and its queued EDT task (two plugins' creates of one uid both accepted, the second adopting the
  first's item; a removal hitting a uid deleted and re-created in between); the no-adopt create rule and the
  re-check in each removal task close it.
- **Validation:** non-finite or out-of-range coordinates are refused (`addMarker`, shapes, `panTo`); a uid already on
  the map makes a create fail (atak-reactive created a duplicate); JSON `null` options count as absent; colour strings
  of the wrong length are refused; `updateShape` validates every key first and applies all or nothing;
  `sendCotToContacts` refuses an empty uid list.
- **Serialization:** circles and ellipses carry their centre in `lat`/`lng`; rectangles carry their 4 corners in
  `points` (atak-reactive's open question); `getItemMeta` stringifies typed meta values; `MapGroupData.itemCount` counts
  direct items; `speed` is m/s; received CoT with TAK's `9999999` height sentinel has `alt: null`, and CoT without a
  valid point is dropped.
- **Lifecycle:** `pageLoading` resets subscriptions, topics, stream counts and pending batches, not created items
  (BHV-TX-06). `destroy()` removes the bridge's markers, map groups and non-archived shapes; archived shapes
  (`archive: true`, the default) stay, like hand-drawn shapes (BHV-TX-10; atak-reactive removed them too). Events
  that fire before a panel exists are dropped (BHV-TX-08), as #44's ticket proposed.
- **Scope of `preferenceChanged`:** the plugin's own store, not every key in TAKX (follows #50's ticket).
- **Typed metadata** (BHV-MI-17, revised in review round 2): `getItemMeta` reads the key's stored type from
  `MapItem.getAttributeSet().getAttributeValueType(key)` and uses the matching getter, so typed values written by
  anyone read back as strings, and other stored types read `'null'`. No marker keys (the first version's
  `takx-reactive.type.*` marker went stale when anything else rewrote a key, and a wrong-typed getter throws).
- **Icons** (BHV-MI-09, review round 1): TAKX sets icons with `IMapObject.setIconImage(URI)` from `shell:`, `vfs:`,
  `file:` and `jar:` URIs and has no tint API. ATAK's `asset://` URIs and `iconColor` are OPEN for #46 and are a
  parity difference whichever way it goes.
- **`mapClick`/`mapLongPress`:** still OPEN for #46, with the globe's select listener (`MapObjectSelectEvent`,
  `getGlobeLocationFromPoint`) named as the first candidate (BHV-HO-42).

### 5. Golden fixtures are hand-written, not captured
#1 assumed golden fixtures captured from a real host. atak-reactive never captured any (its spec's "next steps"),
and the TAKX bridge doesn't exist yet, so `spec/fixtures/` is written by hand from the contract and decision files:
the expected output of the Java serializers and the expected input of the SDK. Every value is type-checked against
the SDK's TypeScript types, and every SDK-facing case is decoded through the real SDK functions in `npm test`. Once
the Phase 3 tickets run in TAKX, a ticket that finds TAKX's real output differs (e.g. a field TAKX can't supply)
changes the fixture and the clause together, with its own decision file.

### 6. The coverage check is a vitest test with no new dependency
`sdk/src/__tests__/spec.test.ts` parses `bridge.ts`/`events.ts` with the TypeScript compiler API (already a
devDependency), reads the contract YAML's fixed layout with a line parser, and fails on any method or event without
exactly one matching entry, TAKX API, clauses and fixture; on dangling clause or id references; on an unaccounted
atak-reactive clause; and on any fixture value that doesn't type-check. `specFixtures.test.ts` decodes the fixtures
through the SDK. Both run in CI's existing `sdk-tests` step (`npm test`); `test.yml` doesn't change.

**Context:** #43 (first Phase 3 ticket, roadmap #1 Phase 3 "Spec first"); #1 Phase 0's write contract item ("error
and null encoding follows atak-reactive's spec, after the Phase 3 defect triage"); atak-reactive's `spec/README.md`
(defect table, "Things a port must decide on purpose"). Phase 3 tickets #44–#52 implement against the spec.

**Options considered:**
- *Port atak-reactive's spec whole, with TAKX notes.* Rejected: 293 clauses, half of them deferred, Android-only or
  CLI, would bury the 0.1.0 rules. Kept ids make the cut traceable instead.
- *Renumber clauses for TAKX.* Rejected: atak-reactive's history, issues and decision files cite its ids.
- *Keep atak-reactive's null encoding (keys dropped when null).* Rejected: the SDK types say `string`/`T | null`, and
  a dropped key is exactly the `itemSelected.title` defect. Following the TS types is checkable (the fixtures are
  type-checked).
- *Writes always return `'true'` for valid input, no lookup.* Simpler, and fully "accepted, not applied". Rejected:
  `'false'` for an unknown uid is atak-reactive's documented result, SDK code and Test page checks branch on it
  (`removeMarker` forgets the uid on any answer), and a read hop is allowed by the threading rule.
- *`removeMarker` on any item, as atak-reactive.* Rejected: a page could delete other plugins' items and CoT tracks;
  #27 already chose ownership for shapes, and #46's ticket for markers.
- *Ownership per bridge instance (this file's first version), as atak-reactive.* Rejected in review round 1: a plugin
  restart or TAKX restart orphans archived shapes, panels of one plugin can't act on each other's items, and the
  plugin's own CoT tracks become undeletable. Stamping the plugin id on the item survives all three.
- *Keep a new `sendCot` uid pending and stamp it when it appears (this file's round-2 version).* Rejected in #54:
  the stamp could land on an item another plugin created first, or on a network track, and overwrite or claim it.
  The narrower round-3 fix (pending ends at first appearance, untagged only) still claims an untagged item that
  beats the CoT, including one a plugin made through raw TAKX APIs, so it was dropped too (PR #56 review round 1).
- *Stamp what appears in the same EDT task as the dispatch or create.* Rejected in PR #56 review round 1: TAKX and
  other plugins create items on other threads, so timing can't tell the bridge's item from someone else's.
- *Remove archived shapes on `destroy()`, as atak-reactive.* Rejected: `archive: true` means "persist like a
  hand-drawn shape"; removing them at every plugin stop (including TAKX exit) would defeat it. Reversible by #48.
- *Capture fixtures from TAKX first.* Not possible before the bridge exists; Phase 3 tickets refine them.
- *A YAML library for the check, or contracts in JSON.* Rejected: a dependency for one test (`5-node-toolchain.md`
  keeps the SDK's dev dependencies small), and JSON contracts are hard to read and review.
- *The coverage check as a Python script (atak-reactive's `check_coverage.py`).* Rejected: CI's `sdk-tests` has Node,
  not Python with PyYAML, and the TS compiler API checks signatures and fixture types, which a Python script can't.

**Consequences:**
- Phase 3 tickets implement against `spec/`, and their JUnit reads `spec/fixtures/`. A change to `bridge.ts` or
  `events.ts` without a spec change fails `npm test`.
- **Hand-offs** (comments posted on each ticket). Each implementing ticket adds the parity-allowlist `behaviour`
  entries for the differences an SDK caller can see:
  - **#45:** `getCoordinateFormat` never returns `'utm'` on 5.8 (BHV-GE-29); `panTo` refuses invalid coordinates
    (BHV-HO-45); `selfLocationChanged` coalesced with a deadline and fixes arriving after subscribe (BHV-HO-11,
    BHV-TX-09); unknown altitude omits `alt` (BHV-HO-43); speed in m/s.
  - **#46:** `useAtakEvent` latest callback and `useMapItem` full comparison (SDK changes); since #54, `addMarker`'s
    create stamps inside `MapObjectSpec.Builder.initializer` and is refused if the initializer didn't run (an existing
    or database-reloaded object); a refused create releases its uid; `removeMarker`'s task re-checks the tag
    (BHV-TX-11); plugin ownership and
    `removeMarker`'s narrower reach (owner tag only, BHV-TX-11, BHV-MI-10); reserved meta keys in all three setters; invalid coordinates and duplicate
    uids refused by `addMarker` (BHV-MI-01); icons (BHV-MI-09, OPEN); typed `getItemMeta` by stored type (BHV-MI-17); `itemSelected` encoding
    (BHV-MI-30); `mapClick` source (BHV-HO-42); BHV-MI-41; read-your-writes (BHV-HI-26).
  - **#47:** plugin ownership of groups across restarts (BHV-TX-11); `itemCount` = direct items (BHV-GE-33).
  - **#48:** since #54, the same create, release and re-check rules for `add*`, `updateShape`, `removeShape` and
    `destroy()`; `IShapeService.create*MapObject` isn't create-only, so use `getOrCreateMapObject` with a stamping
    initializer, or an identity check by key plus `IMapObjectPersist.findMapObject` and a recorded residual
    (BHV-TX-11); `updateShape`/`removeShape` on the plugin's shapes only, incl. archived ones after a restart, and whether
    TAKX persists the owner tag (BHV-TX-11, BHV-GE-11/13/14); archived shapes survive `destroy()` (BHV-TX-10);
    strict colours, points and duplicate uids, all-or-nothing `updateShape` (BHV-GE-03/04/05/12); circle/ellipse
    centre and rectangle corners in `MapItemData` (BHV-MI-13).
  - **#49:** internal/`both` `sendCot` refuses an existing uid the plugin doesn't own (`'uid not owned: <uid>'`) and
    tags the item a new uid creates (BHV-TX-11, BHV-CO-08); since #54: nothing pending; try
    `getOrCreateMapObject` with `cotEvent` and a stamping initializer as the local path, and check loopback and
    `cot-stream-receives`; if it doesn't work, record the difference (untagged, not removable, one internal send per
    uid: no moves or short-stale expiry); empty uid
    list refused (BHV-CO-09); received `alt: null` for 9999999 and point-less CoT dropped (BHV-CO-05); `stale` bound.
  - **#50:** `preferenceChanged` limited to the plugin's own store (BHV-HO-39).
- The fixtures are a best guess until TAKX runs them; a ticket that changes one records why.
- Reversible: every behaviour choice in 4 can be revised by the implementing ticket with a decision file. The
  encoding rules in 2 are API once 0.1.0 ships.

**Made by:** implementer agent, #43 (§4 ownership revised after review rounds 1 and 2 on PR #53; the owner-stamp
race closed by #54's implementer after round 3). Flagged for the owner:
the ownership rules (4: no generic delete in 0.1.0) and archived shapes surviving `destroy()`.
