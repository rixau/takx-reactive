package dev.atakreactive.takx.runtime;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One asset server per (plugin id, web root), shared by the panels showing that bundle and kept for the rest of the
 * TAKX run, so the origin (and the page's localStorage) stays the same across the plugin's stop and start. Its port
 * is saved in the plugin's data folder, so the origin also survives a TAKX restart while that port is free
 * (#6).
 * <p>
 * A server is never replaced while a panel holds it. An id held by another class loader (another plugin, or a
 * second copy of the jar) is refused; with no panels left, a new class loader is a reload and takes the server over
 * on the same port. The class loader is held weakly, so a stopped plugin isn't kept alive by its server. Plugin routes
 * (#227) live as long as a lease of a panel that registered them: a server without leases has none.
 */
final class AssetServers
{
    private record Key(String owner, String root)
    {
    }

    private static final class Entry
    {
        final AssetServer server;
        final WeakReference<ClassLoader> loader;
        int refs;

        Entry(AssetServer server, ClassLoader loader)
        {
            this.server = server;
            this.loader = new WeakReference<>(loader);
        }
    }

    private static final Map<Key, Entry> servers = new HashMap<>();

    private AssetServers()
    {
    }

    /**
     * A lease on the server for a plugin's bundle; starts it on first use.
     *
     * @param portFile where the server's port is kept (null: ephemeral, tests)
     * @throws IllegalStateException if another class loader's panels hold this plugin id
     */
    static synchronized Lease acquire(String owner, ClassLoader loader, String root, Path portFile) throws IOException
    {
        return acquire(owner, loader, root, portFile, java.util.List.of());
    }

    /**
     * As above, and adds the panel's plugin routes to the server (#227) before the lease is taken: all of them or,
     * on a conflict with another panel's route, none and no lease. The lease's {@link Lease#close()} removes them
     * again; with the server's last lease gone it has no route left.
     *
     * @throws IllegalStateException another class loader's panels hold this plugin id, or another panel of this
     *                               server has one of the prefixes with a different handler or timeout
     */
    static synchronized Lease acquire(String owner, ClassLoader loader, String root, Path portFile,
                                      java.util.List<Routes.Route> routes) throws IOException
    {
        Objects.requireNonNull(loader, "loader");
        final Key key = new Key(owner, root);
        for (Map.Entry<Key, Entry> other : servers.entrySet())
        {
            final ClassLoader held = other.getValue().loader.get();
            if (other.getKey().owner().equals(owner) && other.getValue().refs > 0 && held != null && held != loader)
            {
                throw new IllegalStateException("plugin id '" + owner + "' is already in use by another plugin ("
                        + held + "); each plugin needs its own id");
            }
        }
        Entry e = servers.get(key);
        if (e != null && e.loader.get() != loader)
        {
            // refs == 0 here (checked above): the plugin was stopped and reloaded. Serve the new files, same port.
            ReactiveRuntime.log.info("[takx-reactive] {}: new class loader for {}/; restarting its asset server",
                    owner, root);
            servers.remove(key);
            e.server.close();
            e = null;
        }
        if (e == null)
        {
            e = new Entry(AssetServer.start(owner, AssetSource.classLoader(loader, root), portFile), loader);
            servers.put(key, e);
        }
        final Lease lease = new Lease(key, e.server);
        e.server.routes().add(lease, routes); // throws on a conflict: no lease taken
        e.refs++;
        return lease;
    }

    private static synchronized void release(Key key, AssetServer server, Lease lease)
    {
        final Entry e = servers.get(key);
        if (e != null && e.server == server && e.refs > 0) e.refs--;
        server.routes().remove(lease); // never keep a released panel's handler (or its class loader, #227)
        // The server stays up with no panels: the plugin's next start gets the same origin.
    }

    /** Panels currently holding the plugin's servers, over all its web roots. */
    static synchronized int leases(String owner)
    {
        return servers.entrySet().stream().filter(x -> x.getKey().owner().equals(owner))
                .mapToInt(x -> x.getValue().refs).sum();
    }

    /** Number of running servers (tests and diagnostics). */
    static synchronized int running()
    {
        return servers.size();
    }

    /** Stops every server, as at JVM exit (tests simulate a TAKX restart with it). */
    static synchronized void stopAll()
    {
        servers.values().forEach(e -> e.server.close());
        servers.clear();
    }

    /** A panel's hold on its server. {@link #close()} is idempotent. */
    static final class Lease implements AutoCloseable
    {
        private final Key key;
        private final AssetServer server;
        private boolean closed;

        private Lease(Key key, AssetServer server)
        {
            this.key = key;
            this.server = server;
        }

        AssetServer server()
        {
            return server;
        }

        @Override
        public synchronized void close()
        {
            if (closed) return;
            closed = true;
            release(key, server, this);
        }
    }
}
