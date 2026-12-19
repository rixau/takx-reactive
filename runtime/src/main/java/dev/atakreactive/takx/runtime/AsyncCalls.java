package dev.atakreactive.takx.runtime;

import netscape.javascript.JSObject;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;

/**
 * A panel's async bridge calls (#189; {@link BridgeMethod#async()}). One per panel, owned by its
 * {@link BridgeInjector}.
 * <ul>
 *   <li><b>Start</b> (JavaFX thread, from {@link BridgeDispatch#dispatch}): the arguments are already converted; the
 *   call goes to the plugin's executor ({@link BridgeExecutors}, leased at the first async call) and its timeout is
 *   scheduled. Nothing here blocks: a full executor or too many pending calls on the page refuse the call at once.</li>
 *   <li><b>Settle</b> (exactly once, whichever comes first): the method returns or throws (bridge thread), or the
 *   timeout fires (the timer thread; the call is interrupted and its late result dropped). The outcome is a string,
 *   number, boolean or null, or an error text, and is handed to {@link Delivery}, which queues it to the JavaFX
 *   thread with {@code Platform.runLater} and never waits.</li>
 *   <li><b>Deliver</b> (JavaFX thread): only to the page that made the call (same injection), else dropped; while the
 *   panel is paused it waits in the panel's paused queue, in order with its events, and is delivered on resume (#186).
 *   It runs {@link BridgeSurface#resultScript}, a self-contained script whose event the page object's own listener
 *   turns into call {@code k}'s settle; no page object is held across time ({@link BridgeSurface#script()}).</li>
 *   <li><b>A new page or destroy</b> cancels every call still pending (interrupting those running): their results
 *   could only be dropped.</li>
 * </ul>
 * The bridge threads never touch the page or a {@link JSObject}: those are used on the JavaFX thread only.
 */
final class AsyncCalls
{
    /** A call refused by the runtime itself: its message is the whole text the page's Error gets. */
    static final class Refused extends RuntimeException
    {
        Refused(String message)
        {
            super(message, null, false, false);
        }

        @Override
        public String toString()
        {
            return getMessage();
        }
    }

    /**
     * A settled call on its way to the page: on delivery {@link #claim}, then run {@link #script} in the page;
     * {@link #discard} if its page is gone.
     */
    interface Result
    {
        /** JavaFX thread: true if the call still counts (not cancelled by a new page or destroy()); it is done now. */
        boolean claim();

        /** The self-contained script that settles the page's promise ({@link BridgeSurface#resultScript}). */
        String script();

        /** JavaFX thread: the page that made the call is gone (or the panel); nothing reaches a page. */
        void discard();
    }

    /** How a result reaches the page: the panel's injector ({@link BridgeInjector#deliverResult}). */
    interface Delivery
    {
        /** Any thread; returns at once. Runs or discards {@code result} on the JavaFX thread. */
        void deliver(int page, Result result);
    }

    /**
     * The one timer for every panel's async timeouts: a daemon thread that ends when idle. Timeouts only settle a call
     * and interrupt it, never wait.
     */
    private static final ScheduledThreadPoolExecutor TIMER = timer();

    private final String owner;
    private final IntSupplier page;
    private final Delivery delivery;
    private final int pendingPerPage;
    private final Set<Pending> live = ConcurrentHashMap.newKeySet();
    private BridgeExecutors.Lease lease; // guarded by this
    private boolean closed; // guarded by this
    private final AtomicLong discarded = new AtomicLong();
    private final AtomicLong timedOut = new AtomicLong();

    AsyncCalls(String owner, IntSupplier page, Delivery delivery)
    {
        this(owner, page, delivery, BridgeMethod.ASYNC_PENDING_PER_PAGE);
    }

    AsyncCalls(String owner, IntSupplier page, Delivery delivery, int pendingPerPage)
    {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.page = Objects.requireNonNull(page, "page");
        this.delivery = Objects.requireNonNull(delivery, "delivery");
        this.pendingPerPage = pendingPerPage;
    }

    private static ScheduledThreadPoolExecutor timer()
    {
        final ScheduledThreadPoolExecutor t = new ScheduledThreadPoolExecutor(1, r -> {
            final Thread th = new Thread(r, "takx-reactive-bridge-timeouts");
            th.setDaemon(true);
            return th;
        });
        t.setRemoveOnCancelPolicy(true);
        t.setKeepAliveTime(BridgeExecutors.KEEP_ALIVE_SECONDS, TimeUnit.SECONDS);
        t.allowCoreThreadTimeOut(true);
        return t;
    }

    /**
     * JavaFX thread. Starts {@code call} (the interceptor around the method) on the plugin's executor for the page
     * that holds the bridge now; its outcome settles call {@code r.k} of that page.
     *
     * @throws Refused the panel is destroyed, the page has {@link BridgeMethod#ASYNC_PENDING_PER_PAGE} calls pending,
     *                 or the plugin's executor is full
     */
    void start(BridgeDispatch d, BridgeSurface.Exposed e, BridgeDispatch.Call call, JSObject r)
    {
        Objects.requireNonNull(r, "r");
        // The call's number in the page's list. r itself is used only now: WebKit doesn't keep a page object handed to
        // Java usable after the call, so the result goes back by number (BridgeSurface.resultScript).
        final Object kv = r.getMember("k");
        if (!(kv instanceof Number kn)) throw new Refused(d.name() + "." + e.name() + ": not a call of the runtime's page object");
        final int k = kn.intValue();
        final int pg = page.getAsInt();
        final String what = d.name() + "." + e.name();
        int pending = 0;
        for (Pending p : live)
        {
            if (p.page == pg) pending++;
        }
        if (pending >= pendingPerPage)
        {
            throw new Refused(what + ": too many async calls pending (" + pending + "); wait for some to settle");
        }
        final Pending p = new Pending(this, what, d.name(), e.timeoutMillis(), e.returnsVoid(), pg, k);
        synchronized (this)
        {
            if (closed) throw new Refused(what + ": the panel is destroyed");
            if (lease == null) lease = BridgeExecutors.acquire(owner);
            live.add(p);
            try
            {
                p.future = lease.executor().submit(() -> p.run(call));
            } catch (RejectedExecutionException x)
            {
                live.remove(p);
                throw new Refused(what + ": the plugin's bridge threads are busy (" + BridgeExecutors.QUEUE
                        + " calls waiting); try again later");
            }
        }
        p.timeout = TIMER.schedule(p::timeOut, e.timeoutMillis(), TimeUnit.MILLISECONDS);
    }

    /** JavaFX thread, before a new page gets the bridge: the old page's calls can only be dropped, so stop them. */
    void pageChanged()
    {
        cancelAll();
    }

    /** {@code destroy()} (EDT, then the JavaFX thread again): cancels every call and releases the executor. Idempotent. */
    void close()
    {
        final BridgeExecutors.Lease l;
        synchronized (this)
        {
            closed = true;
            l = lease;
            lease = null;
        }
        cancelAll();
        if (l != null) l.close();
    }

    private void cancelAll()
    {
        for (Pending p : live)
        {
            if (!end(p, true)) continue; // delivered or dropped meanwhile
            if (p.settled.compareAndSet(false, true)) p.stop(); // still running: no result will come
        }
    }

    /**
     * Ends call {@code p} exactly once, whoever gets there first: its delivery ({@code dropped} false), or its drop by
     * a new page, destroy() or a delivery to a page that is gone. A dropped call is counted in {@link #discarded} before
     * it leaves {@link #pending}, so a reader that sees a call no longer pending also sees it counted (#288). Any
     * thread; false if {@code p} had already ended.
     */
    private boolean end(Pending p, boolean dropped)
    {
        if (!p.done.compareAndSet(false, true)) return false;
        if (dropped) discarded.incrementAndGet();
        live.remove(p);
        return true;
    }

    /**
     * Calls started and not yet delivered or dropped. Any thread. Once a call leaves this count, a drop of it is
     * already in {@link #discarded()} (#288).
     */
    int pending()
    {
        return live.size();
    }

    /** Results dropped because their page or panel was gone. Any thread. */
    long discarded()
    {
        return discarded.get();
    }

    /** Calls rejected by their timeout. Any thread. */
    long timedOut()
    {
        return timedOut.get();
    }

    /**
     * One call. Static, not an inner class: TAKX indexes the plugin jar that bundles the runtime with Jandex 2.4.3,
     * which fails on an inner class's constructor here (JandexIndexTest).
     */
    private static final class Pending implements Result
    {
        final AsyncCalls calls;
        final String what;
        final long timeoutMillis;
        final boolean returnsVoid;
        final int page;
        final String tag; // the bridge's JS name, which its page object's listener knows
        final int k; // the call's number in the page's list
        final AtomicBoolean settled = new AtomicBoolean();
        final AtomicBoolean done = new AtomicBoolean(); // delivered or dropped (AsyncCalls#end)
        volatile Future<?> future;
        volatile ScheduledFuture<?> timeout;
        private volatile boolean ok;
        private volatile Object value;

        Pending(AsyncCalls calls, String what, String tag, long timeoutMillis, boolean returnsVoid, int page, int k)
        {
            this.calls = calls;
            this.what = what;
            this.tag = tag;
            this.timeoutMillis = timeoutMillis;
            this.returnsVoid = returnsVoid;
            this.page = page;
            this.k = k;
        }

        /** The plugin's bridge thread. */
        void run(BridgeDispatch.Call call)
        {
            if (settled.get()) return; // timed out or cancelled while it waited for a thread
            Object v;
            boolean good;
            try
            {
                v = call.run();
                good = true;
                if (v instanceof JSObject)
                {
                    v = what + " returned a JS object; an async method returns JSON text";
                    good = false;
                }
            } catch (Throwable t)
            {
                settle(false, String.valueOf(t));
                if (t instanceof VirtualMachineError vm && !(t instanceof StackOverflowError)) throw vm;
                return;
            }
            settle(good, v);
        }

        /** The timer thread. */
        void timeOut()
        {
            if (!settled.compareAndSet(false, true)) return;
            calls.timedOut.incrementAndGet();
            ReactiveRuntime.log.warn("[takx-reactive] {}: async bridge call window.{} timed out after {} ms; the "
                    + "page's promise is rejected and the call interrupted", calls.owner, what, timeoutMillis);
            final Future<?> f = future;
            if (f != null) f.cancel(true);
            send(false, what + " timed out after " + timeoutMillis + " ms");
        }

        private void settle(boolean good, Object v)
        {
            if (!settled.compareAndSet(false, true)) return;
            final ScheduledFuture<?> t = timeout;
            if (t != null) t.cancel(false);
            send(good, v);
        }

        private void send(boolean good, Object v)
        {
            this.ok = good;
            this.value = v;
            calls.delivery.deliver(page, this);
        }

        /** Cancelled: never delivered. */
        void stop()
        {
            final ScheduledFuture<?> t = timeout;
            if (t != null) t.cancel(false);
            final Future<?> f = future;
            if (f != null) f.cancel(true);
        }

        @Override
        public boolean claim()
        {
            // False if a new page or destroy() dropped it after it settled; that drop counted it.
            return calls.end(this, false);
        }

        @Override
        public String script()
        {
            // A void method's promise resolves undefined, as its synchronous call returns.
            return BridgeSurface.resultScript(tag, k, ok, ok && returnsVoid, value);
        }

        @Override
        public void discard()
        {
            // Counted once, here or by the drop that came first: before #288 a call a new page dropped after it
            // settled, whose delivery then found its page gone, was counted by neither.
            calls.end(this, true);
        }
    }
}
