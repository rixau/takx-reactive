# Pop-out of a pinned panel re-docks it: TAKX behaviour, left as is for 0.1.0

**Decision:** `ReactivePanel`s stay externalizable and pinned by default. A pinned panel that is popped out goes back to its pinned place when its dockable **gains** focus: a press inside it (or on the pop-out button) while another dockable has focus. A press while it already has focus changes nothing: the `lifecycle-popout` check pops out the example panel right after `showComponent` focused it, presses inside, and it stays out. This is how TAKX 5.8 treats **every** pinned panel, so the runtime doesn't work around it in 0.1.0. Unpinned panels pop out and stay out. The choice between leaving it, hiding the pop-out button, or a reflection workaround is #16.

**Context:** #8, acceptance criterion "Pop-out snap-back diagnosed"; spike FINDINGS "Externalize snaps back" (re-docked ~100 ms after externalizing; the stock Plugins panel stayed floating; suspected JFXPanel focus/reparenting). Pinned is the default since #6 because flap mode collapsed around clicks in the spike.

**Cause:** TAKX's `gov.takx.core.view.gui.docking.PinnedDockableManager` (client-5.8.0.jar, read with a decompiler):
- Docking a panel with `ComponentDescriptor.isPinned() == true` (or with auto-pin on) puts its dockable in a private map, and the manager adds a `CFocusListener` to it.
- On `focusGained`, a dockable that is in the map but not in a split station (`isShownPinned()` false) is re-pinned: `pinComponent` `invokeLater`s `setLocation(CLocation.base().normal().east(ratio))`. This is also how pinning works in the first place: a pinned panel is first added as a minimized flap and moved to the split station on its first focus.
- Externalizing never removes the dockable from the map. docking-frames focuses a dockable on a mouse press inside it (`DefaultMouseFocusObserver`); if focus moves to it from another dockable, `focusGained` fires and it is re-pinned. In the diagnosis below, other panels held focus before each press.
- The stock Plugins panel isn't pinned, so it isn't in the map and stays floating.

**Evidence** (`scripts/takx-session.sh --checks popout`, `LifecycleChecks.popoutDiagnosis` in the example plugin; panels popped out with `IUISpaceManager.showExternalizedComponent`, then a mouse press posted to the panel's own component, no screen coordinates):

| Panel | After pop-out | After a press inside |
|---|---|---|
| plain Swing `JPanel`, pinned | pop-out window | **back in the main window** |
| plain Swing `JPanel`, unpinned | pop-out window | pop-out window |
| `ReactivePanel`, unpinned | pop-out window | pop-out window |
| `ReactivePanel`, pinned | pop-out window | **back in the main window** |

Reproduced in two sessions. JavaFX plays no part: the plain Swing panel behaves the same. Each re-dock is a detach and re-attach, reported as exactly one pause and one resume, and the page is not reloaded.

**Options considered:**
- Default to unpinned. Rejected: flap mode collapsed around clicks in the WebView in the spike, and unpinned panels come back as collapsed buttons.
- `setExternalizable(false)` on `ReactivePanel`s. Rejected for now: removes pop-out for unpinned panels too, where it works, and makes `ReactivePanel` behave unlike other TAKX panels. A user-visible layout change better made by the owner (#16).
- Reflection on TAKX internals (take the dockable out of `PinnedDockableManager`'s map while it is externalized). Rejected for 0.1.0: private TAKX classes, breaks silently on a TAKX update, and changes TAKX's own state from a library. Listed in #16.

**Consequences:**
- Users who pop out a pinned React panel usually see it jump back on their first click (focus is normally elsewhere, on the globe or another panel); unpinning it first (pin button) makes pop-out work. Same as any other pinned TAKX panel.
- The `popout` check set documents the behaviour; if a TAKX update fixes it, `popout-*-pinned` will report "OUT" after the press.
- Upstream report: TAKX isn't our repo, so it is only drafted here for the owner to send:

  > **Pinned panels re-dock when an externalized copy gets focus.** TAKX 5.8.0. Pin a panel, externalize it, then click inside the external window: the panel jumps back to its pinned location. `PinnedDockableManager.DockableFocusListener.focusGained` re-pins any dockable in `dockablePinnedComponentsMap` that isn't in a split station, and externalizing doesn't remove the dockable from that map. Expected: an externalized panel stays external until it is re-docked; re-pinning should only apply to a panel that is minimized (in a flap). Reproduces with a plain `JPanel` docked through `IUISpaceManager.addComponent` with `ComponentDescriptorBuilder.setPinned(true)` and `showExternalizedComponent`.

**Made by:** implementer agent, #8.
