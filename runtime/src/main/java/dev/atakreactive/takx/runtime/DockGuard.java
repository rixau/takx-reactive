package dev.atakreactive.takx.runtime;

import java.awt.Frame;
import java.awt.Window;
import java.awt.event.HierarchyEvent;
import java.awt.event.HierarchyListener;
import java.util.function.BooleanSupplier;
import javax.swing.JComponent;
import javax.swing.SwingUtilities;

/**
 * Puts a pinned panel back into TAKX's dock when TAKX's startup layout load drops it (#333).
 *
 * <p>TAKX starts app plugins before it loads its docking layout, and loads the layout later, on the EDT. A panel docked
 * in between is taken out of the dock by that load whenever the layout doesn't name it (a first start, or TAKX
 * reverting to its default layout because the screens changed). TAKX still counts it as docked, so nothing brings it
 * back: the panel stays off screen until the person clicks its button. TAKX gives a plugin no signal that the load has
 * run, and a plugin started after it must not wait for one, so the guard reacts to the drop instead.
 *
 * <p>From the dock call until the panel first settles, a panel that loses its window and is still outside every
 * window when the EDT has run everything queued before that moment is docked again (the {@code redock} callback:
 * {@code IUISpaceManager.showComponent}). The check waits that EDT turn because TAKX
 * moves a pinned panel in steps: it first opens it in a flap window, and a panel docked next can push it out of that
 * window before TAKX's own queued move puts it into the main window. The panel has <i>settled</i> once it is
 * showing in a {@link Frame} (TAKX's main window) or in a window other than the first it was put in (popped out by a
 * saved layout). From then on the guard is gone, so it never undoes a collapse, close or removal by the person or the
 * plugin. It also stops when the panel is destroyed, after {@link #MAX_REDOCKS} re-docks, or when the panel is docked
 * again (that call gets a guard of its own).
 *
 * <p>Pinned panels only: an unpinned (flap) panel lives in its flap window and never settles by this rule, so a guard
 * would fight every collapse. Kept free of the TAKX API so the runtime's tests can drive it with plain Swing windows.
 * EDT only.
 */
final class DockGuard implements HierarchyListener
{
    /**
     * At most this many re-docks per dock call: a loop bound. Panels docked on the same side push each other out of
     * TAKX's flap window until TAKX can move them into its main window, which took 2 rounds with two plugins.
     */
    static final int MAX_REDOCKS = 5;

    private static final Object KEY = new Object();

    private final JComponent panel;
    private final BooleanSupplier destroyed;
    private final Runnable redock;
    private final Log log;
    private Window firstWindow;
    private boolean armed = true;
    private boolean checkQueued;
    private int redocks;

    /** What the guard reports. */
    interface Log
    {
        /** Re-dock number {@code n} (1-based) is about to run. */
        void redocking(int n);

        /** The panel was dropped again after {@link #MAX_REDOCKS} re-docks: the guard leaves it. */
        void gaveUp();
    }

    private DockGuard(JComponent panel, BooleanSupplier destroyed, Runnable redock, Log log)
    {
        this.panel = panel;
        this.destroyed = destroyed;
        this.redock = redock;
        this.log = log;
    }

    /**
     * Guards {@code panel}, just docked and shown, until it settles. Replaces the guard of an earlier dock call. EDT.
     */
    static DockGuard watch(JComponent panel, BooleanSupplier destroyed, Runnable redock, Log log)
    {
        if (!SwingUtilities.isEventDispatchThread()) throw new IllegalStateException("DockGuard.watch: EDT only");
        final Object old = panel.getClientProperty(KEY);
        if (old instanceof DockGuard) ((DockGuard) old).disarm();
        final DockGuard g = new DockGuard(panel, destroyed, redock, log);
        // A client property, not a static map: the guard refers to the panel, and goes with it.
        panel.putClientProperty(KEY, g);
        panel.addHierarchyListener(g);
        g.observe();
        return g;
    }

    /** True until the panel has settled, was destroyed, docked again, or re-docked {@link #MAX_REDOCKS} times. */
    boolean armed()
    {
        return armed;
    }

    /** How many times the panel was re-docked. */
    int redocks()
    {
        return redocks;
    }

    @Override
    public void hierarchyChanged(HierarchyEvent e)
    {
        if ((e.getChangeFlags() & (HierarchyEvent.PARENT_CHANGED | HierarchyEvent.DISPLAYABILITY_CHANGED
                | HierarchyEvent.SHOWING_CHANGED)) != 0)
        {
            observe();
        }
    }

    private void observe()
    {
        if (!armed) return;
        if (destroyed.getAsBoolean())
        {
            disarm();
            return;
        }
        final Window w = SwingUtilities.getWindowAncestor(panel);
        if (w == null)
        {
            // Never placed yet (the dock didn't take it): nothing to put back.
            if (firstWindow != null && !checkQueued)
            {
                checkQueued = true;
                // After everything already queued on the EDT, TAKX's own pending moves of this panel included.
                SwingUtilities.invokeLater(this::check);
            }
            return;
        }
        if (firstWindow == null) firstWindow = w;
        if (panel.isShowing() && (w instanceof Frame || w != firstWindow)) disarm();
    }

    private void check()
    {
        checkQueued = false;
        if (!armed) return;
        if (destroyed.getAsBoolean())
        {
            disarm();
            return;
        }
        if (SwingUtilities.getWindowAncestor(panel) != null) return; // back in a window: TAKX moved it
        if (redocks >= MAX_REDOCKS)
        {
            disarm();
            log.gaveUp();
            return;
        }
        redocks++;
        log.redocking(redocks);
        redock.run();
        observe();
    }

    private void disarm()
    {
        armed = false;
        panel.removeHierarchyListener(this);
        if (panel.getClientProperty(KEY) == this) panel.putClientProperty(KEY, null);
    }
}
