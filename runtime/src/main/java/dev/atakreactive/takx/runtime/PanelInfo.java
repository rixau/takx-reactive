package dev.atakreactive.takx.runtime;

import java.util.function.BooleanSupplier;

/**
 * The runtime's own object in the page, {@code window._takxPanel}, injected with the bridge on every page load. It
 * lets the page read the panel's state when its code starts, which events alone can't give: in TAKX a page's bundle
 * often runs after the load event, so anything pushed at load time arrives before the page listens.
 * <pre>{@code
 * let visible = window._takxPanel?.isVisible() ?? true;   // at startup
 * on('dropDownVisible', v => visible = v);               // every change after that
 * }</pre>
 * Read and the {@code dropDownVisible} listener registered in the same synchronous script, nothing is missed: the
 * page and every event run on the JavaFX thread. WebKit calls it on the JavaFX thread; it only reads a volatile.
 */
public final class PanelInfo
{
    private final BooleanSupplier visible;

    PanelInfo(BooleanSupplier visible)
    {
        this.visible = visible;
    }

    /**
     * True while the panel is running and on screen (not paused, not destroyed, and shown at least once): the
     * current value of the {@code dropDownVisible} event.
     */
    public boolean isVisible()
    {
        return visible.getAsBoolean();
    }
}
