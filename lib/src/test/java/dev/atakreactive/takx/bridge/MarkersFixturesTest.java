package dev.atakreactive.takx.bridge;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The markers domain (#46) against its golden fixtures (spec/fixtures/methods), each case's {@code given} set up on a
 * {@link FakeMapItemsHost}, run through {@link Fixtures#run} so ContractTest sees them.
 */
class MarkersFixturesTest
{
    private static final String UID = "7f3c2a9e-1d4b-4c8e-9a51-2b6f0d3e8c17";

    private static Object arg(Map<String, Object> c, int i)
    {
        return Fixtures.wire(((List<?>) c.get("args")).get(i));
    }

    private static String name(Map<String, Object> c)
    {
        return (String) c.get("name");
    }

    @Test
    void addMarker() throws Exception
    {
        Fixtures.run("methods/addMarker.json", c -> {
            final MapItemsRig r = new MapItemsRig();
            if (name(c).equals("uid already on the map")) r.host.marker("rally-1", 1, 2, "theirs");
            final String got = r.bridge.addMarker((String) arg(c, 0));
            if (name(c).equals("defaults"))
            {
                // "uid generated as shown": a fresh UUID each time.
                assertTrue(got.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"), got);
            } else
            {
                Fixtures.assertWire(c.get("returns"), got);
            }
            r.settle();
            if (got.equals("null"))
            {
                assertEquals(name(c).equals("uid already on the map") ? 1 : 0, r.host.items.size());
                return;
            }
            final FakeMapItemsHost.State s = r.host.state(got);
            assertNotNull(s, "created on the EDT");
            assertEquals(MapItemsRig.PLUGIN, s.meta.get(Ownership.OWNER_KEY), "stamped in the initializer");
            assertEquals("h-g-i-g-o", s.meta.get("how"));
            assertEquals(Boolean.TRUE, s.meta.get("editable"));
            assertEquals(Boolean.TRUE, s.meta.get("movable"));
            assertEquals("Rally point", s.title);
            assertEquals(name(c).equals("defaults") ? "a-u-G" : "a-f-G", s.type);
            if (!name(c).equals("defaults"))
            {
                assertTrue(s.iconUri.startsWith("file:") && s.iconUri.endsWith("icons/rally.png"), s.iconUri);
            }
        });
    }

    @Test
    void updateMarker() throws Exception
    {
        Fixtures.run("methods/updateMarker.json", c -> {
            final MapItemsRig r = new MapItemsRig();
            final FakeMapItemsHost.State m = r.host.marker(UID, 38.8977, -77.0365, "Rally point");
            r.host.shape("shape-1");
            final String got = r.bridge.updateMarker((String) arg(c, 0), (String) arg(c, 1));
            Fixtures.assertWire(c.get("returns"), got);
            r.settle();
            switch (name(c))
            {
                case "title" -> assertEquals("B", m.title);
                case "lat without lng: accepted, position unchanged" -> {
                    assertEquals(38.8977, m.lat);
                    assertEquals(-77.0365, m.lng);
                }
                default -> {
                    assertEquals("Rally point", m.title);
                    assertFalse(r.host.calls.stream().anyMatch(x -> x.startsWith("apply")), "nothing applied");
                }
            }
        });
    }

    @Test
    void removeMarker() throws Exception
    {
        Fixtures.run("methods/removeMarker.json", c -> {
            final MapItemsRig r = new MapItemsRig();
            final String uid = (String) arg(c, 0);
            switch (name(c))
            {
                case "this plugin's marker" -> {
                    assertEquals(uid, r.bridge.addMarker("{\"lat\":1,\"lng\":2,\"title\":\"t\",\"uid\":\"" + uid + "\"}"));
                    r.settle();
                }
                // #49's internal CoT path stamps in the creating initializer, like addMarker: the item carries our tag.
                case "CoT this plugin sent internally", "a marker another panel of this plugin created" ->
                        MapItemsRig.owned(r.host.marker(uid, 1, 2, "t"), MapItemsRig.PLUGIN);
                case "another plugin's item or network CoT" -> r.host.marker(uid, 1, 2, "net");
                case "another plugin's marker this page sent CoT for", "a uid this page sent CoT for, created first by another plugin" ->
                        MapItemsRig.owned(r.host.marker(uid, 1, 2, "theirs"), MapItemsRig.OTHER);
                case "a uid whose create was refused when it ran" -> {
                    // Our create is accepted, then another plugin's item lands under the uid before our task runs.
                    r.host.afterItems = () -> MapItemsRig.owned(r.host.marker(uid, 1, 2, "theirs"), MapItemsRig.OTHER);
                    assertEquals(uid, r.bridge.addMarker("{\"lat\":1,\"lng\":2,\"title\":\"t\",\"uid\":\"" + uid + "\"}"));
                    r.settle();
                    assertEquals(MapItemsRig.OTHER, r.host.state(uid).meta.get(Ownership.OWNER_KEY), "never adopted");
                }
                case "unknown uid" -> {
                }
                default -> fail("no setup for " + name(c));
            }
            final int before = r.host.items.size();
            Fixtures.assertWire(c.get("returns"), r.bridge.removeMarker(uid));
            r.settle();
            assertEquals(c.get("returns").equals("true") ? before - 1 : before, r.host.items.size());
        });
    }

    @Test
    void setMarkerIcon() throws Exception
    {
        Fixtures.run("methods/setMarkerIcon.json", c -> {
            final MapItemsRig r = new MapItemsRig();
            final FakeMapItemsHost.State m = r.host.marker(UID, 1, 2, "t");
            Fixtures.assertWire(c.get("returns"), r.bridge.setMarkerIcon((String) arg(c, 0), (String) arg(c, 1)));
            r.settle();
            if (c.get("returns").equals("true"))
            {
                // asset://icons/rally.png is the plugin jar's resource icons/rally.png (here, the test classes').
                assertTrue(m.iconUri.endsWith("/icons/rally.png"), m.iconUri);
            } else
            {
                assertNull(m.iconUri);
            }
        });
    }
}
