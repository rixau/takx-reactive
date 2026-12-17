package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConsoleRouterTest
{
    private final List<String> fallback = new ArrayList<>();
    private final AtomicLong now = new AtomicLong(1_000_000_000L);
    /** Tasks the router asked the timer to run later; the tests run them by hand. */
    private final List<Runnable> timer = new ArrayList<>();
    private final ConsoleRouter router = new ConsoleRouter((o, p, m, s, l) -> fallback.add(o + "/" + p + "|" + m),
            now::get, timer::add);

    @Test
    void eachViewGoesToItsOwner()
    {
        final List<String> a = new ArrayList<>();
        final List<String> b = new ArrayList<>();
        final Object viewA = new Object();
        final Object viewB = new Object();
        router.register(viewA, "plugin-a", "web", (o, p, m, s, l) -> a.add(o + "|" + m + "|" + s + ":" + l));
        router.register(viewB, "plugin-b", "web", (o, p, m, s, l) -> b.add(o + "|" + m));

        router.route(viewA, "hello", "app.js", 3);
        router.route(viewB, "world", "x.js", 1);
        router.route(viewA, "again", "app.js", 4);

        assertEquals(List.of("plugin-a|hello|app.js:3", "plugin-a|again|app.js:4"), a);
        assertEquals(List.of("plugin-b|world"), b);
        assertEquals(List.of(), fallback);
        assertEquals(2, router.count("plugin-a"));
        assertEquals(1, router.count("plugin-b"));
    }

    /** Two panels of one plugin: each line carries its own panel's tag (#10). */
    @Test
    void eachPanelOfAPluginHasItsOwnTag()
    {
        final List<String> lines = new ArrayList<>();
        final ConsoleRouter.Sink sink = (o, p, m, s, l) -> lines.add(o + "/" + p + "|" + m);
        final Object one = new Object();
        final Object two = new Object();
        router.register(one, "plugin-a", "web", sink);
        router.register(two, "plugin-a", "web-2", sink);
        router.route(one, "from one", "s", 1);
        router.route(two, "from two", "s", 1);
        assertEquals(List.of("plugin-a/web|from one", "plugin-a/web-2|from two"), lines);
        assertEquals(1, router.countForPanel("plugin-a", "web"));
        assertEquals(1, router.countForPanel("plugin-a", "web-2"));
        assertEquals(2, router.count("plugin-a"));
    }

    @Test
    void unknownAndUnregisteredViewsGoToFallbackAsUnknown()
    {
        final List<String> a = new ArrayList<>();
        final Object view = new Object();
        router.route(new Object(), "stray", "s.js", 1);
        router.register(view, "plugin-a", "web", (o, p, m, s, l) -> a.add(m));
        router.route(view, "one", "s.js", 1);
        router.unregister(view);
        router.route(view, "two", "s.js", 2);

        assertEquals(List.of("one"), a);
        assertEquals(List.of("unknown/unknown|stray", "unknown/unknown|two"), fallback);
        assertEquals(2, router.count(ConsoleRouter.UNKNOWN_OWNER));
    }

    @Test
    void reRegisteringAViewReplacesItsOwner()
    {
        final List<String> a = new ArrayList<>();
        final Object view = new Object();
        router.register(view, "first", "web", (o, p, m, s, l) -> a.add(o));
        router.register(view, "second", "web", (o, p, m, s, l) -> a.add(o));
        router.route(view, "m", "s", 1);
        assertEquals(List.of("second"), a);
    }

    /** A page can't start a new log line, so it can't forge another plugin's "[console:...]" line. */
    @Test
    void lineBreaksAndControlCharactersAreEscaped()
    {
        final List<String> a = new ArrayList<>();
        final Object view = new Object();
        router.register(view, "plugin-a", "web", (o, p, m, s, l) -> a.add(m + "|" + s));
        router.route(view, "ok\n[console:plugin-b/web] forged\r\u0000\u001b[31m x\ty", "a.js\nb", 1);
        assertEquals(List.of("ok\\n[console:plugin-b/web] forged\\r\\u0000\\u001b[31m\\u2028x\\ty|a.js\\nb"), a);
        assertTrue(a.stream().noneMatch(s -> s.contains("\n") || s.contains("\r")));
        assertEquals("", ConsoleRouter.escape(null, 10));
        router.route(view, "trailing\n\n", "s", 1);
        assertEquals("trailing|s", a.get(1));
    }

    @Test
    void longMessagesAreCut()
    {
        final List<String> a = new ArrayList<>();
        final Object view = new Object();
        router.register(view, "plugin-a", "web", (o, p, m, s, l) -> a.add(m));
        router.route(view, "x".repeat(ConsoleRouter.MAX_MESSAGE + 500), "s", 1);
        assertEquals("x".repeat(ConsoleRouter.MAX_MESSAGE) + "... (500 more characters)", a.get(0));
    }

    /**
     * A page logging in a loop is cut off at its own limit; another plugin's panel logging at the same time loses
     * nothing. The dropped count is reported once the next second starts.
     */
    @Test
    void aFloodingPageIsRateLimitedWithoutAffectingAnotherPanel()
    {
        final List<String> flood = new ArrayList<>();
        final List<String> quiet = new ArrayList<>();
        final Object noisy = new Object();
        final Object calm = new Object();
        router.register(noisy, "plugin-a", "web", (o, p, m, s, l) -> flood.add(m));
        router.register(calm, "plugin-b", "web", (o, p, m, s, l) -> quiet.add(m));
        final int max = ConsoleRouter.MAX_LINES_PER_SECOND;
        for (int i = 0; i < max * 10; i++)
        {
            router.route(noisy, "spam " + i, "s", 1);
            if (i % 100 == 0) router.route(calm, "calm " + i, "s", 1);
        }
        assertEquals(max, flood.size());
        assertEquals(max * 10 / 100, quiet.size(), "the other plugin's panel lost lines");
        assertEquals((long) max * 9, router.dropped());

        now.addAndGet(1_000_000_000L); // the next second
        router.route(noisy, "after", "s", 1);
        assertEquals(List.of("[takx-reactive] " + (max * 9) + " console line(s) dropped: over " + max + " a second",
                "after"), flood.subList(max, flood.size()));
    }

    /** A page that floods and then goes quiet still gets its drop count reported, by the timer. */
    @Test
    void dropsAreReportedByTheTimerWhenThePageGoesQuiet()
    {
        final List<String> lines = new ArrayList<>();
        final Object view = new Object();
        router.register(view, "plugin-a", "web", (o, p, m, s, l) -> lines.add(m));
        final int max = ConsoleRouter.MAX_LINES_PER_SECOND;
        for (int i = 0; i < max + 5; i++) router.route(view, "spam", "s", 1);
        assertEquals(1, timer.size(), "one timer task per window with drops, not one per dropped line");
        assertEquals(max, lines.size());

        timer.remove(0).run(); // fired early (window not over yet): reschedules, reports nothing
        assertEquals(max, lines.size());
        assertEquals(1, timer.size());

        now.addAndGet(1_000_000_000L);
        timer.remove(0).run(); // the page logged nothing since; the timer reports it
        assertEquals("[takx-reactive] 5 console line(s) dropped: over " + max + " a second", lines.get(max));
        assertEquals(List.of(), timer, "nothing left to report, no more timer tasks");

        now.addAndGet(1_000_000_000L);
        router.route(view, "later", "s", 1); // not reported twice
        assertEquals(List.of("later"), lines.subList(max + 1, lines.size()));
    }

    /** A destroyed panel (its view unregistered) reports what it dropped right away. */
    @Test
    void dropsAreReportedWhenTheViewIsUnregistered()
    {
        final List<String> lines = new ArrayList<>();
        final Object view = new Object();
        router.register(view, "plugin-a", "web", (o, p, m, s, l) -> lines.add(m));
        final int max = ConsoleRouter.MAX_LINES_PER_SECOND;
        for (int i = 0; i < max + 3; i++) router.route(view, "spam", "s", 1);
        router.unregister(view);
        assertEquals("[takx-reactive] 3 console line(s) dropped: over " + max + " a second", lines.get(max));
        now.addAndGet(1_000_000_000L);
        timer.forEach(Runnable::run); // the pending timer task finds nothing more
        assertEquals(max + 1, lines.size());
    }

    @Test
    void aFailingSinkDoesNotStopRouting()
    {
        final List<String> b = new ArrayList<>();
        final Object bad = new Object();
        final Object good = new Object();
        router.register(bad, "plugin-a", "web", (o, p, m, s, l) -> {
            throw new IllegalStateException("sink broke");
        });
        router.register(good, "plugin-b", "web", (o, p, m, s, l) -> b.add(m));
        router.route(bad, "x", "s", 1);
        router.route(good, "y", "s", 1);
        assertEquals(List.of("y"), b);
    }

    /**
     * WebKit quotes a refused route request's full URL (#261): the panel's own origin loses its query and fragment in
     * the message and the source, the token is still redacted by the log line, and other text is kept.
     */
    @Test
    void panelOriginUrlsLoseTheirQueryAndTheTokenIsRedacted()
    {
        final String token = SessionToken.random().value();
        final String origin = "http://127.0.0.1:41234";
        final String base = origin + "/" + token + "/";
        final List<String> lines = new ArrayList<>();
        final Object view = new Object();
        router.register(view, "plugin-a", "web", origin,
                (o, p, m, s, l) -> lines.add(ConsoleRouter.logLine(o, p, m, s, l)));

        router.route(view, "Refused to execute script from '" + base + "x/text.js?secret=42&k=v' because its MIME type "
                + "('text/plain') is not executable, and strict MIME type checking is enabled.", base + "index.html", 0);
        router.route(view, "Failed to load resource: the server responded with a status of 404 (Not Found)",
                base + "x/icon/7?apikey=abc#frag", 0);
        router.route(view, "Refused to load the image \"" + base + "x/a#secret-frag\" because it violates the "
                + "following Content Security Policy directive: \"img-src 'self'\".\n", base + "app.js?v=1", 12);
        router.route(view, "Not allowed: " + base + "x/b?q=1. Also HTTP://127.0.0.1:41234/x?Q=2, then " + base + "c",
                "", 0);

        final String t = token.substring(0, 4) + "…";
        final String red = origin + "/" + t + "/";
        assertEquals(List.of(
                "[console:plugin-a/web] Refused to execute script from '" + red + "x/text.js?…' because its MIME type "
                        + "('text/plain') is not executable, and strict MIME type checking is enabled. ("
                        + red + "index.html:0)",
                "[console:plugin-a/web] Failed to load resource: the server responded with a status of 404 (Not Found) ("
                        + red + "x/icon/7?…:0)",
                "[console:plugin-a/web] Refused to load the image \"" + red + "x/a?…\" because it violates the following "
                        + "Content Security Policy directive: \"img-src 'self'\". (" + red + "app.js?…:12)",
                "[console:plugin-a/web] Not allowed: " + red + "x/b?…. Also HTTP://127.0.0.1:41234/x?…, then " + red
                        + "c (:0)"), lines);
        for (String line : lines)
        {
            assertFalse(line.contains(token), line);
            assertFalse(line.contains("secret") || line.contains("apikey") || line.contains("v=1"), line);
        }
    }

    /** Only the panel's origin is scrubbed: another origin, another port (even a prefix of it) and plain text stay. */
    @Test
    void otherOriginsAndTextAreKept()
    {
        final List<String> a = new ArrayList<>();
        final Object view = new Object();
        router.register(view, "plugin-a", "web", "http://127.0.0.1:4123", (o, p, m, s, l) -> a.add(m + "|" + s));
        final String other = "Blocked https://tiles.example/z/1?key=k and http://127.0.0.1:41234/p?q=1 "
                + "and http://127.0.0.1:4123x?y; what?#no";
        router.route(view, other, "https://cdn.example/a.js?v=2", 1);
        router.route(view, "Origin http://127.0.0.1:4123 is not allowed", "http://127.0.0.1:4123", 1);
        assertEquals(List.of(other + "|https://cdn.example/a.js?v=2",
                "Origin http://127.0.0.1:4123 is not allowed|http://127.0.0.1:4123"), a);

        assertEquals("x", ConsoleRouter.withoutQueries("x", null));
        assertEquals(null, ConsoleRouter.withoutQueries(null, "http://h:1"));
        assertEquals("http://h:1?…", ConsoleRouter.withoutQueries("http://h:1?a", "http://h:1"));
        assertEquals("http://h:1#…".replace("#", "?"), ConsoleRouter.withoutQueries("http://h:1#a", "http://h:1"));
    }

    /** A view registered without an origin (and the unknown fallback) only gets the token redacted, as before. */
    @Test
    void noOriginScrubsNothing()
    {
        final List<String> a = new ArrayList<>();
        final Object view = new Object();
        router.register(view, "plugin-a", "web", (o, p, m, s, l) -> a.add(m));
        router.route(view, "see http://127.0.0.1:1/x?q=1", "s", 1);
        router.route(new Object(), "stray http://127.0.0.1:1/x?q=1", "s", 1);
        assertEquals(List.of("see http://127.0.0.1:1/x?q=1"), a);
        assertEquals(List.of("unknown/unknown|stray http://127.0.0.1:1/x?q=1"), fallback);
    }

    /** WebKit quotes a URL on its scheme's default port without the port; the stored origin always has one. */
    @Test
    void defaultPortOriginsAlsoMatchWithoutThePort()
    {
        final String http = new NavigationPolicy("http://localhost").origin();
        final String https = new NavigationPolicy("https://dev.example").origin();
        assertEquals("http://localhost:80", http);
        assertEquals("https://dev.example:443", https);
        assertEquals("Refused 'http://localhost/x?…' and 'http://localhost:80/y?…', 'http://localhost?…'",
                ConsoleRouter.withoutQueries(
                        "Refused 'http://localhost/x?q=1' and 'http://localhost:80/y?q=2', 'http://localhost?z'", http));
        assertEquals("https://dev.example/a?… HTTPS://DEV.EXAMPLE?…",
                ConsoleRouter.withoutQueries("https://dev.example/a?k=1 HTTPS://DEV.EXAMPLE#f", https));
        // The port boundary still holds, and another scheme or a non-default port isn't widened.
        final String kept = "http://localhost:8080/x?q=1 http://localhostx/y?q=1 https://localhost/z?q=1 "
                + "http://dev.example/a?k=1";
        assertEquals(kept, ConsoleRouter.withoutQueries(kept, http));
    }
}
