# Calls the bridge can't answer: `BridgeUnavailableError`, no silent mock inside TAKX, and the hook/store rule

**Decision:**

**1. Every call goes through one helper.** SDK code calls the bridge with `callBridge(method, ...args)` (or `callBridgeOr`, rule 4) in `sdk/src/bridge/native.ts`, never `getBridge().method()` or `window._takx?.method()`. It throws a `BridgeUnavailableError` (with `.method`) of one of two kinds:
- **`BridgeMethodMissingError`** (`.bridgeVersion`): the injected `window._takx` has no such method. The message is `[takx-reactive] bridge has no <method> (bridge version <v>, SDK <v>). ...`. Before Phase 3 this is every feature method on TAKX.
- **`BridgeNotReadyError`**: the page is inside TAKX and `window._takx` isn't injected yet. The runtime injects it after the page's load event and then dispatches `takxready`, so a large bundle can start first. The message is `[takx-reactive] bridge not ready: <method> was called before TAKX injected window._takx. Call it after the takxready event ...`.

All three classes, and the probe `isSupported` (rule 5), are exported (TAKX-only additions), so a page or the Test page (#32) can tell "not available here" from a real failure. `callBridge`, `callBridgeOr`, `onBridgeReady` and `getBridge` stay internal. They live in `bridge/native.ts`, which the barrel doesn't re-export. `core.ts` is re-exported with `export *`, so it only re-exports the error classes.

**2. The mock is used only outside any host, never as a fallback inside TAKX.** The page counts as inside TAKX in either of two cases:
- **Primary signal:** the user agent carries the runtime's own token, `TakxReactive/<runtime version>`. `ReactivePanel` appends it with `WebEngine.setUserAgent` before the first load, so it is there before any page script runs, for the bundle and for a dev server alike.
- **Secondary signal:** the user agent names `JavaFX/`. This catches JavaFX WebViews without the token, which then fail loudly instead of silently.

Outside TAKX (a browser during development, jsdom in tests) the mock answers every call, as in atak-reactive. Inside TAKX before injection, feature calls throw `BridgeNotReadyError`. They never read fake data or write preferences to `localStorage`.

**Safety net:** if the host check ever misses, the mock records which feature methods it answered. If `takxready` arrives later, the page was in TAKX after all, and the SDK logs one `console.error` naming those methods and the user agent.

Writes aren't queued until `takxready`. The write contract (`0000-write-contract-sync.md`) returns a uid or `'true'` synchronously, and a queued write would have to invent one. `getVersionInfo()` still answers before injection (`native: false`, the mock's `mock` versions), because it only reports versions. `on`/`off` keep #9's replay on `takxready`.

Evidence:
- Runtime: `ReactivePanelFxTest.userAgentCarriesTheRuntimeToken` checks the token as the page's module first sees it.
- TAKX: the `phase1` page check `user-agent-token` passed through `scripts/takx-session.sh` with `... JavaFX/21 Safari/619.1 TakxReactive/0.1.0`.
- SDK: `bridgeCall.test.ts` covers the token without JavaFX, and the `console.error` at `takxready`.

**3. The mock stays in the bundle.** The choice is made at run time: the same production build runs in a browser (`vite preview`, a page opened outside TAKX) and in TAKX. The sync API rules out loading it lazily. It costs about 3.2 KB minified, 1.1 KB gzipped.

**4. Rule for hooks and stores (#26–#30 follow it).**
- A hook or store **never throws a bridge error** from render, an effect, a subscription or a store callback. In React 19 a throw there unmounts the whole root and blanks the panel. The review reproduced this with a render-time read and an effect-time stream start.
- They call `callBridgeOr(fallback, method, ...args)`. On a `BridgeUnavailableError` it returns `fallback`, the hook's empty value (`null`, `[]`, `'null'`, `undefined`), and logs one `console.warn` per method and cause. Other errors still throw.
- Hook return types don't change: no `error` field, so signatures still match atak-reactive's. A page that needs to know whether a feature works calls `isSupported(method)`, or calls the plain function and catches the error (rule 5).
- A hook that reads from the bridge on mount also re-reads on `takxready` (`onBridgeReady(fn)`). A store that starts a native stream (`startMapItemStream`, `startCotStream`) starts it through `callBridgeOr` and starts it again on `takxready` while it has subscribers. In TAKX this covers both "not injected yet" and "re-injected after a reload".
- **Plain exported functions** (`getSelfLocation`, `addMarker`, ...) use `callBridge` and **do throw**. This matches atak-reactive, where they throw on a bad bridge too, and gives #32 its skip reason.

`__tests__/hookRule.test.tsx` covers the rule. A hook written in the `usePreference`/`useMapItems` pattern runs against a core-only bridge and the root stays mounted, with one warning per method. Inside TAKX before injection it renders empty, then re-reads on `takxready`. Non-bridge errors still throw. `__tests__/bridgeCall.test.ts` covers the not-ready case: no mock answer, no `localStorage` write.

**5. Rule for checks (Test page #32 and any hook check).** A hook against a missing method returns exactly what a working, empty feature returns (`[]`, `null`). So a check that only asserts on a hook's value could pass where it should skip. Every check that asserts on a hook's value **first probes the hook's bridge method**, and on a miss **skips with the reason**. It never passes or fails on the hook's empty value.
- **Probe without side effects:** `isSupported(method)` (exported; a `NativeBridge` method name). It reports whether a call would reach a bridge that implements it, and never calls the method. It is false inside TAKX before injection, true outside any host (the mock has every method). When false, skip with `bridge has no <method>`. Alternatively, call the hook's plain read function (`getMapGroups()`, `getSelfLocation()`, `getCoordinateFormat()`) and skip on `BridgeUnavailableError` with `e.message`. Don't probe with writes.
- **Named for #32:** atak-reactive's `useMapGroups returns array` (`Array.isArray(groups)`) probes `getMapGroups`. `useSelfLocation no crash` (`pass: true`) probes `getSelfLocation`. `useCoordinateFormat` (`coordFormat.length > 0`) probes `getCoordinateFormat`. Without the probe, all three pass on a Phase 2 TAKX.
- **For #28:** `useCoordinateFormat`'s fallback is whatever #28 documents as the default when the bridge lacks `getCoordinateFormat`. Checks must not use the value to tell "supported" from "missing"; they use the probe.

**How Phase 3 retires the missing-method case:** each Phase 3 feature adds its methods to the Java `TakxBridge`. When the last one lands, Phase 3's method/event contract test checks that `TakxBridge` has every `NativeBridge` method. From then on `BridgeMethodMissingError` only fires for a plugin whose bridge is older than its SDK, which the version check also warns about. The helper and the hook rule stay. `BridgeNotReadyError` is permanent, because the injection timing is how the runtime works.

**Context:** #25 and review round 1 on PR #33. Phase 2 ports the SDK before Phase 3 adds the bridge methods (#1). In #32, a check skips with `bridge has no <method>` instead of failing. On Android `_atak` exists before page scripts run; in TAKX `_takx` doesn't (`9-event-global-name.md`, `8-panel-lifecycle.md`).

**Options considered:**
- *Mock whenever `window._takx` is missing* (the first version of this PR, and atak-reactive's behaviour). Rejected in review: inside TAKX, early reads return a fake Washington DC fix and writes go to `localStorage` with no error, and #32's checks could pass against the mock.
- *Queue calls until `takxready`.* Rejected: reads are synchronous and need an answer now, and a queued write would have to invent a uid or `'true'`.
- *Host detection by WebKit's `JavaFX/` token alone* (round 1). Rejected in review round 2: the project doesn't control that string, and a miss would bring back silent mock answers. The runtime's own token is primary, and the safety net reports any miss.
- *An explicit `useMock()` switch.* Not needed: "outside any host" is detectable, and atak-reactive users expect the mock in a plain browser without opting in. It can be added later if a JavaFX page outside TAKX ever needs the mock.
- *Hooks throw and pages use error boundaries.* Rejected: one unsupported hook would blank a whole panel, and #32 plans no boundaries.
- *Hooks return an `error`/`unsupported` state.* Rejected: it changes every hook's signature away from atak-reactive's.
- *Optional methods in `NativeBridge` with `?.` at each call.* Rejected: these fail silently, and a missing feature looks like a failed write.
- *A `Proxy` around `window._takx`.* Rejected: JavaFX `JSObject`s can't be wrapped reliably.

**Consequences:**
- The parity allowlist lists `BridgeUnavailableError`, `BridgeNotReadyError`, `BridgeMethodMissingError` and `isSupported` as `takx-only`. It also lists a `behaviour` entry: inside TAKX, calls before `takxready` throw instead of using the mock, and hooks return empty values instead of throwing.
- The runtime changes the WebView user agent of every panel (`ReactivePanel.USER_AGENT_TOKEN`). Sites the page fetches see it too. They're same-origin only (`7-navigation-lock.md`, `7-csp.md`).
- Page code that calls plain functions during its first render must wait for `takxready`/`isNative()`, or use the hooks.
- #26/#27's stores must not port atak-reactive's `window._atak?.startMapItemStream()` literally. Ported as `window._takx?.…`, that throws a `TypeError` on today's TAKX.

**Made by:** implementer agent, #25 (revised after review rounds 1 and 2).
