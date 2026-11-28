# Core, map items, markers and preferences: where the port behaves differently from atak-reactive

**Decision:** #26 ports `getSelfLocation`, `getMapCenter`, `panTo`, the marker and preference functions, the map item, metadata, icon and map group functions, `mapItemStore`/`matchesFilter` and their hooks with `@atak-reactive/sdk@0.5.1`'s names and signatures. No signature differs. Five behaviours differ: 1–3 apply `25-missing-bridge-methods.md`, 4–5 came from review round 1 on PR #34.

1. **`mapItemStore` catches up on `takxready`.** While it has subscribers, each `takxready` re-seeds from `getMapItemsSnapshot`, sends `startMapItemStream` again, and notifies item and structural subscribers. `events.ts` already replays the `mapItemsChanged` subscription, but not the stream start, which is a separate bridge call. atak-reactive's store called `window._atak?.startMapItemStream()` once and never again. Seed, start and stop go through `callBridgeOr` (empty snapshot, no stream when the bridge can't answer).
2. **`usePreference`'s setter is optimistic only when the write can reach a bridge** (`isSupported('setPreference')`). Otherwise it logs the one warning and leaves the value unchanged, instead of showing a value nothing stored (atak-reactive always set it, and would throw a `TypeError` from the bridge call). The setter never throws a bridge error.
3. **`removeMarker` calls the bridge before forgetting the uid**, so a call that throws `BridgeUnavailableError` leaves the marker in `getManagedUids()`. On any answer from the bridge (`'true'` or `'false'`) the uid is forgotten, as in atak-reactive.

4. **Re-sync when the panel comes back on screen.** While the panel is off screen (a flap collapsed, a pop-out or re-dock, TAKX's startup docking churn), the runtime drops events instead of queueing them (`8-panel-lifecycle.md`). So `mapItemsChanged`, `preferenceChanged` and `selfLocationChanged` batches can be lost. On `dropDownVisible` `true`, an active `mapItemStore` re-seeds from `getMapItemsSnapshot` and notifies item and structural subscribers. Java's stream keeps running while the panel is paused, so it isn't restarted. `useMapItems`, `useMapItem`, `usePluginMarkers` and `useMapGroups` follow the store, and `usePreference` and `useSelfLocation` re-read (`hooks/resync.ts`). This is the TAKX form of atak-reactive's `bridgeResumed` re-seed (rixau/atak-reactive#88, PR #89), which 0.5.1's `MapItemStore` predates.
   - **Idempotent:** a re-seed replaces the items, so repeated resumes give the same state.
   - **Coalesced:** a `dropDownVisible true` handled in the same task as another seed (a `takxready`, a first subscribe) doesn't seed again.
   - **`takxready` always re-seeds**, because the bridge changed.
5. **Stream first, then snapshot.** The store registers its listener, sends `startMapItemStream`, and only then reads `getMapItemsSnapshot` (on first subscribe, restart and `takxready`). atak-reactive read the snapshot first (spec BHV-MI-19), so a change the EDT applied between the read and the queued start was in neither: for a removal, a ghost item that never goes away. Now the start runs on the EDT before the snapshot read (FIFO). A change after the start is in the stream, and its event reaches the page as a later task than the seed. Events are upserts and idempotent removals, so they apply on top of the snapshot and can't be overwritten by it.

`useSelfLocation`, `usePreference` and `useMapGroups` also re-read on `takxready`. `getMapGroups` lives in `bridge/mapGroups.ts` instead of `mapItems.ts`; both are re-exported from the package root, so importers see no difference.

**Phase 3 bridge methods these exports need** (also listed at the top of `sdk/src/bridge/core.ts`):
- Location and camera: `getSelfLocation`, `getMapCenter`, `panTo`; event `selfLocationChanged`.
- Map items and markers: `addMarker`, `updateMarker`, `removeMarker`, `setMarkerIcon`, `getMapItemsSnapshot`, `getMapItem`, `getPluginMarkers`, `startMapItemStream`, `stopMapItemStream`, `setItemMeta`, `setItemMetaDouble`, `setItemMetaBool`, `getItemMeta`, `getMapGroups`, `createMapGroup`, `removeMapGroup`, `setGroupVisible`; events `mapItemsChanged`, `mapClick`, `mapLongPress`, `itemSelected`.
- Preferences: `getPreference`, `setPreference`, `removePreference`; event `preferenceChanged`.
- Core host functions: nothing beyond #9's `CoreBridge` (`getManagedUids` is SDK-side).
- **Contract (review round 1):** `TakxBridge.pageLoading`, which runs before every injection, resets the map-item stream count and every other refcounted stream count (CoT), as well as the subscriptions it already clears. The store sends `startMapItemStream` again on each `takxready` without a matching stop. A reload would otherwise leak the old page's start, and a re-injection would count twice, so the stream would never stop (BHV-MI-18).
- **Contract:** the map-item stream keeps running while the panel is paused; only `emit()` drops events. The page re-seeds on `dropDownVisible true` (item 4).

**Context:** #26; `25-missing-bridge-methods.md` rule 4; `0000-write-contract-sync.md` (write doc comments say "accepted, not applied").

**Options considered:**
- *Store: rely on `events.ts`'s replay alone.* Rejected: Java would have the `mapItemsChanged` subscription but no running stream, and the store would keep the empty snapshot it seeded before injection.
- *Setter: always optimistic* (atak-reactive). Rejected: on a bridge without `setPreference` the panel would show a value that was never stored, which a Test page check could read as a pass.
- *Re-sync: a new `bridgeResumed` event* (atak-reactive). Rejected: `dropDownVisible true` already marks the resume in TAKX (`8-panel-lifecycle.md`) and arrives after events flow again.
- *Re-sync: leave it as a known gap.* Rejected: removed items would stay listed until every subscriber unmounts.
- *Coalescing by deferring every re-seed to a microtask.* Rejected: `takxready` must re-seed at once, because the bridge changed.
- *Setter: throw.* Rejected by rule 4 (hooks never throw bridge errors), and the setter's `void` return can't report failure anyway.

**Consequences:**
- **Parity allowlist (#31, not on the branch yet):** add `behaviour` entries:
  - `mapItemStore`: restarts and re-seeds on `takxready`; re-seeds on `dropDownVisible true`; starts the stream before the snapshot.
  - `usePreference`, `useSelfLocation`: re-read on `takxready` and `dropDownVisible true`; the setter is optimistic only when supported.
  - `removeMarker`: keeps the uid when the bridge can't answer.

  Signatures match.
- **Each resume costs one snapshot read** per active store (one sync EDT round trip), plus one read for each mounted `usePreference`/`useSelfLocation`/`useMapGroups`. TAKX's startup churn (two resumes) costs two.
- **Phase 3 must implement the `pageLoading` reset.** Without it, native stream counts drift on reload.
- Reversible.

**Made by:** implementer agent, #26.
