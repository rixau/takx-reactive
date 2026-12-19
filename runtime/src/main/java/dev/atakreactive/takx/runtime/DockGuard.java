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
 * {@code IUISpaceManager.showComponent}). The check waits that EDT turn because TAKX moves a pinned panel in steps:
 * it first opens it in a flap window, and a panel docked next can push it out of that window before TAKX's own
 * queued move puts it into the main window.
 *
 * <p>The panel has <i>settled</i> once it is still in a window one EDT turn after it was placed: TAKX's layout load
 * is queued by then, so a panel it left alone stays alone (shown, a back tab that never shows, or in a window of its
 * own). After a re-dock it settles in a {@link Frame} (TAKX's main window, shown or not), in a window other than the
 * one the re-dock put it in, or once it has stayed in the re-dock's window across one more placed check (#351). From
 * then on the guard is gone, so it never undoes a collapse, close or removal by the person or the plugin. It also
 * stops when the panel is destroyed, after {@link #MAX_REDOCKS} re-docks, or when the panel is docked again (that
 * call gets a guard of its own).
 *
 * <p>Pinned panels only (#333's case): an unpinned (flap) panel's first window is its flap, which it shares with
 * other panels, so a drop there can't be told from a collapse. Kept free of the TAKX API so the runtime's tests can
 * drive it with plain Swing windows. EDT only.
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
    private boolean placed;
    /** The window the latest re-dock put the panel in (TAKX's flap window). */
    private Window redockWindow;
    /** A placed check after the latest re-dock found the panel in {@link #redockWindow}, and it hasn't left since. */
    private boolean stayedInRedockWindow;
    /** Written on the EDT; volatile for {@link #guarding}, which the test hook calls from its own thread. */
    private volatile boolean armed = true;
    private boolean checkQueued;
    private boolean placedCheckQueued;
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

    /**
     * Whether a guard is still watching {@code panel}: it may yet re-dock it, which brings it to the front of its dock
     * side. The dev runtime's panel test hook reports it ({@code dockGuarded}), so a test that shows a panel right
     * after startup can first wait for every panel's guard to settle (#353). Any thread.
     */
    static boolean guarding(JComponent panel)
    {
        final Object g = panel.getClientProperty(KEY);
        return g instanceof DockGuard && ((DockGuard) g).armed;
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
            stayedInRedockWindow = false;
            // Never placed yet (the dock didn't take it): nothing to put back.
            if (placed && !checkQueued)
            {
                checkQueued = true;
                // After everything already queued on the EDT, TAKX's own pending moves of this panel included.
                SwingUtilities.invokeLater(this::check);
            }
            return;
        }
        placed = true;
        if (redocks > 0 && redockWindow == null) redockWindow = w;
        if (!placedCheckQueued)
        {
            placedCheckQueued = true;
            SwingUtilities.invokeLater(this::placedCheck);
        }
    }

    /**
     * The startup bound (#333 review): a panel that is still in a window when the EDT has run everything queued
     * before it was placed was left alone by TAKX's layout load, which, if it comes at all, is already queued by then
     * (TAKX queues it while the plugins' dock tasks run). The guard then has nothing left to do: it never re-docks a
     * panel closed or collapsed later, also one that never shows (a back tab) or opens in a window of its own (popped
     * out). After a re-dock, being placed is not enough: the panel is back in the flap window, where the next panel's
     * re-dock can push it out again, so the guard waits until it is in TAKX's main window (shown or not) or a window
     * other than the one the re-dock put it in, or until it has stayed in the re-dock's window across one more placed
     * check (#351): a re-dock into a window TAKX never moves it out of (its own window, or a side window TAKX keeps)
     * must not leave the guard armed for good, or a later close would be re-docked.
     */
    private void placedCheck()
    {
        placedCheckQueued = false;
        if (!armed) return;
        final Window w = SwingUtilities.getWindowAncestor(panel);
        if (w == null) return; // dropped or pushed out: check() decides
        if (redocks == 0 || w instanceof Frame || w != redockWindow || stayedInRedockWindow)
        {
            disarm();
            return;
        }
        // Still in the re-dock's window: one more EDT turn for a pending push-out or move, then it has stayed.
        stayedInRedockWindow = true;
        placedCheckQueued = true;
        SwingUtilities.invokeLater(this::placedCheck);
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
        redockWindow = SwingUtilities.getWindowAncestor(panel);
        observe();
    }

    private void disarm()
    {
        armed = false;
        panel.removeHierarchyListener(this);
        if (panel.getClientProperty(KEY) == this) panel.putClientProperty(KEY, null);
    }
}
