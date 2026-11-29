package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The write contract's helpers (0000-write-contract-sync.md, BHV-TX-04/05): reads wait on the EDT with a timeout and
 * fail soft; writes validate on the caller's thread, return at once and queue; queued work is FIFO with reads
 * (read-your-writes); guarded writes re-check in the EDT task; nothing throws into the page.
 */
class BridgeCallsTest
{
    private final BridgeCalls calls = new BridgeCalls(300);

    @Test
    void aReadRunsOnTheEdtAndFailsSoft()
    {
        assertEquals(Boolean.TRUE, calls.read("r", SwingUtilities::isEventDispatchThread, Boolean.FALSE));
        assertEquals("null", calls.read("r", () -> {
            throw new IllegalStateException("TAKX said no");
        }, "null"));
        assertEquals("[]", calls.read("r", () -> null, "[]"), "never a Java null");
    }

    @Test
    void aReadTimesOutToItsFailureValueWhenTheEdtIsBusy() throws Exception
    {
        try (BusyEdt busy = new BusyEdt())
        {
            final long t0 = System.nanoTime();
            assertEquals("null", calls.read("getSelfLocation", () -> "{}", "null"));
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 3_000);
        }
    }

    @Test
    void aWriteReturnsAtOnceWhileTheEdtIsBusyAndAppliesLater() throws Exception
    {
        final List<String> applied = new CopyOnWriteArrayList<>();
        final String r;
        try (BusyEdt busy = new BusyEdt())
        {
            final long t0 = System.nanoTime();
            r = calls.write("setPreference", "false", () -> BridgeCalls.Write.accepted(() -> applied.add("applied")));
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 100, "a write never waits for the EDT");
            assertEquals(List.of(), applied, "accepted, not applied");
        }
        assertEquals("true", r);
        Edt.drain();
        assertEquals(List.of("applied"), applied);
    }

    @Test
    void invalidInputGivesTheFailureValueAndQueuesNothing() throws Exception
    {
        final List<String> applied = new CopyOnWriteArrayList<>();
        assertEquals("null", calls.write("addMarker", "null", () -> {
            JsonArgs.latitude(91);
            return BridgeCalls.Write.accepted("uid", () -> applied.add("x"));
        }));
        assertEquals("null", calls.write("addMarker", "null", () -> {
            throw new NullPointerException("a bug");
        }));
        assertEquals("invalid stale: 5", calls.write("sendCot", "false", () -> BridgeCalls.Write.refused("invalid stale: 5")));
        assertEquals("uid-1", calls.write("addMarker", "null", () -> BridgeCalls.Write.accepted("uid-1", () -> applied.add("created"))));
        Edt.drain();
        assertEquals(List.of("created"), applied);
    }

    @Test
    void anExceptionInQueuedWorkIsLoggedNotThrown() throws Exception
    {
        assertEquals("true", calls.write("w", "false", () -> BridgeCalls.Write.accepted(() -> {
            throw new IllegalStateException("TAKX refused");
        })));
        calls.run("closeDropdown", () -> {
            throw new IllegalStateException("void method");
        });
        Edt.drain(); // the EDT survived
    }

    @Test
    void aReadAfterAWriteSeesIt() throws Exception
    {
        // BHV-HI-26: setItemMeta then getItemMeta in one JS task (the caller's thread stands in for JavaFX).
        final Map<String, String> meta = new ConcurrentHashMap<>();
        for (int i = 0; i < 50; i++)
        {
            final String v = "v" + i;
            calls.write("setItemMeta", "false", () -> BridgeCalls.Write.accepted(() -> meta.put("k", v)));
            assertEquals(v, calls.read("getItemMeta", () -> meta.get("k"), "null"));
        }
    }

    @Test
    void aGuardedWriteAnswersFromALookupAndRechecksInItsEdtTask() throws Exception
    {
        final Map<String, MapItem> map = new ConcurrentHashMap<>();
        final Map<String, String> mine = new HashMap<>(Map.of(Ownership.OWNER_KEY, "plugin-a"));
        map.put("m1", FakeItems.item("m1", mine));
        map.put("t1", FakeItems.item("t1", new HashMap<>(Map.of(Ownership.OWNER_KEY, "plugin-b"))));
        final List<String> removed = new CopyOnWriteArrayList<>();

        assertEquals("false", remove(map, "missing", removed));
        assertEquals("false", remove(map, "t1", removed), "another plugin's item");
        assertEquals("false", remove(map, null, removed), "invalid uid");

        // Ours at call time, but deleted and recreated by another plugin before the queued task runs.
        final CountDownLatch hold = new CountDownLatch(1);
        final CountDownLatch holding = new CountDownLatch(1);
        final String r;
        try
        {
            // Let the read hop through, then block the EDT so the change is queued behind the swap below.
            assertEquals("true", remove(map, "m1", removed, () -> {
                SwingUtilities.invokeLater(() -> {
                    holding.countDown();
                    await(hold);
                });
            }));
            assertTrue(holding.await(5, TimeUnit.SECONDS));
            map.put("m1", FakeItems.item("m1", new HashMap<>(Map.of(Ownership.OWNER_KEY, "plugin-b"))));
        } finally
        {
            hold.countDown();
        }
        Edt.drain();
        assertEquals(List.of(), removed, "the queued task re-checked ownership and did nothing");

        map.put("m2", FakeItems.item("m2", new HashMap<>(Map.of(Ownership.OWNER_KEY, "plugin-a"))));
        assertEquals("true", remove(map, "m2", removed));
        Edt.drain();
        assertEquals(List.of("m2"), removed);
    }

    private String remove(Map<String, MapItem> map, String uid, List<String> removed)
    {
        return remove(map, uid, removed, null);
    }

    private String remove(Map<String, MapItem> map, String uid, List<String> removed, Runnable afterLookup)
    {
        return calls.guardedWrite("removeMarker", () -> JsonArgs.nonEmpty("uid", uid), () -> {
            final MapItem item = map.get(uid);
            if (afterLookup != null) afterLookup.run();
            return item;
        }, Ownership.ownedBy("plugin-a"), item -> {
            map.remove(item.getUid());
            removed.add(item.getUid());
        });
    }

    private static void await(CountDownLatch l)
    {
        try
        {
            l.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
        }
    }

    /** Keeps the EDT busy until closed. */
    static final class BusyEdt implements AutoCloseable
    {
        private final CountDownLatch release = new CountDownLatch(1);

        BusyEdt() throws InterruptedException
        {
            final CountDownLatch busy = new CountDownLatch(1);
            SwingUtilities.invokeLater(() -> {
                busy.countDown();
                await(release);
            });
            assertTrue(busy.await(5, TimeUnit.SECONDS));
        }

        @Override
        public void close()
        {
            release.countDown();
        }
    }
}
