package dev.atakreactive.takx.runtime;

import javafx.application.Platform;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import javax.swing.SwingUtilities;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real JavaFX: panels load src/test/resources/testweb from the asset server in a WebView. Needs a display
 * (CI runs it under xvfb-run). The toolkit is started the way TAKX starts it: by the first JFXPanel, on the EDT.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ReactivePanelFxTest
{
    private static final Duration LOAD = Duration.ofSeconds(30);
    /** How long EDT work may take while the FX thread is stalled. EDT code never waits on FX, so far below this. */
    private static final long EDT_BUDGET_MS = 5_000;

    private static final List<String> console = new CopyOnWriteArrayList<>();
    private static TestBridge bridge;
    private static ReactivePanel panel;

    private static ReactivePanel.Builder builder(String owner, TestBridge b)
    {
        return ReactivePanel.builder(owner, ReactivePanelFxTest.class)
                .webRoot("testweb")
                .bridge(b)
                .consoleSink((o, m, s, l) -> console.add(o + "|" + m));
    }

    /** Runs {@code c} on the EDT and waits for it from the test thread, at most {@code ms}. */
    private static <T> T onEdt(Callable<T> c, long ms) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(ms, TimeUnit.MILLISECONDS);
    }

    private static void await(String what, BooleanSupplier condition, Duration timeout) throws InterruptedException
    {
        final long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean())
        {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(20);
        }
    }

    @BeforeAll
    static void firstPanelStartsTheToolkit() throws Exception
    {
        bridge = new TestBridge();
        panel = onEdt(() -> builder("test-plugin", bridge).build(), 60_000);
    }

    @AfterAll
    static void cleanup() throws Exception
    {
        if (panel != null) onEdt(() -> {
            panel.dispose();
            return null;
        }, 10_000);
    }

    @Test
    @Order(1)
    void runtimeInitialisedOnceWithImplicitExitOffAndHttp2LoaderOff()
    {
        final ReactiveRuntime.Diagnostics d = ReactiveRuntime.diagnostics();
        assertEquals(1, d.initCount());
        assertFalse(d.implicitExit(), "Platform.setImplicitExit(false) must be in effect");
        assertEquals("false", d.http2LoaderFlag());
        assertTrue(d.jfxPanels() >= 1);
    }

    @Test
    @Order(2)
    void pageLoadsFromLoopbackAndBridgeIsInjectedBeforeTakxready() throws Exception
    {
        await("takxready -> _takx.ready()", () -> !bridge.ready.isEmpty(), LOAD);
        final String json = bridge.ready.get(0);
        assertTrue(panel.pageUrl().matches("http://127\\.0\\.0\\.1:\\d+/"), panel.pageUrl());
        assertTrue(json.contains("\"href\":\"" + panel.pageUrl() + "\""), json);
        // Secure context: localStorage and crypto.randomUUID work over http://127.0.0.1 (they don't from jar:).
        assertTrue(json.contains("\"secureContext\":true"), json);
        assertTrue(json.contains("\"randomUUID\":true"), json);
        assertTrue(json.contains("\"localStorage\":true"), json);
        assertEquals("JavaFX Application Thread", bridge.readyThread);
        assertEquals(1, panel.injections());
        assertEquals(panel.pageUrl(), panel.bridgeLocation());
    }

    @Test
    @Order(3)
    void consoleIsTaggedWithTheOwningPlugin() throws Exception
    {
        await("console lines", () -> console.contains("test-plugin|takxready received"), LOAD);
        assertTrue(console.contains("test-plugin|test page module ran"), console.toString());
        assertTrue(panel.consoleLines() >= 2);
    }

    @Test
    @Order(4)
    void emitReachesThePage() throws Exception
    {
        onEdt(() -> {
            panel.emit("ping", "{\"n\":1}");
            return null;
        }, EDT_BUDGET_MS);
        await("event round trip", () -> bridge.events.contains("ping {\"n\":1}"), LOAD);
        assertTrue(console.contains("test-plugin|event ping"));
    }

    @Test
    @Order(5)
    void panelMustBeCreatedOnTheEdt()
    {
        assertThrows(IllegalStateException.class, () -> builder("x", new TestBridge()).build());
    }

    /**
     * The threading rule (docs/decisions/0000-write-contract-sync.md): EDT code never waits on the JavaFX thread.
     * With the FX thread stalled, everything the runtime does on the EDT (create a panel, emit, dispose) must still
     * finish. If any of it waited on FX, the EDT would hang here and the test fails.
     */
    @Test
    @Order(6)
    void edtNeverWaitsOnTheFxThread() throws Exception
    {
        final CountDownLatch stalled = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        Platform.runLater(() -> {
            stalled.countDown();
            try
            {
                release.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(stalled.await(10, TimeUnit.SECONDS), "FX thread did not pick up the stall task");
        final TestBridge b = new TestBridge();
        ReactivePanel second;
        try
        {
            final long t0 = System.nanoTime();
            second = onEdt(() -> builder("stalled-fx", b).build(), EDT_BUDGET_MS);
            onEdt(() -> {
                second.emit("x", "{}");
                panel.emit("y", "{}");
                return null;
            }, EDT_BUDGET_MS);
            onEdt(() -> {
                second.dispose();
                second.dispose();
                return null;
            }, EDT_BUDGET_MS);
            final long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(ms < EDT_BUDGET_MS, "EDT work took " + ms + " ms with FX stalled");
        } finally
        {
            release.countDown();
        }
        // The disposed panel never got a page (its WebView task ran after dispose).
        Thread.sleep(500);
        assertEquals(0, second.injections());
    }

    /** The check above is only meaningful if the harness catches an EDT -> FX wait. It does. */
    @Test
    @Order(7)
    void harnessCatchesAnEdtWaitingOnFx() throws Exception
    {
        final CountDownLatch stalled = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        Platform.runLater(() -> {
            stalled.countDown();
            try
            {
                release.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(stalled.await(10, TimeUnit.SECONDS));
        try
        {
            // What a rule violation looks like: the EDT waiting for a result from the FX thread.
            assertThrows(TimeoutException.class, () -> onEdt(() -> {
                final FutureTask<Boolean> onFx = new FutureTask<>(() -> true);
                Platform.runLater(onFx);
                return onFx.get(30, TimeUnit.SECONDS);
            }, 1_000));
        } finally
        {
            release.countDown();
        }
        onEdt(() -> null, 30_000); // EDT free again
    }

    /**
     * A large module bundle finishes after JavaFX reports the page loaded (so after takxready, which the page has
     * to make up for by checking window._takx at startup), and JavaFX's load worker goes back to RUNNING. The page
     * still holds the bridge, and events must still be delivered.
     */
    @Test
    @Order(5)
    void largeBundleThatRunsAfterLoadStillGetsEvents() throws Exception
    {
        final TestBridge b = new TestBridge();
        final ReactivePanel big = onEdt(() -> ReactivePanel.builder("big-plugin", ReactivePanelFxTest.class)
                .webRoot("bigweb").bridge(b).consoleSink((o, m, s, l) -> console.add(o + "|" + m)).build(), EDT_BUDGET_MS);
        try
        {
            await("the large bundle's ready()", () -> !b.ready.isEmpty(), LOAD);
            Thread.sleep(300);
            assertEquals(big.pageUrl(), big.bridgeLocation(), "bridge no longer counted as held");
            big.emit("late", "{\"ok\":true}");
            await("event to the large bundle", () -> b.events.contains("late {\"ok\":true}"), LOAD);
        } finally
        {
            onEdt(() -> {
                big.dispose();
                return null;
            }, EDT_BUDGET_MS);
        }
    }

    /** gotcha 7: removing the last panel must not end the FX runtime; a new panel loads straight away. */
    @Test
    @Order(8)
    void fxRuntimeSurvivesDisposingEveryPanel() throws Exception
    {
        onEdt(() -> {
            panel.dispose();
            return null;
        }, EDT_BUDGET_MS);
        Thread.sleep(300);
        assertFalse(Platform.isImplicitExit());
        final TestBridge b = new TestBridge();
        panel = onEdt(() -> builder("test-plugin", b).build(), EDT_BUDGET_MS);
        await("second panel's takxready", () -> !b.ready.isEmpty(), LOAD);
        assertEquals(1, ReactiveRuntime.diagnostics().initCount());
        assertTrue(ReactiveRuntime.diagnostics().lastJfxPanelMillis() < 1_000,
                "a JFXPanel with the toolkit running should be near-instant");
    }
}
