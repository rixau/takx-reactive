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
                + "var b=w.__atakBridge;if(b&&typeof b.emit==='function'&&b._takxShim!==true){w.__takxDelivering=n;"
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
        return new BridgeInjector.Queued(event, data, null, 1, false);
    }

    /** A host event bus delivery (#226). */
    private static BridgeInjector.Queued h(String data)
    {
        return new BridgeInjector.Queued(HostEventRules.CHANNEL, data, null, 1, true);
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

    // --- byte caps and the host events' own budget (#226)

    @Test
    void queuedSizeIsTheScriptsUtf8Bytes()
    {
        assertEquals(3, q("e", "abc").bytes());
        assertEquals(2 + 3 + 4, q("e", "\u00e9\u20ac\ud83d\ude00").bytes(), "2-, 3- and 4-byte UTF-8");
    }

    @Test
    void byteCapDropsTheOldestUntilTheNewEventFitsAndCountsEach()
    {
        final BridgeInjector.PausedQueue queue = new BridgeInjector.PausedQueue();
        queue.configure(BridgeInjector.DEFAULT_PAUSED_QUEUE_CAPACITY, Set.of("status"));
        queue.configureBytes(1000, BridgeInjector.DEFAULT_PAUSED_HOST_EVENT_CAPACITY,
                BridgeInjector.DEFAULT_PAUSED_HOST_EVENT_MAX_BYTES);
        int dropped = 0;
        dropped += queue.add(q("status", "s".repeat(900))); // latest-only: no bytes counted, never evicted
        dropped += queue.add(q("a", "a".repeat(300)));
        dropped += queue.add(q("b", "b".repeat(300)));
        dropped += queue.add(q("c", "c".repeat(300)));
        assertEquals(0, dropped, "900 bytes of 1000: fits");
        assertEquals(900, queue.bytes(false));
        dropped += queue.add(q("d", "d".repeat(500))); // 1400: dropping a leaves 1100, so b goes too
        assertEquals(2, dropped, "each byte-cap eviction is counted");
        assertEquals(800, queue.bytes(false));
        assertEquals(1, queue.add(q("huge", "x".repeat(1001))), "larger than the cap on its own: dropped, counted");
        assertEquals(List.of("status", "c", "d"), queue.drain().stream().map(BridgeInjector.Queued::event).toList());
        assertEquals(0, queue.bytes(false), "drain frees the bytes");
    }

    @Test
    void aFloodOfHostEventsNeverEvictsThePluginsOwnEvents()
    {
        final BridgeInjector.PausedQueue queue = new BridgeInjector.PausedQueue();
        queue.configure(3, Set.of());
        queue.configureBytes(BridgeInjector.DEFAULT_PAUSED_QUEUE_MAX_BYTES, 2, 1000);
        int dropped = 0;
        dropped += queue.add(q("a", "1"));
        dropped += queue.add(q("b", "2"));
        for (int i = 1; i <= 100; i++) dropped += queue.add(h("h" + i));
        assertEquals(98, dropped, "the host budget (2 events) overflowed 98 times");
        dropped += queue.add(q("c", "3"));
        assertEquals(98, dropped, "the plugin's own budget still had room");
        assertEquals(List.of("a=1", "b=2", HostEventRules.CHANNEL + "=h99", HostEventRules.CHANNEL + "=h100",
                "c=3"), drained(queue));
    }

    @Test
    void thePluginsOverflowNeverEvictsHostEvents()
    {
        final BridgeInjector.PausedQueue queue = new BridgeInjector.PausedQueue();
        queue.configure(1, Set.of());
        int dropped = 0;
        dropped += queue.add(h("h1"));
        dropped += queue.add(q("a", "1"));
        dropped += queue.add(q("b", "2"));
        assertEquals(1, dropped, "a is dropped, not the older host event");
        assertEquals(List.of(HostEventRules.CHANNEL + "=h1", "b=2"), drained(queue));
    }

    @Test
    void hostByteCapDropsOldestHostEvents()
    {
        final BridgeInjector.PausedQueue queue = new BridgeInjector.PausedQueue();
        queue.configureBytes(BridgeInjector.DEFAULT_PAUSED_QUEUE_MAX_BYTES, 100, 1024);
        int dropped = 0;
        dropped += queue.add(q("a", "p".repeat(5000))); // the plugin's bytes don't count toward the host cap
        for (int i = 0; i < 4; i++) dropped += queue.add(h(i + "h".repeat(399)));
        assertEquals(2, dropped, "400-byte host events, 1024-byte cap: two fit");
        assertEquals(800, queue.bytes(true));
        assertEquals(5000, queue.bytes(false));
        assertEquals(1, queue.add(h("h".repeat(1025))), "a host event larger than the host cap is dropped");
        assertEquals(List.of("a", HostEventRules.CHANNEL, HostEventRules.CHANNEL),
                queue.drain().stream().map(BridgeInjector.Queued::event).toList());
    }

    @Test
    void hostCapacityZeroDropsEveryHostEvent()
    {
        final BridgeInjector.PausedQueue queue = new BridgeInjector.PausedQueue();
        queue.configureBytes(BridgeInjector.DEFAULT_PAUSED_QUEUE_MAX_BYTES, 0, BridgeInjector.MIN_PAUSED_QUEUE_MAX_BYTES);
        assertEquals(1, queue.add(h("h")));
        assertEquals(0, queue.add(q("a", "1")));
        assertEquals(List.of("a=1"), drained(queue));
    }

    @Test
    void byteCapsAreRangeChecked()
    {
        final BridgeInjector inj = new BridgeInjector("bytes-test", new Object());
        assertThrows(IllegalArgumentException.class, () -> inj.setPausedQueueBytes(1023, 1, 1024));
        assertThrows(IllegalArgumentException.class, () -> inj.setPausedQueueBytes((64L << 20) + 1, 1, 1024));
        assertThrows(IllegalArgumentException.class, () -> inj.setPausedQueueBytes(1024, -1, 1024));
        assertThrows(IllegalArgumentException.class, () -> inj.setPausedQueueBytes(1024, 10_001, 1024));
        assertThrows(IllegalArgumentException.class, () -> inj.setPausedQueueBytes(1024, 1, 1023));
        inj.setPausedQueueBytes(1024, 0, 64L << 20);
    }
}
