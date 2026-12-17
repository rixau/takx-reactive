package dev.atakreactive.takx.runtime;

import java.io.File;
import java.util.List;
import java.util.Optional;

/**
 * What {@link TakxPlugins} needs from TAKX (#229), in plain Java types so the rules can be tested with fakes. The real
 * one is {@link TakxPluginsCdi}, which reaches TAKX's plugin module manager through CDI and reflection. Every method
 * runs on the EDT.
 */
interface TakxPluginsHost
{
    /** The jars of every deployment TAKX knows ({@code getAllKnownDeployments()}, {@code getJarPhysicalFile()}). */
    List<File> deployedJars();

    /** The jar of the deployment that owns {@code loader} ({@code findDeploymentForClassLoader}), if TAKX has one. */
    Optional<File> deploymentJarFor(ClassLoader loader);

    /**
     * TAKX's own hot-load ({@code loadPluginJars}): deploys the jars and, for a new app plugin with no auto-start
     * preference, shows TAKX's modal "start these plugins?" dialog and returns once it is answered. Exceptions TAKX
     * throws are rethrown as they are.
     */
    void loadPluginJars(List<File> jars);

    /** Every app plugin instance TAKX knows, or null if TAKX's app manager can't be read. */
    List<App> apps();

    /** One app plugin instance: what TAKX calls it, and whether it runs. */
    record App(String name, String family, String type, String version, boolean running)
    {
    }
}
