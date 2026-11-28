package dev.atakreactive.takx.runtime;

import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * Where the runtime keeps per-plugin state: {@code <ProjectData>/takx-reactive/<plugin id>/}, holding the plugin's
 * WebView user data ({@code webview/}: localStorage, IndexedDB, cookies) and its asset server port ({@code port}).
 * Keyed by plugin id, so plugins never share WebView storage, and kept in TAKX's ProjectData rather than the
 * user's shared {@code ~/.java/webview} (docs/decisions/6-asset-server-per-plugin.md).
 */
final class RuntimeData
{
    /** Overrides the root (tests). */
    static final String ROOT_PROPERTY = "takx.reactive.data.dir";
    /** TAKX's launcher sets this (common.vmoptions); ProjectData is the {@code ProjectData} folder inside it. */
    static final String TAKX_PROJECTDATA_PROPERTY = "projectdata.dir";

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private RuntimeData()
    {
    }

    /** True if {@code id} can name a plugin's data folder: {@code [A-Za-z0-9._-]{1,64}}, not {@code .} or {@code ..}. */
    static boolean validId(String id)
    {
        return id != null && ID.matcher(id).matches() && !id.equals(".") && !id.equals("..");
    }

    static Path root()
    {
        final String override = System.getProperty(ROOT_PROPERTY);
        if (override != null && !override.isBlank()) return Path.of(override);
        final String projectData = System.getProperty(TAKX_PROJECTDATA_PROPERTY);
        if (projectData != null && !projectData.isBlank())
        {
            return Path.of(projectData, "ProjectData", "takx-reactive");
        }
        return Path.of(System.getProperty("user.home"), ".takx-reactive");
    }

    /** The plugin's folder. */
    static Path pluginDir(String id)
    {
        if (!validId(id)) throw new IllegalArgumentException("invalid plugin id: " + id);
        return root().resolve(id);
    }

    static Path webViewDir(String id)
    {
        return pluginDir(id).resolve("webview");
    }

    static Path portFile(String id)
    {
        return pluginDir(id).resolve("port");
    }
}
