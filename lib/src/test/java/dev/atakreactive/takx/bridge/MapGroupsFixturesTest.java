package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import gov.tak.api.maps.MapItem;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The map groups domain (#47) against its golden fixtures (spec/fixtures/methods, types/MapGroupData.json), each
 * case's {@code given} set up on a {@link FakeMapGroupsHost}, run through {@link Fixtures#run} so ContractTest sees
 * them.
 */
class MapGroupsFixturesTest
{
    private static Object arg(Map<String, Object> c, int i)
    {
        return Fixtures.wire(((List<?>) c.get("args")).get(i));
    }

    private static String name(Map<String, Object> c)
    {
        return (String) c.get("name");
    }

    private static MapItem owned(String uid, String owner)
    {
        final MapItem i = FakeItems.item(uid);
        if (owner != null) i.setMetaString(Ownership.OWNER_KEY, owner);
        return i;
    }

    @Test
    void getMapGroups() throws Exception
    {
        Fixtures.run("methods/getMapGroups.json", c -> {
            final MapGroupsRig r = new MapGroupsRig();
            switch (name(c))
            {
                case "tree" -> {
                    final FakeMapGroupsHost.Group ops = r.host.root("Ops");
                    ops.items.add(FakeItems.item("a"));
                    final FakeMapGroupsHost.Group team = ops.child(new FakeMapGroupsHost.Group("k-team", "Team A"));
                    team.items.add(FakeItems.item("b"));
                    team.items.add(FakeItems.item("c"));
                }
                case "each level sorted by name, ignoring case" -> {
                    r.host.root("Markers");
                    r.host.root("apps");
                    r.host.root("Groups");
                }
                default -> {
                }
            }
            Fixtures.assertWire(c.get("returns"), r.bridge.getMapGroups());
        });
    }

    @Test
    void mapGroupDataType() throws Exception
    {
        Fixtures.run("types/MapGroupData.json", c -> {
            final MapGroupsHost.Node n = node(cast(c.get("value")));
            assertEquals(Json.encode(c.get("value")), Json.encode(Json.parse(MapGroupsDomain.encode(List.of(n))) instanceof List<?> l
                    ? l.get(0) : null));
        });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object o)
    {
        return (Map<String, Object>) o;
    }

    private static MapGroupsHost.Node node(Map<String, Object> v)
    {
        final List<MapGroupsHost.Node> kids = new java.util.ArrayList<>();
        for (Object k : (List<?>) v.get("childGroups")) kids.add(node(cast(k)));
        return new MapGroupsHost.Node("k-" + v.get("name"), (String) v.get("name"), ((Number) v.get("itemCount")).intValue(), kids);
    }

    @Test
    void createMapGroup() throws Exception
    {
        Fixtures.run("methods/createMapGroup.json", c -> {
            final MapGroupsRig r = new MapGroupsRig();
            final String n = (String) arg(c, 0);
            switch (name(c))
            {
                case "under a parent: refused (TAKX user groups are flat)" -> r.create("Ops");
                case "already created by this bridge" -> r.create("Ops");
                case "same name as a group this plugin doesn't own" -> r.host.userGroup("Ops");
                default -> {
                }
            }
            final int before = r.host.calls.size();
            final String got = r.bridge.createMapGroup(n, (String) arg(c, 1));
            Fixtures.assertWire(c.get("returns"), got);
            r.settle();
            final List<String> made = r.host.calls.subList(before, r.host.calls.size());
            if (got.equals("true"))
            {
                assertEquals(List.of("create " + n), made);
                final String key = r.host.groups().children.get(r.host.groups().children.size() - 1).key;
                assertEquals(n, r.host.owned(MapGroupsRig.PLUGIN).get(key), "ownership recorded");
            } else
            {
                assertEquals(List.of(), made, "nothing created");
            }
        });
    }

    @Test
    void removeMapGroup() throws Exception
    {
        Fixtures.run("methods/removeMapGroup.json", c -> {
            final MapGroupsRig r = new MapGroupsRig();
            final String n = (String) arg(c, 0);
            String key = null;
            switch (name(c))
            {
                case "this bridge's group" -> key = new MapGroupsRig(r.host, MapGroupsRig.PLUGIN).create(n).key;
                case "a group this bridge didn't create" -> key = r.host.userGroup(n).key;
                case "a group this plugin created, deleted in TAKX since" -> {
                    key = r.create(n).key;
                    r.host.deleteInTakx(key);
                    r.host.userGroup(n); // someone else's group of the same name appears
                }
                case "a group this plugin created, renamed by the user" -> {
                    final FakeMapGroupsHost.Group g = r.create(n);
                    key = g.key;
                    g.name = "Mine";
                }
                default -> throw new AssertionError(name(c));
            }
            final String got = r.bridge.removeMapGroup(n);
            Fixtures.assertWire(c.get("returns"), got);
            r.settle();
            if (got.equals("true"))
            {
                assertFalse(r.host.exists(key));
                assertNull(r.host.owned(MapGroupsRig.PLUGIN).get(key), "disowned");
            } else
            {
                if (name(c).contains("deleted in TAKX")) assertNotNull(r.host.named(n), "someone else's group left alone");
                else assertTrue(r.host.exists(key), "left alone");
            }
        });
    }

    @Test
    void setGroupVisible() throws Exception
    {
        Fixtures.run("methods/setGroupVisible.json", c -> {
            final MapGroupsRig r = new MapGroupsRig();
            final FakeMapGroupsHost.Group ops = r.host.root("Ops");
            final MapItem mine = owned("mine", MapGroupsRig.PLUGIN);
            final MapItem theirs = owned("theirs", MapGroupsRig.OTHER);
            ops.items.add(mine);
            ops.items.add(theirs);
            final String got = r.bridge.setGroupVisible((String) arg(c, 0), (String) arg(c, 1));
            Fixtures.assertWire(c.get("returns"), got);
            r.settle();
            assertTrue(r.host.isVisible(theirs), "another plugin's item never changes");
            assertEquals(!name(c).equals("hide"), r.host.isVisible(mine));
        });
    }
}
