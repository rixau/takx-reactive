package dev.atakreactive.takx.runtime;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Routes for a page on a dev server (#230): the runtime tells the dev proxy where the asset server is. */
class DevRoutesTest
{
    private static final ClassLoader LOADER = DevRoutesTest.class.getClassLoader();

    @AfterEach
    void stopServers()
    {
        AssetServers.stopAll();
    }

    private static Routes.Route route(String prefix)
    {
        return new Routes.Route(prefix, req -> RouteResponse.ok("image/png", new byte[]{1}),
                ReactivePanel.DEFAULT_ROUTE_TIMEOUT_MILLIS);
    }

    @Test
    void releaseBuildNeverAnnounces() throws Exception
    {
        assumeTrue(RuntimeBuildInfo.RELEASE, "dev build");
        try (AssetServer s = AssetServer.start("dev-routes-rel", AssetSource.classLoader(LOADER, "testweb"), null))
        {
            assertNull(DevRoutes.create("dev-routes-rel", "http://127.0.0.1:5173/", s));
        }
    }

    @Test
    void devBuildAnnouncesTheBaseAndPrefixesToTheDevServer() throws Exception
    {
        assumeFalse(RuntimeBuildInfo.RELEASE, "release build");
        final List<String> got = new CopyOnWriteArrayList<>();
        final HttpServer dev = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        dev.createContext("/", ex -> {
            final String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            got.add(ex.getRequestMethod() + " " + ex.getRequestURI() + " " + ex.getRequestHeaders().getFirst("Content-Type")
                    + " " + body);
            ex.sendResponseHeaders(ex.getRequestURI().getPath().equals(DevRoutes.ANNOUNCE_PATH) ? 204 : 404, -1);
            ex.close();
        });
        dev.start();
        final int port = dev.getAddress().getPort();
        try (AssetServer s = AssetServer.start("dev-routes", AssetSource.classLoader(LOADER, "testweb"), null))
        {
            assertNull(DevRoutes.create("dev-routes", null, s), "no dev URL, nothing to announce");
            final DevRoutes r = DevRoutes.create("dev-routes", "http://127.0.0.1:" + port + "/app/?q=1", s);
            assertNotNull(r);
            assertEquals("http://127.0.0.1:" + port + "/__takx-reactive/routes", r.announceUrl());

            // No routes yet: announce() sends nothing.
            r.announce();
            Thread.sleep(300);
            assertTrue(got.isEmpty(), got.toString());

            s.routes().add("panel", List.of(route("/x/icon/"), route("/x/")));
            assertEquals(204, r.announceNow());
            assertEquals(1, got.size());
            assertEquals("POST /__takx-reactive/routes application/json {\"plugin\":\"dev-routes\",\"base\":\""
                    + s.indexUrl() + "\",\"prefixes\":[\"/x/icon/\",\"/x/\"]}", got.get(0));

            // Route URLs on the dev origin are route pages; others aren't.
            final String o = "http://127.0.0.1:" + port;
            assertTrue(r.isDevRouteUrl(o + "/x/icon/42"));
            assertTrue(r.isDevRouteUrl(o + "/x/doc.html?q=1#f"));
            assertTrue(r.isDevRouteUrl(o + "/%78/doc.html"), "decoded as the asset server decodes");
            assertFalse(r.isDevRouteUrl(o + "/"));
            assertFalse(r.isDevRouteUrl(o + "/src/main.tsx"));
            assertFalse(r.isDevRouteUrl("http://127.0.0.1:" + (port + 1) + "/x/icon/42"), "another origin");
            assertFalse(r.isDevRouteUrl(null));
            assertFalse(r.isDevRouteUrl("not a url"));
            assertTrue(r.onDevOrigin(o + "/anything"));

            // A dev server that isn't takx-reactive dev answers 404: no harm, no retry.
            final DevRoutes plain = DevRoutes.create("dev-routes", "http://127.0.0.1:" + port + "/", s);
            dev.removeContext("/");
            dev.createContext("/", ex -> {
                ex.sendResponseHeaders(404, -1);
                ex.close();
            });
            assertEquals(404, plain.announceNow());
        } finally
        {
            dev.stop(0);
        }
        // A dev server that is down: -1, never an exception.
        try (AssetServer s = AssetServer.start("dev-routes-down", AssetSource.classLoader(LOADER, "testweb"), null))
        {
            s.routes().add("panel", List.of(route("/x/")));
            assertEquals(-1, DevRoutes.create("dev-routes-down", "http://127.0.0.1:" + port + "/", s).announceNow());
        }
    }
}
