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
 * putting it nowhere; the guard must put it back then, and only then.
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
    }

    private Dock dock() throws Exception
    {
        return onEdt(Dock::new);
    }

    @Test
    void aPanelDroppedBeforeItSettledIsDockedAgain() throws Exception
    {
        final Dock d = dock();
        onEdt(d::dock);
        drainEdt();
        assertTrue(d.guard.armed(), "in the flap window, the panel hasn't settled yet");
        onEdt(() -> {
            d.out(); // TAKX's layout load
            return null;
        });
        drainEdt();
        assertEquals(1, d.redocks.get(), "re-docked once");
        assertSame(d.flap, d.window(), "back in the flap window");
        assertTrue(onEdt(d.panel::isShowing));
        assertTrue(d.guard.armed(), "still not settled: TAKX's move to the main window comes next");
        onEdt(() -> {
            d.into(d.main); // TAKX's move of a pinned panel into the main window
            return null;
        });
        drainEdt();
        assertFalse(d.guard.armed(), "settled in the main window");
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
        assertTrue(d.guard.armed());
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
        onEdt(d::dock);
        onEdt(() -> {
            // The plugin's stop(): removeComponent, then destroy, in one EDT task.
            d.out();
            d.destroyed.set(true);
            return null;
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
        onEdt(d::dock);
        onEdt(() -> {
            d.out();
            return null;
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
        final DockGuard first = onEdt(d::dock);
        final DockGuard second = onEdt(d::dock);
        assertFalse(first.armed(), "the earlier dock call's guard is gone");
        assertTrue(second.armed());
        onEdt(() -> {
            d.out();
            return null;
        });
        drainEdt();
        assertEquals(1, d.redocks.get(), "one guard, one re-dock");
        assertEquals(1, onEdt(() -> countListeners(d.panel)), "one hierarchy listener left on the panel");
    }

    private static int countListeners(JComponent panel)
    {
        int n = 0;
        for (Object l : panel.getHierarchyListeners()) if (l instanceof DockGuard) n++;
        return n;
    }
}
