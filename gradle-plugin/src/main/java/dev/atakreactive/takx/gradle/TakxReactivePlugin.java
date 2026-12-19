package dev.atakreactive.takx.gradle;

import java.io.File;
import java.nio.file.Path;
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
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.component.ComponentIdentifier;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.file.Directory;
import org.gradle.api.file.FileCollection;
import org.gradle.api.plugins.BasePluginExtension;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.provider.Provider;
import org.gradle.api.provider.ProviderFactory;
import org.gradle.api.specs.Spec;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.Jar;
import org.gradle.api.tasks.compile.JavaCompile;

import groovy.json.JsonSlurper;

/**
 * {@code dev.atakreactive.takx-reactive}: builds a TAKX app plugin with a React UI on takx-reactive (#262, #152). The
 * build logic of the CLI's scaffold template ({@code takx-reactive.gradle}), with its layout as settings
 * ({@link TakxReactiveExtension}):
 * <ul>
 * <li>Compiles against TAKX's jars (never bundled), the takx-reactive runtime and the bridge (#303: both bundled into
 * the jar, relocated into the plugin's own package {@code takxr.<id>}, see {@link Relocator}; the dev runtime in a dev
 * jar). {@code takxReactive.version} must be 0.3.0 or later.</li>
 * <li>Builds {@code webDir} with npm into {@code webDist} and bundles it under {@code web/} in the jar.
 * {@code buildWeb = false} skips the web build, for builds without Node: {@code webDist} is used as it is.</li>
 * <li>Fails the jar without {@code webDist/index.html}, or when index.html loads root-absolute URLs
 * ({@code "/assets/..."}), which the runtime's asset server refuses behind its session token. Only a dev jar
 * ({@code -PtakxReactiveDevJar=true}, used by {@code takx-reactive dev}, whose page comes from Vite) skips that check
 * and the web build.</li>
 * <li>Stamps the manifest ({@code TAKX-Reactive-Model: bundled}, the runtime build, the JavaFX host API level the
 * runtime needs) and fails the jar if the runtime and bridge differ in version, a release jar holds the test hook,
 * anything still names their old packages, the plugin class lacks {@code @PluginDependency("plugin.takx-reactive-javafx")}
 * or keeps the old runtime's, or it bundles JavaFX, the JavaFX host, or any jar TAKX ships, whole or unpacked
 * ({@link JarChecks}, {@link TakxJarGuard}).</li>
 * </ul>
 */
public abstract class TakxReactivePlugin implements Plugin<Project>
{
    static final String PLUGIN_ID_PATTERN = "[a-z0-9._-]{1,64}";
    static final String GROUP = "takx-reactive";
    /** The runtime and bridge the jar bundles (#303). */
    static final String BUNDLE_CONFIGURATION = "takxReactiveBundle";

    @Inject
    protected abstract ArchiveOperations getArchiveOperations();

    private static String setting(Project project, String key)
    {
        Object v = project.findProperty(key);
        return v == null ? null : v.toString().trim();
    }

    private static boolean blank(String s)
    {
        return s == null || s.isEmpty();
    }

    static String markerPluginId(File marker)
    {
        Object parsed;
        try {
            parsed = new JsonSlurper().parse(marker, "UTF-8");
        } catch (RuntimeException e) {
            throw new GradleException(marker.getName() + " is not valid JSON: " + e.getMessage());
        }
        Object id = parsed instanceof Map ? ((Map<?, ?>) parsed).get("pluginId") : null;
        if (!(id instanceof String) || !((String) id).matches(PLUGIN_ID_PATTERN)) {
            throw new GradleException("takx-reactive.json: \"pluginId\" must match " + PLUGIN_ID_PATTERN + ", got " + id);
        }
        return (String) id;
    }

    /** {@code f} as the messages name it: relative to {@code base} where it can be ("web/dist", "../web"). */
    static String label(File base, File f)
    {
        Path rel;
        try {
            rel = base.toPath().toAbsolutePath().normalize().relativize(f.toPath().toAbsolutePath().normalize());
        } catch (IllegalArgumentException e) {
            return f.getAbsolutePath();
        }
        String s = rel.toString().replace('\\', '/');
        return s.isEmpty() ? "." : s;
    }

    @Override
    public void apply(Project project)
    {
        project.getPluginManager().apply(JavaPlugin.class);
        ProviderFactory providers = project.getProviders();
        File projectDir = project.getProjectDir();

        // ------------------------------------------------------------------------------------------------ Settings
        TakxReactiveExtension ext = project.getExtensions().create("takxReactive", TakxReactiveExtension.class);
        File marker = project.file("takx-reactive.json");
        boolean scaffold = marker.isFile();

        String pluginIdSetting = setting(project, "takxReactive.pluginId");
        if (!blank(pluginIdSetting)) ext.getPluginId().convention(pluginIdSetting);
        else ext.getPluginId().convention(providers.provider(() -> scaffold ? markerPluginId(marker) : null));
        Provider<String> pluginId = providers.provider(() -> {
            String v = ext.getPluginId().getOrNull();
            if (v == null) {
                throw new GradleException("takxReactive.pluginId is not set, and there is no takx-reactive.json in "
                    + projectDir + ". Set it in build.gradle (takxReactive { pluginId = 'com.example.app' }) or in "
                    + "gradle.properties (takxReactive.pluginId=com.example.app); it must match " + PLUGIN_ID_PATTERN + ".");
            }
            if (!v.matches(PLUGIN_ID_PATTERN)) {
                throw new GradleException("takxReactive.pluginId must match " + PLUGIN_ID_PATTERN + ", got " + v);
            }
            return v;
        });

        String versionSetting = setting(project, "takxReactive.version");
        ext.getVersion().convention(blank(versionSetting) ? PluginBuildInfo.VERSION : versionSetting);
        String packageSetting = setting(project, "takxReactive.javaPackage");
        if (!blank(packageSetting)) ext.getJavaPackage().convention(packageSetting);
        // The committed web-build switch.
        ext.getBuildWeb().convention(!"false".equals(setting(project, "takxReactive.buildWeb")));
        String webDirSetting = setting(project, "takxReactive.webDir");
        ext.getWebDir().convention(project.getLayout().getProjectDirectory().dir(blank(webDirSetting) ? "web" : webDirSetting));
        String webDistSetting = setting(project, "takxReactive.webDist");
        if (!blank(webDistSetting)) ext.getWebDist().convention(project.getLayout().getProjectDirectory().dir(webDistSetting));
        else ext.getWebDist().convention(ext.getWebDir().dir("dist"));
        // A TAKX jar list for the jar guard, for machines without a TAKX install (CI, or an author with access to it):
        // a path, relative to this project or absolute. The TAKX_JAR_LIST environment variable is used when unset.
        String listSetting = setting(project, "takxReactive.takxJarList");
        if (!blank(listSetting)) {
            ext.getTakxJarList().convention(project.getLayout().getProjectDirectory().file(listSetting));
        } else {
            ext.getTakxJarList().convention(project.getLayout().file(providers.environmentVariable("TAKX_JAR_LIST")
                .map(String::trim).filter(s -> !s.isEmpty()).map(s -> project.file(s))));
        }

        // A dev jar's page comes from the dev server, so it needs no bundle.
        boolean devJar = "true".equals(setting(project, "takxReactiveDevJar"));
        // `init --local`: dev.atakreactive from the local Maven repository (publishToMavenLocal in a takx-reactive
        // checkout).
        boolean useMavenLocal = "true".equals(setting(project, "takxReactive.mavenLocal"));
        // false: the build declares its repositories itself (settings-level repositories, a mirror).
        boolean addRepositories = !"false".equals(setting(project, "takxReactive.repositories"));
        // How the jar guard learns what TAKX ships: auto (the TAKX install's own jars, and the jar list if one is
        // given) or no-install (ignores the install, as on a machine without TAKX). Only for checking the guard itself.
        String guardSetting = setting(project, "takxReactive.takxJarGuard");
        String takxJarGuard = blank(guardSetting) ? "auto" : guardSetting;
        if (!takxJarGuard.equals("auto") && !takxJarGuard.equals("no-install")) {
            throw new GradleException("takxReactive.takxJarGuard must be auto or no-install, got " + takxJarGuard);
        }
        // Where a TAKX install is looked for after $TAKX_HOME. Only for tests of this plugin; leave it unset.
        String homeSetting = setting(project, "takxReactive.defaultTakxHome");
        String defaultHome = blank(homeSetting) ? TakxJars.DEFAULT_TAKX_HOME : homeSetting;

        // ---------------------------------------------------------------------------------------------- TAKX jars
        FileCollection takxJars = project.files(new TakxJars.Lookup(defaultHome));

        // ------------------------------------------------------------------------------------------- Dependencies
        if (addRepositories) {
            if (useMavenLocal) {
                project.getRepositories().mavenLocal(r -> r.content(c -> c.includeGroup("dev.atakreactive")));
                project.getRepositories().mavenCentral(r -> r.content(c -> c.excludeGroup("dev.atakreactive")));
            } else {
                project.getRepositories().mavenCentral();
            }
        }
        // The runtime and the bridge the jar bundles (#303): compiled against unrelocated, relocated into the jar. Not
        // transitive: the bundle is exactly these two. On the test classpath too, as the bridge was when it was an
        // implementation dependency.
        Configuration bundle = project.getConfigurations().create(BUNDLE_CONFIGURATION, c -> {
            c.setDescription("The takx-reactive runtime and bridge the plugin jar bundles, relocated.");
            c.setCanBeConsumed(false);
            c.setCanBeResolved(true);
            c.setTransitive(false);
        });
        String runtimeArtifact = Bundle.runtimeArtifact(devJar);
        Provider<String> takxReactiveVersion = ext.getVersion().map(Bundle::checkVersion);
        // Literal coordinates: scripts/check-release.sh (scaffold) checks that each one is published.
        String runtimeCoordinates = devJar ? "dev.atakreactive:takx-runtime-dev:" : "dev.atakreactive:takx-runtime:";
        project.getDependencies().addProvider(BUNDLE_CONFIGURATION, takxReactiveVersion.map(v -> "dev.atakreactive:takx-bridge:" + v));
        project.getDependencies().addProvider(BUNDLE_CONFIGURATION, takxReactiveVersion.map(v -> runtimeCoordinates + v));
        project.getConfigurations().getByName(JavaPlugin.COMPILE_ONLY_CONFIGURATION_NAME).extendsFrom(bundle);
        project.getConfigurations().getByName(JavaPlugin.TEST_IMPLEMENTATION_CONFIGURATION_NAME).extendsFrom(bundle);
        project.getDependencies().add(JavaPlugin.COMPILE_ONLY_CONFIGURATION_NAME, takxJars);
        for (String dep : TakxJars.SHIPPED_DEPENDENCIES) {
            project.getDependencies().add(JavaPlugin.COMPILE_ONLY_CONFIGURATION_NAME, dep);
        }

        project.getTasks().withType(JavaCompile.class).configureEach(c -> {
            // TAKX 5.8 runs on Java 17.
            c.getOptions().getRelease().set(17);
            // Annotation processors on the TAKX classpath break javac; TAKX indexes plugins with Jandex at runtime.
            c.getOptions().getCompilerArgs().add("-proc:none");
            c.getOptions().setEncoding("UTF-8");
        });

        // TakxReactiveBuildInfo: the plugin's version and id as compile-time constants.
        Provider<String> projectVersion = providers.provider(() -> project.getVersion().toString());
        TaskProvider<GenerateBuildInfo> generateBuildInfo = project.getTasks().register("generateTakxReactiveBuildInfo",
            GenerateBuildInfo.class, t -> {
                t.setGroup(GROUP);
                t.setDescription("Generates TakxReactiveBuildInfo (plugin version and id).");
                t.getPluginVersion().set(projectVersion);
                t.getPluginId().set(pluginId);
                t.getTakxReactiveVersion().set(ext.getVersion());
                t.getJavaPackage().set(scaffold ? providers.provider(() -> {
                    String v = ext.getJavaPackage().getOrNull();
                    if (blank(v)) {
                        throw new GradleException("takxReactive.javaPackage is not set in gradle.properties (the package "
                            + "of TakxReactiveBuildInfo).");
                    }
                    return v;
                }) : ext.getJavaPackage());
                t.getOutputDir().set(project.getLayout().getBuildDirectory().dir("generated/sources/takx-reactive/java"));
            });
        SourceSet main = project.getExtensions().getByType(SourceSetContainer.class)
            .getByName(SourceSet.MAIN_SOURCE_SET_NAME);
        main.getJava().srcDir(generateBuildInfo);

        // ---------------------------------------------------------------------------------------------- Web build
        Provider<Boolean> runWebBuild = ext.getBuildWeb().map(b -> b && !devJar);
        TaskProvider<WebTasks.WebInstall> webInstall = project.getTasks().register("webInstall", WebTasks.WebInstall.class, t -> {
            t.setGroup(GROUP);
            t.setDescription("Installs the web app's dependencies (npm ci) when its node_modules is missing.");
            t.getWebDir().set(ext.getWebDir());
            t.onlyIf("takxReactive.buildWeb is not false", new WebTasks.When(runWebBuild));
            t.onlyIf("node_modules is missing", new WebTasks.NoNodeModules(t.getWebDir()));
        });
        TaskProvider<WebTasks.WebBuild> webBuild = project.getTasks().register("webBuild", WebTasks.WebBuild.class, t -> {
            t.setGroup(GROUP);
            t.setDescription("Builds the web app into its dist (npm run build).");
            t.dependsOn(webInstall);
            t.getWebDir().set(ext.getWebDir());
            t.getWebDist().set(ext.getWebDist());
            t.onlyIf("takxReactive.buildWeb is not false", new WebTasks.When(runWebBuild));
            // Declared inputs and outputs: an unchanged web app is up to date.
            t.getWeb().from(ext.getWebDir().zip(ext.getWebDist(), (Directory web, Directory dist) -> {
                String distFromWeb = label(web.getAsFile(), dist.getAsFile());
                return web.getAsFileTree().matching(p -> {
                    p.exclude("node_modules/**");
                    if (!distFromWeb.startsWith("..")) p.exclude(distFromWeb + "/**");
                });
            }));
        });
        TaskProvider<WebTasks.CheckWebBundle> checkWebBundle = project.getTasks().register("checkWebBundle",
            WebTasks.CheckWebBundle.class, t -> {
                t.setGroup(GROUP);
                t.setDescription("Fails without index.html in the web bundle, or when it loads root-absolute URLs.");
                t.dependsOn(webBuild);
                t.getWebDist().set(ext.getWebDist());
                t.getBuildWeb().set(ext.getBuildWeb());
                t.getWebDirLabel().set(ext.getWebDir().map(d -> label(projectDir, d.getAsFile())));
                t.getWebDistLabel().set(ext.getWebDist().map(d -> label(projectDir, d.getAsFile())));
                t.getWebDistFromWebDir().set(ext.getWebDir().zip(ext.getWebDist(),
                    (Directory web, Directory dist) -> label(web.getAsFile(), dist.getAsFile())));
                t.onlyIf("not a dev jar (-PtakxReactiveDevJar=true)", new WebTasks.When(providers.provider(() -> !devJar)));
            });

        // ------------------------------------------------------------------- The plugin jar: plugin.<id>-<version>.jar
        project.getExtensions().getByType(BasePluginExtension.class).getArchivesName()
            .set(pluginId.map(id -> "plugin." + id));

        Configuration runtimeClasspath = project.getConfigurations()
            .getByName(JavaPlugin.RUNTIME_CLASSPATH_CONFIGURATION_NAME);
        Provider<List<Bundle.Part>> runtimeArtifacts = runtimeClasspath.getIncoming().getArtifacts()
            .getResolvedArtifacts().map(new Bundle.ToParts());
        Provider<List<Bundle.Part>> bundleArtifacts = bundle.getIncoming().getArtifacts().getResolvedArtifacts()
            .map(new Bundle.ToParts());
        FileCollection bundleJars = bundle.getIncoming().getFiles();
        FileCollection runtimeJar = bundle.getIncoming()
            .artifactView(v -> v.componentFilter(new IsModule(runtimeArtifact))).getFiles();
        ArchiveOperations archives = getArchiveOperations();
        JarChecks.Guard guard = new JarChecks.Guard(takxJars, ext.getTakxJarList(), takxJarGuard, defaultHome);

        project.getTasks().named(JavaPlugin.JAR_TASK_NAME, Jar.class, jar -> {
            jar.dependsOn(checkWebBundle);
            // The bridge (and any `implementation` dependency of the plugin), merged in: TAKX loads them from the
            // plugin's module.
            jar.from((Callable<List<Object>>) () -> runtimeClasspath.getFiles().stream()
                .map(f -> f.isDirectory() ? (Object) f : archives.zipTree(f)).collect(Collectors.toList()),
                spec -> spec.exclude("META-INF/**"));
            // The runtime and the bridge, relocated by JarContentsCheck once packed. Not the runtime's lib/ (OpenJFX, for
            // the 0.2 shared runtime: the JavaFX host has it) nor its META-INF, but its services files, which move with
            // their classes.
            jar.from((Callable<List<Object>>) () -> bundleJars.getFiles().stream()
                .map(f -> (Object) archives.zipTree(f)).collect(Collectors.toList()),
                spec -> spec.exclude("META-INF/**", "lib/**"));
            jar.from((Callable<List<Object>>) () -> bundleJars.getFiles().stream()
                .map(f -> (Object) archives.zipTree(f)).collect(Collectors.toList()),
                spec -> spec.include("META-INF/services/**"));
            // The web bundle: a declared input of the jar wherever it lies.
            jar.into("web", spec -> spec.from(ext.getWebDist()));
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("Implementation-Title", pluginId);
            attributes.put("Implementation-Version", projectVersion);
            attributes.put("TAKX-Reactive-Version", ext.getVersion());
            // The 0.3 model (#298): the runtime is in this jar, relocated into this package; TAKX needs the JavaFX host
            // at this API level or later (the runtime's own TAKX-Reactive-JavaFX-Api, else 1).
            attributes.put("TAKX-Reactive-Model", "bundled");
            attributes.put("TAKX-Reactive-Runtime-Build", devJar ? "dev" : "release");
            attributes.put("TAKX-Reactive-Package", pluginId.map(Relocator::targetPackage));
            attributes.put(Bundle.JAVAFX_API, runtimeJar.getElements().map(files -> {
                if (files.size() != 1) return String.valueOf(Bundle.DEFAULT_JAVAFX_API); // BundleCheck reports it
                return Bundle.javaFxApi(files.iterator().next().getAsFile());
            }));
            jar.getManifest().attributes(attributes);
            // The guard's settings and sources: a jar built before they changed is checked again.
            jar.getInputs().property("takxJarGuard", takxJarGuard);
            jar.getInputs().property("takxJarList", ext.getTakxJarList()
                .map(f -> f.getAsFile().getAbsolutePath()).orElse(""));
            jar.getInputs().property("takxInstall", providers.environmentVariable("TAKX_HOME").orElse("")
                .map(home -> TakxJarGuard.homes(takxJarGuard, home, defaultHome).stream().map(File::getPath)
                    .collect(Collectors.joining(File.pathSeparator))));
            jar.getInputs().files(providers.provider(() -> {
                List<File> files = new ArrayList<>();
                File list = ext.getTakxJarList().isPresent() ? ext.getTakxJarList().get().getAsFile() : null;
                if (list != null && list.isFile()) files.add(list);
                return files;
            })).withPropertyName("takxJarListContent").withPathSensitivity(PathSensitivity.NONE);
            jar.getInputs().property("takxReactiveDevJar", devJar);
            // doFirst prepends: the classpath check runs first, then the bundle check.
            jar.doFirst(new JarChecks.BundleCheck(bundleArtifacts, ext.getVersion(), devJar));
            jar.doFirst(new JarChecks.RuntimeClasspathCheck(guard, runtimeClasspath, runtimeArtifacts));
            jar.doLast(new JarChecks.JarContentsCheck(guard, main.getOutput(), pluginId, devJar));
        });
    }

    /** A dev.atakreactive module, by name. */
    static final class IsModule implements Spec<ComponentIdentifier>
    {
        private final String module;

        IsModule(String module)
        {
            this.module = module;
        }

        @Override
        public boolean isSatisfiedBy(ComponentIdentifier id)
        {
            return module.equals(Bundle.moduleName(id));
        }
    }
}
