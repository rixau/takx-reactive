package dev.atakreactive.takx.gradle;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;

import javax.inject.Inject;

import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.Jar;

/**
 * {@code dev.atakreactive.takx-reactive.in-repo} (#309): the takx-reactive Gradle plugin's bundling for a plugin built
 * inside this repo's own build, the example. It bundles the runtime and the bridge into a jar task and relocates them
 * into {@code takxr.<plugin id>}, with the published plugin's own code ({@link Relocator}, {@link JarChecks},
 * {@link Bundle}): the same relocation, the same manifest stamps and the same checks (one runtime and one bridge of one
 * version, no test hook in a release jar, nothing left naming the old packages, the plugin class's
 * {@code @PluginDependency("plugin.takx-reactive-javafx")}, no JavaFX, host or TAKX jars inside). What differs is where
 * the runtime and the bridge come from: this build's jars ({@code :runtime}, {@code :lib}), passed in, instead of
 * Maven coordinates. The web build, the TAKX compile jars and the jar's name stay the in-repo project's own.
 *
 * <pre>
 * plugins { id 'dev.atakreactive.takx-reactive.in-repo' }
 * takxReactiveInRepo.bundle(tasks.named('jar'), pluginId: 'takx-reactive-example', devJar: false,
 *     runtime: project(':runtime').tasks.named('jar'), bridge: project(':lib').tasks.named('jar'),
 *     version: '0.3.0', takxJars: rootProject.takxJars, takxJarList: file('...'))
 * </pre>
 */
public abstract class InRepoBundlePlugin implements Plugin<Project>
{
    @Override
    public void apply(Project project)
    {
        project.getPluginManager().apply(JavaPlugin.class);
        project.getExtensions().create("takxReactiveInRepo", Extension.class, project);
    }

    /** {@code takxReactiveInRepo}: {@link #bundle}. */
    public abstract static class Extension
    {
        private final Project project;

        @Inject
        public Extension(Project project)
        {
            this.project = project;
        }

        @Inject
        protected abstract ArchiveOperations getArchiveOperations();

        private static Object required(Map<String, ?> args, String key)
        {
            Object v = args.get(key);
            if (v == null) throw new GradleException("takxReactiveInRepo.bundle: " + key + " is required");
            return v;
        }

        /**
         * Bundles {@code runtime} and {@code bridge} (anything {@code files()} takes: a jar task, a file) into
         * {@code jar}, relocated into {@code takxr.<pluginId>}, and checks the jar as the Gradle plugin does.
         * Arguments: {@code pluginId}, {@code devJar} (true: {@code runtime} is the dev runtime and the jar may hold
         * the test hook), {@code runtime}, {@code bridge}, {@code version} (the takx-reactive version both must be),
         * {@code takxJars} (TAKX's compile jars, for the jar guard), {@code takxJarList} (optional: the TAKX jar
         * list, used when it is a file).
         */
        public void bundle(Map<String, ?> args, TaskProvider<Jar> jar)
        {
            String pluginId = required(args, "pluginId").toString();
            if (!pluginId.matches(TakxReactivePlugin.PLUGIN_ID_PATTERN)) {
                throw new GradleException("takxReactiveInRepo.bundle: pluginId must match "
                    + TakxReactivePlugin.PLUGIN_ID_PATTERN + ", got " + pluginId);
            }
            boolean devJar = Boolean.TRUE.equals(args.get("devJar"));
            String version = Bundle.checkVersion(required(args, "version").toString());
            FileCollection runtime = project.files(required(args, "runtime"));
            FileCollection bridge = project.files(required(args, "bridge"));
            FileCollection takxJars = project.files(required(args, "takxJars"));
            RegularFileProperty takxJarList = project.getObjects().fileProperty();
            Object list = args.get("takxJarList");
            if (list != null && project.file(list).isFile()) takxJarList.set(project.file(list));
            String runtimeName = Bundle.runtimeArtifact(devJar);
            ArchiveOperations archives = getArchiveOperations();
            FileCollection bundleJars = runtime.plus(bridge);
            // What BundleCheck resolves from Maven in the published plugin: here the two jars, named as their
            // artifacts, with the version their manifests say.
            Provider<List<Bundle.Part>> parts = project.getProviders().provider(() -> {
                List<Bundle.Part> p = new ArrayList<>();
                for (File f : runtime.getFiles()) p.add(new Bundle.Part(runtimeName, f, null, f.getName()));
                for (File f : bridge.getFiles()) p.add(new Bundle.Part(Bundle.BRIDGE, f, null, f.getName()));
                return p;
            });
            SourceSet main = project.getExtensions().getByType(SourceSetContainer.class)
                .getByName(SourceSet.MAIN_SOURCE_SET_NAME);
            JarChecks.Guard guard = new JarChecks.Guard(takxJars, takxJarList, "auto", TakxJars.DEFAULT_TAKX_HOME);

            jar.configure(j -> {
                j.getInputs().files(bundleJars).withPropertyName("takxReactiveBundle");
                j.getInputs().property("takxReactiveDevJar", devJar);
                // As TakxReactivePlugin packs them: the classes and resources, not their META-INF or the 0.2 runtime's
                // lib/, but their services files, which move with their classes.
                j.from((Callable<List<Object>>) () -> bundleJars.getFiles().stream()
                    .map(f -> (Object) archives.zipTree(f)).collect(Collectors.toList()),
                    spec -> spec.exclude("META-INF/**", "lib/**"));
                j.from((Callable<List<Object>>) () -> bundleJars.getFiles().stream()
                    .map(f -> (Object) archives.zipTree(f)).collect(Collectors.toList()),
                    spec -> spec.include("META-INF/services/**"));
                Map<String, Object> attributes = new LinkedHashMap<>();
                attributes.put("TAKX-Reactive-Version", version);
                attributes.put("TAKX-Reactive-Model", "bundled");
                attributes.put("TAKX-Reactive-Runtime-Build", devJar ? "dev" : "release");
                attributes.put("TAKX-Reactive-Package", Relocator.targetPackage(pluginId));
                attributes.put(Bundle.JAVAFX_API, runtime.getElements().map(files -> files.size() != 1
                    ? String.valueOf(Bundle.DEFAULT_JAVAFX_API) : Bundle.javaFxApi(files.iterator().next().getAsFile())));
                j.getManifest().attributes(attributes);
                j.doFirst(new JarChecks.BundleCheck(parts, project.getProviders().provider(() -> version), devJar));
                j.doLast(new JarChecks.JarContentsCheck(guard, main.getOutput(),
                    project.getProviders().provider(() -> pluginId), devJar));
            });
        }
    }
}
