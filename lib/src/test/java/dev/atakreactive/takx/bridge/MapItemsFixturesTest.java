package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The map items domain (#46) against its golden fixtures: methods, the MapItemData type cases through the serializer,
 * and the itemSelected / mapClick / mapLongPress / mapItemsChanged event payloads.
 */
class MapItemsFixturesTest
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

    // --- serializer

    @Test
    @SuppressWarnings("unchecked")
    void everyMapItemDataCaseSerializesExactly() throws Exception
    {
        Fixtures.run("types/MapItemData.json", c -> {
            final Map<String, Object> v = (Map<String, Object>) c.get("value");
            assertEquals(v, Json.parse(MapItemSerializer.toJson(MapItemsRig.item(v))), name(c));
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void itemSelectedPayloads() throws Exception
    {
        Fixtures.run("events/itemSelected.json", c -> {
            final Map<String, Object> p = (Map<String, Object>) c.get("payload");
            final MapItemSerializer.Item i = new MapItemSerializer.Item();
            i.uid = (String) p.get("uid");
            i.type = (String) p.get("type");
            i.title = (String) p.get("title");
            switch (name(c))
            {
                case "point item", "hostile title" -> {
                    i.point = true;
                    i.lat = (Double) p.get("lat");
                    i.lng = (Double) p.get("lng");
                }
                case "untitled shape" -> i.point = false;
                case "non-finite position omits lat/lng" -> {
                    i.point = true;
                    i.lat = Double.NaN;
                    i.lng = Double.NaN;
                }
                default -> fail("no setup for " + name(c));
            }
            assertEquals(p, Json.parse(MapItemSerializer.itemSelected(i)));
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void mapClickPayloads() throws Exception
    {
        for (String f : List.of("events/mapClick.json", "events/mapLongPress.json"))
        {
            Fixtures.run(f, c -> {
                final Map<String, Object> p = (Map<String, Object>) c.get("payload");
                assertEquals(p, Json.parse(MapItemSerializer.mapClick((Double) p.get("lat"), (Double) p.get("lng"))));
            });
        }
        assertNull(MapItemSerializer.mapClick(Double.NaN, 1));
    }

    // --- reads

    @Test
    void getMapItemsSnapshot() throws Exception
    {
        Fixtures.run("methods/getMapItemsSnapshot.json", c -> {
            final MapItemsRig r = new MapItemsRig();
            if (name(c).equals("items")) for (String n : List.of("marker", "CoT track", "polygon", "circle (centre in lat/lng)")) r.fixtureItem(n);
            Fixtures.assertWire(c.get("returns"), r.bridge.getMapItemsSnapshot());
        });
    }

    @Test
    void getMapItem() throws Exception
    {
        Fixtures.run("methods/getMapItem.json", c -> {
            final MapItemsRig r = new MapItemsRig();
            r.fixtureItem("marker");
            Fixtures.assertWire(c.get("returns"), r.bridge.getMapItem((String) arg(c, 0)));
        });
    }

    @Test
    void getPluginMarkers() throws Exception
    {
        Fixtures.run("methods/getPluginMarkers.json", c -> {
            final MapItemsRig r = new MapItemsRig();
            // Always on the map: another plugin's marker, an untagged track, and a shape of ours (not a marker).
            MapItemsRig.owned(r.host.marker("theirs", 1, 2, "x"), MapItemsRig.OTHER);
            r.fixtureItem("CoT track");
            MapItemsRig.owned(r.host.shape("our-shape"), MapItemsRig.PLUGIN);
            switch (name(c))
            {
                case "one marker" -> MapItemsRig.owned(r.fixtureItem("marker"), MapItemsRig.PLUGIN);
                case "none" -> {
                }
                case "a create that was refused when it ran" -> {
                    r.host.afterItems = () -> MapItemsRig.owned(r.host.marker("rally-3", 1, 2, "x"), MapItemsRig.OTHER);
                    assertEquals("rally-3", r.bridge.addMarker("{\"lat\":1,\"lng\":2,\"title\":\"t\",\"uid\":\"rally-3\"}"));
                    r.settle();
                }
                default -> fail("no setup for " + name(c));
            }
            Fixtures.assertWire(c.get("returns"), r.bridge.getPluginMarkers());
        });
    }

    // --- stream

    @Test
    void startAndStopMapItemStream() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        final MapItemsDomain d = r.bridge.domains.mapItems;
        Fixtures.run("methods/startMapItemStream.json", c -> {
            r.bridge.startMapItemStream();
            r.settle();
            assertEquals(1, d.stream.count());
            assertEquals(1, r.host.itemListeners.size(), "listeners attached on 0 -> 1");
        });
        Fixtures.run("methods/stopMapItemStream.json", c -> {
            r.bridge.stopMapItemStream();
            r.settle();
            assertEquals(0, d.stream.count());
            assertEquals(0, r.host.itemListeners.size(), "detached at 0");
            r.bridge.stopMapItemStream(); // extra stops are harmless
            assertEquals(0, d.stream.count());
        });
    }

    // --- metadata

    @Test
    void metadataSetters() throws Exception
    {
        for (String f : List.of("methods/setItemMeta.json", "methods/setItemMetaDouble.json", "methods/setItemMetaBool.json"))
        {
            Fixtures.run(f, c -> {
                final MapItemsRig r = new MapItemsRig();
                // "uid is another plugin's shape" in the reserved cases: the tag must stay intact.
                final FakeMapItemsHost.State s = MapItemsRig.owned(r.host.marker(UID, 1, 2, "t"), MapItemsRig.OTHER);
                final String uid = (String) arg(c, 0);
                final String key = (String) arg(c, 1);
                final Object value = arg(c, 2);
                final String got = switch (f)
                {
                    case "methods/setItemMeta.json" -> r.bridge.setItemMeta(uid, key, (String) value);
                    case "methods/setItemMetaDouble.json" -> r.bridge.setItemMetaDouble(uid, key, (Double) value);
                    default -> r.bridge.setItemMetaBool(uid, key, (Boolean) value);
                };
                Fixtures.assertWire(c.get("returns"), got);
                r.settle();
                if (got.equals("true")) assertEquals(value, s.meta.get(key));
                else assertFalse(r.host.calls.stream().anyMatch(x -> x.startsWith("meta")), "nothing written");
                assertEquals(MapItemsRig.OTHER, s.meta.get(Ownership.OWNER_KEY));
            });
        }
    }

    @Test
    void getItemMeta() throws Exception
    {
        Fixtures.run("methods/getItemMeta.json", c -> {
            final MapItemsRig r = new MapItemsRig();
            final FakeMapItemsHost.State s = r.host.marker(UID, 1, 2, "t");
            switch (name(c))
            {
                case "string value" -> assertEquals("true", r.bridge.setItemMeta(UID, "remarks", "on station"));
                case "double value" -> assertEquals("true", r.bridge.setItemMetaDouble(UID, "range", 1234.5));
                case "boolean value" -> assertEquals("true", r.bridge.setItemMetaBool(UID, "flag", true));
                case "absent key" -> {
                }
                case "double stored by TAKX itself" -> s.meta.put("speedRef", 42.5);
                case "long stored by another plugin" -> s.meta.put("count", 9_000_000_000L);
                case "a stored type with no string form" -> s.meta.put("nested", new Object());
                default -> fail("no setup for " + name(c));
            }
            // No settle: the read queues behind the write on the EDT (read-your-writes, BHV-HI-26).
            Fixtures.assertWire(c.get("returns"), r.bridge.getItemMeta((String) arg(c, 0), (String) arg(c, 1)));
        });
    }

    @Test
    void intAndOtherStoredTypes() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        final FakeMapItemsHost.State s = r.host.marker(UID, 1, 2, "t");
        s.meta.put("i", 7);
        assertEquals("7", r.bridge.getItemMeta(UID, "i"));
        assertEquals("null", r.bridge.getItemMeta("nope", "i"));
        assertEquals("null", r.bridge.getItemMeta(UID, null));
        assertTrue(r.host.items.size() == 1);
    }
}
