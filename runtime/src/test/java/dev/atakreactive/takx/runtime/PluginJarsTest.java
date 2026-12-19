package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The rules TakxPlugins.load applies before calling TAKX (#229). */
class PluginJarsTest
{
    @TempDir
    Path tmp;

    @Test
    void moduleNameIsEverythingBeforeTheFirstDashDigit()
    {
        assertEquals("plugin.foo", PluginJars.moduleName("plugin.foo-1.2.3.jar"));
        assertEquals("plugin.takx-reactive-runtime", PluginJars.moduleName("plugin.takx-reactive-runtime-0.2.0.jar"));
        assertEquals("plugin.com.acme.store.plugin.pr7",
                PluginJars.moduleName("plugin.com.acme.store.plugin.pr7-0.1.0-pr.7.799.1.jar"));
        assertEquals("a-b", PluginJars.moduleName("a-b-2-x.jar"));
        assertEquals("plain", PluginJars.moduleName("plain.jar"));
        assertEquals("plugin.v2app", PluginJars.moduleName("plugin.v2app.jar"));
    }

    @Test
    void prefixesAreAmbiguousEitherWayAndIgnoringCase()
    {
        assertTrue(PluginJars.ambiguous("plugin.foo", "plugin.foo"));
        assertTrue(PluginJars.ambiguous("plugin.foo", "plugin.foobar"));
        assertTrue(PluginJars.ambiguous("plugin.foobar", "plugin.foo"));
        assertTrue(PluginJars.ambiguous("Plugin.Foo", "plugin.foo.extra"));
        assertFalse(PluginJars.ambiguous("plugin.foo", "plugin.bar"));
        assertFalse(PluginJars.ambiguous("plugin.probe229no", "plugin.probe229yes"));
    }

    @Test
    void runtimeJarsByEitherName()
    {
        assertTrue(PluginJars.isRuntimeJar("plugin.takx-reactive-runtime-0.2.0.jar"));
        assertTrue(PluginJars.isRuntimeJar("PLUGIN.TAKX-REACTIVE-RUNTIME-9.jar"));
        assertTrue(PluginJars.isRuntimeJar("plugin.takx-reactive-runtime.jar"));
        assertTrue(PluginJars.isRuntimeJar("takx-runtime-0.1.0.jar"));
        assertTrue(PluginJars.isRuntimeJar("takx-runtime-dev-0.2.0.jar"));
        assertFalse(PluginJars.isRuntimeJar("plugin.takx-reactive-example-0.1.0.jar"));
        assertFalse(PluginJars.isRuntimeJar("plugin.store-1.0.jar"));
    }

    private Path plugins() throws Exception
    {
        return Files.createDirectories(tmp.resolve("takx/plugins")).toRealPath();
    }

    @Test
    void aRegularJarDirectlyInPluginsPasses() throws Exception
    {
        final Path dir = plugins();
        final Path jar = Files.writeString(dir.resolve("plugin.x-1.0.jar"), "x");
        assertNull(PluginJars.refusal(jar, dir));
    }

    @Test
    void aJarReachedThroughALinkedFolderIsComparedByRealPath() throws Exception
    {
        final Path dir = plugins();
        Files.writeString(dir.resolve("plugin.x-1.0.jar"), "x");
        final Path alias = Files.createSymbolicLink(tmp.resolve("alias"), dir);
        assertNull(PluginJars.refusal(alias.resolve("plugin.x-1.0.jar"), dir));
    }

    @Test
    void refusesWhatIsntARegularJarDirectlyInPlugins() throws Exception
    {
        final Path dir = plugins();
        final Path outside = Files.writeString(tmp.resolve("plugin.x-1.0.jar"), "x");
        assertTrue(PluginJars.refusal(outside, dir).contains("not directly in TAKX's plugins folder"));
        final Path sub = Files.createDirectories(dir.resolve("sub"));
        final Path nested = Files.writeString(sub.resolve("plugin.y-1.0.jar"), "y");
        assertTrue(PluginJars.refusal(nested, dir).contains("not directly in TAKX's plugins folder"));
        final Path dotdot = dir.resolve("sub/../../plugin.x-1.0.jar");
        assertNotNull(PluginJars.refusal(dotdot, dir));
        assertTrue(PluginJars.refusal(dir.resolve("missing-1.0.jar"), dir).contains("not a regular file"));
        final Path folder = Files.createDirectories(dir.resolve("folder-1.0.jar"));
        assertTrue(PluginJars.refusal(folder, dir).contains("not a regular file"));
        final Path zip = Files.writeString(dir.resolve("plugin.z-1.0.zip"), "z");
        assertTrue(PluginJars.refusal(zip, dir).contains("not a .jar file"));
        assertNotNull(PluginJars.refusal(null, dir));
    }

    @Test
    void refusesASymbolicLinkEvenToAJarInPlugins() throws Exception
    {
        final Path dir = plugins();
        final Path real = Files.writeString(dir.resolve("plugin.x-1.0.jar"), "x");
        final Path link = Files.createSymbolicLink(dir.resolve("plugin.y-1.0.jar"), real);
        assertTrue(PluginJars.refusal(link, dir).contains("symbolic link"));
        final Path outsideTarget = Files.writeString(tmp.resolve("evil.jar"), "e");
        final Path link2 = Files.createSymbolicLink(dir.resolve("plugin.z-1.0.jar"), outsideTarget);
        assertTrue(PluginJars.refusal(link2, dir).contains("symbolic link"));
    }

    @Test
    void refusesTheRuntimeEvenInPlugins() throws Exception
    {
        final Path dir = plugins();
        final Path rt = Files.writeString(dir.resolve("plugin.takx-reactive-runtime-9.9.9.jar"), "r");
        assertRebuildOn03(PluginJars.refusal(rt, dir));
        final Path maven = Files.writeString(dir.resolve("takx-runtime-0.2.0.jar"), "r");
        assertRebuildOn03(PluginJars.refusal(maven, dir));
    }

    /** The runtime's refusal tells the reader to rebuild on 0.3, not to swap the runtime with install-runtime (#371). */
    private static void assertRebuildOn03(String why)
    {
        assertNotNull(why);
        assertTrue(why.contains("Rebuild the plugins that need it on takx-reactive 0.3"), why);
        assertFalse(why.contains("install-runtime"), why);
    }

    @Test
    void refusesTheJavaFxHostByEitherName() throws Exception
    {
        final Path dir = plugins();
        for (String n : new String[] {"plugin.takx-reactive-javafx-1.0.0.jar", "PLUGIN.TAKX-REACTIVE-JAVAFX-2.jar",
            "takx-javafx-1.0.0.jar"})
        {
            final Path host = Files.writeString(dir.resolve(n), "h");
            final String why = PluginJars.refusal(host, dir);
            assertNotNull(why, n);
            assertTrue(why.contains("JavaFX host") && why.contains("install-runtime"), why);
        }
        assertFalse(PluginJars.isHostJar("plugin.takx-reactive-example-0.3.0.jar"));
        assertFalse(PluginJars.isHostJar("takx-javafxish-1.0.jar"));
        assertFalse(PluginJars.isHostJar("plugin.store-1.0.jar"));
    }

    /** The unrelocated packages, spelled out: what a 0.1/0.2 runtime jar, the 0.3 library and the host hold. */
    @Test
    void theMarkersAreTheUnrelocatedPackages()
    {
        assertEquals("dev/atakreactive/takx/runtime/", PluginJars.RUNTIME_PACKAGE);
        assertEquals("dev/atakreactive/takx/runtime/ReactiveRuntime.class", PluginJars.RUNTIME_MARKER);
        assertEquals("dev/atakreactive/takx/javafx/", PluginJars.HOST_PACKAGE);
    }

    private Path jar(String name, String... entries) throws Exception
    {
        final Path p = plugins().resolve(name);
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(Files.newOutputStream(p)))
        {
            for (String e : entries)
            {
                z.putNextEntry(new java.util.zip.ZipEntry(e));
                z.write(1);
                z.closeEntry();
            }
        }
        return p;
    }

    @Test
    void refusesAnUnrelocatedRuntimeByContentUnderAnyName() throws Exception
    {
        // A 0.1/0.2 shared runtime renamed: its classes and the OpenJFX it bundled.
        final String legacy = PluginJars.contentRefusal(jar("plugin.zz-1.0.jar", "META-INF/MANIFEST.MF",
                "dev/atakreactive/takx/runtime/ReactiveRuntime.class", "javafx/scene/Node.class"));
        assertNotNull(legacy);
        assertTrue(legacy.contains("unrelocated takx-reactive runtime"), legacy);
        assertRebuildOn03(legacy);
        // The 0.3 runtime library, or any part of a runtime, even without ReactiveRuntime.
        assertNotNull(PluginJars.contentRefusal(jar("lib-1.0.jar", "dev/atakreactive/takx/runtime/TakxPlugins.class")));
        // A multi-release copy.
        assertNotNull(PluginJars.contentRefusal(jar("mr-1.0.jar",
                "META-INF/versions/17/dev/atakreactive/takx/runtime/ReactiveRuntime.class")));
    }

    @Test
    void refusesTheJavaFxHostByContentUnderAnyName() throws Exception
    {
        final String why = PluginJars.contentRefusal(jar("plugin.renamed-1.0.jar",
                "dev/atakreactive/takx/javafx/TakxJavaFx.class", "lib/javafx-web-21.jar"));
        assertNotNull(why);
        assertTrue(why.contains("JavaFX host") && why.contains("install-runtime"), why);
        assertNotNull(PluginJars.contentRefusal(jar("mr-host-1.0.jar",
                "META-INF/versions/21/dev/atakreactive/takx/javafx/TakxJavaFx.class")));
    }

    /**
     * What may be hot-loaded: a 0.3 plugin, whose runtime is relocated into its own package (another build of the
     * caller's own plugin id included, #371), and a 0.1/0.2 plugin, which carries only the bridge.
     */
    @Test
    void acceptsRelocatedRuntimesAndPluginsThatOnlyReferToThePackages() throws Exception
    {
        assertNull(PluginJars.contentRefusal(jar("plugin.a-1.0.jar", "com/example/App.class",
                "takxr/com_example_app/runtime/ReactiveRuntime.class", "takxr/com_example_app/bridge/TakxBridge.class")));
        assertNull(PluginJars.contentRefusal(jar("plugin.b-1.0.jar",
                "takxr/dev/atakreactive/takx/runtime/ReactiveRuntime.class")));
        assertNull(PluginJars.contentRefusal(jar("plugin.c-0.2.0.jar", "com/example/App.class",
                "dev/atakreactive/takx/bridge/TakxBridge.class")));
        // Resources and look-alike packages aren't classes of the runtime.
        assertNull(PluginJars.contentRefusal(jar("plugin.d-1.0.jar", "dev/atakreactive/takx/runtime/README.txt",
                "dev/atakreactive/takx/runtimex/A.class", "dev/atakreactive/takx/javafxy/B.class",
                "META-INF/versions/17/takxr/x/runtime/A.class")));
    }
}
