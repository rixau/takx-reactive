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
        ReactiveRuntime.log.info("[takx-reactive] {}: panel docked ({}, {}) as '{}'", panel.owner(),
                Boolean.FALSE.equals(descriptor.isPinned()) ? "unpinned" : "pinned", descriptor.getComponentPosition(),
                descriptor.getName());
    }
}
