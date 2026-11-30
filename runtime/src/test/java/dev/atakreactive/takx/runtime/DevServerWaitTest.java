package dev.atakreactive.takx.runtime;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static dev.atakreactive.takx.runtime.NavigationPolicy.Action.NAVIGATE;
import static dev.atakreactive.takx.runtime.NavigationPolicy.Action.NEW_WINDOW;
import static dev.atakreactive.takx.runtime.NavigationPolicy.Action.REDIRECT;
import static dev.atakreactive.takx.runtime.NavigationPolicy.Action.SUBMIT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The dev-server waiting page (#77) without JavaFX: the retry policy, the lock's exception, the served route. */
class DevServerWaitTest
{
    private static final String WAIT = "http://127.0.0.1:40001/tok/__takx-reactive/dev-wait/?p=abc";
    private static final String DEV = "http://127.0.0.1:5173/";

    @Test
    void backoffIsOneTwoFourThenFiveSecondsForever()
    {
        final int[] expected = {1000, 2000, 4000, 5000, 5000, 5000};
        for (int n = 0; n < expected.length; n++) assertEquals(expected[n], DevServerWait.backoff(n), "retry " + n);
        assertEquals(5000, DevServerWait.backoff(10_000));
        assertEquals(5000, DevServerWait.CAP_MS);
    }

    /** The lock's exception adds exactly two moves, only while the runtime shows the waiting page. */
    @Test
    void lockExceptionIsExactlyWaitingPageToTheDevUrl()
    {
        // Not waiting: never applies, whatever the move.
        assertNull(DevServerWait.exception(NAVIGATE, WAIT, DEV, false, WAIT, DEV));
        assertNull(DevServerWait.exception(NAVIGATE, DEV, WAIT, false, WAIT, DEV));
        // The runtime's own load of the waiting page.
        assertEquals(Boolean.TRUE, DevServerWait.exception(NAVIGATE, WAIT, DEV, true, WAIT, DEV));
        assertEquals(Boolean.TRUE, DevServerWait.exception(NAVIGATE, WAIT, "about:blank", true, WAIT, DEV));
        // From the waiting page: exactly the dev URL (an empty path is the same as /).
        assertEquals(Boolean.TRUE, DevServerWait.exception(NAVIGATE, DEV, WAIT, true, WAIT, DEV));
        assertEquals(Boolean.TRUE, DevServerWait.exception(NAVIGATE, "http://127.0.0.1:5173", WAIT, true, WAIT, DEV));
        assertEquals(Boolean.TRUE, DevServerWait.exception(NAVIGATE, "http://127.0.0.1:5173/#x", WAIT, true, WAIT, DEV));
        // ... and nothing else: other paths and queries of the dev origin, other ports and hosts, other schemes.
        for (String other : new String[]{"http://127.0.0.1:5173/other", "http://127.0.0.1:5173/?q=1",
                "http://localhost:5173/", "http://127.0.0.1:5174/", "https://127.0.0.1:5173/", "http://evil.example/",
                "http://127.0.0.1:40001/tok/", "http://127.0.0.1:40001/tok/__takx-reactive/dev-wait/?p=other",
                "data:text/html,x", "file:///etc/passwd", "http://u@127.0.0.1:5173/", null})
        {
            assertEquals(Boolean.FALSE, DevServerWait.exception(NAVIGATE, other, WAIT, true, WAIT, DEV), other);
        }
        // From the waiting page: no submits or windows even to the dev URL; a redirect is the origin policy's.
        assertEquals(Boolean.FALSE, DevServerWait.exception(SUBMIT, DEV, WAIT, true, WAIT, DEV));
        assertEquals(Boolean.FALSE, DevServerWait.exception(NEW_WINDOW, DEV, WAIT, true, WAIT, DEV));
        assertNull(DevServerWait.exception(REDIRECT, DEV, WAIT, true, WAIT, DEV));
        // Not on the waiting page (the dev page while it loads): the origin policy decides.
        assertNull(DevServerWait.exception(NAVIGATE, "http://evil.example/", DEV, true, WAIT, DEV));
        // The waiting page is never a target of anything but a navigation.
        assertNull(DevServerWait.exception(SUBMIT, WAIT, DEV, true, WAIT, DEV));
    }

    @Test
    void sameUrl()
    {
        assertTrue(DevServerWait.sameUrl("http://127.0.0.1:5173", "http://127.0.0.1:5173/"));
        assertTrue(DevServerWait.sameUrl("HTTP://LocalHost:5173/a?b", "http://localhost:5173/a?b#c"));
        assertFalse(DevServerWait.sameUrl("http://127.0.0.1:5173/a", "http://127.0.0.1:5173/a/"));
        assertFalse(DevServerWait.sameUrl("http://127.0.0.1:5173/?a", "http://127.0.0.1:5173/"));
        assertFalse(DevServerWait.sameUrl("http://u@127.0.0.1:5173/", "http://u@127.0.0.1:5173/"));
        assertFalse(DevServerWait.sameUrl(null, DEV));
        assertFalse(DevServerWait.sameUrl("about:blank", "about:blank"));
    }

    /**
     * Dev build: the page, its script and the status route come from the plugin's asset server under its token and
     * with its CSP; the page has no inline script; status says down with the backoff, up once the server answers,
     * paused (without probing) while paused. Another server, a wrong id, or a closed wait: 404.
     */
    @Test
    void devBuildServesThePageScriptAndStatusUnderTheCsp() throws Exception
    {
        assumeFalse(RuntimeBuildInfo.RELEASE, "release build");
        final int port = freePort();
        final String dev = "http://127.0.0.1:" + port + "/app/?a=1&b='2'";
        try (AssetServer s = AssetServer.start("wait-route", AssetSource.classLoader(getClass().getClassLoader(), "testweb"), null);
             AssetServer other = AssetServer.start("wait-other", AssetSource.classLoader(getClass().getClassLoader(), "testweb"), null))
        {
            final DevServerWait w = DevServerWait.create("wait-route", dev, s);
            assertNotNull(w);
            try
            {
                assertTrue(w.waitUrl().startsWith(s.indexUrl() + "__takx-reactive/dev-wait/?p="), w.waitUrl());
                final HttpURLConnection page = get(w.waitUrl());
                assertEquals(200, page.getResponseCode());
                assertEquals(AssetServer.CONTENT_SECURITY_POLICY, page.getHeaderField("Content-Security-Policy"));
                final String html = read(page);
                assertTrue(html.contains("id=\"takx-reactive-dev-wait\""), html);
                assertTrue(html.contains("http://127.0.0.1:" + port + "/app/?a=1&amp;b=&#39;2&#39;"), "dev URL shown, escaped");
                assertTrue(html.contains("<script src=\"wait.js\" defer></script>"), html);
                assertEquals(1, html.split("<script").length - 1, "one script, and it is the served file");

                final HttpURLConnection js = get(s.indexUrl() + "__takx-reactive/dev-wait/wait.js");
                assertEquals(200, js.getResponseCode());
                assertEquals("text/javascript; charset=utf-8", js.getContentType());
                assertEquals(AssetServer.CONTENT_SECURITY_POLICY, js.getHeaderField("Content-Security-Policy"));
                assertTrue(read(js).contains("fetch('status?p='"));

                final String status = s.indexUrl() + "__takx-reactive/dev-wait/status?p=" + w.waitUrl().replaceAll(".*p=", "");
                assertEquals("{\"state\":\"down\",\"url\":" + Js.string(dev) + ",\"retryMs\":1000}", read(get(status)));
                assertEquals("{\"state\":\"down\",\"url\":" + Js.string(dev) + ",\"retryMs\":2000}", read(get(status)));
                assertEquals(2, w.probes());
                w.setPausedForTest(true);
                assertTrue(read(get(status)).startsWith("{\"state\":\"paused\""));
                assertEquals(2, w.probes(), "a paused panel doesn't probe");
                w.setPausedForTest(false);
                final HttpServer up = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
                up.createContext("/", ex -> {
                    ex.sendResponseHeaders(404, -1); // any answer below 500 counts as up
                    ex.close();
                });
                up.start();
                try
                {
                    assertTrue(read(get(status)).startsWith("{\"state\":\"up\""));
                } finally
                {
                    up.stop(0);
                }

                // Only on the server the wait belongs to, only with its id; nothing else under the route.
                assertEquals(404, get(other.indexUrl() + "__takx-reactive/dev-wait/?p=" + w.waitUrl().replaceAll(".*p=", "")).getResponseCode());
                assertEquals(404, get(s.indexUrl() + "__takx-reactive/dev-wait/").getResponseCode());
                assertEquals(404, get(s.indexUrl() + "__takx-reactive/dev-wait/status?p=nope").getResponseCode());
                assertEquals(404, get(s.indexUrl() + "__takx-reactive/dev-wait/other.js").getResponseCode());
                assertEquals(403, get(s.origin() + "/__takx-reactive/dev-wait/wait.js").getResponseCode(), "token first");
                final HttpURLConnection post = get(w.waitUrl());
                post.setRequestMethod("POST");
                assertEquals(405, post.getResponseCode());
            } finally
            {
                w.close();
            }
            assertEquals(404, get(w.waitUrl()).getResponseCode(), "closed: gone");
        }
    }

    /**
     * Release build: the waiting page isn't in the build, can't be created, and the asset server serves nothing under
     * its route (the bundle has no such files either).
     */
    @Test
    void releaseBuildNeitherContainsNorServesTheWaitingPage() throws Exception
    {
        assumeTrue(RuntimeBuildInfo.RELEASE, "dev build");
        assertFalse(DevServerWait.pageAvailable());
        assertNull(DevServerWait.class.getResource(DevServerWait.RESOURCES + "index.html"));
        assertNull(DevServerWait.class.getResource(DevServerWait.RESOURCES + "wait.js"));
        try (AssetServer s = AssetServer.start("wait-release", AssetSource.classLoader(getClass().getClassLoader(), "testweb"), null))
        {
            assertNull(DevServerWait.create("wait-release", "http://127.0.0.1:5173/", s));
            for (String path : new String[]{"", "index.html", "wait.js", "status", "status?p=x", "?p=x"})
            {
                assertEquals(404, get(s.indexUrl() + "__takx-reactive/dev-wait/" + path).getResponseCode(), path);
            }
            assertEquals(404, DevServerWait.route(s, "GET", DevServerWait.PATH + "wait.js", null).status());
        }
    }

    static int freePort() throws IOException
    {
        try (ServerSocket ss = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1")))
        {
            return ss.getLocalPort();
        }
    }

    private static HttpURLConnection get(String url) throws IOException
    {
        final HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setConnectTimeout(2000);
        c.setReadTimeout(5000);
        return c;
    }

    private static String read(HttpURLConnection c) throws IOException
    {
        return new String(c.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }
}
