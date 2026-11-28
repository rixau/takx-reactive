# `useDropdownVisible` starts from the panel's real state; `closeDropdown` is a warn-once no-op without the bridge

**Decision:**

**1. `useDropdownVisible()` reads the panel's state instead of starting at `true`** (intentional difference from `@atak-reactive/sdk@0.5.1`, whose hook is `useState(true)` plus the `dropDownVisible` listener).
- **Seed:** the initial state is `window._takxPanel.isVisible()` (`8-panel-lifecycle.md`). Without `window._takxPanel` (a browser, tests, or TAKX before injection) it is `true`, as in atak-reactive.
- **Re-read after subscribing:** the effect calls `on('dropDownVisible', ...)` and then reads `isVisible()` once more. The seed is read during render, and React can run the effect in a later task, so a `dropDownVisible` sent in between reached no listener. The runtime records `isVisible()` in the same JavaFX task that delivers each event, so after subscribing, the read plus the events that follow give every change.
- **Re-read on every `takxready`:** the runtime injects `_takxPanel` together with `window._takx`, after the load event and often after the first render (`25-missing-bridge-methods.md` rule 4). `events.ts` replays native subscriptions on `takxready` before this listener runs, so the read still follows the subscription. This also covers a page reload.
- A throwing `isVisible()` logs a warning and keeps the current value, so the hook never unmounts the panel.
- Signature unchanged: `() => boolean`.

**2. `closeDropdown()` goes through `callBridgeOr`**: it is a no-op with one `console.warn` when the bridge can't answer (no `closeDropdown` before Phase 3, or `window._takx` not injected yet). This is an exception to rule 4 of `25-missing-bridge-methods.md` ("plain functions throw"). atak-reactive calls it as `closeDropdown?.()` and documents it as a no-op on bridges without it, so ported code calls it without a guard. `isSupported('closeDropdown')` is the probe for #32.
- **Phase 3 bridge method** (already in `25-sdk-port-scope.md` group 1 and in `DropdownBridge` in `sdk/src/types/bridge.ts`): `closeDropdown(): void`, following atak-reactive's BHV-HO-21 ("asynchronous, safe to repeat"):
  - **Asynchronous.** Called on the JavaFX thread, it posts one task to the EDT and returns at once (`0000-write-contract-sync.md`). The EDT never waits on the JavaFX thread.
  - **Checks when the task runs, not when it is called.** The task does nothing unless the bridge is bound to a panel and `!panel.isDestroyed() && panel.isShowing()`. That covers a panel that was built but not docked, one removed from the UI space, one destroyed, and one already hidden or collapsed by the time the task runs.
  - **Then hides it** with `IUISpaceManager.hideComponent(panel)`. `LifecycleChecks.dockStates` is the only evidence so far, on a pinned panel that is showing. The panel then sends `dropDownVisible false` as usual.
  - **Idempotent.** Two calls in a row hide the panel once: the second task finds it no longer showing. It must never call `hideComponent` on a hidden or collapsed panel. `8-panel-lifecycle.md` records that `showComponent` on a collapsed pinned panel re-pins it and churns, so the inverse call can't be assumed to be a no-op.
  - **Popped out** (externalized window): close means hide the externalized window, not re-dock it, so the panel leaves the screen as the user asked. The panel stays registered, and a later `showComponent` brings it back. Phase 3 verifies with `hideComponent` on an externalized panel. If TAKX re-docks it instead, Phase 3 records that and hides it after the re-dock settles, or documents the re-dock.
  - **Never throws into the page.** Exceptions on the EDT are logged.
  - **Phase 3 checks:** `closeDropdown` twice, then one pause and the panel hidden; called while already collapsed, no change and no churn; called after `destroy()` or `removeComponent`, nothing happens and nothing is thrown; called while popped out, the behaviour above.

**3. Not ported**, as `25-sdk-port-scope.md` decided: `setDropdownSize`, `getDropdownSize`, `useDropdownSize` (deferred), and `setNavVisible`, `getNavVisible`, `useNavVisible`, `useBackHandler`, `setBackHandlerEnabled`, `useRadialMenu` (Android-only or deferred). A test checks that the package root doesn't export them.

**Context:** #29; roadmap #1 (comment on seeding `useDropdownVisible`); `8-panel-lifecycle.md`; `25-missing-bridge-methods.md`; `25-sdk-port-scope.md`.

**Options considered:**
- *Start at `true` like atak-reactive.* Rejected: a panel that loads while hidden or paused reports visible until the next change, which may never come.
- *Seed only, no re-read.* Rejected: misses a change between render and the effect.
- *Have `on('dropDownVisible')` replay the current value to new listeners.* Rejected here: it changes `on()` for every caller and isn't in this ticket's files. The hook's re-read gives the same result.
- *`closeDropdown()` throws `BridgeUnavailableError` like other plain functions.* Rejected: ported code calls it unguarded (atak-reactive makes it optional), so before Phase 3 a "Close" button would throw in TAKX. It returns nothing, so a no-op loses no data.

**Consequences:**
- The parity allowlist (#31) records a `behaviour` entry: `useDropdownVisible` starts from `window._takxPanel.isVisible()` (and re-reads after subscribing and on `takxready`), not always `true`; `true` only when `_takxPanel` is absent.
- Also a `behaviour` entry: `closeDropdown` is a no-op with a warning, not an error, when the bridge lacks it.
- In TAKX the first render can show `true` before `takxready` if the bundle renders before injection; it is corrected on `takxready`.

**Made by:** implementer agent, #29.
