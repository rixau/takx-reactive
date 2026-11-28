package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AssetRouterTest
{
    private final List<String> reads = new ArrayList<>();
    private final Map<String, String> files = Map.of(
            "index.html", "<html>root</html>",
            "assets/app.js", "console.log(1)",
            "assets/app.css", "body{}",
            "sub/index.html", "<html>sub</html>");

    private final AssetRouter router = new AssetRouter(new AssetSource()
    {
        @Override
        public byte[] read(String path)
        {
            reads.add(path);
            final String s = files.get(path);
            return s == null ? null : s.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public String describe()
        {
            return "map";
        }
    });

    private static String body(AssetRouter.Response r)
    {
        return new String(r.body(), StandardCharsets.UTF_8);
    }

    @Test
    void rootServesIndex()
    {
        final AssetRouter.Response r = router.route("GET", "/");
        assertEquals(200, r.status());
        assertEquals("text/html; charset=utf-8", r.contentType());
        assertEquals("<html>root</html>", body(r));
    }

    @Test
    void folderPathServesItsIndex()
    {
        assertEquals("<html>sub</html>", body(router.route("GET", "/sub/")));
    }

    @Test
    void filesGetTheirContentType()
    {
        final AssetRouter.Response js = router.route("GET", "/assets/app.js");
        assertEquals(200, js.status());
        assertEquals("text/javascript; charset=utf-8", js.contentType());
        assertEquals("text/css; charset=utf-8", router.route("GET", "/assets/app.css").contentType());
    }

    @Test
    void headIsServed()
    {
        assertEquals(200, router.route("HEAD", "/assets/app.js").status());
    }

    @Test
    void missingIs404()
    {
        assertEquals(404, router.route("GET", "/nope.js").status());
        assertEquals(404, router.route("GET", "/assets").status());
    }

    @Test
    void otherMethodsAre405()
    {
        for (String m : List.of("POST", "PUT", "DELETE", "OPTIONS", "PATCH"))
        {
            assertEquals(405, router.route(m, "/").status(), m);
        }
        assertTrue(reads.isEmpty(), "a refused method must not read anything");
    }

    @Test
    void traversalNeverReachesTheSource()
    {
        for (String p : List.of("/../secret", "/assets/../../secret", "/./index.html", "/assets//app.js",
                "/a\\b", "/x\u0000y", "relative", ""))
        {
            assertEquals(400, router.route("GET", p).status(), p);
        }
        assertTrue(reads.isEmpty(), "rejected paths must not be read: " + reads);
    }

    @Test
    void normalise()
    {
        assertEquals("index.html", AssetRouter.normalise("/"));
        assertEquals("a/index.html", AssetRouter.normalise("/a/"));
        assertEquals("a/b.js", AssetRouter.normalise("/a/b.js"));
        assertNull(AssetRouter.normalise("/a/../b"));
        assertNull(AssetRouter.normalise(null));
    }

    @Test
    void readErrorIs500()
    {
        final AssetRouter failing = new AssetRouter(new AssetSource()
        {
            @Override
            public byte[] read(String path) throws IOException
            {
                throw new IOException("boom");
            }

            @Override
            public String describe()
            {
                return "failing";
            }
        });
        assertEquals(500, failing.route("GET", "/").status());
    }
}
