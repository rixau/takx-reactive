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
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.bundling.Jar;

/**
 * The plugin jar's checks, as the jar task's first and last actions: before packing, TAKX's own jars on the runtime
 * classpath, the runtime and bridge as ordinary dependencies, and the runtime and bridge to bundle (#303: one of each,
 * one version, the right build); after packing, the runtime and bridge relocated into the plugin's own package
 * ({@link Relocator}), then, in the packed jar: both there, no test hook in a release jar, nothing left naming their
 * old packages, the plugin class's {@code @PluginDependency}, and nothing of JavaFX, the JavaFX host or TAKX inside. A
 * failing jar is deleted. Plain fields only, so the configuration cache can store them.
 */
final class JarChecks
{
    static final String BRIDGE_CLASS = "bridge/TakxBridge.class";
    static final String RUNTIME_CLASS = "runtime/ReactiveRuntime.class";
    /** The dev runtime's panel test hook (#150) and its dialogs (#228): never in a release jar. */
    static final String TEST_HOOK = "runtime/PanelTestHook";
    /**
     * JavaFX (the host owns the one copy), the host's own classes, and the runtime or bridge unrelocated (a 0.2-style
     * jar), unpacked.
     */
    private static final Pattern FX_HOST_OR_RUNTIME = Pattern.compile(
        "(javafx|com/sun/javafx|com/sun/(glass|prism|webkit|scenario|marlin|pisces|openpisces|media)"
            + "|dev/atakreactive/takx/(javafx|runtime))/.*");
    /** The same, nested whole: OpenJFX's jars, the host's, and the runtime's. */
    private static final Pattern FX_HOST_OR_RUNTIME_JAR = Pattern.compile(
        "(.*/)?(javafx-[^/]*|plugin\\.takx-reactive-(javafx|runtime)[^/]*|takx-(javafx|runtime)[^/]*)\\.jar");

    private JarChecks()
    {
    }

    /**
     * Runs a check before packing; when it fails, removes the jar an earlier build left, so build/libs never holds a
     * jar that the current build refuses.
     */
    static void failRemovingTheJar(Task task, Runnable check)
    {
        try {
            check.run();
        } catch (RuntimeException e) {
            ((Jar) task).getArchiveFile().get().getAsFile().delete();
            throw e;
        }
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

    /**
     * Before packing: a TAKX jar as a dependency is named directly, and so are the runtime, the bridge and the JavaFX
     * host as ordinary dependencies (the plugin bundles the first two itself, relocated; TAKX loads the host).
     */
    static final class RuntimeClasspathCheck implements Action<Task>
    {
        private final Guard guard;
        private final FileCollection runtimeClasspath;
        private final Provider<List<Bundle.Part>> runtimeArtifacts;

        RuntimeClasspathCheck(Guard guard, FileCollection runtimeClasspath,
            Provider<List<Bundle.Part>> runtimeArtifacts)
        {
            this.guard = guard;
            this.runtimeClasspath = runtimeClasspath;
            this.runtimeArtifacts = runtimeArtifacts;
        }

        @Override
        public void execute(Task task)
        {
            failRemovingTheJar(task, () -> check(task));
        }

        private void check(Task task)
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
            List<String> ours = new ArrayList<>();
            for (Bundle.Part a : runtimeArtifacts.get()) {
                String module = a.name;
                if (Bundle.BRIDGE.equals(module) || Bundle.RUNTIME.equals(module) || Bundle.RUNTIME_DEV.equals(module)
                    || Bundle.HOST.equals(module)) {
                    ours.add(Bundle.GROUP + ":" + module);
                }
            }
            if (!ours.isEmpty()) {
                throw new GradleException(ours + " on the runtime classpath (an implementation or runtimeOnly dependency): "
                    + "the takx-reactive Gradle plugin bundles the runtime and the bridge itself, relocated into the "
                    + "plugin's own package, and the JavaFX host is installed in TAKX, never bundled. Remove the dependency; "
                    + "takxReactive.version picks the runtime and the bridge.");
            }
        }
    }

    /** Before packing: the runtime and bridge to bundle, resolved and checked ({@link Bundle.Resolved}). */
    static final class BundleCheck implements Action<Task>
    {
        private final Provider<List<Bundle.Part>> bundleArtifacts;
        private final Provider<String> version;
        private final boolean devJar;

        BundleCheck(Provider<List<Bundle.Part>> bundleArtifacts, Provider<String> version, boolean devJar)
        {
            this.bundleArtifacts = bundleArtifacts;
            this.version = version;
            this.devJar = devJar;
        }

        @Override
        public void execute(Task task)
        {
            failRemovingTheJar(task, () -> check(task));
        }

        private void check(Task task)
        {
            Bundle.Resolved r = Bundle.Resolved.of(bundleArtifacts.get(), devJar, version.get());
            Bundle.checkRuntimeBuild(r.runtime.file, devJar);
            task.getLogger().info("takx-reactive: bundling " + r.runtime.name + " and " + r.bridge.name + " " + r.runtime.version);
        }
    }

    /** After packing: relocates the runtime and bridge in the jar, then checks the packed jar. */
    static final class JarContentsCheck implements Action<Task>
    {
        private final Guard guard;
        private final FileCollection ownOutput;
        private final Provider<String> pluginId;
        private final boolean devJar;

        JarContentsCheck(Guard guard, FileCollection ownOutput, Provider<String> pluginId, boolean devJar)
        {
            this.guard = guard;
            this.ownOutput = ownOutput;
            this.pluginId = pluginId;
            this.devJar = devJar;
        }

        @Override
        public void execute(Task task)
        {
            File jarFile = ((Jar) task).getArchiveFile().get().getAsFile();
            Relocator relocator = new Relocator(pluginId.get());
            String target = relocator.targetPackage.replace('.', '/') + "/";
            try {
                Relocator.Result r = relocator.relocate(jarFile);
                task.getLogger().lifecycle("takx-reactive: runtime and bridge relocated into " + relocator.targetPackage
                    + " (" + r.entriesMoved + " entries moved, " + r.classesRewritten + " classes rewritten)");
            } catch (RuntimeException e) {
                jarFile.delete();
                throw new GradleException(jarFile.getName() + ": " + e.getMessage(), e);
            }
            List<String> names = TakxJarGuard.zipEntries(jarFile);
            List<String> problems = new ArrayList<>();
            if (!names.contains(target + RUNTIME_CLASS)) problems.add("the runtime is not bundled (no " + target + RUNTIME_CLASS + ")");
            if (!names.contains(target + BRIDGE_CLASS)) problems.add("the bridge is not bundled (no " + target + BRIDGE_CLASS + ")");
            if (!devJar) {
                List<String> hook = names.stream().filter(n -> n.startsWith(target + TEST_HOOK)).collect(Collectors.toList());
                if (!hook.isEmpty()) {
                    problems.add("a release jar contains the panel test hook " + hook + ": only a dev jar "
                        + "(-PtakxReactiveDevJar=true, the dev runtime) may");
                }
            }
            // Nested zips go through temp files under build/tmp/<task>, wherever the jar is written (#336).
            Relocator.Scanned scanned = Relocator.scan(jarFile, task.getTemporaryDir().toPath());
            if (scanned.tempDir != null) {
                task.getLogger().info("takx-reactive: the leftover scan read nested zips through " + scanned.tempDir + " (removed)");
            }
            for (String z : scanned.unloadable) {
                task.getLogger().lifecycle("takx-reactive: " + z + " not checked for the runtime's or the bridge's package: "
                    + "every entry header in it is encrypted, compressed with a method java.util.zip can't read (Deflate64, "
                    + "say) or holds no data, so no java.util.zip reader, class loaders included, reads a byte from it "
                    + "(a guard against accidental leftovers, not code hidden on purpose)");
            }
            List<String> left = scanned.found;
            if (!left.isEmpty()) {
                problems.add(left.size() + " entries still name the runtime's or the bridge's own package after relocation, "
                    + "or cannot be checked for it "
                    + "(the plugin would reach another copy, or none; " + Relocator.UNLOADABLE_RULE + "): "
                    + left.subList(0, Math.min(5, left.size())));
            }
            problems.addAll(PluginDependencies.problems(PluginDependencies.read(jarFile)));
            // Explicit: JavaFX, the JavaFX host and an unrelocated runtime, whole or unpacked.
            List<String> bundled = names.stream()
                .filter(n -> FX_HOST_OR_RUNTIME.matcher(n).matches() || FX_HOST_OR_RUNTIME_JAR.matcher(n).matches())
                .collect(Collectors.toCollection(ArrayList::new));
            // Derived from TAKX (the install, the jar list, the compile jars): its jars, nested whole, and their
            // entries, unpacked. The plugin's own classes and resources, and the relocated runtime and bridge, may
            // share a name with something in a TAKX jar.
            TakxJarGuard g = guard.get();
            Set<String> own = new HashSet<>();
            for (File dir : ownOutput.getFiles()) {
                if (!dir.isDirectory()) continue;
                Path root = dir.toPath();
                try (Stream<Path> walk = Files.walk(root)) {
                    walk.filter(Files::isRegularFile)
                        .forEach(p -> own.add(relocator.mapPath(root.relativize(p).toString().replace('\\', '/'))));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            // A nested TAKX jar counts wherever it came from, the plugin's own resources included.
            for (String n : names) {
                if (n.endsWith(".jar") && g.names.contains(n.substring(n.lastIndexOf('/') + 1))) bundled.add(n);
            }
            bundled.addAll(g.match(names.stream()
                .filter(n -> !own.contains(n) && !n.startsWith("web/") && !n.startsWith(target))
                .collect(Collectors.toCollection(LinkedHashSet::new))));
            if (!bundled.isEmpty()) {
                problems.add("it bundles JavaFX, the JavaFX host, an unrelocated runtime or TAKX jars or classes ("
                    + bundled.size() + " entries): " + bundled.subList(0, Math.min(5, bundled.size())));
            }
            if (!problems.isEmpty()) {
                jarFile.delete();
                throw new GradleException(jarFile.getName() + ": " + String.join("; ", problems));
            }
        }
    }
}
