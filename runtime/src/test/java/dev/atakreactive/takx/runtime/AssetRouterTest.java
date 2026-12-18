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

    /**
     * {@link AssetRouter#isBundleFile} over the production source, {@link AssetSource#classLoader}, on a directory
     * and on a jar (#264): a file is found, while a directory, a missing file, an index, a path outside the root and
     * an unsafe path are not.
     */
    @Test
    void isBundleFileThroughTheClassLoaderSource(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception
    {
        final java.nio.file.Path dir = tmp.resolve("classes");
        final java.nio.file.Path web = dir.resolve("web");
        java.nio.file.Files.createDirectories(web.resolve("assets").resolve("nested"));
        java.nio.file.Files.writeString(web.resolve("index.html"), "<p>i</p>");
        java.nio.file.Files.writeString(web.resolve("assets/app.js"), "export {}");
        java.nio.file.Files.writeString(web.resolve("vite.svg"), "<svg/>");
        java.nio.file.Files.writeString(dir.resolve("secret.txt"), "outside the web root");

        final java.nio.file.Path jar = tmp.resolve("plugin.jar");
        try (var out = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(jar)))
        {
            for (String e : new String[]{"web/", "web/assets/", "web/assets/nested/", "web/index.html",
                    "web/assets/app.js", "web/vite.svg", "secret.txt"})
            {
                out.putNextEntry(new java.util.jar.JarEntry(e));
                if (!e.endsWith("/")) out.write(e.getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }

        for (java.nio.file.Path root : new java.nio.file.Path[]{dir, jar})
        {
            try (var loader = new java.net.URLClassLoader(new java.net.URL[]{root.toUri().toURL()}, null))
            {
                final AssetSource source = AssetSource.classLoader(loader, "web");
                final AssetRouter r = new AssetRouter(source);
                final String where = root.getFileName().toString();
                assertTrue(source.exists("assets/app.js"), where);
                assertTrue(r.isBundleFile("/assets/app.js"), where);
                assertTrue(r.isBundleFile("/vite.svg"), where);
                for (String path : new String[]{"/assets", "/assets/nested", "/assets/nested/", "/assets/missing.js",
                        "/missing", "/index.html", "/", "/assets/", "/../secret.txt", "/assets/../vite.svg",
                        "/%2e%2e/secret.txt", "/assets/%2Fapp.js", "/assets//app.js", "/assets\\app.js",
                        "/secret.txt", "", null})
                {
                    org.junit.jupiter.api.Assertions.assertFalse(r.isBundleFile(path), where + " " + path);
                }
                org.junit.jupiter.api.Assertions.assertFalse(source.exists("assets"), where);
                org.junit.jupiter.api.Assertions.assertFalse(source.exists("assets/nested"), where);
                org.junit.jupiter.api.Assertions.assertFalse(source.exists("missing.js"), where);
            }
        }
        // Lookups keep no handle on the jar once its class loader is closed (Windows would keep it locked).
        assertEquals(0, openHandlesTo(jar), "open handles on the jar");
    }

    /** Linux: how many of this process's file descriptors point at {@code file}; elsewhere 0 (not checked here). */
    private static long openHandlesTo(java.nio.file.Path file) throws IOException
    {
        final java.nio.file.Path fds = java.nio.file.Path.of("/proc/self/fd");
        if (!java.nio.file.Files.isDirectory(fds)) return 0;
        final java.nio.file.Path real = file.toRealPath();
        try (var list = java.nio.file.Files.list(fds))
        {
            return list.filter(fd -> {
                try
                {
                    return java.nio.file.Files.readSymbolicLink(fd).equals(real);
                } catch (IOException | UnsupportedOperationException e)
                {
                    return false;
                }
            }).count();
        }
    }
}
