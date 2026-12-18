package dev.atakreactive.takx.gradle;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;

/**
 * The TAKX plugin classes in a plugin jar and the {@code @PluginDependency} values each declares (#303): in the
 * bundled model a plugin needs the JavaFX host ({@code plugin.takx-reactive-javafx}) and never the old shared runtime
 * ({@code plugin.takx-reactive-runtime}), which a 0.3 plugin carries itself. Read with ASM from the class files, so no
 * TAKX class is loaded.
 */
final class PluginDependencies
{
    static final String HOST = "plugin.takx-reactive-javafx";
    static final String OLD_RUNTIME = "plugin.takx-reactive-runtime";
    private static final String ANNOTATIONS = "gov/takx/api/plugin/annotations/";
    private static final String DEPENDENCY = "L" + ANNOTATIONS + "PluginDependency;";
    private static final String DEPENDENCIES = "L" + ANNOTATIONS + "PluginDependencies;";
    /** The annotations that make a class a TAKX plugin. */
    private static final List<String> PLUGIN_KINDS = List.of("AppPlugin", "ConnectionPlugin", "DevicePlugin", "ImportExportPlugin");

    private PluginDependencies()
    {
    }

    /** A class's plugin annotation (null if none) and its {@code @PluginDependency} values. */
    static final class Declared
    {
        String kind;
        final List<String> dependencies = new ArrayList<>();
    }

    /** Every class of {@code jar} with a plugin annotation or a {@code @PluginDependency}: entry name to what it declares. */
    static Map<String, Declared> read(File jar)
    {
        Map<String, Declared> found = new LinkedHashMap<>();
        try (ZipFile z = new ZipFile(jar)) {
            Enumeration<? extends ZipEntry> entries = z.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                if (e.isDirectory() || !e.getName().endsWith(".class") || e.getName().startsWith("web/")) continue;
                byte[] b;
                try (InputStream in = z.getInputStream(e)) {
                    b = in.readAllBytes();
                }
                if (!new String(b, StandardCharsets.ISO_8859_1).contains(ANNOTATIONS)) continue;
                Declared d = declared(e.getName(), b);
                if (d.kind != null || !d.dependencies.isEmpty()) found.put(e.getName(), d);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + jar, e);
        }
        return found;
    }

    static Declared declared(String entry, byte[] b)
    {
        Declared d = new Declared();
        ClassReader reader;
        try {
            reader = new ClassReader(b);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(entry + " is not a class file ASM can read (" + e + ")", e);
        }
        reader.accept(new ClassVisitor(Opcodes.ASM9)
        {
            @Override
            public AnnotationVisitor visitAnnotation(String descriptor, boolean visible)
            {
                if (DEPENDENCY.equals(descriptor)) return value(d);
                if (DEPENDENCIES.equals(descriptor)) {
                    // @Repeatable's container: value = {@PluginDependency(...), ...}
                    return new AnnotationVisitor(Opcodes.ASM9)
                    {
                        @Override
                        public AnnotationVisitor visitArray(String name)
                        {
                            return new AnnotationVisitor(Opcodes.ASM9)
                            {
                                @Override
                                public AnnotationVisitor visitAnnotation(String n, String desc)
                                {
                                    return DEPENDENCY.equals(desc) ? value(d) : null;
                                }
                            };
                        }
                    };
                }
                for (String k : PLUGIN_KINDS) {
                    if (descriptor.equals("L" + ANNOTATIONS + k + ";")) d.kind = k;
                }
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return d;
    }

    private static AnnotationVisitor value(Declared d)
    {
        return new AnnotationVisitor(Opcodes.ASM9)
        {
            @Override
            public void visit(String name, Object value)
            {
                if ("value".equals(name) && value instanceof String) d.dependencies.add((String) value);
            }
        };
    }

    /** What is wrong with the jar's plugin classes, for the jar task's message; empty when nothing is. */
    static List<String> problems(Map<String, Declared> declared)
    {
        List<String> problems = new ArrayList<>();
        List<String> plugins = new ArrayList<>();
        declared.forEach((entry, d) -> {
            String cls = entry.substring(0, entry.length() - ".class".length()).replace('/', '.');
            for (String dep : d.dependencies) {
                if (dep.startsWith(OLD_RUNTIME)) {
                    problems.add(cls + " has @PluginDependency(\"" + dep + "\"): a 0.3 plugin bundles its own runtime, "
                        + "so it depends on the JavaFX host instead, @PluginDependency(\"" + HOST + "\")");
                }
            }
            if (d.kind == null) return;
            plugins.add(cls);
            if (!d.dependencies.contains(HOST)) {
                problems.add(cls + " (@" + d.kind + ") lacks @PluginDependency(\"" + HOST + "\"): without it the "
                    + "plugin's module sees neither JavaFX nor the host, and its panels cannot start");
            }
        });
        if (plugins.isEmpty()) {
            problems.add("no TAKX plugin class (@AppPlugin, @ConnectionPlugin, @DevicePlugin or @ImportExportPlugin) with "
                + "@PluginDependency(\"" + HOST + "\")");
        }
        return problems;
    }
}
