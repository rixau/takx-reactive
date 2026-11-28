# The Test page: ported for 0.1.0 features only, skips until Phase 3, a required-pass floor, and a typed-preference fixture

**Decision:**

**1. Scope.** The example's Test page (`example/web/src/pages/TestPage.tsx`, checks in `example/web/src/checks/testPage.ts`, set `test-page`) ports atak-reactive's `IntegrationTest.tsx` and `preferenceTypes.ts` for every 0.1.0 feature (`25-sdk-port-scope.md`): self location and map centre (plus `panTo`), markers, the map item stream (`useMapItems`, `useMapItem`, `usePluginMarkers`), metadata (string, double, bool), icons, map groups, shapes (polygon, circle, ellipse, rectangle), CoT send and receive, preferences (with the type, hostile-string and injection cases), coordinates and distance, `useDropdownVisible`, `closeDropdown` (presence only), events and the host event bus. 74 checks.
- **Not ported:** routes and navigation, contacts, chat and geofences (deferred), and `sendBroadcast`/intents, drop-down sizing, nav visibility and the back handler (Android-only or deferred).
- **Added beyond atak-reactive:** `panTo`, map group create/remove, ellipse and rectangle, `setMarkerIcon`, typed item metadata, the host event bus (#30) and pure-TS input checks (polar MGRS, invalid MGRS, lat 91).

**2. Skip until Phase 3, automatically.** Each check establishes its bridge methods with `isSupported(method)` before asserting on anything (`25-missing-bridge-methods.md` rule 5), and a plain call that throws `BridgeMethodMissingError`/`BridgeNotReadyError` is turned into a skip. The reason is always `bridge has no <method> (Phase 3)` (or the not-ready message). A check that needs an earlier one's result skips with `needs <id>, which skipped|failed: <its reason>`. Nothing lists methods per phase: when a Phase 3 ticket adds a method to `TakxBridge`, its checks run with no edit to the page. Against the SDK's mock (a browser), checks that would observe an effect the stateless mock can't model skip with `the mock bridge doesn't model ...`; calls still run.

**3. A skip never stands in for a pass.** `HeadlessChecks` records every Test page check as `test-page:<id>` with the page's own status, then `test-page-ran` (`TestPageVerdict`), which fails if:
- the page reported nothing, or a planned check never reported;
- any of 13 checks that work on any TAKX (pure TypeScript, core bridge, `window._takxPanel`: `TEST_PAGE_REQUIRED_PASSES`) didn't pass;
- a skip has no reason;
- a skip says `bridge has no X` while the page's `window._takx` class has a public method `X` (a skip hiding a real method).
`takx-session.sh`'s rule already counts skips as non-passes; this floor stops a broken page from passing on skips plus the Java checks.

**3a. Ground truth, never a stub's or a fallback's value** (review round 1). A check may only pass on a value a do-nothing bridge couldn't produce:
- *Write then read a unique value*: markers, metadata, groups, shapes, preferences, host events, `usePreference` (nonce values; reads that could match a fallback, like an absent preference reading `null`, require a real write to have read back first).
- *Java's own reading of TAKX*, sent in `run-checks`' `expect` with `headless: "true"`, from **`TakxTruth`**: a class built from the program environment only, with no bridge, panel or `ExamplePlugin.currentBridge`. **Phase 3 implementers must source truth from TAKX's own APIs, never from the bridge under test** (copying the bridge's answer makes a do-nothing bridge pass; the stub proof below catches it). Keys: `selfLocation`, `mapCenter`, `mapGroups` (root names, '|'-joined), `coordinateFormat`. Empty in Phase 2. In a headless session, a check whose method exists but whose key `TakxTruth` didn't send **fails** ("Java sent no expected ..."). So the Phase 3 location/camera, map groups and coordinate format tickets each add their key to `TakxTruth.read`, and:
  - **Self location:** a session's ProjectData has no fix, so `TakxTruth.prepare` must set a known self position through TAKX's API before the run. A null fix **fails**, it doesn't skip.
  - **Coordinate format:** `prepare` sets TAKX's format to something other than `dd` (the SDK's fallback); `dd` fails.
  - Empty root groups fail (the hooks' fallback).
  - Run from the page's button (no Java) these checks skip; in a browser too.
- *No permanent skips once a method exists:* in a headless TAKX run the verdict accepts a skip only for a missing method (`bridge has no X`/`example bridge has no X`, with X really absent) or a `needs <id>` chain. Any other reason fails `test-page-ran`.
- *`useDropdownVisible`*: the probe must match the real `_takxPanel.isVisible()`, and a fresh mount with a stand-in `_takxPanel` reporting `false` must seed `false` (not the `true` fallback) and then follow `dropDownVisible` both ways; the real state is re-emitted afterwards.
- **Proof:** `test-page-stub-bridge` runs the Test page on a second panel whose bridge is `StubFeatureBridge`: every `NativeBridge` method, reads returning plausible non-fallback constants (self `{1,2}`, centre `{3,4}`, group `StubGroup`, format `utm`, an item, preference and metadata values), writes returning `true` and doing nothing. Every check must then fail or skip, except an allowlist (`HeadlessChecks.STUB_MAY_PASS`: the 13 required checks; write acceptance `add-*`, `update-*`, `remove-*`, `set-preference`, `remove-preference`, `send-cot-internal`; `get-managed-uids`, `preferences-start-clean`, `close-dropdown-available`). A skip for a method the stub lacks also fails it, so the stub has to keep up with the page. Titles, metadata and preference values are unique per run (nonces), so no constant can match them. Mutation evidence: with `TakxTruth.read` returning the stub's own constants (truth copied from the bridge), the session failed: `test-page-stub-bridge` reported 7 checks passing against the stub.
- `cleanup` fails on any non-bridge error, a removal returning `false`, or anything this run made still readable afterwards. `preference-typed-write` needs all 5 events. The typed-preference skip reads `example bridge has no writeTypedPreferences (Phase 3)`, which the verdict checks against `ExampleChecksBridge`'s methods.

**4. #80 and #13 fixed by construction.** No step is driven by an effect keyed on a ref: the checks are one ordered async sequence in the runner, and the hooks run in a hidden probe root (`checks/hookProbe.tsx`) whose inputs are state (`useSyncExternalStore`) and whose committed values the checks read. No fixed sleeps: every effect of a write is awaited with `waitFor(condition, deadline)`, since writes are accepted, not applied (`0000-write-contract-sync.md`). Each check also has the runner's per-check deadline.

**5. Typed preferences need a native writer; contract for Phase 3.** atak-reactive's type cases depend on `PrefTestReceiver`, which writes booleans, numbers and string sets natively. Its TAKX counterpart is a method on the example's checks bridge, `window.exampleChecks.writeTypedPreferences(op)`: `op = 'write'` stores `test.reactive.typed.{bool,int,long,float,set}` as `true`, `42`, `9000000000`, `1.5` and the set `["a"]`, typed, in the store the preference bridge reads; `'clear'` removes them. The Phase 3 preferences ticket adds it in `ExampleChecksBridge`; until then those checks skip with `example bridge has no writeTypedPreferences (Phase 3)` (after `bridge has no getPreference` in Phase 2).

**6. CoT receive** is checked two ways: the internally dispatched event shows up in `useCotStream` (`cot-stream-receives`) and as a map item (`cot-internal-on-map`). If TAKX's CoT stream doesn't loop internal dispatches back, the Phase 3 CoT ticket changes `cot-stream-receives` to inject the event from Java and records it.

**Context:** #32; `25-missing-bridge-methods.md` (rule 5, and the review comment on #32); rixau/atak-reactive#80 and #13.

**Options considered:**
- *Port atak-reactive's effect-chained phases with state instead of refs* (#80's proposed fix). Rejected: still couples every step to React renders; the runner's sequence plus a probe is simpler and lets checks run headlessly whatever page is shown.
- *Count only `fail` against the run.* Rejected: a page that throws early and skips the rest would pass.
- *Make the mock stateful so stream checks pass in a browser.* Not here: it is SDK behaviour, outside this ticket's files.
- *Write typed preferences through the host event bus to a Java listener.* Possible in Phase 3, but the bus is not there yet and the checks bridge already exists for test fixtures.

**Consequences:**
- A Phase 2 run on TAKX: 13 Test page passes, 61 skips, 0 fails, plus `test-page-ran` and `test-page-stub-bridge` (about 80 s, mostly the stub run's 8 s waits). Each Phase 3 feature turns its skips into passes (or real failures).
- The page's skip wording (`need`/`check` in `testPage.ts`) and `TestPageVerdict.MISSING_METHOD` must change together.
- `test-page` runs inside `all` (after `phase1`'s checks), adding about 1 s in Phase 2; more once checks wait on real effects.

**Made by:** implementer agent, #32.
