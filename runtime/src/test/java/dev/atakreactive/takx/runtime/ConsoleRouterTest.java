package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConsoleRouterTest
{
    private final List<String> fallback = new ArrayList<>();
    private final AtomicLong now = new AtomicLong(1_000_000_000L);
    private final ConsoleRouter router = new ConsoleRouter((o, p, m, s, l) -> fallback.add(o + "/" + p + "|" + m),
            now::get);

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
}
