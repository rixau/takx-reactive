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
                .consoleSink((o, p_, m, s, l) -> console.add(o + "|" + m));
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
        assertTrue(panel.pageUrl().matches("http://127\\.0\\.0\\.1:\\d+/[A-Za-z0-9_-]{43}/"), panel.pageUrl());
        assertTrue(panel.pageUrl().startsWith(panel.origin() + "/"), panel.origin());
        assertTrue(json.contains("\"href\":\"" + panel.pageUrl() + "\""), json);
        // Secure context: localStorage and crypto.randomUUID work over http://127.0.0.1 (they don't from jar:).
        assertTrue(json.contains("\"secureContext\":true"), json);
        assertTrue(json.contains("\"randomUUID\":true"), json);
        assertTrue(json.contains("\"localStorage\":true"), json);
        assertEquals("JavaFX Application Thread", bridge.readyThread);
        assertEquals(1, panel.injections());
        assertEquals(panel.pageUrl(), panel.bridgeLocation());
    }

    /** The SDK's host marker: WebKit's default user agent (still naming JavaFX) plus TakxReactive/<runtime version>. */
    @Test
    @Order(2)
    void userAgentCarriesTheRuntimeToken() throws Exception
    {
        await("takxready", () -> !bridge.ready.isEmpty(), LOAD);
        final String[] ua = new String[1];
        assertTrue(fx(() -> {
            ua[0] = String.valueOf(panel.webView().getEngine().executeScript("navigator.userAgent"));
            return true;
        }));
        assertTrue(ua[0].endsWith(" TakxReactive/" + ReactiveRuntime.version()), ua[0]);
        assertTrue(ua[0].contains("JavaFX/"), ua[0]);
        // Already there when the page's module first ran, before the bridge was injected.
        assertTrue(bridge.ready.get(0).contains("TakxReactive/" + ReactiveRuntime.version() + "\""), bridge.ready.get(0));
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

    /**
     * A gated emit (#44: the bridge's streams) is delivered only if its gate still holds on the JavaFX thread, and the
     * gate is asked there, after the emit returned: a stream stopped in between drops the event.
     */
    @Test
    @Order(4)
    void gatedEmitAsksItsGateOnTheFxThreadJustBeforeDelivery() throws Exception
    {
        final java.util.concurrent.atomic.AtomicBoolean open = new java.util.concurrent.atomic.AtomicBoolean(true);
        final List<String> gateThreads = new CopyOnWriteArrayList<>();
        final CountDownLatch stalled = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        Platform.runLater(() -> {
            stalled.countDown();
            try
            {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(stalled.await(10, TimeUnit.SECONDS));
        try
        {
            panel.emit("gated-closed", "{}", () -> {
                gateThreads.add(Thread.currentThread().getName());
                return open.get();
            });
            open.set(false); // the stream stops after the emit, before delivery
        } finally
        {
            release.countDown();
        }
        panel.emit("gated-open", "{\"n\":2}", () -> true);
        await("the open gated event", () -> bridge.events.contains("gated-open {\"n\":2}"), LOAD);
        assertFalse(bridge.events.stream().anyMatch(e -> e.startsWith("gated-closed")), bridge.events.toString());
        assertEquals(List.of("JavaFX Application Thread"), gateThreads);
    }

    /**
     * runOnFxLater (#44) runs on the JavaFX thread, after returning, and survives a throwing task. The task holds the
     * FX thread until the EDT says runOnFxLater has returned; if runOnFxLater waited for the task, the EDT would be
     * stuck for longer than EDT_BUDGET_MS and onEdt would time out. Without that hand-off the FX thread may run the
     * task before the EDT records "returned", which is allowed and made this test flaky (#117).
     */
    @Test
    @Order(4)
    void runOnFxLaterRunsOnTheFxThreadWithoutWaiting() throws Exception
    {
        final List<String> ran = new CopyOnWriteArrayList<>();
        final CountDownLatch returned = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(1);
        onEdt(() -> {
            panel.runOnFxLater(() -> {
                throw new IllegalStateException("logged, not fatal");
            });
            panel.runOnFxLater(() -> {
                try
                {
                    // Longer than EDT_BUDGET_MS, so a waiting runOnFxLater fails the onEdt call, not this await.
                    if (!returned.await(2 * EDT_BUDGET_MS, TimeUnit.MILLISECONDS)) ran.add("runOnFxLater waited");
                } catch (InterruptedException e)
                {
                    Thread.currentThread().interrupt();
                }
                ran.add(Thread.currentThread().getName());
                done.countDown();
            });
            ran.add("returned");
            returned.countDown();
            return null;
        }, EDT_BUDGET_MS);
        assertTrue(done.await(30, TimeUnit.SECONDS));
        assertEquals(List.of("returned", "JavaFX Application Thread"), ran);
    }

    /**
     * Event data goes in as a string and the page parses it: a payload that isn't JSON can't run as script, and
     * quotes, U+2028 and {@code </script>} in the name or the data arrive intact.
     */
    @Test
    @Order(4)
    void emitCannotRunScriptAndKeepsAwkwardCharacters() throws Exception
    {
        panel.emit("evil", "1);window._takx.eventReceived('pwned','x');(1");
        panel.emit("q\"x", "{\"s\":\"a\u2028</script>\\\"\"}");
        await("the awkward event", () -> bridge.events.contains("q\"x {\"s\":\"a\u2028</script>\\\"\"}"), LOAD);
        assertFalse(bridge.events.stream().anyMatch(e -> e.startsWith("pwned") || e.startsWith("evil")), bridge.events.toString());
    }

    /** The version handshake with a compatible takx-reactive bridge, and the PanelBridge callbacks' order. */
    @Test
    @Order(13)
    void compatibleBridgeIsAttachedAndToldAboutEachPageBeforeTakxready() throws Exception
    {
        final TestPanelBridge b = new TestPanelBridge(ReactiveRuntime.version());
        final ReactivePanel p = onEdt(() -> builder("handshake-ok", b).build(), EDT_BUDGET_MS);
        try
        {
            assertEquals(RuntimeCompatibility.Status.COMPATIBLE, p.compatibility().status());
            assertEquals(p, b.attached);
            await("takxready", () -> !b.ready.isEmpty(), LOAD);
            assertEquals(List.of("attached", "pageLoading " + p.pageUrl() + " readyCalls=0"), b.calls);
        } finally
        {
            dispose(p);
        }
    }

    /** A bridge from another runtime line: the page never loads, the panel shows the error instead. */
    @Test
    @Order(14)
    void incompatibleBridgeShowsAnErrorInsteadOfThePage() throws Exception
    {
        final TestPanelBridge b = new TestPanelBridge("9.9.0");
        final ReactivePanel p = onEdt(() -> builder("handshake-bad", b).build(), EDT_BUDGET_MS);
        try
        {
            assertEquals(RuntimeCompatibility.Status.INCOMPATIBLE, p.compatibility().status());
            await("the error page", () -> fx(() -> {
                final javafx.scene.web.WebView v = p.webView();
                if (v == null) return false;
                final Object t = v.getEngine().executeScript(
                        "(document.getElementById('takx-version-error') && document.body.textContent) || ''");
                return String.valueOf(t).contains("9.9.0") && String.valueOf(t).contains(ReactiveRuntime.version());
            }), LOAD);
            Thread.sleep(300);
            assertEquals(0, p.injections(), "bridge injected into the error page");
            assertTrue(b.ready.isEmpty(), "the plugin's page ran");
        } finally
        {
            dispose(p);
        }
    }

    /** Runs {@code c} on the JavaFX thread and waits for it from the test thread (never from the EDT). */
    private static boolean fx(Callable<Boolean> c)
    {
        final FutureTask<Boolean> t = new FutureTask<>(c);
        Platform.runLater(t);
        try
        {
            return t.get(10, TimeUnit.SECONDS);
        } catch (Exception e)
        {
            return false;
        }
    }

    @Test
    @Order(5)
    void panelMustBeCreatedOnTheEdt()
    {
        assertThrows(IllegalStateException.class, () -> builder("x", new TestBridge()).build());
    }

    @Test
    @Order(5)
    void idsAreLowercaseAndWebRootsRelative()
    {
        assertThrows(IllegalArgumentException.class, () -> ReactivePanel.builder("Test-Plugin", ReactivePanelFxTest.class));
        assertThrows(IllegalArgumentException.class, () -> builder("x", new TestBridge()).webRoot("../web"));
    }

    /** Two bundles of one plugin: separate origins and storage, and opening the second leaves the first alone. */
    @Test
    @Order(12)
    void secondWebRootOfAPluginDoesNotDisturbTheFirst() throws Exception
    {
        final TestBridge ba = new TestBridge();
        final TestBridge bb = new TestBridge();
        final ReactivePanel a = readyPanel("two-roots", ba);
        try
        {
            storage(a, ba, "storage-set", "who", "panel-a");
            final ReactivePanel b = onEdt(() -> builder("two-roots", bb).webRoot("testweb2").build(), EDT_BUDGET_MS);
            try
            {
                await("second bundle ready", () -> !bb.ready.isEmpty(), LOAD);
                assertFalse(a.origin().equals(b.origin()));
                assertTrue(storage(b, bb, "storage-get", "who", null).contains("\"value\":null"), bb.events.toString());
                assertTrue(storage(a, ba, "storage-get", "who", null).contains("panel-a"));
                assertEquals(2, AssetServers.leases("two-roots"));
            } finally
            {
                dispose(b);
            }
        } finally
        {
            dispose(a);
        }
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
                panel.emit("gated", "{}", () -> true); // the bridge's streams (#44) emit this way, from the EDT
                panel.runOnFxLater(() -> { }); // and release create uids this way (#44)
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
                .webRoot("bigweb").bridge(b).consoleSink((o, p_, m, s, l) -> console.add(o + "|" + m)).build(), EDT_BUDGET_MS);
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

    private static String storage(ReactivePanel p, TestBridge b, String event, String key, String value)
            throws InterruptedException
    {
        final int before = b.events.size();
        p.emit(event, "{\"key\":" + Js.string(key) + (value == null ? "" : ",\"value\":" + Js.string(value)) + "}");
        await("storage reply", () -> b.events.size() > before && b.events.get(b.events.size() - 1).startsWith("storage "),
                LOAD);
        return b.events.get(b.events.size() - 1);
    }

    private static ReactivePanel readyPanel(String owner, TestBridge b) throws Exception
    {
        final ReactivePanel p = onEdt(() -> builder(owner, b).build(), EDT_BUDGET_MS);
        await(owner + " ready", () -> !b.ready.isEmpty(), LOAD);
        return p;
    }

    private static void dispose(ReactivePanel p) throws Exception
    {
        onEdt(() -> {
            p.dispose();
            return null;
        }, EDT_BUDGET_MS);
    }

    /**
     * A plugin's stop/start keeps its origin, so its page's localStorage survives; the storage lives in the
     * plugin's own data folder, not in the shared ~/.java/webview.
     */
    @Test
    @Order(9)
    void localStorageSurvivesStopStartInThePluginsOwnFolder() throws Exception
    {
        // Old stores from before #6 may already be there, for any port; only a write by this run counts (#80).
        final java.util.Map<String, String> sharedBefore = SharedWebViewStore.snapshot(SharedWebViewStore.defaultDir());
        final String value = "v-" + System.nanoTime();
        final TestBridge b1 = new TestBridge();
        final ReactivePanel p1 = readyPanel("storage-plugin", b1);
        assertTrue(storage(p1, b1, "storage-set", "k", value).contains(value));
        final String origin = p1.origin();
        dispose(p1); // the plugin's stop()

        final TestBridge b2 = new TestBridge();
        final ReactivePanel p2 = readyPanel("storage-plugin", b2); // its start()
        try
        {
            assertEquals(origin, p2.origin(), "same origin after stop/start");
            assertTrue(storage(p2, b2, "storage-get", "k", null).contains(value), "localStorage lost: " + b2.events);
        } finally
        {
            dispose(p2);
        }
        assertEquals(RuntimeData.webViewDir("storage-plugin"), p2.webViewDataDirectory());
        // WebKit writes localStorage on a ~1 s timer: wait for that write, wherever it goes, then check where.
        final String port = origin.replaceAll(".*:(\\d+)$", "$1");
        final BooleanSupplier shared =
                () -> SharedWebViewStore.writtenSince(SharedWebViewStore.defaultDir(), port, sharedBefore);
        await("WebKit storage file written", () -> containsFiles(p2.webViewDataDirectory()) || shared.getAsBoolean(),
                LOAD);
        assertFalse(shared.getAsBoolean(), "a store for port " + port + " was written to ~/.java/webview");
        assertTrue(containsFiles(p2.webViewDataDirectory()), "no WebKit storage file in the plugin's folder");
    }

    /** Two plugins never see each other's localStorage, even with the same key and page. */
    @Test
    @Order(10)
    void pluginsDoNotShareStorage() throws Exception
    {
        final TestBridge ba = new TestBridge();
        final TestBridge bb = new TestBridge();
        final ReactivePanel a = readyPanel("iso-a", ba);
        final ReactivePanel bp = readyPanel("iso-b", bb);
        try
        {
            assertTrue(storage(a, ba, "storage-set", "shared-key", "from-a").contains("from-a"));
            assertTrue(storage(bp, bb, "storage-get", "shared-key", null).contains("\"value\":null"), bb.events.toString());
            assertFalse(a.origin().equals(bp.origin()));
            assertFalse(a.webViewDataDirectory().equals(bp.webViewDataDirectory()));
        } finally
        {
            dispose(a);
            dispose(bp);
        }
    }

    /**
     * After a "TAKX restart" (every server stopped, the saved port reused), the plugin gets the same origin and
     * reads what its page stored before. The JVM is the same here, so this proves the port and the folder, not
     * WebKit's flush to disk; that is checked by the files in the plugin's folder above.
     */
    @Test
    @Order(11)
    void savedPortGivesTheSameOriginAfterARestart() throws Exception
    {
        final TestBridge b1 = new TestBridge();
        final ReactivePanel p1 = readyPanel("restart-plugin", b1);
        storage(p1, b1, "storage-set", "k", "kept");
        dispose(p1);
        AssetServers.stopAll();
        final TestBridge b2 = new TestBridge();
        final ReactivePanel p2 = readyPanel("restart-plugin", b2);
        try
        {
            assertEquals(p1.origin(), p2.origin(), "same origin (the saved port) after a restart");
            assertFalse(p1.pageUrl().equals(p2.pageUrl()), "but a new session token");
            assertTrue(storage(p2, b2, "storage-get", "k", null).contains("kept"));
        } finally
        {
            dispose(p2);
        }
    }

    private static boolean containsFiles(java.nio.file.Path dir)
    {
        try (var s = java.nio.file.Files.walk(dir))
        {
            return s.anyMatch(java.nio.file.Files::isRegularFile);
        } catch (java.io.IOException e)
        {
            return false;
        }
    }
}
