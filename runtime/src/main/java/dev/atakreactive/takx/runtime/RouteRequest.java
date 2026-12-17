package dev.atakreactive.takx.runtime;

/**
 * A request to a {@link RouteHandler} (#227). Only {@code GET} and {@code HEAD} reach a handler; the asset server has
 * already checked the session token. Request headers are not passed on (the page's cookies and the like are never
 * a handler's input).
 */
public final class RouteRequest
{
    private final String method;
    private final String path;
    private final String query;

    RouteRequest(String method, String path, String query)
    {
        this.method = method;
        this.path = path;
        this.query = query;
    }

    /** {@code GET} or {@code HEAD}. For {@code HEAD} the server sends the response's status and type without its body. */
    public String method()
    {
        return method;
    }

    /**
     * The request path below the route's prefix, percent-decoded, without a leading slash: {@code icon/42} for
     * {@code <prefix>icon/42}, {@code ""} for the prefix itself. Checked by the same rules as the bundle's files: no
     * {@code .} or {@code ..} segments, no empty segments (so no {@code //} and no trailing {@code /}), no backslashes
     * and no control characters; a request that breaks them gets {@code 400} without reaching the handler. It is still
     * the page's input: validate it before using it in a URL or a file name.
     */
    public String path()
    {
        return path;
    }

    /** The raw query (still percent-encoded, without the {@code ?}), or null if the URL has none. The page's input. */
    public String query()
    {
        return query;
    }

    @Override
    public String toString()
    {
        return "RouteRequest[" + method + "]"; // never the path or query: they can carry the page's data
    }
}
