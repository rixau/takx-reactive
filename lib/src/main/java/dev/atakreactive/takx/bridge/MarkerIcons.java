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
 * The bridge is compiled into each app plugin's jar, so this class's loader is the plugin's.
 */
final class MarkerIcons
{
    static final String ASSET = "asset://";
    /** Schemes TAKX resolves itself; accepted as they are. */
    static final Set<String> TAKX_SCHEMES = Set.of("shell", "vfs");

    private MarkerIcons()
    {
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
                if (path.isEmpty() || path.contains("..") || path.contains("\\")) return null;
                final URL url = plugin == null ? null : plugin.getResource(path);
                return url == null ? null : url.toURI();
            }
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
