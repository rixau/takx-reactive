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
 * The value is recorded on the JavaFX thread by the same task that delivers each {@code dropDownVisible} event, so
 * it is always the value of the last event the page could have received. Read it and register the listener in the
 * same synchronous script and nothing is missed. WebKit calls it on the JavaFX thread; it never waits. Like every
 * bridge, the page gets a JS object with only its {@link BridgeMethod} methods, never this object (#187).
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
    @BridgeMethod
    public boolean isVisible()
    {
        return visible.getAsBoolean();
    }
}
