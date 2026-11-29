package dev.atakreactive.takx.bridge;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shapes and BHV-TX-11 / BHV-TX-10 / BHV-GE-05, -11, -13, -14, -38 (#48): stamping in the initializer, never
 * adopting, the duplicate-uid rule, plugin-wide ownership, foreign and TAKX-created shapes, archived shapes and
 * destroy.
 */
class ShapesOwnershipTest
{
    private static final String TRIANGLE = "[{\"lat\":1,\"lng\":1},{\"lat\":1,\"lng\":2},{\"lat\":2,\"lng\":2}]";

    private static String polygon(ShapesRig r, String uid)
    {
        return r.bridge.addShape("{\"points\":" + TRIANGLE + (uid == null ? "" : ",\"uid\":\"" + uid + "\"") + "}");
    }

    private static String circle(ShapesRig r, String uid, boolean archive)
    {
        return r.bridge.addCircle("{\"center\":{\"lat\":1,\"lng\":2},\"radius\":50,\"archive\":" + archive
                + (uid == null ? "" : ",\"uid\":\"" + uid + "\"") + "}");
    }

    @Test
    void anotherPanelOfThePluginUpdatesAndRemovesItAnotherPluginCannot() throws Exception
    {
        final FakeShapesHost map = new FakeShapesHost(new FakeMapItemsHost());
        final ShapesRig a = new ShapesRig(map, ShapesRig.PLUGIN);
        final ShapesRig b = new ShapesRig(map, ShapesRig.PLUGIN);
        final ShapesRig other = new ShapesRig(map, ShapesRig.OTHER);
        final String uid = polygon(a, null);
        a.settle();
        assertTrue(b.bridge.getPluginShapes().contains(uid), "the plugin's, whichever panel created it");
        assertEquals("[]", other.bridge.getPluginShapes());
        assertEquals("false", other.bridge.updateShape(uid, "{\"title\":\"x\"}"));
        assertEquals("false", other.bridge.removeShape(uid));
        assertEquals("true", b.bridge.updateShape(uid, "{\"title\":\"B\"}"));
        b.settle();
        assertEquals("B", map.map.state(uid).title);
        assertEquals("true", b.bridge.removeShape(uid));
        b.settle();
        assertNull(map.map.state(uid));
    }

    @Test
    void takxUsersShapesAndMarkersAreNotOurs() throws Exception
    {
        final ShapesRig r = new ShapesRig();
        r.shapes.shape("drawn", ShapesHost.POLYGON, null); // drawn in TAKX: no tag
        r.shapes.shape("arrow", ShapesHost.OTHER, null);
        MapItemsRig.owned(r.map.marker("marker", 1, 2, "ours"), ShapesRig.PLUGIN);
        // A malformed tag (a boolean under the key) is foreign to every plugin (#46 review round 1).
        r.shapes.shape("bad-tag", ShapesHost.CIRCLE, null).meta.put(Ownership.OWNER_KEY, Boolean.TRUE);
        for (String uid : List.of("drawn", "arrow", "marker", "bad-tag"))
        {
            assertEquals("false", r.bridge.updateShape(uid, "{\"title\":\"x\"}"), uid);
            assertEquals("false", r.bridge.removeShape(uid), uid);
        }
        assertEquals("[]", r.bridge.getPluginShapes());
        r.settle();
        assertEquals(4, r.map.items.size(), "nothing removed");
        assertTrue(r.shapes.calls.isEmpty(), "nothing applied or deleted");
        // and markers' removeMarker doesn't remove our shapes either (#46: point markers only)
        final String mine = polygon(r, null);
        r.settle();
        assertEquals("false", r.bridge.removeMarker(mine));
    }

    @Test
    void aCreateTakxAnswersWithAnExistingObjectIsRefusedAndNothingIsStamped() throws Exception
    {
        final ShapesRig r = new ShapesRig();
        final FakeMapItemsHost.State existing = r.shapes.shape("elsewhere", ShapesHost.CIRCLE, null);
        r.map.items.remove(existing); // not under the uid, so the uid check passes; TAKX still returns it
        r.shapes.createReturnsExisting = existing.proxy;
        final String uid = circle(r, "new-uid", false);
        r.settle();
        assertNull(existing.meta.get(Ownership.OWNER_KEY), "never adopted");
        assertEquals("[]", r.bridge.getPluginShapes());
        assertFalse(r.bridge.domains.shapes.createdHere().contains(uid));
        assertEquals(0, r.ctx.pendingCreates.size(), "the uid is released");
    }

    @Test
    void aUidAlreadyOnTheMapIsRefusedWhateverTheItem() throws Exception
    {
        final ShapesRig r = new ShapesRig();
        r.map.marker("m-1", 1, 2, "a marker");
        r.shapes.shape("s-1", ShapesHost.POLYGON, ShapesRig.PLUGIN); // even our own shape: no second object
        assertEquals("null", polygon(r, "m-1"));
        assertEquals("null", circle(r, "s-1", true));
        r.settle();
        assertTrue(r.shapes.calls.isEmpty(), "TAKX not asked");
        assertEquals("ok", polygon(r, "ok"));
        assertEquals("null", polygon(r, "ok"), "a create of it is in flight");
        r.settle();
        assertEquals("null", circle(r, "ok", true), "on the map now");
    }

    @Test
    void aUidThatAppearsWhileTheCreateIsQueuedIsNotCreated() throws Exception
    {
        final ShapesRig r = new ShapesRig();
        r.map.afterItems = () -> r.shapes.shape("x", ShapesHost.POLYGON, null); // after the read hop's lookup
        assertEquals("x", polygon(r, "x"));
        r.settle();
        assertEquals(1, r.map.items.size());
        assertNull(r.map.state("x").meta.get(Ownership.OWNER_KEY), "the other item is not stamped");
        assertEquals("false", r.bridge.removeShape("x"), "released: answered from the map");
    }

    @Test
    void twoCreatesOfOneUidBackToBack() throws Exception
    {
        final FakeShapesHost map = new FakeShapesHost(new FakeMapItemsHost());
        final ShapesRig a = new ShapesRig(map, ShapesRig.OTHER);
        final ShapesRig b = new ShapesRig(map, ShapesRig.PLUGIN);
        assertEquals("dup", polygon(a, "dup"));
        final String second = polygon(b, "dup"); // FIFO: its read hop may already see a's shape
        assertTrue(second.equals("dup") || second.equals("null"), second);
        a.settle();
        b.settle();
        assertEquals(1, map.map.items.size());
        assertEquals(ShapesRig.OTHER, map.map.state("dup").meta.get(Ownership.OWNER_KEY));
        assertEquals(1, map.calls.stream().filter(c -> c.startsWith("create")).count());
        assertEquals("false", b.bridge.removeShape("dup"));
        assertEquals("[]", b.bridge.getPluginShapes());
    }

    @Test
    void anUpdateOrRemoveRightAfterTheAddWorksBeforeTheShapeExists() throws Exception
    {
        final ShapesRig r = new ShapesRig();
        final String rect = r.bridge.addRectangle("{\"points\":[{\"lat\":1,\"lng\":1},{\"lat\":1,\"lng\":2},"
                + "{\"lat\":2,\"lng\":2},{\"lat\":2,\"lng\":1}]}");
        // Pending: answered on the JavaFX thread, the kind known from the accepted create.
        assertEquals("false", r.bridge.updateShape(rect, "{\"points\":[{\"lat\":1,\"lng\":1},{\"lat\":2,\"lng\":2}]}"));
        assertEquals("true", r.bridge.updateShape(rect, "{\"title\":\"T\"}"));
        final String gone = polygon(r, null);
        assertEquals("true", r.bridge.removeShape(gone));
        r.settle();
        assertEquals("T", r.map.state(rect).title);
        assertNull(r.map.state(gone));
    }

    @Test
    void updateShapeIsAllOrNothingAndTypeDirected() throws Exception
    {
        final ShapesRig r = new ShapesRig();
        final String c = circle(r, "c", true);
        final String p = polygon(r, "p");
        r.settle();
        assertEquals("false", r.bridge.updateShape(c, "{\"title\":\"x\",\"radius\":-1}"));
        assertEquals("false", r.bridge.updateShape(c, "{\"title\":\"x\",\"rings\":26}"));
        assertEquals("false", r.bridge.updateShape(c, "{\"title\":\"x\",\"center\":{\"lat\":91,\"lng\":0}}"));
        assertEquals("false", r.bridge.updateShape(p, "{\"points\":[{\"lat\":1,\"lng\":1},{\"lat\":2,\"lng\":2}]}"), "a polygon needs 3");
        assertEquals("false", r.bridge.updateShape(c, "{"));
        r.settle();
        assertTrue(r.shapes.calls.stream().noneMatch(x -> x.startsWith("apply")), "nothing applied");
        assertEquals("true", r.bridge.updateShape(c, "{\"radius\":900,\"rings\":2,\"width\":5,\"points\":[{\"lat\":1,\"lng\":1}]}"));
        assertEquals("true", r.bridge.updateShape(p, "{\"closed\":false,\"strokeColor\":\"#80ff0000\",\"fillColor\":null}"));
        r.settle();
        assertEquals(900.0, r.shapes.of(c).radius);
        assertEquals(2, r.shapes.of(c).rings);
        assertEquals(ShapesHost.POLYGON, r.shapes.of(p).kind, "closed can't change the kind in TAKX");
        assertEquals(0x80FF0000, r.shapes.of(p).strokeColor);
        assertEquals(0x33FF0000, r.shapes.of(p).fillColor, "JSON null is absent");
    }

    @Test
    void destroyRemovesThisPanelsNonArchivedShapesOnlyIfStillOursArchivedOnesStay() throws Exception
    {
        final FakeShapesHost map = new FakeShapesHost(new FakeMapItemsHost());
        final ShapesRig a = new ShapesRig(map, ShapesRig.PLUGIN);
        final ShapesRig b = new ShapesRig(map, ShapesRig.PLUGIN);
        final String temp = circle(a, "temp", false);
        final String archived = circle(a, "archived", true);
        final String recreated = circle(a, "recreated", false);
        final String removed = circle(a, "removed", false);
        final String panelB = circle(b, "panel-b", false);
        a.settle();
        b.settle();
        assertEquals(Set.of(temp, recreated, removed), a.bridge.domains.shapes.createdHere());
        // Deleted and re-created by someone else under the same uid: left alone.
        Edt.run(() -> map.map.disappear(map.map.state(recreated)));
        map.shape(recreated, ShapesHost.CIRCLE, null);
        assertEquals("true", a.bridge.removeShape(removed));
        a.settle();
        Edt.run(a.ctx::panelDestroyed);
        assertNull(map.map.state(temp));
        assertNotNull(map.map.state(archived), "archived shapes survive destroy (BHV-TX-10)");
        assertNotNull(map.map.state(recreated));
        assertNotNull(map.map.state(panelB), "another panel's shapes are untouched");
        assertEquals(List.of("delete removed", "delete temp"),
                map.calls.stream().filter(c -> c.startsWith("delete")).toList());
        // The archived shape stays the plugin's: a new bridge of the plugin (a restart) lists, updates and removes it.
        final ShapesRig later = new ShapesRig(map, ShapesRig.PLUGIN);
        assertTrue(later.bridge.getPluginShapes().contains("\"archived\""));
        assertEquals("true", later.bridge.updateShape(archived, "{\"radius\":10}"));
        assertEquals("true", later.bridge.removeShape(archived));
        later.settle();
        assertNull(map.map.state(archived));
        // A page reload removes nothing (BHV-TX-06).
        b.bridge.pageLoading("reload");
        assertTrue(b.bridge.getPluginShapes().contains(panelB));
    }

    @Test
    void aShapeUidReusedForAPendingMarkerIsNotAShape() throws Exception
    {
        // Review round 1 on PR #68: the accepted-kinds map was never cleared, so this answered 'true' twice.
        final ShapesRig r = new ShapesRig();
        assertEquals("x", polygon(r, "x"));
        r.settle();
        assertEquals("true", r.bridge.removeShape("x"));
        r.settle();
        assertNull(r.map.state("x"));
        assertEquals("x", r.bridge.addMarker("{\"uid\":\"x\",\"lat\":1,\"lng\":2}"));
        assertTrue(r.ctx.pendingCreates.contains("x"));
        assertEquals("false", r.bridge.removeShape("x"));
        assertEquals("false", r.bridge.updateShape("x", "{\"title\":\"t\"}"));
        r.settle();
        assertNotNull(r.map.state("x"), "the marker stays");
    }

    @Test
    void aRefusedShapeCreateLeavesNoStaleKind() throws Exception
    {
        final ShapesRig r = new ShapesRig();
        r.map.afterItems = () -> r.shapes.shape("y", ShapesHost.POLYGON, null); // the uid appears: refused in the task
        assertEquals("y", polygon(r, "y"));
        r.settle();
        Edt.run(() -> r.map.disappear(r.map.state("y")));
        assertEquals("y", r.bridge.addMarker("{\"uid\":\"y\",\"lat\":1,\"lng\":2}"));
        assertEquals("false", r.bridge.removeShape("y"));
        r.settle();
    }

    @Test
    void acceptedKindsStayBounded() throws Exception
    {
        final ShapesRig r = new ShapesRig();
        for (int i = 0; i < 200; i++)
        {
            polygon(r, null);
            circle(r, "c" + i, i % 2 == 0);
        }
        assertEquals(400, r.bridge.domains.shapes.acceptedKindsSize(), "pending until the creates run");
        r.settle();
        assertEquals(0, r.bridge.domains.shapes.acceptedKindsSize(), "forgotten once applied");
        r.shapes.createReturnsExisting = r.map.state("c0").proxy; // every create refused from now on
        for (int i = 0; i < 50; i++) polygon(r, null);
        r.settle();
        assertEquals(0, r.bridge.domains.shapes.acceptedKindsSize(), "forgotten once refused");
        assertEquals(0, r.ctx.pendingCreates.size());
    }

    @Test
    void aMarkerWhoseCreateIsStillPendingIsNotAShape() throws Exception
    {
        // Found in TAKX: the pending set is shared with markers, so a marker uid right after addMarker must not take the
        // shape write's "answer now" path.
        final ShapesRig r = new ShapesRig();
        final String m = r.bridge.addMarker("{\"lat\":1,\"lng\":2}");
        assertTrue(r.ctx.pendingCreates.contains(m));
        assertEquals("false", r.bridge.removeShape(m));
        assertEquals("false", r.bridge.updateShape(m, "{\"title\":\"x\"}"));
        r.settle();
        assertNotNull(r.map.state(m), "the marker stays");
    }

    @Test
    void createsQueuedBehindADestroyCreateNothing() throws Exception
    {
        final ShapesRig r = new ShapesRig();
        javax.swing.SwingUtilities.invokeLater(r.ctx::panelDestroyed);
        final String uid = polygon(r, null); // generated: no read hop, the create queues behind the destroy
        r.settle();
        assertNull(r.map.state(uid));
    }
}
