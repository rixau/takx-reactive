package dev.atakreactive.takx.javafx;

import javafx.application.Platform;
import javafx.concurrent.Worker;
import javafx.embed.swing.JFXPanel;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static dev.atakreactive.takx.javafx.CopyLoaders.assertDifferentCopies;
import static dev.atakreactive.takx.javafx.CopyLoaders.awaitCollected;
import static dev.atakreactive.takx.javafx.CopyLoaders.loaderOf;
import static dev.atakreactive.takx.javafx.CopyLoaders.newCopy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Console routing by WebView and the navigation-policy install, with real WebViews and two runtime copies in two class
 * loaders over the one host loader (#302). Needs a display: CI runs it under xvfb, agents through
 * {@code scripts/takx-session.sh --isolated --hand-over}.
 */
class HostServicesFxTest
{
    private static final AtomicInteger views = new AtomicInteger();
    /** Everything written to stderr (slf4j-simple's target) while this class runs, kept as well as passed on. */
    private static final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    private static PrintStream realErr;

    @BeforeAll
    static void startTheToolkitThroughTheHost() throws Exception
    {
        realErr = System.err;
        System.setErr(new PrintStream(new OutputStream()
        {
            @Override
            public void write(int b)
            {
                synchronized (stderr)
                {
                    stderr.write(b);
                }
                realErr.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len)
            {
                synchronized (stderr)
                {
                    stderr.write(b, off, len);
                }
                realErr.write(b, off, len);
            }
        }, true, StandardCharsets.UTF_8));
        onEdt(TakxJavaFx::newJfxPanel);
    }

    @AfterAll
    static void restoreStderr()
    {
        System.setErr(realErr);
    }

    private static String stderr()
    {
        synchronized (stderr)
        {
            return stderr.toString(StandardCharsets.UTF_8);
        }
    }

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(60, TimeUnit.SECONDS);
    }

    private static <T> T fx(Callable<T> c) throws Exception
    {
        final FutureTask<T> t = new FutureTask<>(c);
        Platform.runLater(t);
        return t.get(30, TimeUnit.SECONDS);
    }

    private static void fxRun(Runnable r) throws Exception
    {
        fx(() -> {
            r.run();
            return null;
        });
    }

    private static void await(String what, BooleanSupplier ok) throws InterruptedException
    {
        await(what, ok, () -> "");
    }

    private static void await(String what, BooleanSupplier ok, java.util.function.Supplier<Object> seen)
            throws InterruptedException
    {
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < end)
        {
            if (ok.getAsBoolean()) return;
            Thread.sleep(25);
        }
        fail("timed out waiting for " + what + "; seen: " + seen.get());
    }

    /** A WebView whose WebKit data stays under the test's own user.home (never the real ~/.java/webview). FX thread. */
    private static WebView newView()
    {
        final WebView v = new WebView();
        v.getEngine().setUserDataDirectory(new File(System.getProperty("user.home"), "webview-" + views.incrementAndGet()));
        return v;
    }

    /** Loads {@code html} and waits for it. */
    private static void load(WebView v, String html) throws Exception
    {
        final CountDownLatch done = new CountDownLatch(1);
        fxRun(() -> {
            final WebEngine e = v.getEngine();
            e.getLoadWorker().stateProperty().addListener((o, old, s) -> {
                if (s == Worker.State.SUCCEEDED || s == Worker.State.FAILED) done.countDown();
            });
            e.loadContent(html);
        });
        assertTrue(done.await(20, TimeUnit.SECONDS), "page load");
    }

    private static void log(WebView v, String jsString) throws Exception
    {
        fxRun(() -> v.getEngine().executeScript("console.log(" + jsString + ")"));
    }

    // --- console routing

    @Test
    void bothCopiesGetTheirOwnWebViewsLinesWithBothOpen() throws Exception
    {
        final CopyProbe a = newCopy("a");
        final CopyProbe b = newCopy("b");
        assertDifferentCopies(a, b);
        a.claim("con-a");
        b.claim("con-b");
        final WebView[] v = fx(() -> new WebView[]{newView(), newView()});
        fxRun(() -> {
            a.routeConsole(v[0]);
            b.routeConsole(v[1]);
        });
        // The pages log while loading, too: routing holds from the WebView's first script.
        load(v[0], "<html><body><script>console.log('a loading')</script></body></html>");
        load(v[1], "<html><body><script>console.log('b loading')</script></body></html>");
        for (int i = 0; i < 3; i++) // interleaved
        {
            log(v[0], "'a says " + i + "'");
            log(v[1], "'b says " + i + "'");
        }
        await("both copies' lines", () -> a.consoleLines().size() >= 4 && b.consoleLines().size() >= 4);
        assertEquals(List.of("con-a|a loading", "con-a|a says 0", "con-a|a says 1", "con-a|a says 2"),
                withoutLineNumbers(a.consoleLines()));
        assertEquals(List.of("con-b|b loading", "con-b|b says 0", "con-b|b says 1", "con-b|b says 2"),
                withoutLineNumbers(b.consoleLines()));
        assertFalse(stderr().contains("[console:unknown/unknown] a "), "a routed line reached the fallback");
        assertTrue(stderr().contains("WebView console routing installed"), stderr());
        assertTrue(TakxJavaFx.liveWebViews() >= 2);
        a.releaseClaim();
        b.releaseClaim();
    }

    private static List<String> withoutLineNumbers(List<String> lines)
    {
        return lines.stream().map(l -> l.substring(0, l.lastIndexOf('|'))).toList();
    }

    @Test
    void anUnroutedWebViewGetsAnEscapedFallbackLine() throws Exception
    {
        final CopyProbe a = newCopy("a");
        a.claim("fb-a");
        final WebView v = fx(HostServicesFxTest::newView);
        fxRun(() -> a.routeConsole(v));
        load(v, "<html><body></body></html>");
        log(v, "'routed'");
        await("the routed line", () -> a.consoleLines().size() == 1);

        a.unrouteConsole(v); // released explicitly
        final String token = "AbCd" + "x".repeat(39); // the shape of an asset server's session token
        log(v, "'line1\\nline2 http://127.0.0.1:1/" + token + "/index.html'");
        await("the fallback line", () -> stderr().contains("[console:unknown/unknown] line1\\nline2"));
        final String out = stderr();
        assertTrue(out.contains("[console:unknown/unknown] line1\\nline2 http://127.0.0.1:1/AbCd…/index.html"), out);
        assertFalse(out.contains(token), "a token-shaped string reached the log in full");
        assertEquals(1, a.consoleLines().size(), "the copy got a line after it unrouted");
        a.releaseClaim();
    }

    @Test
    void routingAgainReplacesThePreviousRoute() throws Exception
    {
        final CopyProbe a = newCopy("a");
        final CopyProbe b = newCopy("b");
        a.claim("re-a");
        b.claim("re-b");
        final WebView v = fx(HostServicesFxTest::newView);
        fxRun(() -> a.routeConsole(v));
        load(v, "<html><body></body></html>");
        fxRun(() -> b.routeConsole(v));
        log(v, "'to b'");
        await("b's line", () -> b.consoleLines().size() == 1);
        assertEquals(List.of(), a.consoleLines());
        a.unrouteConsole(v); // a's replaced registration: closing it must not end b's route
        log(v, "'still b'");
        await("b's second line", () -> b.consoleLines().size() == 2);
        a.releaseClaim();
        b.releaseClaim();
    }

    @Test
    void aCollectedCopysWebViewFallsBackAndItsRouteIsGone() throws Exception
    {
        final WebView v = fx(HostServicesFxTest::newView);
        load(v, "<html><body></body></html>");
        final int routesBefore = ConsoleRouting.INSTANCE.routes();
        final WeakReference<ClassLoader> loader = routeFromACopyThatIsThenDropped(v);
        assertEquals(routesBefore + 1, ConsoleRouting.INSTANCE.routes());

        awaitCollected(loader, "the dropped copy's class loader");

        assertEquals(routesBefore, ConsoleRouting.INSTANCE.routes());
        log(v, "'after the copy went'");
        await("the fallback line", () -> stderr().contains("[console:unknown/unknown] after the copy went"));
    }

    private static WeakReference<ClassLoader> routeFromACopyThatIsThenDropped(WebView v) throws Exception
    {
        final CopyProbe a = newCopy("a");
        fxRun(() -> a.routeConsole(v));
        log(v, "'while routed'");
        await("the routed line", () -> a.consoleLines().size() == 1);
        return loaderOf(a);
    }

    @Test
    void consoleAndNavigationAreFxThreadOnly() throws Exception
    {
        final WebView v = fx(HostServicesFxTest::newView);
        assertThrows(IllegalStateException.class, () -> TakxJavaFx.routeConsole(v, (w, m, l, s) -> { }));
        assertThrows(IllegalStateException.class,
                () -> TakxJavaFx.installNavigationPolicy(v.getEngine(), (ac, u, mf) -> true));
    }

    // --- navigation policy

    @Test
    void theCopysDeciderGetsEveryNavigationAndItsAnswerHolds() throws Exception
    {
        final CopyProbe a = newCopy("a");
        final WebView v = fx(HostServicesFxTest::newView);
        assertTrue(fx(() -> a.installNavigation(v.getEngine(), "http://allowed.invalid/")));
        load(v, "<html><body><a id='l' href='http://blocked.invalid/link'>x</a></body></html>");
        final String home = fx(() -> v.getEngine().getLocation());

        fxRun(() -> v.getEngine().executeScript("location.href = 'http://blocked.invalid/loc'"));
        await("NAVIGATE", () -> a.decisions().contains("NAVIGATE|http://blocked.invalid/loc|mainFrame=true|allowed=false"),
                a::decisions);
        fxRun(() -> v.getEngine().executeScript("var f=document.createElement('iframe');"
                + "f.src='http://blocked.invalid/frame';document.body.appendChild(f)"));
        await("a frame's NAVIGATE", () -> a.decisions().contains(
                "NAVIGATE|http://blocked.invalid/frame|mainFrame=false|allowed=false"), a::decisions);
        // OpenJFX 21.0.5's WebKit asked about this submit through permitNavigateAction (seen here, and the runtime's
        // hardening test passes the same way), so the decider may see NAVIGATE; the host maps WebKit's submit
        // questions, when it asks them, to SUBMIT, as the runtime did.
        fxRun(() -> v.getEngine().executeScript("var g=document.createElement('form');g.method='post';"
                + "g.action='http://blocked.invalid/form';var s=document.createElement('button');s.type='submit';"
                + "g.appendChild(s);document.body.appendChild(g);s.click()"));
        await("the form's decision", () -> a.decisions().stream().anyMatch(
                d -> d.matches("(NAVIGATE|SUBMIT)\\|http://blocked.invalid/form\\|mainFrame=true\\|allowed=false")),
                a::decisions);
        // A new window: with WebEngine's default popup handler (the runtime sets its own) WebKit may ask about the
        // popup's load as a main-frame navigation instead of permitNewPageAction; refused either way.
        fxRun(() -> v.getEngine().executeScript("var w=document.createElement('a');w.target='_blank';"
                + "w.href='http://blocked.invalid/win';document.body.appendChild(w);w.click()"));
        await("the new window's decision", () -> a.decisions().stream().anyMatch(
                d -> d.matches("(NEW_WINDOW|NAVIGATE)\\|http://blocked.invalid/win\\|mainFrame=(true|false)\\|allowed=false")),
                a::decisions);
        Thread.sleep(300);
        assertEquals(home, fx(() -> v.getEngine().getLocation()), "a refused navigation replaced the page");

        // An allowed one goes through to the network (none here): the decider's yes is what WebKit acts on.
        fxRun(() -> v.getEngine().executeScript("location.href = 'http://allowed.invalid/ok'"));
        await("the allowed NAVIGATE", () -> a.decisions().contains(
                "NAVIGATE|http://allowed.invalid/ok|mainFrame=true|allowed=true"), a::decisions);
    }

    @Test
    void aThrowingDeciderRefuses() throws Exception
    {
        final WebView v = fx(HostServicesFxTest::newView);
        final AtomicInteger asked = new AtomicInteger();
        assertTrue(fx(() -> TakxJavaFx.installNavigationPolicy(v.getEngine(), (action, url, mainFrame) -> {
            if (url != null && url.startsWith("http://blocked.invalid/")) asked.incrementAndGet();
            else return true; // the test's own loadContent
            throw new IllegalStateException("decider bug");
        })));
        load(v, "<html><body></body></html>");
        final String home = fx(() -> v.getEngine().getLocation());
        fxRun(() -> v.getEngine().executeScript("location.href = 'http://blocked.invalid/x'"));
        await("the decider", () -> asked.get() > 0);
        Thread.sleep(300);
        assertEquals(home, fx(() -> v.getEngine().getLocation()));
        assertTrue(stderr().contains("a navigation decider failed; refusing the NAVIGATE"), stderr());
    }

    /** The host keeps no reference to a decider: the hook lives in the engine's page only. */
    @Test
    void theHostHoldsNoDecider() throws Exception
    {
        final WebView v = fx(HostServicesFxTest::newView);
        final WeakReference<ClassLoader> loader = installFromACopyThatIsThenDropped(v);
        // The WebView now uses another decider; the copy's is no longer reachable from anything but the copy.
        assertTrue(fx(() -> TakxJavaFx.installNavigationPolicy(v.getEngine(), (ac, u, mf) -> true)));
        awaitCollected(loader, "the dropped copy's class loader");
        assertTrue(stderr().contains("the WebView already had a navigation policy (the host's); replacing it"),
                stderr());
    }

    private static WeakReference<ClassLoader> installFromACopyThatIsThenDropped(WebView v) throws Exception
    {
        final CopyProbe a = newCopy("a");
        assertTrue(fx(() -> a.installNavigation(v.getEngine(), "http://allowed.invalid/")));
        return loaderOf(a);
    }
}
