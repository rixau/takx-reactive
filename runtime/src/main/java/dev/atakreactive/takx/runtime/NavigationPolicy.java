package dev.atakreactive.takx.runtime;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/**
 * Which navigations a panel's WebView may make: only within the origin its page came from (rixau/atak-reactive#94,
 * docs/decisions/7-navigation-lock.md). Pure logic, no JavaFX, so the decision is unit tested on its own;
 * {@link NavigationLock} applies it to a WebEngine.
 * <ul>
 *   <li>Navigations, redirects and form submits of any frame: allowed only to the same scheme, host and port.
 *   {@code about:blank} and {@code about:srcdoc} are allowed (empty frames; nothing is loaded).</li>
 *   <li>New windows ({@code window.open}, {@code target=_blank}): always blocked, whatever the URL. A panel has no
 *   windows of its own, and external links are not opened anywhere (no system browser).</li>
 *   <li>Anything that isn't a parseable URL (including {@code data:}, {@code file:}, {@code jar:}, or a URL with
 *   user info) is blocked.</li>
 * </ul>
 */
final class NavigationPolicy
{
    /** What the page is trying to do. */
    enum Action
    {
        NAVIGATE, REDIRECT, SUBMIT, NEW_WINDOW
    }

    private final String scheme;
    private final String host;
    private final int port;
    private final String origin;

    /**
     * @param origin the one origin the page may navigate within, for example {@code http://127.0.0.1:41234}; any path
     *               on it is ignored
     */
    NavigationPolicy(String origin)
    {
        final URI u = URI.create(origin);
        if (u.getScheme() == null || u.getHost() == null) throw new IllegalArgumentException("not an origin: " + origin);
        this.scheme = u.getScheme().toLowerCase(Locale.ROOT);
        this.host = u.getHost().toLowerCase(Locale.ROOT);
        this.port = effectivePort(this.scheme, u.getPort());
        if (port < 0) throw new IllegalArgumentException("no port for " + origin);
        this.origin = scheme + "://" + host + ":" + port; // an IPv6 host keeps its brackets (URI.getHost)
    }

    /** The allowed origin, {@code scheme://host:port}. */
    String origin()
    {
        return origin;
    }

    /** True if the page may do {@code action} to {@code url}. */
    boolean allows(Action action, String url)
    {
        if (action == Action.NEW_WINDOW) return false;
        if (url == null || url.isEmpty()) return false;
        if (isEmptyFrame(url)) return true;
        final URI u;
        try
        {
            u = new URI(url);
        } catch (URISyntaxException e)
        {
            return false;
        }
        if (u.getScheme() == null || u.getRawUserInfo() != null || u.getHost() == null) return false;
        final String s = u.getScheme().toLowerCase(Locale.ROOT);
        return s.equals(scheme) && u.getHost().toLowerCase(Locale.ROOT).equals(host)
                && effectivePort(s, u.getPort()) == port;
    }

    private static boolean isEmptyFrame(String url)
    {
        for (String blank : new String[]{"about:blank", "about:srcdoc"})
        {
            if (url.equalsIgnoreCase(blank)) return true;
            if (url.regionMatches(true, 0, blank, 0, blank.length())
                    && (url.charAt(blank.length()) == '#' || url.charAt(blank.length()) == '?')) return true;
        }
        return false;
    }

    private static int effectivePort(String scheme, int port)
    {
        if (port >= 0) return port;
        return switch (scheme)
        {
            case "http" -> 80;
            case "https" -> 443;
            default -> -1;
        };
    }

    /** The origin ({@code scheme://host:port}) of an absolute http(s) URL. */
    static String originOf(String url)
    {
        return new NavigationPolicy(url).origin();
    }
}
