package dev.atakreactive.takx.runtime;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Serves one app plugin's web bundle over {@code http://127.0.0.1:<ephemeral port>/} with the JDK's
 * {@code com.sun.net.httpserver} (FINDINGS gotcha 4, "http" mode). An http loopback origin is a secure context,
 * so {@code localStorage} and {@code crypto.randomUUID} work, and ES module bundles load (they don't from
 * {@code jar:} URLs). One server per app plugin, so each plugin has its own origin
 * (docs/decisions/6-asset-server-per-plugin.md). Hardening (token, CSP, navigation lock) is #7.
 */
final class AssetServer implements AutoCloseable
{
    private static final AtomicInteger threadIds = new AtomicInteger();

    private final String owner;
    private final HttpServer server;
    private final ExecutorService executor;
    private final AssetRouter router;

    private AssetServer(String owner, HttpServer server, ExecutorService executor, AssetRouter router)
    {
        this.owner = owner;
        this.server = server;
        this.executor = executor;
        this.router = router;
    }

    /** Binds 127.0.0.1 on an ephemeral port and starts serving. Never touches the JavaFX thread. */
    static AssetServer start(String owner, AssetSource source) throws IOException
    {
        final HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0), 0);
        final ExecutorService executor = Executors.newFixedThreadPool(2, r -> {
            final Thread t = new Thread(r, "takx-reactive-assets-" + threadIds.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        final AssetServer s = new AssetServer(owner, server, executor, new AssetRouter(source));
        server.createContext("/", s::handle);
        server.setExecutor(executor);
        server.start();
        ReactiveRuntime.log.info("[takx-reactive] asset server for {} on {} serving {}", owner, s.origin(),
                source.describe());
        return s;
    }

    /** {@code http://127.0.0.1:<port>} (no trailing slash). */
    String origin()
    {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** The page a panel loads: the bundle's index.html. */
    String indexUrl()
    {
        return origin() + "/";
    }

    int port()
    {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange ex) throws IOException
    {
        try (ex)
        {
            final String method = ex.getRequestMethod();
            final AssetRouter.Response r = router.route(method, ex.getRequestURI().getPath());
            ex.getResponseHeaders().set("Content-Type", r.contentType());
            ex.getResponseHeaders().set("Cache-Control", "no-cache");
            ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            if (r.status() == 405) ex.getResponseHeaders().set("Allow", "GET, HEAD");
            if (r.status() != 200)
            {
                ReactiveRuntime.log.info("[takx-reactive] asset server {}: {} {} -> {}", owner, method,
                        ex.getRequestURI().getPath(), r.status());
            }
            final boolean head = "HEAD".equals(method);
            ex.sendResponseHeaders(r.status(), head ? -1 : (r.body().length == 0 ? -1 : r.body().length));
            if (!head && r.body().length > 0)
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
        server.stop(0);
        executor.shutdownNow();
        ReactiveRuntime.log.info("[takx-reactive] asset server for {} stopped", owner);
    }
}
