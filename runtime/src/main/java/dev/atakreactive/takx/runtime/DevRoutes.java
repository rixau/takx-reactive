package dev.atakreactive.takx.runtime;

import javafx.concurrent.Worker;
import javafx.scene.web.WebEngine;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * <b>Dev builds only</b> (#230): plugin routes (#227) for a page served by a dev server.
 * <p>
 * With a dev-server override ({@link DevMode}) the page's origin is the dev server's, so a relative route URL
 * ({@code <img src="x/icon/42">}) goes to the dev server, not to the plugin's asset server. {@code takx-reactive dev}
 * runs Vite with a small proxy for that: requests under the plugin's route prefixes are forwarded to the asset server,
 * with the session token added by the proxy. The page's code is the same in dev and in a release build, and the
 * token never reaches the page's source.
 * <p>
 * The proxy has to learn where the asset server is. Whenever the panel starts loading a page from its dev server, the
 * runtime tells it: {@code POST <dev origin>/__takx-reactive/routes} with
 * {@code {"plugin","base","prefixes"}}, {@code base} being the asset server's {@code http://127.0.0.1:<port>/<token>/}.
 * Off the JavaFX thread, bounded (1 s connect, 2 s read), once per page load, never following a redirect. A dev
 * server that doesn't know the path (a plain Vite) answers 404 and nothing happens. The token goes only to the dev
 * server, which is already trusted with everything: it serves the page that gets the plugin's bridges. It is never
 * logged in full.
 * <p>
 * On the dev origin a route URL is also a route page for the navigation lock and the injector
 * ({@link #isDevRouteUrl}): a top-level navigation to one is refused and the bridges are never injected into one, as
 * on the asset server.
 */
final class DevRoutes
{
    /** Where the dev server takes the announcement. Under {@code /__takx}, which no route prefix may use. */
    static final String ANNOUNCE_PATH = "/__takx-reactive/routes";
    private static final int CONNECT_MS = 1000;
    private static final int READ_MS = 2000;

    /** One daemon thread; a page load that comes while one announcement is queued doesn't add another. */
    private static final ExecutorService announcer = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(4), r -> {
                final Thread t = new Thread(r, "takx-reactive-dev-routes");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.DiscardPolicy());

    static
    {
        ((ThreadPoolExecutor) announcer).allowCoreThreadTimeOut(true);
    }

    private final String owner;
    private final URI devOrigin;
    private final AssetServer server;
    private volatile boolean warned;

    private DevRoutes(String owner, URI devOrigin, AssetServer server)
    {
        this.owner = owner;
        this.devOrigin = devOrigin;
        this.server = server;
    }

    /** Null in a release build or without a dev URL (a release build never gets here: devUrl is null there). */
    static DevRoutes create(String owner, String devUrl, AssetServer server)
    {
        if (RuntimeBuildInfo.RELEASE || devUrl == null || server == null) return null;
        final URI origin = originOf(devUrl);
        return origin == null ? null : new DevRoutes(owner, origin, server);
    }

    private static URI originOf(String url)
    {
        try
        {
            final URI u = new URI(url);
            if (u.getScheme() == null || u.getHost() == null || u.getPort() <= 0) return null;
            return new URI(u.getScheme().toLowerCase(java.util.Locale.ROOT), null,
                    u.getHost().toLowerCase(java.util.Locale.ROOT), u.getPort(), "/",
                    null, null);
        } catch (URISyntaxException e)
        {
            return null;
        }
    }

    /** {@code http://<dev host>:<port>/__takx-reactive/routes}. */
    String announceUrl()
    {
        return devOrigin.resolve(ANNOUNCE_PATH).toString();
    }

    /** The announcement: {@code {"plugin","base","prefixes"}}. Holds the token: never log it. */
    String body()
    {
        final StringBuilder p = new StringBuilder("[");
        final List<String> prefixes = server.routes().prefixes();
        for (int i = 0; i < prefixes.size(); i++) p.append(i == 0 ? "" : ",").append(Js.string(prefixes.get(i)));
        p.append(']');
        return "{\"plugin\":" + Js.string(owner) + ",\"base\":" + Js.string(server.indexUrl()) + ",\"prefixes\":" + p
                + "}";
    }

    /** FX thread, before the first load: announces whenever a page load from the dev server starts. */
    void attach(WebEngine eng)
    {
        eng.getLoadWorker().stateProperty().addListener((obs, old, state) -> {
            if ((state == Worker.State.SCHEDULED || state == Worker.State.RUNNING) && onDevOrigin(eng.getLocation()))
                announce();
        });
    }

    /** Queues an announcement (any thread); does nothing while the server has no routes. */
    void announce()
    {
        if (server.routes().prefixes().isEmpty()) return;
        announcer.execute(this::announceNow);
    }

    /** Sends the announcement now: the dev server's status, or -1 if it didn't answer. Not on the FX thread. */
    int announceNow()
    {
        HttpURLConnection c = null;
        try
        {
            final byte[] json = body().getBytes(StandardCharsets.UTF_8);
            c = (HttpURLConnection) URI.create(announceUrl()).toURL().openConnection(Proxy.NO_PROXY);
            c.setConnectTimeout(CONNECT_MS);
            c.setReadTimeout(READ_MS);
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "application/json");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(json.length);
            try (OutputStream out = c.getOutputStream())
            {
                out.write(json);
            }
            final int code = c.getResponseCode();
            if (code / 100 == 2)
            {
                ReactiveRuntime.log.info("[takx-reactive] {}: DEV BUILD: told the dev server {} where the plugin's "
                        + "routes are ({}, {})", owner, devOrigin, SessionToken.redact(server.indexUrl()),
                        server.routes().prefixes());
            } else if (!warned)
            {
                warned = true;
                ReactiveRuntime.log.info("[takx-reactive] {}: DEV BUILD: the dev server {} answered {} to {}: it isn't "
                        + "takx-reactive dev, so the plugin's routes are not reachable from the dev page", owner,
                        devOrigin, code, ANNOUNCE_PATH);
            }
            return code;
        } catch (IOException | RuntimeException e)
        {
            ReactiveRuntime.log.debug("[takx-reactive] {}: telling the dev server about the routes failed: {}", owner,
                    SessionToken.redact(e.toString()));
            return -1;
        } finally
        {
            if (c != null) c.disconnect();
        }
    }

    boolean onDevOrigin(String url)
    {
        if (url == null) return false;
        final URI o = originOf(url);
        return o != null && o.equals(devOrigin);
    }

    /**
     * True if {@code url} is on the dev server's origin and under one of the plugin's route prefixes (decoded as the
     * asset server decodes paths): the dev proxy would answer it from a route.
     */
    boolean isDevRouteUrl(String url)
    {
        if (!onDevOrigin(url)) return false;
        try
        {
            return server.routes().isRoute(new URI(url).getPath());
        } catch (URISyntaxException e)
        {
            return false;
        }
    }
}
