package dev.atakreactive.takx.runtime;

import com.sun.javafx.webkit.WebConsoleListener;
import javafx.application.Platform;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Routes WebView console output to the TAKX log, tagged with the plugin that owns the WebView.
 * <p>
 * {@code WebConsoleListener.setDefaultListener} is one global handler per JVM (FINDINGS "Shared globals"), so the
 * runtime installs it once and looks up the owner of each message's WebView here. App plugins never install their
 * own; a second {@code setDefaultListener} would silently replace this one for every plugin.
 * <p>
 * The routing table is keyed by the view object (weakly, so a forgotten registration can't keep a WebView alive)
 * and is only touched on the JavaFX thread, where WebKit calls the listener.
 */
final class ConsoleRouter
{
    /** Receives one console message. */
    interface Sink
    {
        void accept(String owner, String message, String source, int line);
    }

    /** Logs to the TAKX log as {@code [console:<owner>] message (source:line)}. */
    static final Sink LOG = new Sink()
    {
        private final Logger console = LoggerFactory.getLogger("takx-reactive-console");

        @Override
        public void accept(String owner, String message, String source, int line)
        {
            // Script URLs and location.href hold the asset server's session token; never log it in full.
            console.info("[console:{}] {} ({}:{})", owner, SessionToken.redact(message), SessionToken.redact(source),
                    line);
        }
    };

    static final String UNKNOWN_OWNER = "unknown";

    private record Route(String owner, Sink sink)
    {
    }

    private static final ConsoleRouter INSTANCE = new ConsoleRouter(LOG);
    private static boolean installed; // FX thread only

    private final Map<Object, Route> routes = new WeakHashMap<>();
    private final Map<String, AtomicLong> counts = new ConcurrentHashMap<>();
    private final Sink fallback;

    ConsoleRouter(Sink fallback)
    {
        this.fallback = fallback;
    }

    static ConsoleRouter instance()
    {
        return INSTANCE;
    }

    /** Installs the global WebKit console listener, once per JVM. FX thread, before the first WebView. */
    static void installOnce()
    {
        if (!Platform.isFxApplicationThread()) throw new IllegalStateException("not on the JavaFX thread");
        if (installed) return;
        installed = true;
        WebConsoleListener.setDefaultListener(
                (view, message, line, source) -> INSTANCE.route(view, message, source, line));
        ReactiveRuntime.log.info("[takx-reactive] WebView console routing installed");
    }

    /** Routes the console of {@code view} to {@code sink}, tagged with {@code owner}. */
    void register(Object view, String owner, Sink sink)
    {
        routes.put(view, new Route(owner, sink));
    }

    void unregister(Object view)
    {
        routes.remove(view);
    }

    /** Delivers one message to the view's owner; unregistered views go to the fallback as {@code unknown}. */
    void route(Object view, String message, String source, int line)
    {
        final Route r = routes.get(view);
        final String owner = r == null ? UNKNOWN_OWNER : r.owner();
        counts.computeIfAbsent(owner, k -> new AtomicLong()).incrementAndGet();
        (r == null ? fallback : r.sink()).accept(owner, message, source, line);
    }

    /** Console lines routed to {@code owner} so far. Any thread. */
    long count(String owner)
    {
        final AtomicLong n = counts.get(owner);
        return n == null ? 0 : n.get();
    }
}
