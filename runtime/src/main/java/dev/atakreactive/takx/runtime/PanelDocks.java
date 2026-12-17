package dev.atakreactive.takx.runtime;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * How each docked {@link ReactivePanel} is collapsed to its dock button and shown again, recorded by
 * {@link ReactiveDocking#dock} ({@code IUISpaceManager.hideComponent} / {@code showComponent}), so the dev runtime's
 * panel test hook can do what a person's click on TAKX's dock does (#205). Held weakly: a panel that is gone leaves
 * nothing behind. Kept apart from the TAKX API so the runtime's tests can register a dock of their own.
 */
final class PanelDocks
{
    /** Collapses and shows one panel the way the host's dock does. EDT. */
    interface Dock
    {
        void hide(ReactivePanel panel);

        void show(ReactivePanel panel);
    }

    private static final Map<ReactivePanel, Dock> docks = Collections.synchronizedMap(new WeakHashMap<>());

    private PanelDocks()
    {
    }

    /** Records how {@code panel} is docked (the last call wins). Any thread. */
    static void register(ReactivePanel panel, Dock dock)
    {
        docks.put(panel, dock);
    }

    /** The dock {@code panel} was docked with, or null if it wasn't docked through {@link ReactiveDocking}. */
    static Dock of(ReactivePanel panel)
    {
        return docks.get(panel);
    }
}
