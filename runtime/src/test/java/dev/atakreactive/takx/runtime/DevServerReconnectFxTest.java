package dev.atakreactive.takx.runtime;

import com.sun.net.httpserver.HttpServer;
import javafx.application.Platform;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * #77 in a real WebView, against a tiny dev server the test starts, stops and restarts on one port: a dev-build panel
 * whose dev server is down shows the waiting page and moves to the server once it answers; a restart (the page's own
 * reload fails while the server is down) recovers the same way; a panel paused while down doesn't probe and re-arms
 * on resume. A release build neither shows nor serves the waiting page. Needs a display (CI: xvfb-run).
 */
class DevServerReconnectFxTest
{
    private static final Duration WAIT = Duration.ofSeconds(30);
    /** EDT work with the FX thread stalled must finish well within this (the threading rule). */
    private static final long EDT_BUDGET_MS = 5000;

    private final List<Runnable> cleanup = new CopyOnWriteArrayList<>();

    @AfterEach
    void cleanUp()
    {
        for (int i = cleanup.size() - 1; i >= 0; i--)
        {
            try
            {
                cleanup.get(i).run();
            } catch (RuntimeException e)
            {
                // best effort
            }
        }
        cleanup.clear();
    }

    /**
     * The tiny dev server. Its page reports its generation through the bridge and, like an HMR client at its most
     * naive, reloads itself the moment the server stops answering (so the reload fails while the server is down).
     */
    private static final class DevServer
    {
        final int port;
        final List<String> hits = new CopyOnWriteArrayList<>();
        HttpServer http;
        int generation;

        DevServer(int port)
        {
            this.port = port;
        }

        String url()
        {
            return "http://127.0.0.1:" + port + "/app/";
        }

        void start() throws IOException
        {
            final int gen = ++generation;
            http = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
            http.createContext("/", ex -> {
                hits.add(ex.getRequestMethod() + " " + ex.getRequestURI());
                final byte[] body = (ex.getRequestURI().getPath().equals("/alive") ? "ok"
                        : "<!doctype html><title>dev page</title><script>"
                        + "addEventListener('takxready', () => window._takx.ready(JSON.stringify({dev: location.href, gen: " + gen + "})));"
                        + "(function poll() { fetch('/alive', {cache: 'no-store'}).then(r => { if (!r.ok) throw 0; setTimeout(poll, 150); },"
                        + " () => location.reload()); })();</script><p>dev page " + gen)
                        .getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                ex.getResponseHeaders().set("Cache-Control", "no-store");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            http.start();
        }

        void stop()
        {
            if (http != null) http.stop(0);
            http = null;
        }
    }

    @Test
    void devPanelWaitsForItsServerAndReconnectsAfterRestartsAndAPause() throws Exception
    {
        assumeFalse(ReactiveRuntime.isReleaseBuild(), "release build");
        final DevServer dev = new DevServer(DevServerWaitTest.freePort());
        cleanup.add(dev::stop);
        final HttpServer outside = outside();
        cleanup.add(() -> outside.stop(0));
        final int pausedRetry = DevServerWait.pausedRetryMs;
        DevServerWait.pausedRetryMs = 60_000; // so only the resume can bring the page back quickly
        cleanup.add(() -> DevServerWait.pausedRetryMs = pausedRetry);
        final String key = DevMode.DEV_URL_PROPERTY_PREFIX + "dev-wait";
        System.setProperty(key, dev.url());
        cleanup.add(() -> System.clearProperty(key));

        final TestBridge b = new TestBridge();
        final JFrame[] frame = new JFrame[1];
        final ReactivePanel p = onEdt(() -> {
            final ReactivePanel panel = ReactivePanel.builder("dev-wait", DevServerReconnectFxTest.class)
                    .webRoot("testweb").bridge(b).consoleSink((o, p_, m, s, l) -> { }).build();
            frame[0] = new JFrame("dev wait");
            frame[0].getContentPane().setLayout(new BorderLayout());
            frame[0].getContentPane().add(panel, BorderLayout.CENTER);
            frame[0].setSize(400, 300);
            frame[0].setVisible(true);
            return panel;
        });
        cleanup.add(() -> {
            try
            {
                onEdt(() -> {
                    p.destroy();
                    frame[0].dispose();
                    return null;
                });
            } catch (Exception e)
            {
                throw new RuntimeException(e);
            }
        });
        final DevServerWait w = p.devServerWait();
        assertEquals(dev.url(), p.pageUrl());

        // 1. The server is down when the panel loads: the waiting page, from the asset server, without the bridge.
        awaitWaitingPage(p, w);
        assertEquals(dev.url(), js(p, "document.getElementById('dev-url').textContent"));
        assertEquals("undefined", js(p, "typeof window._takx"), "the waiting page got the bridge");
        assertEquals("undefined", js(p, "typeof window._takxPanel"));
        assertTrue(b.ready.isEmpty());
        await("the waiting page to retry", () -> ((Number) js(p, "window.__takxDevWait.checks")).intValue() >= 2);

        // The lock allows the waiting page nothing but the dev URL: not another path on the dev origin, not elsewhere.
        for (String target : new String[]{"http://127.0.0.1:" + dev.port + "/other",
                "http://127.0.0.1:" + outside.getAddress().getPort() + "/leak"})
        {
            final long before = p.blockedNavigations();
            js(p, "location.href = " + Js.string(target) + "; null");
            await("the move to " + target + " to be blocked", () -> p.blockedNavigations() > before);
            assertTrue(DevServerWait.sameUrl(location(p), w.waitUrl()), location(p));
        }
        assertEquals(List.of(), outsideHits);

        // 2. The server comes up: the panel moves to it and the page gets the bridge.
        dev.start();
        await("the dev page (generation 1)", () -> readyFrom(b, 1));
        assertTrue(b.ready.get(0).contains(dev.url()), b.ready.toString());
        assertFalse(w.waiting());
        assertEquals(dev.url(), location(p));
        final int shownAfterStart = w.shown();

        // 3. The server restarts: the page's reload fails while it is down, the waiting page shows, the new server's
        // page loads.
        dev.stop();
        awaitWaitingPage(p, w);
        assertTrue(w.shown() > shownAfterStart);
        Thread.sleep(1500);
        dev.start();
        await("the dev page (generation 2)", () -> readyFrom(b, 2));
        assertEquals(dev.url(), location(p));

        // 4. Down again, then paused: the waiting page doesn't probe while paused, even once the server is up; the
        // resume re-arms it and the page loads at once (its own next check is a minute away).
        dev.stop();
        awaitWaitingPage(p, w);
        onEdt(() -> {
            frame[0].setVisible(false);
            return null;
        });
        await("the pause", p::isPaused);
        await("the waiting page to see the pause", () -> "paused".equals(js(p, "window.__takxDevWait.state")));
        final int probes = w.probes();
        dev.start();
        Thread.sleep(2500);
        assertFalse(readyFrom(b, 3), "a paused panel loaded the dev page");
        assertTrue(w.waiting());
        assertEquals(probes, w.probes(), "a paused panel probed the dev server");
        final long resumedAt = System.nanoTime();
        onEdt(() -> {
            frame[0].setVisible(true);
            return null;
        });
        await("the dev page (generation 3) after the resume", () -> readyFrom(b, 3));
        assertTrue((System.nanoTime() - resumedAt) / 1_000_000 < 10_000, "the resume didn't re-arm");
        assertEquals(1, w.rearms());

        // 5. Down → up once more, without a pause (the backoff never gave up).
        dev.stop();
        awaitWaitingPage(p, w);
        Thread.sleep(6000); // past the 5 s cap
        dev.start();
        await("the dev page (generation 4)", () -> readyFrom(b, 4));

        // The threading rule: pause and resume of a waiting dev panel never wait on the FX thread.
        dev.stop();
        awaitWaitingPage(p, w);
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
            final long t0 = System.nanoTime();
            onEdt(() -> {
                p.pause();
                p.resume();
                frame[0].setVisible(false);
                frame[0].setVisible(true);
                return null;
            });
            final long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(ms < EDT_BUDGET_MS, "EDT pause/resume took " + ms + " ms with FX stalled");
        } finally
        {
            release.countDown();
        }
        dev.start();
        await("the dev page (generation 5) after the stall", () -> readyFrom(b, 5));

        // Destroyed while still referenced (as TAKX keeps a removed component): the waiting page's state doesn't keep
        // the WebView alive, and its route is gone.
        dev.stop();
        awaitWaitingPage(p, w);
        final java.lang.ref.WeakReference<javafx.scene.web.WebView> view = new java.lang.ref.WeakReference<>(PanelFx.webView(p));
        onEdt(() -> {
            p.destroy();
            return null;
        });
        await("the WebView to be collected", () -> {
            System.gc();
            return view.get() == null;
        });
        final HttpURLConnection gone = (HttpURLConnection) URI.create(w.waitUrl()).toURL().openConnection();
        assertEquals(404, gone.getResponseCode());
    }

    /** A release build ignores the dev URL: the bundle loads, there is no waiting page, and its route is 404. */
    @Test
    void releaseBuildNeverShowsOrServesTheWaitingPage() throws Exception
    {
        assumeTrue(ReactiveRuntime.isReleaseBuild(), "dev build");
        final int port = DevServerWaitTest.freePort(); // nothing listens: in a dev build this would wait
        final String key = DevMode.DEV_URL_PROPERTY_PREFIX + "dev-wait-release";
        System.setProperty(key, "http://127.0.0.1:" + port + "/");
        cleanup.add(() -> System.clearProperty(key));
        final TestBridge b = new TestBridge();
        final ReactivePanel p = onEdt(() -> ReactivePanel.builder("dev-wait-release", DevServerReconnectFxTest.class)
                .webRoot("testweb").bridge(b).consoleSink((o, p_, m, s, l) -> { }).build());
        cleanup.add(() -> {
            try
            {
                onEdt(() -> {
                    p.destroy();
                    return null;
                });
            } catch (Exception e)
            {
                throw new RuntimeException(e);
            }
        });
        await("the bundle", () -> !b.ready.isEmpty());
        assertNull(p.devServerWait());
        assertTrue(p.pageUrl().matches("http://127\\.0\\.0\\.1:\\d+/[A-Za-z0-9_-]{43}/"), p.pageUrl());
        for (String path : new String[]{"", "index.html", "wait.js", "status"})
        {
            final HttpURLConnection c = (HttpURLConnection) URI.create(p.pageUrl() + "__takx-reactive/dev-wait/" + path
                    + "?p=x").toURL().openConnection();
            assertEquals(404, c.getResponseCode(), path);
        }
        assertEquals(0, p.blockedNavigations());
    }

    // --- helpers

    private static final List<String> outsideHits = new CopyOnWriteArrayList<>();

    private static HttpServer outside() throws IOException
    {
        final HttpServer s = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        s.createContext("/", ex -> {
            outsideHits.add(ex.getRequestMethod() + " " + ex.getRequestURI());
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        s.start();
        return s;
    }

    private static void awaitWaitingPage(ReactivePanel p, DevServerWait w) throws Exception
    {
        await("the waiting page", () -> w.waiting() && DevServerWait.sameUrl(location(p), w.waitUrl())
                && Boolean.TRUE.equals(js(p, "document.getElementById('takx-reactive-dev-wait') !== null "
                + "&& !!window.__takxDevWait")));
    }

    private static boolean readyFrom(TestBridge b, int generation)
    {
        return b.ready.stream().anyMatch(r -> r.contains("\"gen\":" + generation + "}"));
    }

    private static String location(ReactivePanel p) throws Exception
    {
        return fx(() -> PanelFx.webView(p) == null ? null : PanelFx.webView(p).getEngine().getLocation());
    }

    private static Object js(ReactivePanel p, String script) throws Exception
    {
        return fx(() -> PanelFx.webView(p) == null ? null : PanelFx.webView(p).getEngine().executeScript(script));
    }

    /** Runs {@code c} on the FX thread and waits for it from the test thread (never from the EDT). */
    private static <T> T fx(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        Platform.runLater(task);
        return task.get(10, TimeUnit.SECONDS);
    }

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(60, TimeUnit.SECONDS);
    }

    private interface Condition
    {
        boolean get() throws Exception;
    }

    private static void await(String what, Condition condition) throws Exception
    {
        final long deadline = System.nanoTime() + WAIT.toNanos();
        while (true)
        {
            try
            {
                if (condition.get()) return;
            } catch (RuntimeException | java.util.concurrent.ExecutionException e)
            {
                // the page is between documents: not yet
            }
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(50);
        }
    }
}
