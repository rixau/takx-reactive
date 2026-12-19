package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.javafx.HostRegistration;
import dev.atakreactive.takx.javafx.TakxJavaFx;
import javafx.application.Platform;
import javafx.scene.web.WebView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Routes WebView console output to the TAKX log, tagged with the plugin and the panel that own the WebView.
 * <p>
 * {@code WebConsoleListener.setDefaultListener} is one global handler per JVM, and every plugin bundles its own copy
 * of this runtime, so the listener is the JavaFX host's (#302, #304): each panel's WebView is registered with
 * {@link TakxJavaFx#routeConsole}, and the host hands that WebView's messages, raw, to this copy, which looks up the
 * owner here. Escaping, cutting, rate limits and redaction stay in each copy. A WebView no copy routes is logged by
 * the host as {@code [console:unknown/unknown]}. App plugins never install their own listener: a second
 * {@code setDefaultListener} would silently replace the host's for every plugin.
 * <p>
 * One page can't affect another's logging (#10):
 * <ul>
 *   <li>the tag comes from the WebView the message came from, never from the message;</li>
 *   <li>line breaks and other control characters in the message and source are escaped, so a page can't start a
 *   new log line that looks like another plugin's {@code [console:...]} line;</li>
 *   <li>each panel may log at most {@link #MAX_LINES_PER_SECOND} lines a second; the rest are dropped and counted,
 *   so a page in a {@code console.log} loop can't flood the shared TAKX log. One line says how many, written when
 *   the panel next logs after its second, by a timer about a second later if it doesn't, or when it is
 *   unregistered (destroyed), whichever comes first;</li>
 *   <li>messages are cut at {@link #MAX_MESSAGE} characters;</li>
 *   <li>URLs of the panel's own origin lose their query and fragment, in the message and the source (#261): WebKit
 *   quotes a refused request's full URL ("Refused to execute script from '...?q=...'"), and a plugin route's query
 *   is the page's and the handler's data (#227). Other text, other origins' URLs included, is kept. The sink still
 *   redacts the session token.</li>
 * </ul>
 * The routing table is keyed by the view object (weakly, so a forgotten registration can't keep a WebView alive)
 * and is only touched on the JavaFX thread, where WebKit calls the listener. Each route holds its host registration
 * strongly (the host holds it weakly) until {@link #unregister}, or until the WebView is collected.
 */
final class ConsoleRouter
{
    /** Runs a task on the JavaFX thread about one rate-limit window from now. Never blocks the caller. */
    interface Scheduler
    {
        void later(Runnable fxTask);
    }

    /** Receives one console message, already escaped and cut. */
    interface Sink
    {
        void accept(String owner, String panel, String message, String source, int line);
    }

    /** Logs to the TAKX log as {@code [console:<owner>/<panel>] message (source:line)}. */
    static final Sink LOG = new Sink()
    {
        private final Logger console = LoggerFactory.getLogger("takx-reactive-console");

        @Override
        public void accept(String owner, String panel, String message, String source, int line)
        {
            console.info("{}", logLine(owner, panel, message, source, line));
        }
    };

    /** {@link #LOG}'s line. Script URLs and location.href hold the session token; never log it in full. */
    static String logLine(String owner, String panel, String message, String source, int line)
    {
        return "[console:" + owner + "/" + panel + "] " + SessionToken.redact(message) + " ("
                + SessionToken.redact(source) + ":" + line + ")";
    }

    static final String UNKNOWN_OWNER = "unknown";
    static final int MAX_LINES_PER_SECOND = 200;
    static final int MAX_MESSAGE = 4_000;
    private static final int MAX_SOURCE = 500;
    private static final long WINDOW_NANOS = 1_000_000_000L;

    /** One WebView's route, with its rate-limit window. FX thread only. */
    private static final class Route
    {
        final String owner;
        final String panel;
        final String origin; // scheme://host:port whose URLs lose their query, or null
        final Sink sink;
        /** The host's console route of this WebView ({@link #registerWithHost}), or null. */
        HostRegistration hostRoute;
        long windowStart = Long.MIN_VALUE;
        int inWindow;
        long dropped;

        Route(String owner, String panel, String origin, Sink sink)
        {
            this.owner = owner;
            this.panel = panel;
            this.origin = origin;
            this.sink = sink;
        }
    }

    private static final ConsoleRouter INSTANCE = new ConsoleRouter(LOG);

    private final Map<Object, Route> routes = new WeakHashMap<>();
    private final Map<String, AtomicLong> counts = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> panelCounts = new ConcurrentHashMap<>();
    private final AtomicLong droppedTotal = new AtomicLong();
    private final Route unknown;
    private final LongSupplier clock;
    private final Scheduler scheduler;
    private final Set<Route> pending = Collections.newSetFromMap(new IdentityHashMap<>()); // FX thread: unreported drops

    ConsoleRouter(Sink fallback)
    {
        this(fallback, System::nanoTime, ConsoleRouter::flushLater);
    }

    ConsoleRouter(Sink fallback, LongSupplier nanoClock, Scheduler scheduler)
    {
        this.unknown = new Route(UNKNOWN_OWNER, UNKNOWN_OWNER, null, fallback);
        this.clock = nanoClock;
        this.scheduler = scheduler;
    }

    private static ScheduledThreadPoolExecutor flushTimer; // created on the first drop; its thread idles out

    /** The default {@link Scheduler}: a daemon timer that hands the task to the JavaFX thread with runLater. */
    private static synchronized void flushLater(Runnable fxTask)
    {
        if (flushTimer == null)
        {
            flushTimer = new ScheduledThreadPoolExecutor(1, r -> {
                final Thread t = new Thread(r, "takx-reactive-console-flush");
                t.setDaemon(true);
                return t;
            });
            flushTimer.setKeepAliveTime(5, TimeUnit.SECONDS);
            flushTimer.allowCoreThreadTimeOut(true);
        }
        flushTimer.schedule(() -> Platform.runLater(fxTask), WINDOW_NANOS + 100_000_000L, TimeUnit.NANOSECONDS);
    }

    static ConsoleRouter instance()
    {
        return INSTANCE;
    }

    /** Routes the console of {@code view} to {@code sink}, tagged with {@code owner} and {@code panel}. */
    void register(Object view, String owner, String panel, Sink sink)
    {
        register(view, owner, panel, null, sink);
    }

    /**
     * Routes the console of {@code view} to {@code sink}, tagged with {@code owner} and {@code panel}; URLs of
     * {@code origin} ({@code scheme://host:port}, the panel's page origin, or null for none) reach the sink without
     * their query and fragment.
     */
    void register(Object view, String owner, String panel, String origin, Sink sink)
    {
        routes.put(view, new Route(owner, panel, origin, sink));
    }

    /**
     * {@link #register(Object, String, String, String, Sink)}, and asks the JavaFX host to hand {@code view}'s console
     * to this router ({@link TakxJavaFx#routeConsole}). FX thread, before the WebView's first load.
     */
    void registerWithHost(WebView view, String owner, String panel, String origin, Sink sink)
    {
        final Route r = new Route(owner, panel, origin, sink);
        routes.put(view, r);
        // The sink is handed the WebView by the host; it must not capture it, or the route (a value of the weak
        // table, which holds the registration) would keep its own key alive.
        r.hostRoute = TakxJavaFx.routeConsole(view, this::fromHost);
    }

    /** The host's console sink: FX thread, raw text. */
    private void fromHost(WebView view, String message, int line, String source)
    {
        route(view, message, source, line);
    }

    /** Stops routing {@code view}, first reporting any lines its rate limit dropped. FX thread. */
    void unregister(Object view)
    {
        final Route r = routes.remove(view);
        if (r == null) return;
        reportDropped(r);
        if (r.hostRoute != null) r.hostRoute.close();
    }

    /** Delivers one message to the view's owner; unregistered views go to the fallback as {@code unknown}. */
    void route(Object view, String message, String source, int line)
    {
        final Route r = routes.getOrDefault(view, unknown);
        final long now = clock.getAsLong();
        if (r.windowStart == Long.MIN_VALUE || now - r.windowStart >= WINDOW_NANOS)
        {
            reportDropped(r);
            r.windowStart = now;
            r.inWindow = 0;
        }
        if (++r.inWindow > MAX_LINES_PER_SECOND)
        {
            r.dropped++;
            droppedTotal.incrementAndGet();
            if (pending.add(r)) scheduler.later(this::flushDue); // reported even if the page goes quiet
            return;
        }
        deliver(r, escape(withoutQueries(trimLineEnd(message), r.origin), MAX_MESSAGE),
                escape(withoutQueries(source, r.origin), MAX_SOURCE), line);
    }

    /** FX thread (the timer's task): reports drops of every panel whose window has ended. */
    void flushDue()
    {
        final long now = clock.getAsLong();
        for (Route r : new ArrayList<>(pending))
        {
            if (now - r.windowStart >= WINDOW_NANOS) reportDropped(r);
        }
        if (!pending.isEmpty()) scheduler.later(this::flushDue);
    }

    /** Writes the "N lines dropped" line for {@code r}, if it dropped any since the last one. FX thread. */
    private void reportDropped(Route r)
    {
        pending.remove(r);
        if (r.dropped == 0) return;
        final long n = r.dropped;
        r.dropped = 0;
        deliver(r, "[takx-reactive] " + n + " console line(s) dropped: over " + MAX_LINES_PER_SECOND + " a second",
                "", 0);
    }

    private void deliver(Route r, String message, String source, int line)
    {
        counts.computeIfAbsent(r.owner, k -> new AtomicLong()).incrementAndGet();
        panelCounts.computeIfAbsent(r.owner + "/" + r.panel, k -> new AtomicLong()).incrementAndGet();
        try
        {
            r.sink.accept(r.owner, r.panel, message, source, line);
        } catch (RuntimeException e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] console sink for {}/{} failed", r.owner, r.panel, e);
        }
    }

    /** WebKit ends some messages (CSP warnings) with a line break; drop trailing ones rather than escape them. */
    private static String trimLineEnd(String s)
    {
        if (s == null) return null;
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '\n' || s.charAt(end - 1) == '\r')) end--;
        return s.substring(0, end);
    }

    /**
     * {@code text} with the query and fragment of every URL of {@code origin} replaced by {@code ?…} (#261), like
     * {@link NavigationLock#forLogWithoutQuery}. A URL of the origin starts with it (scheme and host compared without
     * case) followed by {@code /}, {@code ?}, {@code #} or the end, so {@code :4123} never matches {@code :41234}; it
     * ends at whitespace, a quote or {@code <>}, which WebKit percent-encodes inside a URL. Sentence punctuation right
     * before that end is kept. An origin on its scheme's default port ({@code http} 80, {@code https} 443) also
     * matches without the port, as WebKit quotes such URLs. Everything else is unchanged; {@code null} origin or text
     * returns {@code text}.
     */
    static String withoutQueries(String text, String origin)
    {
        if (text == null || origin == null || origin.isEmpty()) return text;
        final String out = withoutQueriesOf(text, origin);
        final String lower = origin.toLowerCase(java.util.Locale.ROOT);
        String bare = null;
        if (lower.startsWith("http://") && lower.endsWith(":80")) bare = origin.substring(0, origin.length() - 3);
        if (lower.startsWith("https://") && lower.endsWith(":443")) bare = origin.substring(0, origin.length() - 4);
        // The port-less form is followed by /?# or the end, so "host:80/..." (already scrubbed) never matches again.
        return bare == null ? out : withoutQueriesOf(out, bare);
    }

    private static String withoutQueriesOf(String text, String origin)
    {
        final int n = origin.length();
        StringBuilder b = null;
        int copied = 0;
        int i = 0;
        while (i + n <= text.length())
        {
            final boolean atUrl = text.regionMatches(true, i, origin, 0, n)
                    && (i + n == text.length() || "/?#".indexOf(text.charAt(i + n)) >= 0);
            if (!atUrl)
            {
                i++;
                continue;
            }
            int end = i + n;
            while (end < text.length() && !urlEnds(text.charAt(end))) end++;
            int cut = end;
            for (int j = i + n; j < end; j++)
            {
                final char c = text.charAt(j);
                if (c == '?' || c == '#')
                {
                    cut = j;
                    break;
                }
            }
            if (cut < end)
            {
                int keep = end; // sentence punctuation after the URL ("...?q=1.") stays
                while (keep > cut + 1 && ".,;:!)]".indexOf(text.charAt(keep - 1)) >= 0) keep--;
                if (b == null) b = new StringBuilder(text.length());
                b.append(text, copied, cut).append("?…").append(text, keep, end);
                copied = end;
            }
            i = end;
        }
        if (b == null) return text;
        return b.append(text, copied, text.length()).toString();
    }

    private static boolean urlEnds(char c)
    {
        return Character.isWhitespace(c) || c == '\'' || c == '"' || c == '`' || c == '<' || c == '>';
    }

    /**
     * Escapes line breaks and other control characters (as {@code \n}, {@code \r}, {@code \t} or
     * {@code \}{@code uXXXX}) and cuts the text at {@code max} characters, so one console message is one log line.
     */
    static String escape(String s, int max)
    {
        if (s == null) return "";
        final int n = Math.min(s.length(), max);
        final StringBuilder b = new StringBuilder(n + 16);
        for (int i = 0; i < n; i++)
        {
            final char c = s.charAt(i);
            switch (c)
            {
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default ->
                {
                    if (c < 0x20 || c == 0x7f || (c >= 0x80 && c < 0xa0) || c == ' ' || c == ' ')
                    {
                        b.append(String.format("\\u%04x", (int) c));
                    } else
                    {
                        b.append(c);
                    }
                }
            }
        }
        if (s.length() > max) b.append("... (").append(s.length() - max).append(" more characters)");
        return b.toString();
    }

    /** Console lines routed to {@code owner} so far (all of its panels). Any thread. */
    long count(String owner)
    {
        final AtomicLong n = counts.get(owner);
        return n == null ? 0 : n.get();
    }

    /** Console lines routed to one panel's tag ({@code owner/panel}) so far. Any thread. */
    long countForPanel(String owner, String panel)
    {
        final AtomicLong n = panelCounts.get(owner + "/" + panel);
        return n == null ? 0 : n.get();
    }

    /** Console lines dropped by the rate limit so far, all panels. Any thread. */
    long dropped()
    {
        return droppedTotal.get();
    }
}
