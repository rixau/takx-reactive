package dev.atakreactive.takx.runtime;

import gov.takx.api.ui.ComponentPosition;
import gov.takx.api.ui.IUISpaceManager;
import gov.takx.platform.ui.ComponentDescriptor;
import gov.takx.platform.ui.ComponentDescriptorBuilder;

import java.net.URL;

/**
 * Docks a {@link ReactivePanel} into TAKX. Panels are <b>pinned by default</b>: in flap (auto-hide) mode TAKX
 * collapses the panel around clicks inside the WebView (spike FINDINGS, "Observed but not root-caused"), while
 * pinned mode was stable for every interaction. Moving between dock states only pauses and resumes the panel
 * (see {@link ReactivePanel}); #8 explains why a pinned panel's pop-out button
 * re-docks it.
 *
 * <p>A pinned panel docked while TAKX is still starting can be dropped from the dock by TAKX's layout load, which
 * runs after app plugins have started (#333). {@code dock} shows it again if that happens, until the panel settles:
 * one EDT turn after it is placed (a load that drops it is normally queued by then; if TAKX queues it later, the panel
 * falls back to its dock button), or, after a re-dock, once it is in TAKX's main window, in another window than the
 * re-dock's, or has stayed in the re-dock's window for one more EDT turn (#351). After that, a collapse, close or
 * removal is left alone. A re-dock brings the panel to the front of its dock side, as the dock did, so during startup it
 * can cover a panel shown on that side after this call (#353); the dev runtime's test hook reports whether a panel is
 * still guarded ({@code dockGuarded}) so a test can wait for that.
 */
public final class ReactiveDocking
{
    private ReactiveDocking()
    {
    }

    /**
     * A descriptor builder with the runtime's defaults: pinned, docked on the right. App plugins may change it
     * before {@code build()}.
     */
    public static ComponentDescriptorBuilder descriptor(ReactivePanel panel, String title, URL icon)
    {
        final ComponentDescriptorBuilder b = new ComponentDescriptorBuilder(panel, title)
                .setTooltipText(title)
                .setComponentPosition(ComponentPosition.RIGHT)
                .setPinned(true);
        if (icon != null) b.setIcon(icon);
        return b;
    }

    /** Docks {@code panel} pinned on the right. EDT. */
    public static void dock(IUISpaceManager ui, ReactivePanel panel, String title, URL icon)
    {
        dock(ui, descriptor(panel, title, icon).build(), panel);
    }

    /**
     * Docks {@code panel} with a descriptor from {@link #descriptor} that the app plugin changed (for example
     * {@code setExternalizedRect}). EDT.
     */
    public static void dock(IUISpaceManager ui, ComponentDescriptor descriptor, ReactivePanel panel)
    {
        ui.addComponent(descriptor, panel);
        // How TAKX's dock collapses and shows it, for the dev runtime's panel test hook (#205).
        PanelDocks.register(panel, new PanelDocks.Dock()
        {
            @Override
            public void hide(ReactivePanel p)
            {
                ui.hideComponent(p);
            }

            @Override
            public void show(ReactivePanel p)
            {
                ui.showComponent(p);
            }
        });
        // addComponent only registers the dockable (and its toolbar button); without this an app plugin started
        // at TAKX startup stays undocked until the user clicks the button.
        ui.showComponent(panel);
        final boolean pinned = !Boolean.FALSE.equals(descriptor.isPinned());
        ReactiveRuntime.log.info("[takx-reactive] {}: panel docked ({}, {}) as '{}'", panel.owner(),
                pinned ? "pinned" : "unpinned", descriptor.getComponentPosition(), descriptor.getName());
        // TAKX starts app plugins before it loads its docking layout; a panel docked in between is dropped by that
        // load and left off screen (#333). Until the panel settles in TAKX's main window, put it back if that
        // happens.
        if (pinned)
        {
            // TAKX still holds the dropped dockable: showing it again puts it back where a late dock would have.
            DockGuard.watch(panel, panel::isDestroyed, () -> ui.showComponent(panel), new DockGuard.Log()
            {
                @Override
                public void redocking(int n)
                {
                    ReactiveRuntime.log.info("[takx-reactive] {}: panel re-docked: TAKX took it out of its dock before "
                            + "it settled (TAKX's startup layout load, #333; re-dock {} of at most {})", panel.owner(),
                            n, DockGuard.MAX_REDOCKS);
                }

                @Override
                public void gaveUp()
                {
                    ReactiveRuntime.log.warn("[takx-reactive] {}: panel taken out of TAKX's dock again after {} "
                            + "re-docks; leaving it to its dock button (#333)", panel.owner(), DockGuard.MAX_REDOCKS);
                }
            });
        }
    }
}
