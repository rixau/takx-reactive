# Panel lifecycle: TAKX taking the panel off screen pauses it; only the host destroys it

**Decision:**
- `ReactivePanel` follows atak-reactive's rule (spec BHV-HI-24, PR rixau/atak-reactive#59): **detaching pauses, only the host destroys.** It watches its own `HierarchyEvent.SHOWING_CHANGED`, which covers every way TAKX takes it off screen: an auto-hide flap collapsing (its window is hidden), a pop-out or dock rearrangement (it is removed from one parent and added to another), and `removeComponent`.
- **Pause** = `emit()` drops events (checked when the event reaches the JavaFX thread; dropped, not queued) and the page gets `dropDownVisible false`. The WebView, the page and its JS state are kept. **Resume** = events flow again and the page gets `dropDownVisible true`. Transitions are deduplicated, so each time the panel leaves the screen and comes back is exactly one pause and one resume, however many hierarchy events Swing fires.
- **Host intent** is separate: new public `pause()` / `resume()` (EDT) record it (default: resumed). A pause caused by a detach never changes it, and while the host wants the panel paused, a detach and re-attach report nothing. A host pause before the first show holds (BHV-HI-25's TAKX form).
- **Before the first show** the panel is neither paused nor resumed: the page loads and receives events (so a panel can be prepared before it is docked, and headless use keeps working). Its first show counts as a resume.
- **`destroy()`** (new name; `dispose()` from #6 stays as a deprecated alias until the branches written against it are merged) is EDT-only and idempotent. It blanks the page and drops the WebView from the panel (`JFXPanel.setScene(null)` on the FX thread), drops the bridge object and the `WebEngine` (whose `view` property points back to the WebView, so keeping it leaked every destroyed WebView), and releases the asset server lease. Nothing in the runtime calls it, and it never calls `Platform.exit()`. App plugins call it from `stop()`, after `removeComponent`.
- New public API: `ReactivePanel.LifecycleListener` (`paused` / `resumed` / `destroyed`, on the EDT, via `addLifecycleListener`), the hook Phase 3's producer pausing (rixau/atak-reactive#88) builds on; `isPaused()`, `isDestroyed()`, `pauseCount()`, `resumeCount()`, `eventsDroppedWhilePaused()`, `holdsBridge()`; `ReactiveRuntime.openPanels()` and `liveWebViews()` for leak checks; `ReactiveDocking.dock(ui, descriptor, panel)` for a descriptor the app plugin changed.
- The JS visibility event is **`dropDownVisible`** with a boolean, the event `useDropdownVisible` in `@atak-reactive/sdk` already listens for, so the ported SDK hook works unchanged. It reports "running and on screen" (a host pause sends `false` too). It is also sent after each page load once the panel has been shown, so a reloaded page starts with the right value.

**Context:** #8; roadmap #1 Phase 1 "Panel lifecycle"; spike FINDINGS ("Hiding and showing the flap keeps the page state", "Not verified: leaks across many stop/start cycles"). The ticket's FINDINGS mapping suggested `HierarchyEvent.SHOWING_CHANGED` for visibility.

**Options considered:**
- Pause on `removeNotify`/`addNotify` only. Rejected: a collapsing flap hides its window without removing the panel, so the panel would keep running while invisible.
- Listen to TAKX's CDI `UISpaceStateChangeEvent` (Docked, FlapButton, Externalized, ...). Rejected for the runtime: it is a library plugin with no CDI beans, the event says nothing about a flap that is open vs collapsed, and showing state is what matters for pausing. App plugins can still observe it.
- Queue events while paused and replay them on resume. Rejected: unbounded, and Phase 3 re-syncs state on show instead (rixau/atak-reactive#88, PR #89), as atak-reactive does.
- Paused until first shown (atak-reactive loads nothing before `onResume`). Rejected: TAKX hosts don't call `resume()`, a panel docked as a collapsed flap would get no events at all until opened, and every headless use (JUnit, a panel built before docking) would need a window.
- A new event name (`panelVisible`). Rejected: an intentional SDK difference for no gain.
- Keep the name `dispose()`. Rejected: the ticket, BHV-HI-24 and atak-reactive say `destroy()`.

**Consequences:**
- **Difference from atak-reactive:** JavaFX has no `WebView.onPause()`. A paused page's own JS (timers, animation frames, fetches) keeps running; only Java→JS events stop. Pages that want to idle while hidden listen to `dropDownVisible` (or the SDK's `useDropdownVisible`). JFXPanel doesn't paint while off screen.
- **Difference from atak-reactive:** events are delivered before the first show (atak-reactive has no page before `onResume`).
- `emit()` calls made while the panel is paused are lost, including ones already queued when the pause happens. Producers that care stop on `paused()` and re-send state on `resumed()`.
- TAKX's own docking churns: docking a pinned panel shows it in a flap first and then moves it to the split station (1 pause, 2 resumes at startup); `showComponent` on a collapsed pinned panel opens the flap and re-pins it (1 pause, 2 resumes). Each is a real detach/re-attach, so it is reported, and the page sees `dropDownVisible` flicker for a few ms.
- State a page saves in its last ~1 s before `destroy()`/TAKX exit may still not reach disk (docs/decisions/6-asset-server-per-plugin.md).
- Verified in TAKX 5.8 (`scripts/takx-session.sh`, check set `all`): pinned, collapse-to-button and show, pop-out and re-dock, an unpinned flap opening/collapsing/reopening, and 10 plugin stop/start cycles with 1 live WebView and 1 open panel after each and no thread growth outside WebKit's bounded URL-Loader pool (20 threads max, 10 s keep-alive, drains when idle).

**Made by:** implementer agent, #8.
