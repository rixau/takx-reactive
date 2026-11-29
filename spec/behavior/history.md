# History clauses (BHV-HI)

atak-reactive's rules recovered from its fixes (`history/clauses.md` at 3fb707b). They are the ones a port is most
likely to get wrong. Each **Rule** is the TAKX rule; where a domain clause already says it, this one points there.

### BHV-HI-01 — Map item batches flush on a debounce plus a deadline
- **Rule:** See BHV-TX-09 and BHV-MI-22. The deadline is armed once per batch and never re-armed; either timer
  flushes; a flush cancels both; stopping drops the batch and both timers.
- **TAKX:** as atak-reactive (fix 7bc5c51); #44's batcher.
- **Verify:** One marker changed every 20 ms for 5 s: an event at least every deadline + slack, none missed.
- **Refs:** EV-mapItemsChanged

### BHV-HI-02 — Change capture is thread-safe; the batch is swapped atomically
- **Rule:** Append, arm and swap under one lock; serialize and emit outside it. This holds for **every** batched
  stream, CoT included.
- **TAKX:** atak-reactive's CoT flush iterated then cleared, losing events put in between (defect). Fixed by
  `27-shapes-and-cot-port.md` (atomic swap); #44 builds it.
- **Verify:** 10k changes from two threads: each uid's final state in JS equals TAKX's.
- **Refs:** EV-mapItemsChanged, EV-cotReceived

### BHV-HI-03 — The SDK store re-seeds by replacing on every restart
- **Rule:** See BHV-MI-31.
- **TAKX:** as atak-reactive, plus `takxready` and resume re-seeds.
- **Verify:** Subscribe, unsubscribe, change the map, subscribe: the snapshot is current before any event.
- **Refs:** JM-getMapItemsSnapshot

### BHV-HI-04 — Pending changes are coalesced per uid into a net result
- **Rule:** See BHV-MI-23.
- **TAKX:** as atak-reactive.
- **Verify:** `addMarker` then `updateMarker(title)` in one window: one `added` entry with the new title, `updated` empty.
- **Refs:** EV-mapItemsChanged

### BHV-HI-05 — An item off the map is never reported as updated
- **Rule:** See BHV-MI-06 and BHV-MI-25.
- **TAKX:** as atak-reactive.
- **Verify:** `removeMarker` then `updateMarker` in one tick: the item stays gone.
- **Refs:** EV-mapItemsChanged

### BHV-HI-06 — Every bridge mutation of an item produces a change notification
- **Rule:** See BHV-MI-05; covers `updateMarker`, `setMarkerIcon`, `setItemMeta*` and `updateShape`.
- **TAKX:** as atak-reactive (routes are deferred).
- **Verify:** Each write → an `updated` entry within one deadline.
- **Refs:** JM-updateMarker, JM-setMarkerIcon, JM-setItemMeta, JM-updateShape

### BHV-HI-07 — `title` is always present as a string
- **Rule:** Every serialized item and every `itemSelected` carries `title` as a string, `''` when untitled.
- **TAKX:** atak-reactive fixed the serializer but not `itemSelected` (defect). **#46 must** cover both (BHV-MI-30).
- **Verify:** Select an untitled shape: `itemSelected.title === ''`.
- **Refs:** TY-MapItemData, EV-itemSelected

### BHV-HI-10 — Only the host's destroy disposes the bridge
- **Rule:** See BHV-TX-10.
- **TAKX:** atak-reactive's defect (a renderer crash disposed the bridge and wiped the plugin's items) doesn't apply:
  JavaFX has no separate renderer process.
- **Verify:** As BHV-TX-10.
- **Refs:** JM-addMarker, JM-addShape

### BHV-HI-11 — Native geometry edits reach JS as updates
- **Rule:** While the stream runs, a vertex or geometry change to any shape, made in TAKX's own tools or through
  `updateShape`, is an `updated` entry with the full geometry. Listeners attach on start and on add, and detach on
  removal and stop.
- **TAKX:** as atak-reactive, on TAKX's shape listeners (#48); routes are deferred.
- **Verify:** Create a polygon through the bridge, drag a vertex in TAKX: `useMapItem(uid).points` follows.
- **Refs:** JM-addShape, JM-updateShape, EV-mapItemsChanged

### BHV-HI-12 — Preferences are read by stored type and reported as strings
- **Rule:** See BHV-HO-37: one converter for `getPreference`, `usePreference` and `preferenceChanged`.
- **TAKX:** as atak-reactive.
- **Verify:** Write boolean, int, long, float and string-set values through TAKX's API: each reads back as its string.
- **Refs:** JM-getPreference, EV-preferenceChanged

### BHV-HI-13 — "Absent" is the literal string `'null'`
- **Rule:** See BHV-TX-01.
- **TAKX:** as atak-reactive.
- **Verify:** `window._takx.getPreference('definitely-unset')` is exactly `'null'`.
- **Refs:** JM-getPreference, JM-getItemMeta, JM-getSelfLocation, JM-getMapCenter

### BHV-HI-14 — Every event payload is encoder-built and safe in a script
- **Rule:** See BHV-TX-03, for every event.
- **TAKX:** atak-reactive defect (only `preferenceChanged`). Fixed in transport by `9-event-global-name.md`; #44's
  encoder applies BHV-TX-03.
- **Verify:** A preference value `a"b\c<U+2028>d</script>'); alert(1);//` arrives byte for byte, nothing runs.
- **Refs:** EV-preferenceChanged, EV-cotReceived, EV-mapItemsChanged, EV-itemSelected

### BHV-HI-15 — Every batched stream has a latency bound
- **Rule:** See BHV-TX-09, for every batched stream: map items, CoT, self location.
- **TAKX:** atak-reactive defect for CoT (debounce only). Fixed by `27-shapes-and-cot-port.md`. The contacts and
  geofence halves are deferred.
- **Verify:** 50 CoT events/s for 5 s: `cotReceived` at least once per deadline.
- **Refs:** EV-cotReceived, EV-mapItemsChanged, EV-selfLocationChanged

### BHV-HI-23 — Listener registration is idempotent and removed from the instance it was registered on
- **Rule:** See BHV-HO-10. One preference listener per bridge; services that aren't ready are looked up again on the
  next attach; each listener is removed from the exact object it was added to.
- **TAKX:** as atak-reactive, on TAKX's services.
- **Verify:** Attach twice, detach once, attach: each event delivered once.
- **Refs:** EV-preferenceChanged, EV-mapClick

### BHV-HI-24 — Detaching pauses the panel; only the host destroys it
- **Rule:** Taking the panel off screen pauses it (events dropped, `dropDownVisible false`); it is never destroyed
  by TAKX moving it. `ReactivePanel.destroy()` is the host's, idempotent. A host pause is separate from a detach.
- **TAKX:** done in Phase 1 (#8, `8-panel-lifecycle.md`).
- **Verify:** `scripts/takx-session.sh --checks phase1` (`lifecycle-*`).
- **Refs:** EV-dropDownVisible

### BHV-HI-25 — A host pause before the first show holds
- **Rule:** A `ReactivePanel.pause()` before the panel is first shown holds until `resume()`.
- **TAKX:** the TAKX form of atak-reactive's early-resume replay (`8-panel-lifecycle.md`).
- **Verify:** Runtime JUnit.
- **Refs:** EV-dropDownVisible

### BHV-HI-26 — A read right after a write sees the write
- **Rule:** See BHV-TX-04 (read-your-writes through EDT FIFO), for every write/read pair: `setItemMeta*` →
  `getItemMeta`, `setPreference` → `getPreference`, `addMarker` → `getPluginMarkers`, `addShape` → `getPluginShapes`.
- **TAKX:** atak-reactive's clause was about drop-down size (deferred); its drift (`setItemMeta` then `getItemMeta`
  read the old value, rixau/atak-reactive#13/#52) is a defect. **#46 must** meet this rule.
- **Verify:** `setItemMeta(uid,'k','v'); getItemMeta(uid,'k')` in one task → `'v'`.
- **Refs:** JM-setItemMeta, JM-getItemMeta, JM-setPreference, JM-getPreference

### BHV-HI-28 — The bridge reports its real version; the SDK doesn't latch on the mock
- **Rule:** See BHV-HO-12 and BHV-HO-14.
- **TAKX:** done in #9.
- **Verify:** `__tests__/version.test.ts`.
- **Refs:** JM-getBridgeVersion, JM-getBridgeTakxVersion

### BHV-HI-32 — Custom bridge names don't collide
- **Rule:** Custom bridges take explicit names; duplicates and the runtime's reserved names are refused.
- **TAKX:** atak-reactive's known gap, fixed in Phase 1 (`10-custom-bridge-names.md`).
- **Verify:** `--checks phase1` `bridge-names-refused`.
- **Refs:** JM-getBridgeVersion

### BHV-HI-42 — Every declared event has a producer, checked both ways
- **Rule:** The set of names in `AtakEventMap` (plus `__takxHostEvent`) equals the set of events the Java bridge
  emits. Checked in CI: this spec's coverage test (`sdk/src/__tests__/spec.test.ts`) ties `bridge.ts`/`events.ts` to
  the contract, and #44's JUnit contract test ties the contract's names to `TakxBridge`.
- **TAKX:** as atak-reactive (its `eventContract.test.ts`).
- **Verify:** Remove an event's contract entry: `npm test` fails naming it.
- **Refs:** EV-mapItemsChanged

### BHV-HI-43 — The build stamps the bridge with its version and TAKX version
- **Rule:** The bridge's version comes from `version.txt`, its TAKX version from the platform jar it was compiled
  against; CI checks both in the built jars.
- **TAKX:** done in #9.
- **Verify:** CI's version-stamp checks.
- **Refs:** JM-getBridgeVersion, JM-getBridgeTakxVersion

## Not in 0.1.0

| Clause | Title | Status |
|---|---|---|
| BHV-HI-08 | The radial menu is observed and never intercepted | Deferred: radial menu |
| BHV-HI-09 | No "radial button clicked" event | Deferred: radial menu; its intent half is Android-only |
| BHV-HI-16 | Back goes back within the page first | Android-only (no back button); its `closeDropdown` half is BHV-HO-21 |
| BHV-HI-17 | The back-handler flag is pushed by JS | Android-only |
| BHV-HI-18 | Back handlers ranked by first render | Android-only |
| BHV-HI-19 | Placeholder history cleared at commit | Android-only |
| BHV-HI-20 | A hidden embedded view never swallows back | Android-only; its "optional `closeDropdown`" half is `29-panel-hooks.md` |
| BHV-HI-21 | The host survives renderer death | Not applicable: no renderer process |
| BHV-HI-22 | Panel-open work queued behind the host's open | Replaced: a TAKX page isn't reloaded on show (`8-panel-lifecycle.md`) |
| BHV-HI-27 | Nav-bar visibility | Android-only |
| BHV-HI-29 | Dev reconnect | Phase 4 (CLI `dev`) |
| BHV-HI-30 | Dev mode follows the build type | Phase 4; release/dev split done in `7-release-build.md` |
| BHV-HI-31 | Events while detached are queued | Replaced by BHV-TX-07 (drop and re-sync) |
| BHV-HI-33 | `init --dry-run` | Phase 4 (CLI) |
| BHV-HI-34 | Preflight device transports | Phase 4 (CLI) |
| BHV-HI-35 | Dev port reservation | Phase 4 (CLI) |
| BHV-HI-36 | Dev cleanup | Phase 4 (CLI) |
| BHV-HI-37 | Install picks the newest APK | Not applicable (no APK); Phase 4 installs jars |
| BHV-HI-38 | `init` protects credentials, upgrades in place | Phase 4 (CLI) |
| BHV-HI-39 | The CLI states its version | Phase 4 (CLI) |
| BHV-HI-40 | `init` warns about template classes | Phase 4 (CLI) |
| BHV-HI-41 | Release build checked for web assets | Phase 4 (CLI) |
