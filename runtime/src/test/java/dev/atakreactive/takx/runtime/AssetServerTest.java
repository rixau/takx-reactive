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
            assertTrue(s.indexUrl().matches("http://127\\.0\\.0\\.1:\\d+/"), s.indexUrl());

            final HttpURLConnection index = get(s.indexUrl());
            assertEquals(200, index.getResponseCode());
            assertEquals("text/html; charset=utf-8", index.getContentType());
            assertEquals("nosniff", index.getHeaderField("X-Content-Type-Options"));
            assertTrue(read(index).contains("runtime test page"));

            final HttpURLConnection js = get(s.origin() + "/assets/app.js");
            assertEquals(200, js.getResponseCode());
            assertEquals("text/javascript; charset=utf-8", js.getContentType());

            assertEquals("text/css; charset=utf-8", get(s.origin() + "/assets/style.css").getContentType());
            assertEquals(200, get(s.origin() + "/sub/").getResponseCode());
            assertEquals(404, get(s.origin() + "/missing.js").getResponseCode());
            // A directory in the bundle is not a file.
            assertEquals(404, get(s.origin() + "/assets").getResponseCode());
            // Only files under the web root: this class is on the same class loader, outside testweb/.
            assertEquals(404, get(s.origin() + "/dev/atakreactive/takx/runtime/AssetServerTest.class")
                    .getResponseCode());

            final HttpURLConnection post = get(s.indexUrl());
            post.setRequestMethod("POST");
            assertEquals(405, post.getResponseCode());
            assertEquals("GET, HEAD", post.getHeaderField("Allow"));
        }
    }

    @Test
    void bindsLoopbackOnly() throws IOException
    {
        try (AssetServer s = AssetServer.start("test", AssetSource.classLoader(getClass().getClassLoader(), "testweb"), null))
        {
            // Find a non-loopback address of this host, if any, and check the port isn't open there.
            final InetAddress other = nonLoopbackAddress();
            if (other == null) return; // no other interface (some CI sandboxes)
            try (Socket socket = new Socket())
            {
                socket.connect(new InetSocketAddress(other, s.port()), 1000);
                throw new AssertionError("asset server reachable on " + other);
            } catch (IOException expected)
            {
                // refused: bound to 127.0.0.1 only
            }
        }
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
}
