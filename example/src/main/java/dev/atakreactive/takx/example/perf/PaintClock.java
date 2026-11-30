package dev.atakreactive.takx.example.perf;

import javax.swing.JComponent;
import javax.swing.RepaintManager;
import java.awt.Component;
import java.awt.Container;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;

/**
 * The common "painted" point of the Perf harness's latency probe (#103, review round 1 on PR #127): <b>the end of the
 * Swing paint pass on the EDT that put the pixels into TAKX's window</b>, for both panels.
 * <ul>
 * <li>Native: the table's renderer drew the probe's new title in this pass ({@link #afterThisPass}).</li>
 * <li>React: the page reports at its second animation frame after React committed the title (the WebView has
 * produced the frame); the sample ends at the first pass that paints the panel's {@code JFXPanel} after a repaint the
 * {@code JFXPanel} requested after that report ({@link #afterNextJfxPaint}). That includes the hop a WebView adds on
 * the desktop: the JavaFX pulse renders the scene into the JFXPanel's image, which asks Swing to repaint, and the EDT
 * paints it. It can be late by at most one JavaFX pulse (the report comes one frame after the commit's frame).</li>
 * </ul>
 * Works by wrapping Swing's {@link RepaintManager} while a perf session runs ({@link #install}): it notes when the
 * JFXPanel asks for a repaint and runs the waiters after {@code paintDirtyRegions}. It installs only over Swing's own
 * {@code RepaintManager}; if TAKX had its own, it doesn't, and {@link #installed} is false (the JSON says which point
 * was used). EDT for install/uninstall.
 */
public final class PaintClock
{
    private static volatile Manager manager;
    private static RepaintManager previous;

    private PaintClock()
    {
    }

    /** Installs the clock over Swing's RepaintManager, watching {@code reactPanel}'s JFXPanel. EDT. */
    public static boolean install(Component reactPanel)
    {
        if (manager != null) return true;
        final RepaintManager current = RepaintManager.currentManager((JComponent) null);
        if (current.getClass() != RepaintManager.class) return false;
        final Manager m = new Manager(findJfxPanel(reactPanel));
        previous = current;
        RepaintManager.setCurrentManager(m);
        manager = m;
        return true;
    }

    /** Puts Swing's RepaintManager back. EDT. */
    public static void uninstall()
    {
        if (manager == null) return;
        RepaintManager.setCurrentManager(previous);
        manager = null;
        previous = null;
    }

    public static boolean installed()
    {
        return manager != null;
    }

    /** {@code stamp} gets the wall-clock ms at the end of the paint pass that is running now (EDT, during paint). */
    public static boolean afterThisPass(LongConsumer stamp)
    {
        final Manager m = manager;
        if (m == null) return false;
        m.thisPass.add(stamp);
        return true;
    }

    /**
     * {@code stamp} gets the wall-clock ms at the end of the first paint pass that paints the JFXPanel after a repaint
     * it requested from now on. Any thread. False (nothing registered) without the clock or a JFXPanel.
     */
    public static boolean afterNextJfxPaint(LongConsumer stamp)
    {
        final Manager m = manager;
        if (m == null || m.jfx == null) return false;
        m.waiters.add(new Waiter(m.jfxDirty.get(), stamp));
        return true;
    }

    /** The panel's JFXPanel (by class name: the example has no JavaFX on its class path), or null. */
    static JComponent findJfxPanel(Component c)
    {
        if (c instanceof JComponent j && isJfxPanel(c.getClass())) return j;
        if (c instanceof Container k)
        {
            for (Component child : k.getComponents())
            {
                final JComponent f = findJfxPanel(child);
                if (f != null) return f;
            }
        }
        return null;
    }

    private static boolean isJfxPanel(Class<?> k)
    {
        for (Class<?> c = k; c != null; c = c.getSuperclass()) if (c.getName().equals("javafx.embed.swing.JFXPanel")) return true;
        return false;
    }

    /** A React sample waiting for the JFXPanel's paint: it needs a repaint request newer than {@code dirtySeq}. */
    record Waiter(long dirtySeq, LongConsumer stamp)
    {
    }

    /** Swing's RepaintManager plus the two hooks. A named class (Jandex). */
    static final class Manager extends RepaintManager
    {
        final JComponent jfx;
        /** Bumped on every repaint the JFXPanel asks for. */
        final AtomicLong jfxDirty = new AtomicLong();
        /** The last jfxDirty value a pass has started painting. */
        private long painting;
        final List<Waiter> waiters = new CopyOnWriteArrayList<>();
        final List<LongConsumer> thisPass = new CopyOnWriteArrayList<>();

        Manager(JComponent jfx)
        {
            this.jfx = jfx;
        }

        @Override
        public void addDirtyRegion(JComponent c, int x, int y, int w, int h)
        {
            if (c == jfx && jfx != null) jfxDirty.incrementAndGet();
            super.addDirtyRegion(c, x, y, w, h);
        }

        @Override
        public void paintDirtyRegions()
        {
            final long seq = jfxDirty.get();
            final boolean jfxPainted = seq != painting;
            painting = seq;
            super.paintDirtyRegions();
            final long now = System.currentTimeMillis();
            for (LongConsumer c : thisPass) c.accept(now);
            thisPass.clear();
            if (!jfxPainted) return;
            for (Waiter w : waiters)
            {
                if (w.dirtySeq() < seq)
                {
                    waiters.remove(w);
                    w.stamp().accept(now);
                }
            }
        }
    }
}
