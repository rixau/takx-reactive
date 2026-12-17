package dev.atakreactive.takx.gradle;

import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;

/**
 * The {@code takxReactive { }} settings of the {@code dev.atakreactive.takx-reactive} plugin.
 *
 * <p>Each one defaults to the matching {@code takxReactive.*} Gradle property ({@code gradle.properties} or
 * {@code -P}), then to the scaffold's layout: {@code pluginId} from {@code takx-reactive.json} (written by
 * {@code takx-reactive init}), {@code web/} and {@code web/dist}. A plugin with another layout sets them here and needs
 * no marker file.
 */
public abstract class TakxReactiveExtension
{
    /**
     * The plugin id, {@code [a-z0-9._-]{1,64}}: the jar's name ({@code plugin.<id>-<version>.jar}) and the panel's
     * asset-server owner id. Default: {@code takxReactive.pluginId}, then {@code takx-reactive.json}'s
     * {@code "pluginId"}.
     */
    public abstract Property<String> getPluginId();

    /** The web app's directory, where {@code npm} runs. Default: {@code takxReactive.webDir}, then {@code web}. */
    public abstract DirectoryProperty getWebDir();

    /**
     * The built web bundle, packed under {@code web/} in the jar; it must hold {@code index.html}. May lie outside the
     * project (for example {@code ../web/dist} in a monorepo). Default: {@code takxReactive.webDist}, then
     * {@code <webDir>/dist}.
     */
    public abstract DirectoryProperty getWebDist();

    /**
     * Whether {@code jar} builds the web app first ({@code npm ci} when {@code node_modules} is missing, then
     * {@code npm run build} in {@code webDir}). {@code false}: no Node needed, {@code webDist} is bundled as it is.
     * Default: {@code takxReactive.buildWeb}, then {@code true}.
     */
    public abstract Property<Boolean> getBuildWeb();

    /**
     * The package of the generated {@code TakxReactiveBuildInfo} class (the plugin's version and id as constants).
     * Unset: no build info class. Default: {@code takxReactive.javaPackage}. A scaffold (one with
     * {@code takx-reactive.json}) requires it.
     */
    public abstract Property<String> getJavaPackage();

    /**
     * The takx-reactive line to build against: the bridge merged into the jar and the runtime compiled against.
     * Default: {@code takxReactive.version}, then this Gradle plugin's own version.
     */
    public abstract Property<String> getVersion();

    /**
     * A TAKX jar list for the jar guard, for machines without a TAKX install. Default:
     * {@code takxReactive.takxJarList} (relative to the project), then the {@code TAKX_JAR_LIST} environment variable.
     */
    public abstract RegularFileProperty getTakxJarList();
}
