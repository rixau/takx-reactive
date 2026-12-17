package dev.atakreactive.takx.fixture.arsenal;

import dev.atakreactive.takx.runtime.RouteHandler;
import dev.atakreactive.takx.runtime.RouteRequest;
import dev.atakreactive.takx.runtime.RouteResponse;

import java.util.Map;

/**
 * The plugin route {@code /x/icon/} (#227, #230): the page shows {@code <img src="x/icon/fixture">}, relative to its
 * {@code index.html}, and this handler fetches the image from the registry with the session ({@link ApiClient},
 * {@code Authorization: Bearer}) and returns its bytes. The credential stays here; the page only ever gets the image.
 * 0.1 handed the image over the bridge as a base64 {@code data:} URI instead (#149).
 * <p>
 * The path below the prefix comes from the page and is untrusted: it must be one of {@link #ICONS}' ids, which map to
 * fixed API paths, so nothing the page sends ever becomes part of a URL the plugin fetches. The query is ignored.
 * Runs on the runtime's route threads, never the JavaFX thread or the EDT.
 */
final class IconRoute implements RouteHandler
{
    /** The route prefix. */
    static final String PREFIX = "/x/icon/";
    /** Icon id (the path below the prefix) to the registry path it is fetched from: the allowlist. */
    static final Map<String, String> ICONS = Map.of("fixture", "/icon.png");

    private final ApiClient client;

    IconRoute(ApiClient client)
    {
        this.client = client;
    }

    @Override
    public RouteResponse handle(RouteRequest req) throws Exception
    {
        return icon(req.path());
    }

    /** The answer for {@code id}, the path below the prefix (untrusted). */
    RouteResponse icon(String id) throws java.io.IOException
    {
        final String apiPath = id == null ? null : ICONS.get(id);
        if (apiPath == null) return RouteResponse.notFound();
        final ApiClient.Response r = client.send("GET", apiPath, ApiClient.READ_TIMEOUT_MS);
        // Signed out (or the session expired): the registry's 401/403 is passed on, without its body.
        if (r.status() == 401 || r.status() == 403) return RouteResponse.text(r.status(), "not signed in");
        if (r.status() != 200) return RouteResponse.text(502, "registry answered " + r.status());
        final String type = r.type() == null ? "" : r.type().toLowerCase(java.util.Locale.ROOT);
        // Only an image, and never SVG (it could carry script; the route's CSP would contain it, but the page has no
        // use for one here).
        if (!type.startsWith("image/") || type.startsWith("image/svg")) return RouteResponse.text(502, "not an image");
        return RouteResponse.ok(type, r.body());
    }
}
