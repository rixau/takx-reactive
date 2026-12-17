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

    private PluginJars()
    {
    }

    /** The runtime's marker class, as a jar entry: any jar holding it is a copy of the runtime, whatever its name. */
    static final String RUNTIME_MARKER = ReactiveRuntime.class.getName().replace('.', '/') + ".class";
    /** The largest jar whose central directory is read for the marker; a bigger one is refused. */
    static final long MAX_JAR_BYTES = 1L << 30;

    /**
     * Why {@code jar}'s content may not be loaded, or null: it must be a readable zip of at most {@link #MAX_JAR_BYTES}
     * without {@link #RUNTIME_MARKER}. Reads only the zip's central directory.
     */
    static String contentRefusal(Path jar)
    {
        try
        {
            if (Files.size(jar) > MAX_JAR_BYTES) return jar.getFileName() + " is larger than " + MAX_JAR_BYTES + " bytes";
            try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(jar.toFile()))
            {
                if (z.getEntry(RUNTIME_MARKER) != null)
                {
                    return jar.getFileName() + " contains the takx-reactive runtime (" + RUNTIME_MARKER + "): the "
                            + "runtime is changed with `takx-reactive install-runtime` and a TAKX restart, never "
                            + "hot-loaded (#182)";
                }
            }
            return null;
        } catch (IOException | RuntimeException e)
        {
            return jar.getFileName() + " isn't a readable jar: " + e.getMessage();
        }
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

    /**
     * Why {@code jar} may not be loaded, or null if it may: it must be a regular {@code .jar} file (not a symbolic
     * link) directly in {@code pluginsDir} (a real path), and not a takx-reactive runtime.
     */
    static String refusal(Path jar, Path pluginsDir)
    {
        if (jar == null) return "a null path";
        final Path name = jar.getFileName();
        if (name == null || !name.toString().endsWith(".jar")) return jar + " is not a .jar file";
        if (isRuntimeJar(name.toString()))
        {
            return name + " is a takx-reactive runtime jar: the runtime is changed with `takx-reactive "
                    + "install-runtime` and a TAKX restart, never hot-loaded (#182)";
        }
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
