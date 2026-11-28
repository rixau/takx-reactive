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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Serves one app plugin's web bundle over {@code http://127.0.0.1:<ephemeral port>/} with the JDK's
 * {@code com.sun.net.httpserver} (FINDINGS gotcha 4, "http" mode). An http loopback origin is a secure context,
 * so {@code localStorage} and {@code crypto.randomUUID} work, and ES module bundles load (they don't from
 * {@code jar:} URLs). One server per app plugin, so each plugin has its own origin. The port is kept in the
 * plugin's data folder and reused on the next start, so the origin (and with it the page's localStorage) stays the
 * same across TAKX restarts while the port is free (docs/decisions/6-asset-server-per-plugin.md). Hardening
 * (token, CSP, navigation lock) is #7.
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

    /**
     * Binds 127.0.0.1 and starts serving. Never touches the JavaFX thread.
     *
     * @param portFile where the plugin's port is kept: if it names a port, that port is tried first; if the file is
     *                 missing or the port is taken, an ephemeral port is used and written back. Null: ephemeral.
     */
    static AssetServer start(String owner, AssetSource source, Path portFile) throws IOException
    {
        final InetAddress loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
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
        ReactiveRuntime.log.info("[takx-reactive] asset server for {} on {} ({} port) serving {}", owner, s.origin(),
                port == wanted ? "saved" : "new", source.describe());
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
