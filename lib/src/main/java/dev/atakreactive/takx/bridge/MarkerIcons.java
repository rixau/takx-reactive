package dev.atakreactive.takx.bridge;

import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/**
 * Marker icon URIs (BHV-MI-09; docs/decisions/46-markers-and-map-items.md). TAKX loads icons from {@code shell:},
 * {@code vfs:}, {@code file:} and {@code jar:} URIs ({@code IIconMapObject.PROTOCOL_SCHEME_*}). The SDK's ATAK-style
 * {@code asset://<path>} names a file the plugin ships: it maps onto the plugin jar's resource {@code <path>}, as the
 * {@code jar:} URI TAKX then reports from {@code getIconImageURI()} (ATAK's assets are the APK's; TAKX's are the
 * plugin jar's). Anything else ({@code http:}, a missing file or resource) can't be loaded and is refused.
 * <p>
 * The bridge is compiled into each app plugin's jar. An {@code asset://} path is looked up as an entry of that jar
 * only: a class loader's {@code getResource} falls back to its parents (TAKX's platform jar, the JDK), so the URL it
 * returns is accepted only if it lies inside the plugin's own jar ({@link #pluginRoot}). Only image files
 * ({@link #IMAGE_EXTENSIONS}) are icons, whatever the scheme (#46 review round 1).
 */
final class MarkerIcons
{
    static final String ASSET = "asset://";
    /** Schemes TAKX resolves itself; accepted as they are. */
    static final Set<String> TAKX_SCHEMES = Set.of("shell", "vfs");

    private MarkerIcons()
    {
    }

    /** File extensions TAKX can show as an icon. */
    static final Set<String> IMAGE_EXTENSIONS = Set.of("png", "jpg", "jpeg", "gif", "bmp");

    /** The plugin jar's root ({@code jar:file:/…/plugin.jar!/}), or the class root outside a jar. */
    private static final String PLUGIN_ROOT = rootOf(MarkerIcons.class);

    /** The plugin's own resource roots; JUnit adds its test-resources root. */
    static final java.util.List<String> pluginRoots = new java.util.concurrent.CopyOnWriteArrayList<>(
            PLUGIN_ROOT == null ? java.util.List.of() : java.util.List.of(PLUGIN_ROOT));

    /** The plugin jar's (or class directory's) root URL text for {@code c}, or null. */
    static String rootOf(Class<?> c)
    {
        final URL self = c.getResource(c.getSimpleName() + ".class");
        if (self == null) return null;
        final String s = self.toString();
        final int bang = s.indexOf("!/");
        if (bang >= 0) return s.substring(0, bang + 2);
        final String suffix = c.getName().replace('.', '/') + ".class";
        return s.endsWith(suffix) ? s.substring(0, s.length() - suffix.length()) : null;
    }

    /** The plugin's root, for tests. */
    static String pluginRoot()
    {
        return PLUGIN_ROOT;
    }

    /** The URI TAKX should load for {@code iconUri}, or null if it can't be loaded. Any thread; may read a file. */
    static URI resolve(String iconUri)
    {
        return resolve(iconUri, MarkerIcons.class.getClassLoader());
    }

    static URI resolve(String iconUri, ClassLoader plugin)
    {
        if (iconUri == null || iconUri.isEmpty()) return null;
        try
        {
            if (iconUri.startsWith(ASSET))
            {
                String path = iconUri.substring(ASSET.length());
                while (path.startsWith("/")) path = path.substring(1);
                if (path.isEmpty() || path.contains("..") || path.contains("\\") || path.contains("%")
                        || !isImage(path)) return null;
                final URL url = plugin == null ? null : plugin.getResource(path);
                if (url == null) return null;
                final String u = url.toString();
                // Only an entry of the plugin's own jar: never a parent loader's (TAKX's platform jar, jrt:/, ...).
                for (String root : pluginRoots) if (u.equals(root + path)) return url.toURI();
                TakxBridge.log.debug("[takx-reactive] icon {} is not in the plugin jar ({}); refused", iconUri, u);
                return null;
            }
            if (!isImage(new URI(iconUri).getSchemeSpecificPart())) return null;
            final URI u = new URI(iconUri);
            final String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            if (TAKX_SCHEMES.contains(scheme)) return u;
            if (scheme.equals("file"))
            {
                final Path p = Path.of(u);
                return Files.isRegularFile(p) ? u : null;
            }
            if (scheme.equals("jar")) return opens(u.toURL()) ? u : null;
            return null;
        } catch (Exception e)
        {
            TakxBridge.log.debug("[takx-reactive] icon {} can't be resolved: {}", iconUri, e.toString());
            return null;
        }
    }

    /** Whether {@code path} names an image file by its extension. */
    static boolean isImage(String path)
    {
        if (path == null) return false;
        final int dot = path.lastIndexOf('.');
        return dot >= 0 && IMAGE_EXTENSIONS.contains(path.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    private static boolean opens(URL url)
    {
        try
        {
            final URLConnection c = url.openConnection();
            c.setUseCaches(false);
            try (InputStream in = c.getInputStream())
            {
                return in != null;
            }
        } catch (Exception e)
        {
            return false;
        }
    }
}
