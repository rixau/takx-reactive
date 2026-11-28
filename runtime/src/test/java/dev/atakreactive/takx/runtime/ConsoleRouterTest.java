package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ConsoleRouterTest
{
    private final List<String> fallback = new ArrayList<>();
    private final ConsoleRouter router = new ConsoleRouter((o, m, s, l) -> fallback.add(o + "|" + m));

    @Test
    void eachViewGoesToItsOwner()
    {
        final List<String> a = new ArrayList<>();
        final List<String> b = new ArrayList<>();
        final Object viewA = new Object();
        final Object viewB = new Object();
        router.register(viewA, "plugin-a", (o, m, s, l) -> a.add(o + "|" + m + "|" + s + ":" + l));
        router.register(viewB, "plugin-b", (o, m, s, l) -> b.add(o + "|" + m));

        router.route(viewA, "hello", "app.js", 3);
        router.route(viewB, "world", "x.js", 1);
        router.route(viewA, "again", "app.js", 4);

        assertEquals(List.of("plugin-a|hello|app.js:3", "plugin-a|again|app.js:4"), a);
        assertEquals(List.of("plugin-b|world"), b);
        assertEquals(List.of(), fallback);
        assertEquals(2, router.count("plugin-a"));
        assertEquals(1, router.count("plugin-b"));
    }

    @Test
    void unknownAndUnregisteredViewsGoToFallbackAsUnknown()
    {
        final List<String> a = new ArrayList<>();
        final Object view = new Object();
        router.route(new Object(), "stray", "s.js", 1);
        router.register(view, "plugin-a", (o, m, s, l) -> a.add(m));
        router.route(view, "one", "s.js", 1);
        router.unregister(view);
        router.route(view, "two", "s.js", 2);

        assertEquals(List.of("one"), a);
        assertEquals(List.of("unknown|stray", "unknown|two"), fallback);
        assertEquals(2, router.count(ConsoleRouter.UNKNOWN_OWNER));
    }

    @Test
    void reRegisteringAViewReplacesItsOwner()
    {
        final List<String> a = new ArrayList<>();
        final Object view = new Object();
        router.register(view, "first", (o, m, s, l) -> a.add(o));
        router.register(view, "second", (o, m, s, l) -> a.add(o));
        router.route(view, "m", "s", 1);
        assertEquals(List.of("second"), a);
    }
}
