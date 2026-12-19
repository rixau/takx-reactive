package dev.atakreactive.takx.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;

import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.TaskOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * Functional tests of {@code dev.atakreactive.takx-reactive} (#262): real Gradle builds (TestKit) of throwaway plugins
 * against synthetic TAKX jars, a synthetic TAKX jar list and a synthetic bridge and runtime ({@link Fixture}). No TAKX
 * install is needed or read. Each check of the plugin has a case here that fails when the check is removed: it asserts
 * that the build fails, with the check's message.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES)
class TakxReactivePluginFunctionalTest
{
    @TempDir
    Path tmp;

    private static void contains(BuildResult r, String text)
    {
        assertTrue(r.getOutput().contains(text), () -> "expected in the build output: " + text);
    }

    private static TaskOutcome outcome(BuildResult r, String task)
    {
        assertNotNull(r.task(task), () -> task + " did not run");
        return r.task(task).getOutcome();
    }

    // ------------------------------------------------------------------------------------------------ the scaffold

    @Test
    void scaffoldLayoutBuildsThePluginJar() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.scaffold");
        BuildResult r = f.build("jar");
        File jar = f.jarFile("dev.test.scaffold");
        List<String> entries = Fixture.entries(jar);
        for (String e : List.of("com/example/app/App.class", "com/example/app/TakxReactiveBuildInfo.class",
            Fixture.relocated("dev.test.scaffold", Fixture.BRIDGE_CLASS), Fixture.relocated("dev.test.scaffold", Fixture.RUNTIME_CLASS),
            "web/index.html", "web/assets/index.js")) {
            assertTrue(entries.contains(e), () -> jar.getName() + " has no " + e + ": " + entries);
        }
        assertFalse(entries.stream().anyMatch(e -> e.startsWith("dev/atakreactive/takx/")), () -> "unrelocated: " + entries);
        assertFalse(entries.contains(Fixture.PLATFORM_CLASS), "TAKX's compile jars are never bundled");
        Attributes a = Fixture.manifest(jar).getMainAttributes();
        assertEquals("dev.test.scaffold", a.getValue("Implementation-Title"));
        assertEquals("0.1.0", a.getValue("Implementation-Version"));
        assertEquals(Fixture.VERSION, a.getValue("TAKX-Reactive-Version"), "defaults to the Gradle plugin's own version");
        try (URLClassLoader cl = new URLClassLoader(new URL[] {jar.toURI().toURL()}, null)) {
            Class<?> info = cl.loadClass("com.example.app.TakxReactiveBuildInfo");
            assertEquals("0.1.0", info.getField("VERSION").get(null));
            assertEquals("dev.test.scaffold", info.getField("PLUGIN_ID").get(null));
            assertEquals(Fixture.VERSION, info.getField("TAKX_REACTIVE_VERSION").get(null));
        }
        // No install and no list: only the compile jars are checked, with one warning.
        contains(r, "TAKX jar guard: only the 3 TAKX jars compiled against");
        contains(r, "TAKX jar guard: NOT CHECKED: the plugin jar was checked for the 3 TAKX jars it compiles against");
        assertEquals(TaskOutcome.SKIPPED, outcome(r, ":webBuild"), "buildWeb=false skips the web build");

        BuildResult again = f.build("jar");
        assertEquals(TaskOutcome.UP_TO_DATE, outcome(again, ":jar"));
    }

    @Test
    void scaffoldMarkerAndPackageAreChecked() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("Not_Valid");
        contains(f.fail("jar"), "takx-reactive.json: \"pluginId\" must match [a-z0-9._-]{1,64}, got Not_Valid");

        Fixture g = new Fixture(tmp.resolve("g")).scaffold("dev.test.nopackage");
        g.properties.remove("takxReactive.javaPackage=com.example.app");
        contains(g.fail("jar"), "takxReactive.javaPackage is not set in gradle.properties");
    }

    @Test
    void settingsInGradlePropertiesOverrideTheMarker() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.marker");
        f.properties.add("takxReactive.pluginId=dev.test.fromproperty");
        f.build("jar");
        assertTrue(f.jarFile("dev.test.fromproperty").isFile());
    }

    // ------------------------------------------------------------------------------------- another layout (#152)

    /** A monorepo: the web app in a sibling directory, no marker, buildWeb=false, no build info. */
    private static Fixture monorepo(Path root) throws Exception
    {
        Fixture f = new Fixture(root);
        Fixture.write(root.resolve("web/dist/index.html"), "<!doctype html><script src=\"./assets/main.js\"></script>\n");
        Fixture.write(root.resolve("web/dist/assets/main.js"), "console.log(1)\n");
        f.buildGradle("takxReactive {\n    pluginId = 'dev.test.mono'\n    webDir = file('../web')\n    buildWeb = false\n}\n");
        return f;
    }

    @Test
    void anotherLayoutWithoutMarker() throws Exception
    {
        Fixture f = monorepo(tmp);
        BuildResult r = f.build("jar");
        File jar = f.jarFile("dev.test.mono");
        List<String> entries = Fixture.entries(jar);
        assertTrue(entries.contains("web/index.html"), () -> "no web/index.html: " + entries);
        assertTrue(entries.contains("web/assets/main.js"));
        assertTrue(entries.contains(Fixture.relocated("dev.test.mono", Fixture.BRIDGE_CLASS)));
        assertFalse(entries.stream().anyMatch(e -> e.endsWith("TakxReactiveBuildInfo.class")), "no javaPackage: no build info");
        assertEquals(TaskOutcome.SKIPPED, outcome(r, ":webBuild"));

        // The web bundle outside the project is an input of the jar.
        assertEquals(TaskOutcome.UP_TO_DATE, outcome(f.build("jar"), ":jar"));
        Fixture.write(tmp.resolve("web/dist/index.html"), "<!doctype html><title>changed</title>\n");
        assertEquals(TaskOutcome.SUCCESS, outcome(f.build("jar"), ":jar"));
        assertTrue(Fixture.text(jar, "web/index.html").contains("changed"));
    }

    @Test
    void anotherLayoutWithTheConfigurationCache() throws Exception
    {
        Fixture f = monorepo(tmp);
        f.build("jar", "--configuration-cache");
        Files.delete(f.jarFile("dev.test.mono").toPath());
        BuildResult r = f.build("jar", "--configuration-cache");
        contains(r, "Reusing configuration cache.");
        assertEquals(TaskOutcome.SUCCESS, outcome(r, ":jar"));
        contains(r, "TAKX jar guard: only the 3 TAKX jars compiled against");
        assertTrue(f.jarFile("dev.test.mono").isFile());
    }

    @Test
    void missingPluginId() throws Exception
    {
        Fixture f = new Fixture(tmp);
        f.write("web/dist/index.html", "<!doctype html>\n");
        f.buildGradle("takxReactive { buildWeb = false }\n");
        BuildResult r = f.fail("jar");
        contains(r, "takxReactive.pluginId is not set, and there is no takx-reactive.json in");
        contains(r, "takxReactive { pluginId = 'com.example.app' }");
        assertFalse(r.getOutput().contains("written by"), "the message is not the scaffold's");
    }

    // -------------------------------------------------------------------------------------------- the web bundle

    @Test
    void missingIndexHtml() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.noindex");
        Files.delete(f.project.resolve("web/dist/index.html"));
        contains(f.fail("jar"), "web/dist/index.html is missing, and takxReactive.buildWeb=false skips the web build: "
            + "build web/ (cd web && npm ci && npm run build) and commit web/dist, or set takxReactive.buildWeb=true.");

        Fixture g = monorepo(tmp.resolve("g"));
        Files.delete(tmp.resolve("g/web/dist/index.html"));
        contains(g.fail("jar"), "../web/dist/index.html is missing, and takxReactive.buildWeb=false skips the web build");
    }

    @Test
    void rootAbsoluteUrlFailsAndADevJarSkipsTheCheck() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.absolute");
        f.write("web/dist/index.html", "<!doctype html><script type=\"module\" src=\"/assets/index.js\"></script>"
            + "<link rel=\"stylesheet\" href='/assets/index.css'>\n");
        BuildResult r = f.fail("jar");
        contains(r, "web/dist/index.html loads root-absolute URLs [/assets/index.js, /assets/index.css]: the runtime serves "
            + "the page under a session-token path, so they would get 403. Set base: './' in web/vite.config.ts and rebuild web/.");

        BuildResult dev = f.build("jar", "-PtakxReactiveDevJar=true");
        assertEquals(TaskOutcome.SKIPPED, outcome(dev, ":checkWebBundle"));
    }

    private static Path stubNpm(Path dir, boolean writesBundle) throws Exception
    {
        Path npm = dir.resolve("npm");
        Fixture.write(npm, "#!/bin/sh\n"
            + "echo \"$(pwd -P) $*\" >> \"" + dir.resolve("calls") + "\"\n"
            + "case \"$1\" in\n"
            + "  ci|install) mkdir -p node_modules ;;\n"
            + "  run) " + (writesBundle
                ? "mkdir -p dist/assets && printf '<script src=\"./assets/a.js\"></script>' > dist/index.html && echo 1 > dist/assets/a.js"
                : "true") + " ;;\n"
            + "esac\n");
        Files.setPosixFilePermissions(npm, PosixFilePermissions.fromString("rwxr-xr-x"));
        return npm;
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void webBuildRunsNpmInTheWebDirOnly() throws Exception
    {
        Fixture f = new Fixture(tmp);
        Path web = tmp.resolve("app/web");
        Fixture.write(web.resolve("package.json"), "{}\n");
        Fixture.write(web.resolve("package-lock.json"), "{}\n");
        Fixture.write(web.resolve("src/main.ts"), "console.log(1)\n");
        f.buildGradle("takxReactive {\n    pluginId = 'dev.test.npm'\n    webDir = file('../app/web')\n}\n");
        Path bin = tmp.resolve("bin");
        stubNpm(bin, true);
        f.env.put("PATH", bin + File.pathSeparator + f.env.getOrDefault("PATH", ""));

        BuildResult r = f.build("jar");
        String webReal = web.toRealPath().toString();
        assertEquals(List.of(webReal + " ci --no-audit --no-fund", webReal + " run build"),
            Files.readAllLines(bin.resolve("calls")), "npm ci (a lockfile) then npm run build, in the web dir");
        assertEquals(TaskOutcome.SUCCESS, outcome(r, ":webBuild"));
        assertTrue(Fixture.entries(f.jarFile("dev.test.npm")).contains("web/index.html"));

        BuildResult again = f.build("jar");
        assertEquals(TaskOutcome.SKIPPED, outcome(again, ":webInstall"), "node_modules is there");
        assertEquals(TaskOutcome.UP_TO_DATE, outcome(again, ":webBuild"));
        assertEquals(2, Files.readAllLines(bin.resolve("calls")).size());

        // A web build that produces no bundle.
        stubNpm(bin, false);
        Fixture.write(web.resolve("src/main.ts"), "console.log(2)\n");
        deleteTree(web.resolve("dist"));
        contains(f.fail("jar"), "../app/web/dist/index.html is missing: the web build produced no bundle. Check the "
            + "webBuild output (npm run build in ../app/web/) and that ../app/web/vite.config.ts writes to dist/.");
    }

    private static void deleteTree(Path p) throws Exception
    {
        try (var walk = Files.walk(p)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(q -> q.toFile().delete());
        }
    }

    // -------------------------------------------------------------------------------------------- the jar guard

    @Test
    void bundledJavaFxClassFails() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.javafx");
        f.write("src/main/resources/javafx/scene/Node.class", "made up");
        BuildResult r = f.fail("jar");
        contains(r, "plugin.dev.test.javafx-0.1.0.jar: it bundles JavaFX, the JavaFX host, an unrelocated runtime or TAKX jars or classes (1 entries): "
            + "[javafx/scene/Node.class]");
        assertFalse(f.jarFile("dev.test.javafx").exists(), "the bad jar is removed");
    }

    @Test
    void nestedJavaFxJarFails() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.fxjar");
        Fixture.jar(f.project.resolve("src/main/resources/lib/javafx-base-17.jar"), "x/Y.class");
        contains(f.fail("jar"), "plugin.dev.test.fxjar-0.1.0.jar: it bundles JavaFX, the JavaFX host, an unrelocated runtime or TAKX jars or classes "
            + "(1 entries): [lib/javafx-base-17.jar]");
        assertFalse(f.jarFile("dev.test.fxjar").exists(), "the bad jar is removed");
    }

    @Test
    void bridgeNotMergedInFails() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.nobridge");
        // A bridge artifact without TakxBridge.class.
        java.util.Map<String, String> sources = new java.util.LinkedHashMap<>(Stubs.bridgeSources(Fixture.VERSION));
        sources.remove("dev/atakreactive/takx/bridge/TakxBridge.java");
        f.publish("takx-bridge", Stubs.build("bridge-without-takxbridge", sources, java.util.Map.of(), List.of(), null));
        contains(f.fail("jar"), "plugin.dev.test.nobridge-0.1.0.jar: the bridge is not bundled (no "
            + "takxr/dev_test_nobridge/bridge/TakxBridge.class)");
        assertFalse(f.jarFile("dev.test.nobridge").exists(), "the bad jar is removed");
    }

    @Test
    void runtimeAsImplementationFails() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.runtime");
        f.build("jar");
        assertTrue(f.jarFile("dev.test.runtime").exists());
        f.buildGradle("dependencies { implementation \"dev.atakreactive:takx-runtime:" + Fixture.VERSION + "\" }\n");
        contains(f.fail("jar"), "[dev.atakreactive:takx-runtime] on the runtime classpath (an implementation or runtimeOnly "
            + "dependency): the takx-reactive Gradle plugin bundles the runtime and the bridge itself");
        assertFalse(f.jarFile("dev.test.runtime").exists(), "the jar an earlier build left is removed");

        // The bridge, as 0.2 plugins declared it, and the JavaFX host.
        f.publish("takx-javafx", "1.0.0", Stubs.bridge(Fixture.VERSION));
        f.buildGradle("dependencies { implementation \"dev.atakreactive:takx-bridge:" + Fixture.VERSION + "\"\n"
            + "    runtimeOnly 'dev.atakreactive:takx-javafx:1.0.0' }\n");
        contains(f.fail("jar"), "[dev.atakreactive:takx-bridge, dev.atakreactive:takx-javafx] on the runtime classpath");
    }

    @Test
    void takxJarAsImplementationFails() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.takxjar");
        f.buildGradle("dependencies { implementation files(System.getenv('TAKX_PLATFORM_JAR')) }\n");
        contains(f.fail("jar"), "TAKX's own jars are on the runtime classpath, so they would be merged into the plugin jar: "
            + "[platform-5.8.0.jar]. TAKX provides them; depend on them with compileOnly.");

        // Renamed, only its entries give it away.
        Files.copy(f.takx.resolve("platform-5.8.0.jar"), f.project.resolve("renamed.jar"));
        f.buildGradle("dependencies { implementation files('renamed.jar') }\n");
        // Its entries: the three plugin annotations and the made-up class.
        BuildResult renamed = f.fail("jar");
        contains(renamed, "it bundles JavaFX, the JavaFX host, an unrelocated runtime or TAKX jars or classes (4 entries): [");
        contains(renamed, Fixture.PLATFORM_CLASS + "]");
    }

    /** A made-up TAKX jar list (#112: no real names): two jars, one of which this machine lacks. */
    private static Path madeUpList(Path p) throws Exception
    {
        return Fixture.write(p, "# made up for the tests\ntakx-version 5.8.0\n"
            + "jar platform-5.8.0.jar\n gov/example/madeupplatform/\n"
            + "jar madeup-takx-lib-1.0.jar\n org/madeup/takxlib/\n org/madeup/takxlib/inner/\n");
    }

    @Test
    void takxJarListGuardsJarsThisMachineLacks() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.list");
        Path list = madeUpList(tmp.resolve("list/takx-jars-5.8.0.txt"));
        f.env.put("TAKX_JAR_LIST", list.toString());
        // A clean plugin builds, with the list as the guard's source and no warning.
        BuildResult ok = f.build("jar");
        contains(ok, "TAKX jar guard: the TAKX 5.8.0 jar list " + list + " (2 jars; the TAKX install not used)");
        assertFalse(ok.getOutput().contains("NOT CHECKED"));

        // A dependency holding a listed jar's classes, under another name: matched by the list's directories.
        Fixture.jar(f.project.resolve("libs/other.jar"), "org/madeup/takxlib/inner/Thing.class");
        f.buildGradle("dependencies { implementation files('libs/other.jar') }\n");
        contains(f.fail("jar"), "it bundles JavaFX, the JavaFX host, an unrelocated runtime or TAKX jars or classes (1 entries): "
            + "[org/madeup/takxlib/inner/Thing.class]");

        // A listed jar nested whole in the plugin's own resources; the list given as a property this time.
        f.env.remove("TAKX_JAR_LIST");
        f.properties.add("takxReactive.takxJarList=../list/takx-jars-5.8.0.txt");
        f.buildGradle("");
        Fixture.jar(f.project.resolve("src/main/resources/lib/madeup-takx-lib-1.0.jar"), "x/Y.class");
        contains(f.fail("jar"), "it bundles JavaFX, the JavaFX host, an unrelocated runtime or TAKX jars or classes (1 entries): [lib/madeup-takx-lib-1.0.jar]");
    }

    @Test
    void malformedTakxJarListNamesTheLineNumberOnly() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.badlist");
        Path list = Fixture.write(tmp.resolve("bad.txt"), "takx-version 5.8.0\njar a.jar\nsecret-looking line\n");
        f.env.put("TAKX_JAR_LIST", list.toString());
        BuildResult r = f.fail("jar");
        contains(r, list + ":3: not a TAKX jar list line");
        assertFalse(r.getOutput().contains("secret-looking"), "the list's lines are never printed");

        Fixture.write(list, "takx-version 5.7.0\njar a.jar\njar b.jar\n");
        contains(f.fail("jar"), list + " is a TAKX jar list for TAKX 5.7.0, not 5.8.0.");
        f.env.put("TAKX_JAR_LIST", tmp.resolve("missing.txt").toString());
        contains(f.fail("jar"), "The TAKX jar list " + tmp.resolve("missing.txt") + " (takxReactive.takxJarList or "
            + "TAKX_JAR_LIST) is not a file.");
    }

    @Test
    void takxInstallIsFoundAndGuarded() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.install");
        // A synthetic TAKX install: the compile jars at their install paths, and one more jar TAKX "ships".
        Path home = tmp.resolve("TAKX");
        Files.createDirectories(home.resolve("modules/gov/tak/kernel/main"));
        Files.copy(f.takx.resolve("platform-5.8.0.jar"), Files.createDirectories(home.resolve("load")).resolve("platform-5.8.0.jar"));
        for (String k : List.of("engine", "shared")) {
            Files.copy(f.takx.resolve("takkernel-" + k + "-9.11.5.jar"),
                home.resolve("modules/gov/tak/kernel/main/takkernel-" + k + "-9.11.5.jar"));
        }
        Fixture.jar(home.resolve("modules/org/madeup/madeup-installed-2.0.jar"), "org/madeup/installed/Thing.class");
        // The compile jars come from $TAKX_HOME, not the environment variables.
        f.env.remove("TAKX_PLATFORM_JAR");
        f.env.remove("TAKX_KERNEL_ENGINE_JAR");
        f.env.remove("TAKX_KERNEL_SHARED_JAR");
        f.env.put("TAKX_HOME", home.toString());
        f.properties.remove("takxReactive.takxJarGuard=no-install");
        BuildResult ok = f.build("jar");
        contains(ok, "TAKX jar guard: the TAKX 5.8.0 install at " + home.toRealPath());

        Fixture.jar(f.project.resolve("libs/renamed.jar"), "org/madeup/installed/Thing.class");
        f.buildGradle("dependencies { implementation files('libs/renamed.jar') }\n");
        contains(f.fail("jar"), "it bundles JavaFX, the JavaFX host, an unrelocated runtime or TAKX jars or classes (1 entries): [org/madeup/installed/Thing.class]");
    }

    @Test
    void takxCompileJarLookupFailures() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.nojars");
        f.env.put("TAKX_PLATFORM_JAR", tmp.resolve("nowhere.jar").toString());
        contains(f.fail("jar"), "TAKX_PLATFORM_JAR=" + tmp.resolve("nowhere.jar") + " does not point at a file");

        f.env.remove("TAKX_PLATFORM_JAR");
        contains(f.fail("jar"), "TAKX 5.8.0 jar load/platform-5.8.0.jar not found. Looked in $TAKX_PLATFORM_JAR, "
            + tmp.resolve("no-takx-here/load/platform-5.8.0.jar") + ". Install TAKX, set TAKX_HOME to its folder, or point "
            + "TAKX_PLATFORM_JAR at the jar.");
    }

    // ---------------------------------------------------------------------------------------------- repositories

    @Test
    void repositoriesFollowTheSettings() throws Exception
    {
        Fixture f = new Fixture(tmp).scaffold("dev.test.repos");
        f.buildGradle("tasks.register('repos') { def names = repositories*.name; doLast { println \"repos=${names}\" } }\n");
        contains(f.build("repos"), "repos=[MavenLocal, MavenRepo]");
        f.properties.remove("takxReactive.mavenLocal=true");
        contains(f.build("repos"), "repos=[MavenRepo]");
        f.properties.add("takxReactive.repositories=false");
        contains(f.build("repos"), "repos=[]");
    }
}
