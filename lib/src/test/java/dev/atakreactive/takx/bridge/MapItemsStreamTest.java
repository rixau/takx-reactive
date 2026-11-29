package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The map item stream on #44's plumbing (#46): BHV-MI-05, -06, -18..-21, -25, -41, BHV-TX-06..08. */
class MapItemsStreamTest
{
    @SuppressWarnings("unchecked")
    private static List<String> uids(Map<String, Object> batch, String key)
    {
        return ((List<Object>) batch.get(key)).stream()
                .map(o -> o instanceof String s ? s : (String) ((Map<String, Object>) o).get("uid")).toList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> entry(Map<String, Object> batch, String key, String uid)
    {
        for (Object o : (List<Object>) batch.get(key))
        {
            if (uid.equals(((Map<String, Object>) o).get("uid"))) return (Map<String, Object>) o;
        }
        throw new AssertionError(uid + " not in " + key);
    }

    @Test
    void startingReplaysNothingAndAnAddArrivesAsAdded() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        r.host.marker("old", 1, 2, "existing");
        r.bridge.startMapItemStream();
        r.settle();
        assertEquals(List.of(), r.batches(), "BHV-MI-19: no replay of existing items");
        final String uid = r.bridge.addMarker("{\"lat\":1,\"lng\":2,\"title\":\"A\"}");
        r.settle();
        final List<Map<String, Object>> b = r.batches();
        assertEquals(1, b.size());
        assertEquals(List.of(uid), uids(b.get(0), "added"));
        assertEquals("h-g-i-g-o", entry(b.get(0), "added", uid).get("how"));
    }

    @Test
    void everyBridgeChangeSurfacesAsAnUpdate() throws Exception
    {
        // BHV-MI-05: even when TAKX's own listeners don't report the change (the fake reports nothing itself).
        final MapItemsRig r = new MapItemsRig();
        r.host.marker("m", 1, 2, "A");
        r.bridge.startMapItemStream();
        r.settle();
        assertEquals("true", r.bridge.updateMarker("m", "{\"title\":\"B\"}"));
        r.settle();
        assertEquals("B", entry(r.batches().get(0), "updated", "m").get("title"));
        assertEquals("true", r.bridge.setItemMeta("m", "remarks", "on station"));
        r.settle();
        assertEquals("on station", entry(r.batches().get(0), "updated", "m").get("remarks"));
        assertEquals("true", r.bridge.setItemMeta("m", "foo", "y"));
        r.settle();
        final Map<String, Object> e = entry(r.batches().get(0), "updated", "m");
        assertFalse(e.containsKey("foo"), "BHV-MI-16: only well-known keys are fields");
        assertEquals("true", r.bridge.setMarkerIcon("m", "{\"iconUri\":\"asset://icons/rally.png\"}"));
        r.settle();
        assertTrue(((String) entry(r.batches().get(0), "updated", "m").get("iconUri")).endsWith("icons/rally.png"));
    }

    @Test
    void addThenUpdateInOneTaskWorksBeforeTheMarkerExists() throws Exception
    {
        // BHV-MI-03 / BHV-TX-04: the uid is pending, so update answers 'true' and applies behind the create.
        final MapItemsRig r = new MapItemsRig();
        r.bridge.startMapItemStream();
        final String uid = r.bridge.addMarker("{\"lat\":1,\"lng\":2,\"title\":\"A\"}");
        assertEquals("true", r.bridge.updateMarker(uid, "{\"title\":\"B\"}"));
        assertEquals("true", r.bridge.setItemMeta(uid, "k", "v"));
        r.settle();
        assertEquals("B", r.host.state(uid).title);
        final Map<String, Object> b = r.batches().get(0);
        assertEquals(List.of(uid), uids(b, "added"));
        assertEquals("B", entry(b, "added", uid).get("title"), "the update replaced the added entry");
        assertEquals(List.of(), uids(b, "updated"));
    }

    @Test
    void removeThenUpdateInOneTaskLeavesOnlyTheRemoval() throws Exception
    {
        // BHV-MI-06: a change queued behind a removal finds nothing and emits nothing.
        final MapItemsRig r = new MapItemsRig();
        final String uid = r.bridge.addMarker("{\"lat\":1,\"lng\":2,\"title\":\"A\"}");
        r.settle();
        r.bridge.startMapItemStream();
        r.settle();
        assertEquals("true", r.bridge.removeMarker(uid));
        r.bridge.updateMarker(uid, "{\"title\":\"B\"}"); // 'true' (read hop saw it) or 'false': either way a no-op
        r.settle();
        final Map<String, Object> b = r.batches().get(0);
        assertEquals(List.of(uid), uids(b, "removed"));
        assertEquals(List.of(), uids(b, "updated"));
        assertEquals(List.of(), uids(b, "added"));
    }

    @Test
    void changesOfAnItemOffTheMapAreDropped() throws Exception
    {
        // BHV-MI-25
        final MapItemsRig r = new MapItemsRig();
        final FakeMapItemsHost.State s = r.host.marker("m", 1, 2, "A");
        r.bridge.startMapItemStream();
        r.settle();
        s.onMap = false;
        r.host.change(s);
        assertEquals(List.of(), r.batches());
    }

    @RepeatedTest(20)
    void anUpdateNeverFollowsARemovalOfTheSameUid() throws Exception
    {
        // BHV-MI-41: a background thread keeps changing the marker while the EDT removes it.
        final MapItemsRig r = new MapItemsRig();
        final FakeMapItemsHost.State s = r.host.marker("m", 1, 2, "A");
        r.bridge.startMapItemStream();
        r.settle();
        final AtomicBoolean stop = new AtomicBoolean();
        final CountDownLatch going = new CountDownLatch(1);
        final Thread mover = new Thread(() -> {
            going.countDown();
            while (!stop.get())
            {
                s.lat = Math.random();
                r.host.change(s);
            }
        });
        mover.start();
        going.await();
        Edt.run(() -> r.host.disappear(s));
        Thread.sleep(5);
        stop.set(true);
        mover.join();
        for (Map<String, Object> b : r.batches())
        {
            if (uids(b, "removed").contains("m")) assertFalse(uids(b, "updated").contains("m"), "update after removal: " + b);
        }
    }

    @Test
    void stopDetachesThenDiscardsAndAPageLoadResets() throws Exception
    {
        // BHV-MI-21, BHV-TX-06
        final MapItemsRig r = new MapItemsRig();
        final FakeMapItemsHost.State s = r.host.marker("m", 1, 2, "A");
        r.bridge.startMapItemStream();
        r.bridge.startMapItemStream();
        r.settle();
        r.bridge.stopMapItemStream();
        r.settle();
        r.host.change(s);
        assertEquals(1, r.batches().size(), "still running at count 1");
        r.host.change(s);
        r.bridge.stopMapItemStream(); // a change pending, then the last stop
        r.settle();
        assertEquals(List.of(), r.batches(), "nothing after the last stop");
        assertEquals(0, r.host.itemListeners.size());

        r.bridge.startMapItemStream();
        r.settle();
        r.host.change(s);
        r.bridge.pageLoading("reload");
        r.settle();
        assertEquals(List.of(), r.batches(), "a page load drops the pending batch");
        assertEquals(0, r.bridge.domains.mapItems.stream.count());
        assertEquals(0, r.host.itemListeners.size(), "and detaches");
    }

    @Test
    void aPausedPanelDropsTheBatchButTheStreamKeepsRunning() throws Exception
    {
        // BHV-TX-07
        final MapItemsRig r = new MapItemsRig();
        final FakeMapItemsHost.State s = r.host.marker("m", 1, 2, "A");
        r.bridge.startMapItemStream();
        r.settle();
        r.target.paused = true;
        r.host.change(s);
        assertEquals(List.of(), r.batches());
        r.target.paused = false;
        r.host.change(s);
        assertEquals(1, r.batches().size());
        assertEquals(1, r.host.itemListeners.size());
    }

    @Test
    void eventsBeforeThePanelExistAreDropped() throws Exception
    {
        // BHV-TX-08: a bridge with no panel yet has no active stream.
        final FakeMapItemsHost host = new FakeMapItemsHost();
        final BridgeContext ctx = new BridgeContext(TakxServices.withFakes(null, Map.of(MapItemsHost.class, host)),
                new BridgeCalls(5_000), new FakeScheduler());
        final TakxBridge b = new TakxBridge(() -> "5.8.0", ctx);
        b.startMapItemStream();
        Edt.drain();
        assertFalse(b.domains.mapItems.stream.active());
        assertEquals(0, host.itemListeners.size());
    }

    @Test
    void readYourWrites() throws Exception
    {
        // BHV-HI-26 (atak-reactive returned the old value): no settle between the write and the read.
        final MapItemsRig r = new MapItemsRig();
        r.host.marker("m", 1, 2, "A");
        for (int i = 0; i < 20; i++)
        {
            assertEquals("true", r.bridge.setItemMeta("m", "k", "v" + i));
            assertEquals("v" + i, r.bridge.getItemMeta("m", "k"));
        }
    }

    @Test
    void theMapItemsChangedFixturesFoldFromChanges() throws Exception
    {
        final Map<String, Object> marker = MapItemsRig.typeCase("marker");
        final Json.Obj m = MapItemSerializer.toObj(MapItemsRig.item(marker));
        final String uid = (String) marker.get("uid");
        final MapItemsBatch.Change add = MapItemsBatch.Change.added(uid, m);
        // "removed and re-added in one batch": removed first, then added; "removal of an unknown uid is ignored" by
        // the store, never by Java (BHV-MI-28).
        final Map<String, Object> reAdded = parse(MapItemsBatch.serialize(List.of(MapItemsBatch.Change.removed(uid), add)));
        assertEquals(List.of(uid), uids(reAdded, "removed"));
        assertEquals(List.of(uid), uids(reAdded, "added"));
        assertEquals(marker, entry(reAdded, "added", uid));
        assertEquals(List.of("never-seen"), uids(parse(MapItemsBatch.serialize(List.of(MapItemsBatch.Change.removed("never-seen")))), "removed"));
        assertEquals(null, MapItemsBatch.serialize(List.of()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parse(String json)
    {
        return (Map<String, Object>) Json.parse(json);
    }
}
