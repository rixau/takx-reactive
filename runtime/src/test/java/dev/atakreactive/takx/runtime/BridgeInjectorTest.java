package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The Java -> JS event encoding. ReactivePanelFxTest and EventChannelFxTest run these scripts in a real WebView. */
class BridgeInjectorTest
{
    /** The channel script (#185) around the name and data expressions. */
    private static String script(String nameLiteral, String data)
    {
        return "(function(n,d){var w=window;w.dispatchEvent(new CustomEvent(\"takx:\"+n,{detail:d}));"
                + "var b=w.__atakBridge;if(b&&typeof b.emit==='function'&&b._takxShim!==true){w.__takxDelivering=true;"
                + "try{b.emit(n,d);}finally{delete w.__takxDelivering;}}})("
                + nameLiteral + "," + data + ")";
    }

    @Test
    void jsonIsPassedAsAStringAndParsedByThePage()
    {
        assertEquals(script("\"mapClick\"", "JSON.parse(\"{\\\"lat\\\":1.5}\")"),
                BridgeInjector.emitScript("mapClick", "{\"lat\":1.5}"));
    }

    @Test
    void nullDataSendsNull()
    {
        assertEquals(script("\"e\"", "null"), BridgeInjector.emitScript("e", null));
    }

    @Test
    void neitherTheNameNorTheDataCanBreakOutOfTheirLiterals()
    {
        final String s = BridgeInjector.emitScript("a\")+alert(1)//", "1);alert(1)//");
        assertEquals(script("\"a\\\")+alert(1)//\"", "JSON.parse(\"1);alert(1)//\")"), s);
        // Line terminators that end a JS string literal, and </script>.
        assertEquals(script("\"e\"", "JSON.parse(\"\\\"\\u2028\\u003c/script\\u003e\\\"\")"),
                BridgeInjector.emitScript("e", "\" </script>\""));
    }

    @Test
    void eventNameIsRequired()
    {
        assertThrows(NullPointerException.class, () -> BridgeInjector.emitScript(null, "{}"));
        assertThrows(IllegalArgumentException.class, () -> BridgeInjector.emitScript("", "{}"));
    }

    // --- the paused queue (#186)

    private static BridgeInjector.Queued q(String event, String data)
    {
        return new BridgeInjector.Queued(event, data, null, 1);
    }

    private static List<String> drained(BridgeInjector.PausedQueue queue)
    {
        return queue.drain().stream().map(e -> e.event() + "=" + e.script()).toList();
    }

    @Test
    void pausedQueueKeepsOrderAndDropsTheOldestOnOverflow()
    {
        final BridgeInjector.PausedQueue queue = new BridgeInjector.PausedQueue();
        queue.configure(3, Set.of());
        int dropped = 0;
        for (int i = 1; i <= 5; i++) dropped += queue.add(q("e", String.valueOf(i)));
        assertEquals(2, dropped, "two overflows");
        assertEquals(List.of("e=3", "e=4", "e=5"), drained(queue));
        assertEquals(0, queue.size(), "drain empties the queue");
    }

    @Test
    void latestOnlyKeepsOneValueAtItsLastPositionAndIsNeverEvicted()
    {
        final BridgeInjector.PausedQueue queue = new BridgeInjector.PausedQueue();
        queue.configure(2, Set.of("status"));
        int dropped = 0;
        dropped += queue.add(q("status", "s1"));
        dropped += queue.add(q("a", "1"));
        dropped += queue.add(q("status", "s2"));
        dropped += queue.add(q("b", "2"));
        dropped += queue.add(q("c", "3")); // overflow: drops a, not the latest-only status
        dropped += queue.add(q("status", "s3"));
        assertEquals(1, dropped, "a superseded latest-only value is not a drop; only a's overflow is");
        assertEquals(List.of("b=2", "c=3", "status=s3"), drained(queue));
    }

    @Test
    void capacityZeroQueuesOnlyLatestOnlyEvents()
    {
        final BridgeInjector.PausedQueue queue = new BridgeInjector.PausedQueue();
        queue.configure(0, Set.of("status"));
        assertEquals(1, queue.add(q("a", "1")));
        assertEquals(0, queue.add(q("status", "s1")));
        assertEquals(0, queue.add(q("status", "s2")));
        assertEquals(List.of("status=s2"), drained(queue));
    }

    @Test
    void clearFreesEverything()
    {
        final BridgeInjector.PausedQueue queue = new BridgeInjector.PausedQueue();
        queue.configure(BridgeInjector.DEFAULT_PAUSED_QUEUE_CAPACITY, Set.of("status"));
        queue.add(q("a", "1"));
        queue.add(q("status", "s1"));
        queue.clear();
        assertEquals(0, queue.size());
        // Counts restart too: a full capacity's worth fits again without overflow.
        int dropped = 0;
        for (int i = 0; i < BridgeInjector.DEFAULT_PAUSED_QUEUE_CAPACITY; i++) dropped += queue.add(q("e", "x"));
        assertEquals(0, dropped);
        queue.add(q("status", "s2"));
        assertEquals(BridgeInjector.DEFAULT_PAUSED_QUEUE_CAPACITY + 1, queue.size());
    }
}
