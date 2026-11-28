package dev.atakreactive.takx.runtime;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One asset server per app plugin id, shared by that plugin's panels and kept for the rest of the TAKX run, so a
 * plugin's origin (and its page's localStorage) stays the same across the plugin's stop and start. Its port is saved
 * in the plugin's data folder, so the origin also survives a TAKX restart while that port is free
 * (docs/decisions/6-asset-server-per-plugin.md).
 */
final class AssetServers
{
    private static final class Entry
    {
        final AssetServer server;
        final ClassLoader loader;
        final String root;
        int refs;

        Entry(AssetServer server, ClassLoader loader, String root)
        {
            this.server = server;
            this.loader = loader;
            this.root = root;
        }
    }

    private static final Map<String, Entry> servers = new HashMap<>();

    private AssetServers()
    {
    }

    /**
     * A lease on the plugin's server; starts it on first use.
     *
     * @param portFile where the plugin's port is kept (null: ephemeral, tests)
     */
    static synchronized Lease acquire(String owner, ClassLoader loader, String root, Path portFile) throws IOException
    {
        Objects.requireNonNull(loader, "loader");
        Entry e = servers.get(owner);
        if (e != null && (e.loader != loader || !e.root.equals(root)))
        {
            // The plugin was reloaded (new class loader) or changed its web root: serve the new files, same port.
            ReactiveRuntime.log.info("[takx-reactive] {}: bundle changed; restarting its asset server", owner);
            servers.remove(owner);
            e.server.close();
            e = null;
        }
        if (e == null)
        {
            e = new Entry(AssetServer.start(owner, AssetSource.classLoader(loader, root), portFile), loader, root);
            servers.put(owner, e);
        }
        e.refs++;
        return new Lease(owner, e.server);
    }

    private static synchronized void release(String owner, AssetServer server)
    {
        final Entry e = servers.get(owner);
        if (e != null && e.server == server && e.refs > 0) e.refs--;
        // The server stays up with no panels: the plugin's next start gets the same origin.
    }

    /** Panels currently holding the plugin's server (0 if none or no server). */
    static synchronized int leases(String owner)
    {
        final Entry e = servers.get(owner);
        return e == null ? 0 : e.refs;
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

    /** A panel's hold on its plugin's server. {@link #close()} is idempotent. */
    static final class Lease implements AutoCloseable
    {
        private final String owner;
        private final AssetServer server;
        private boolean closed;

        private Lease(String owner, AssetServer server)
        {
            this.owner = owner;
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
            release(owner, server);
        }
    }
}
