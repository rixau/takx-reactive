package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Review round 1 on PR #58, item 2: creates held as "accepted, not yet applied" on the JavaFX thread (the test thread
 * plays it), released from the EDT through a non-waiting post, so add-then-update in one JS task answers 'true'
 * (BHV-TX-04 Verify, BHV-MI-03), and a refused create releases its uid (BHV-TX-11). Plus the panel view for #52.
 */
class PendingCreatesTest
{
    private final FakeTarget page = new FakeTarget();
    private final BridgeContext ctx = new BridgeContext(TakxServices.withFakes(null, Map.of()), new BridgeCalls(500),
            new FakeScheduler());
    private final Map<String, MapItem> map = new ConcurrentHashMap<>();
    private final List<String> log = new CopyOnWriteArrayList<>();

    PendingCreatesTest()
    {
        ctx.attach("plugin-a", page, page);
    }

    /** addMarker as #46 would write it, against a fake map. */
    private String addMarker(String uid)
    {
        return ctx.calls.create("addMarker", ctx.pendingCreates, () -> new BridgeCalls.Create(JsonArgs.nonEmpty("uid", uid), () -> {
            if (map.containsKey(uid)) return false; // never adopt
            final MapItem item = FakeItems.item(uid, new HashMap<>());
            Ownership.stampCreated(item, ctx.owner());
            map.put(uid, item);
            log.add("created " + uid);
            return true;
        }));
    }

    /** updateMarker/removeMarker as #46 would write it. */
    private String removeMarker(String uid)
    {
        return ctx.calls.guardedWrite("removeMarker", ctx.pendingCreates, uid, () -> JsonArgs.nonEmpty("uid", uid),
                () -> map.get(uid), Ownership.ownedBy(ctx.owner()), item -> {
                    map.remove(item.getUid());
                    log.add("removed " + item.getUid());
                });
    }

    @Test
    void addThenRemoveInOneJsTaskAnswersTrueAndAppliesInOrder() throws Exception
    {
        try (BridgeCallsTest.BusyEdt busy = new BridgeCallsTest.BusyEdt())
        {
            assertEquals("m1", addMarker("m1"));
            assertEquals("true", removeMarker("m1"), "no read hop: the uid is pending");
            assertTrue(ctx.pendingCreates.contains("m1"));
        }
        Edt.drain();
        assertEquals(List.of("created m1", "removed m1"), log);
        page.runFx(); // the create's release arrives on the JavaFX thread
        assertFalse(ctx.pendingCreates.contains("m1"));
        assertEquals("false", removeMarker("m1"), "released: answered from the map now");
    }

    @Test
    void aRefusedCreateReleasesItsUidAndActsOnNothing() throws Exception
    {
        map.put("taken", FakeItems.item("taken", new HashMap<>(Map.of(Ownership.OWNER_KEY, "plugin-b"))));
        assertEquals("taken", addMarker("taken"), "accepted, not applied");
        assertEquals("true", removeMarker("taken"), "still pending: accepted");
        Edt.drain();
        assertTrue(map.containsKey("taken"), "the queued remove re-checked ownership on the EDT");
        assertEquals(List.of(), log);
        page.runFx();
        assertEquals(0, ctx.pendingCreates.size());
        assertEquals("false", removeMarker("taken"));
    }

    @Test
    void aSecondCreateOfAnInFlightUidAndInvalidInputAnswerNull() throws Exception
    {
        try (BridgeCallsTest.BusyEdt busy = new BridgeCallsTest.BusyEdt())
        {
            assertEquals("m2", addMarker("m2"));
            assertEquals("null", addMarker("m2"));
            assertEquals("null", addMarker(""));
        }
        Edt.drain();
        assertEquals(List.of("created m2"), log);
    }

    @Test
    void anEntryTimesOutIfItsCreateNeverReportsBack()
    {
        final AtomicLong now = new AtomicLong();
        final List<Runnable> fx = new CopyOnWriteArrayList<>();
        final PendingCreates p = new PendingCreates(now::get, fx::add);
        assertTrue(p.accept("u"));
        assertFalse(p.accept("u"));
        now.addAndGet(PendingCreates.TIMEOUT_MS + 1);
        assertFalse(p.contains("u"));
        assertTrue(p.accept("u"));
        p.release("u");
        assertTrue(p.contains("u"), "released only when the JavaFX thread runs the post");
        fx.forEach(Runnable::run);
        assertFalse(p.contains("u"));
    }

    @Test
    void thePanelViewIsEdtOnly() throws Exception
    {
        assertThrows(IllegalStateException.class, ctx::panel);
        assertSame(page.component, Edt.call(() -> ctx.panel().component()));
        page.destroyed = true;
        assertTrue(Edt.call(() -> ctx.panel().isDestroyed()));
    }
}
