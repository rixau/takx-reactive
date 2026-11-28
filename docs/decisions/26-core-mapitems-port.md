# Core, map items, markers and preferences: where the port behaves differently from atak-reactive

**Decision:** #26 ports `getSelfLocation`, `getMapCenter`, `panTo`, the marker and preference functions, the map item, metadata, icon and map group functions, `mapItemStore`/`matchesFilter` and their hooks with `@atak-reactive/sdk@0.5.1`'s names and signatures. No signature differs. Three behaviours differ, all from applying `25-missing-bridge-methods.md`:

1. **`mapItemStore` catches up on `takxready`.** While it has subscribers, each `takxready` re-seeds from `getMapItemsSnapshot`, sends `startMapItemStream` again, and notifies item and structural subscribers. `events.ts` already replays the `mapItemsChanged` subscription, but not the stream start, which is a separate bridge call. atak-reactive's store called `window._atak?.startMapItemStream()` once and never again. Seed, start and stop go through `callBridgeOr` (empty snapshot, no stream when the bridge can't answer).
2. **`usePreference`'s setter is optimistic only when the write can reach a bridge** (`isSupported('setPreference')`). Otherwise it logs the one warning and leaves the value unchanged, instead of showing a value nothing stored (atak-reactive always set it, and would throw a `TypeError` from the bridge call). The setter never throws a bridge error.
3. **`removeMarker` calls the bridge before forgetting the uid**, so a call that throws `BridgeUnavailableError` leaves the marker in `getManagedUids()`. On any answer from the bridge (`'true'` or `'false'`) the uid is forgotten, as in atak-reactive.

`useSelfLocation`, `usePreference` and `useMapGroups` re-read on `takxready`. `getMapGroups` lives in `bridge/mapGroups.ts` instead of `mapItems.ts`; both are re-exported from the package root, so importers see no difference.

**Phase 3 bridge methods these exports need** (also listed at the top of `sdk/src/bridge/core.ts`):
- Location and camera: `getSelfLocation`, `getMapCenter`, `panTo`; event `selfLocationChanged`.
- Map items and markers: `addMarker`, `updateMarker`, `removeMarker`, `setMarkerIcon`, `getMapItemsSnapshot`, `getMapItem`, `getPluginMarkers`, `startMapItemStream`, `stopMapItemStream`, `setItemMeta`, `setItemMetaDouble`, `setItemMetaBool`, `getItemMeta`, `getMapGroups`, `createMapGroup`, `removeMapGroup`, `setGroupVisible`; events `mapItemsChanged`, `mapClick`, `mapLongPress`, `itemSelected`.
- Preferences: `getPreference`, `setPreference`, `removePreference`; event `preferenceChanged`.
- Core host functions: nothing beyond #9's `CoreBridge` (`getManagedUids` is SDK-side).

**Context:** #26; `25-missing-bridge-methods.md` rule 4; `0000-write-contract-sync.md` (write doc comments say "accepted, not applied").

**Options considered:**
- *Store: rely on `events.ts`'s replay alone.* Rejected: Java would have the `mapItemsChanged` subscription but no running stream, and the store would keep the empty snapshot it seeded before injection.
- *Setter: always optimistic* (atak-reactive). Rejected: on a bridge without `setPreference` the panel would show a value that was never stored, which a Test page check could read as a pass.
- *Setter: throw.* Rejected by rule 4 (hooks never throw bridge errors), and the setter's `void` return can't report failure anyway.

**Consequences:** the parity allowlist (#31) gets `behaviour` entries for 1–3; signatures match. Reversible.

**Made by:** implementer agent, #26.
