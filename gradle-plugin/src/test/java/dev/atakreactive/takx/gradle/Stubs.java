package dev.atakreactive.takx.gradle;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * Stand-ins for the takx-reactive runtime and bridge, and for TAKX's plugin annotations, compiled by the tests (#303):
 * the real runtime still carries JavaFX until #304, and the tests never read TAKX. They have what relocation must get
 * right in the real ones (#300): class-name strings that javac inlines into other classes ({@code BRIDGE_INFO_CLASS}),
 * classes found by name ({@code Class.forName}: the test hook, {@code BridgeBuildInfo}), a log-style message naming the
 * package inside a longer string, class-relative and absolute resource paths ({@code devwait/}), a
 * {@code META-INF/services} file, and, in the dev build only, the panel test hook. {@link #APP} is a plugin class
 * whose {@code probe()} reports what it reaches through all of them, so a test can load the built jar and see that
 * the relocated copy works.
 */
final class Stubs
{
    static final String RUNTIME_PKG = "dev.atakreactive.takx.runtime";
    static final String BRIDGE_PKG = "dev.atakreactive.takx.bridge";

    /** The plugin class: {@code @AppPlugin}, {@code @PluginDependency} on the JavaFX host, and a probe of the runtime. */
    static final String APP = app("@PluginDependency(\"plugin.takx-reactive-javafx\")");

    static String app(String dependencies)
    {
        return "package com.example.app;\n\n"
            + "import dev.atakreactive.takx.runtime.ReactiveRuntime;\n"
            + "import gov.takx.api.plugin.annotations.AppPlugin;\n"
            + "import gov.takx.api.plugin.annotations.PluginDependency;\n\n"
            + "@AppPlugin\n" + dependencies + "\n"
            + "public class App\n{\n"
            + "    public static String probe() throws Exception\n    {\n"
            + "        return \"class=\" + ReactiveRuntime.class.getName()\n"
            // A constant of the runtime: javac copies the string into this class.
            + "            + \" inlined=\" + ReactiveRuntime.BRIDGE_INFO_CLASS\n"
            + "            + \" bridge=\" + ReactiveRuntime.bridgeVersion()\n"
            + "            + \" hook=\" + ReactiveRuntime.testHook()\n"
            + "            + \" res=\" + ReactiveRuntime.resource()\n"
            + "            + \" devwait=\" + ReactiveRuntime.devWait()\n"
            + "            + \" absolute=\" + ReactiveRuntime.devWaitAbsolute()\n"
            + "            + \" services=\" + ReactiveRuntime.services()\n"
            + "            + \" log=[\" + ReactiveRuntime.logLine() + \"]\";\n"
            + "    }\n}\n";
    }

    private static final Map<String, String> ANNOTATIONS = Map.of(
        "gov/takx/api/plugin/annotations/AppPlugin.java",
        "package gov.takx.api.plugin.annotations;\nimport java.lang.annotation.*;\n"
            + "@Retention(RetentionPolicy.RUNTIME) @Target(ElementType.TYPE) public @interface AppPlugin {}\n",
        "gov/takx/api/plugin/annotations/PluginDependency.java",
        "package gov.takx.api.plugin.annotations;\nimport java.lang.annotation.*;\n"
            + "@Retention(RetentionPolicy.RUNTIME) @Target(ElementType.TYPE) @Repeatable(PluginDependencies.class)\n"
            + "public @interface PluginDependency { String value(); boolean optional() default false; }\n",
        "gov/takx/api/plugin/annotations/PluginDependencies.java",
        "package gov.takx.api.plugin.annotations;\nimport java.lang.annotation.*;\n"
            + "@Retention(RetentionPolicy.RUNTIME) @Target(ElementType.TYPE)\n"
            + "public @interface PluginDependencies { PluginDependency[] value(); }\n");

    private static final Map<String, Path> CACHE = new LinkedHashMap<>();

    private Stubs()
    {
    }

    static Map<String, String> bridgeSources(String version)
    {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("dev/atakreactive/takx/bridge/TakxBridge.java",
            "package dev.atakreactive.takx.bridge;\npublic final class TakxBridge { public static String name() { return \"bridge\"; } }\n");
        m.put("dev/atakreactive/takx/bridge/BridgeBuildInfo.java",
            "package dev.atakreactive.takx.bridge;\npublic final class BridgeBuildInfo { public static final String VERSION = \""
                + version + "\"; }\n");
        m.put("dev/atakreactive/takx/bridge/BridgeInfo.java",
            "package dev.atakreactive.takx.bridge;\npublic final class BridgeInfo {\n"
                + "    static final String BUILD_INFO_CLASS = \"dev.atakreactive.takx.bridge.BridgeBuildInfo\";\n"
                + "    public static String version() {\n"
                + "        try { return (String) Class.forName(BUILD_INFO_CLASS).getField(\"VERSION\").get(null); }\n"
                + "        catch (ReflectiveOperationException e) { return \"unknown\"; }\n    }\n"
                + "    public static void main(String[] a) { System.out.println(\"bridge=\" + version()); }\n}\n");
        return m;
    }

    static Map<String, String> runtimeSources(boolean dev)
    {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("dev/atakreactive/takx/runtime/ReactiveRuntime.java", "package dev.atakreactive.takx.runtime;\n"
            + "import java.io.InputStream;\nimport java.util.ServiceLoader;\nimport java.util.stream.Collectors;\n"
            + "import java.util.stream.StreamSupport;\n"
            + "public final class ReactiveRuntime {\n"
            + "    public static final String BRIDGE_INFO_CLASS = \"dev.atakreactive.takx.bridge.BridgeInfo\";\n"
            + "    static final String HOOK_CLASS = \"dev.atakreactive.takx.runtime.PanelTestHook\";\n"
            + "    public static String bridgeVersion() {\n"
            + "        try { return (String) Class.forName(BRIDGE_INFO_CLASS).getMethod(\"version\").invoke(null); }\n"
            + "        catch (ReflectiveOperationException e) { return \"unknown\"; }\n    }\n"
            + "    public static boolean testHook() {\n"
            + "        try { Class.forName(HOOK_CLASS); return true; } catch (ClassNotFoundException e) { return false; }\n    }\n"
            + "    static String read(InputStream in) throws java.io.IOException {\n"
            + "        if (in == null) return \"none\";\n"
            + "        try (in) { return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim(); }\n    }\n"
            + "    public static String resource() throws java.io.IOException { return read(ReactiveRuntime.class.getResourceAsStream(\"res/info.txt\")); }\n"
            + "    public static String devWait() throws java.io.IOException { return read(ReactiveRuntime.class.getResourceAsStream(\"devwait/index.html\")); }\n"
            + "    public static String devWaitAbsolute() throws java.io.IOException {\n"
            + "        return read(ReactiveRuntime.class.getResourceAsStream(\"/dev/atakreactive/takx/runtime/devwait/index.html\"));\n    }\n"
            + "    public static String services() {\n"
            + "        return StreamSupport.stream(ServiceLoader.load(dev.atakreactive.takx.runtime.spi.Extension.class,\n"
            + "            ReactiveRuntime.class.getClassLoader()).spliterator(), false).map(e -> e.getClass().getName())\n"
            + "            .collect(Collectors.joining(\",\"));\n    }\n"
            + "    public static String logLine() {\n"
            + "        String c = String.valueOf(System.nanoTime() >= 0 ? \"x\" : \"y\");\n"
            + "        return \"bridge class dev.atakreactive.takx.bridge.BridgeInfo, found by \" + c;\n    }\n"
            + "}\n");
        m.put("dev/atakreactive/takx/runtime/spi/Extension.java",
            "package dev.atakreactive.takx.runtime.spi;\npublic interface Extension {}\n");
        m.put("dev/atakreactive/takx/runtime/spi/DefaultExtension.java",
            "package dev.atakreactive.takx.runtime.spi;\npublic final class DefaultExtension implements Extension {}\n");
        if (dev) {
            m.put("dev/atakreactive/takx/runtime/PanelTestHook.java",
                "package dev.atakreactive.takx.runtime;\npublic final class PanelTestHook {}\n");
            m.put("dev/atakreactive/takx/runtime/PanelTestHookDialogs.java",
                "package dev.atakreactive.takx.runtime;\nfinal class PanelTestHookDialogs {}\n");
        }
        return m;
    }

    static Map<String, String> runtimeResources(boolean dev)
    {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("dev/atakreactive/takx/runtime/res/info.txt", "runtime resource\n");
        m.put("META-INF/services/dev.atakreactive.takx.runtime.spi.Extension",
            "# the default\ndev.atakreactive.takx.runtime.spi.DefaultExtension\n");
        // What the real runtime jar also holds, and a plugin must not bundle: OpenJFX under lib/, its notices.
        m.put("lib/javafx-base-21.0.5-linux.jar", "made up");
        m.put("META-INF/THIRD-PARTY-NOTICES", "made up\n");
        if (dev) m.put("dev/atakreactive/takx/runtime/devwait/index.html", "waiting page\n");
        return m;
    }

    static Manifest manifest(String... keyValues)
    {
        Manifest mf = new Manifest();
        mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        for (int i = 0; i < keyValues.length; i += 2) mf.getMainAttributes().putValue(keyValues[i], keyValues[i + 1]);
        return mf;
    }

    /** The stand-in bridge at {@code version}, compiled once per JVM. */
    static synchronized Path bridge(String version) throws IOException
    {
        String key = "bridge-" + version;
        if (!CACHE.containsKey(key)) {
            CACHE.put(key, build(key, bridgeSources(version), Map.of(), List.of(),
                manifest("Implementation-Version", version)));
        }
        return CACHE.get(key);
    }

    /** The stand-in runtime (release or dev build), compiled once per JVM. */
    static synchronized Path runtime(String version, boolean dev) throws IOException
    {
        String key = "runtime-" + version + (dev ? "-dev" : "");
        if (!CACHE.containsKey(key)) {
            CACHE.put(key, build(key, runtimeSources(dev), runtimeResources(dev), List.of(bridge(version)),
                manifest("Implementation-Version", version, "TAKX-Reactive-Build", dev ? "dev" : "release")));
        }
        return CACHE.get(key);
    }

    /** The synthetic platform jar: a made-up class, and the plugin annotations compiled from {@link #ANNOTATIONS}. */
    static void platform(Path jar, String madeUpEntry) throws IOException
    {
        Path classes = compile(Files.createTempDirectory(workDir(), "platform"), ANNOTATIONS, List.of());
        Map<String, String> extra = new LinkedHashMap<>();
        extra.put(madeUpEntry, "made up: " + madeUpEntry);
        jar(jar, classes, extra, null);
    }

    /** A jar from {@code sources} (compiled against {@code classpath}) and {@code resources}, with {@code manifest}. */
    static Path build(String name, Map<String, String> sources, Map<String, String> resources, List<Path> classpath,
        Manifest manifest) throws IOException
    {
        Path dir = Files.createTempDirectory(workDir(), name);
        Path classes = compile(dir.resolve("classes"), sources, classpath);
        return jar(dir.resolve(name + ".jar"), classes, resources, manifest);
    }

    private static Path workDir() throws IOException
    {
        return Files.createDirectories(Fixture.TESTKIT_DIR.toPath().resolveSibling("stubs"));
    }

    static Path compile(Path out, Map<String, String> sources, List<Path> classpath) throws IOException
    {
        Path src = out.resolveSibling(out.getFileName() + "-src");
        List<String> args = new ArrayList<>(List.of("--release", "17", "-proc:none", "-d", out.toString()));
        if (!classpath.isEmpty()) {
            args.add("-cp");
            args.add(classpath.stream().map(Path::toString).collect(Collectors.joining(java.io.File.pathSeparator)));
        }
        for (Map.Entry<String, String> e : sources.entrySet()) {
            Path f = Fixture.write(src.resolve(e.getKey()), e.getValue());
            args.add(f.toString());
        }
        Files.createDirectories(out);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        java.io.ByteArrayOutputStream log = new java.io.ByteArrayOutputStream();
        int rc = javac.run(null, log, log, args.toArray(new String[0]));
        if (rc != 0) throw new IllegalStateException("javac failed (" + rc + ") for " + sources.keySet() + ": " + log);
        return out;
    }

    static Path jar(Path jar, Path classes, Map<String, String> resources, Manifest manifest) throws IOException
    {
        Files.createDirectories(jar.getParent());
        try (OutputStream os = Files.newOutputStream(jar);
             JarOutputStream z = manifest == null ? new JarOutputStream(os) : new JarOutputStream(os, manifest)) {
            try (Stream<Path> walk = Files.walk(classes)) {
                for (Path p : (Iterable<Path>) walk.filter(Files::isRegularFile).sorted()::iterator) {
                    z.putNextEntry(new ZipEntry(classes.relativize(p).toString().replace('\\', '/')));
                    z.write(Files.readAllBytes(p));
                    z.closeEntry();
                }
            }
            for (Map.Entry<String, String> e : resources.entrySet()) {
                z.putNextEntry(new ZipEntry(e.getKey()));
                z.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
        return jar;
    }
}
