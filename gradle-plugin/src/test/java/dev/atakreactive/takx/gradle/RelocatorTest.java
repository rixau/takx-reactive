package dev.atakreactive.takx.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link Relocator}'s rules on their own (#303): names, strings at a package boundary, paths, duplicates, leftovers. */
class RelocatorTest
{
    private final Relocator r = new Relocator("com.acme-app");

    @TempDir
    Path tmp;

    @Test
    void targetPackageIsOneSegmentPerPluginId()
    {
        assertEquals("takxr.com_acme_app", r.targetPackage);
        assertEquals("takxr.a_b_c_d", Relocator.targetPackage("a.b-c_d"));
    }

    @Test
    void classNames()
    {
        assertEquals("takxr/com_acme_app/runtime/ReactivePanel", r.mapInternal("dev/atakreactive/takx/runtime/ReactivePanel"));
        assertEquals("takxr/com_acme_app/bridge/x/Y$Z", r.mapInternal("dev/atakreactive/takx/bridge/x/Y$Z"));
        assertEquals("takxr/com_acme_app/runtime", r.mapInternal("dev/atakreactive/takx/runtime"));
        // Not the packages: the JavaFX host (never relocated), a longer name, the parent.
        for (String n : List.of("dev/atakreactive/takx/javafx/Host", "dev/atakreactive/takx/runtimes/X", "dev/atakreactive/takx/X")) {
            assertEquals(n, r.mapInternal(n));
        }
    }

    @Test
    void stringsAnywhereAtAPackageBoundary()
    {
        String p = "takxr.com_acme_app";
        Map<String, String> cases = Map.ofEntries(
            Map.entry("dev.atakreactive.takx.bridge.BridgeInfo", p + ".bridge.BridgeInfo"),
            Map.entry("dev.atakreactive.takx.runtime", p + ".runtime"),
            Map.entry("loaded dev.atakreactive.takx.runtime.PanelTestHook, ok", "loaded " + p + ".runtime.PanelTestHook, ok"),
            Map.entry("dev/atakreactive/takx/runtime/devwait/index.html", "takxr/com_acme_app/runtime/devwait/index.html"),
            Map.entry("/dev/atakreactive/takx/runtime/devwait/", "/takxr/com_acme_app/runtime/devwait/"),
            Map.entry("jar:file:/p.jar!/dev/atakreactive/takx/bridge/A.class", "jar:file:/p.jar!/takxr/com_acme_app/bridge/A.class"),
            Map.entry("(Ldev/atakreactive/takx/runtime/A;)V", "(Ltakxr/com_acme_app/runtime/A;)V"),
            Map.entry("Ldev/atakreactive/takx/bridge/B;", "Ltakxr/com_acme_app/bridge/B;"),
            Map.entry("a dev.atakreactive.takx.runtime.X and a dev/atakreactive/takx/bridge/Y",
                "a " + p + ".runtime.X and a takxr/com_acme_app/bridge/Y"));
        cases.forEach((in, out) -> assertEquals(out, r.mapString(in), in));
        // Left alone: other packages, longer names, a package inside another one, another path's tail.
        for (String s : List.of("dev.atakreactive.takx.javafx.Host", "dev.atakreactive.takx.runtimes", "dev.atakreactive.takx.runtime_x",
            "com.dev.atakreactive.takx.runtime.X", "xdev.atakreactive.takx.runtime", "a/dev/atakreactive/takx/runtime/X",
            "XLdev/atakreactive/takx/runtime/A;", "takx-reactive-runtime", "dev.atakreactive.takx.example")) {
            assertEquals(s, r.mapString(s), s);
        }
    }

    @Test
    void paths()
    {
        assertEquals("takxr/com_acme_app/runtime/devwait/wait.js", r.mapPath("dev/atakreactive/takx/runtime/devwait/wait.js"));
        assertEquals("META-INF/services/takxr.com_acme_app.runtime.spi.X", r.mapPath("META-INF/services/dev.atakreactive.takx.runtime.spi.X"));
        assertEquals("META-INF/versions/11/takxr/com_acme_app/bridge/A.class",
            r.mapPath("META-INF/versions/11/dev/atakreactive/takx/bridge/A.class"));
        // The web bundle never moves, whatever its paths say.
        assertEquals("web/dev/atakreactive/takx/runtime/a.js", r.mapPath("web/dev/atakreactive/takx/runtime/a.js"));
        assertEquals("com/example/App.class", r.mapPath("com/example/App.class"));
    }

    @Test
    void relocatesAJarAndRefusesDuplicates() throws Exception
    {
        Path classes = Stubs.compile(tmp.resolve("c"), Stubs.runtimeSources(true), List.of(Stubs.bridge("9.9.9")));
        File jar = Stubs.jar(tmp.resolve("p.jar"), classes, Map.of("web/x.js", "dev.atakreactive.takx.runtime.X"), null).toFile();
        Relocator.Result result = r.relocate(jar);
        assertTrue(result.classesRewritten >= 3, () -> "classes rewritten: " + result.classesRewritten);
        List<String> entries = Fixture.entries(jar);
        assertTrue(entries.contains("takxr/com_acme_app/runtime/ReactiveRuntime.class"), entries::toString);
        assertTrue(entries.contains("takxr/"), "parent directories are written: " + entries);
        assertTrue(entries.contains("web/x.js"));
        assertEquals(List.of(), Relocator.leftovers(jar), "web/ is allowlisted");

        // An entry already at a relocated name: two entries with one name.
        Stubs.jar(tmp.resolve("d.jar"), classes, Map.of("takxr/com_acme_app/runtime/ReactiveRuntime.class", "x"), null);
        byte[] before = Files.readAllBytes(tmp.resolve("d.jar"));
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> r.relocate(tmp.resolve("d.jar").toFile()));
        assertTrue(e.getMessage().contains("gives 1 entries twice, e.g. [takxr/com_acme_app/runtime/ReactiveRuntime.class"),
            e.getMessage());
        assertTrue(java.util.Arrays.equals(before, Files.readAllBytes(tmp.resolve("d.jar"))), "a failed relocation leaves the jar");
        assertTrue(Files.notExists(tmp.resolve("d.jar.relocating")));
    }

    @Test
    void unreadableClassIsAnError() throws Exception
    {
        Path jar = Fixture.jar(tmp.resolve("bad.jar"), "dev/atakreactive/takx/runtime/Bad.class");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> r.relocate(jar.toFile()));
        assertTrue(e.getMessage().startsWith("dev/atakreactive/takx/runtime/Bad.class is not a class file ASM can read"), e.getMessage());
    }

    @Test
    void leftoversNameTheEntryAndWhatItSays() throws Exception
    {
        Path jar = Fixture.jar(tmp.resolve("l.jar"), "a.txt", "dev/atakreactive/takx/bridge/Stale.class", "web/ok.js",
            "META-INF/maven/dev.atakreactive/takx-bridge/pom.properties");
        // Fixture.jar writes "made up: <entry>" into each entry: a.txt names nothing.
        assertEquals(List.of("dev/atakreactive/takx/bridge/Stale.class (its path)"), Relocator.leftovers(jar.toFile()));
    }

    /** A jar holding {@code entries} (name to bytes), compressed. */
    private static byte[] zip(Map<String, byte[]> entries) throws Exception
    {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(buf)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                z.putNextEntry(new java.util.zip.ZipEntry(e.getKey()));
                z.write(e.getValue());
                z.closeEntry();
            }
        }
        return buf.toByteArray();
    }

    private static byte[] utf8(String s)
    {
        return s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    void leftoversInsideNestedJarsNameTheJarAndTheEntry() throws Exception
    {
        // The text repeated so it compresses: its raw bytes no longer say it.
        String names = "impl=dev.atakreactive.takx.runtime.ReactiveRuntime\n".repeat(20);
        byte[] inner = zip(new java.util.LinkedHashMap<>(Map.of("conf.properties", utf8(names))));
        java.util.Map<String, byte[]> helper = new java.util.LinkedHashMap<>();
        helper.put("com/acme/A.txt", utf8(names));
        helper.put("dev/atakreactive/takx/bridge/Copy.class", utf8("x"));
        helper.put("META-INF/maven/dev.atakreactive/takx-bridge/pom.properties", utf8(names));
        helper.put("lib/inner.jar", inner);
        helper.put("ok.txt", utf8("nothing"));
        java.util.Map<String, byte[]> outer = new java.util.LinkedHashMap<>();
        outer.put("lib/helper.jar", zip(helper));
        outer.put("lib/clean.jar", zip(Map.of("a.txt", utf8("nothing"))));
        // Not a zip: read as bytes, as before.
        outer.put("lib/notazip.jar", utf8("dev/atakreactive/takx/bridge/X"));
        outer.put("web/lib/w.jar", zip(Map.of("a.txt", utf8(names))));
        Path jar = tmp.resolve("n.jar");
        Files.write(jar, zip(outer));
        assertTrue(!new String(Files.readAllBytes(jar), java.nio.charset.StandardCharsets.ISO_8859_1)
            .contains("dev.atakreactive.takx.runtime"), "the fixture hides the text from a raw scan");

        assertEquals(List.of(
            "lib/helper.jar!/com/acme/A.txt (names dev.atakreactive.takx.runtime; nested jars are not relocated)",
            "lib/helper.jar!/dev/atakreactive/takx/bridge/Copy.class (its path; nested jars are not relocated)",
            "lib/helper.jar!/lib/inner.jar!/conf.properties (names dev.atakreactive.takx.runtime; nested jars are not relocated)",
            "lib/notazip.jar (names dev.atakreactive.takx.bridge)"), Relocator.leftovers(jar.toFile()));

        // The relocator copies a nested jar as it is.
        r.relocate(jar.toFile());
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(jar.toFile())) {
            assertTrue(java.util.Arrays.equals(outer.get("lib/helper.jar"), z.getInputStream(z.getEntry("lib/helper.jar")).readAllBytes()));
        }
    }

    @Test
    void jarsNestedDeeperThanTheScanOpensAreRefused() throws Exception
    {
        byte[] b = zip(Map.of("x.txt", utf8("dev.atakreactive.takx.bridge.X\n".repeat(20))));
        String path = "";
        for (int i = 0; i < Relocator.MAX_NESTING; i++) {
            b = zip(Map.of("j.jar", b));
            path += "j.jar!/";
        }
        Path jar = tmp.resolve("deep.jar");
        Files.write(jar, b);
        // MAX_NESTING jars deep: opened, and the reference found.
        assertEquals(List.of(path + "x.txt (names dev.atakreactive.takx.bridge; nested jars are not relocated)"),
            Relocator.leftovers(jar.toFile()));
        // One more: not opened, so refused as it is.
        Files.write(jar, zip(Map.of("j.jar", b)));
        assertEquals(List.of(path + "j.jar (a jar nested more than " + Relocator.MAX_NESTING + " deep, which the scan does "
            + "not open)"), Relocator.leftovers(jar.toFile()));
    }
}
