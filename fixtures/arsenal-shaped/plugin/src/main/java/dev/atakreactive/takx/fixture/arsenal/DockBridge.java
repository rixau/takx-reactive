package dev.atakreactive.takx.fixture.arsenal;

import dev.atakreactive.takx.runtime.ReactivePanel;
import gov.takx.api.ui.IUISpaceManager;

import javax.swing.SwingUtilities;

/**
 * {@code window._fixtureDock}: collapses the panel to its dock button and brings it back, as a person does in TAKX.
 * Not part of the store plugin's shape: it stands in for that click because the panel test hook has no way to hide a
 * panel from outside (#205). Both return at once; the dock change runs on the EDT (the JavaFX thread never waits on
 * it).
 */
public final class DockBridge
{
    private final IUISpaceManager ui;
    private volatile ReactivePanel panel;

    DockBridge(IUISpaceManager ui)
    {
        this.ui = ui;
    }

    void attach(ReactivePanel panel)
    {
        this.panel = panel;
    }

    /** Collapses the panel to its dock button: it leaves the screen and the runtime pauses it. */
    public String hidePanel()
    {
        final ReactivePanel p = panel;
        if (p == null) return "no panel";
        SwingUtilities.invokeLater(() -> {
            if (!p.isDestroyed()) ui.hideComponent(p);
        });
        return "ok";
    }

    /** Shows the panel again: the runtime resumes it and sends {@code dropDownVisible: true}. */
    public String showPanel()
    {
        final ReactivePanel p = panel;
        if (p == null) return "no panel";
        SwingUtilities.invokeLater(() -> {
            if (!p.isDestroyed()) ui.showComponent(p);
        });
        return "ok";
    }
}
