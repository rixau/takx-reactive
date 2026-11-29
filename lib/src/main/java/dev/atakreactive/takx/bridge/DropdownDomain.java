package dev.atakreactive.takx.bridge;

import gov.takx.api.ui.IUISpaceManager;

import java.awt.Component;
import java.util.List;

/**
 * Closing the panel the page runs in: the implementation behind {@link DropdownBridge} (spec/contract/dropdown.yaml,
 * BHV-HO-21), owned by #52. WebKit calls it on the JavaFX thread.
 * <p>
 * {@code closeDropdown} follows docs/decisions/29-panel-hooks.md item 2: it posts one task to the EDT and returns
 * (the EDT never waits on the JavaFX thread). The task checks the panel <b>when it runs</b>: it does nothing unless
 * the bridge is bound to a panel that is not destroyed and is showing, so two calls in a row hide once, and a panel
 * that is collapsed, removed from the UI space or destroyed is never touched. Then it asks TAKX to minimise it with
 * {@link IUISpaceManager#toggleComponent}, which on a showing panel is TAKX's hide that also closes an open auto-hide
 * flap: {@code hideComponent} skips a dockable that is already minimised, and an open flap is one. TAKX 5.8 leaves a
 * popped-out panel where it is either way (docs/decisions/52-close-dropdown-and-theme.md, verified in TAKX). Nothing
 * is thrown into the page.
 */
final class DropdownDomain
{
    /** Everything of this domain is implemented (#52). */
    static final Pending PENDING = Pending.NONE;
    /** This domain emits no events: the panel's own {@code dropDownVisible} reports the result. */
    static final List<String> EVENTS = List.of();

    private final BridgeContext ctx;

    DropdownDomain(BridgeContext ctx)
    {
        this.ctx = ctx;
    }

    void closeDropdown()
    {
        ctx.calls.run("closeDropdown", () -> ctx.calls.queue("closeDropdown", new CloseTask(ctx)));
    }

    /** The queued half of {@code closeDropdown}, on the EDT. A named class (Jandex). */
    static final class CloseTask implements BridgeCalls.EdtTask
    {
        private final BridgeContext ctx;

        CloseTask(BridgeContext ctx)
        {
            this.ctx = ctx;
        }

        @Override
        public void run()
        {
            final BridgeContext.PanelAccess panel = ctx.panel();
            if (panel == null || ctx.isDestroyed() || panel.isDestroyed())
            {
                TakxBridge.log.debug("[takx-reactive] closeDropdown: no live panel; nothing done");
                return;
            }
            final Component c = panel.component();
            if (c == null || !c.isShowing())
            {
                // Already hidden, collapsed or removed from the UI space: never hide twice (a TAKX hide or show on a
                // collapsed pinned panel isn't a no-op, docs/decisions/8-panel-lifecycle.md).
                TakxBridge.log.debug("[takx-reactive] closeDropdown: the panel isn't showing; nothing done");
                return;
            }
            final IUISpaceManager ui = ctx.services.find(IUISpaceManager.class).orElse(null);
            if (ui == null)
            {
                TakxBridge.log.warn("[takx-reactive] closeDropdown: TAKX has no IUISpaceManager; nothing done");
                return;
            }
            // Only ever on a showing panel (checked above, in this task): here toggle means minimise. On a hidden
            // panel it would show it, which is why the check comes first.
            ui.toggleComponent(c);
        }
    }
}
