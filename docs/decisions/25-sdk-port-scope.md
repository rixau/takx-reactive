# What the 0.1.0 SDK ports from `@atak-reactive/sdk@0.5.1`, drops and defers

**Decision:** every one of the 136 exports of `@atak-reactive/sdk@0.5.1` (the published `latest`; its `sdk/` is identical to the local 0.5.0 checkout apart from the version) is in exactly one of the four groups below. Later Phase 2 tickets port the first two groups; the parity allowlist (#31) records the last two.

- **Deferred features are not exported in 0.1.0**, rather than exported and throwing. Their types are not ported either.
- **Map groups are kept** (ported, Phase 3 bridge methods). #1's out-of-MVP "groups" is read as TAK team/server groups, which belong with chat and contacts.
- **`setDropdownSize`, `getDropdownSize`, `useDropdownSize` and `DropdownDimension` are dropped** as ATAK-only, with the `dropDownSizeChanged` event.
- **`window._takx` is the only bridge global the SDK reads.** Nothing in `sdk/src` references `window._atak`; a test (`__tests__/globals.test.ts`) fails if anything does.

### 1. Ported, bridge method in Phase 3 (71)
Each calls a `NativeBridge` method that TAKX's bridge doesn't have until Phase 3 (`sdk/src/types/bridge.ts`, split by Phase 3 section). Until then the call fails with `BridgeMethodMissingError` on a real TAKX and works against the mock (`25-missing-bridge-methods.md`).

| Area (Phase 3 section) | Functions, stores, hooks | Types | Ticket |
|---|---|---|---|
| Location and camera | `getSelfLocation`, `getMapCenter`, `panTo`, `useSelfLocation` | `GeoPoint`, `SelfLocation` | #26 |
| Map items and markers: markers | `addMarker`, `updateMarker`, `removeMarker`, `getManagedUids`, `setMarkerIcon` | `MarkerOptions`, `MarkerUpdateOptions`, `MarkerIconOptions` | #26 |
| Map items and markers: items | `getMapItemsSnapshot`, `getMapItem`, `getPluginMarkers`, `startMapItemStream`, `stopMapItemStream`, `setItemMeta`, `setItemMetaDouble`, `setItemMetaBool`, `getItemMeta`, `mapItemStore`, `matchesFilter`, `useMapItems`, `useMapItem`, `usePluginMarkers` | `MapItemData`, `MapItemFilter`, `MapItemsChangedEvent` | #26 |
| Map items and markers: map groups | `getMapGroups`, `createMapGroup`, `removeMapGroup`, `setGroupVisible`, `useMapGroups` | `MapGroupData` | #26 |
| Preferences | `getPreference`, `setPreference`, `removePreference`, `usePreference` | | #26 |
| Events (Phase 3 producers) | `useMapEvent`, `useAtakEvent` | `MapClickEvent`, `ItemSelectedEvent`, `AtakEventMap`, `AtakEventName` | #26 (#25 for the types) |
| Shapes | `addShape`, `addCircle`, `addEllipse`, `addRectangle`, `updateShape`, `removeShape`, `getManagedShapeUids`, `getPluginShapes` | `ShapeOptions`, `CircleOptions`, `EllipseOptions`, `RectangleOptions`, `ShapeUpdateOptions` | #27 |
| CoT send and receive | `sendCot`, `sendCotToContacts`, `cotStore`, `useCotStream`, `useCotEvent` | `CotEventData`, `CotDispatchTarget` | #27 |
| Core host functions: coordinate display preference | `getCoordinateFormat`, `useCoordinateFormat` | `CoordinateFormat` | #28 |
| Core host functions: panel | `closeDropdown` | | #29 |

`sendCotToContacts` takes contact uids and needs no contacts store, so it is listed as ported; #27 makes the final call. `MapItemData` keeps its optional route fields (`routeMethod`, `routeDirection`, `routeType`): routes drawn in TAKX itself can still appear in the item stream, and the type keeps atak-reactive's shape.

### 2. Ported, pure TypeScript or already working (11)
No Phase 3 bridge method: `toMGRS`, `toUTM`, `fromMGRS`, `fromUTM`, `distanceTo`, `formatCoordinate` (#28, roadmap "UTM and distance in pure TypeScript"; `formatCoordinate` still reads the display preference through `getCoordinateFormat`). Already work against today's bridge: `SDK_VERSION`, `isNative` (#9), `on`, `off` (#9; typed here, `25-event-map-and-on-off.md`), `useDropdownVisible` (#29, from `window._takxPanel` and `dropDownVisible`, #8). `CoordinateFormat` is counted in group 1.

### 3. Dropped, Android/ATAK-only (16 exports)
Not exported; allowlisted as `android-only`.
- **Intents:** `registerAction`, `unregisterAction`, `sendBroadcast`, `useIntent`, `useIntentCallback`, `IntentData`. Replaced by the host event bus (#30), a TAKX-only addition.
- **Back button:** `useBackHandler` (and the internal bridge method `setBackHandlerEnabled`). TAKX has no back button.
- **Nav buttons:** `setNavVisible`, `getNavVisible`, `useNavVisible`. ATAK's toolbar buttons over the drop-down.
- **Radial menu:** `useRadialMenu`, `RadialMenuEvent`. ATAK's radial menu on a map item.
- **Drop-down sizing:** `setDropdownSize`, `getDropdownSize`, `useDropdownSize`, `DropdownDimension` (see below).
- **Events** (members of `AtakEventMap`, not exports): `intentReceived`, `backPressed`, `navVisible`, `radialMenuChanged`, `dropDownSizeChanged`, and `dropDownClose` (ATAK's drop-down closing; in TAKX only the host destroys a panel, and leaving the screen is `dropDownVisible false`, `8-panel-lifecycle.md`).
- **Bridge:** `getBridgeAtakVersion` (internal) is replaced by `getBridgeTakxVersion` (`9-bridge-host-versions.md`).

### 4. Deferred, out of MVP (#1 "Out of MVP") (38 exports)
Not exported in 0.1.0; allowlisted as `deferred`. No types, mocks, bridge methods or events.
- **Routes and navigation (18):** `addRoute`, `updateRoute`, `addWaypoint`, `removeWaypoint`, `removeRoute`, `startNavigation`, `stopNavigation`, `getManagedRouteUids`, `getPluginRoutes`, `getNavigationState`, `onNavigationStateChanged`, `useNavigationState`, `RouteOptions`, `RouteUpdateOptions`, `WaypointOptions`, `NavigationState`, `RouteMethod`, `RouteDirection`. Event `navigationStateChanged`.
- **Geofences (6):** `createGeofence`, `removeGeofence`, `dismissGeofenceAlert`, `useGeofenceAlerts`, `GeofenceAlertData`, `GeofenceOptions`. Event `geofenceAlert`.
- **Chat (8):** `sendMessage`, `openConversation`, `getChatHistory`, `getConversations`, `chatStore`, `useChat`, `ChatMessageData`, `ConversationInfo`. Event `chatMessage`.
- **Contacts (6):** `contactStore`, `matchesContactFilter`, `useContacts`, `useContact`, `ContactData`, `ContactFilter`. Event `contactsChanged`.

71 + 11 + 16 + 38 = 136: each export is in exactly one group (checked against `dist/index.d.ts` of 0.5.1 when this file was written; #31's parity check enforces it from then on).

### TAKX-only additions so far
`getVersionInfo`, `VersionInfo` (#9), `BridgeMethodMissingError` (`25-missing-bridge-methods.md`), the custom-name overloads of `on`/`off` (`25-event-map-and-on-off.md`). #30 adds the host event bus.

**Context:** #25; roadmap #1 Phase 2 and "Out of MVP" (routes and navigation, geofences, chat, contacts, groups); `0000-sdk-lives-in-takx-reactive.md` ("Android-only exports are removed, not stubbed").

**Options considered:**
- *Deferred features exported and throwing* (`not supported in 0.1.0`). Rejected: code using them would compile and fail at run time, the parity check would show no difference for features that don't work, and every stub is API we'd have to keep. Leaving them out makes a port fail at compile time, with the allowlist saying why. Adding them later is non-breaking.
- *Deferred features exported with their types only* (so shared type imports compile). Rejected: half an API; a later port can add types and functions together.
- *Map groups deferred.* Rejected: `MapItemData.group` and `MapItemFilter.group` are core to map items, and TAKX has a matching concept: the Explorer's user groups (`gov.takx.api.explorer.IUserExplorableGroup`, with a full path and display name), the counterpart of ATAK's map group tree. TAK team/server groups (`gov.tak.api.comms.takserver.IGroupManager`, `GroupContact`) are the "groups" that sit with chat and contacts. **Fallback:** if Phase 3 can't map `createMapGroup`/`removeMapGroup`/`setGroupVisible` onto explorer groups, they move to `deferred` in the allowlist then.
- *Drop-down sizing kept*, mapped to the dock's size. Rejected for 0.1.0: ATAK's sizes are screen fractions of a slide-in drop-down (`third`/`half`/`full`); a TAKX panel's size belongs to the dock and the user (pinned, flap, pop-out), and `IUISpaceManager` has no fraction API. A page that needs its own size can measure itself (`ResizeObserver`). A TAKX panel-size API can be added later as a TAKX-only addition. Classed as `android-only` (ATAK UI), not `deferred`, because nothing is planned.
- *Event map renamed* (`TakxEventMap`): see `25-event-map-and-on-off.md`.

**Consequences:**
- The public API is smaller than atak-reactive's: 54 of its 136 exports aren't in 0.1.0. Plugin code using routes, geofences, chat, contacts, intents, back button, nav buttons, radial menu or drop-down sizing won't compile against `@takx-reactive/sdk` until it drops those calls (or until a later release adds the deferred ones). This changes what "same API" means in #1 and needs the owner's review.
- Phase 3 implements only group 1's bridge methods; #28 removes the conversion methods from the Phase 3 list.
- Reversible: adding a deferred feature later is additive.

**Made by:** implementer agent, #25 (planner's recommendation for deferred features; map groups and drop-down sizing decided here). Flagged for the owner's review.
