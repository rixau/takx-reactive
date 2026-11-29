package dev.atakreactive.takx.bridge;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Markers and BHV-TX-11 / BHV-TX-10 / BHV-MI-34 (#46): stamping, never adopting, plugin-wide ownership, destroy. */
class MarkersOwnershipTest
{
    private static String add(MapItemsRig r, String uid)
    {
        return r.bridge.addMarker("{\"lat\":1,\"lng\":2,\"title\":\"t\"" + (uid == null ? "" : ",\"uid\":\"" + uid + "\"") + "}");
    }

    @Test
    void anotherPanelOfThePluginRemovesItAnotherPluginCannot() throws Exception
    {
        final FakeMapItemsHost map = new FakeMapItemsHost();
        final MapItemsRig a = new MapItemsRig(map, MapItemsRig.PLUGIN);
        final MapItemsRig b = new MapItemsRig(map, MapItemsRig.PLUGIN);
        final MapItemsRig other = new MapItemsRig(map, MapItemsRig.OTHER);
        final String uid = add(a, null);
        a.settle();
        assertTrue(b.bridge.getPluginMarkers().contains(uid), "the plugin's, whichever panel created it");
        assertEquals("[]", other.bridge.getPluginMarkers());
        assertEquals("false", other.bridge.removeMarker(uid));
        assertEquals("true", b.bridge.removeMarker(uid));
        b.settle();
        assertNull(map.state(uid));
    }

    @Test
    void twoCreatesOfOneUidBackToBack() throws Exception
    {
        // BHV-TX-11 rally-3: the second creates nothing, the item keeps the first owner's tag.
        final FakeMapItemsHost map = new FakeMapItemsHost();
        final MapItemsRig a = new MapItemsRig(map, MapItemsRig.OTHER);
        final MapItemsRig b = new MapItemsRig(map, MapItemsRig.PLUGIN);
        assertEquals("rally-3", add(a, "rally-3"));
        final String second = add(b, "rally-3"); // FIFO: its read hop may already see a's marker
        assertTrue(second.equals("rally-3") || second.equals("null"), second);
        a.settle();
        b.settle();
        assertEquals(1, map.items.size());
        assertEquals(MapItemsRig.OTHER, map.state("rally-3").meta.get(Ownership.OWNER_KEY));
        assertEquals(List.of("create rally-3"), map.calls.stream().filter(c -> c.startsWith("create")).toList());
        assertEquals("false", b.bridge.removeMarker("rally-3"), "released: answered from the map");
        assertEquals("[]", b.bridge.getPluginMarkers());
        assertEquals(0, b.ctx.pendingCreates.size());
    }

    @Test
    void aCreateTakxAnswersWithAnExistingObjectIsRefusedAndNothingIsStamped() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        final FakeMapItemsHost.State existing = r.host.add("elsewhere");
        r.host.items.remove(existing); // not under the uid, so the uid check passes; TAKX still returns it
        r.host.createReturnsExisting = existing.proxy;
        final String uid = add(r, "new-uid");
        r.settle();
        assertNull(existing.meta.get(Ownership.OWNER_KEY), "never adopted");
        assertEquals("[]", r.bridge.getPluginMarkers());
        assertFalse(r.bridge.domains.markers.createdHere().contains(uid));
    }

    @Test
    void aUidThatAppearsWhileTheCreateIsQueuedIsNotCreated() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        r.host.afterItems = () -> r.host.marker("x", 0, 0, "theirs");
        assertEquals("x", add(r, "x"));
        r.settle();
        assertEquals(1, r.host.items.size());
        assertNull(r.host.state("x").meta.get(Ownership.OWNER_KEY));
    }

    @Test
    void aPendingCreateRefusesASecondCreateOfTheUid() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        assertEquals("dup", add(r, "dup"));
        assertEquals("null", add(r, "dup"));
        r.settle();
        assertEquals("null", add(r, "dup"), "on the map now");
    }

    @Test
    void destroyRemovesWhatThisPanelCreatedOnlyIfStillOurs() throws Exception
    {
        final FakeMapItemsHost map = new FakeMapItemsHost();
        final MapItemsRig a = new MapItemsRig(map, MapItemsRig.PLUGIN);
        final MapItemsRig b = new MapItemsRig(map, MapItemsRig.PLUGIN);
        final String mine = add(a, "mine");
        final String gone = add(a, "gone");
        final String recreated = add(a, "recreated");
        final String panelB = add(b, "panel-b");
        a.settle();
        b.settle();
        assertEquals(Set.of(mine, gone, recreated), a.bridge.domains.markers.createdHere());
        // Deleted and re-created by someone else under the same uid: left alone.
        Edt.run(() -> map.disappear(map.state(recreated)));
        map.marker(recreated, 0, 0, "someone else's");
        assertEquals("true", a.bridge.removeMarker(gone));
        a.settle();
        Edt.run(a.ctx::panelDestroyed);
        assertNull(map.state(mine));
        assertNotNull(map.state(recreated));
        assertNotNull(map.state(panelB), "another panel's markers are untouched");
        // A page reload removes nothing (BHV-TX-06).
        b.bridge.pageLoading("reload");
        assertTrue(b.bridge.getPluginMarkers().contains(panelB));
    }

    @Test
    void createsQueuedBehindADestroyCreateNothing() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        javax.swing.SwingUtilities.invokeLater(r.ctx::panelDestroyed);
        final String uid = add(r, null); // generated: no read hop, the create queues behind the destroy
        r.settle();
        assertNull(r.host.state(uid));
    }
}
