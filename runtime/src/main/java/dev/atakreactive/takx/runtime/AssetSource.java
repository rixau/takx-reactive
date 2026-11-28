package dev.atakreactive.takx.runtime;

import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.jar.JarEntry;

/** Where an asset server reads a plugin's web files from. */
interface AssetSource
{
    /**
     * Reads one file.
     *
     * @param path a normalised relative path such as {@code index.html} or {@code assets/app.js} (no leading slash,
     *             no {@code .} or {@code ..} segments)
     * @return the bytes, or null if there is no such file (directories count as missing)
     */
    byte[] read(String path) throws IOException;

    /** A short description for logs. */
    String describe();

    /**
     * The files under {@code root/} on a class loader: an app plugin's bundled {@code web/} folder. Only the
     * plugin's own class loader is used, so each plugin serves only its own files.
     */
    static AssetSource classLoader(ClassLoader loader, String root)
    {
        Objects.requireNonNull(loader, "loader");
        final String prefix = root.endsWith("/") ? root : root + "/";
        return new AssetSource()
        {
            @Override
            public byte[] read(String path) throws IOException
            {
                final URL url = loader.getResource(prefix + path);
                if (url == null || isDirectory(url)) return null;
                try (InputStream in = url.openStream())
                {
                    return in.readAllBytes();
                }
            }

            @Override
            public String describe()
            {
                return prefix + " on " + loader;
            }
        };
    }

    /** Class loaders return URLs for directory entries too; those are not files to serve. */
    private static boolean isDirectory(URL url) throws IOException
    {
        if (url.toExternalForm().endsWith("/")) return true;
        switch (url.getProtocol())
        {
            case "file":
                try
                {
                    return Files.isDirectory(Path.of(url.toURI()));
                } catch (URISyntaxException | IllegalArgumentException e)
                {
                    return false;
                }
            case "jar":
                final URLConnection c = url.openConnection();
                if (c instanceof JarURLConnection jc)
                {
                    jc.setUseCaches(false);
                    final JarEntry e = jc.getJarEntry();
                    return e != null && e.isDirectory();
                }
                return false;
            default:
                return false;
        }
    }
}
