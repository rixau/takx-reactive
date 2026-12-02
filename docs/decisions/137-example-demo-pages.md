# The example's demo pages: component tests with vitest, a separate `demo` check set, and what the pages can't show

**Decision 1: the example's web app gets vitest, jsdom and @testing-library/react as dev dependencies** (Made by:
implementer, #137).
- The ticket asks for component tests of the new pages against the SDK's mock bridge (`cd example/web && npm test`).
  The example's existing suites are plain `node --test` files, which can't render React or JSX.
- The three packages are the versions `sdk/` already tests with (`vitest` ^4.1, `jsdom` ^26.1,
  `@testing-library/react` ^16.3). `vitest.config.ts` reuses `vite.config.ts` as a plain build has it (the SDK built
  from source, no Perf page). `npm test` runs `node --test` first, then `vitest run` over `test/components/`.
- CI's `example-web-build` job now runs `npm test` after its build. Gradle's `:example:build` already ran it.
- Dev dependencies only: nothing reaches the example jar or a published package.
- Options considered: no component tests (the headless `demo` set covers TAKX, but nothing would cover the
  not-ready and missing-method states, or catch a page that crashes, without TAKX); a hand-rolled renderer on
  `node --test` (more code than the pages themselves).

**Decision 2: the demo checks are their own set, `demo`, not part of `all`.**
- `all` stays at 167 checks over `--runs 2`, the number the phase verifiers and the private-display work compare
  against. The demo checks drive the panel's own pages: they switch pages and, with `--runs 2`, leave items for the
  restart check, state the checks that follow them in `all` don't expect.
- A `demo` session takes about 55 s for two runs. Each check compares with TAKX's own state through `TakxTruth`
  (`cotTrack`, `shape`, and the new `pluginPreference`, `ownedUids`, `hasGroupNamed`, `isVisible`). The one exception
  is the host event: `TakxTruth` can't see takx-reactive's bus, so its other end is the example's Java listener on
  `takx-reactive-example/inbox/demo` (`ExamplePlugin.DEMO_INBOX`, through `HostEvents`, not the page's bridge).
- `--runs 2` adds the ticket's persistence rule: run 1 leaves a marker, a circle, the page's group and a preference,
  and run 2 requires that only the preference is back.

**Decision 3: what the Map page's group demo does, given TAKX 5.8.** The ticket asks to put the plugin's markers into
a map group and toggle that group. The SDK can't do the first: `addMarker`'s `group` has no effect and there is no
call that moves an item into a group (`46-markers-and-map-items.md`, `47-map-groups-spike.md`). So the page
- drops its markers as `a-f-G`, which TAKX files under `Friendly`, and toggles `setGroupVisible('Friendly', …)`,
  which hides or shows only this plugin's items there (the partial mapping). The button's label comes from the
  markers' real visibility in the item stream (`MapItemData.visible`), not page state, so it stays right after a
  page change and for markers dropped later (review round 1);
- creates and removes a group of its own (`createMapGroup`, listed under the Explorer's `Groups`), which stays empty.
  The page remembers the group it created (module state, for the page's lifetime) instead of looking it up by name:
  a group of the user's or another plugin's may have the same name, and `useMapGroups` doesn't refresh on a group
  create or remove (review round 1);
- says both on the page: Hide/Show works through `Friendly` and changes only this plugin's markers, and the created
  group stays empty because the SDK has no call to put an item into a group.

**SDK gaps met (not added here, per the ticket):**
- No way to put an item into a map group (above).
- No `usePluginShapes` to match `usePluginMarkers`: the Map page filters `useMapItems()` by `getManagedShapeUids()`.
- No hook for "can I call the bridge yet": the pages combine `isSupported`, `isNative` and `takxready`
  (`useBridgeStatus` in `pages/ui.tsx`), since `inTakxHost` isn't exported.
- `usePreference` is string-only, so typed settings convert by hand (as in atak-reactive).

**The screenshot** (`docs/images/example-map-page.png`, in the README) is `xwd -root` of a `--checks demo` session's
private display (Xephyr), cropped to the panel. It is taken by the session's `--cmd` once this session's `takx.log`
shows `leave-for-restart` passed, while TAKX still runs. A first attempt showed the panel blank white: it was taken
at the run's end, as TAKX was being stopped, not a rendering or capture limit (review round 1 found the panel
rendered in both a `BufferedImage` paint and `xwd`).

**Context:** #137, PR for #137.
