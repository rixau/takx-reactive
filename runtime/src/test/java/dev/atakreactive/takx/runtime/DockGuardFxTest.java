package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Container;
import java.awt.Window;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DockGuard} with real Swing windows playing TAKX's dock (#333): a main window (a {@link JFrame}), a flap window
 * it owns (a {@link JDialog}, where TAKX first opens a pinned panel), and a holder around the panel (the dockable's
 * pane, which TAKX's dock moves). TAKX's startup layout load drops the panel by taking the holder out of the flap and
 * putting it nowhere; the guard must put it back then, and only then. TAKX queues that load while the plugins' dock
 * tasks run, so a test of the race queues the drop on the EDT before it docks.
 */
class DockGuardFxTest
{
    private static final long EDT_BUDGET_MS = 5_000;

    private final List<Window> windows = new ArrayList<>();

    @AfterEach
    void cleanup() throws Exception
    {
        onEdt(() -> {
            for (Window w : windows) w.dispose();
            return null;
        });
    }

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(EDT_BUDGET_MS, TimeUnit.MILLISECONDS);
    }

    /** Runs everything queued on the EDT so far, and what that queues in turn (the guard's check, a re-dock's). */
    private static void drainEdt() throws Exception
    {
        for (int i = 0; i < 4; i++) onEdt(() -> null);
    }

    /** TAKX's dock, simplified: the main window, its flap window, and the holder the panel sits in. */
    private final class Dock
    {
        final JFrame main = new JFrame("dock guard test: main");
        final JDialog flap = new JDialog(main, "dock guard test: flap");
        final JPanel holder = new JPanel(new BorderLayout());
        final JPanel panel = new JPanel();
        final AtomicInteger redocks = new AtomicInteger();
        final AtomicInteger gaveUp = new AtomicInteger();
        final AtomicBoolean destroyed = new AtomicBoolean();
        /** What the re-dock does: TAKX's showComponent opens the panel in its flap window again. */
        Runnable onRedock = () -> into(flap);
        DockGuard guard;

        /** EDT. */
        Dock()
        {
            holder.add(panel, BorderLayout.CENTER);
            main.setSize(300, 200);
            flap.setSize(200, 200);
            windows.add(main);
            windows.add(flap);
            main.setVisible(true);
            flap.setVisible(true);
        }

        /** EDT. Moves the holder into {@code w}'s content pane (out of wherever it is). */
        void into(Window w)
        {
            out();
            final Container c = w instanceof JFrame ? ((JFrame) w).getContentPane() : ((JDialog) w).getContentPane();
            c.add(holder, BorderLayout.CENTER);
            c.validate();
        }

        /** EDT. Takes the holder out of its window and puts it nowhere: what TAKX's layout load does. */
        void out()
        {
            final Container parent = holder.getParent();
            if (parent != null)
            {
                parent.remove(holder);
                parent.validate();
            }
        }

        /** EDT. Queues TAKX's layout load, which drops the panel, as TAKX does while the dock task runs. */
        void loadQueued()
        {
            SwingUtilities.invokeLater(this::out);
        }

        /** EDT. As ReactiveDocking.dock: the panel is opened in the flap window, then guarded. */
        DockGuard dock()
        {
            into(flap);
            return watch();
        }

        /** EDT. */
        DockGuard watch()
        {
            guard = DockGuard.watch(panel, destroyed::get, () -> {
                redocks.incrementAndGet();
                onRedock.run();
            }, new DockGuard.Log()
            {
                @Override
                public void redocking(int n)
                {
                    assertEquals(redocks.get() + 1, n, "re-dock numbers count up from 1");
                }

                @Override
                public void gaveUp()
                {
                    gaveUp.incrementAndGet();
                }
            });
            return guard;
        }

        Window window() throws Exception
        {
            return onEdt(() -> SwingUtilities.getWindowAncestor(panel));
        }

        /** EDT. The panel's window, whether it shows, and whether the guard is armed, at this moment. */
        Object[] state()
        {
            return new Object[] {SwingUtilities.getWindowAncestor(panel), panel.isShowing(), guard.armed()};
        }

        /** The panel's state when TAKX's queued move ran, and after the guard's next check (redockThenMove). */
        Object[] beforeMove;
        Object[] afterCheck;

        /**
         * The re-dock opens the panel in the flap window, with TAKX's next move of it already queued (as TAKX's
         * showComponent queues its move into the main window), so the move runs before the guard's first check.
         */
        void redockThenMove(Runnable move)
        {
            onRedock = () -> {
                SwingUtilities.invokeLater(() -> {
                    beforeMove = state();
                    move.run();
                    SwingUtilities.invokeLater(() -> afterCheck = state());
                });
                into(flap);
            };
        }

        /** EDT. TAKX's move of the panel into its main window, behind another panel's tab (not showing). */
        void intoMainBehindATab()
        {
            final JPanel tab = new JPanel(new BorderLayout());
            tab.setVisible(false);
            out();
            main.getContentPane().add(tab, BorderLayout.CENTER);
            tab.add(holder, BorderLayout.CENTER);
            main.validate();
        }
    }

    private Dock dock() throws Exception
    {
        return onEdt(Dock::new);
    }

    @Test
    void aPanelDroppedBeforeItSettledIsDockedAgain() throws Exception
    {
        final Dock d = dock();
        // The re-dock opens it in the flap window, and TAKX's move of a pinned panel into the main window comes next.
        d.redockThenMove(() -> d.into(d.main));
        onEdt(() -> {
            d.loadQueued(); // TAKX's layout load, queued while the plugin docks
            return d.dock();
        });
        drainEdt();
        assertEquals(1, d.redocks.get(), "re-docked once");
        assertSame(d.flap, d.beforeMove[0], "back in the flap window");
        assertEquals(true, d.beforeMove[1], "showing");
        assertEquals(true, d.beforeMove[2], "still not settled: TAKX's move to the main window comes next");
        assertSame(d.main, d.window());
        assertEquals(false, d.afterCheck[2], "settled in the main window at the first check");
        assertEquals(1, d.guard.redocks());
    }

    @Test
    void aPanelPushedOutOfTheFlapIsLeftToTheMoveTakxAlreadyQueued() throws Exception
    {
        final Dock d = dock();
        onEdt(() -> {
            d.dock();
            // TAKX queues its move of a pinned panel into the main window when it docks it ...
            SwingUtilities.invokeLater(() -> d.into(d.main));
            // ... and the next panel opened in the same flap window pushes this one out before that move runs.
            d.out();
            return null;
        });
        drainEdt();
        assertEquals(0, d.redocks.get(), "TAKX's own queued move put it back: no re-dock");
        assertSame(d.main, d.window());
        assertFalse(d.guard.armed(), "settled in the main window");
    }

    @Test
    void aMoveWithinOneEdtTurnIsNotADrop() throws Exception
    {
        final Dock d = dock();
        onEdt(() -> {
            d.dock();
            d.out();
            d.into(d.flap);
            return null;
        });
        drainEdt();
        assertEquals(0, d.redocks.get());
        assertFalse(d.guard.armed(), "placed and left alone for an EDT turn");
    }

    @Test
    void afterSettlingInTheMainWindowARemovalIsLeftAlone() throws Exception
    {
        final Dock d = dock();
        onEdt(() -> {
            d.dock();
            d.into(d.main);
            return null;
        });
        drainEdt();
        assertFalse(d.guard.armed(), "settled");
        onEdt(() -> {
            d.out(); // the person collapses it, or the plugin removes it
            return null;
        });
        drainEdt();
        assertEquals(0, d.redocks.get(), "a removal after settling is not undone");
        assertEquals(null, d.window());
    }

    @Test
    void aPanelThatSettledInAnotherWindowIsNoLongerGuarded() throws Exception
    {
        final Dock d = dock();
        final JDialog popOut = onEdt(() -> {
            final JDialog w = new JDialog(d.main, "dock guard test: popped out");
            w.setSize(200, 200);
            windows.add(w);
            w.setVisible(true);
            d.dock();
            d.into(w); // a saved layout that has it popped out
            return w;
        });
        drainEdt();
        assertSame(popOut, d.window());
        assertFalse(d.guard.armed(), "settled in a window other than the flap it was opened in");
        onEdt(() -> {
            d.out(); // the person closes it
            return null;
        });
        drainEdt();
        assertEquals(0, d.redocks.get());
    }

    @Test
    void aDestroyedPanelIsNotDockedAgain() throws Exception
    {
        final Dock d = dock();
        onEdt(() -> {
            // The plugin's stop(), queued before the guard's first check: removeComponent, then destroy, in one task.
            SwingUtilities.invokeLater(() -> {
                d.out();
                d.destroyed.set(true);
            });
            return d.dock();
        });
        drainEdt();
        assertEquals(0, d.redocks.get());
        assertFalse(d.guard.armed());
    }

    @Test
    void aPanelTheDockNeverPlacedIsLeftAlone() throws Exception
    {
        final Dock d = dock();
        onEdt(d::watch); // the dock didn't put it in any window
        drainEdt();
        onEdt(() -> {
            d.into(d.flap);
            d.out();
            return null;
        });
        drainEdt();
        assertEquals(1, d.redocks.get(), "once placed, a drop counts");
        final Dock never = dock();
        onEdt(never::watch);
        onEdt(() -> {
            never.holder.add(new JPanel()); // hierarchy events outside any window
            never.holder.removeAll();
            return null;
        });
        drainEdt();
        assertEquals(0, never.redocks.get());
        assertTrue(never.guard.armed());
    }

    @Test
    void itGivesUpAfterTheMostReDocks() throws Exception
    {
        final Dock d = dock();
        // A dock that keeps dropping it: every re-dock opens it, and something takes it out again.
        d.onRedock = () -> {
            d.into(d.flap);
            SwingUtilities.invokeLater(d::out);
        };
        onEdt(() -> {
            d.loadQueued();
            return d.dock();
        });
        for (int i = 0; i < 4 * DockGuard.MAX_REDOCKS; i++) drainEdt();
        assertEquals(DockGuard.MAX_REDOCKS, d.redocks.get(), "at most MAX_REDOCKS re-docks");
        assertEquals(1, d.gaveUp.get(), "and one give-up");
        assertFalse(d.guard.armed());
        assertEquals(null, d.window());
    }

    @Test
    void dockingAgainReplacesTheGuard() throws Exception
    {
        final Dock d = dock();
        // The guards on the panel are read inside the dock calls' own EDT task, so nothing queued has run yet. The
        // second guard re-docks once and, staying in the flap window, settles two placed checks later (#351), all on
        // the EDT: a read in a later task would race that chain against the test thread (#363).
        final Object[] at = onEdt(() -> {
            final DockGuard first = d.dock();
            final List<DockGuard> afterFirst = guardsOn(d.panel);
            d.loadQueued();
            final DockGuard second = d.dock();
            return new Object[] {first, afterFirst, second, guardsOn(d.panel), second.armed()};
        });
        final DockGuard first = (DockGuard) at[0];
        final DockGuard second = (DockGuard) at[2];
        assertEquals(List.of(first), at[1], "the first dock call's guard listens");
        assertFalse(first.armed(), "the earlier dock call's guard is gone");
        assertEquals(List.of(second), at[3], "the second dock call's guard is the only one listening");
        assertEquals(true, at[4], "and it is armed");
        drainEdt();
        assertEquals(1, d.redocks.get(), "one guard, one re-dock");
        assertEquals(1, second.redocks());
        assertEquals(0, first.redocks());
        assertFalse(second.armed(), "settled after staying in the re-dock's window");
        assertEquals(List.of(), onEdt(() -> guardsOn(d.panel)), "no listener left once it settled");
    }

    @Test
    void aPanelInAWindowOfItsOwnFromTheStartIsLeftAloneAfterAnEdtTurn() throws Exception
    {
        // Review of #349, case A: popped out from the start (an externalized rect, a saved layout), the panel never
        // shows in the main window or a second window. Minutes later the person closes it.
        final Dock d = dock();
        onEdt(() -> {
            final JDialog own = new JDialog(d.main, "dock guard test: own window");
            own.setSize(200, 200);
            windows.add(own);
            own.setVisible(true);
            d.into(own);
            return d.watch();
        });
        drainEdt();
        assertFalse(d.guard.armed(), "placed and left alone for an EDT turn");
        onEdt(() -> {
            d.out(); // the person closes it
            return null;
        });
        drainEdt();
        assertEquals(0, d.redocks.get(), "a close after startup is never re-docked");
    }

    @Test
    void aBackTabThatNeverShowsIsLeftAloneAfterAnEdtTurn() throws Exception
    {
        // Review of #349, case B: TAKX puts the panel in its main window behind another panel's tab, so it never
        // shows. Later the person collapses it, or the test hook hides it.
        final Dock d = dock();
        final JPanel backTab = onEdt(() -> {
            final JPanel tab = new JPanel(new BorderLayout());
            tab.setVisible(false); // the hidden tab
            d.main.getContentPane().add(tab, BorderLayout.CENTER);
            tab.add(d.holder, BorderLayout.CENTER);
            d.main.validate();
            return tab;
        });
        onEdt(d::watch);
        assertFalse(onEdt(d.panel::isShowing), "the back tab isn't showing");
        assertSame(d.main, d.window());
        drainEdt();
        assertFalse(d.guard.armed(), "placed and left alone for an EDT turn");
        onEdt(() -> {
            backTab.remove(d.holder); // collapsed or hidden later
            return null;
        });
        drainEdt();
        assertEquals(0, d.redocks.get(), "a collapse after startup is never re-docked");
    }

    @Test
    void afterAReDockTheFlapWindowIsNotYetSettled() throws Exception
    {
        // After a re-dock, the next panel's re-dock can push this one out of the shared flap window again before TAKX
        // can move it to the main window, already queued when the re-dock ran: the guard stays armed until the panel
        // is in the main window (or has stayed in the flap across another check, #351).
        final Dock d = dock();
        final List<Object[]> seen = new ArrayList<>();
        d.onRedock = () -> {
            d.into(d.flap);
            if (d.redocks.get() == 1)
            {
                SwingUtilities.invokeLater(d::out); // the next panel's re-dock pushes it out
            }
            else
            {
                SwingUtilities.invokeLater(() -> {
                    seen.add(d.state());
                    d.out(); // moved out and back within one EDT turn: not a drop
                    d.into(d.flap);
                    SwingUtilities.invokeLater(() -> {
                        seen.add(d.state());
                        d.intoMainBehindATab(); // TAKX's move into the main window
                    });
                });
            }
        };
        onEdt(() -> {
            d.loadQueued();
            return d.dock();
        });
        drainEdt();
        drainEdt();
        drainEdt();
        assertEquals(2, d.redocks.get(), "pushed out again before it settled: re-docked again, and only then");
        assertEquals(2, seen.size());
        assertEquals(true, seen.get(0)[2], "back in the flap window after the second re-dock: not settled");
        assertSame(d.flap, seen.get(1)[0]);
        assertEquals(true, seen.get(1)[2], "out and back in the flap within a turn: not settled yet");
        assertSame(d.main, d.window());
        assertFalse(d.guard.armed(), "in the main window, even behind another tab: settled");
    }

    @Test
    void afterAReDockAnotherWindowSettlesIt() throws Exception
    {
        // A re-docked panel that TAKX then puts in a window other than its flap (popped out by the layout) settles,
        // and a later close is left alone.
        final Dock d = dock();
        final JDialog own = onEdt(() -> {
            final JDialog w = new JDialog(d.main, "dock guard test: popped out after a re-dock");
            w.setSize(200, 200);
            windows.add(w);
            w.setVisible(true);
            return w;
        });
        d.redockThenMove(() -> d.into(own));
        onEdt(() -> {
            d.loadQueued();
            return d.dock();
        });
        drainEdt();
        assertEquals(1, d.redocks.get());
        assertEquals(true, d.beforeMove[2], "in the flap window right after the re-dock: not settled");
        assertSame(own, d.window());
        assertEquals(false, d.afterCheck[2], "in another window than the re-dock's: settled at the first check");
        onEdt(() -> {
            d.out();
            return null;
        });
        drainEdt();
        assertEquals(1, d.redocks.get(), "a close after settling is never re-docked");
    }

    @Test
    void aPanelFirstPlacedInTheMainWindowSettlesThereAgainAfterAReDock() throws Exception
    {
        // The panel's first window is TAKX's main window, the load drops it, the re-dock opens it in the flap, and
        // TAKX moves it back into the main window behind another tab: the main window settles it, although it was
        // its first window too.
        final Dock d = dock();
        d.redockThenMove(d::intoMainBehindATab);
        onEdt(() -> {
            d.loadQueued();
            d.into(d.main);
            return d.watch();
        });
        drainEdt();
        assertEquals(1, d.redocks.get());
        assertSame(d.flap, d.beforeMove[0]);
        assertEquals(true, d.beforeMove[2], "in the flap window right after the re-dock: not settled");
        assertSame(d.main, d.window());
        assertEquals(false, d.afterCheck[2], "back in the main window: settled at the first check");
    }

    @Test
    void aReDockStraightIntoTheMainWindowSettlesThere() throws Exception
    {
        // If the re-dock itself puts the panel in TAKX's main window (behind another tab), that is where it belongs:
        // settled, and a later collapse is left alone.
        final Dock d = dock();
        final JPanel tab = onEdt(() -> {
            final JPanel t = new JPanel(new BorderLayout());
            t.setVisible(false);
            d.main.getContentPane().add(t, BorderLayout.CENTER);
            d.main.validate();
            return t;
        });
        d.onRedock = () -> {
            d.out();
            tab.add(d.holder, BorderLayout.CENTER);
            d.main.validate();
            SwingUtilities.invokeLater(() -> d.afterCheck = d.state()); // after the guard's first check
        };
        onEdt(() -> {
            d.loadQueued();
            return d.dock();
        });
        drainEdt();
        assertEquals(1, d.redocks.get());
        assertSame(d.main, d.window());
        assertEquals(false, d.afterCheck[2], "re-docked into the main window: settled at the first check");
        onEdt(() -> {
            d.out();
            return null;
        });
        drainEdt();
        assertEquals(1, d.redocks.get(), "a collapse after settling is never re-docked");
    }

    @Test
    void aReDockIntoThePanelsOwnWindowSettlesThereAfterAnotherCheck() throws Exception
    {
        // Review of #349 round 2, case C: the panel opens in a window of its own (a descriptor with an externalized
        // rect), the load drops it, and the re-dock opens it in its own window again, which TAKX never moves. That
        // window is neither the main window nor another one than the re-dock's, so it must settle by staying there;
        // a later close by the person is never re-docked.
        final Dock d = dock();
        final JDialog own = onEdt(() -> {
            final JDialog w = new JDialog(d.main, "dock guard test: own window");
            w.setSize(200, 200);
            windows.add(w);
            w.setVisible(true);
            return w;
        });
        d.onRedock = () -> d.into(own);
        onEdt(() -> {
            d.loadQueued();
            d.into(own);
            return d.watch();
        });
        drainEdt();
        assertEquals(1, d.redocks.get(), "re-docked once");
        assertSame(own, d.window(), "back in its own window");
        drainEdt();
        assertFalse(d.guard.armed(), "stayed in the re-dock's window across another check: settled");
        onEdt(() -> {
            d.out(); // the person closes it
            return null;
        });
        drainEdt();
        assertEquals(1, d.redocks.get(), "a close after settling is never re-docked");
        assertEquals(null, d.window());
    }

    @Test
    void aReDockThatStaysInTheSharedFlapWindowSettlesThereAfterAnotherCheck() throws Exception
    {
        // Review of #349 round 2, case D: the re-dock opens the panel in TAKX's shared side (flap) window and TAKX
        // never moves it into the main window. Once it has stayed there across another check it is settled; a later
        // close by the person is never re-docked.
        final Dock d = dock();
        onEdt(() -> {
            d.loadQueued();
            return d.dock();
        });
        drainEdt();
        assertEquals(1, d.redocks.get(), "re-docked once");
        assertSame(d.flap, d.window(), "back in the flap window, and TAKX leaves it there");
        drainEdt();
        assertFalse(d.guard.armed(), "stayed in the re-dock's window across another check: settled");
        onEdt(() -> {
            d.out(); // the person closes it
            return null;
        });
        drainEdt();
        assertEquals(1, d.redocks.get(), "a close after settling is never re-docked");
        assertEquals(null, d.window());
    }

    @Test
    void guardingSaysWhetherAGuardMayStillReDockThePanel() throws Exception
    {
        // #353: the dev runtime's test hook reports this (dockGuarded), so a test that shows a panel right after
        // startup can wait until no guard can re-dock a panel over it.
        final Dock d = dock();
        assertFalse(onEdt(() -> DockGuard.guarding(d.panel)), "never docked: no guard");
        d.redockThenMove(() -> d.into(d.main));
        final Runnable redock = d.onRedock;
        final List<Boolean> whileReDocking = new ArrayList<>();
        d.onRedock = () -> {
            whileReDocking.add(DockGuard.guarding(d.panel));
            redock.run();
        };
        assertTrue(onEdt(() -> {
            d.loadQueued();
            d.dock();
            return DockGuard.guarding(d.panel);
        }), "just docked: guarded");
        drainEdt();
        assertEquals(1, d.redocks.get());
        assertEquals(List.of(true), whileReDocking, "guarded while it re-docks");
        assertSame(d.main, d.window());
        assertFalse(onEdt(() -> DockGuard.guarding(d.panel)), "settled in the main window: no longer guarded");

        final Dock never = dock();
        onEdt(never::watch); // the dock didn't put it in any window: the guard waits for its first placement
        drainEdt();
        assertTrue(onEdt(() -> DockGuard.guarding(never.panel)), "not placed yet: still guarded");
        never.destroyed.set(true);
        onEdt(() -> {
            never.into(never.flap); // any hierarchy change: the guard sees the panel was destroyed
            return null;
        });
        assertFalse(onEdt(() -> DockGuard.guarding(never.panel)), "destroyed: no longer guarded");
    }

    /** EDT. The guards listening on {@code panel}, in the order they were added. */
    private static List<DockGuard> guardsOn(JComponent panel)
    {
        final List<DockGuard> guards = new ArrayList<>();
        for (Object l : panel.getHierarchyListeners()) if (l instanceof DockGuard) guards.add((DockGuard) l);
        return guards;
    }
}
