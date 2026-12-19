package dev.atakreactive.takx.gradle;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;

/**
 * A throwaway TAKX plugin project for one functional test, with everything it needs and nothing from this machine: a
 * synthetic Maven repository holding dev.atakreactive:takx-bridge, :takx-runtime and :takx-runtime-dev (small stand-ins
 * compiled here, {@link Stubs}: the same package names and the kinds of class-name strings, resources and services
 * files the real ones have, nothing of their code), synthetic TAKX compile jars (their real file names, made-up
 * entries, plus the plugin annotations TAKX's API is known by), and an environment without the caller's TAKX_*
 * variables or display. The default TAKX folder is pointed at a directory that doesn't exist, so the real /opt/TAKX
 * is never read. Made-up jar lists name made-up jars only (#112).
 */
final class Fixture
{
    static final String VERSION = System.getProperty("takxReactive.pluginVersion");
    static final File TESTKIT_DIR = new File(System.getProperty("takxReactive.testkitDir"));
    static final String BRIDGE_CLASS = "bridge/TakxBridge.class";
    static final String RUNTIME_CLASS = "runtime/ReactiveRuntime.class";
    static final String PLATFORM_CLASS = "gov/example/madeupplatform/Platform.class";

    final Path root;
    final Path m2;
    final Path takx;
    /** The project the build runs in. */
    Path project;
    final Map<String, String> env = new HashMap<>();
    /** Lines appended to gradle.properties when the build runs. */
    final List<String> properties = new ArrayList<>();

    Fixture(Path root) throws IOException
    {
        this.root = root;
        this.m2 = root.resolve("m2");
        this.takx = root.resolve("takx");
        this.project = root.resolve("plugin");
        Files.createDirectories(project);
        publish("takx-bridge", Stubs.bridge(VERSION));
        publish("takx-runtime", Stubs.runtime(VERSION, false));
        publish("takx-runtime-dev", Stubs.runtime(VERSION, true));
        Stubs.platform(takx.resolve("platform-5.8.0.jar"), PLATFORM_CLASS);
        jar(takx.resolve("takkernel-engine-9.11.5.jar"), "gov/example/madeupengine/Engine.class");
        jar(takx.resolve("takkernel-shared-9.11.5.jar"), "gov/example/madeupshared/Shared.class");
        System.getenv().forEach((k, v) -> {
            if (!k.startsWith("TAKX_") && !k.equals("DISPLAY") && !k.equals("WAYLAND_DISPLAY")) env.put(k, v);
        });
        // Should a real npm ever run, its cache and logs stay in the test's folder.
        env.put("npm_config_cache", root.resolve("npm-cache").toString());
        env.put("npm_config_logs_dir", root.resolve("npm-logs").toString());
        env.put("TAKX_PLATFORM_JAR", takx.resolve("platform-5.8.0.jar").toString());
        env.put("TAKX_KERNEL_ENGINE_JAR", takx.resolve("takkernel-engine-9.11.5.jar").toString());
        env.put("TAKX_KERNEL_SHARED_JAR", takx.resolve("takkernel-shared-9.11.5.jar").toString());
        properties.add("org.gradle.jvmargs=-Xmx512m -XX:MaxMetaspaceSize=384m");
        properties.add("takxReactive.mavenLocal=true");
        properties.add("takxReactive.takxJarGuard=no-install");
        properties.add("takxReactive.defaultTakxHome=" + root.resolve("no-takx-here").toString().replace('\\', '/'));
        write("settings.gradle", "rootProject.name = 'fixture'\n");
        write("src/main/java/com/example/app/App.java", Stubs.APP);
    }

    /** A scaffold-like project: takx-reactive.json, web/dist with a relative-URL index.html, buildWeb=false. */
    Fixture scaffold(String pluginId) throws IOException
    {
        write("takx-reactive.json", "{\n  \"schemaVersion\": 1,\n  \"pluginId\": \"" + pluginId + "\",\n  \"devPort\": 5173\n}\n");
        properties.add("takxReactive.javaPackage=com.example.app");
        properties.add("takxReactive.buildWeb=false");
        write("web/dist/index.html", "<!doctype html><script type=\"module\" src=\"./assets/index.js\"></script>\n");
        write("web/dist/assets/index.js", "console.log('ok')\n");
        buildGradle("");
        return this;
    }

    void buildGradle(String extra) throws IOException
    {
        write("build.gradle", "plugins {\n    id 'dev.atakreactive.takx-reactive'\n}\n\nversion = '0.1.0'\n\n" + extra + "\n");
    }

    Path write(String relative, String content) throws IOException
    {
        return write(project.resolve(relative), content);
    }

    static Path write(Path p, String content) throws IOException
    {
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
        return p;
    }

    /** A jar whose entries hold made-up bytes. */
    static Path jar(Path p, String... entries) throws IOException
    {
        Files.createDirectories(p.getParent());
        try (OutputStream out = Files.newOutputStream(p); ZipOutputStream z = new ZipOutputStream(out)) {
            for (String e : entries) {
                z.putNextEntry(new ZipEntry(e));
                z.write(("made up: " + e).getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
        return p;
    }

    /** {@code dev.atakreactive:<artifact>:VERSION} in the fixture's Maven repository, holding {@code jar}. */
    void publish(String artifact, Path jar) throws IOException
    {
        publish(artifact, VERSION, jar);
    }

    void publish(String artifact, String version, Path jar) throws IOException
    {
        Path dir = m2.resolve("dev/atakreactive/" + artifact + "/" + version);
        Files.createDirectories(dir);
        Files.copy(jar, dir.resolve(artifact + "-" + version + ".jar"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        write(dir.resolve(artifact + "-" + version + ".pom"), "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>"
            + "<groupId>dev.atakreactive</groupId><artifactId>" + artifact + "</artifactId><version>" + version
            + "</version></project>\n");
    }

    GradleRunner runner(String... args) throws IOException
    {
        Path props = project.resolve("gradle.properties");
        Files.writeString(props, String.join("\n", properties) + "\n", StandardCharsets.UTF_8);
        List<String> all = new ArrayList<>(Arrays.asList(args));
        all.add("-Dmaven.repo.local=" + m2);
        all.add("--stacktrace");
        return GradleRunner.create()
            .withProjectDir(project.toFile())
            .withTestKitDir(TESTKIT_DIR)
            .withPluginClasspath()
            .withEnvironment(env)
            .withArguments(all)
            .forwardOutput();
    }

    BuildResult build(String... args) throws IOException
    {
        return runner(args).build();
    }

    BuildResult fail(String... args) throws IOException
    {
        return runner(args).buildAndFail();
    }

    File jarFile(String pluginId)
    {
        return project.resolve("build/libs/plugin." + pluginId + "-0.1.0.jar").toFile();
    }

    static List<String> entries(File jar) throws IOException
    {
        try (ZipFile z = new ZipFile(jar)) {
            List<String> names = new ArrayList<>();
            z.stream().forEach(e -> names.add(e.getName()));
            return names;
        }
    }

    /** Where the jar of plugin {@code pluginId} carries the runtime's or bridge's {@code entry} (e.g. "runtime/X.class"). */
    static String relocated(String pluginId, String entry)
    {
        return Relocator.targetPackage(pluginId).replace('.', '/') + "/" + entry;
    }

    /** {@code com.example.app.App.probe()} ({@link Stubs#APP}) run from the built jar alone. */
    static String probe(File jar) throws Exception
    {
        try (java.net.URLClassLoader cl = new java.net.URLClassLoader(new java.net.URL[] {jar.toURI().toURL()}, null)) {
            return (String) cl.loadClass("com.example.app.App").getMethod("probe").invoke(null);
        }
    }

    static Manifest manifest(File jar) throws IOException
    {
        try (ZipFile z = new ZipFile(jar)) {
            return new Manifest(z.getInputStream(z.getEntry("META-INF/MANIFEST.MF")));
        }
    }

    static String text(File jar, String entry) throws IOException
    {
        try (ZipFile z = new ZipFile(jar)) {
            return new String(z.getInputStream(z.getEntry(entry)).readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
