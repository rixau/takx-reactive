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
    static byte[] zip(Map<String, byte[]> entries) throws Exception
    {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(buf)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                java.util.zip.ZipEntry ze = new java.util.zip.ZipEntry(e.getKey());
                if (e.getKey().endsWith("/") && e.getValue().length == 0) {
                    // An empty directory, stored, as archivers write it.
                    ze.setMethod(java.util.zip.ZipEntry.STORED);
                    ze.setSize(0);
                    ze.setCompressedSize(0);
                    ze.setCrc(0);
                }
                z.putNextEntry(ze);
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

    private static final String REF = "impl=dev.atakreactive.takx.runtime.ReactiveRuntime\n".repeat(20);
    private static final String FOUND = " (names dev.atakreactive.takx.runtime; nested jars are not relocated)";

    /** {@code outer} as a jar in tmp, scanned; also checks the scan's temp files are gone. */
    private List<String> scan(Map<String, byte[]> outer) throws Exception
    {
        Path jar = Files.createTempFile(tmp, "s", ".jar");
        Files.write(jar, zip(outer));
        assertTrue(!new String(Files.readAllBytes(jar), java.nio.charset.StandardCharsets.ISO_8859_1)
            .contains("dev.atakreactive.takx.runtime"), "the fixture hides the text from a raw scan");
        List<String> found = Relocator.leftovers(jar.toFile());
        try (java.util.stream.Stream<Path> left = Files.list(tmp)) {
            assertEquals(List.of(), left.filter(f -> f.getFileName().toString().startsWith("leftover-scan-")).collect(java.util.stream.Collectors.toList()),
                "the scan's temp files are removed");
        }
        return found;
    }

    @Test
    void aZipIsOpenedWhateverItsName() throws Exception
    {
        byte[] helper = zip(Map.of("conf.properties", utf8(REF)));
        java.util.Map<String, byte[]> outer = new java.util.LinkedHashMap<>();
        outer.put("lib/helper.zip", helper);
        outer.put("lib/helper.war", helper);
        outer.put("lib/helper", helper);
        // The end-of-central-directory signature inside other bytes, not at a zip's end: not a zip.
        outer.put("assets/blob.bin", utf8("x PK\u0005\u0006 y" + "z".repeat(40)));
        assertEquals(List.of("lib/helper.zip!/conf.properties" + FOUND, "lib/helper.war!/conf.properties" + FOUND,
            "lib/helper!/conf.properties" + FOUND), scan(outer));
    }

    @Test
    void aJarWithALauncherPrependedIsReadThroughItsCentralDirectory() throws Exception
    {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        b.write(utf8("#!/bin/sh\nexec java -jar \"$0\" \"$@\"\n"));
        b.write(zip(Map.of("conf.properties", utf8(REF))));
        assertEquals(List.of("bin/tool.run!/conf.properties" + FOUND), scan(Map.of("bin/tool.run", b.toByteArray())));
    }

    /** {@code parts} one after the other. */
    private static byte[] cat(byte[]... parts)
    {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        for (byte[] p : parts) o.writeBytes(p);
        return o.toByteArray();
    }

    @Test
    void aJarWithBytesBeforeAndAfterItIsReadAsZipFileReadsIt() throws Exception
    {
        // #342 (#339's review, case N4): ZipFile, and so a class loader, opens a jar with a launcher in front and junk
        // behind, when the end record's central directory and first local header are where it says.
        byte[] jar = zip(Map.of("p/Evil.class", utf8(REF)));
        byte[] stub = utf8("#!/bin/sh\nexit 0\n");
        java.util.Map<String, byte[]> cases = new java.util.LinkedHashMap<>();
        cases.put("N4 launcher + jar + junk", cat(stub, jar, utf8("GARBAGE")));
        cases.put("jar + junk", cat(jar, utf8("GARBAGE")));
        // As much junk as ZipFile looks past: its end record starts 64 KiB + 22 bytes from the end.
        cases.put("launcher + jar + 64 KiB of junk", cat(stub, jar, new byte[0xFFFF]));
        for (Map.Entry<String, byte[]> c : cases.entrySet()) {
            assertTrue(javaReads(c.getValue()).containsAll(List.of("ZipFile p/Evil.class", "class loader p/Evil.class")),
                c.getKey() + ": Java opens it: " + javaReads(c.getValue()));
            assertTrue(Relocator.looksLikeZip(c.getValue()), c.getKey());
            assertEquals(List.of("assets/data.zip!/p/Evil.class" + FOUND), scan(Map.of("assets/data.zip", c.getValue())), c.getKey());
        }

        // Not a zip: an end record with junk behind it whose central directory or first local header isn't where it
        // says. ZipFile can't open them either, so they are data, scanned as bytes and not refused.
        byte[] cenAt0 = new byte[22];
        cenAt0[0] = 'P'; cenAt0[1] = 'K'; cenAt0[2] = 5; cenAt0[3] = 6;
        java.util.Map<String, byte[]> data = new java.util.LinkedHashMap<>();
        data.put("assets/sig.png", cat(utf8("\u0089PNG\r\n"), cenAt0, utf8("IEND" + "z".repeat(40))));
        // A real zip with junk behind it, its central directory header's signature broken: ZipFile looks for it there.
        byte[] noCentral = cat(utf8("xxxx"), jar, utf8("tail"));
        noCentral[new String(noCentral, java.nio.charset.StandardCharsets.ISO_8859_1).lastIndexOf("PK\u0001\u0002")] = 'X';
        data.put("assets/no-central.bin", noCentral);
        // The same with its first local header's signature broken instead.
        byte[] noLocal = cat(utf8("xxxx"), jar, utf8("tail"));
        noLocal[4] = 'X';
        data.put("assets/no-local.bin", noLocal);
        data.forEach((k, v) -> {
            try {
                assertEquals(List.of(), javaReads(v), k + ": Java can't open it");
            } catch (Exception x) {
                throw new AssertionError(x);
            }
        });
        assertEquals(List.of(), Relocator.leftovers(writeJar(data).toFile()));
    }

    private Path writeJar(Map<String, byte[]> outer) throws Exception
    {
        Path jar = Files.createTempFile(tmp, "w", ".jar");
        Files.write(jar, zip(outer));
        return jar;
    }

    @Test
    void anUnreadableNestedEntryIsRefusedAndTheOthersAreStillScanned() throws Exception
    {
        java.util.Map<String, byte[]> entries = new java.util.LinkedHashMap<>();
        entries.put("a.properties", utf8(REF));
        entries.put("broken.properties", utf8(REF));
        entries.put("c.properties", utf8(REF));
        byte[] helper = zip(entries);
        // Break broken.properties' compressed data: its first deflate block gets a reserved block type.
        int name = new String(helper, java.nio.charset.StandardCharsets.ISO_8859_1).indexOf("broken.properties");
        int header = name - 30;
        assertEquals(0, (helper[header + 28] & 0xFF) | (helper[header + 29] & 0xFF) << 8, "no extra field");
        java.util.Arrays.fill(helper, name + "broken.properties".length(), name + "broken.properties".length() + 4, (byte) 0xFF);

        List<String> found = scan(Map.of("lib/helper.jar", helper));
        assertEquals(3, found.size(), found::toString);
        assertEquals("lib/helper.jar!/a.properties" + FOUND, found.get(0));
        assertTrue(found.get(1).startsWith("lib/helper.jar!/broken.properties (cannot be read, so it was not checked: "), found.get(1));
        assertEquals("lib/helper.jar!/c.properties" + FOUND, found.get(2));
    }

    @Test
    void aZipThatCannotBeOpenedIsRefused() throws Exception
    {
        // A local file header, then nothing a zip reader can use: no fallback to the raw bytes.
        List<String> found = scan(Map.of("lib/helper.jar", utf8("PK\u0003\u0004 garbage, no central directory")));
        assertEquals(1, found.size(), found::toString);
        assertTrue(found.get(0).startsWith("lib/helper.jar (looks like a zip but cannot be read, so it was not checked: "), found.get(0));
    }

    // #336: a nested zip no Java reader can load from (every entry encrypted, or Deflate64 and the like) is a data
    // asset, let through unchecked; one with any entry Java can read is refused as before.

    /**
     * A real password-protected zip ({@code zip -X -P secret}, Info-ZIP's ZipCrypto): {@code data/} (stored, not
     * encrypted, empty), {@code data/conf.properties} ({@link #REF}, deflated and encrypted, with a data descriptor),
     * {@code data/empty.txt} (stored and encrypted).
     */
    static final byte[] ZIPCRYPTO = java.util.Base64.getDecoder().decode(
        "UEsDBAoAAAAAAACYn1sAAAAAAAAAAAAAAAAFAAAAZGF0YS9QSwMEFAAJAAgAAJifWySiKQRAAAAA/AMAABQAAABkYXRhL2NvbmYu"
        + "cHJvcGVydGllcwvAC+ZRD8CgAtDX/+b4vypzR4v51hfnTrp/UZpAN30091N/CKffjJIbYja8SmeXpwub1Kw0OayxLjTwwYw0eB9Q"
        + "SwcIJKIpBEAAAAD8AwAAUEsDBAoACQAAAACYn1sAAAAADAAAAAAAAAAOAAAAZGF0YS9lbXB0eS50eHTWPSXSzkbs2cQ0wyZQSwcI"
        + "AAAAAAwAAAAAAAAAUEsBAh4DCgAAAAAAAJifWwAAAAAAAAAAAAAAAAUAAAAAAAAAAAAQAP1BAAAAAGRhdGEvUEsBAh4DFAAJAAgA"
        + "AJifWySiKQRAAAAA/AMAABQAAAAAAAAAAQAAALSBIwAAAGRhdGEvY29uZi5wcm9wZXJ0aWVzUEsBAh4DCgAJAAAAAJifWwAAAAAM"
        + "AAAAAAAAAA4AAAAAAAAAAAAAALSBpQAAAGRhdGEvZW1wdHkudHh0UEsFBgAAAAADAAMAsQAAAO0AAAAAAA==");

    /**
     * {@code zip} with the general purpose flags of {@code entry} ORed with {@code flags}, and its method set to
     * {@code method} (-1: kept), in its local header ({@code local}) and its central directory header ({@code central}).
     */
    static byte[] patch(byte[] zip, String entry, boolean local, boolean central, int flags, int method)
    {
        byte[] a = zip.clone();
        for (int p = 0; p + 46 < a.length; p++) {
            if (a[p] != 'P' || a[p + 1] != 'K') continue;
            boolean loc = a[p + 2] == 3 && a[p + 3] == 4, cen = a[p + 2] == 1 && a[p + 3] == 2;
            if (!(loc && local) && !(cen && central)) continue;
            int o = loc ? 0 : 2, fixed = loc ? 30 : 46;
            int n = (a[p + 26 + o] & 0xFF) | (a[p + 27 + o] & 0xFF) << 8;
            if (!new String(a, p + fixed, n, java.nio.charset.StandardCharsets.UTF_8).equals(entry)) continue;
            a[p + 6 + o] |= (byte) flags;
            if (method >= 0) {
                a[p + 8 + o] = (byte) method;
                a[p + 9 + o] = (byte) (method >> 8);
            }
        }
        return a;
    }

    /** Every entry of {@code zip}, in both its headers, patched as {@link #patch} does. */
    private static byte[] patchAll(byte[] zip, java.util.Collection<String> entries, int flags, int method)
    {
        for (String e : entries) zip = patch(zip, e, true, true, flags, method);
        return zip;
    }

    /** What each Java reader gets out of {@code zip}: what {@code ZipFile}, a class loader and {@code ZipInputStream} read. */
    private List<String> javaReads(byte[] zip) throws Exception
    {
        Path f = Files.createTempFile(tmp, "reads", ".zip");
        Files.write(f, zip);
        List<String> read = new java.util.ArrayList<>();
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(f.toFile())) {
            for (java.util.Enumeration<? extends java.util.zip.ZipEntry> en = z.entries(); en.hasMoreElements(); ) {
                java.util.zip.ZipEntry e = en.nextElement();
                try {
                    if (z.getInputStream(e).readAllBytes().length > 0) read.add("ZipFile " + e.getName());
                } catch (java.io.IOException ignored) {
                    // unreadable: not read
                }
            }
        } catch (java.io.IOException ignored) {
            // can't be opened: nothing read
        }
        try (java.net.URLClassLoader l = new java.net.URLClassLoader(new java.net.URL[] { f.toUri().toURL() }, null)) {
            for (String n : List.of("a.properties", "b.properties", "data/conf.properties", "x/", "p/Evil.class")) {
                if (l.getResource(n) != null) read.add("class loader " + n);
            }
        }
        // Bytes handed over count, even when the stream throws later (its size and CRC checks come after the data).
        try (java.util.zip.ZipInputStream z = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(zip))) {
            for (java.util.zip.ZipEntry e; (e = z.getNextEntry()) != null; ) {
                try {
                    if (z.read() >= 0) read.add("ZipInputStream " + e.getName());
                    z.readAllBytes();
                } catch (java.io.IOException x) {
                    break;
                }
            }
        } catch (java.io.IOException ignored) {
            // stops at the first entry it can't read
        }
        Files.delete(f);
        return read;
    }

    private static java.util.LinkedHashMap<String, byte[]> twoReferences()
    {
        java.util.LinkedHashMap<String, byte[]> m = new java.util.LinkedHashMap<>();
        m.put("data/", new byte[0]);
        m.put("a.properties", utf8(REF));
        m.put("b.properties", utf8(REF));
        return m;
    }

    @Test
    void aZipNoJavaReaderCanLoadFromIsLetThroughUnchecked() throws Exception
    {
        java.util.LinkedHashMap<String, byte[]> refs = twoReferences();
        List<String> files = List.of("a.properties", "b.properties");
        java.util.Map<String, byte[]> outer = new java.util.LinkedHashMap<>();
        outer.put("assets/real.zip", ZIPCRYPTO);
        // Encrypted (flag bit 0), Deflate64 (method 9), WinZip AES (method 99, encrypted); the directory entry, as Java
        // writes it (deflated, a data descriptor), is left alone.
        outer.put("assets/encrypted.zip", patchAll(zip(refs), files, 1, -1));
        outer.put("assets/deflate64.zip", patchAll(zip(refs), files, 0, 9));
        outer.put("assets/aes.zip", patchAll(zip(refs), files, 1, 99));
        for (Map.Entry<String, byte[]> e : outer.entrySet()) {
            assertEquals(List.of(), javaReads(e.getValue()), e.getKey() + ": no Java reader can load from it");
        }
        // Next to one that is checked, so the scan still runs.
        outer.put("lib/helper.jar", zip(Map.of("conf.properties", utf8(REF))));

        Path jar = Files.createTempFile(tmp, "u", ".jar");
        Files.write(jar, zip(outer));
        Relocator.Scanned s = Relocator.scan(jar.toFile(), tmp.resolve("scan-tmp"));
        assertEquals(List.of("lib/helper.jar!/conf.properties" + FOUND), s.found);
        assertEquals(List.of("assets/real.zip", "assets/encrypted.zip", "assets/deflate64.zip", "assets/aes.zip"), s.unloadable);

        // What it says in the clear still counts: an entry's name.
        java.util.Map<String, byte[]> named = new java.util.LinkedHashMap<>();
        named.put("dev/atakreactive/takx/bridge/Old.class", utf8("x"));
        assertEquals(List.of("assets/n.zip (names dev.atakreactive.takx.bridge; nested jars are not relocated)"),
            scan(Map.of("assets/n.zip", patchAll(zip(named), named.keySet(), 1, -1))));
    }

    @Test
    void aZipWithAnyEntryAJavaReaderCanLoadIsRefused() throws Exception
    {
        java.util.LinkedHashMap<String, byte[]> refs = twoReferences();
        String rule = Relocator.UNLOADABLE_RULE + ", and this one has entry a.properties (deflated, not encrypted, in a ";
        // Each is mixed: a.properties stays readable to some Java reader, and holds the reference.
        java.util.Map<String, byte[]> cases = new java.util.LinkedHashMap<>();
        cases.put("one entry encrypted", patch(zip(refs), "b.properties", true, true, 1, -1));
        cases.put("one entry Deflate64", patch(zip(refs), "b.properties", true, true, 0, 9));
        // Encrypted in the central directory only: ZipFile refuses, but ZipInputStream reads the local header.
        cases.put("readable in its local header", patchAll(patch(zip(refs), "a.properties", false, true, 1, -1),
            List.of("b.properties"), 1, -1));
        // The other way round: a reader of the central directory that skips bad entries would read it.
        cases.put("readable in its central header", patchAll(patch(zip(refs), "a.properties", true, false, 1, -1),
            List.of("b.properties"), 1, -1));
        for (Map.Entry<String, byte[]> c : cases.entrySet()) {
            List<String> found = scan(Map.of("assets/data.zip", c.getValue()));
            assertEquals(1, found.size(), c.getKey() + ": " + found);
            assertTrue(found.get(0).startsWith("assets/data.zip (looks like a zip but cannot be read, so it was not checked: "),
                c.getKey() + ": " + found.get(0));
            assertTrue(found.get(0).contains(rule), c.getKey() + ": " + found.get(0));
        }
        // Proof that the first two are partly readable to Java.
        assertEquals(List.of("ZipInputStream a.properties"), javaReads(cases.get("one entry encrypted")));
        assertEquals(List.of("ZipInputStream a.properties"), javaReads(cases.get("readable in its local header")));

        // A "directory" with data, beside encrypted entries: ZipInputStream reads it.
        java.util.LinkedHashMap<String, byte[]> dir = new java.util.LinkedHashMap<>();
        dir.put("x/", utf8(REF));
        dir.put("b.properties", utf8(REF));
        byte[] withData = patch(zip(dir), "b.properties", true, true, 1, -1);
        assertEquals(List.of("ZipInputStream x/"), javaReads(withData));
        List<String> found = scan(Map.of("assets/data.zip", withData));
        assertEquals(1, found.size(), found::toString);
        assertTrue(found.get(0).contains("this one has entry x/ (deflated, not encrypted, in a local header)"), found.get(0));
    }

    @Test
    void theScanKeepsItsTempFilesUnderTheFolderItIsGiven() throws Exception
    {
        // The jar in a folder the scan can't write to: a temp folder beside it would fail the scan.
        Path out = Files.createDirectories(tmp.resolve("out"));
        Path jar = out.resolve("p.jar");
        Files.write(jar, zip(Map.of("lib/helper.jar", zip(Map.of("conf.properties", utf8(REF))))));
        Path root = tmp.resolve("build/tmp/jar");
        assertTrue(out.toFile().setWritable(false), "out/ made read-only");
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(out), "running as a user who writes anywhere");
            Relocator.Scanned s = Relocator.scan(jar.toFile(), root);
            assertEquals(List.of("lib/helper.jar!/conf.properties" + FOUND), s.found);
            assertEquals(root, s.tempDir.getParent(), "the temp folder is made under the root given");
        } finally {
            out.toFile().setWritable(true);
        }
        try (java.util.stream.Stream<Path> left = Files.list(root)) {
            assertEquals(0, left.count(), "the scan's temp folder is removed");
        }
    }

    // Raw zip headers, to build zips whose fields disagree (#339's review).
    private static void le(java.io.ByteArrayOutputStream o, long v, int bytes)
    {
        for (int i = 0; i < bytes; i++) o.write((int) (v >> (8 * i)) & 0xFF);
    }

    /** A local file header for {@code name}, then {@code data}. */
    private static byte[] local(String name, int flag, int method, long compressed, long size, byte[] data)
    {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        byte[] n = utf8(name);
        le(o, 0x04034b50, 4); le(o, 20, 2); le(o, flag, 2); le(o, method, 2); le(o, 0, 4); le(o, 0, 4);
        le(o, compressed, 4); le(o, size, 4); le(o, n.length, 2); le(o, 0, 2);
        o.writeBytes(n);
        o.writeBytes(data);
        return o.toByteArray();
    }

    /** A central directory header for {@code name}, its local header at {@code offset}. */
    private static byte[] central(String name, int flag, int method, long compressed, long size, long offset)
    {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        byte[] n = utf8(name);
        le(o, 0x02014b50, 4); le(o, 20, 2); le(o, 20, 2); le(o, flag, 2); le(o, method, 2); le(o, 0, 4); le(o, 0, 4);
        le(o, compressed, 4); le(o, size, 4); le(o, n.length, 2); le(o, 0, 8); le(o, 0, 4); le(o, offset, 4);
        o.writeBytes(n);
        return o.toByteArray();
    }

    /** {@code local} then {@code central} and an end record: a one-entry zip. */
    private static byte[] oneEntry(byte[] local, byte[] central)
    {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        o.writeBytes(local);
        o.writeBytes(central);
        le(o, 0x06054b50, 4); le(o, 0, 4); le(o, 1, 2); le(o, 1, 2); le(o, central.length, 4); le(o, local.length, 4); le(o, 0, 2);
        return o.toByteArray();
    }

    private static byte[] deflate(byte[] d)
    {
        java.util.zip.Deflater df = new java.util.zip.Deflater(9, true);
        df.setInput(d);
        df.finish();
        byte[] buf = new byte[d.length * 2 + 64];
        int n = df.deflate(buf);
        df.end();
        return java.util.Arrays.copyOf(buf, n);
    }

    @Test
    void sizeFieldsAZipInputStreamIgnoresAreNotTrusted() throws Exception
    {
        // The data a loader would define: it names the runtime, compressed so a raw scan misses it.
        byte[] data = utf8(REF);
        byte[] def = deflate(data);
        String e = "p/Evil.class";
        java.util.Map<String, byte[]> cases = new java.util.LinkedHashMap<>();
        // ZipInputStream inflates a deflated entry's real data, whatever its compressed size says.
        cases.put("A: local deflated, compressed size 2; central encrypted", oneEntry(local(e, 0, 8, 2, data.length, def),
            central(e, 1, 8, def.length, data.length, 0)));
        cases.put("B: local deflated, compressed size 2; no central directory", local(e, 0, 8, 2, data.length, def));
        cases.put("C: local deflated, compressed size 0; central Deflate64", oneEntry(local(e, 0, 8, 0, data.length, def),
            central(e, 0, 9, def.length, data.length, 0)));
        cases.put("F: local deflated, compressed size 2; central deflated, compressed size 2",
            oneEntry(local(e, 0, 8, 2, data.length, def), central(e, 0, 8, 2, data.length, 0)));
        // ZipInputStream reads a stored entry's uncompressed size, not its compressed one.
        cases.put("S: local stored, compressed size 0, size set; central encrypted", oneEntry(local(e, 0, 0, 0, data.length, data),
            central(e, 1, 0, data.length, data.length, 0)));
        for (Map.Entry<String, byte[]> c : cases.entrySet()) {
            String key = c.getKey();
            if (!key.startsWith("F")) {
                assertEquals(List.of("ZipInputStream " + e), javaReads(c.getValue()), key + ": ZipInputStream hands the data over");
            }
            assertEquals("entry " + e + (key.startsWith("S") ? " (stored" : " (deflated") + ", not encrypted, in a local header)",
                Relocator.javaReadableEntry(c.getValue()), key);
            List<String> found = scan(Map.of("assets/data.zip", c.getValue()));
            assertEquals(1, found.size(), key + ": " + found);
            // F's central header is plain, so ZipFile opens it and the entry fails to read: refused either way.
            assertTrue(found.get(0).contains("this one has entry " + e + " (")
                || found.get(0).startsWith("assets/data.zip!/" + e + " (cannot be read, so it was not checked: "), key + ": " + found.get(0));
        }
        // ZipFile feeds a deflated entry its compressed size plus a dummy byte: a deflated central header never
        // counts as empty, whatever its size (the local header encrypted here).
        byte[] f2 = oneEntry(local(e, 1, 8, def.length, data.length, def), central(e, 0, 8, 2, data.length, 0));
        assertEquals("entry " + e + " (deflated, not encrypted, in a central header)", Relocator.javaReadableEntry(f2));
        List<String> found = scan(Map.of("assets/data.zip", f2));
        assertEquals(1, found.size(), found::toString);
        assertTrue(found.get(0).startsWith("assets/data.zip!/" + e + " (cannot be read, so it was not checked: "), found.get(0));
        // Stored with both sizes 0 really is empty, and lets an encrypted zip through.
        byte[] empty = oneEntry(local("d/", 0, 0, 0, 0, new byte[0]), central("d/", 0, 0, 0, 0, 0));
        assertEquals(null, Relocator.javaReadableEntry(empty));
    }

    @Test
    void aDirectoryEntryWithDataIsScanned() throws Exception
    {
        // ZipFile hands over the data of an entry named "x/": scanned like any other (#339's review).
        java.util.Map<String, byte[]> h = new java.util.LinkedHashMap<>();
        h.put("x/", utf8(REF));
        assertEquals(List.of("lib/h.jar!/x/" + FOUND), scan(Map.of("lib/h.jar", zip(h))));
    }
}
