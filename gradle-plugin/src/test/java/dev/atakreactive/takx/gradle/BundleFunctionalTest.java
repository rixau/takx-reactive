package dev.atakreactive.takx.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;

import org.gradle.testkit.runner.BuildResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The runtime and bridge bundled into the plugin jar and relocated into {@code takxr.<id>} (#303, #298), the manifest
 * stamps, and the guards: real Gradle builds (TestKit) against the stand-ins of {@link Stubs}. Each guard has a case
 * that asserts the build fails with its message, so removing the guard fails the test; the relocation cases load the
 * built jar and run {@link Stubs#APP}'s probe, so a string or resource the relocator misses shows as a wrong value.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES)
class BundleFunctionalTest
{
    @TempDir
    java.nio.file.Path tmp;

    private static void contains(BuildResult r, String text)
    {
        assertTrue(r.getOutput().contains(text), () -> "expected in the build output: " + text);
    }

    /** What the probe reports from a jar of plugin {@code id}: the relocated names, and what the runtime reached. */
    private static String expectedProbe(String id, boolean dev)
    {
        String p = Relocator.targetPackage(id);
        return "class=" + p + ".runtime.ReactiveRuntime inlined=" + p + ".bridge.BridgeInfo bridge=" + Fixture.VERSION
            + " hook=" + dev + " res=runtime resource devwait=" + (dev ? "waiting page" : "none")
            + " absolute=" + (dev ? "waiting page" : "none") + " services=" + p + ".runtime.spi.DefaultExtension"
            + " log=[bridge class " + p + ".bridge.BridgeInfo, found by x]";
    }

    @Test
    void releaseJarBundlesTheReleaseRuntimeAndTheBridgeRelocated() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test-bundle");
        BuildResult r = f.build("jar");
        File jar = f.jarFile("dev.test-bundle");
        assertEquals(expectedProbe("dev.test-bundle", false), Fixture.probe(jar));
        contains(r, "takx-reactive: runtime and bridge relocated into takxr.dev_test_bundle");

        List<String> entries = Fixture.entries(jar);
        assertTrue(entries.contains("META-INF/services/takxr.dev_test_bundle.runtime.spi.Extension"), entries::toString);
        assertEquals("# the default\ntakxr.dev_test_bundle.runtime.spi.DefaultExtension\n",
            Fixture.text(jar, "META-INF/services/takxr.dev_test_bundle.runtime.spi.Extension"));
        assertTrue(entries.contains("takxr/dev_test_bundle/runtime/res/info.txt"));
        assertFalse(entries.stream().anyMatch(e -> e.startsWith("lib/") || e.equals("META-INF/THIRD-PARTY-NOTICES")),
            () -> "the runtime's lib/ and notices are not bundled: " + entries);
        assertFalse(entries.stream().anyMatch(e -> e.contains("PanelTestHook")), "no test hook in a release jar");
        assertEquals(List.of(), Relocator.leftovers(jar));

        Attributes a = Fixture.manifest(jar).getMainAttributes();
        assertEquals("bundled", a.getValue("TAKX-Reactive-Model"));
        assertEquals("release", a.getValue("TAKX-Reactive-Runtime-Build"));
        assertEquals("1", a.getValue("TAKX-Reactive-JavaFX-Api"), "the default while the runtime names none");
        assertEquals("takxr.dev_test_bundle", a.getValue("TAKX-Reactive-Package"));
        assertEquals(Fixture.VERSION, a.getValue("TAKX-Reactive-Version"));
    }

    @Test
    void devJarBundlesTheDevRuntimeWithItsHookAndWaitingPage() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.dev");
        f.build("jar", "-PtakxReactiveDevJar=true");
        File jar = f.jarFile("dev.test.dev");
        assertEquals(expectedProbe("dev.test.dev", true), Fixture.probe(jar));
        List<String> entries = Fixture.entries(jar);
        for (String e : List.of("runtime/PanelTestHook.class", "runtime/PanelTestHookDialogs.class", "runtime/devwait/index.html")) {
            assertTrue(entries.contains(Fixture.relocated("dev.test.dev", e)), () -> "no " + e + ": " + entries);
        }
        assertEquals("dev", Fixture.manifest(jar).getMainAttributes().getValue("TAKX-Reactive-Runtime-Build"));

        // Back to a release jar: rebuilt (the dev switch is an input), without the hook.
        f.build("jar");
        assertEquals(expectedProbe("dev.test.dev", false), Fixture.probe(jar));
    }

    @Test
    void javaFxApiComesFromTheRuntimeManifest() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.api");
        f.publish("takx-runtime", Stubs.build("runtime-api3", Stubs.runtimeSources(false), Stubs.runtimeResources(false),
            List.of(Stubs.bridge(Fixture.VERSION)), Stubs.manifest("TAKX-Reactive-Build", "release", "TAKX-Reactive-JavaFx-Api", "3")));
        // Spelled as #303 first named it: manifest keys are case-insensitive.
        f.build("jar");
        assertEquals("3", Fixture.manifest(f.jarFile("dev.test.api")).getMainAttributes().getValue("TAKX-Reactive-JavaFX-Api"));

        f.publish("takx-runtime", Stubs.build("runtime-api-bad", Stubs.runtimeSources(false), Stubs.runtimeResources(false),
            List.of(Stubs.bridge(Fixture.VERSION)), Stubs.manifest("TAKX-Reactive-JavaFX-Api", "two")));
        contains(f.fail("jar"), "says TAKX-Reactive-JavaFX-Api: two, which is not a positive whole number");
    }

    @Test
    void takxReactiveOlderThan030IsRefused() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.old");
        f.properties.add("takxReactive.version=0.2.0");
        contains(f.fail("jar"), "takxReactive.version 0.2.0 is older than 0.3.0: this Gradle plugin bundles the runtime and "
            + "the bridge into the plugin jar");
        f.properties.remove("takxReactive.version=0.2.0");
        f.properties.add("takxReactive.version=0.2.9-rc.1");
        contains(f.fail("jar"), "takxReactive.version 0.2.9-rc.1 is older than 0.3.0");
        f.properties.remove("takxReactive.version=0.2.9-rc.1");
        f.properties.add("takxReactive.version=latest");
        contains(f.fail("jar"), "takxReactive.version must be a version like 0.3.0, got \"latest\"");
    }

    @Test
    void runtimeAndBridgeMustBeOneVersion() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.versions");
        f.build("jar");
        f.publish("takx-bridge", "0.3.99", Stubs.bridge("0.3.99"));
        f.buildGradle("configurations.takxReactiveBundle.resolutionStrategy.eachDependency { d ->\n"
            + "    if (d.requested.name == 'takx-bridge') d.useVersion('0.3.99')\n}\n");
        contains(f.fail("jar"), "The takx-reactive runtime and bridge must be the same version, takxReactive.version "
            + Fixture.VERSION + ": resolved takx-runtime " + Fixture.VERSION + " and takx-bridge 0.3.99.");
        assertFalse(f.jarFile("dev.test.versions").exists(), "the jar an earlier build left is removed");

        // A rule that moves both to one other version (#331): they agree with each other but not with
        // takxReactive.version, so the jar would be stamped with one version while bundling another.
        f.buildGradle("");
        f.build("jar");
        f.publish("takx-runtime", "0.3.99", Stubs.runtime("0.3.99", false));
        f.buildGradle("configurations.takxReactiveBundle.resolutionStrategy.eachDependency { d ->\n"
            + "    if (d.requested.group == 'dev.atakreactive') d.useVersion('0.3.99')\n}\n");
        contains(f.fail("jar"), "The takx-reactive runtime and bridge must be the same version, takxReactive.version "
            + Fixture.VERSION + ": resolved takx-runtime 0.3.99 and takx-bridge 0.3.99.");
        assertFalse(f.jarFile("dev.test.versions").exists(), "the jar an earlier build left is removed");
    }

    /**
     * A jar nested in the plugin jar is never relocated, so the leftover scan opens it and refuses a reference to the
     * old packages there, naming the nested jar and its entry (#331).
     */
    @Test
    void nestedJarsAreScannedForLeftovers() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.nested");
        // A helper compiled against the bridge, packed (compressed) under lib/.
        Path classes = Stubs.compile(tmp.resolve("helper-classes"), Map.of("com/acme/helper/Helper.java",
            "package com.acme.helper;\npublic final class Helper {\n"
                + "    public static String v() { return dev.atakreactive.takx.bridge.BridgeInfo.version(); }\n}\n"),
            List.of(Stubs.bridge(Fixture.VERSION)));
        Path helper = Stubs.jar(tmp.resolve("helper.jar"), classes, Map.of(), null);
        f.write("src/main/resources/lib/helper.jar", "");
        Files.copy(helper, f.project.resolve("src/main/resources/lib/helper.jar"), StandardCopyOption.REPLACE_EXISTING);
        contains(f.fail("jar"), "plugin.dev.test.nested-0.1.0.jar: 1 entries still name the runtime's or the bridge's own "
            + "package after relocation, or cannot be checked for it (the plugin would reach another copy, or none; "
            + Relocator.UNLOADABLE_RULE + "): "
            + "[lib/helper.jar!/com/acme/helper/Helper.class (names dev.atakreactive.takx.bridge; nested jars are not "
            + "relocated)]");
        assertFalse(f.jarFile("dev.test.nested").exists(), "the bad jar is removed");

        // A nested jar that names neither package builds, and is packed as it was.
        Path clean = Stubs.jar(tmp.resolve("clean.jar"), Stubs.compile(tmp.resolve("clean-classes"),
            Map.of("com/acme/helper/Helper.java", "package com.acme.helper;\npublic final class Helper { }\n"), List.of()),
            Map.of(), null);
        Files.copy(clean, f.project.resolve("src/main/resources/lib/helper.jar"), StandardCopyOption.REPLACE_EXISTING);
        f.build("jar");
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(f.jarFile("dev.test.nested"))) {
            assertTrue(java.util.Arrays.equals(Files.readAllBytes(clean), z.getInputStream(z.getEntry("lib/helper.jar")).readAllBytes()),
                "a nested jar is never rewritten");
        }
    }

    @Test
    void aZipNoJavaReaderCanLoadFromIsLoggedNotRefused() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.assets");
        // The jar written outside build/: the scan's temp files still go under build/tmp (#336).
        f.buildGradle("jar { destinationDirectory = layout.projectDirectory.dir('out') }\n");
        File jar = f.project.resolve("out/plugin.dev.test.assets-0.1.0.jar").toFile();
        // A real password-protected zip: every file in it is encrypted, so no class loader can load from it.
        Files.createDirectories(f.project.resolve("src/main/resources/assets"));
        Files.createDirectories(f.project.resolve("src/main/resources/lib"));
        Files.write(f.project.resolve("src/main/resources/assets/data.zip"), RelocatorTest.ZIPCRYPTO);
        // And a jar the scan opens, so it does make temp files.
        Files.write(f.project.resolve("src/main/resources/lib/clean.jar"),
            RelocatorTest.zip(Map.of("a.txt", "nothing".getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        BuildResult r = f.build("jar", "--info");
        String through = "takx-reactive: the leftover scan read nested zips through ";
        String scanDir = r.getOutput().lines().filter(l -> l.startsWith(through)).findFirst()
            .orElseThrow(() -> new AssertionError("no line: " + through)).substring(through.length());
        assertTrue(Path.of(scanDir.substring(0, scanDir.indexOf(" ("))).getParent().toString()
            .endsWith(Path.of(f.project.getFileName().toString(), "build", "tmp", "jar").toString()), scanDir);
        contains(r, "takx-reactive: assets/data.zip not checked for the runtime's or the bridge's package: every entry "
            + "header in it is encrypted, compressed with a method java.util.zip can't read (Deflate64, say) or holds no data, "
            + "so no java.util.zip reader, class loaders included, reads a byte from it (a guard against accidental "
            + "leftovers, not code hidden on purpose)");
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(jar)) {
            assertTrue(java.util.Arrays.equals(RelocatorTest.ZIPCRYPTO, z.getInputStream(z.getEntry("assets/data.zip")).readAllBytes()),
                "packed as it is");
        }
        try (java.util.stream.Stream<Path> out = Files.list(f.project.resolve("out"))) {
            assertEquals(List.of(jar.toPath()), out.collect(java.util.stream.Collectors.toList()), "nothing else in out/");
        }

        // The same zip with one file readable to Java: refused, and the message says what would be let through.
        byte[] mixed = RelocatorTest.zip(new LinkedHashMap<>(Map.of(
            "data/conf.properties", "impl=dev.atakreactive.takx.runtime.X\n".repeat(20).getBytes(java.nio.charset.StandardCharsets.UTF_8),
            "data/secret.bin", new byte[] { 1, 2, 3 })));
        Files.write(f.project.resolve("src/main/resources/assets/data.zip"),
            RelocatorTest.patch(mixed, "data/secret.bin", true, true, 1, -1));
        BuildResult bad = f.fail("jar");
        contains(bad, "plugin.dev.test.assets-0.1.0.jar: 1 entries still name the runtime's or the bridge's own package after "
            + "relocation, or cannot be checked for it (the plugin would reach another copy, or none; " + Relocator.UNLOADABLE_RULE
            + "): [assets/data.zip (looks like a zip but cannot be read, so it was not checked: ");
        contains(bad, "and this one has entry data/conf.properties (deflated, not encrypted, in a local header))]");
        assertFalse(jar.exists(), "the bad jar is removed");
    }

    @Test
    void releaseJarNeverHoldsTheTestHook() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.hook");
        // A release runtime that says so but has the hook's classes.
        f.publish("takx-runtime", Stubs.build("runtime-release-with-hook", Stubs.runtimeSources(true),
            Stubs.runtimeResources(false), List.of(Stubs.bridge(Fixture.VERSION)), Stubs.manifest("TAKX-Reactive-Build", "release")));
        contains(f.fail("jar"), "plugin.dev.test.hook-0.1.0.jar: a release jar contains the panel test hook "
            + "[takxr/dev_test_hook/runtime/PanelTestHook.class, takxr/dev_test_hook/runtime/PanelTestHookDialogs.class]");
        assertFalse(f.jarFile("dev.test.hook").exists(), "the bad jar is removed");

        // The dev runtime published as the release one.
        f.publish("takx-runtime", Stubs.runtime(Fixture.VERSION, true));
        contains(f.fail("jar"), "takx-runtime-" + Fixture.VERSION + ".jar says TAKX-Reactive-Build: dev, but this is a release jar");
    }

    @Test
    void pluginClassMustDependOnTheJavaFxHostNotTheOldRuntime() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.deps");
        f.write("src/main/java/com/example/app/App.java", Stubs.app(""));
        contains(f.fail("jar"), "com.example.app.App (@AppPlugin) lacks @PluginDependency(\"plugin.takx-reactive-javafx\")");
        assertFalse(f.jarFile("dev.test.deps").exists(), "the bad jar is removed");

        f.write("src/main/java/com/example/app/App.java", Stubs.app("@PluginDependency(\"plugin.takx-reactive-runtime\")"));
        BuildResult old = f.fail("jar");
        contains(old, "com.example.app.App has @PluginDependency(\"plugin.takx-reactive-runtime\"): a 0.3 plugin bundles its "
            + "own runtime, so it depends on the JavaFX host instead");
        contains(old, "com.example.app.App (@AppPlugin) lacks @PluginDependency(\"plugin.takx-reactive-javafx\")");

        // Both, as @Repeatable's container: the old one is still refused.
        f.write("src/main/java/com/example/app/App.java", Stubs.app("@PluginDependency(\"plugin.takx-reactive-javafx\")\n"
            + "@PluginDependency(\"plugin.takx-reactive-runtime\")"));
        BuildResult both = f.fail("jar");
        contains(both, "has @PluginDependency(\"plugin.takx-reactive-runtime\")");
        assertFalse(both.getOutput().contains("lacks @PluginDependency"), "the container's host dependency is read");

        // The host and another plugin, in the container: builds.
        f.write("src/main/java/com/example/app/App.java", Stubs.app("@PluginDependency(\"plugin.takx-reactive-javafx\")\n"
            + "@PluginDependency(\"plugin.some-other\")"));
        f.build("jar");

        // No plugin class at all.
        f.write("src/main/java/com/example/app/App.java", Stubs.APP.replace("@AppPlugin\n", ""));
        contains(f.fail("jar"), "no TAKX plugin class (@AppPlugin, @ConnectionPlugin, @DevicePlugin or @ImportExportPlugin) "
            + "with @PluginDependency(\"plugin.takx-reactive-javafx\")");
    }

    @Test
    void leftoversFailOutsideTheWebBundle() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.left");
        // Text resources are not rewritten: one that names a runtime class is a leftover.
        f.write("src/main/resources/config/panel.properties", "impl=dev.atakreactive.takx.runtime.ReactiveRuntime\n");
        contains(f.fail("jar"), "plugin.dev.test.left-0.1.0.jar: 1 entries still name the runtime's or the bridge's own "
            + "package after relocation, or cannot be checked for it (the plugin would reach another copy, or none; "
            + Relocator.UNLOADABLE_RULE + "): "
            + "[config/panel.properties (names dev.atakreactive.takx.runtime)]");
        assertFalse(f.jarFile("dev.test.left").exists(), "the bad jar is removed");

        // A string the relocator leaves (inside another package name) is caught too.
        Files.delete(f.project.resolve("src/main/resources/config/panel.properties"));
        f.write("src/main/java/com/example/app/Names.java",
            "package com.example.app;\npublic class Names { public static final String S = \"com.dev.atakreactive.takx.bridge\"; }\n");
        contains(f.fail("jar"), "[com/example/app/Names.class (names dev.atakreactive.takx.bridge)]");

        // The web bundle is never touched, and never scanned.
        Files.delete(f.project.resolve("src/main/java/com/example/app/Names.java"));
        f.write("web/dist/assets/notes.js", "// dev.atakreactive.takx.runtime.ReactiveRuntime and dev/atakreactive/takx/bridge/\n");
        f.build("jar");
        assertEquals("// dev.atakreactive.takx.runtime.ReactiveRuntime and dev/atakreactive/takx/bridge/\n",
            Fixture.text(f.jarFile("dev.test.left"), "web/assets/notes.js"));
    }

    @Test
    void javaFxHostClassesAndJarsAreRefused() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.host");
        f.write("src/main/resources/dev/atakreactive/takx/javafx/Host.class", "made up");
        contains(f.fail("jar"), "it bundles JavaFX, the JavaFX host, an unrelocated runtime or TAKX jars or classes "
            + "(1 entries): [dev/atakreactive/takx/javafx/Host.class]");
        Files.delete(f.project.resolve("src/main/resources/dev/atakreactive/takx/javafx/Host.class"));

        Map<String, String> nested = new LinkedHashMap<>();
        nested.put("src/main/resources/lib/plugin.takx-reactive-javafx-1.0.0.jar", "made up");
        nested.put("src/main/resources/lib/takx-runtime-0.2.0.jar", "made up");
        for (Map.Entry<String, String> e : nested.entrySet()) f.write(e.getKey(), e.getValue());
        BuildResult r = f.fail("jar");
        contains(r, "it bundles JavaFX, the JavaFX host, an unrelocated runtime or TAKX jars or classes (2 entries): [");
        contains(r, "lib/plugin.takx-reactive-javafx-1.0.0.jar");
        contains(r, "lib/takx-runtime-0.2.0.jar");
    }

    @Test
    void relocationWorksWithTheConfigurationCache() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.cc");
        f.build("jar", "--configuration-cache");
        Files.delete(f.jarFile("dev.test.cc").toPath());
        BuildResult r = f.build("jar", "--configuration-cache");
        contains(r, "Reusing configuration cache.");
        assertEquals(expectedProbe("dev.test.cc", false), Fixture.probe(f.jarFile("dev.test.cc")));
        assertEquals("1", Fixture.manifest(f.jarFile("dev.test.cc")).getMainAttributes().getValue("TAKX-Reactive-JavaFX-Api"));
    }
}
