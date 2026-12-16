package dev.atakreactive.takx.runtime;

import java.util.ArrayList;
import java.util.List;

/**
 * The live panels, for the panel test hook (#150). Filled only by a dev build of the runtime: a release build never
 * registers a panel here (the calls in {@link ReactivePanel} are behind {@code RuntimeBuildInfo.RELEASE}, a
 * compile-time constant) and has no hook to read it. Any thread.
 */
final class PanelRegistry
{
    private static final List<ReactivePanel> live = new ArrayList<>(); // guarded by itself

    private PanelRegistry()
    {
    }

    static void add(ReactivePanel panel)
    {
        synchronized (live)
        {
            live.add(panel);
        }
    }

    static void remove(ReactivePanel panel)
    {
        synchronized (live)
        {
            live.remove(panel);
        }
    }

    /** The panels created and not yet destroyed, oldest first. */
    static List<ReactivePanel> snapshot()
    {
        synchronized (live)
        {
            return List.copyOf(new ArrayList<>(live));
        }
    }
}
