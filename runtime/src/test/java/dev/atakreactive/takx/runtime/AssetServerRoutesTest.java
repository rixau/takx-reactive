package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Plugin routes on the real asset server, over loopback (#227): behind the session token, GET/HEAD only, the server's
 * headers only, off the asset threads and bounded, and tied to the panels' leases. No display needed.
 */
class AssetServerRoutesTest
{
    private static final ClassLoader LOADER = AssetServerRoutesTest.class.getClassLoader();

    @AfterEach
    void stopServers()
    {
        AssetServers.stopAll();
    }

    private static AssetServer start(String owner)
    {
        try
        {
            return AssetServer.start(owner, AssetSource.classLoader(LOADER, "testweb"), null);
        } catch (IOException e)
        {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static Routes.Route route(String prefix, RouteHandler h)
    {
        return new Routes.Route(prefix, h, ReactivePanel.DEFAULT_ROUTE_TIMEOUT_MILLIS);
    }

    private static HttpURLConnection get(String url) throws IOException
    {
        return get(url, 5000);
    }

    private static HttpURLConnection get(String url, int readTimeout) throws IOException
    {
        final HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setConnectTimeout(2000);
        c.setReadTimeout(readTimeout);
        return c;
    }

    private static String body(HttpURLConnection c) throws IOException
    {
        final var in = c.getResponseCode() < 400 ? c.getInputStream() : c.getErrorStream();
        return in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }

    /** The route answers only past the session token; anything else is 403 and never reaches the handler. */
    @Test
    void routesAreBehindTheSessionToken() throws Exception
    {
        try (AssetServer s = start("rt"); AssetServer other = start("rt2"))
        {
            final List<String> seen = new CopyOnWriteArrayList<>();
            s.routes().add("panel", List.of(route("/x/", req -> {
                seen.add(req.method() + " " + req.path() + " " + req.query());
                return RouteResponse.ok("image/png", new byte[]{1, 2, 3});
            })));
            final HttpURLConnection ok = get(s.indexUrl() + "x/icon/42?size=big&a=%20");
            assertEquals(200, ok.getResponseCode());
            assertEquals("image/png", ok.getContentType());
            assertEquals(3, ok.getInputStream().readAllBytes().length);
            assertEquals(List.of("GET icon/42 size=big&a=%20"), seen);

            // No token, a wrong token, another server's token, the token without its slash: 403, handler never called.
            final String token = s.token().value();
            final String wrong = (token.charAt(0) == 'A' ? 'B' : 'A') + token.substring(1);
            for (String url : List.of(s.origin() + "/x/icon/42", s.origin() + "/" + wrong + "/x/icon/42",
                    s.origin() + other.token().pathPrefix() + "x/icon/42", s.origin() + "/" + token + "x/icon/42",
                    s.origin() + "/x/" + token + "/x/icon/42"))
            {
                final HttpURLConnection c = get(url);
                assertEquals(403, c.getResponseCode(), url);
                assertEquals("forbidden", body(c));
                assertEquals(AssetServer.CONTENT_SECURITY_POLICY, c.getHeaderField("Content-Security-Policy"));
            }
            assertEquals(1, seen.size(), "a request without the token reached the handler: " + seen);
        }
    }

    /** Every route response carries the server's headers, with the route policy; the handler can't add any. */
    @Test
    void routeResponsesCarryTheServerHeadersAndTheStricterPolicy() throws Exception
    {
        try (AssetServer s = start("rt"))
        {
            s.routes().add("panel", List.of(route("/x/", req -> RouteResponse.ok("image/svg+xml", "<svg/>".getBytes()))));
            final HttpURLConnection c = get(s.indexUrl() + "x/a.svg");
            assertEquals(200, c.getResponseCode());
            assertEquals(AssetServer.ROUTE_CONTENT_SECURITY_POLICY, c.getHeaderField("Content-Security-Policy"));
            assertEquals("no-referrer", c.getHeaderField("Referrer-Policy"));
            assertEquals("nosniff", c.getHeaderField("X-Content-Type-Options"));
            assertEquals("no-cache", c.getHeaderField("Cache-Control"));
            assertNull(c.getHeaderField("Location"));
            assertTrue(AssetServer.ROUTE_CONTENT_SECURITY_POLICY.startsWith("sandbox;"));
            assertTrue(AssetServer.ROUTE_CONTENT_SECURITY_POLICY.contains("script-src 'none'"));
            // The page's own policy is unchanged (img-src 'self' already covers a same-origin route).
            final HttpURLConnection index = get(s.indexUrl());
            assertEquals(AssetServer.CONTENT_SECURITY_POLICY, index.getHeaderField("Content-Security-Policy"));
            assertFalse(AssetServer.CONTENT_SECURITY_POLICY.contains("sandbox"));
        }
    }

    /** GET and HEAD only; HEAD gets the status and type without a body. */
    @Test
    void onlyGetAndHeadReachTheHandler() throws Exception
    {
        try (AssetServer s = start("rt"))
        {
            final List<String> seen = new CopyOnWriteArrayList<>();
            s.routes().add("panel", List.of(route("/x/", req -> {
                seen.add(req.method());
                return RouteResponse.ok("text/plain", "hello".getBytes());
            })));
            for (String m : List.of("POST", "PUT", "DELETE", "OPTIONS"))
            {
                final HttpURLConnection c = get(s.indexUrl() + "x/a");
                c.setRequestMethod(m);
                assertEquals(405, c.getResponseCode(), m);
                assertEquals("GET, HEAD", c.getHeaderField("Allow"));
                assertEquals(AssetServer.ROUTE_CONTENT_SECURITY_POLICY, c.getHeaderField("Content-Security-Policy"));
            }
            final HttpURLConnection head = get(s.indexUrl() + "x/a");
            head.setRequestMethod("HEAD");
            assertEquals(200, head.getResponseCode());
            assertEquals("text/plain", head.getContentType());
            assertEquals(0, head.getInputStream().readAllBytes().length);
            assertEquals(List.of("HEAD"), seen);
        }
    }

    /** The path below the prefix follows the bundle's rules; the longest prefix wins; a route beats bundle files. */
    @Test
    void pathsPrefixesAndBundleFiles() throws Exception
    {
        try (AssetServer s = start("rt"))
        {
            final List<String> seen = new CopyOnWriteArrayList<>();
            s.routes().add("panel", List.of(
                    route("/x/", req -> {
                        seen.add("x:" + req.path());
                        return RouteResponse.ok("text/plain", null);
                    }),
                    route("/x/deep/", req -> {
                        seen.add("deep:" + req.path());
                        return RouteResponse.ok("text/plain", null);
                    }),
                    route("/assets/", req -> RouteResponse.ok("text/plain", "from the route".getBytes()))));
            final String b = s.indexUrl();
            assertEquals(200, get(b + "x/").getResponseCode());
            assertEquals(200, get(b + "x/a/b").getResponseCode());
            assertEquals(200, get(b + "x/deep/c").getResponseCode());
            assertEquals(200, get(b + "x/%64eep/d").getResponseCode()); // decoded like the bundle: deep/
            assertEquals(List.of("x:", "x:a/b", "deep:c", "deep:d"), seen);
            for (String bad : List.of("x/a/../b", "x/a/%2e%2e/b", "x/a//b", "x/a/", "x/./a", "x/a%5Cb", "x/a%0Ab",
                    "x/a%2F%2E%2E%2Fb"))
            {
                assertEquals(400, get(b + bad).getResponseCode(), bad);
            }
            assertEquals(4, seen.size(), "a bad path reached the handler: " + seen);
            // The prefix without its slash is not the route: it falls through to the bundle.
            assertEquals(404, get(b + "x").getResponseCode());
            // The route wins over the bundle's assets/app.js; the bundle still serves everything else.
            final HttpURLConnection js = get(b + "assets/app.js");
            assertEquals("from the route", body(js));
            assertEquals(200, get(b).getResponseCode());
        }
    }

    /** What a handler can't do: redirect, smuggle a header, serve code, send too much; and throwing or null. */
    @Test
    void refusedResponsesAre500AndNullIs404() throws Exception
    {
        assertThrows(IllegalArgumentException.class, () -> RouteResponse.of(302, "text/plain", null));
        assertThrows(IllegalArgumentException.class, () -> RouteResponse.of(301, "text/plain", null));
        assertThrows(IllegalArgumentException.class, () -> RouteResponse.of(101, "text/plain", null));
        assertThrows(IllegalArgumentException.class, () -> RouteResponse.ok("text/plain\r\nLocation: /evil", null));
        assertThrows(IllegalArgumentException.class, () -> RouteResponse.ok("text/plain\nX: y", null));
        assertThrows(IllegalArgumentException.class, () -> RouteResponse.ok("", null));
        assertThrows(IllegalArgumentException.class, () -> RouteResponse.ok(null, null));
        for (String js : List.of("text/javascript", "application/javascript; charset=utf-8", "TEXT/JavaScript",
                "application/ecmascript", "text/x-javascript", "application/wasm", " text/javascript "))
        {
            assertThrows(IllegalArgumentException.class, () -> RouteResponse.ok(js, null), js);
        }
        assertThrows(IllegalArgumentException.class,
                () -> RouteResponse.ok("application/octet-stream", new byte[ReactivePanel.MAX_ROUTE_BODY_BYTES + 1]));
        assertEquals(ReactivePanel.MAX_ROUTE_BODY_BYTES,
                RouteResponse.ok("application/octet-stream", new byte[ReactivePanel.MAX_ROUTE_BODY_BYTES]).length());

        try (AssetServer s = start("rt"))
        {
            s.routes().add("panel", List.of(
                    route("/redirect/", req -> RouteResponse.of(302, "text/plain", null)),
                    route("/crlf/", req -> RouteResponse.ok("text/plain\r\nLocation: http://evil/", null)),
                    route("/js/", req -> RouteResponse.ok("text/javascript", "alert(1)".getBytes())),
                    route("/big/", req -> RouteResponse.ok("text/plain", new byte[ReactivePanel.MAX_ROUTE_BODY_BYTES + 1])),
                    route("/throws/", req -> {
                        throw new IOException("upstream said no for " + req.path());
                    }),
                    route("/null/", req -> null),
                    route("/status/", req -> RouteResponse.text(Integer.parseInt(req.path()), "s")),
                    route("/empty/", req -> RouteResponse.of(204, "text/plain", "ignored".getBytes()))));
            final String b = s.indexUrl();
            for (String p : List.of("redirect/a", "crlf/a", "js/a", "big/a", "throws/a"))
            {
                final HttpURLConnection c = get(b + p);
                c.setInstanceFollowRedirects(false);
                assertEquals(500, c.getResponseCode(), p);
                assertNull(c.getHeaderField("Location"), p);
                assertEquals("text/plain; charset=utf-8", c.getContentType(), p);
                assertEquals(AssetServer.ROUTE_CONTENT_SECURITY_POLICY, c.getHeaderField("Content-Security-Policy"));
            }
            assertEquals(404, get(b + "null/a").getResponseCode());
            assertEquals(418, get(b + "status/418").getResponseCode());
            assertEquals(503, get(b + "status/503").getResponseCode());
            assertEquals(204, get(b + "empty/a").getResponseCode());
        }
    }

    /** Handlers run on the server's route threads: not the asset threads, not the EDT (and never the FX thread). */
    @Test
    void handlersRunOnRouteThreads() throws Exception
    {
        try (AssetServer s = start("rt-threads"))
        {
            final AtomicReference<Thread> thread = new AtomicReference<>();
            final AtomicReference<Boolean> edt = new AtomicReference<>();
            s.routes().add("panel", List.of(route("/x/", req -> {
                thread.set(Thread.currentThread());
                edt.set(SwingUtilities.isEventDispatchThread());
                return RouteResponse.ok("text/plain", null);
            })));
            assertEquals(200, get(s.indexUrl() + "x/a").getResponseCode());
            final Thread t = thread.get();
            assertTrue(t.getName().startsWith("takx-reactive-rt-threads-route-"), t.getName());
            assertFalse(t.getName().startsWith("takx-reactive-assets-"));
            assertFalse(t.getName().contains("JavaFX"), t.getName());
            assertTrue(t.isDaemon());
            assertFalse(edt.get());
        }
    }

    /** A handler past its timeout gets 504 and is interrupted; one that answers in time is unaffected. */
    @Test
    void slowHandlerIs504AndInterrupted() throws Exception
    {
        try (AssetServer s = start("rt"))
        {
            final CountDownLatch interrupted = new CountDownLatch(1);
            s.routes().add("panel", List.of(new Routes.Route("/slow/", req -> {
                try
                {
                    Thread.sleep(30_000);
                } catch (InterruptedException e)
                {
                    interrupted.countDown();
                    throw e;
                }
                return RouteResponse.ok("text/plain", null);
            }, 300)));
            final long t0 = System.nanoTime();
            final HttpURLConnection c = get(s.indexUrl() + "slow/a");
            assertEquals(504, c.getResponseCode());
            final long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(ms >= 250 && ms < 5000, "answered after " + ms + " ms");
            assertEquals(AssetServer.ROUTE_CONTENT_SECURITY_POLICY, c.getHeaderField("Content-Security-Policy"));
            assertTrue(interrupted.await(5, TimeUnit.SECONDS), "the handler's thread wasn't interrupted");
        }
    }

    /**
     * Blocked handlers fill the route threads and the queue: the next request is 503 at once, while the bundle's
     * index.html and another plugin's server (and its route) still answer at once.
     */
    @Test
    void blockedHandlersDontDelayTheBundleOrAnotherServerAndAFullQueueIs503() throws Exception
    {
        final int held = ReactivePanel.ROUTE_THREADS + ReactivePanel.ROUTE_QUEUE;
        final ExecutorService clients = Executors.newFixedThreadPool(held);
        try (AssetServer s = start("rt-busy"); AssetServer other = start("rt-other"))
        {
            final CountDownLatch release = new CountDownLatch(1);
            final AtomicInteger running = new AtomicInteger();
            s.routes().add("panel", List.of(new Routes.Route("/x/", req -> {
                running.incrementAndGet();
                release.await();
                return RouteResponse.ok("text/plain", "late".getBytes());
            }, 60_000)));
            other.routes().add("panel", List.of(route("/x/", req -> RouteResponse.ok("text/plain", "other".getBytes()))));
            final List<Future<Integer>> pending = new ArrayList<>();
            for (int i = 0; i < held; i++)
            {
                final int n = i;
                pending.add(clients.submit(() -> get(s.indexUrl() + "x/" + n, 30_000).getResponseCode()));
            }
            await(() -> running.get() == ReactivePanel.ROUTE_THREADS, "every route thread busy");
            await(() -> s.routes().queued() == ReactivePanel.ROUTE_QUEUE, "the queue full");
            final int code = get(s.indexUrl() + "x/probe", 5000).getResponseCode();
            assertEquals(503, code, "a full queue must answer 503");

            final long t0 = System.nanoTime();
            final HttpURLConnection index = get(s.indexUrl(), 2000);
            assertEquals(200, index.getResponseCode());
            assertTrue(body(index).contains("runtime test page"));
            final HttpURLConnection o = get(other.indexUrl() + "x/a", 2000);
            assertEquals("other", body(o));
            final long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(ms < 1500, "the bundle and the other server took " + ms + " ms");

            release.countDown();
            for (Future<Integer> f : pending)
            {
                final int c = f.get(30, TimeUnit.SECONDS);
                assertTrue(c == 200 || c == 503, "a held request got " + c);
            }
        } finally
        {
            clients.shutdownNow();
        }
    }

    /** Log lines that can hold a route URL drop its query and fragment, after redacting the token (#227). */
    @Test
    void routeUrlsAreLoggedWithoutQueryOrFragment()
    {
        final SessionToken t = SessionToken.random();
        final String base = "http://127.0.0.1:4000" + t.pathPrefix() + "x/doc.html";
        final String r = t.value().substring(0, 4) + "…";
        assertEquals("http://127.0.0.1:4000/" + r + "/x/doc.html?…", NavigationLock.forLogWithoutQuery(base + "?q=secret#f"));
        assertEquals("http://127.0.0.1:4000/" + r + "/x/doc.html?…", NavigationLock.forLogWithoutQuery(base + "#f?q=secret"));
        assertEquals("http://127.0.0.1:4000/" + r + "/x/doc.html", NavigationLock.forLogWithoutQuery(base));
        assertEquals("(no URL)", NavigationLock.forLogWithoutQuery(null));
        assertFalse(NavigationLock.forLogWithoutQuery(base + "?" + t.value()).contains(t.value()));
    }

    /** Prefix rules. */
    @Test
    void prefixRules()
    {
        for (String ok : List.of("/x/", "/icons/v1/", "/a.b_c-d/", "/X9/"))
        {
            assertEquals(ok, Routes.checkPrefix(ok));
        }
        for (String bad : new String[]{null, "", "/", "//", "x/", "/x", "/x//y/", "/./", "/../", "/a/../", "/a b/",
                "/a%2f/", "/é/", "/__takx-reactive/", "/__takx-reactive/dev-wait/", "/__takxfoo/",
                "/" + "a".repeat(200) + "/"})
        {
            assertThrows(IllegalArgumentException.class, () -> Routes.checkPrefix(bad), String.valueOf(bad));
        }
        final ReactivePanel.Builder b = ReactivePanel.builder("rt", AssetServerRoutesTest.class);
        b.addRoute("/x/", req -> null);
        assertThrows(IllegalArgumentException.class, () -> b.addRoute("/x/", req -> null));
        assertThrows(IllegalArgumentException.class, () -> b.addRoute("/", req -> null));
        assertThrows(IllegalArgumentException.class, () -> b.addRoute("/y/", req -> null, Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> b.addRoute("/y/", req -> null, Duration.ofMillis(ReactivePanel.MAX_ROUTE_TIMEOUT_MILLIS + 1)));
        assertThrows(NullPointerException.class, () -> b.addRoute("/y/", null));
    }

    /**
     * Lifetime with {@link AssetServers}: two panels of one server can't register different handlers for a prefix;
     * the same handler is shared; a route stays while a panel that added it holds the server; the last release drops
     * every route and the server keeps no reference to the handler; a new class loader starts with its own routes.
     */
    @Test
    void routesFollowTheLeases() throws Exception
    {
        final byte[] one = "one".getBytes();
        // Capturing lambdas: a non-capturing one is a cached singleton the test class itself keeps.
        final RouteHandler[] h = {req -> RouteResponse.ok("text/plain", one)};
        final byte[] two = "two".getBytes();
        final RouteHandler other = req -> RouteResponse.ok("text/plain", two);
        final AssetServers.Lease a = AssetServers.acquire("rt-life", LOADER, "testweb", null,
                List.of(route("/x/", h[0]), route("/only-a/", h[0])));
        final AssetServer s = a.server();
        // Another handler for /x/ on the same server: refused, and no lease is taken.
        final IllegalStateException e = assertThrows(IllegalStateException.class, () -> AssetServers.acquire("rt-life",
                LOADER, "testweb", null, List.of(route("/y/", other), route("/x/", other))));
        assertTrue(e.getMessage().contains("/x/"), e.getMessage());
        assertEquals(1, AssetServers.leases("rt-life"));
        assertEquals(List.of("/only-a/", "/x/"), s.routes().prefixes());
        // The same timeout with a different object is still a different handler; a different timeout too.
        assertThrows(IllegalStateException.class, () -> AssetServers.acquire("rt-life", LOADER, "testweb", null,
                List.of(new Routes.Route("/x/", h[0], 5))));
        // The same handler is shared.
        final AssetServers.Lease b = AssetServers.acquire("rt-life", LOADER, "testweb", null,
                List.of(route("/x/", h[0]), route("/only-b/", other)));
        assertEquals(2, AssetServers.leases("rt-life"));
        assertEquals("one", body(get(s.indexUrl() + "x/a")));
        // a goes: its own route goes, the shared one stays for b.
        a.close();
        assertEquals(404, get(s.indexUrl() + "only-a/a").getResponseCode());
        assertEquals("one", body(get(s.indexUrl() + "x/a")));
        assertEquals("two", body(get(s.indexUrl() + "only-b/a")));
        // The last lease: no route left, requests fall through to the bundle, and the server holds no handler.
        final WeakReference<RouteHandler> gone = new WeakReference<>(h[0]);
        h[0] = null;
        b.close();
        assertEquals(List.of(), s.routes().prefixes());
        assertEquals(404, get(s.indexUrl() + "x/a").getResponseCode());
        assertEquals(1, AssetServers.running(), "the server is kept for the TAKX run");
        for (int i = 0; i < 50 && gone.get() != null; i++)
        {
            System.gc();
            Thread.sleep(20);
        }
        assertNull(gone.get(), "the server still holds the released panel's handler");
        for (Thread t : Thread.getAllStackTraces().keySet())
        {
            if (t.getName().startsWith("takx-reactive-rt-life-route-")) t.join(5000); // shut down: they end
            assertFalse(t.getName().startsWith("takx-reactive-rt-life-route-") && t.isAlive(), "left running: " + t);
        }

        // A reload (a new class loader, no panels left): a new server with only the new panel's routes.
        try (URLClassLoader reloaded = new URLClassLoader(new URL[0], LOADER))
        {
            final AssetServers.Lease c = AssetServers.acquire("rt-life", reloaded, "testweb", null,
                    List.of(route("/z/", other)));
            assertEquals(List.of("/z/"), c.server().routes().prefixes());
            assertEquals("two", body(get(c.server().indexUrl() + "z/a")));
            assertEquals(404, get(c.server().indexUrl() + "only-b/a").getResponseCode());
            c.close();
        }
    }

    /** Requests in flight when the last panel goes get 503 at once, not a hang until their timeout. */
    @Test
    void inFlightRequestsAre503WhenTheRoutesGo() throws Exception
    {
        final ExecutorService clients = Executors.newFixedThreadPool(2);
        try
        {
            final CountDownLatch started = new CountDownLatch(1);
            final AssetServers.Lease a = AssetServers.acquire("rt-gone", LOADER, "testweb", null,
                    List.of(new Routes.Route("/x/", req -> {
                        started.countDown();
                        Thread.sleep(60_000);
                        return RouteResponse.ok("text/plain", null);
                    }, 60_000)));
            final String url = a.server().indexUrl() + "x/a";
            final Future<Integer> f = clients.submit(() -> get(url, 30_000).getResponseCode());
            assertTrue(started.await(10, TimeUnit.SECONDS));
            final long t0 = System.nanoTime();
            a.close();
            assertEquals(503, f.get(10, TimeUnit.SECONDS));
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 3000);
        } finally
        {
            clients.shutdownNow();
        }
    }

    /**
     * The routes going claim every in-flight call before any handler is interrupted (#277): a handler that answers as
     * soon as it is interrupted never wins, and its thread is never interrupted while it writes. Before, it could
     * answer 500, or be cut off mid-write so the client's retried GET got the bundle's 404.
     */
    @Test
    void aHandlerAnsweringOnInterruptStillGets503WhenTheRoutesGo() throws Exception
    {
        final ExecutorService clients = Executors.newFixedThreadPool(1);
        try
        {
            for (int round = 0; round < 50; round++)
            {
                final CountDownLatch started = new CountDownLatch(1);
                final AssetServers.Lease a = AssetServers.acquire("rt-gone-race", LOADER, "testweb", null,
                        List.of(new Routes.Route("/x/", req -> {
                            started.countDown();
                            try
                            {
                                Thread.sleep(60_000);
                            } catch (InterruptedException e)
                            {
                                return RouteResponse.ok("text/plain", null); // answers the moment it is interrupted
                            }
                            throw new IllegalStateException("never interrupted");
                        }, 60_000)));
                final String url = a.server().indexUrl() + "x/a";
                final Future<Integer> f = clients.submit(() -> get(url, 30_000).getResponseCode());
                assertTrue(started.await(10, TimeUnit.SECONDS), "round " + round);
                a.close();
                assertEquals(503, f.get(10, TimeUnit.SECONDS), "round " + round);
            }
        } finally
        {
            clients.shutdownNow();
        }
    }

    private static void await(java.util.function.BooleanSupplier c, String what) throws InterruptedException
    {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!c.getAsBoolean())
        {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(20);
        }
    }
}
