package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The map groups rules of #47 (docs/decisions/47-map-groups-spike.md), one test per rule, on a fake Explorer. */
class MapGroupsDomainTest
{
    private static MapItem item(String uid, String owner)
    {
        final MapItem i = FakeItems.item(uid);
        if (owner != null) i.setMetaString(Ownership.OWNER_KEY, owner);
        return i;
    }

    @Test
    void getMapGroupsSortsEveryLevelAndCountsDirectItemsOnly() throws Exception
    {
        final MapGroupsRig r = new MapGroupsRig();
        final FakeMapGroupsHost.Group markers = r.host.root("Markers");
        r.host.root("Alerts");
        final FakeMapGroupsHost.Group cot = markers.child(new FakeMapGroupsHost.Group("k1", "CoT 2525"));
        cot.child(new FakeMapGroupsHost.Group("k3", "Hostile")).items.add(FakeItems.item("h"));
        final FakeMapGroupsHost.Group friendly = cot.child(new FakeMapGroupsHost.Group("k2", "Friendly"));
        friendly.items.add(FakeItems.item("a"));
        friendly.items.add(FakeItems.item("b"));
        assertEquals("[{\"name\":\"Alerts\",\"childGroups\":[],\"itemCount\":0},{\"name\":\"Markers\",\"childGroups\":"
                + "[{\"name\":\"CoT 2525\",\"childGroups\":[{\"name\":\"Friendly\",\"childGroups\":[],\"itemCount\":2},"
                + "{\"name\":\"Hostile\",\"childGroups\":[],\"itemCount\":1}],\"itemCount\":0}],\"itemCount\":0}]",
                r.bridge.getMapGroups());
    }

    @Test
    void sameNamesAreOrderedByKeySoTheOrderIsStable() throws Exception
    {
        final MapGroupsRig r = new MapGroupsRig();
        final FakeMapGroupsHost.Group b = r.host.groups().child(new FakeMapGroupsHost.Group("b", "Ops"));
        b.items.add(FakeItems.item("x"));
        r.host.groups().child(new FakeMapGroupsHost.Group("a", "Ops"));
        assertEquals("[{\"name\":\"Groups\",\"childGroups\":[{\"name\":\"Ops\",\"childGroups\":[],\"itemCount\":0},"
                + "{\"name\":\"Ops\",\"childGroups\":[],\"itemCount\":1}],\"itemCount\":0}]", r.bridge.getMapGroups());
    }

    @Test
    void createPutsAUserGroupUnderGroupsAndRefusesAnyParent() throws Exception
    {
        final MapGroupsRig r = new MapGroupsRig();
        r.host.root("Markers");
        assertEquals("false", r.bridge.createMapGroup("A", "Markers"));
        assertEquals("false", r.bridge.createMapGroup("A", "Groups"));
        assertEquals("false", r.bridge.createMapGroup("A", "NoSuchGroup"));
        r.settle();
        assertEquals(List.of(), r.host.calls, "nothing created, nothing nested");
        assertEquals("true", r.bridge.createMapGroup("A", null), "a null parent is the root");
        r.settle();
        assertEquals("A", r.host.groups().children.get(0).name);
    }

    @Test
    void aSecondCreateOfTheSameNameIsRefusedWhileTheFirstIsPending() throws Exception
    {
        final MapGroupsRig r = new MapGroupsRig();
        assertEquals("true", r.bridge.createMapGroup("Ops", ""));
        assertEquals("false", r.bridge.createMapGroup("Ops", ""));
        r.settle();
        assertEquals(List.of("create Ops"), r.host.calls);
        assertEquals("false", r.bridge.createMapGroup("Ops", ""), "owned now");
    }

    @Test
    void aGroupDeletedInTakxIsForgottenAndCanBeCreatedAgain() throws Exception
    {
        final MapGroupsRig r = new MapGroupsRig();
        final String old = r.create("Ops").key;
        r.host.deleteInTakx(old);
        assertEquals("true", r.bridge.createMapGroup("Ops", ""));
        r.settle();
        assertFalse(r.host.owned(MapGroupsRig.PLUGIN).containsKey(old), "stale record dropped");
        assertEquals(1, r.host.owned(MapGroupsRig.PLUGIN).size());
    }

    @Test
    void ownershipIsByPluginIdAcrossPanelsAndRestarts() throws Exception
    {
        final FakeMapGroupsHost host = new FakeMapGroupsHost();
        final String key = new MapGroupsRig(host, MapGroupsRig.PLUGIN).create("Ops").key;
        final MapGroupsRig other = new MapGroupsRig(host, MapGroupsRig.OTHER);
        assertEquals("false", other.bridge.removeMapGroup("Ops"), "another plugin can't remove it");
        assertEquals("true", other.bridge.createMapGroup("Ops", ""), "another plugin owns its own Ops");
        other.settle();
        final MapGroupsRig later = new MapGroupsRig(host, MapGroupsRig.PLUGIN); // a new panel, or TAKX restarted
        assertEquals("false", later.bridge.createMapGroup("Ops", ""), "still this plugin's");
        assertEquals("true", later.bridge.removeMapGroup("Ops"));
        later.settle();
        assertFalse(host.exists(key));
        assertTrue(host.exists(host.owned(MapGroupsRig.OTHER).keySet().iterator().next()), "the other plugin's Ops stays");
    }

    @Test
    void removeRightAfterCreateQueuesBehindIt() throws Exception
    {
        final MapGroupsRig r = new MapGroupsRig();
        assertEquals("true", r.bridge.createMapGroup("Ops", ""));
        assertEquals("true", r.bridge.removeMapGroup("Ops"));
        r.settle();
        assertEquals(2, r.host.calls.size());
        assertTrue(r.host.calls.get(1).startsWith("remove "));
        assertTrue(r.host.owned(MapGroupsRig.PLUGIN).isEmpty());
    }

    @Test
    void removeRechecksOwnershipInTheTask() throws Exception
    {
        final FakeMapGroupsHost host = new FakeMapGroupsHost();
        final String key = new MapGroupsRig(host, MapGroupsRig.PLUGIN).create("Ops").key;
        final MapGroupsRig r = new MapGroupsRig(host, MapGroupsRig.PLUGIN);
        // After the answer's read hop, before the task re-checks: the user deletes the group and someone makes another Ops.
        host.atSecondOwnedRead(() -> {
            host.deleteInTakx(key);
            host.userGroup("Ops");
        });
        assertEquals("true", r.bridge.removeMapGroup("Ops"));
        r.settle();
        assertNotNull(r.host.named("Ops"), "the newcomer is never removed");
        assertEquals(List.of("create Ops"), r.host.calls);
    }

    @Test
    void setGroupVisibleChangesOnlyThisPluginsItemsAsTheyAreNow() throws Exception
    {
        final MapGroupsRig r = new MapGroupsRig();
        final FakeMapGroupsHost.Group friendly = r.host.root("Markers").child(new FakeMapGroupsHost.Group("k", "Friendly"));
        final MapItem mine = item("mine", MapGroupsRig.PLUGIN);
        final MapItem theirs = item("theirs", MapGroupsRig.OTHER);
        final MapItem users = item("users", null);
        friendly.items.add(mine);
        friendly.items.add(theirs);
        friendly.items.add(users);
        assertEquals("true", r.bridge.setGroupVisible("Markers", "false"), "subgroups' items too");
        r.settle();
        assertFalse(r.host.isVisible(mine));
        assertTrue(r.host.isVisible(theirs));
        assertTrue(r.host.isVisible(users));
        final MapItem later = item("later", MapGroupsRig.PLUGIN);
        friendly.items.add(later);
        r.settle();
        assertTrue(r.host.isVisible(later), "an item added later keeps its own visibility");
        assertEquals("true", r.bridge.setGroupVisible("Friendly", "True"));
        r.settle();
        assertTrue(r.host.isVisible(mine));
        assertEquals("true", r.bridge.setGroupVisible("Friendly", "yes"), "anything but 'true' hides");
        r.settle();
        assertFalse(r.host.isVisible(mine));
        assertFalse(r.host.isVisible(later));
    }

    @Test
    void setGroupVisiblePrefersThisPluginsGroup() throws Exception
    {
        final MapGroupsRig r = new MapGroupsRig();
        final FakeMapGroupsHost.Group theirs = r.host.userGroup("Ops");
        final MapItem a = item("a", MapGroupsRig.PLUGIN);
        theirs.items.add(a);
        final FakeMapGroupsHost.Group mine = r.create("Ops");
        final MapItem b = item("b", MapGroupsRig.PLUGIN);
        mine.items.add(b);
        assertEquals("true", r.bridge.setGroupVisible("Ops", "false"));
        r.settle();
        assertFalse(r.host.isVisible(b));
        assertTrue(r.host.isVisible(a), "the other Ops isn't touched");
        assertEquals("false", r.bridge.setGroupVisible("Nope", "false"));
    }

    @Test
    void destroyRemovesOnlyTheGroupsThisPanelCreated() throws Exception
    {
        final FakeMapGroupsHost host = new FakeMapGroupsHost();
        final String earlier = new MapGroupsRig(host, MapGroupsRig.PLUGIN).create("Earlier").key;
        final MapGroupsRig r = new MapGroupsRig(host, MapGroupsRig.PLUGIN);
        final String here = r.create("Here").key;
        final String gone = r.create("Gone").key;
        assertEquals("true", r.bridge.removeMapGroup("Gone"));
        r.settle();
        final String theirs = host.userGroup("Theirs").key;
        r.destroy();
        assertFalse(host.exists(here));
        assertFalse(host.owned(MapGroupsRig.PLUGIN).containsKey(here));
        assertTrue(host.exists(earlier), "another panel's group stays, still owned");
        assertTrue(host.owned(MapGroupsRig.PLUGIN).containsKey(earlier));
        assertTrue(host.exists(theirs));
        assertFalse(host.exists(gone));
    }

    @Test
    void aCreateThatRunsAfterDestroyCreatesNothing() throws Exception
    {
        final MapGroupsRig r = new MapGroupsRig();
        // The panel is destroyed after the create was accepted (in its answer's read hop) and before its task runs.
        r.host.atOwnedRead(1, r.ctx::panelDestroyed);
        assertEquals("true", r.bridge.createMapGroup("Late", ""));
        r.settle();
        assertEquals(List.of(), r.host.calls, "no group outlives the panel");
        assertTrue(r.host.owned(MapGroupsRig.PLUGIN).isEmpty(), "no record");
    }

    @Test
    void namesAreTakxsCurrentNamesAfterAUserRename() throws Exception
    {
        final MapGroupsRig r = new MapGroupsRig();
        final FakeMapGroupsHost.Group g = r.create("Ops");
        final MapItem mine = item("mine", MapGroupsRig.PLUGIN);
        g.items.add(mine);
        g.name = "Mine"; // the user renames it in TAKX's Explorer
        assertEquals("false", r.bridge.setGroupVisible("Ops", "false"), "the old name names nothing");
        assertEquals("false", r.bridge.removeMapGroup("Ops"));
        r.settle();
        assertTrue(r.host.exists(g.key));
        assertTrue(r.host.isVisible(mine));
        assertEquals("true", r.bridge.createMapGroup("Ops", ""), "the old name is free again");
        assertEquals("false", r.bridge.createMapGroup("Mine", ""), "the renamed group is still the plugin's");
        r.settle();
        assertEquals("true", r.bridge.setGroupVisible("Mine", "false"));
        assertEquals("true", r.bridge.removeMapGroup("Mine"));
        r.settle();
        assertFalse(r.host.isVisible(mine));
        assertFalse(r.host.exists(g.key));
        assertNotNull(r.host.named("Ops"), "the new Ops stays");
    }

    @Test
    void invalidInputNeverThrows() throws Exception
    {
        final MapGroupsRig r = new MapGroupsRig();
        assertEquals("false", r.bridge.createMapGroup("x".repeat(MapGroupsDomain.MAX_NAME_LENGTH + 1), ""));
        assertEquals("false", r.bridge.createMapGroup(null, ""));
        assertEquals("false", r.bridge.removeMapGroup(null));
        assertEquals("false", r.bridge.removeMapGroup(""));
        assertEquals("false", r.bridge.setGroupVisible(null, "true"));
        r.settle();
        assertEquals(List.of(), r.host.calls);
    }
}
