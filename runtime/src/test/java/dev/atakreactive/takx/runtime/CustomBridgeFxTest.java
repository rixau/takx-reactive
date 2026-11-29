package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Custom bridges in real WebViews (#10): each panel's page gets its own object under the same name, before
 * takxready, on every load; the panel holds it strongly until destroyed; console lines are tagged per panel.
 * Needs a display (CI runs it under xvfb-run).
 */
class CustomBridgeFxTest
{
    private static final Duration LOAD = Duration.ofSeconds(30);
    private static final List<String> console = new CopyOnWriteArrayList<>();

    private static ReactivePanel panel(String owner, TestBridge core, Object shared) throws Exception
    {
        return onEdt(() -> ReactivePanel.builder(owner, CustomBridgeFxTest.class).webRoot("testweb").bridge(core)
                .addBridge("shared", shared)
                .consoleSink((o, p, m, s, l) -> console.add(o + "/" + p + "|" + m)).build());
    }

    @Test
    void sameNameOnThreePanelsGivesEachPageItsOwnObject() throws Exception
    {
        // Two plugins, and two panels of the first plugin, all with a bridge named "shared".
        final NamedBridge a = new NamedBridge("a");
        final NamedBridge a2 = new NamedBridge("a2");
        final NamedBridge b = new NamedBridge("b");
        final TestBridge ca = new TestBridge();
        final TestBridge ca2 = new TestBridge();
        final TestBridge cb = new TestBridge();
        final ReactivePanel pa = panel("custom-a", ca, a);
        final ReactivePanel pa2 = panel("custom-a", ca2, a2);
        final ReactivePanel pb = panel("custom-b", cb, b);
        try
        {
            await("three pages", () -> !ca.ready.isEmpty() && !ca2.ready.isEmpty() && !cb.ready.isEmpty());
            // Already there when takxready fired, each page with its own object.
            assertTrue(ca.ready.get(0).contains("\"sharedAtReady\":\"a\""), ca.ready.get(0));
            assertTrue(ca2.ready.get(0).contains("\"sharedAtReady\":\"a2\""), ca2.ready.get(0));
            assertTrue(cb.ready.get(0).contains("\"sharedAtReady\":\"b\""), cb.ready.get(0));
            assertEquals(List.of("shared"), pa.bridgeNames());

            assertEquals("a", call(pa, ca));
            assertEquals("a2", call(pa2, ca2));
            assertEquals("b", call(pb, cb));
            // Each object was called only by its own page (once at takxready, once by call-bridge).
            assertEquals(2, a.calls.get());
            assertEquals(2, a2.calls.get());
            assertEquals(2, b.calls.get());

            // Console: tagged with the plugin and the panel; two panels of one plugin are told apart.
            assertEquals("testweb", pa.panelName());
            assertEquals("testweb-2", pa2.panelName());
            assertEquals("testweb", pb.panelName());
            await("tagged console lines", () -> console.contains("custom-a/testweb|bridge shared says a")
                    && console.contains("custom-a/testweb-2|bridge shared says a2")
                    && console.contains("custom-b/testweb|bridge shared says b"));
            assertFalse(console.stream().anyMatch(l -> l.startsWith("custom-a/testweb|") && l.contains("says a2")));
            assertFalse(console.stream().anyMatch(l -> l.startsWith("custom-b/") && l.contains("says a")));
            assertTrue(pa.panelConsoleLines() > 0 && pa2.panelConsoleLines() > 0);
        } finally
        {
            destroy(pa);
            destroy(pa2);
            destroy(pb);
        }
    }

    /**
     * A page that owns {@code window.trap} with a throwing setter: that one custom bridge fails, logged, and nothing
     * else does. {@code _takx} was already set when it was tried, the next custom bridge still arrives, and
     * {@code takxready} fires.
     */
    @Test
    void oneFailingCustomBridgeNeverStopsTheCoreBridgeOrTheOthers() throws Exception
    {
        final TestBridge core = new TestBridge();
        final ReactivePanel p = onEdt(() -> ReactivePanel.builder("custom-trap", CustomBridgeFxTest.class)
                .webRoot("trapweb").bridge(core)
                .addBridge("trap", new NamedBridge("t"))
                .addBridge("shared", new NamedBridge("s"))
                .consoleSink((o, pn, m, s, l) -> console.add(o + "/" + pn + "|" + m)).build());
        try
        {
            await("takxready despite the trapped name", () -> !core.ready.isEmpty());
            final String json = core.ready.get(0);
            assertTrue(json.contains("\"trapSawTakx\":true"), "the trap was tried before _takx was set: " + json);
            assertTrue(json.contains("\"sharedAtReady\":\"s\""), "the next custom bridge is missing: " + json);
            assertEquals(1, p.injections());
            assertEquals("s", call(p, core));
        } finally
        {
            destroy(p);
        }
    }

    /** A reload is a new page: the custom bridge is set again, before takxready. */
    @Test
    void customBridgeIsInjectedAgainOnEveryLoadBeforeTakxready() throws Exception
    {
        final TestBridge core = new TestBridge();
        final ReactivePanel p = panel("custom-reload", core, new NamedBridge("r"));
        try
        {
            await("first load", () -> core.ready.size() == 1);
            p.emit("reload", null);
            await("second load", () -> core.ready.size() == 2);
            assertEquals(2, p.injections());
            assertTrue(core.ready.get(1).contains("\"sharedAtReady\":\"r\""), core.ready.get(1));
            assertEquals("r", call(p, core));
        } finally
        {
            destroy(p);
        }
    }

    /**
     * WebKit only holds Java objects given to setMember weakly (FINDINGS gotcha 5). The panel holds its custom
     * bridges strongly while it lives, so the page can still call one after GC; destroy() lets it go.
     */
    @Test
    void panelHoldsCustomBridgesStronglyUntilDestroyed() throws Exception
    {
        final TestBridge core = new TestBridge();
        NamedBridge only = new NamedBridge("kept");
        final WeakReference<NamedBridge> ref = new WeakReference<>(only);
        final ReactivePanel p = panel("custom-gc", core, only);
        only = null; // the panel is the only holder now
        try
        {
            await("the page", () -> !core.ready.isEmpty());
            for (int i = 0; i < 5; i++)
            {
                System.gc();
                Thread.sleep(50);
            }
            assertNotNull(ref.get(), "custom bridge collected while the panel lives");
            assertEquals("kept", call(p, core));
        } finally
        {
            destroy(p);
        }
        assertFalse(p.holdsBridge());
        assertEquals(List.of(), p.bridgeNames());
        // The page is blanked on the FX thread; then nothing in the panel keeps the bridge.
        final long deadline = System.nanoTime() + LOAD.toNanos();
        while (ref.get() != null && System.nanoTime() < deadline)
        {
            System.gc();
            Thread.sleep(100);
        }
        assertNull(ref.get(), "the destroyed panel still keeps its custom bridge reachable");
    }

    /**
     * A JS method that exists only as a default method of a public interface (#44's per-domain bridge layout) is
     * callable from the page like any other public method.
     */
    @Test
    void defaultInterfaceMethodsAreCallableFromThePage() throws Exception
    {
        final DefaultMethodBridge shared = new DefaultMethodBridge("from-default");
        final TestBridge core = new TestBridge();
        final ReactivePanel p = panel("custom-default", core, shared);
        try
        {
            await("the page", () -> !core.ready.isEmpty());
            assertTrue(core.ready.get(0).contains("\"sharedAtReady\":\"from-default\""), core.ready.get(0));
            assertEquals("from-default", call(p, core));
            assertEquals(2, shared.calls.get());
        } finally
        {
            destroy(p);
        }
    }

    /** Asks the page to call window.shared.who() and returns what it got. */
    private static String call(ReactivePanel p, TestBridge core) throws Exception
    {
        final int before = core.events.size();
        p.emit("call-bridge", "{\"name\":\"shared\"}");
        await("the page's call-bridge reply", () -> core.events.subList(before, core.events.size()).stream()
                .anyMatch(e -> e.startsWith("bridge ")));
        return core.events.subList(before, core.events.size()).stream().filter(e -> e.startsWith("bridge "))
                .findFirst().orElseThrow().substring("bridge ".length());
    }

    private static void destroy(ReactivePanel p) throws Exception
    {
        onEdt(() -> {
            p.destroy();
            return null;
        });
    }

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(60, TimeUnit.SECONDS);
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException
    {
        final long deadline = System.nanoTime() + LOAD.toNanos();
        while (!condition.getAsBoolean())
        {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what + "; console " + console);
            Thread.sleep(20);
        }
    }
}
