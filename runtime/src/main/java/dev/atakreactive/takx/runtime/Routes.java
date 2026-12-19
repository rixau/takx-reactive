package dev.atakreactive.takx.runtime;

import com.sun.net.httpserver.HttpExchange;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * One asset server's plugin routes (#227): which {@link RouteHandler} answers which path prefix, and the bounded
 * executor they run on.
 * <ul>
 *   <li><b>Lifetime.</b> Each panel ({@code holder}, its {@link AssetServers.Lease}) adds its routes when it takes the
 *   server and removes them when it lets go. A route stays while any panel that added it holds the server, so with the
 *   last lease released the table is empty: the server, kept for the rest of the TAKX run, holds no handler (and no
 *   class loader of a stopped plugin), its executor is shut down, requests still in flight get {@code 503} and new
 *   ones fall through to the bundle ({@code 404}).</li>
 *   <li><b>Conflicts.</b> Two panels of one server may add the same prefix only with the same handler object and
 *   timeout; anything else is refused before the second panel takes the server.</li>
 *   <li><b>Threads.</b> Handlers run on this table's own pool ({@link ReactivePanel#ROUTE_THREADS} named daemon
 *   threads, a queue of {@link #QUEUE}), never on the two asset threads, the JavaFX thread or the EDT. The asset
 *   thread hands the exchange over and returns at once, so a slow handler never holds a thread the bundle needs.
 *   A full queue is {@code 503}; a handler past its timeout is {@code 504} (its thread interrupted); a handler that
 *   throws is {@code 500}.</li>
 * </ul>
 * Matching is lock-free (an immutable snapshot, longest prefix first).
 */
final class Routes
{
    /** Requests waiting for a route thread, per asset server; one more is {@code 503}. */
    static final int QUEUE = ReactivePanel.ROUTE_QUEUE;
    private static final long KEEP_ALIVE_SECONDS = 30;
    private static final int MAX_PREFIX = 128;
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9._-]+");
    private static final int LOG_FIRST = 20;
    private static final int LOG_EVERY = 100;

    /** Timeouts of every server's route calls: one daemon thread, which ends when idle. */
    private static final ScheduledThreadPoolExecutor timeouts = new ScheduledThreadPoolExecutor(1, r -> {
        final Thread t = new Thread(r, "takx-reactive-route-timeouts");
        t.setDaemon(true);
        return t;
    });

    static
    {
        timeouts.setRemoveOnCancelPolicy(true); // a finished call's timeout task (and its handler) goes at once
        timeouts.setKeepAliveTime(KEEP_ALIVE_SECONDS, TimeUnit.SECONDS);
        timeouts.allowCoreThreadTimeOut(true);
    }

    /** A prefix, its handler and its timeout, as a panel's builder registered them. */
    record Route(String prefix, RouteHandler handler, long timeoutMillis)
    {
        Route
        {
            checkPrefix(prefix);
            Objects.requireNonNull(handler, "handler");
            if (timeoutMillis < 1 || timeoutMillis > ReactivePanel.MAX_ROUTE_TIMEOUT_MILLIS)
            {
                throw new IllegalArgumentException("route timeout must be 1.." + ReactivePanel.MAX_ROUTE_TIMEOUT_MILLIS
                        + " ms: " + timeoutMillis);
            }
        }

        boolean sameAs(Route o)
        {
            return o.handler == handler && o.timeoutMillis == timeoutMillis;
        }
    }

    /** A request path matched to a route: the route and the path below its prefix. */
    record Match(Route route, String below)
    {
    }

    private static final class Entry
    {
        final Route route;
        final Set<Object> holders = Collections.newSetFromMap(new IdentityHashMap<>());

        Entry(Route route)
        {
            this.route = route;
        }
    }

    private static final AtomicInteger threadIds = new AtomicInteger();

    private final String owner;
    private final Map<String, Entry> entries = new LinkedHashMap<>(); // guarded by this
    private volatile List<Route> table = List.of(); // longest prefix first
    private ThreadPoolExecutor executor; // guarded by this; null while the table is empty
    private final Set<Call> inFlight = Collections.newSetFromMap(new IdentityHashMap<>()); // guarded by this
    private final AtomicLong warnings = new AtomicLong();

    Routes(String owner)
    {
        this.owner = owner;
    }

    /**
     * Checks a prefix: starts and ends with {@code /}, at least one segment, each of {@code [A-Za-z0-9._-]} and not
     * {@code .} or {@code ..}, at most {@value #MAX_PREFIX} characters, and nothing of the runtime's own
     * ({@code /__takx...}, which holds the dev-server waiting page).
     *
     * @throws IllegalArgumentException if it isn't one
     */
    static String checkPrefix(String prefix)
    {
        if (prefix == null || prefix.length() < 3 || prefix.length() > MAX_PREFIX || !prefix.startsWith("/")
                || !prefix.endsWith("/"))
        {
            throw new IllegalArgumentException("route prefix must start and end with '/', have at least one segment "
                    + "and at most " + MAX_PREFIX + " characters: " + prefix);
        }
        for (String s : prefix.substring(1, prefix.length() - 1).split("/", -1))
        {
            if (!SEGMENT.matcher(s).matches() || s.equals(".") || s.equals(".."))
            {
                throw new IllegalArgumentException("route prefix segments must be [A-Za-z0-9._-]+ and not '.' or "
                        + "'..': " + prefix);
            }
        }
        if (prefix.startsWith("/__takx") || DevServerWait.handles(prefix))
        {
            throw new IllegalArgumentException("route prefix " + prefix + " is reserved by the runtime (/__takx...)");
        }
        return prefix;
    }

    /**
     * Adds {@code holder}'s routes, all or none.
     *
     * @throws IllegalStateException another holder has one of the prefixes with another handler or timeout
     */
    synchronized void add(Object holder, List<Route> routes)
    {
        for (Route r : routes)
        {
            final Entry e = entries.get(r.prefix());
            if (e != null && !e.route.sameAs(r))
            {
                throw new IllegalStateException("route " + r.prefix() + " of plugin " + owner + " is already "
                        + "registered by another panel of the same asset server with a different handler or timeout; "
                        + "panels sharing a web root must register the same handler object for a prefix");
            }
        }
        for (Route r : routes)
        {
            entries.computeIfAbsent(r.prefix(), p -> new Entry(r)).holders.add(holder);
        }
        if (!routes.isEmpty()) publish();
    }

    /** Removes {@code holder} from its routes; a route no holder has left is dropped. */
    void remove(Object holder)
    {
        final List<Call> aborted;
        synchronized (this)
        {
            boolean changed = false;
            for (var it = entries.values().iterator(); it.hasNext(); )
            {
                final Entry e = it.next();
                if (e.holders.remove(holder) && e.holders.isEmpty())
                {
                    it.remove();
                    changed = true;
                }
            }
            if (!changed) return;
            aborted = publish();
        }
        for (Call c : aborted) c.abort();
    }

    /** Drops every route (the server is closing). */
    void clear()
    {
        final List<Call> aborted;
        synchronized (this)
        {
            entries.clear();
            aborted = publish();
        }
        for (Call c : aborted) c.abort();
    }

    /** Guarded by this: rebuilds the snapshot; with no routes left, shuts the executor down and returns its calls. */
    private List<Call> publish()
    {
        final List<Route> t = new ArrayList<>();
        for (Entry e : entries.values()) t.add(e.route);
        t.sort(Comparator.comparingInt((Route r) -> r.prefix().length()).reversed());
        table = List.copyOf(t);
        if (!t.isEmpty())
        {
            if (executor == null) executor = newExecutor();
            return List.of();
        }
        // Claim every call still unanswered before any handler thread is interrupted (#277): a handler that sees the
        // interrupt then finds its call answered and never writes, and no thread is interrupted while it writes its
        // own answer (that closes the connection, and a client retrying the GET would get the bundle's 404).
        final List<Call> calls = new ArrayList<>();
        for (Call c : inFlight)
        {
            if (c.claim()) calls.add(c);
        }
        inFlight.clear();
        if (executor != null)
        {
            executor.shutdown(); // never interrupts a running handler; queued calls are claimed and return at once
            executor = null;
            ReactiveRuntime.log.info("[takx-reactive] asset server {}: no routes left; route threads stopped", owner);
        }
        return calls;
    }

    private ThreadPoolExecutor newExecutor()
    {
        final String name = "takx-reactive-" + owner + "-route-";
        final ThreadPoolExecutor x = new ThreadPoolExecutor(ReactivePanel.ROUTE_THREADS, ReactivePanel.ROUTE_THREADS,
                KEEP_ALIVE_SECONDS, TimeUnit.SECONDS, new ArrayBlockingQueue<>(QUEUE), r -> {
            final Thread th = new Thread(r, name + threadIds.incrementAndGet());
            th.setDaemon(true);
            th.setContextClassLoader(Routes.class.getClassLoader()); // never pin the creating thread's loader
            return th;
        });
        x.allowCoreThreadTimeOut(true);
        return x;
    }

    /** Requests waiting for a route thread (tests). */
    synchronized int queued()
    {
        return executor == null ? 0 : executor.getQueue().size();
    }

    /** The registered prefixes, longest first (tests, diagnostics). */
    List<String> prefixes()
    {
        return table.stream().map(Route::prefix).toList();
    }

    /** The route for a request path after the session token ({@code /x/icon/42}), or null. Any thread. */
    Match match(String rest)
    {
        if (rest == null) return null;
        for (Route r : table)
        {
            if (rest.startsWith(r.prefix())) return new Match(r, rest.substring(r.prefix().length()));
        }
        return null;
    }

    /** True if {@code rest} (a decoded path after the session token) would be answered by a route. Any thread. */
    boolean isRoute(String rest)
    {
        return match(rest) != null;
    }

    /**
     * True if {@code url} is a URL of {@code server} that one of its routes answers. Decodes the path the way the
     * server does ({@code URI.getPath()}), so an encoded spelling of a route path is still a route. Any thread.
     */
    static boolean isRouteUrl(AssetServer server, String url)
    {
        if (url == null || server == null) return false;
        final URI u;
        try
        {
            u = new URI(url);
        } catch (URISyntaxException e)
        {
            return false;
        }
        if (u.getScheme() == null || u.getHost() == null || !"http".equalsIgnoreCase(u.getScheme())) return false;
        if (!u.getHost().equals("127.0.0.1") || u.getPort() != server.port()) return false;
        return server.routes().isRoute(server.token().strip(u.getPath()));
    }

    /**
     * Asset thread: hands {@code ex} to {@code m}'s handler on a route thread and returns null at once (the route
     * answers and closes the exchange later), or returns the answer to send now (405, 400, 404, 503).
     */
    AssetRouter.Response dispatch(AssetServer server, HttpExchange ex, String method, String path, Match m,
                                  String rawQuery)
    {
        if (!"GET".equals(method) && !"HEAD".equals(method)) return AssetRouter.Response.text(405, "method not allowed");
        final String below = m.below();
        if (!below.isEmpty() && !AssetRouter.safeRelative(below)) return AssetRouter.Response.text(400, "bad path");
        final Call call = new Call(this, server, ex, method, path, m.route(), new RouteRequest(method, below, rawQuery));
        synchronized (this)
        {
            final ThreadPoolExecutor x = executor;
            if (x == null || table.stream().noneMatch(r -> r == m.route()))
            {
                return AssetRouter.Response.text(404, "not found"); // removed meanwhile
            }
            try
            {
                inFlight.add(call);
                call.future = x.submit(call);
            } catch (RejectedExecutionException e)
            {
                inFlight.remove(call);
                warn("{} {}: route {} queue full ({} waiting) -> 503", method, NavigationLock.forLog(path),
                        m.route().prefix(), QUEUE);
                return AssetRouter.Response.text(503, "busy");
            }
            call.timeout = timeouts.schedule(call::timedOut, m.route().timeoutMillis(), TimeUnit.MILLISECONDS);
        }
        if (call.done.get()) call.timeout.cancel(false); // answered before its timeout was scheduled
        return null;
    }

    private void warn(String format, Object... args)
    {
        final long n = warnings.incrementAndGet();
        if (n <= LOG_FIRST || n % LOG_EVERY == 0)
        {
            final Object[] a = new Object[args.length + 2];
            a[0] = owner;
            System.arraycopy(args, 0, a, 1, args.length);
            a[a.length - 1] = n;
            ReactiveRuntime.log.warn("[takx-reactive] asset server {}: " + format + " ({} route warnings so far)", a);
        }
    }

    /**
     * One request handed to a route thread. Answered exactly once: by the handler, its timeout, or removal. Static, not
     * an inner class: TAKX's Jandex 2.4.3 can't write an index with this inner class and refuses the plugin jar it is in.
     */
    private static final class Call implements Runnable
    {
        private final Routes routes;
        private final AssetServer server;
        private final HttpExchange ex;
        private final String method;
        private final String path; // the full request path, with the token: log only through NavigationLock.forLog
        private final Route route;
        private final RouteRequest request;
        private final AtomicBoolean done = new AtomicBoolean();
        volatile Future<?> future;
        volatile ScheduledFuture<?> timeout;

        Call(Routes routes, AssetServer server, HttpExchange ex, String method, String path, Route route, RouteRequest request)
        {
            this.routes = routes;
            this.server = server;
            this.ex = ex;
            this.method = method;
            this.path = path;
            this.route = route;
            this.request = request;
        }

        @Override
        public void run()
        {
            if (done.get()) return;
            RouteResponse r;
            Throwable failure = null;
            final Thread t = Thread.currentThread();
            final ClassLoader ccl = t.getContextClassLoader();
            t.setContextClassLoader(route.handler().getClass().getClassLoader());
            try
            {
                r = route.handler().handle(request);
                if (r == null) r = RouteResponse.notFound();
            } catch (Throwable e)
            {
                if (done.get()) return; // timed out or removed: already answered, the interrupt is ours
                failure = e;
                r = RouteResponse.text(500, "route failed");
            } finally
            {
                t.setContextClassLoader(ccl);
            }
            if (failure != null)
            {
                ReactiveRuntime.log.warn("[takx-reactive] asset server {}: route {} failed for {} {} -> 500", routes.owner,
                        route.prefix(), method, NavigationLock.forLog(path), redact(failure));
            }
            Thread.interrupted(); // a flag the handler left set would make the socket write fail (an NIO channel)
            finish(r);
        }

        /** Takes the right to answer this call; true for exactly one caller. */
        boolean claim()
        {
            return done.compareAndSet(false, true);
        }

        /**
         * The route went and this call was {@link #claim() claimed}: stop the handler and answer 503 now. Only the
         * claimer interrupts the handler, so the interrupt never lands while the handler's thread writes an answer.
         */
        void abort()
        {
            stopHandler();
            answer(RouteResponse.text(503, "route removed"));
        }

        void timedOut()
        {
            if (!claim()) return; // answered meanwhile: its thread may be writing, so it is never interrupted
            routes.warn("route {} didn't answer {} {} within {} ms -> 504", route.prefix(), method,
                    NavigationLock.forLog(path), route.timeoutMillis());
            stopHandler();
            answer(RouteResponse.text(504, "route timed out"));
        }

        private void stopHandler()
        {
            final Future<?> f = future;
            if (f != null) f.cancel(true);
        }

        /** Sends {@code r} unless the call was already answered. */
        void finish(RouteResponse r)
        {
            if (claim()) answer(r);
        }

        /** Sends {@code r}; the caller {@link #claim() claimed} the call. */
        private void answer(RouteResponse r)
        {
            final ScheduledFuture<?> to = timeout;
            if (to != null) to.cancel(false);
            synchronized (routes)
            {
                routes.inFlight.remove(this);
            }
            server.sendRoute(ex, method, path, route.prefix(), r);
        }
    }

    /** An exception for the log, with any session token in its messages redacted. */
    private static Throwable redact(Throwable e)
    {
        final Throwable copy = new Throwable(e.getClass().getName() + ": " + SessionToken.redact(e.getMessage()));
        copy.setStackTrace(e.getStackTrace());
        return copy;
    }
}
