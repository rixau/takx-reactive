package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The real server, over loopback, serving src/test/resources/testweb from the test class loader. */
class AssetServerTest
{
    private static HttpURLConnection get(String url) throws IOException
    {
        final HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setConnectTimeout(2000);
        c.setReadTimeout(2000);
        return c;
    }

    private static String read(HttpURLConnection c) throws IOException
    {
        return new String(c.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    @Test
    void servesBundleFromClassLoaderOnLoopback() throws IOException
    {
        try (AssetServer s = AssetServer.start("test", AssetSource.classLoader(getClass().getClassLoader(), "testweb"), null))
        {
            assertTrue(s.indexUrl().matches("http://127\\.0\\.0\\.1:\\d+/[A-Za-z0-9_-]{43}/"), s.indexUrl());
            final String base = s.indexUrl();

            final HttpURLConnection index = get(s.indexUrl());
            assertEquals(200, index.getResponseCode());
            assertEquals("text/html; charset=utf-8", index.getContentType());
            assertEquals("nosniff", index.getHeaderField("X-Content-Type-Options"));
            assertTrue(read(index).contains("runtime test page"));

            final HttpURLConnection js = get(base + "assets/app.js");
            assertEquals(200, js.getResponseCode());
            assertEquals("text/javascript; charset=utf-8", js.getContentType());

            assertEquals("text/css; charset=utf-8", get(base + "assets/style.css").getContentType());
            assertEquals(200, get(base + "sub/").getResponseCode());
            assertEquals(404, get(base + "missing.js").getResponseCode());
            // A directory in the bundle is not a file.
            assertEquals(404, get(base + "assets").getResponseCode());
            // Only files under the web root: this class is on the same class loader, outside testweb/.
            assertEquals(404, get(base + "dev/atakreactive/takx/runtime/AssetServerTest.class").getResponseCode());
            assertEquals(400, get(base + "a/%2e%2e/index.html").getResponseCode());

            final HttpURLConnection post = get(s.indexUrl());
            post.setRequestMethod("POST");
            assertEquals(405, post.getResponseCode());
            assertEquals("GET, HEAD", post.getHeaderField("Allow"));
        }
    }

    /**
     * Bound to 127.0.0.1 only: not 0.0.0.0 (every interface) and not "localhost" (which may be ::1). A connection to
     * any other address of this machine is refused: 127.0.0.2 (on Linux every 127/8 address reaches this host, so a
     * wildcard bind would accept it), ::1, and a LAN address if there is one.
     */
    @Test
    void bindsLoopbackOnly() throws IOException
    {
        try (AssetServer s = AssetServer.start("test", AssetSource.classLoader(getClass().getClassLoader(), "testweb"), null))
        {
            final InetSocketAddress bound = s.address();
            assertEquals("127.0.0.1", bound.getAddress().getHostAddress());
            assertFalse(bound.getAddress().isAnyLocalAddress());
            assertTrue(connects(InetAddress.getByName("127.0.0.1"), s.port()), "control: 127.0.0.1 must connect");
            final java.util.List<InetAddress> others = new java.util.ArrayList<>();
            others.add(InetAddress.getByName("::1"));
            if (System.getProperty("os.name").toLowerCase().contains("linux")) others.add(InetAddress.getByName("127.0.0.2"));
            final InetAddress lan = nonLoopbackAddress();
            if (lan != null) others.add(lan);
            for (InetAddress other : others)
            {
                assertFalse(connects(other, s.port()), "asset server reachable on " + other.getHostAddress());
            }
        }
    }

    private static boolean connects(InetAddress address, int port)
    {
        try (Socket socket = new Socket())
        {
            socket.connect(new InetSocketAddress(address, port), 1000);
            return true;
        } catch (IOException refused)
        {
            return false;
        }
    }

    /** Other local processes and browser pages don't have the token: they get 403 and none of the bundle. */
    @Test
    void requestsWithoutTheSessionTokenAre403() throws IOException
    {
        try (AssetServer s = AssetServer.start("test", AssetSource.classLoader(getClass().getClassLoader(), "testweb"), null);
             AssetServer other = AssetServer.start("test2", AssetSource.classLoader(getClass().getClassLoader(), "testweb"), null))
        {
            final String token = s.token().value();
            final String o = s.origin();
            final String flipped = (token.charAt(0) == 'A' ? 'B' : 'A') + token.substring(1);
            for (String path : new String[]{"/", "/index.html", "/assets/app.js", "/sub/", "/missing", "/" + token,
                    "/" + flipped + "/", "/" + flipped + "/index.html", "/" + other.token().value() + "/",
                    "/" + token.substring(0, 42) + "/", "/x/" + token + "/", "/" + token.toLowerCase() + "/"})
            {
                final HttpURLConnection c = get(o + path);
                assertEquals(403, c.getResponseCode(), path);
                final String body = new String(c.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
                assertFalse(body.contains("runtime test page"), path);
                assertEquals(AssetServer.CONTENT_SECURITY_POLICY, c.getHeaderField("Content-Security-Policy"));
            }
            // Refused before the method is looked at, so an unauthenticated client can't tell 405 from 404.
            final HttpURLConnection post = get(o + "/");
            post.setRequestMethod("POST");
            assertEquals(403, post.getResponseCode());
            final HttpURLConnection head = get(o + "/index.html");
            head.setRequestMethod("HEAD");
            assertEquals(403, head.getResponseCode());
            // With the token it works, and each server has its own.
            assertEquals(200, get(s.indexUrl()).getResponseCode());
            assertEquals(200, get(other.indexUrl()).getResponseCode());
            assertNotEquals(token, other.token().value());
            assertEquals(403, get(o + "/" + other.token().value() + "/").getResponseCode());
        }
    }

    @Test
    void aNewTokenOnEveryStartEvenOnTheSavedPort() throws IOException
    {
        final Path portFile = Files.createTempDirectory("port").resolve("port");
        final AssetSource src = AssetSource.classLoader(getClass().getClassLoader(), "testweb");
        final String first;
        final int port;
        try (AssetServer s = AssetServer.start("p", src, portFile))
        {
            first = s.indexUrl();
            port = s.port();
        }
        try (AssetServer s = AssetServer.start("p", src, portFile))
        {
            assertEquals(port, s.port(), "same origin");
            assertNotEquals(first, s.indexUrl(), "new token");
            assertEquals(403, get(first).getResponseCode(), "the previous run's URL no longer works");
        }
    }

    /**
     * The CSP on every response (HTML, scripts, errors) limits scripts, styles, fetch/XHR and frames to the asset
     * origin, and allows no inline or eval'd script.
     */
    @Test
    void contentSecurityPolicyOnEveryResponse() throws IOException
    {
        try (AssetServer s = AssetServer.start("test", AssetSource.classLoader(getClass().getClassLoader(), "testweb"), null))
        {
            for (String url : new String[]{s.indexUrl(), s.indexUrl() + "sub/", s.indexUrl() + "assets/app.js",
                    s.indexUrl() + "missing", s.origin() + "/"})
            {
                final HttpURLConnection c = get(url);
                c.getResponseCode();
                assertEquals(AssetServer.CONTENT_SECURITY_POLICY, c.getHeaderField("Content-Security-Policy"), url);
                assertEquals("no-referrer", c.getHeaderField("Referrer-Policy"), url);
                assertEquals("nosniff", c.getHeaderField("X-Content-Type-Options"), url);
            }
        }
        final java.util.Map<String, String> d = new java.util.HashMap<>();
        for (String directive : AssetServer.CONTENT_SECURITY_POLICY.split(";"))
        {
            final String[] parts = directive.trim().split(" ", 2);
            d.put(parts[0], parts.length > 1 ? parts[1] : "");
        }
        assertEquals("'none'", d.get("default-src"));
        assertEquals("'self'", d.get("script-src"), "scripts: own origin only, no inline, no eval");
        assertEquals("'self'", d.get("connect-src"), "fetch/XHR: own origin only");
        assertEquals("'self'", d.get("frame-src"));
        assertEquals("'self'", d.get("child-src"));
        assertEquals("'self' blob:", d.get("worker-src"), "blob: workers inherit this policy (HardeningFxTest)");
        assertEquals("'self'", d.get("form-action"));
        assertEquals("'self'", d.get("base-uri"));
        assertEquals("'none'", d.get("object-src"));
        // JavaFX 21's WebKit doesn't know manifest-src and logs it as unrecognized on every page load (#180);
        // default-src 'none' covers web app manifests instead. CspDirectivesFxTest checks the whole policy in WebKit.
        assertFalse(d.containsKey("manifest-src"), AssetServer.CONTENT_SECURITY_POLICY);
        assertEquals("'self' 'unsafe-inline'", d.get("style-src"), "styles: own origin plus inline, never remote");
        for (String v : d.values())
        {
            assertFalse(v.contains("*") || v.contains("http") || v.contains("unsafe-eval"), v);
        }
    }

    /** The token is never logged in full: not at start, not for a 404 under it, not for a refused request. */
    @Test
    void tokenNeverLoggedInFull() throws IOException
    {
        final java.io.PrintStream err = System.err;
        final java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
        final String token;
        System.setErr(new java.io.PrintStream(captured, true, StandardCharsets.UTF_8));
        try (AssetServer s = AssetServer.start("logged", AssetSource.classLoader(getClass().getClassLoader(), "testweb"), null))
        {
            token = s.token().value();
            assertEquals(404, get(s.indexUrl() + "missing.js").getResponseCode());
            assertEquals(403, get(s.origin() + "/x" + token + "/").getResponseCode());
            assertEquals(403, get(s.origin() + "/" + token).getResponseCode());
        } finally
        {
            System.setErr(err);
        }
        final String log = captured.toString(StandardCharsets.UTF_8);
        assertTrue(log.contains("asset server for logged"), "nothing captured: " + log);
        assertTrue(log.contains("missing.js -> 404"), log);
        assertTrue(log.contains("without the session token -> 403"), log);
        assertFalse(log.contains(token), log);
        assertTrue(log.contains(token.substring(0, 4) + "…"), log);
    }

    /** An in-memory bundle: an index, one asset, and a file outside {@code assets/} (Vite's {@code public/}). */
    private static AssetSource bundle()
    {
        final java.util.Map<String, byte[]> files = java.util.Map.of(
                "index.html", "<p>page</p>".getBytes(StandardCharsets.UTF_8),
                "assets/app.js", "export {}".getBytes(StandardCharsets.UTF_8),
                "vite.svg", "<svg/>".getBytes(StandardCharsets.UTF_8));
        return new AssetSource()
        {
            @Override
            public byte[] read(String path)
            {
                return files.get(path);
            }

            @Override
            public String describe()
            {
                return "in-memory bundle";
            }
        };
    }

    /** Runs {@code body} with System.err captured (the runtime's log goes there in tests) and returns what it got. */
    private static String captureLog(IoRunnable body) throws IOException
    {
        final java.io.PrintStream err = System.err;
        final java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
        System.setErr(new java.io.PrintStream(captured, true, StandardCharsets.UTF_8));
        try
        {
            body.run();
        } finally
        {
            System.setErr(err);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    private interface IoRunnable
    {
        void run() throws IOException;
    }

    private static int count(String text, String part)
    {
        int n = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + part.length())) n++;
        return n;
    }

    /** A tokenless request: status, body and the headers the hint must not change. */
    private static String refused(String url, String method) throws IOException
    {
        final HttpURLConnection c = get(url);
        c.setRequestMethod(method);
        assertEquals(403, c.getResponseCode(), url);
        assertEquals("text/plain; charset=utf-8", c.getContentType(), url);
        assertEquals(AssetServer.CONTENT_SECURITY_POLICY, c.getHeaderField("Content-Security-Policy"), url);
        assertEquals("no-referrer", c.getHeaderField("Referrer-Policy"), url);
        assertEquals("nosniff", c.getHeaderField("X-Content-Type-Options"), url);
        return "HEAD".equals(method) ? "" : new String(c.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    /**
     * A page built with Vite's default {@code base: '/'} asks for {@code /assets/...} without the token (#264): the
     * refusal names the cause once per server, later ones say what they are, and the answer is the same 403.
     */
    @Test
    void rootAbsoluteAssetUrlLogsTheViteBaseHintOnce() throws IOException
    {
        final String[] token = new String[1];
        final String log = captureLog(() -> {
            try (AssetServer s = AssetServer.start("hinted", bundle(), null))
            {
                token[0] = s.token().value();
                assertEquals("forbidden", refused(s.origin() + "/assets/x.js?k=querysecret#frag", "GET"));
                assertEquals("forbidden", refused(s.origin() + "/vite.svg", "GET"));
                assertEquals("", refused(s.origin() + "/assets/app.js", "HEAD"));
                assertEquals("forbidden", refused(s.origin() + "/favicon.ico", "GET"));
                // With the token the same files are served as before.
                assertEquals(200, get(s.indexUrl() + "assets/app.js").getResponseCode());
                assertEquals(200, get(s.indexUrl() + "vite.svg").getResponseCode());
            }
        });
        assertEquals(1, count(log, "Vite `base: './'`"), log);
        assertTrue(log.contains("GET /assets/x.js without the session token -> 403 (1 refused so far); "
                + AssetServer.ROOT_ABSOLUTE_HINT), log);
        assertTrue(log.contains("GET /vite.svg without the session token -> 403 (2 refused so far); root-absolute URL "
                + "(see the hint above)"), log);
        assertTrue(log.contains("HEAD /assets/app.js without the session token -> 403 (3 refused so far); "
                + "root-absolute URL (see the hint above)"), log);
        final String favicon = log.lines().filter(l -> l.contains("GET /favicon.ico")).findFirst().orElse("");
        assertTrue(favicon.endsWith("without the session token -> 403 (4 refused so far)"), log);
        assertFalse(log.contains("querysecret") || log.contains("frag"), log);
        assertFalse(log.contains(token[0]), log);
    }

    /** Refusals that aren't a root-absolute bundle URL keep today's line, with no hint (#264). */
    @Test
    void otherRefusalsGetNoViteBaseHint() throws IOException
    {
        final String[] token = new String[1];
        final String log = captureLog(() -> {
            try (AssetServer s = AssetServer.start("unhinted", bundle(), null))
            {
                token[0] = s.token().value();
                final String o = s.origin();
                final String flipped = (token[0].charAt(0) == 'A' ? 'B' : 'A') + token[0].substring(1);
                for (String path : new String[]{"/favicon.ico", "/etc/passwd", "/", "/index.html", "/assets/",
                        "/assets/../etc/passwd", "/sub/", "/" + flipped + "/assets/app.js", "/x" + token[0] + "/"})
                {
                    assertEquals("forbidden", refused(o + path, "GET"), path);
                }
                // Not a page's asset request: POST is never a bundle fetch.
                assertEquals("forbidden", refused(o + "/assets/x.js", "POST"));
            }
        });
        assertTrue(log.contains("GET /etc/passwd without the session token -> 403"), log);
        assertFalse(log.contains("root-absolute"), log);
        assertFalse(log.contains("base: './'"), log);
        assertFalse(log.contains(token[0]), log);
    }

    /**
     * The hint is logged once per server even after the refusal log's rate limit has kicked in, and the rate limit
     * still holds for everything else, root-absolute URLs included (#264).
     */
    @Test
    void viteBaseHintSurvivesTheRateLimitWhichStillApplies() throws IOException
    {
        final String log = captureLog(() -> {
            try (AssetServer s = AssetServer.start("limited", bundle(), null))
            {
                for (int i = 0; i < 20; i++) refused(s.origin() + "/probe" + i, "GET");
                refused(s.origin() + "/assets/late.js", "GET");   // 21st: past the first 10, but the hint is due
                refused(s.origin() + "/assets/later.js", "GET");  // 22nd: rate-limited, not logged
                for (int i = 23; i <= 100; i++) refused(s.origin() + "/probe" + i, "GET");
            }
        });
        assertEquals(10, count(log, "GET /probe") - (log.contains("GET /probe100 ") ? 1 : 0), log);
        assertTrue(log.contains("GET /assets/late.js without the session token -> 403 (21 refused so far); "
                + AssetServer.ROOT_ABSOLUTE_HINT), log);
        assertFalse(log.contains("later.js"), log);
        assertTrue(log.contains("GET /probe100 without the session token -> 403 (100 refused so far)"), log);
        assertEquals(1, count(log, "root-absolute"), log);
    }

    private static InetAddress nonLoopbackAddress() throws IOException
    {
        for (var nif : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces()))
        {
            if (!nif.isUp() || nif.isLoopback()) continue;
            for (var a : java.util.Collections.list(nif.getInetAddresses()))
            {
                if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) return a;
            }
        }
        return null;
    }

    @Test
    void onePerPluginKeptAfterItsLastPanel() throws IOException
    {
        final ClassLoader cl = getClass().getClassLoader();
        final AssetServers.Lease a = AssetServers.acquire("srv-a", cl, "testweb", null);
        final AssetServers.Lease b = AssetServers.acquire("srv-a", cl, "testweb", null);
        final AssetServers.Lease other = AssetServers.acquire("srv-other", cl, "testweb", null);
        assertSame(a.server(), b.server(), "panels of one plugin share a server");
        assertNotSame(a.server(), other.server(), "another plugin id gets its own origin, even from the same jar");
        assertEquals(2, AssetServers.leases("srv-a"));
        a.close();
        a.close(); // idempotent
        assertEquals(1, AssetServers.leases("srv-a"));
        b.close();
        assertEquals(0, AssetServers.leases("srv-a"));
        // No panels left, but the server (and so the origin) stays for the plugin's next start.
        assertEquals(200, get(b.server().indexUrl()).getResponseCode());
        final AssetServers.Lease again = AssetServers.acquire("srv-a", cl, "testweb", null);
        assertSame(a.server(), again.server());
        again.close();
        other.close();
    }

    @Test
    void reloadedPluginGetsANewServerOnTheSamePort() throws IOException
    {
        final Path portFile = Files.createTempDirectory("port").resolve("port");
        final AssetServers.Lease first = AssetServers.acquire("srv-reload", getClass().getClassLoader(), "testweb", portFile);
        first.close();
        final AssetServers.Lease reloaded = AssetServers.acquire("srv-reload", new ClassLoader(getClass().getClassLoader()) { },
                "testweb", portFile);
        assertNotSame(first.server(), reloaded.server());
        assertEquals(first.server().port(), reloaded.server().port());
        reloaded.close();
    }

    @Test
    void savedPortIsReusedAndReplacedWhenTaken() throws IOException
    {
        final Path portFile = Files.createTempDirectory("port").resolve("port");
        final AssetSource src = AssetSource.classLoader(getClass().getClassLoader(), "testweb");
        final int port;
        try (AssetServer s = AssetServer.start("p", src, portFile))
        {
            port = s.port();
            assertEquals(String.valueOf(port), Files.readString(portFile).trim(), "port saved");
        }
        // "TAKX restart": the next start binds the saved port, so the origin is the same.
        try (AssetServer s = AssetServer.start("p", src, portFile))
        {
            assertEquals(port, s.port());
            // Taken (here by s itself): fall back to a new port and save it.
            try (AssetServer t = AssetServer.start("p", src, portFile))
            {
                assertNotEquals(port, t.port());
                assertEquals(String.valueOf(t.port()), Files.readString(portFile).trim());
            }
        }
        Files.writeString(portFile, "garbage");
        try (AssetServer s = AssetServer.start("p", src, portFile))
        {
            assertTrue(s.port() > 0);
        }
    }

    @Test
    void twoWebRootsUnderOneIdAreSeparateServers() throws IOException
    {
        final ClassLoader cl = getClass().getClassLoader();
        final AssetServers.Lease a = AssetServers.acquire("multi", cl, "testweb", null);
        final AssetServers.Lease b = AssetServers.acquire("multi", cl, "testweb2", null);
        try
        {
            assertNotSame(a.server(), b.server(), "each web root has its own server and origin");
            assertNotEquals(a.server().port(), b.server().port());
            assertFalse(read(get(a.server().indexUrl())).contains("SECOND-BUNDLE"), "panel A must keep its bundle");
            assertTrue(read(get(b.server().indexUrl())).contains("SECOND-BUNDLE"));
            assertEquals(2, AssetServers.leases("multi"));
        } finally
        {
            a.close();
            b.close();
        }
    }

    @Test
    void idHeldByAnotherClassLoaderIsRefusedAndTheHolderKeepsServing() throws IOException
    {
        final ClassLoader cl = getClass().getClassLoader();
        final AssetServers.Lease held = AssetServers.acquire("dup", cl, "testweb", null);
        final ClassLoader otherPlugin = new ClassLoader(cl) { };
        try
        {
            final IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> AssetServers.acquire("dup", otherPlugin, "testweb", null));
            assertTrue(e.getMessage().contains("already in use"), e.getMessage());
            assertThrows(IllegalStateException.class, () -> AssetServers.acquire("dup", otherPlugin, "testweb2", null));
            assertEquals(1, AssetServers.leases("dup"));
            assertEquals(200, get(held.server().indexUrl()).getResponseCode());
        } finally
        {
            held.close();
        }
        // With no panels left, another class loader is a reload: it takes the id over.
        final AssetServers.Lease reloaded = AssetServers.acquire("dup", otherPlugin, "testweb", null);
        assertNotSame(held.server(), reloaded.server());
        reloaded.close();
    }

    @Test
    void serverDoesNotPinAStoppedPluginsClassLoader() throws Exception
    {
        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) { };
        final java.lang.ref.WeakReference<ClassLoader> ref = new java.lang.ref.WeakReference<>(loader);
        final AssetServers.Lease lease = AssetServers.acquire("pinned", loader, "testweb", null);
        final AssetServer server = lease.server();
        assertEquals(200, get(server.indexUrl()).getResponseCode());
        lease.close();
        loader = null;
        final long deadline = System.nanoTime() + 10_000_000_000L;
        while (ref.get() != null && System.nanoTime() < deadline)
        {
            System.gc();
            Thread.sleep(50);
        }
        assertNull(ref.get(), "the kept server still references the plugin's class loader");
        assertEquals(404, get(server.indexUrl()).getResponseCode(), "nothing served once the plugin is gone");
    }
}
