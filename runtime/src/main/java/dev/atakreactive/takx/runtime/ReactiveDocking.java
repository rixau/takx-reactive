package dev.atakreactive.takx.runtime;

import gov.takx.api.ui.ComponentPosition;
import gov.takx.api.ui.IUISpaceManager;
import gov.takx.platform.ui.ComponentDescriptorBuilder;

import java.net.URL;

/**
 * Docks a {@link ReactivePanel} into TAKX. Panels are <b>pinned by default</b>: in flap (auto-hide) mode TAKX
 * collapses the panel around clicks inside the WebView (spike FINDINGS, "Observed but not root-caused"), while
 * pinned mode was stable for every interaction. #8 covers the other dock states.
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
        ui.addComponent(descriptor(panel, title, icon).build(), panel);
        // addComponent only registers the dockable (and its toolbar button); without this an app plugin started
        // at TAKX startup stays undocked until the user clicks the button.
        ui.showComponent(panel);
        ReactiveRuntime.log.info("[takx-reactive] {}: panel docked (pinned, right) as '{}'", panel.owner(), title);
    }
}
