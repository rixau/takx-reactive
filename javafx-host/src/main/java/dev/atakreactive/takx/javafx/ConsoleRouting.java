package dev.atakreactive.takx.javafx;

import com.sun.javafx.webkit.WebConsoleListener;
import javafx.application.Platform;
import javafx.scene.web.WebView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * The one WebKit console listener of the JVM (#298, #302). {@code WebConsoleListener.setDefaultListener} is a single
 * global, so with several runtime copies in one TAKX the last one to install it would get every page's console
 * ({@code console:unknown/unknown}, #300). The host installs it once and dispatches each message to the sink its
 * WebView was registered with, by WebView identity.
 * <p>
 * The table is {@code WebView -> registration}, both held weakly: a forgotten WebView or a dropped registration (a
 * runtime copy whose class loader is gone) leaves the table by itself. A message of a WebView with no open
 * registration is logged here as {@code [console:unknown/unknown]}: escaped to one line, cut, rate limited and with
 * anything shaped like a session token shortened, since no runtime copy can redact it.
 */
final class ConsoleRouting
{
    static final Logger consoleLog = LoggerFactory.getLogger("takx-reactive-console");

    static final int FALLBACK_LINES_PER_SECOND = 200;
    static final int MAX_MESSAGE = 4_000;
    static final int MAX_SOURCE = 500;
    private static final long WINDOW_NANOS = 1_000_000_000L;
    /**
     * Anything that may hold an asset server's session token (43 chars of base64url): every run of 43 or more base64url
     * characters, wherever it is, shown as its first 4 characters. A token is often glued to other such characters
     * (`encodeURIComponent(location.href)` logs {@code ...%2F<token>%2F}, so the run is {@code 2F<token>}), and this
     * line has no runtime copy that knows the exact tokens; a long base64url run that isn't a token loses its tail too
     * (#304 review).
     */
    private static final Pattern TOKEN = Pattern.compile("(?<![A-Za-z0-9_-])([A-Za-z0-9_-]{4})[A-Za-z0-9_-]{39,}");

    static final ConsoleRouting INSTANCE = new ConsoleRouting(consoleLog::info, System::nanoTime);

    private final Map<WebView, WeakReference<HostRegistration>> routes = new WeakHashMap<>(); // guarded by itself
    /** Every WebView ever routed, weakly: {@link TakxJavaFx#liveWebViews()}. Guarded by itself. */
    private final List<WeakReference<WebView>> webViews = new ArrayList<>();
    private final Consumer<String> fallback;
    private final LongSupplier clock;
    private boolean installed; // FX thread
    private long windowStart = Long.MIN_VALUE; // FX thread, fallback rate limit
    private int inWindow;
    private long dropped;

    ConsoleRouting(Consumer<String> fallback, LongSupplier clock)
    {
        this.fallback = fallback;
        this.clock = clock;
    }

    /** FX thread. */
    HostRegistration register(WebView view, ConsoleSink sink)
    {
        if (view == null || sink == null) throw new NullPointerException("view and sink");
        if (!Platform.isFxApplicationThread())
        {
            throw new IllegalStateException("TakxJavaFx.routeConsole must be called on the JavaFX thread");
        }
        installOnce();
        final WeakReference<WebView> viewRef = new WeakReference<>(view);
        final HostRegistration[] self = new HostRegistration[1];
        final HostRegistration reg = new HostRegistration(sink, () -> unregister(viewRef.get(), self[0]));
        self[0] = reg;
        HostRegistration previous = null;
        synchronized (routes)
        {
            final WeakReference<HostRegistration> old = routes.put(view, new WeakReference<>(reg));
            if (old != null) previous = old.get();
        }
        if (previous != null) previous.markClosed();
        synchronized (webViews)
        {
            webViews.removeIf(r -> r.get() == null);
            if (webViews.stream().noneMatch(r -> r.get() == view)) webViews.add(viewRef);
        }
        return reg;
    }

    private void unregister(WebView view, HostRegistration reg)
    {
        if (view == null) return;
        synchronized (routes)
        {
            final WeakReference<HostRegistration> cur = routes.get(view);
            if (cur != null && cur.get() == reg) routes.remove(view);
        }
    }

    private void installOnce()
    {
        if (installed) return;
        installed = true;
        WebConsoleListener.setDefaultListener((view, message, line, source) -> dispatch(view, message, line, source));
        TakxJavaFx.log.info("[takx-reactive-javafx] WebView console routing installed (one listener per JVM, "
                + "dispatched by WebView)");
    }

    /** FX thread (WebKit's listener). */
    void dispatch(WebView view, String message, int line, String source)
    {
        HostRegistration reg = null;
        synchronized (routes)
        {
            final WeakReference<HostRegistration> r = view == null ? null : routes.get(view);
            if (r != null) reg = r.get();
        }
        if (reg != null && reg.isOpen())
        {
            try
            {
                ((ConsoleSink) reg.target()).message(view, message, line, source);
            } catch (RuntimeException e)
            {
                TakxJavaFx.log.warn("[takx-reactive-javafx] a console sink failed", e);
            }
            return;
        }
        fallback(message, line, source);
    }

    private void fallback(String message, int line, String source)
    {
        final long now = clock.getAsLong();
        if (windowStart == Long.MIN_VALUE || now - windowStart >= WINDOW_NANOS)
        {
            reportDropped();
            windowStart = now;
            inWindow = 0;
        }
        if (++inWindow > FALLBACK_LINES_PER_SECOND)
        {
            dropped++;
            return;
        }
        fallback.accept("[console:unknown/unknown] " + escape(redact(trimLineEnd(message)), MAX_MESSAGE) + " ("
                + escape(redact(source), MAX_SOURCE) + ":" + line + ")");
    }

    private void reportDropped()
    {
        if (dropped == 0) return;
        fallback.accept("[console:unknown/unknown] [takx-reactive-javafx] " + dropped
                + " console line(s) of unrouted WebViews dropped: over " + FALLBACK_LINES_PER_SECOND + " a second");
        dropped = 0;
    }

    /** Routed WebViews not yet garbage collected. Any thread. */
    int liveWebViews()
    {
        synchronized (webViews)
        {
            webViews.removeIf(r -> r.get() == null);
            return webViews.size();
        }
    }

    /** Tests: open routes. */
    int routes()
    {
        synchronized (routes)
        {
            int n = 0;
            for (WeakReference<HostRegistration> r : routes.values())
            {
                final HostRegistration reg = r.get();
                if (reg != null && reg.isOpen()) n++;
            }
            return n;
        }
    }

    static String redact(String s)
    {
        return s == null ? null : TOKEN.matcher(s).replaceAll("$1…");
    }

    private static String trimLineEnd(String s)
    {
        if (s == null) return null;
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '\n' || s.charAt(end - 1) == '\r')) end--;
        return s.substring(0, end);
    }

    /** One log line: line breaks and other control characters escaped, cut at {@code max} characters. */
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
}
