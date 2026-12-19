package dev.atakreactive.takx.gradle;

import java.io.File;
import java.util.List;

import org.gradle.api.Task;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ProviderFactory;

/**
 * Package-private, not part of the plugin's API: the entry points this repo's own example build calls (#309, through
 * Groovy's dynamic dispatch, which reaches package-private members), so the example plugin is
 * bundled, relocated and checked by exactly the code that does it for every plugin built with
 * {@code dev.atakreactive.takx-reactive}, with the runtime and bridge jars of the same build in place of Maven
 * coordinates. {@code example/build.gradle} loads this jar in its own class loader when its jar task runs, so nothing
 * is resolved while the build is configured. Each method does what {@link TakxReactivePlugin} attaches to {@code jar}.
 */
final class InRepoBundle
{
    private InRepoBundle()
    {
    }

    /** {@code takxr.<plugin id, [.-] to _>}: the package the runtime and the bridge move to. */
    static String targetPackage(String pluginId)
    {
        return Relocator.targetPackage(pluginId);
    }

    /** The runtime jar's {@code TAKX-Reactive-JavaFX-Api} (the lowest JavaFX host API level it needs), else 1. */
    static String javaFxApi(File runtimeJar)
    {
        return Bundle.javaFxApi(runtimeJar);
    }

    /**
     * Before packing ({@link JarChecks.BundleCheck}): one runtime (the dev build for a dev jar) and one bridge, both
     * {@code version}, and the runtime's own build stamp matching. Removes an earlier jar when it fails.
     */
    static void checkBundle(Task task, File runtimeJar, File bridgeJar, boolean devJar, String version)
    {
        Bundle.checkVersion(version);
        ProviderFactory providers = task.getProject().getProviders();
        List<Bundle.Part> parts = List.of(
            new Bundle.Part(Bundle.runtimeArtifact(devJar), runtimeJar, null, runtimeJar.getName()),
            new Bundle.Part(Bundle.BRIDGE, bridgeJar, null, bridgeJar.getName()));
        new JarChecks.BundleCheck(providers.provider(() -> parts), providers.provider(() -> version), devJar).execute(task);
    }

    /**
     * After packing ({@link JarChecks.JarContentsCheck}): relocates the runtime and the bridge in the packed jar, then
     * checks it (both there, no test hook in a release jar, no leftover of the old packages, the plugin class's
     * {@code @PluginDependency}, no JavaFX, JavaFX host or TAKX jars or classes). Deletes the jar when it fails.
     *
     * @param takxJarList the TAKX jar list for the guard, or null
     */
    static void relocateAndCheck(Task task, String pluginId, boolean devJar, FileCollection takxJars,
        File takxJarList, FileCollection ownOutput)
    {
        if (!pluginId.matches(TakxReactivePlugin.PLUGIN_ID_PATTERN)) {
            throw new IllegalArgumentException("pluginId must match " + TakxReactivePlugin.PLUGIN_ID_PATTERN + ", got " + pluginId);
        }
        RegularFileProperty list = task.getProject().getObjects().fileProperty();
        if (takxJarList != null && takxJarList.isFile()) list.set(takxJarList);
        JarChecks.Guard guard = new JarChecks.Guard(takxJars, list, "auto", TakxJars.DEFAULT_TAKX_HOME);
        new JarChecks.JarContentsCheck(guard, ownOutput, task.getProject().getProviders().provider(() -> pluginId), devJar)
            .execute(task);
    }
}
