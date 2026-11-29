package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The four findings of review round 1 on PR #46/#62, each reproduced and fixed. */
class MapItemsReviewRound1Test
{
    static
    {
        FakeMapItemsHost.allowTestIcons();
    }

    // --- 1. asset:// must not escape the plugin jar

    @Test
    void assetPathsOnlyOnAParentLoaderAreRefused() throws Exception
    {
        // On the test class path these exist only in TAKX's platform jar or the JDK, never in the "plugin".
        final ClassLoader cl = MarkerIcons.class.getClassLoader();
        assertNotNull(cl.getResource("icons/Data-Sync_32x32.png"), "the probe resource exists on the class path");
        assertTrue(cl.getResource("icons/Data-Sync_32x32.png").toString().contains("platform-5.8.0.jar"));
        assertNull(MarkerIcons.resolve("asset://icons/Data-Sync_32x32.png"), "TAKX's platform jar is not the plugin's");
        assertNull(MarkerIcons.resolve("asset://gov/takx/api/mapobject/IMapObject.class"));
        assertNull(MarkerIcons.resolve("asset://java/lang/Object.class"));
        assertNull(MarkerIcons.resolve("asset://META-INF/MANIFEST.MF"));
        assertNull(MarkerIcons.resolve("asset://%2e%2e/icons/rally.png"));
        assertNotNull(MarkerIcons.resolve("asset://icons/rally.png"), "the plugin's own image still resolves");
    }

    @Test
    void onlyImageFilesAreIcons() throws Exception
    {
        assertTrue(MarkerIcons.isImage("a/b.PNG"));
        assertFalse(MarkerIcons.isImage("a/b.class"));
        assertFalse(MarkerIcons.isImage("a/b"));
        assertNull(MarkerIcons.resolve("shell:/icons/x.txt"));
        assertNotNull(MarkerIcons.resolve("shell:/icons/x.png"));
    }

    @Test
    void thePluginRootIsItsJarOrClassDirectory()
    {
        final String root = MarkerIcons.rootOf(MarkerIcons.class);
        assertNotNull(root);
        assertTrue(MarkerIcons.class.getResource("MarkerIcons.class").toString()
                .equals(root + "dev/atakreactive/takx/bridge/MarkerIcons.class"), root);
        assertEquals(root, MarkerIcons.pluginRoot());
    }

    // --- 2. a non-string owner tag on one item

    @Test
    void aMalformedOwnerTagIsForeignAndBreaksNothing() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        final FakeMapItemsHost.State bad = r.host.marker("bad", 1, 2, "raw TAKX API");
        bad.meta.put(Ownership.OWNER_KEY, Boolean.TRUE); // setMetaBoolean("takx-reactive.owner", true)
        final String mine = r.bridge.addMarker("{\"lat\":1,\"lng\":2,\"title\":\"t\"}");
        r.settle();
        final String list = r.bridge.getPluginMarkers();
        assertTrue(list.contains(mine), "one bad item doesn't empty every plugin's list: " + list);
        assertFalse(list.contains("\"bad\""));
        assertEquals("false", r.bridge.removeMarker("bad"));
        assertEquals(Ownership.MALFORMED, Edt.call(() -> Ownership.ownerOf(bad.proxy)));
        assertEquals(Ownership.Stamp.FOREIGN, Edt.call(() -> Ownership.stampCreated(bad.proxy, MapItemsRig.PLUGIN)));
        assertEquals(Boolean.TRUE, bad.meta.get(Ownership.OWNER_KEY), "never re-tagged");
        assertTrue(r.bridge.getMapItemsSnapshot().contains("\"bad\""));
    }

    // --- 3. a removal can't be undone by an older update in a later batch

    @Test
    @SuppressWarnings("unchecked")
    void anUpdateReadBeforeARemovalNeverLandsInALaterBatch() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        final FakeMapItemsHost.State s = r.host.marker("m", 1, 2, "A");
        r.bridge.startMapItemStream();
        r.settle();
        final CountDownLatch reading = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        r.host.duringRead = () -> {
            if (Thread.currentThread().getName().equals("mover"))
            {
                reading.countDown();
                await(release);
            }
        };
        // A background change has passed the on-map check and is serializing the item...
        final Thread mover = new Thread(() -> r.host.change(s), "mover");
        mover.start();
        assertTrue(reading.await(5, TimeUnit.SECONDS));
        // ...when TAKX takes the item off the map and notifies the removal.
        final Thread remover = new Thread(() -> r.host.disappear(s), "remover");
        remover.start();
        waitBlockedOrDone(remover);
        final List<Map<String, Object>> batches = new ArrayList<>(r.batches()); // the removal's batch may flush now
        release.countDown();
        mover.join(5_000);
        remover.join(5_000);
        batches.addAll(r.batches());
        // Whatever the batching, the last word on m is its removal.
        String last = null;
        for (Map<String, Object> b : batches)
        {
            for (Object o : (List<Object>) b.get("updated")) if ("m".equals(((Map<String, Object>) o).get("uid"))) last = "updated";
            if (((List<Object>) b.get("removed")).contains("m")) last = "removed";
        }
        assertEquals("removed", last, "batches: " + batches);
    }

    private static void await(CountDownLatch l)
    {
        try
        {
            l.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
        }
    }

    /** Waits until {@code t} is blocked on the change lock (or finished, which the old code did at once). */
    private static void waitBlockedOrDone(Thread t) throws InterruptedException
    {
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < until)
        {
            final Thread.State st = t.getState();
            if (st == Thread.State.BLOCKED || st == Thread.State.TERMINATED) return;
            Thread.sleep(1);
        }
    }

    // --- 4. duplicate uids: our object first

    @Test
    void withDuplicateUidsWritesAndReadsUseOurObject() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        final FakeMapItemsHost.State theirs = r.host.marker("dup", 5, 6, "theirs"); // first in TAKX's order, untagged
        final FakeMapItemsHost.State ours = MapItemsRig.owned(r.host.marker("dup", 1, 2, "ours"), MapItemsRig.PLUGIN);
        assertEquals("ours", ((Map<?, ?>) Json.parse(r.bridge.getMapItem("dup"))).get("title"));
        assertEquals("true", r.bridge.updateMarker("dup", "{\"title\":\"moved\",\"lat\":3,\"lng\":4}"));
        assertEquals("true", r.bridge.setMarkerIcon("dup", "{\"iconUri\":\"asset://icons/rally.png\"}"));
        assertEquals("true", r.bridge.setItemMeta("dup", "k", "v"));
        assertEquals("true", r.bridge.setItemMetaDouble("dup", "d", 1.5));
        assertEquals("v", r.bridge.getItemMeta("dup", "k"));
        r.settle();
        assertEquals("moved", ours.title);
        assertEquals(3.0, ours.lat);
        assertNotNull(ours.iconUri);
        assertEquals("v", ours.meta.get("k"));
        assertEquals("theirs", theirs.title);
        assertEquals(5.0, theirs.lat);
        assertNull(theirs.iconUri);
        assertFalse(theirs.meta.containsKey("k"));
        assertFalse(theirs.meta.containsKey("d"));
        // Neither ours: the first in TAKX's order, deterministically (a foreign restyle, as BHV-TX-11 allows).
        final MapItemsRig other = new MapItemsRig(r.host, MapItemsRig.OTHER);
        assertEquals("theirs", ((Map<?, ?>) Json.parse(other.bridge.getMapItem("dup"))).get("title"));
    }
}
