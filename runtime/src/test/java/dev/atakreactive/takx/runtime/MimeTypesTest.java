package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MimeTypesTest
{
    @Test
    void viteOutputTypes()
    {
        assertEquals("text/html; charset=utf-8", MimeTypes.forPath("index.html"));
        assertEquals("text/javascript; charset=utf-8", MimeTypes.forPath("assets/index-zdJx_ZZ9.js"));
        assertEquals("text/javascript; charset=utf-8", MimeTypes.forPath("assets/chunk.mjs"));
        assertEquals("text/css; charset=utf-8", MimeTypes.forPath("assets/index-abc.css"));
        assertEquals("application/json; charset=utf-8", MimeTypes.forPath("assets/index.js.map"));
        assertEquals("image/svg+xml", MimeTypes.forPath("vite.svg"));
        assertEquals("image/png", MimeTypes.forPath("icons/a.png"));
        assertEquals("font/woff2", MimeTypes.forPath("assets/font.woff2"));
        assertEquals("application/wasm", MimeTypes.forPath("assets/x.wasm"));
    }

    @Test
    void caseInsensitive()
    {
        assertEquals("image/png", MimeTypes.forPath("A.PNG"));
        assertEquals("text/html; charset=utf-8", MimeTypes.forPath("INDEX.Html"));
    }

    @Test
    void unknownOrMissingExtension()
    {
        assertEquals(MimeTypes.DEFAULT, MimeTypes.forPath("LICENSE"));
        assertEquals(MimeTypes.DEFAULT, MimeTypes.forPath("file.unknownext"));
        assertEquals(MimeTypes.DEFAULT, MimeTypes.forPath("dir.js/file"));
        assertEquals(MimeTypes.DEFAULT, MimeTypes.forPath("trailingdot."));
    }
}
