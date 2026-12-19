package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javafx.application.Platform;

import javax.swing.SwingUtilities;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Panels without a core bridge (#188) in real WebViews: src/test/resources/corelessweb never touches
 * {@code window._takx}; it reports through its custom bridge {@code window.probe} (a {@link TestBridge}), and keeps
 * what it saw in {@code window.__seen} for a panel with no bridge at all. Needs a display (CI runs it under xvfb-run).
 */
class CorelessPanelFxTest
{
    private static final Duration LOAD = Duration.ofSeconds(30);
    private static final String PAGE = "corelessweb";

    /**
     * Custom bridges only: no window._takx at all, and everything else as with a core bridge: window._takxPanel, the
     * custom bridge before takxready, events on the channel, across a hash route (the channel's anchor is
     * _takxPanel), queued while paused, and again after a reload.
     */
    @Test
    void customBridgesOnlyPanelHasNoTakxAndKeepsEverythingElse() throws Exception
    {
        final TestBridge probe = new TestBridge();
        final java.util.List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        final ReactivePanel p = onEdt(() -> {
            final ReactivePanel x = ReactivePanel.builder("coreless", CorelessPanelFxTest.class).webRoot(PAGE)
                    .addBridge("probe", probe).build();
            x.setBridgeInterceptor((d, method, call) -> {
                calls.add(d.owner() + "/" + d.name() + "." + method);
                return call.run();
            });
            return x;
        });
        try
        {
            await("takxready", () -> !probe.ready.isEmpty());
            final String ready = probe.ready.get(0);
            assertTrue(ready.contains("\"takx\":\"undefined\""), "the page has a window._takx: " + ready);
            assertTrue(ready.contains("\"takxOwn\":false"), "window has an own _takx property: " + ready);
            assertTrue(ready.contains("\"panel\":\"object\""), "no window._takxPanel: " + ready);
            assertTrue(ready.contains("\"probe\":\"eventReceived,ready\""), "the custom bridge: " + ready);
            assertEquals(List.of("probe"), p.bridgeNames());
            assertEquals(1, p.injections());
            assertTrue(p.holdsBridge());
            // The runtime's test class path has no bridge jar: nothing to check against (BridgeJarVersionTest).
            assertEquals(RuntimeCompatibility.Status.SKIPPED, p.compatibility().status());
            assertTrue(calls.contains("coreless/probe.ready"), "the single entry point saw the call: " + calls);
            assertTrue(calls.stream().noneMatch(c -> c.contains("/_takx.")), "a call to _takx: " + calls);

            int before = probe.events.size();
            p.emit("ping", "{\"n\":1}");
            awaitEvent(probe, before, "ping {\"n\":1}");

            // A route change moves the location but keeps the page: it still holds the channel.
            p.emit("route", "\"#/next\"");
            await("the route", () -> String.valueOf(p.bridgeLocation()).endsWith("#/next"));
            before = probe.events.size();
            p.emit("ping", "2");
            awaitEvent(probe, before, "ping 2");

            // Paused: queued, then delivered on resume (#186).
            onEdt(() -> {
                p.pause();
                return null;
            });
            before = probe.events.size();
            p.emit("ping", "3");
            await("queued", () -> p.pausedQueueSize() == 1);
            Thread.sleep(300);
            assertFalse(probe.eventsSince(before).contains("ping 3"), "delivered while paused");
            onEdt(() -> {
                p.resume();
                return null;
            });
            awaitEvent(probe, before, "ping 3");

            // A reload is a new page: injected again, without _takx again, and the channel opens to it.
            p.emit("reload", null);
            await("the second page", () -> probe.ready.size() == 2 && p.injections() == 2);
            assertTrue(probe.ready.get(1).contains("\"takx\":\"undefined\""), probe.ready.get(1));
            before = probe.events.size();
            p.emit("ping", "4");
            awaitEvent(probe, before, "ping 4");
        } finally
        {
            destroy(p);
        }
        assertFalse(p.holdsBridge());
    }

    /** No bridge at all: allowed; the page gets _takxPanel, takxready and its events, and nothing else. */
    @Test
    void panelWithoutAnyBridgeLoadsAndGetsEvents() throws Exception
    {
        final ReactivePanel p = onEdt(() -> ReactivePanel.builder("bridgeless", CorelessPanelFxTest.class)
                .webRoot(PAGE).build());
        try
        {
            await("takxready", () -> "1".equals(page(p, "String(window.__seen && window.__seen.ready)")));
            final String ready = page(p, "window.__seen.readyJson");
            assertTrue(ready.contains("\"takx\":\"undefined\""), ready);
            assertTrue(ready.contains("\"panel\":\"object\""), ready);
            assertTrue(ready.contains("\"probe\":null"), ready);
            assertEquals(List.of(), p.bridgeNames());
            assertTrue(p.holdsBridge(), "the panel's own _takxPanel object is held until destroy");
            p.emit("ping", "5");
            await("the event", () -> page(p, "window.__seen.events.join('|')").contains("ping 5"));
        } finally
        {
            destroy(p);
        }
        assertFalse(p.holdsBridge());
    }

    /**
     * A plugin without a core bridge is still refused by a runtime of another major.minor (#188): the version comes
     * from the takx-reactive bridge jar in the plugin's class loader. The page never loads, the error page shows.
     */
    @Test
    void customBridgesOnlyPluginOnAnotherRuntimeLineGetsTheErrorPage(@TempDir Path dir) throws Exception
    {
        try (URLClassLoader plugin = BridgeJarFixture.loaderWithBridgeJar(dir, "9.9.0"))
        {
            final Class<?> anchor = plugin.loadClass(BridgeJarFixture.ANCHOR);
            final TestBridge probe = new TestBridge();
            final ReactivePanel p = onEdt(() -> ReactivePanel.builder("coreless-bad", anchor).webRoot(PAGE)
                    .addBridge("probe", probe).build());
            try
            {
                assertEquals(RuntimeCompatibility.Status.INCOMPATIBLE, p.compatibility().status());
                assertEquals("9.9.0", p.compatibility().bridgeVersion());
                await("the error page", () -> {
                    final String t = page(p, "(document.getElementById('takx-version-error') && document.body.textContent) || ''");
                    return t.contains("9.9.0") && t.contains(ReactiveRuntime.version());
                });
                Thread.sleep(300);
                assertEquals(0, p.injections(), "bridges injected into the error page");
                assertTrue(probe.ready.isEmpty(), "the plugin's page ran");
            } finally
            {
                destroy(p);
            }
        }
    }

    /** The same plugin built against this runtime's line loads normally. */
    @Test
    void customBridgesOnlyPluginOnItsRuntimeLineLoads(@TempDir Path dir) throws Exception
    {
        try (URLClassLoader plugin = BridgeJarFixture.loaderWithBridgeJar(dir, ReactiveRuntime.version()))
        {
            final Class<?> anchor = plugin.loadClass(BridgeJarFixture.ANCHOR);
            final TestBridge probe = new TestBridge();
            final ReactivePanel p = onEdt(() -> ReactivePanel.builder("coreless-good", anchor).webRoot(PAGE)
                    .addBridge("probe", probe).build());
            try
            {
                assertEquals(RuntimeCompatibility.Status.COMPATIBLE, p.compatibility().status());
                await("takxready", () -> !probe.ready.isEmpty());
                assertTrue(probe.ready.get(0).contains("\"takx\":\"undefined\""), probe.ready.get(0));
            } finally
            {
                destroy(p);
            }
        }
    }

    private static void awaitEvent(TestBridge probe, int before, String event) throws InterruptedException
    {
        await("event " + event, () -> probe.eventsSince(before).contains(event));
    }

    /** Evaluates {@code js} in the panel's page on the JavaFX thread; "" before there is a page. */
    private static String page(ReactivePanel p, String js)
    {
        final FutureTask<String> t = new FutureTask<>(() -> {
            final javafx.scene.web.WebView v = PanelFx.webView(p);
            return v == null ? "" : String.valueOf(v.getEngine().executeScript(js));
        });
        Platform.runLater(t);
        try
        {
            return t.get(10, TimeUnit.SECONDS);
        } catch (Exception e)
        {
            return "";
        }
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
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(20);
        }
    }
}
