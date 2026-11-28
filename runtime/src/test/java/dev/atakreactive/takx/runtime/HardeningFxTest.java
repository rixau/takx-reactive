package dev.atakreactive.takx.runtime;

import com.sun.net.httpserver.HttpServer;
import javafx.application.Platform;
import javafx.concurrent.Worker;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The runtime's hardening (#7) in a real WebView: the page (src/test/resources/hardenweb) tries to leave its origin
 * every way it can, against an "outside" server on another origin that would accept everything (it answers
 * {@code Access-Control-Allow-Origin: *}). Nothing may reach it, the panel must stay on its page, and the page must
 * keep working. Needs a display (CI: xvfb-run).
 */
class HardeningFxTest
{
    private static final Duration WAIT = Duration.ofSeconds(30);

    private static final List<String> console = new CopyOnWriteArrayList<>();
    /** Requests that reached the outside origin. Must stay empty for everything the page tries. */
    private static final List<String> outsideHits = new CopyOnWriteArrayList<>();
    private static HttpServer outside;
    private static String outsideOrigin;
    private static TestBridge bridge;
    private static ReactivePanel panel;

    @BeforeAll
    static void start() throws Exception
    {
        outside = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        outside.createContext("/", ex -> {
            outsideHits.add(ex.getRequestMethod() + " " + ex.getRequestURI());
            final boolean dev = ex.getRequestURI().getPath().startsWith("/dev/");
            final byte[] body = (dev ? "<!doctype html><title>dev server</title><script>addEventListener('takxready',"
                    + "()=>window._takx.ready(JSON.stringify({dev:location.href})))</script>"
                    : "<html>OUTSIDE</html>").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            ex.getResponseHeaders().set("Content-Type", ex.getRequestURI().getPath().endsWith(".js")
                    ? "text/javascript" : "text/html");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        outside.start();
        outsideOrigin = "http://127.0.0.1:" + outside.getAddress().getPort();
        bridge = new TestBridge();
        panel = onEdt(() -> ReactivePanel.builder("harden-plugin", HardeningFxTest.class).webRoot("hardenweb")
                .bridge(bridge).consoleSink((o, p_, m, s, l) -> console.add(o + "|" + m)).build());
        await("the hardening page", () -> !bridge.ready.isEmpty());
    }

    /** Each test checks only what its own attempts sent (the fallback-guard test lets one request out on purpose). */
    @BeforeEach
    void clearHits()
    {
        outsideHits.clear();
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (panel != null) onEdt(() -> {
            panel.destroy();
            return null;
        });
        if (outside != null) outside.stop(0);
    }

    /** Top-level and frame navigations, popups and form posts to another origin: blocked before any request. */
    @Test
    void navigationsToAnotherOriginAreBlockedAndThePageKeepsWorking() throws Exception
    {
        for (String how : new String[]{"location", "assign", "replace", "link", "top", "form", "blank", "open", "iframe"})
        {
            final long before = panel.blockedNavigations();
            final int consoleBefore = console.size();
            attempt(how, outsideOrigin + "/" + how + "?leak=" + how);
            await(how + " to be blocked", () -> panel.blockedNavigations() > before || refusedSince(consoleBefore));
            stillOnItsPage(how);
        }
        assertTrue(bridge.events.contains("attempt {\"how\":\"open\",\"result\":\"null\"}"), "window.open gave a window");
        assertEquals(List.of(), outsideHits, "requests left the panel");
        assertEquals(1, panel.injections(), "the page was replaced at some point");
        assertTrue(fx(() -> panel.webView().getEngine().getHistory().getEntries().size()) == 1, "history grew");
    }

    /** The CSP: fetch/XHR, scripts, styles and images from another origin, and inline or eval'd script, are refused. */
    @Test
    void contentSecurityPolicyBlocksOtherOriginsAndInlineScript() throws Exception
    {
        for (String how : new String[]{"fetch", "xhr", "script", "style", "img"})
        {
            final String result = report(how, outsideOrigin + "/csp." + (how.equals("script") ? "js" : how));
            assertTrue(result.equals("rejected") || result.equals("error") || result.equals("threw"), how + ": " + result);
        }
        assertEquals("blocked", report("inline", null), "an inline <script> ran");
        assertEquals("blocked", report("eval", null), "eval ran");
        assertEquals(List.of(), outsideHits, "requests left the panel");
        assertTrue(console.stream().anyMatch(l -> l.startsWith("harden-plugin|Refused")), console.toString());
        // The page's own origin still works, with the token; without it the server refuses the page too.
        assertEquals("status 200", report("own", null));
        assertEquals("status 403", report("tokenless", null));
        stillOnItsPage("csp");
    }

    /** A same-origin URL that redirects elsewhere: the redirect is stopped before the other origin is asked. */
    @Test
    void redirectToAnotherOriginIsBlocked() throws Exception
    {
        final HttpServer site = redirectingSite();
        try
        {
            final String origin = "http://127.0.0.1:" + site.getAddress().getPort();
            final NavigationLock[] lock = new NavigationLock[1];
            final WebEngine eng = rawEngine(origin, lock, true);
            fx(() -> eng.executeScript("location.href = '" + origin + "/redirect'"));
            await("the redirect to be blocked", () -> lock[0].blocked() > 0);
            assertFalse(outsideHits.stream().anyMatch(h -> h.contains("/redirected")), outsideHits.toString());
            assertEquals(1L, lock[0].blocked());
        } finally
        {
            site.stop(0);
        }
    }

    /**
     * If WebKit's policy hook is unavailable, the location guard still brings the panel back to its page. (The
     * request has left by then; this is the fallback, not the main lock.)
     */
    @Test
    void locationGuardBringsThePageBackWithoutThePolicyHook() throws Exception
    {
        final HttpServer site = redirectingSite();
        try
        {
            final String origin = "http://127.0.0.1:" + site.getAddress().getPort();
            final NavigationLock[] lock = new NavigationLock[1];
            final WebEngine eng = rawEngine(origin, lock, false);
            assertFalse(lock[0].policyClientInstalled());
            fx(() -> eng.executeScript("location.href = '" + outsideOrigin + "/guard'"));
            await("the guard to block", () -> lock[0].blocked() > 0);
            // Unlike the policy hook, the guard only acts once the request has gone out.
            await("the request the guard can't stop", () -> outsideHits.contains("GET /guard"));
            await("the page to come back", () -> {
                final String[] state = fx(() -> new String[]{eng.getLocation(),
                        String.valueOf(eng.getLoadWorker().getState())});
                return (origin + "/page").equals(state[0]) && Worker.State.SUCCEEDED.name().equals(state[1]);
            });
        } finally
        {
            site.stop(0);
        }
    }

    /**
     * The runtime's own pages shown with {@code WebEngine.loadContent} (an error page, #9) still load under the lock,
     * and can't navigate out either.
     */
    @Test
    void loadContentPagesStillShowAndStayLocked() throws Exception
    {
        final HttpServer site = redirectingSite();
        try
        {
            final String origin = "http://127.0.0.1:" + site.getAddress().getPort();
            final NavigationLock[] lock = new NavigationLock[1];
            final WebEngine eng = rawEngine(origin, lock, true);
            fx(() -> {
                eng.loadContent("<!doctype html><p id='err'>bridge version mismatch</p>");
                return null;
            });
            await("the loadContent page", () -> fx(() -> eng.getLoadWorker().getState() == Worker.State.SUCCEEDED
                    && "bridge version mismatch".equals(eng.executeScript(
                    "(document.getElementById('err') || {}).textContent || null"))));
            assertEquals(0L, lock[0].blocked(), "loadContent counted as a blocked navigation");
            fx(() -> eng.executeScript("location.href = '" + outsideOrigin + "/from-content'"));
            await("the navigation out of it to be blocked", () -> lock[0].blocked() > 0);
            assertEquals("bridge version mismatch", fx(() -> eng.executeScript("document.getElementById('err').textContent")));
            assertEquals(List.of(), outsideHits);
        } finally
        {
            site.stop(0);
        }
    }

    /**
     * KNOWN GAP (docs/decisions/7-csp.md): OpenJFX 21.0.5's WebKit doesn't apply connect-src to
     * {@code <link rel=preload as=fetch>}, and JavaFX has no per-WebView network hook to stop it, so the request
     * reaches another origin. This pins today's behaviour: if an OpenJFX upgrade fixes it, this test fails; then
     * turn it into a "blocked" assertion and update 7-csp.md.
     */
    @Test
    void knownGapFetchPreloadReachesAnotherOrigin() throws Exception
    {
        assertEquals("inserted", report("preload", outsideOrigin + "/preload-fetch?secret=1"));
        try
        {
            await("the preload to reach the outside origin (if this times out, OpenJFX now blocks it: update the test "
                    + "and 7-csp.md)", () -> outsideHits.stream().anyMatch(h -> h.contains("/preload-fetch?secret=1")));
        } finally
        {
            outsideHits.clear();
        }
        stillOnItsPage("preload");
    }

    /** blob: workers run, and inherit the page's CSP: they can't fetch or import from another origin. */
    @Test
    void blobWorkersRunButStayOnTheOrigin() throws Exception
    {
        assertEquals("rejected", report("blobWorker", outsideOrigin + "/worker-fetch"));
        assertEquals("blocked", report("blobWorkerImport", outsideOrigin + "/worker-import.js"));
        assertEquals(List.of(), outsideHits, "a blob worker reached another origin");
    }

    /** In a release build, a WebView whose navigation policy can't be installed never loads the page. */
    @Test
    void releaseBuildFailsClosedWithoutThePolicyHook() throws Exception
    {
        final HttpServer site = redirectingSite();
        try
        {
            final String origin = "http://127.0.0.1:" + site.getAddress().getPort();
            final boolean[] loaded = new boolean[2];
            final WebEngine[] eng = new WebEngine[2];
            fx(() -> {
                for (int i = 0; i < 2; i++)
                {
                    eng[i] = new WebView().getEngine();
                    final NavigationLock lock = NavigationLock.install(eng[i], new NavigationPolicy(origin), "closed",
                            origin + "/page", false);
                    loaded[i] = lock.load(eng[i], origin + "/page", i == 0); // 0: release, 1: dev
                }
                return null;
            });
            assertFalse(loaded[0], "release build loaded the page without the policy hook");
            await("the blocked page", () -> fx(() -> eng[0].getLoadWorker().getState() == Worker.State.SUCCEEDED
                    && eng[0].executeScript("document.getElementById('takx-reactive-blocked') !== null") == Boolean.TRUE));
            assertFalse(fx(() -> String.valueOf(eng[0].getLocation())).startsWith(origin));
            assertTrue(loaded[1], "a dev build loads with the guard only");
            await("the dev build's page", () -> fx(() -> (origin + "/page").equals(eng[1].getLocation())
                    && eng[1].getLoadWorker().getState() == Worker.State.SUCCEEDED));
        } finally
        {
            site.stop(0);
        }
    }

    /** The bridge (and window._takxPanel) is never injected into a page from another origin, whatever got loaded. */
    @Test
    void bridgeIsNotInjectedIntoAForeignPage() throws Exception
    {
        final HttpServer site = redirectingSite();
        try
        {
            final String origin = "http://127.0.0.1:" + site.getAddress().getPort();
            final BridgeInjector injector = new BridgeInjector("foreign", new TestBridge(),
                    java.util.Map.of("myPlugin", new TestBridge()));
            injector.setPanelInfo(new TestBridge());
            final WebEngine eng = fx(() -> {
                final WebEngine e = new WebView().getEngine();
                injector.attach(e, new NavigationPolicy(outsideOrigin)); // the panel's origin is another one
                e.load(origin + "/page");
                return e;
            });
            await("the foreign page", () -> fx(() -> eng.getLoadWorker().getState() == Worker.State.SUCCEEDED));
            assertEquals(0, injector.injections());
            assertEquals("undefined", fx(() -> eng.executeScript("typeof window._takx")));
            assertEquals("undefined", fx(() -> eng.executeScript("typeof window._takxPanel")));
            assertEquals("undefined", fx(() -> eng.executeScript("typeof window.myPlugin")), "custom bridge in a foreign page");
        } finally
        {
            site.stop(0);
        }
    }

    /**
     * Single-page routing (hash and history.pushState) keeps the document, so it keeps the bridge and events. A real
     * new document (same origin) drops it and gets a new injection.
     */
    @Test
    void spaRouteChangesKeepTheBridgeAndEvents() throws Exception
    {
        final TestBridge b = new TestBridge();
        final ReactivePanel p = onEdt(() -> ReactivePanel.builder("route-plugin", HardeningFxTest.class)
                .webRoot("hardenweb").bridge(b).consoleSink((o, p_, m, s, l) -> { }).build());
        try
        {
            await("the page", () -> !b.ready.isEmpty());
            for (String how : new String[]{"hash", "push"})
            {
                final String href = reportOn(p, b, how, null);
                assertEquals(href, p.bridgeLocation(), how + ": bridge dropped");
                echo(p, b, how);
            }
            assertTrue(p.bridgeLocation().endsWith("/route"), p.bridgeLocation());
            assertEquals(1, p.injections());
            // A new document on the same origin: dropped, then injected again.
            final String next = p.pageUrl() + "index.html?second";
            p.emit("attempt", "{\"how\":\"location\",\"url\":" + Js.string(next) + "}");
            await("the second document's injection", () -> p.injections() == 2 && next.equals(p.bridgeLocation()));
            await("the second document's module", () -> b.ready.size() == 2);
            echo(p, b, "new document");
        } finally
        {
            onEdt(() -> {
                p.destroy();
                return null;
            });
        }
    }

    /** The main lock really is WebKit's policy hook, not only the fallback. */
    @Test
    void panelsUseWebKitsPolicyHook() throws Exception
    {
        assertTrue(fx(() -> NavigationLock.install(new WebView().getEngine(), new NavigationPolicy("http://127.0.0.1:9"),
                "hook", "http://127.0.0.1:9/", true).policyClientInstalled()),
                "could not install the PolicyClient on this OpenJFX");
    }

    /** A release build (the default) ignores the dev-server override and serves the bundle with its token. */
    @Test
    void releaseBuildIgnoresTheDevServerOverride() throws Exception
    {
        assumeTrue(ReactiveRuntime.isReleaseBuild(), "dev build");
        final String key = DevMode.DEV_URL_PROPERTY_PREFIX + "dev-override";
        System.setProperty(key, outsideOrigin + "/dev/");
        try
        {
            final TestBridge b = new TestBridge();
            final ReactivePanel p = onEdt(() -> ReactivePanel.builder("dev-override", HardeningFxTest.class)
                    .webRoot("hardenweb").bridge(b).consoleSink((o, p_, m, s, l) -> { }).build());
            try
            {
                await("the bundle", () -> !b.ready.isEmpty());
                assertFalse(p.pageUrl().startsWith(outsideOrigin), p.pageUrl());
                assertTrue(p.pageUrl().matches("http://127\\.0\\.0\\.1:\\d+/[A-Za-z0-9_-]{43}/"), p.pageUrl());
                assertTrue(b.ready.get(0).contains(p.pageUrl()), b.ready.toString());
                assertFalse(outsideHits.stream().anyMatch(h -> h.contains("/dev/")), outsideHits.toString());
            } finally
            {
                onEdt(() -> {
                    p.destroy();
                    return null;
                });
            }
        } finally
        {
            System.clearProperty(key);
        }
    }

    /** Only in a dev build (-PtakxReactiveDevBuild=true): the override loads the dev server, locked to its origin. */
    @Test
    void devBuildLoadsTheDevServer() throws Exception
    {
        assumeFalse(ReactiveRuntime.isReleaseBuild(), "release build");
        final String key = DevMode.DEV_URL_PROPERTY_PREFIX + "dev-server";
        System.setProperty(key, outsideOrigin + "/dev/");
        try
        {
            final TestBridge b = new TestBridge();
            final ReactivePanel p = onEdt(() -> ReactivePanel.builder("dev-server", HardeningFxTest.class)
                    .webRoot("hardenweb").bridge(b).build());
            try
            {
                await("the dev server's page", () -> !b.ready.isEmpty());
                assertEquals(outsideOrigin + "/dev/", p.pageUrl());
                assertEquals(outsideOrigin, p.origin());
                assertTrue(b.ready.get(0).contains(outsideOrigin + "/dev/"), b.ready.toString());
            } finally
            {
                onEdt(() -> {
                    p.destroy();
                    return null;
                });
            }
        } finally
        {
            System.clearProperty(key);
        }
    }

    /** Page locations, console sources and messages holding the token reach the TAKX log redacted. */
    @Test
    void tokenNeverReachesTheLog() throws Exception
    {
        final PrintStream err = System.err;
        final ByteArrayOutputStream captured = new ByteArrayOutputStream();
        final ReactivePanel[] p = new ReactivePanel[1];
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try
        {
            final TestBridge b = new TestBridge();
            // The default console sink: the TAKX log.
            p[0] = onEdt(() -> ReactivePanel.builder("log-plugin", HardeningFxTest.class).webRoot("hardenweb")
                    .bridge(b).build());
            await("the page", () -> !b.ready.isEmpty());
            await("the console line with location.href",
                    () -> captured.toString(StandardCharsets.UTF_8).contains("hardening page at"));
            p[0].emit("attempt", "{\"how\":\"location\",\"url\":\"" + outsideOrigin + "/x?t="
                    + p[0].pageUrl().replaceAll(".*/([^/]+)/$", "$1") + "\"}");
            await("the block", () -> p[0].blockedNavigations() > 0);
        } finally
        {
            System.setErr(err);
            if (p[0] != null) onEdt(() -> {
                p[0].destroy();
                return null;
            });
        }
        final String log = captured.toString(StandardCharsets.UTF_8);
        final String token = p[0].pageUrl().replaceAll(".*/([^/]+)/$", "$1");
        assertTrue(log.contains("[console:log-plugin/hardenweb] hardening page at"), log);
        assertTrue(log.contains("bridge injected"), log);
        assertTrue(log.contains("blocked navigate"), log);
        assertFalse(log.contains(token), "the session token was logged:\n" + log);
    }

    /**
     * A stock {@code npm create vite@6 -- --template react-ts} app, built with {@code vite build --base ./} and
     * nothing else changed (src/test/resources/vitestock), runs under the CSP: React renders, handles a click,
     * its CSS and images load, and nothing is refused.
     */
    @Test
    void stockViteReactBuildRunsUnderTheCsp() throws Exception
    {
        final List<String> lines = new CopyOnWriteArrayList<>();
        final TestBridge b = new TestBridge();
        final ReactivePanel p = onEdt(() -> ReactivePanel.builder("vite-stock", HardeningFxTest.class)
                .webRoot("vitestock").bridge(b).consoleSink((o, p_, m, s, l) -> lines.add(m)).build());
        try
        {
            await("React to render the counter", () -> "count is 0".equals(js(p,
                    "(document.querySelector('#root button') || {}).textContent || null")));
            js(p, "document.querySelector('#root button').click(); null");
            await("the click", () -> "count is 1".equals(js(p, "document.querySelector('#root button').textContent")));
            await("both logos to load", () -> Boolean.TRUE.equals(js(p, "Array.from(document.images).length === 2 && "
                    + "Array.from(document.images).every(i => i.complete && i.naturalWidth > 0)")));
            // index.css from the bundle applied (#root { max-width: 1280px } in App.css).
            assertEquals("1280px", js(p, "getComputedStyle(document.getElementById('root')).maxWidth"));
            assertEquals(List.of(), lines.stream().filter(l -> l.contains("Refused")).toList(), lines.toString());
            assertEquals(0, p.blockedNavigations());
        } finally
        {
            onEdt(() -> {
                p.destroy();
                return null;
            });
        }
    }

    // --- helpers

    private static void attempt(String how, String url)
    {
        panel.emit("attempt", "{\"how\":" + Js.string(how) + ",\"url\":" + (url == null ? "null" : Js.string(url)) + "}");
    }

    /** Runs an attempt the page reports on, and returns its result. */
    private static String report(String how, String url) throws Exception
    {
        return reportOn(panel, bridge, how, url);
    }

    private static String reportOn(ReactivePanel panel, TestBridge bridge, String how, String url) throws Exception
    {
        final String prefix = "attempt {\"how\":\"" + how + "\",\"result\":\"";
        final int before = bridge.events.size();
        panel.emit("attempt", "{\"how\":" + Js.string(how) + ",\"url\":" + (url == null ? "null" : Js.string(url)) + "}");
        await(how + " report", () -> bridge.events.subList(before, bridge.events.size()).stream()
                .anyMatch(e -> e.startsWith(prefix)));
        final String e = bridge.events.subList(before, bridge.events.size()).stream().filter(x -> x.startsWith(prefix))
                .findFirst().orElseThrow();
        return e.substring(prefix.length(), e.length() - 2);
    }

    private static boolean refusedSince(int index)
    {
        return console.subList(index, console.size()).stream().anyMatch(l -> l.contains("Refused"));
    }

    /** The panel shows its own page, which still holds the bridge and answers events. */
    private static void stillOnItsPage(String after) throws Exception
    {
        assertEquals(panel.pageUrl(), fx(() -> panel.webView().getEngine().getLocation()), "location after " + after);
        assertEquals(panel.pageUrl(), panel.bridgeLocation(), "bridge after " + after);
        final String marker = "{\"after\":" + Js.string(after) + "}";
        panel.emit("echo", marker);
        await("the page to answer after " + after, () -> bridge.events.contains("echo " + marker));
    }

    private static void echo(ReactivePanel p, TestBridge b, String after) throws Exception
    {
        final String marker = "{\"after\":" + Js.string(after) + "}";
        p.emit("echo", marker);
        await("the page to answer after " + after, () -> b.events.contains("echo " + marker));
    }

    /** A site with a page and a same-origin URL that redirects to the outside origin. */
    private static HttpServer redirectingSite() throws IOException
    {
        final HttpServer s = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        s.createContext("/", ex -> {
            if (ex.getRequestURI().getPath().equals("/redirect"))
            {
                ex.getResponseHeaders().set("Location", outsideOrigin + "/redirected");
                ex.sendResponseHeaders(302, -1);
            } else
            {
                final byte[] b = "<!doctype html><title>site</title><p>site".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "text/html");
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
            }
            ex.close();
        });
        s.start();
        return s;
    }

    /** A bare WebView locked to {@code origin}, showing {@code origin/page}. */
    private static WebEngine rawEngine(String origin, NavigationLock[] lock, boolean usePolicyClient) throws Exception
    {
        final WebEngine eng = fx(() -> {
            final WebEngine e = new WebView().getEngine();
            lock[0] = NavigationLock.install(e, new NavigationPolicy(origin), "raw", origin + "/page", usePolicyClient);
            e.load(origin + "/page");
            return e;
        });
        await("the raw page", () -> fx(() -> eng.getLoadWorker().getState() == Worker.State.SUCCEEDED));
        return eng;
    }

    private static Object js(ReactivePanel p, String script) throws Exception
    {
        return fx(() -> {
            final WebView v = p.webView();
            return v == null ? null : v.getEngine().executeScript(script);
        });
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
        while (!condition.get())
        {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(20);
        }
    }
}
