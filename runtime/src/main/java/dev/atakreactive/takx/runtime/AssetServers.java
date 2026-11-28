package dev.atakreactive.takx.runtime;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One asset server per app plugin bundle (class loader + web root), shared by that plugin's panels and stopped
 * when its last panel is disposed.
 */
final class AssetServers
{
    private record Key(ClassLoader loader, String root)
    {
        @Override
        public boolean equals(Object o)
        {
            return o instanceof Key k && k.loader == loader && k.root.equals(root);
        }

        @Override
        public int hashCode()
        {
            return System.identityHashCode(loader) * 31 + root.hashCode();
        }
    }

    private static final class Entry
    {
        final AssetServer server;
        int refs;

        Entry(AssetServer server)
        {
            this.server = server;
        }
    }

    private static final Map<Key, Entry> servers = new HashMap<>();

    private AssetServers()
    {
    }

    /** A lease on the server for a bundle; starts it if needed. */
    static synchronized Lease acquire(String owner, ClassLoader loader, String root) throws IOException
    {
        final Key key = new Key(Objects.requireNonNull(loader, "loader"), root);
        Entry e = servers.get(key);
        if (e == null)
        {
            e = new Entry(AssetServer.start(owner, AssetSource.classLoader(loader, root)));
            servers.put(key, e);
        }
        e.refs++;
        return new Lease(key, e.server);
    }

    private static synchronized void release(Key key)
    {
        final Entry e = servers.get(key);
        if (e == null) return;
        if (--e.refs <= 0)
        {
            servers.remove(key);
            e.server.close();
        }
    }

    /** Number of running servers (tests and diagnostics). */
    static synchronized int running()
    {
        return servers.size();
    }

    /** A panel's hold on a server. {@link #close()} is idempotent. */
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
            release(key);
        }
    }
}
