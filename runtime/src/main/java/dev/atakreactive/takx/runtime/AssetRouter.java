package dev.atakreactive.takx.runtime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Maps an HTTP request to a file of the plugin's web bundle. Pure logic, no sockets, so it is unit tested
 * without a server. Only GET and HEAD are served; {@code /} and any path ending in {@code /} serve
 * {@code index.html} in that folder.
 */
final class AssetRouter
{
    static final String INDEX = "index.html";

    private final AssetSource source;

    AssetRouter(AssetSource source)
    {
        this.source = source;
    }

    /** A response: status, content type and body (the body is also returned for HEAD; the server drops it). */
    record Response(int status, String contentType, byte[] body)
    {
        static Response text(int status, String message)
        {
            return new Response(status, "text/plain; charset=utf-8", message.getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * @param method HTTP method
     * @param path   the request path, already percent-decoded ({@code URI.getPath()}), without the query
     */
    Response route(String method, String path)
    {
        if (!"GET".equals(method) && !"HEAD".equals(method)) return Response.text(405, "method not allowed");
        final String file = normalise(path);
        if (file == null) return Response.text(400, "bad path");
        final byte[] body;
        try
        {
            body = source.read(file);
        } catch (IOException e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] reading {} from {} failed", file, source.describe(), e);
            return Response.text(500, "read failed");
        }
        if (body == null) return Response.text(404, "not found");
        return new Response(200, MimeTypes.forPath(file), body);
    }

    /**
     * True if {@code path} (a request path without the session token) names a file of the bundle other than an
     * {@code index.html}, checked without reading it. For log lines only (#264); never changes a response.
     */
    boolean isBundleFile(String path)
    {
        if (path == null || path.endsWith("/")) return false;
        final String file = normalise(path);
        if (file == null || file.equals(INDEX) || file.endsWith("/" + INDEX)) return false;
        try
        {
            return source.exists(file);
        } catch (IOException | RuntimeException e)
        {
            return false;
        }
    }

    /**
     * Turns a request path into a relative file path, or null if it is not one this server may serve: it must
     * be absolute, and must not contain {@code .}/{@code ..} segments, empty segments, backslashes or control
     * characters (no way out of the bundle's folder).
     */
    static String normalise(String path)
    {
        if (path == null || !path.startsWith("/")) return null;
        String p = path.substring(1);
        if (p.isEmpty() || p.endsWith("/")) p = p + INDEX;
        return safeRelative(p) ? p : null;
    }

    /**
     * True if {@code p} is a safe relative path: no control characters or backslashes, and no empty, {@code .} or
     * {@code ..} segments (so no leading, trailing or double slash). The rule for bundle files and, below their
     * prefix, for plugin routes (#227).
     */
    static boolean safeRelative(String p)
    {
        if (p == null || p.isEmpty()) return false;
        for (int i = 0; i < p.length(); i++)
        {
            final char c = p.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '\\') return false;
        }
        for (String segment : p.split("/", -1))
        {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) return false;
        }
        return true;
    }
}
