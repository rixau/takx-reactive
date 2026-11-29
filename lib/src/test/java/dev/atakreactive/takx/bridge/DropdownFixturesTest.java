package dev.atakreactive.takx.bridge;

import gov.takx.api.ui.IUISpaceManager;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.awt.Canvas;
import java.awt.Component;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code closeDropdown} (#52, BHV-HO-21, docs/decisions/29-panel-hooks.md item 2) against a fake TAKX UI space: one
 * EDT task per call, checked when it runs; hides only a live, showing panel; idempotent; never throws; never waits.
 */
class DropdownFixturesTest
{
    /** A component whose showing state the test sets (no window or display needed). */
    static final class Shown extends Canvas
    {
        volatile boolean showing = true;

        @Override
        public boolean isShowing()
        {
            return showing;
        }
    }

    /** The panel view the domain sees. */
    static final class Panel implements BridgeContext.PanelAccess
    {
        final Shown component = new Shown();
        volatile boolean destroyed;

        @Override
        public boolean isDestroyed()
        {
            return destroyed;
        }

        @Override
        public boolean isPaused()
        {
            return !component.showing;
        }

        @Override
        public Component component()
        {
            return component;
        }
    }

    /** Records IUISpaceManager calls (thread included); toggleComponent hides a showing component, as TAKX's does. */
    static final class Ui
    {
        final List<String> calls = new CopyOnWriteArrayList<>();
        volatile RuntimeException fail;
        final IUISpaceManager proxy = (IUISpaceManager) Proxy.newProxyInstance(IUISpaceManager.class.getClassLoader(),
                new Class<?>[] {IUISpaceManager.class}, (p, m, args) -> {
                    if (m.getDeclaringClass() == Object.class) return m.invoke(this, args);
                    calls.add(m.getName() + (SwingUtilities.isEventDispatchThread() ? "@edt" : "@other"));
                    if (fail != null) throw fail;
                    if (m.getName().equals("toggleComponent") && args[0] instanceof Shown s) s.showing = !s.showing;
                    return null;
                });
    }

    private static TakxBridge bridge(Ui ui, Panel panel)
    {
        final Map<Class<?>, Object> services = ui == null ? Map.of() : Map.of(IUISpaceManager.class, ui.proxy);
        final TakxBridge b = new TakxBridge(() -> "5.8.0", TakxServices.withFakes(null, services));
        if (panel != null) b.ctx.attach("my-plugin", new FakeTarget(), panel);
        return b;
    }

    @Test
    void closeHidesAShowingPanelOnTheEdt() throws Exception
    {
        final Ui ui = new Ui();
        final Panel panel = new Panel();
        final TakxBridge b = bridge(ui, panel);
        Fixtures.run("methods/closeDropdown.json", c -> {
            assertTrue(((List<?>) c.get("args")).isEmpty());
            panel.component.showing = true;
            ui.calls.clear();
            b.closeDropdown();
            Edt.drain();
            assertEquals(List.of("toggleComponent@edt"), ui.calls);
            assertTrue(!panel.component.showing);
        });
    }

    @Test
    void twiceInARowHidesOnce() throws Exception
    {
        final Ui ui = new Ui();
        final Panel panel = new Panel();
        final TakxBridge b = bridge(ui, panel);
        b.closeDropdown();
        b.closeDropdown();
        Edt.drain();
        assertEquals(List.of("toggleComponent@edt"), ui.calls);
    }

    @Test
    void checksWhenTheTaskRunsNotWhenCalled() throws Exception
    {
        final Ui ui = new Ui();
        final Panel panel = new Panel();
        final TakxBridge b = bridge(ui, panel);
        // Showing when called, collapsed by the time the EDT gets to it: nothing.
        final CountDownLatch hold = new CountDownLatch(1);
        SwingUtilities.invokeLater(() -> {
            try
            {
                hold.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
        });
        b.closeDropdown();
        panel.component.showing = false;
        hold.countDown();
        Edt.drain();
        assertEquals(List.of(), ui.calls);
    }

    @Test
    void neverTouchesACollapsedRemovedOrDestroyedPanel() throws Exception
    {
        final Ui ui = new Ui();
        final Panel panel = new Panel();
        final TakxBridge b = bridge(ui, panel);
        panel.component.showing = false; // collapsed, or removed from the UI space
        b.closeDropdown();
        Edt.drain();
        assertEquals(List.of(), ui.calls);

        panel.component.showing = true;
        panel.destroyed = true;
        b.closeDropdown();
        Edt.drain();
        assertEquals(List.of(), ui.calls);

        final Panel other = new Panel();
        final TakxBridge b2 = bridge(ui, other);
        Edt.run(b2.ctx::panelDestroyed); // the bridge's own destroy hook ran
        b2.closeDropdown();
        Edt.drain();
        assertEquals(List.of(), ui.calls);
    }

    @Test
    void neverThrowsIntoThePage() throws Exception
    {
        // No panel yet, and no TAKX UI space.
        bridge(null, null).closeDropdown();
        bridge(null, new Panel()).closeDropdown();
        // TAKX throws on the EDT: logged there, nothing reaches the caller.
        final Ui ui = new Ui();
        ui.fail = new IllegalStateException("TAKX said no");
        final TakxBridge b = bridge(ui, new Panel());
        b.closeDropdown();
        Edt.drain();
        assertEquals(List.of("toggleComponent@edt"), ui.calls);
    }

    /** The threading rule: the call returns while the EDT is busy; it never waits for it. */
    @Test
    void returnsAtOnceWhileTheEdtIsBusy() throws Exception
    {
        final Ui ui = new Ui();
        final Panel panel = new Panel();
        final TakxBridge b = bridge(ui, panel);
        final CountDownLatch hold = new CountDownLatch(1);
        SwingUtilities.invokeLater(() -> {
            try
            {
                hold.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
        });
        final long t0 = System.nanoTime();
        b.closeDropdown();
        final long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(ms < 1_000, "closeDropdown waited " + ms + " ms for the EDT");
        assertEquals(List.of(), ui.calls);
        hold.countDown();
        Edt.drain();
        assertEquals(List.of("toggleComponent@edt"), ui.calls);
    }
}
