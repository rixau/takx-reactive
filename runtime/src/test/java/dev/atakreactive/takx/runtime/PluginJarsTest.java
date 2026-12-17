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
        assertTrue(PluginJars.refusal(rt, dir).contains("install-runtime"));
        final Path maven = Files.writeString(dir.resolve("takx-runtime-0.2.0.jar"), "r");
        assertTrue(PluginJars.refusal(maven, dir).contains("install-runtime"));
    }
}
