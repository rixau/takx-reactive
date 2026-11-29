package dev.atakreactive.takx.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Test helper: what WebKit has in the user's shared {@code ~/.java/webview/localstorage}. That folder is shared
 * and never cleaned, so it can hold old stores for any port (from before each plugin got its own data folder).
 * A test takes a {@link #snapshot} before it starts a panel and asks {@link #writtenSince} afterwards, so only a
 * store this run created or changed counts (#80).
 */
final class SharedWebViewStore
{
    private SharedWebViewStore()
    {
    }

    static Path defaultDir()
    {
        return Paths.get(System.getProperty("user.home"), ".java", "webview", "localstorage");
    }

    /** File name to (mtime, size) of every regular file in {@code dir}; empty if it doesn't exist. */
    static Map<String, String> snapshot(Path dir)
    {
        final Map<String, String> out = new HashMap<>();
        if (!Files.isDirectory(dir)) return out;
        try (Stream<Path> s = Files.list(dir))
        {
            s.filter(Files::isRegularFile).forEach(f -> {
                final String state = state(f);
                if (state != null) out.put(f.getFileName().toString(), state);
            });
        } catch (IOException e)
        {
            throw new IllegalStateException("can't list " + dir, e);
        }
        return out;
    }

    /** True if a store for 127.0.0.1:{@code port} in {@code dir} is new or changed since {@code before}. */
    static boolean writtenSince(Path dir, String port, Map<String, String> before)
    {
        final String marker = "127.0.0.1_" + port + ".";
        for (Map.Entry<String, String> e : snapshot(dir).entrySet())
        {
            if (e.getKey().contains(marker) && !e.getValue().equals(before.get(e.getKey()))) return true;
        }
        return false;
    }

    private static String state(Path f)
    {
        try
        {
            return Files.getLastModifiedTime(f).toMillis() + "/" + Files.size(f);
        } catch (IOException e)
        {
            return null; // removed while listing
        }
    }
}
