package dev.atakreactive.takx.runtime;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Serves one app plugin's web bundle over {@code http://127.0.0.1:<ephemeral port>/} with the JDK's
 * {@code com.sun.net.httpserver} (FINDINGS gotcha 4, "http" mode). An http loopback origin is a secure context,
 * so {@code localStorage} and {@code crypto.randomUUID} work, and ES module bundles load (they don't from
 * {@code jar:} URLs). One server per app plugin, so each plugin has its own origin. The port is kept in the
 * plugin's data folder and reused on the next start, so the origin (and with it the page's localStorage) stays the
 * same across TAKX restarts while the port is free (#6).
 * <p>
 * Hardening (#7):
 * <ul>
 *   <li>Bound to {@code 127.0.0.1} only ({@link #BIND_ADDRESS}), never {@code 0.0.0.0} or {@code localhost}.</li>
 *   <li>Every request must start with the server's {@link SessionToken} ({@code /<token>/...}); anything else is
 *   403, before the path is even looked at. The token is new on every start and never logged in full.</li>
 *   <li>Every response carries {@link #CONTENT_SECURITY_POLICY}, {@code Referrer-Policy: no-referrer} and
 *   {@code X-Content-Type-Options: nosniff}.</li>
 * </ul>
 */
final class AssetServer implements AutoCloseable
{
    private static final AtomicInteger threadIds = new AtomicInteger();

    /** The only address the server listens on. */
    static final byte[] BIND_ADDRESS = {127, 0, 0, 1};

    /**
     * Sent with every response. Scripts, styles, fetch/XHR, frames, workers, fonts and media come from the asset
     * origin only; images, fonts and media may also be {@code data:} (Vite inlines small assets) or {@code blob:}.
     * No inline or eval'd scripts: the runtime injects its bridge through {@code WebEngine.executeScript}, which CSP
     * doesn't apply to, so it needs no inline-script exception. Inline styles are allowed (React {@code style}
     * attributes and CSS-in-JS libraries insert them); they can't load anything from elsewhere. Workers may also come
     * from {@code blob:} (inline workers); they inherit this policy. Known gap: OpenJFX 21.0.5 doesn't apply
     * connect-src to {@code <link rel=preload as=fetch>} (#7).
     * <p>
     * Only directives the bundled WebKit (JavaFX 21) recognises: it logs any other on every page load, as it did for
     * {@code manifest-src} (#180). It doesn't fetch web app manifests at all, and {@code default-src 'none'} would cover
     * them if it did. CspDirectivesFxTest checks the policy in a real WebView.
     */
    static final String CONTENT_SECURITY_POLICY = String.join("; ",
            "default-src 'none'",
            "script-src 'self'",
            "style-src 'self' 'unsafe-inline'",
            "connect-src 'self'",
            "img-src 'self' data: blob:",
            "font-src 'self' data:",
            "media-src 'self' data: blob:",
            "worker-src 'self' blob:",
            "frame-src 'self'",
            "child-src 'self'",
            "frame-ancestors 'self'",
            "form-action 'self'",
            "base-uri 'self'",
            "object-src 'none'");

    /**
     * Sent instead of {@link #CONTENT_SECURITY_POLICY} with every plugin route response (#227). A route serves what
     * the plugin fetched, often from a remote server, so whatever it is it must never run as a page of the plugin's
     * origin: {@code sandbox} without {@code allow-scripts} or {@code allow-same-origin} makes a route document
     * (HTML, SVG, XML) opened in a frame script-less and of an opaque origin, so it can't reach the panel's page or its
     * bridges, and {@code script-src 'none'} says the same again. It can't submit forms, open windows, fetch, or embed
     * frames. Images, styles, fonts and media still load from the asset origin, so a rendered document looks right. A
     * top-level navigation to a route is refused by the navigation lock, and the bridges are never injected into a
     * route document (see {@link NavigationLock} and {@link BridgeInjector}). Same rule as the page's policy: only
     * directives JavaFX 21's WebKit knows (#180); RouteFxTest checks both in a real WebView.
     */
    static final String ROUTE_CONTENT_SECURITY_POLICY = String.join("; ",
            "sandbox",
            "default-src 'none'",
            "script-src 'none'",
            "style-src 'self' 'unsafe-inline'",
            "connect-src 'none'",
            "img-src 'self' data: blob:",
            "font-src 'self' data:",
            "media-src 'self' data: blob:",
            "worker-src 'none'",
            "frame-src 'none'",
            "child-src 'none'",
            "frame-ancestors 'self'",
            "form-action 'none'",
            "base-uri 'none'",
            "object-src 'none'");

    /** Log the first few refused requests, then one in this many, so a local process can't flood the TAKX log. */
    private static final int LOG_FORBIDDEN_FIRST = 10;
    private static final int LOG_FORBIDDEN_EVERY = 100;

    /**
     * Added, once per server, to the refusal of a request that looks like a root-absolute bundle URL (#264, #152):
     * a page built with Vite's default {@code base: '/'} asks for {@code /assets/...} without the token prefix.
     */
    static final String ROOT_ABSOLUTE_HINT = "root-absolute URL: the page was built with an absolute base; build it "
            + "with Vite `base: './'` (README, \"Build the bundle with relative URLs\"; #152)";

    private final String owner;
    private final HttpServer server;
    private final ExecutorService executor;
    private final AssetRouter router;
    private final SessionToken token = SessionToken.random();
    private final AtomicInteger forbidden = new AtomicInteger();
    private final AtomicBoolean rootAbsoluteHinted = new AtomicBoolean();
    private final Routes routes;

    private AssetServer(String owner, HttpServer server, ExecutorService executor, AssetRouter router)
    {
        this.owner = owner;
        this.server = server;
        this.executor = executor;
        this.router = router;
        this.routes = new Routes(owner);
    }

    /**
     * Binds 127.0.0.1 and starts serving. Never touches the JavaFX thread.
     *
     * @param portFile where the plugin's port is kept: if it names a port, that port is tried first; if the file is
     *                 missing or the port is taken, an ephemeral port is used and written back. Null: ephemeral.
     */
    static AssetServer start(String owner, AssetSource source, Path portFile) throws IOException
    {
        final InetAddress loopback = InetAddress.getByAddress(BIND_ADDRESS);
        final int wanted = readPort(portFile);
        HttpServer server = null;
        if (wanted > 0)
        {
            try
            {
                server = HttpServer.create(new InetSocketAddress(loopback, wanted), 0);
            } catch (BindException e)
            {
                ReactiveRuntime.log.warn("[takx-reactive] {}: saved port {} is taken; using a new port, so the page's "
                        + "origin and its localStorage change", owner, wanted);
            }
        }
        if (server == null) server = HttpServer.create(new InetSocketAddress(loopback, 0), 0);
        final int port = server.getAddress().getPort();
        if (portFile != null && port != wanted) writePort(portFile, port);

        final ExecutorService executor = Executors.newFixedThreadPool(2, r -> {
            final Thread t = new Thread(r, "takx-reactive-assets-" + threadIds.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        final AssetServer s = new AssetServer(owner, server, executor, new AssetRouter(source));
        server.createContext("/", s::handle);
        server.setExecutor(executor);
        server.start();
        ReactiveRuntime.log.info("[takx-reactive] asset server for {} on {} ({} port, session token {}) serving {}",
                owner, s.origin(), port == wanted ? "saved" : "new", s.token.redacted(), source.describe());
        return s;
    }

    private static int readPort(Path file)
    {
        if (file == null || !Files.isRegularFile(file)) return 0;
        try
        {
            final int p = Integer.parseInt(Files.readString(file, StandardCharsets.UTF_8).trim());
            return p > 0 && p < 65536 ? p : 0;
        } catch (IOException | NumberFormatException e)
        {
            return 0;
        }
    }

    private static void writePort(Path file, int port)
    {
        try
        {
            Files.createDirectories(file.getParent());
            final Path tmp = Files.createTempFile(file.getParent(), ".port", ".tmp");
            Files.writeString(tmp, port + "\n", StandardCharsets.UTF_8);
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] could not save port {} to {}", port, file, e);
        }
    }

    /** {@code http://127.0.0.1:<port>} (no trailing slash). */
    String origin()
    {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /**
     * The page a panel loads: the bundle's index.html, {@code http://127.0.0.1:<port>/<token>/}. Holds the session
     * token: never log it without {@link SessionToken#redact}.
     */
    String indexUrl()
    {
        return origin() + token.pathPrefix();
    }

    /** This server's session token. */
    SessionToken token()
    {
        return token;
    }

    int port()
    {
        return server.getAddress().getPort();
    }

    /** The address and port the server is bound to. */
    InetSocketAddress address()
    {
        return server.getAddress();
    }

    /** The plugin routes this server answers (#227). */
    Routes routes()
    {
        return routes;
    }

    /** True if {@code url} is one of this server's URLs that a plugin route answers (#227). Any thread. */
    boolean isRouteUrl(String url)
    {
        return Routes.isRouteUrl(this, url);
    }

    private void handle(HttpExchange ex) throws IOException
    {
        boolean handedOver = false;
        try
        {
            final String method = ex.getRequestMethod();
            final String path = ex.getRequestURI().getPath();
            final String rest = token.strip(path);
            final AssetRouter.Response r;
            if (rest == null)
            {
                final int n = forbidden.incrementAndGet();
                final boolean due = n <= LOG_FORBIDDEN_FIRST || n % LOG_FORBIDDEN_EVERY == 0;
                // The bundle is looked at for every tokenless GET/HEAD until the hint has been logged, and after that
                // only for a line the rate limit lets through. It never changes the answer below.
                final boolean rootAbsolute = (due || !rootAbsoluteHinted.get()) && looksLikeRootAbsoluteAsset(method, path);
                final boolean hint = rootAbsolute && rootAbsoluteHinted.compareAndSet(false, true);
                if (hint || (due && rootAbsolute))
                {
                    // The full hint once per server, even past the rate limit (it adds at most one line); later
                    // logged refusals of such URLs say what they are.
                    ReactiveRuntime.log.warn("[takx-reactive] asset server {}: {} {} without the session token -> 403 "
                            + "({} refused so far); {}", owner, method, NavigationLock.forLog(path), n,
                            hint ? ROOT_ABSOLUTE_HINT : "root-absolute URL (see the hint above)");
                } else if (due)
                {
                    ReactiveRuntime.log.warn("[takx-reactive] asset server {}: {} {} without the session token -> 403 "
                            + "({} refused so far)", owner, method, NavigationLock.forLog(path), n);
                }
                r = AssetRouter.Response.text(403, "forbidden");
            }
            // Dev builds only (#77): the dev-server waiting page. RELEASE is a compile-time constant, so a release
            // build's class has no such branch at all.
            else if (!RuntimeBuildInfo.RELEASE && DevServerWait.handles(rest))
                r = DevServerWait.route(this, method, rest, ex.getRequestURI().getRawQuery());
            else
            {
                // Plugin routes (#227), only past the session token above, and before the bundle: a route wins over
                // bundle files under its prefix.
                final Routes.Match m = routes.match(rest);
                if (m != null)
                {
                    final AssetRouter.Response now = routes.dispatch(this, ex, method, path, m, ex.getRequestURI().getRawQuery());
                    if (now == null)
                    {
                        handedOver = true; // handed to a route thread, which answers and closes the exchange
                        return;
                    }
                    send(ex, method, path, now, ROUTE_CONTENT_SECURITY_POLICY, true);
                    return;
                }
                r = router.route(method, rest);
            }
            send(ex, method, path, r, CONTENT_SECURITY_POLICY, rest != null);
        } finally
        {
            if (!handedOver) ex.close(); // idempotent: send() has normally closed it already
        }
    }

    /**
     * True if a request refused for lacking the token looks like a root-absolute URL of this panel's bundle (#264):
     * a GET or HEAD under {@code /assets/} (Vite's assets folder), or of a file the bundle has (not its index). Only
     * decides a log line.
     */
    private boolean looksLikeRootAbsoluteAsset(String method, String path)
    {
        if (!"GET".equals(method) && !"HEAD".equals(method)) return false;
        if (path == null || path.endsWith("/") || AssetRouter.normalise(path) == null) return false;
        if (path.startsWith("/assets/")) return true;
        return router.isBundleFile(path);
    }

    /** Route thread or timeout thread: sends a route's answer and closes the exchange. Never throws. */
    void sendRoute(HttpExchange ex, String method, String path, String prefix, RouteResponse r)
    {
        try
        {
            if (r.status() != 200)
            {
                ReactiveRuntime.log.info("[takx-reactive] asset server {}: {} {} (route {}) -> {}", owner, method,
                        NavigationLock.forLog(path), prefix, r.status());
            }
            send(ex, method, path, new AssetRouter.Response(r.status(), r.contentType(), r.body()),
                    ROUTE_CONTENT_SECURITY_POLICY, false);
        } catch (IOException | RuntimeException e)
        {
            ReactiveRuntime.log.debug("[takx-reactive] asset server {}: sending a route response failed: {}", owner,
                    SessionToken.redact(e.toString()));
            ex.close();
        }
    }

    /**
     * Sends {@code r} with the server's headers (the handler of a route can't add or change any) and closes the
     * exchange.
     *
     * @param logStatus log a status other than 200
     */
    private void send(HttpExchange ex, String method, String path, AssetRouter.Response r, String csp, boolean logStatus)
            throws IOException
    {
        try (ex)
        {
            final var h = ex.getResponseHeaders();
            h.set("Content-Type", r.contentType());
            h.set("Content-Security-Policy", csp);
            h.set("Referrer-Policy", "no-referrer");
            h.set("Cache-Control", "no-cache");
            h.set("X-Content-Type-Options", "nosniff");
            if (r.status() == 405) h.set("Allow", "GET, HEAD");
            if (logStatus && r.status() != 200)
            {
                ReactiveRuntime.log.info("[takx-reactive] asset server {}: {} {} -> {}", owner, method,
                        NavigationLock.forLog(path), r.status());
            }
            final boolean head = "HEAD".equals(method);
            final boolean noBody = head || r.body().length == 0 || r.status() == 204 || r.status() == 205;
            ex.sendResponseHeaders(r.status(), noBody ? -1 : r.body().length);
            if (!noBody)
            {
                try (OutputStream out = ex.getResponseBody())
                {
                    out.write(r.body());
                }
            }
        }
    }

    /** Stops serving. Waits only for the server's own dispatcher thread, never for JavaFX. */
    @Override
    public void close()
    {
        routes.clear();
        server.stop(0);
        executor.shutdownNow();
        ReactiveRuntime.log.info("[takx-reactive] asset server for {} stopped", owner);
    }
}
