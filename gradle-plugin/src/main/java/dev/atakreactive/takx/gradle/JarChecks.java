package dev.atakreactive.takx.gradle;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.gradle.api.Action;
import org.gradle.api.GradleException;
import org.gradle.api.Task;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.bundling.Jar;

/**
 * The plugin jar's checks, as the jar task's first and last actions: TAKX's own jars on the runtime classpath (before
 * packing), and, in the packed jar, the bridge merged in and nothing of JavaFX, the runtime or TAKX inside. A failing
 * jar is deleted. Plain fields only, so the configuration cache can store them.
 */
final class JarChecks
{
    static final String BRIDGE_CLASS = "dev/atakreactive/takx/bridge/TakxBridge.class";
    private static final Pattern FX_OR_RUNTIME = Pattern.compile(
        "(javafx|com/sun/javafx|com/sun/(glass|prism|webkit|scenario|marlin|pisces|openpisces|media)|dev/atakreactive/takx/runtime)/.*");
    private static final Pattern FX_JAR = Pattern.compile("(.*/)?javafx-[^/]*\\.jar");

    private JarChecks()
    {
    }

    /** What the guard reads; the resolved guard is kept for the run's two actions. */
    static final class Guard
    {
        final FileCollection takxJars;
        final RegularFileProperty takxJarList;
        final String mode;
        final String defaultHome;
        private transient TakxJarGuard resolved;

        Guard(FileCollection takxJars, RegularFileProperty takxJarList, String mode, String defaultHome)
        {
            this.takxJars = takxJars;
            this.takxJarList = takxJarList;
            this.mode = mode;
            this.defaultHome = defaultHome;
        }

        synchronized TakxJarGuard get()
        {
            if (resolved == null) {
                File list = takxJarList.isPresent() ? takxJarList.get().getAsFile() : null;
                resolved = TakxJarGuard.resolve(takxJars, list, mode, System.getenv("TAKX_HOME"), defaultHome);
            }
            return resolved;
        }
    }

    /** Before packing: a TAKX jar as a dependency is named directly. */
    static final class RuntimeClasspathCheck implements Action<Task>
    {
        private final Guard guard;
        private final FileCollection runtimeClasspath;

        RuntimeClasspathCheck(Guard guard, FileCollection runtimeClasspath)
        {
            this.guard = guard;
            this.runtimeClasspath = runtimeClasspath;
        }

        @Override
        public void execute(Task task)
        {
            TakxJarGuard g = guard.get();
            task.getLogger().lifecycle("TAKX jar guard: " + g.source);
            if (g.warning != null) task.getLogger().warn(g.warning);
            List<String> bad = new ArrayList<>();
            for (File f : runtimeClasspath.getFiles()) {
                if (!f.isFile()) continue;
                File c;
                try {
                    c = f.getCanonicalFile();
                } catch (IOException e) {
                    c = f.getAbsoluteFile();
                }
                if (g.files.contains(c) || g.names.contains(f.getName())) bad.add(f.getName());
            }
            if (!bad.isEmpty()) {
                throw new GradleException("TAKX's own jars are on the runtime classpath, so they would be merged into the "
                    + "plugin jar: " + bad + ". TAKX provides them; depend on them with compileOnly.");
            }
        }
    }

    /** After packing: the packed jar's contents. */
    static final class JarContentsCheck implements Action<Task>
    {
        private final Guard guard;
        private final FileCollection ownOutput;
        private final FileCollection bridgeJars;

        JarContentsCheck(Guard guard, FileCollection ownOutput, FileCollection bridgeJars)
        {
            this.guard = guard;
            this.ownOutput = ownOutput;
            this.bridgeJars = bridgeJars;
        }

        @Override
        public void execute(Task task)
        {
            File jarFile = ((Jar) task).getArchiveFile().get().getAsFile();
            List<String> names = TakxJarGuard.zipEntries(jarFile);
            List<String> problems = new ArrayList<>();
            if (!names.contains(BRIDGE_CLASS)) problems.add("the bridge is not merged in");
            // Explicit: JavaFX (the runtime owns the one copy) and the runtime itself, whole or unpacked.
            List<String> bundled = names.stream()
                .filter(n -> FX_OR_RUNTIME.matcher(n).matches() || FX_JAR.matcher(n).matches())
                .collect(Collectors.toCollection(ArrayList::new));
            // Derived from TAKX (the install, the jar list, the compile jars): its jars, nested whole, and their
            // entries, unpacked.
            TakxJarGuard g = guard.get();
            Set<String> own = new HashSet<>();
            for (File dir : ownOutput.getFiles()) {
                if (!dir.isDirectory()) continue;
                Path root = dir.toPath();
                try (Stream<Path> walk = Files.walk(root)) {
                    walk.filter(Files::isRegularFile).forEach(p -> own.add(root.relativize(p).toString().replace('\\', '/')));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            for (File b : bridgeJars.getFiles()) own.addAll(TakxJarGuard.zipEntries(b));
            // A nested TAKX jar counts wherever it came from, the plugin's own resources included.
            for (String n : names) {
                if (n.endsWith(".jar") && g.names.contains(n.substring(n.lastIndexOf('/') + 1))) bundled.add(n);
            }
            bundled.addAll(g.match(names.stream().filter(n -> !own.contains(n) && !n.startsWith("web/"))
                .collect(Collectors.toCollection(LinkedHashSet::new))));
            if (!bundled.isEmpty()) {
                problems.add("it bundles JavaFX, the runtime or TAKX jars or classes (" + bundled.size() + " entries): "
                    + bundled.subList(0, Math.min(5, bundled.size())));
            }
            if (!problems.isEmpty()) {
                jarFile.delete();
                throw new GradleException(jarFile.getName() + ": " + String.join("; ", problems));
            }
        }
    }
}
