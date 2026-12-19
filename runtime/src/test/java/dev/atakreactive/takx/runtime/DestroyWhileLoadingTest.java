package dev.atakreactive.takx.runtime;

import com.sun.net.httpserver.HttpServer;
import javafx.application.Platform;
import javafx.scene.web.WebEngine;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * #119: destroying a panel whose page is still loading (a fetch in flight) must not let WebKit dispose the page
 * before the deferred open of {@code destroy()}'s {@code load(null)} has run. OpenJFX 21's {@code WebPage.open} posts
 * that open to the FX queue while the page is loading, and the posted call doesn't check whether the page was
 * disposed in between; if the WebEngine is collected first and WebKit's Disposer runs before it, the JVM dies with a
 * SIGSEGV in {@code WebPage.twkOpen} (#119).
 * <p>
 * The child JVM forces the one ordering that crashes: the Disposer's FX task is queued behind {@code destroy()}'s FX
 * task (so ahead of the deferred open), and held in its first record until the test has tried to collect the
 * WebEngine. Without the runtime's keep-alive the engine is collected, the page disposed and the child JVM crashes.
 * Runs in a fresh JVM since a failure kills it. Needs a dev build (the page comes from a dev server the test controls,
 * which can leave a fetch hanging) and a display (xvfb in CI).
 */
class DestroyWhileLoadingTest
{
    private static final String OWNER = "destroy-while-loading";

    /** Child JVM. Prints {@code collected=<bool> survived=<bool>}. */
    public static void main(String[] args) throws Exception
    {
        final HttpServer http = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        http.setExecutor(Executors.newCachedThreadPool(r -> {
            final Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        }));
        final CountDownLatch fetching = new CountDownLatch(1);
        http.createContext("/slow", ex -> {
            fetching.countDown();
            try
            {
                Thread.sleep(120_000); // the page's fetch stays in flight: WebKit counts the page as loading
            } catch (InterruptedException ignored)
            {
                // exiting
            }
            ex.close();
        });
        http.createContext("/app/", ex -> {
            final byte[] body = ("<!doctype html><title>loading</title><script>"
                    + "addEventListener('takxready', () => window._takx.ready('{}'));"
                    + "fetch('/slow', {cache: 'no-store'});</script><p>loading").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        http.start();
        System.setProperty(DevMode.DEV_URL_PROPERTY_PREFIX + OWNER,
                "http://127.0.0.1:" + http.getAddress().getPort() + "/app/");

        final TestBridge b = new TestBridge();
        final ReactivePanel p = onEdt(() -> ReactivePanel.builder(OWNER, DestroyWhileLoadingTest.class)
                .webRoot("testweb").bridge(b).consoleSink((o, p_, m, s, l) -> { }).build());
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (b.ready.isEmpty() || fetching.getCount() > 0)
        {
            if (System.nanoTime() > deadline) throw new AssertionError("the page never loaded and fetched");
            Thread.sleep(20);
        }
        Thread.sleep(200);
        final WeakReference<WebEngine> engine = new WeakReference<>(fx(() -> PanelFx.webView(p).getEngine()));
        // Nothing of an earlier collection may still be queued for the Disposer (its FX task must start after ours).
        System.gc();
        Thread.sleep(200);
        fx(() -> null);

        // 1. Stall the FX thread, and queue destroy()'s FX task (load(null) on the loading page) behind the stall.
        final CountDownLatch stalled = new CountDownLatch(1);
        final CountDownLatch releaseFx = new CountDownLatch(1);
        Platform.runLater(() -> {
            stalled.countDown();
            await(releaseFx);
        });
        if (!stalled.await(10, TimeUnit.SECONDS)) throw new AssertionError("FX thread never ran");
        onEdt(() -> {
            p.destroy();
            return null;
        });
        // 2. Queue the Disposer's FX task behind it: collect an object with a record of our own, which holds the
        // Disposer in that task until the WebEngine has had its chance to be collected and queued for disposal too.
        final CountDownLatch inDisposer = new CountDownLatch(1);
        final CountDownLatch releaseDisposer = new CountDownLatch(1);
        Object junk = new Object();
        final WeakReference<Object> junkRef = new WeakReference<>(junk);
        com.sun.webkit.Disposer.addRecord(junk, () -> {
            inDisposer.countDown();
            await(releaseDisposer);
        });
        junk = null;
        while (junkRef.get() != null)
        {
            System.gc();
            Thread.sleep(20);
        }
        Thread.sleep(300); // the Disposer thread queues its FX task
        // 3. destroy()'s task runs (the open of load(null) is deferred behind the Disposer's task), then the Disposer
        // waits in our record while we try to collect the WebEngine.
        releaseFx.countDown();
        if (!inDisposer.await(10, TimeUnit.SECONDS)) throw new AssertionError("the Disposer never ran");
        final long collectBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (engine.get() != null && System.nanoTime() < collectBy)
        {
            System.gc();
            Thread.sleep(20);
        }
        final boolean collected = engine.get() == null;
        Thread.sleep(300); // a collected engine's record reaches the Disposer's queue
        // 4. The Disposer goes on (disposing the page if the engine was collected); then the deferred open runs.
        releaseDisposer.countDown();
        Thread.sleep(500);
        boolean survived;
        try
        {
            fx(() -> null);
            survived = true;
        } catch (Exception e)
        {
            survived = false;
        }
        System.out.println("collected=" + collected + " survived=" + survived);
        System.out.flush();
        Runtime.getRuntime().halt(0);
    }

    @Test
    void destroyingALoadingPanelNeverLetsWebKitDisposeThePageBeforeItsDeferredOpen() throws Exception
    {
        assumeFalse(ReactiveRuntime.isReleaseBuild(), "release build (the test page needs a dev URL)");
        final String out = child();
        assertTrue(out.contains("collected=false survived=true"), out);
    }

    private static String child() throws IOException, InterruptedException
    {
        final Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        final List<String> cmd = List.of(java.toString(), "-cp", System.getProperty("java.class.path"),
                "-Dprojectdata.dir=" + System.getProperty("projectdata.dir"),
                "-Duser.home=" + System.getProperty("user.home"), DestroyWhileLoadingTest.class.getName());
        final Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        final boolean finished = p.waitFor(90, TimeUnit.SECONDS);
        if (!finished) p.destroyForcibly();
        final String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(finished, "child JVM did not finish: " + out);
        assertEquals(0, p.exitValue(), "child JVM died (exit " + p.exitValue() + "): " + out);
        return out;
    }

    private static void await(CountDownLatch l)
    {
        try
        {
            l.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
        }
    }

    private static <T> T fx(java.util.concurrent.Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        Platform.runLater(task);
        return task.get(10, TimeUnit.SECONDS);
    }

    private static <T> T onEdt(java.util.concurrent.Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        javax.swing.SwingUtilities.invokeLater(task);
        return task.get(30, TimeUnit.SECONDS);
    }
}
