package dev.atakreactive.takx.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The rules {@link TakxPlugins#load} applies to a jar before it ever calls TAKX (#229). Pure, so they are tested
 * without TAKX.
 */
final class PluginJars
{
    /**
     * TAKX's module name for a jar: everything before the first {@code -<digit>} of its file name (the rule TAKX's
     * drag-and-drop import uses, {@code ^(?<base>.+?)-\d+(?:\.\d+)*.*}); a name without one is its whole name less
     * {@code .jar}. {@code @PluginDependency} matches by prefix of this name (#148).
     */
    private static final Pattern MODULE = Pattern.compile("^(?<base>.+?)-\\d+(?:\\.\\d+)*.*");

    /** The runtime's own jar names: TAKX's ({@code plugin.takx-reactive-runtime-<v>.jar}) and Maven's (#178). */
    static final String RUNTIME_MODULE = "plugin.takx-reactive-runtime";
    static final String RUNTIME_MAVEN_MODULE = "takx-runtime";
    /** The JavaFX host's jar names: TAKX's ({@code plugin.takx-reactive-javafx-<hv>.jar}) and Maven's (#301). */
    static final String HOST_MODULE = "plugin.takx-reactive-javafx";
    static final String HOST_MAVEN_MODULE = "takx-javafx";

    private PluginJars()
    {
    }

    /**
     * The unrelocated runtime's package, as a jar entry prefix: a jar with a class under it holds a takx-reactive
     * runtime that no plugin build relocated, a 0.1/0.2 shared runtime ({@code ReactiveRuntime} and the rest) or the
     * 0.3 runtime library, whatever the jar is called.
     *
     * <p>Joined at run time from parts on purpose (#371): this class is itself relocated into every plugin
     * ({@code takxr.<id>.runtime}, #303), and the relocator rewrites every string constant that names this package,
     * at a package boundary. A literal, a constant expression javac folds into one, or a name built from
     * {@code ReactiveRuntime.class} would become {@code takxr/<id>/runtime/} in the plugin's copy, and the check would
     * look for the plugin's own runtime instead of a foreign one. No class-file string holds the package, so the
     * relocator leaves it alone and its leftover scan doesn't see it. {@code scripts/check-local-consumer.sh} checks
     * this on a plugin built with the Gradle plugin.
     */
    static final String RUNTIME_PACKAGE = String.join("/", "dev", "atakreactive", "takx", "runtime") + "/";
    /** The JavaFX host's package, as a jar entry prefix (not relocated, but joined the same way for the same reason). */
    static final String HOST_PACKAGE = String.join("/", "dev", "atakreactive", "takx", "javafx") + "/";
    /** The runtime's main class, as a jar entry: the class a 0.1/0.2 runtime jar and the 0.3 library both hold. */
    static final String RUNTIME_MARKER = RUNTIME_PACKAGE + "ReactiveRuntime.class";
    /** The largest jar whose central directory is read for the marker; a bigger one is refused. */
    static final long MAX_JAR_BYTES = 1L << 30;
    private static final String VERSIONED = "META-INF/versions/";

    /** Why a takx-reactive runtime jar, found by name or by content, is never hot-loaded. */
    static final String RUNTIME_REASON = "since 0.3 every takx-reactive plugin bundles its own runtime; a 0.1/0.2 "
            + "shared runtime would bring a second OpenJFX beside the JavaFX host, and the 0.3 runtime library is not a "
            + "TAKX plugin. Rebuild the plugins that need it on takx-reactive 0.3 and remove it from plugins/ (#298)";
    /** Why the JavaFX host, found by name or by content, is never hot-loaded. */
    static final String HOST_REASON = "the host is installed with `takx-reactive install-runtime` and a TAKX restart, "
            + "never hot-loaded (#301, #307)";

    /**
     * Why {@code jar}'s content may not be loaded, or null: it must be a readable zip of at most {@link #MAX_JAR_BYTES}
     * without a class of the unrelocated runtime ({@link #RUNTIME_PACKAGE}) or of the JavaFX host
     * ({@link #HOST_PACKAGE}), multi-release copies included. Reads only the zip's central directory. A plugin built
     * for 0.3 carries its runtime relocated ({@code takxr/<id>/runtime/}) and never the host's classes, so it passes;
     * so does a 0.1/0.2 plugin, which carries only the bridge.
     */
    static String contentRefusal(Path jar)
    {
        try
        {
            if (Files.size(jar) > MAX_JAR_BYTES) return jar.getFileName() + " is larger than " + MAX_JAR_BYTES + " bytes";
            try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(jar.toFile()))
            {
                final java.util.Enumeration<? extends java.util.zip.ZipEntry> en = z.entries();
                while (en.hasMoreElements())
                {
                    final String name = en.nextElement().getName();
                    if (!name.endsWith(".class")) continue;
                    if (inPackage(name, RUNTIME_PACKAGE))
                    {
                        return jar.getFileName() + " holds an unrelocated takx-reactive runtime (" + name + "): "
                                + RUNTIME_REASON;
                    }
                    if (inPackage(name, HOST_PACKAGE))
                    {
                        return jar.getFileName() + " holds the takx-reactive JavaFX host (" + name + "): " + HOST_REASON;
                    }
                }
            }
            return null;
        } catch (IOException | RuntimeException e)
        {
            return jar.getFileName() + " isn't a readable jar: " + e.getMessage();
        }
    }

    /** Whether jar entry {@code name} is under {@code pkg}, at the root or in a {@code META-INF/versions/<n>/} tree. */
    static boolean inPackage(String name, String pkg)
    {
        if (name.startsWith(pkg)) return true;
        if (!name.startsWith(VERSIONED)) return false;
        final int slash = name.indexOf('/', VERSIONED.length());
        return slash > 0 && name.startsWith(pkg, slash + 1);
    }

    static String moduleName(String fileName)
    {
        final Matcher m = MODULE.matcher(fileName);
        if (m.matches()) return m.group("base");
        return fileName.endsWith(".jar") ? fileName.substring(0, fileName.length() - 4) : fileName;
    }

    /** True if TAKX could take one module for the other: equal, or one a prefix of the other (ignoring case). */
    static boolean ambiguous(String a, String b)
    {
        final String x = a.toLowerCase(Locale.ROOT);
        final String y = b.toLowerCase(Locale.ROOT);
        return x.startsWith(y) || y.startsWith(x);
    }

    static boolean isRuntimeJar(String fileName)
    {
        final String lower = fileName.toLowerCase(Locale.ROOT);
        final String module = moduleName(lower);
        return lower.startsWith(RUNTIME_MODULE) || module.startsWith(RUNTIME_MAVEN_MODULE);
    }

    /** The JavaFX host by either name: {@code plugin.takx-reactive-javafx*}, or Maven's {@code takx-javafx-<v>.jar}. */
    static boolean isHostJar(String fileName)
    {
        final String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.startsWith(HOST_MODULE) || moduleName(lower).equals(HOST_MAVEN_MODULE);
    }

    /**
     * Why {@code jar} may not be loaded, or null if it may: it must be a regular {@code .jar} file (not a symbolic
     * link) directly in {@code pluginsDir} (a real path), and not a takx-reactive runtime or the JavaFX host.
     */
    static String refusal(Path jar, Path pluginsDir)
    {
        if (jar == null) return "a null path";
        final Path name = jar.getFileName();
        if (name == null || !name.toString().endsWith(".jar")) return jar + " is not a .jar file";
        if (isRuntimeJar(name.toString()))
        {
            return name + " is a takx-reactive runtime jar: " + RUNTIME_REASON;
        }
        if (isHostJar(name.toString())) return name + " is the takx-reactive JavaFX host: " + HOST_REASON;
        if (Files.isSymbolicLink(jar)) return jar + " is a symbolic link";
        if (!Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS)) return jar + " is not a regular file";
        final Path real;
        try
        {
            real = jar.toRealPath();
        } catch (IOException e)
        {
            return jar + " can't be resolved: " + e.getMessage();
        }
        if (!pluginsDir.equals(real.getParent()))
        {
            return jar + " is not directly in TAKX's plugins folder (" + pluginsDir + ")";
        }
        if (!real.getFileName().equals(name)) return jar + " resolves to another name (" + real.getFileName() + ")";
        return null;
    }
}
