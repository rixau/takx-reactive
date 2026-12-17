package dev.atakreactive.takx.runtime;

import javafx.application.Platform;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The slow-call watchdog (#190): times every <b>synchronous</b> bridge call ({@link BridgeDispatch}), which runs on the
 * one JavaFX thread every panel in TAKX shares, so the log shows which plugin's method held it.
 * <ul>
 *   <li><b>Slow call.</b> A call that took {@value #WARN_PROPERTY} (default {@value #DEFAULT_WARN_MILLIS} ms) or longer
 *   logs a warning when it returns, naming the plugin, the bridge, the method and the duration. At most one warning
 *   per method per {@value #LOG_INTERVAL_PROPERTY} (default {@value #DEFAULT_LOG_INTERVAL_MILLIS} ms); the next one
 *   says how many slow calls were left out meanwhile and the longest.</li>
 *   <li><b>Hung call.</b> A call still running after {@value #HANG_PROPERTY} (default {@value #DEFAULT_HANG_MILLIS}
 *   ms, above the core bridge's 2 s EDT read timeout) is reported <i>while it runs</i>, once, by this watchdog's own
 *   thread, with the stack of the thread it runs on (the JavaFX thread) and of the EDT, so a call that never returns
 *   (#147: {@code java.awt.Desktop} on the AWT lock) still leaves a trace.</li>
 * </ul>
 * Never logs argument values or results: names and durations only. A threshold of 0 (or less) turns that part off.
 * <p>
 * Cost on a fast call: two {@code System.nanoTime()}, one small object and two volatile writes on the calling thread;
 * nothing is logged, nothing is signalled, no lock is taken. One watchdog thread for the whole runtime (a daemon,
 * started with the first bridge), which wakes every {@code hang/4} (50-500 ms) and only reads; it never waits on the
 * JavaFX thread or the EDT, and its work per wake is bounded ({@link #MAX_DEPTH} frames).
 */
final class SlowCallWatchdog
{
    static final String WARN_PROPERTY = "takx.reactive.slowCall.warnMillis";
    static final String HANG_PROPERTY = "takx.reactive.slowCall.hangMillis";
    static final String LOG_INTERVAL_PROPERTY = "takx.reactive.slowCall.logIntervalMillis";
    static final long DEFAULT_WARN_MILLIS = 250;
    static final long DEFAULT_HANG_MILLIS = 3_000;
    static final long DEFAULT_LOG_INTERVAL_MILLIS = 60_000;
    /** Nested calls (page -> Java -> page -> Java) the watchdog looks at, innermost first. */
    static final int MAX_DEPTH = 16;
    /** Methods whose rate-limit state is kept; past it, slow calls of new methods are still logged, unthrottled. */
    static final int MAX_KEYS = 4_096;
    /** Stack frames per thread in a hang report. */
    static final int MAX_STACK = 64;

    /** Where the lines go: the runtime's log in TAKX, a list in tests. */
    interface Sink
    {
        void warn(String line);
    }

    /** The runtime's: thresholds from system properties, calls tracked on the JavaFX thread, lines to the TAKX log. */
    private static final class Holder
    {
        static final SlowCallWatchdog SHARED = fromProperties(System::getProperty);
    }

    private final long warnNanos;
    private final long hangNanos;
    private final long intervalNanos;
    private final Sink sink;
    /** Which threads' calls are tracked for the hang report (the JavaFX thread: the only one WebKit calls from). */
    private final Predicate<Thread> tracked;
    /** The innermost tracked call now running; written only by the tracked thread, read by the watchdog thread. */
    private volatile Frame current;
    private final Map<String, Limit> limits = new ConcurrentHashMap<>();
    private volatile Thread thread;
    private volatile boolean closed;

    SlowCallWatchdog(long warnMillis, long hangMillis, long intervalMillis, Sink sink, Predicate<Thread> tracked)
    {
        this.warnNanos = warnMillis <= 0 ? Long.MAX_VALUE : TimeUnit.MILLISECONDS.toNanos(warnMillis);
        this.hangNanos = hangMillis <= 0 ? Long.MAX_VALUE : TimeUnit.MILLISECONDS.toNanos(hangMillis);
        this.intervalNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0, intervalMillis));
        this.sink = sink;
        this.tracked = tracked;
    }

    /** The runtime's one watchdog. */
    static SlowCallWatchdog shared()
    {
        return Holder.SHARED;
    }

    static SlowCallWatchdog fromProperties(Function<String, String> props)
    {
        final long warn = millis(props, WARN_PROPERTY, DEFAULT_WARN_MILLIS);
        final long hang = millis(props, HANG_PROPERTY, DEFAULT_HANG_MILLIS);
        final long interval = millis(props, LOG_INTERVAL_PROPERTY, DEFAULT_LOG_INTERVAL_MILLIS);
        final SlowCallWatchdog w = new SlowCallWatchdog(warn, hang, interval, ReactiveRuntime.log::warn,
                SlowCallWatchdog::isFxThread);
        ReactiveRuntime.log.info("[takx-reactive] slow-call watchdog: warn at {}, report as hung at {}, one warning per "
                + "method per {} ms ({}, {}, {})", warn > 0 ? warn + " ms" : "off", hang > 0 ? hang + " ms" : "off",
                interval, WARN_PROPERTY, HANG_PROPERTY, LOG_INTERVAL_PROPERTY);
        return w;
    }

    private static volatile Thread fxThread;

    /**
     * True on the JavaFX thread. Remembers it after the first yes: one compare per call, never {@code Toolkit}'s
     * synchronized lookup (the JavaFX thread never changes: the runtime never exits the toolkit).
     */
    static boolean isFxThread(Thread t)
    {
        final Thread fx = fxThread;
        if (fx != null) return fx == t;
        if (!Platform.isFxApplicationThread()) return false;
        fxThread = t;
        return true;
    }

    /** A property in milliseconds: its value if it is a whole number, else (and logged) the default. */
    static long millis(Function<String, String> props, String name, long def)
    {
        final String v = props.apply(name);
        if (v == null || v.isBlank()) return def;
        try
        {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] {}={} is not a whole number of milliseconds; using {}", name, v, def);
            return def;
        }
    }

    long warnMillis()
    {
        return warnNanos == Long.MAX_VALUE ? 0 : TimeUnit.NANOSECONDS.toMillis(warnNanos);
    }

    long hangMillis()
    {
        return hangNanos == Long.MAX_VALUE ? 0 : TimeUnit.NANOSECONDS.toMillis(hangNanos);
    }

    /** Starts the watchdog thread if hang reports are on and it isn't running. Any thread; idempotent. */
    void ensureStarted()
    {
        if (thread != null || hangNanos == Long.MAX_VALUE || closed) return;
        synchronized (this)
        {
            if (thread != null || closed) return;
            final Thread t = new Thread(this::watch, "takx-reactive-slow-call-watchdog");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY);
            thread = t;
            t.start();
        }
    }

    /** Tests: stops this watchdog's thread. The runtime's is never stopped (a daemon, idle but for a timed sleep). */
    void close()
    {
        closed = true;
        final Thread t = thread;
        if (t != null) t.interrupt();
    }

    /** Before a synchronous call: its frame, for {@link #exit}. The calling thread. */
    Frame enter(BridgeDispatch d, String method)
    {
        final Thread t = Thread.currentThread();
        final boolean track = hangNanos != Long.MAX_VALUE && tracked.test(t);
        final Frame f = new Frame(d, method, t, track ? current : null, track, System.nanoTime());
        if (track) current = f;
        return f;
    }

    /** After it, whatever it did: logs it if it was slow. The calling thread, the one that entered it. */
    void exit(Frame f)
    {
        final long ns = System.nanoTime() - f.start;
        if (f.tracked) current = f.parent;
        if (ns >= warnNanos || f.reported) slow(f, ns);
    }

    private void slow(Frame f, long ns)
    {
        final long ms = TimeUnit.NANOSECONDS.toMillis(ns);
        final String where = f.dispatch.owner() + ": slow synchronous bridge call " + f.dispatch.name() + "." + f.method;
        if (f.reported)
        {
            // Reported as hung while it ran: its end is always logged, so the report never dangles.
            sink.warn("[takx-reactive] " + where + " returned after " + ms + " ms on " + f.thread.getName()
                    + " (it was reported as still running at " + hangMillis() + " ms)");
            return;
        }
        String extra = "";
        if (intervalNanos > 0)
        {
            final String key = f.dispatch.owner() + "\u0000" + f.dispatch.name() + "\u0000" + f.method;
            Limit l = limits.get(key);
            if (l == null && limits.size() < MAX_KEYS) l = limits.computeIfAbsent(key, k -> new Limit());
            if (l != null)
            {
                synchronized (l)
                {
                    final long now = System.nanoTime();
                    if (l.logged && now - l.lastNanos < intervalNanos)
                    {
                        l.skipped++;
                        l.skippedMaxNanos = Math.max(l.skippedMaxNanos, ns);
                        return;
                    }
                    if (l.skipped > 0)
                    {
                        extra = "; " + l.skipped + " more slow call" + (l.skipped == 1 ? "" : "s") + " of it since the "
                                + "last warning, up to " + TimeUnit.NANOSECONDS.toMillis(l.skippedMaxNanos) + " ms";
                    }
                    l.logged = true;
                    l.lastNanos = now;
                    l.skipped = 0;
                    l.skippedMaxNanos = 0;
                }
            }
        }
        sink.warn("[takx-reactive] " + where + " took " + ms + " ms on " + f.thread.getName() + " (warning at "
                + warnMillis() + " ms)" + extra + ". " + advice(f.dispatch.name()));
    }

    private static String advice(String bridge)
    {
        if (BridgeInjector.BRIDGE_GLOBAL.equals(bridge))
        {
            return "Every panel's rendering waited for it; a core bridge read waits for the EDT (up to 2 s), so the "
                    + "EDT was busy or blocked";
        }
        return "Every panel's rendering waited for it: do I/O or anything that blocks in a @BridgeMethod(async = true) "
                + "method, and never call AWT from a synchronous one (README, \"Custom bridges\"; #190)";
    }

    /** The watchdog thread: wakes every hang/4 (50-500 ms), reports tracked calls past the hang threshold, once. */
    private void watch()
    {
        final long period = Math.max(50, Math.min(500, TimeUnit.NANOSECONDS.toMillis(hangNanos) / 4));
        while (!closed)
        {
            try
            {
                Thread.sleep(period);
            } catch (InterruptedException e)
            {
                if (closed) return;
            }
            try
            {
                check(System.nanoTime());
            } catch (RuntimeException | Error e)
            {
                // Never let a bad stack read end the watchdog.
                ReactiveRuntime.log.warn("[takx-reactive] slow-call watchdog: {}", String.valueOf(e));
            }
        }
    }

    /**
     * One pass: one report per freeze of the tracked thread. If any call on the running chain was already reported,
     * nothing (a hung call that re-entered the page and then hangs in an inner call is still the same freeze); else the
     * innermost call past the hang threshold is reported. Watchdog thread.
     */
    void check(long now)
    {
        Frame hung = null;
        Frame f = current;
        for (int depth = 0; f != null && depth < MAX_DEPTH; depth++, f = f.parent)
        {
            if (f.reported) return;
            if (hung == null && now - f.start >= hangNanos) hung = f;
        }
        if (hung == null) return;
        hung.reported = true;
        report(hung, TimeUnit.NANOSECONDS.toMillis(now - hung.start));
    }

    private void report(Frame f, long ms)
    {
        final StringBuilder b = new StringBuilder(4_096);
        b.append("[takx-reactive] ").append(f.dispatch.owner()).append(": synchronous bridge call ")
                .append(f.dispatch.name()).append('.').append(f.method).append(" is still running after ").append(ms)
                .append(" ms on ").append(f.thread.getName()).append(" (reported at ").append(hangMillis())
                .append(" ms): every panel is frozen until it returns. Never call AWT (java.awt.Desktop, Toolkit, "
                        + "JOptionPane) or blocking I/O from a synchronous bridge method (#147, #190).");
        stack(b, f.thread.getName(), f.thread.getStackTrace());
        final Thread edt = edt();
        if (edt != null && edt != f.thread) stack(b, edt.getName() + " (the EDT)", edt.getStackTrace());
        sink.warn(b.toString());
    }

    private static void stack(StringBuilder b, String name, StackTraceElement[] st)
    {
        b.append("\n  ").append(name).append(" stack:");
        if (st.length == 0) b.append(" (not available)");
        for (int i = 0; i < st.length && i < MAX_STACK; i++) b.append("\n    at ").append(st[i]);
        if (st.length > MAX_STACK) b.append("\n    ... ").append(st.length - MAX_STACK).append(" more");
    }

    /** TAKX's EDT, by name; only on a hang report. Never asks the EDT anything. */
    private static Thread edt()
    {
        for (Thread t : Thread.getAllStackTraces().keySet())
        {
            if (t.getName().startsWith("AWT-EventQueue-")) return t;
        }
        return null;
    }

    /** One synchronous call in flight. */
    static final class Frame
    {
        final BridgeDispatch dispatch;
        final String method;
        final Thread thread;
        final Frame parent;
        final boolean tracked;
        final long start;
        /** Set by the watchdog thread once it reported this call as hung. */
        volatile boolean reported;

        Frame(BridgeDispatch dispatch, String method, Thread thread, Frame parent, boolean tracked, long start)
        {
            this.dispatch = dispatch;
            this.method = method;
            this.thread = thread;
            this.parent = parent;
            this.tracked = tracked;
            this.start = start;
        }
    }

    /** One method's rate limit. Guarded by itself. */
    private static final class Limit
    {
        boolean logged;
        long lastNanos;
        int skipped;
        long skippedMaxNanos;
    }
}
