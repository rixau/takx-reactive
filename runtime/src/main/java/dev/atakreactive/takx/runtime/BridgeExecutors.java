package dev.atakreactive.takx.runtime;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One bridge executor per plugin (#189): the threads its async {@link BridgeMethod} methods run on, shared by the
 * plugin's panels. Bounded ({@link BridgeMethod#ASYNC_THREADS} threads, at most {@link #QUEUE} calls waiting for one),
 * daemon threads named {@code takx-reactive-<plugin id>-bridge-N}, idle threads end after {@link #KEEP_ALIVE_SECONDS}.
 * Started by a panel's first async call; shut down ({@code shutdownNow}, which interrupts running calls and never
 * waits) when the plugin's last panel that used it is destroyed. A plugin's slow calls only ever wait for that
 * plugin's own threads.
 */
final class BridgeExecutors
{
    /** Calls that may wait for a thread, per plugin; one more is refused (the page's promise rejects at once). */
    static final int QUEUE = 256;
    static final long KEEP_ALIVE_SECONDS = 30;

    private static final class Entry
    {
        final ThreadPoolExecutor executor;
        int refs;

        Entry(ThreadPoolExecutor executor)
        {
            this.executor = executor;
        }
    }

    private static final Map<String, Entry> executors = new HashMap<>();

    private BridgeExecutors()
    {
    }

    /** A lease on {@code owner}'s executor; starts it if none is running. */
    static synchronized Lease acquire(String owner)
    {
        Objects.requireNonNull(owner, "owner");
        Entry e = executors.get(owner);
        if (e == null || e.executor.isShutdown())
        {
            final ThreadPoolExecutor x = new ThreadPoolExecutor(BridgeMethod.ASYNC_THREADS, BridgeMethod.ASYNC_THREADS,
                    KEEP_ALIVE_SECONDS, TimeUnit.SECONDS, new ArrayBlockingQueue<>(QUEUE), threads(owner));
            x.allowCoreThreadTimeOut(true);
            e = new Entry(x);
            executors.put(owner, e);
        }
        e.refs++;
        return new Lease(owner, e);
    }

    private static synchronized void release(String owner, Entry e)
    {
        if (e.refs > 0) e.refs--;
        if (e.refs > 0) return;
        if (executors.get(owner) == e) executors.remove(owner);
        e.executor.shutdownNow(); // interrupts what still runs; never waits (destroy() is on the EDT)
    }

    /** Whether {@code owner} has an executor that isn't shut down (tests and diagnostics). */
    static synchronized boolean running(String owner)
    {
        final Entry e = executors.get(owner);
        return e != null && !e.executor.isShutdown();
    }

    private static ThreadFactory threads(String owner)
    {
        final AtomicInteger n = new AtomicInteger();
        return r -> {
            final Thread t = new Thread(r, "takx-reactive-" + owner + "-bridge-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    /** A panel's hold on its plugin's executor. {@link #close()} is idempotent. */
    static final class Lease implements AutoCloseable
    {
        private final String owner;
        private final Entry entry;
        private boolean closed;

        private Lease(String owner, Entry entry)
        {
            this.owner = owner;
            this.entry = entry;
        }

        ExecutorService executor()
        {
            return entry.executor;
        }

        @Override
        public synchronized void close()
        {
            if (closed) return;
            closed = true;
            release(owner, entry);
        }
    }
}
