package dev.atakreactive.takx.bridge;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The shapes domain (#48) against its golden fixtures (spec/fixtures/methods), each case's {@code given} set up on a
 * {@link FakeShapesHost}, run through {@link Fixtures#run} so ContractTest sees them.
 */
class ShapesFixturesTest
{
    private static final String UUID_RE = "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
    private static final String MARKER = "7f3c2a9e-1d4b-4c8e-9a51-2b6f0d3e8c17";

    private static Object arg(Map<String, Object> c, int i)
    {
        return Fixtures.wire(((List<?>) c.get("args")).get(i));
    }

    private static String name(Map<String, Object> c)
    {
        return (String) c.get("name");
    }

    /** Asserts a create: "uid generated as shown" is a fresh UUID; anything else is the fixture's value. */
    private static void assertCreated(Map<String, Object> c, String got)
    {
        if ("uid generated as shown".equals(c.get("given"))) assertTrue(got.matches(UUID_RE), got);
        else Fixtures.assertWire(c.get("returns"), got);
    }

    private static FakeShapesHost.Shape created(ShapesRig r, String uid)
    {
        final FakeMapItemsHost.State s = r.map.state(uid);
        assertNotNull(s, "created on the EDT");
        assertEquals(ShapesRig.PLUGIN, s.meta.get(Ownership.OWNER_KEY), "stamped in the initializer");
        return r.shapes.of(uid);
    }

    @Test
    void addShape() throws Exception
    {
        Fixtures.run("methods/addShape.json", c -> {
            final ShapesRig r = new ShapesRig();
            final String got = r.bridge.addShape((String) arg(c, 0));
            assertCreated(c, got);
            r.settle();
            if (got.equals("null"))
            {
                assertTrue(r.map.items.isEmpty(), "nothing created");
                return;
            }
            final FakeShapesHost.Shape g = created(r, got);
            assertEquals(ShapesHost.POLYGON, g.kind, "closed defaults to true");
            assertEquals(3, g.points.size());
            assertArrayEquals(new double[] {38.897, -77.036, 15}, g.points.get(0), "alt honoured");
            assertEquals("Area", r.map.state(got).title);
            assertEquals(0xFFFF0000, g.strokeColor);
            assertEquals(0x33FF0000, g.fillColor);
            assertEquals(1.0, g.strokeWeight);
            assertTrue(g.editable);
            assertTrue(g.archived);
        });
    }

    @Test
    void addCircle() throws Exception
    {
        Fixtures.run("methods/addCircle.json", c -> {
            final ShapesRig r = new ShapesRig();
            final boolean taken = "circle-1 exists".equals(c.get("given"));
            if (taken) r.shapes.shape("circle-1", ShapesHost.CIRCLE, ShapesRig.PLUGIN);
            final String got = r.bridge.addCircle((String) arg(c, 0));
            assertCreated(c, got);
            r.settle();
            if (got.equals("null"))
            {
                assertEquals(taken ? 1 : 0, r.map.items.size());
                assertTrue(r.shapes.calls.isEmpty(), "TAKX not asked");
                return;
            }
            final FakeShapesHost.Shape g = created(r, got);
            assertEquals(ShapesHost.CIRCLE, g.kind);
            assertEquals(500.0, g.radius);
            assertEquals(3, g.rings);
            assertEquals(38.8977, g.lat);
            assertEquals("Circle", r.map.state(got).title);
            assertEquals(0x33000000, g.fillColor);
        });
    }

    @Test
    void addEllipse() throws Exception
    {
        Fixtures.run("methods/addEllipse.json", c -> {
            final ShapesRig r = new ShapesRig();
            final String got = r.bridge.addEllipse((String) arg(c, 0));
            assertCreated(c, got);
            r.settle();
            if (got.equals("null"))
            {
                assertTrue(r.map.items.isEmpty());
                return;
            }
            final FakeShapesHost.Shape g = created(r, got);
            assertEquals(ShapesHost.ELLIPSE, g.kind);
            assertEquals(400.0, g.width);
            assertEquals(200.0, g.length);
            assertEquals(30.0, g.angle);
            assertEquals(0xFF00FF00, g.strokeColor);
            assertEquals(0x33FFFF00, g.fillColor);
        });
    }

    @Test
    void addRectangle() throws Exception
    {
        Fixtures.run("methods/addRectangle.json", c -> {
            final ShapesRig r = new ShapesRig();
            final String got = r.bridge.addRectangle((String) arg(c, 0));
            assertCreated(c, got);
            r.settle();
            if (got.equals("null"))
            {
                assertTrue(r.map.items.isEmpty());
                return;
            }
            final FakeShapesHost.Shape g = created(r, got);
            assertEquals(ShapesHost.RECTANGLE, g.kind);
            assertEquals(4, g.points.size());
            assertArrayEquals(new double[] {38.89, -77.04}, g.points.get(0), "corners in the order given");
            assertEquals("Box", r.map.state(got).title);
            assertEquals(0xFFFFFFFF, g.strokeColor);
            assertEquals(0x00000000, g.fillColor);
        });
    }

    @Test
    void updateShape() throws Exception
    {
        Fixtures.run("methods/updateShape.json", c -> {
            final ShapesRig r = new ShapesRig();
            assertEquals("circle-1", r.bridge.addCircle("{\"center\":{\"lat\":1,\"lng\":2},\"radius\":500,\"uid\":\"circle-1\"}"));
            assertEquals("rect-1", r.bridge.addRectangle("{\"uid\":\"rect-1\",\"points\":[{\"lat\":1,\"lng\":1},{\"lat\":1,\"lng\":2},"
                    + "{\"lat\":2,\"lng\":2},{\"lat\":2,\"lng\":1}]}"));
            r.shapes.shape("user-1", ShapesHost.POLYGON, null);
            r.settle();
            final String got = r.bridge.updateShape((String) arg(c, 0), (String) arg(c, 1));
            Fixtures.assertWire(c.get("returns"), got);
            r.settle();
            switch (name(c))
            {
                case "circle radius, ellipse key ignored" -> {
                    assertEquals(900.0, r.shapes.of("circle-1").radius);
                    assertEquals(0.0, r.shapes.of("circle-1").width, "not an ellipse: ignored");
                }
                case "a shape this bridge didn't create" -> assertEquals("", r.map.state("user-1").title);
                case "invalid colour: nothing applied" -> {
                    assertEquals("Circle", r.map.state("circle-1").title);
                    assertEquals(0xFFFF0000, r.shapes.of("circle-1").strokeColor);
                }
                case "rectangle with two points" -> assertEquals(4, r.shapes.of("rect-1").points.size());
                default -> fail("no check for " + name(c));
            }
            if (got.equals("false")) assertFalse(r.shapes.calls.stream().anyMatch(x -> x.startsWith("apply")), "nothing applied");
        });
    }

    @Test
    void removeShape() throws Exception
    {
        Fixtures.run("methods/removeShape.json", c -> {
            final ShapesRig r = new ShapesRig();
            final String uid = (String) arg(c, 0);
            switch (name(c))
            {
                case "this bridge's shape" -> {
                    assertEquals(uid, r.bridge.addShape("{\"uid\":\"" + uid + "\",\"points\":[{\"lat\":1,\"lng\":1},"
                            + "{\"lat\":1,\"lng\":2},{\"lat\":2,\"lng\":2}]}"));
                    r.settle();
                }
                case "a marker uid" -> MapItemsRig.owned(r.map.marker(uid, 1, 2, "ours, but a marker"), ShapesRig.PLUGIN);
                // Created before a restart by this plugin: the tag is on the item, this bridge never saw it.
                case "archived shape from before a TAKX restart" -> r.shapes.shape(uid, ShapesHost.CIRCLE, ShapesRig.PLUGIN);
                case "another plugin's shape" -> r.shapes.shape(uid, ShapesHost.POLYGON, ShapesRig.OTHER);
                case "unknown uid" -> {
                }
                default -> fail("no setup for " + name(c));
            }
            final int before = r.map.items.size();
            Fixtures.assertWire(c.get("returns"), r.bridge.removeShape(uid));
            r.settle();
            assertEquals(c.get("returns").equals("true") ? before - 1 : before, r.map.items.size());
        });
    }

    @Test
    void getPluginShapes() throws Exception
    {
        Fixtures.run("methods/getPluginShapes.json", c -> {
            final ShapesRig r = new ShapesRig();
            // Never listed: another plugin's shape, a TAKX user's, and this plugin's marker.
            r.shapes.shape("theirs", ShapesHost.POLYGON, ShapesRig.OTHER);
            r.shapes.shape("users", ShapesHost.CIRCLE, null);
            MapItemsRig.owned(r.map.marker(MARKER, 1, 2, "ours"), ShapesRig.PLUGIN);
            if (name(c).equals("two shapes"))
            {
                assertEquals("shape-1", r.bridge.addShape("{\"uid\":\"shape-1\",\"title\":\"Area\",\"points\":["
                        + "{\"lat\":38.897,\"lng\":-77.036,\"alt\":15},{\"lat\":38.898,\"lng\":-77.035,\"alt\":15},"
                        + "{\"lat\":38.897,\"lng\":-77.034,\"alt\":15}]}"));
                assertEquals("circle-1", r.bridge.addCircle("{\"uid\":\"circle-1\",\"center\":{\"lat\":38.8977,\"lng\":-77.0365},\"radius\":500}"));
            }
            // A read after the adds queues behind them on the EDT (BHV-GE-02): no settle needed.
            Fixtures.assertWire(c.get("returns"), r.bridge.getPluginShapes());
        });
    }

    @Test
    void getPluginShapesWithoutAPanelIsEmpty()
    {
        final BridgeContext ctx = new BridgeContext(TakxServices.withFakes(null, Map.of()), new BridgeCalls(1_000),
                new FakeScheduler());
        final TakxBridge b = new TakxBridge(() -> "5.8.0", ctx);
        assertEquals("[]", b.getPluginShapes());
        assertEquals("false", b.removeShape("x"));
        assertEquals("false", b.updateShape("x", "{}"));
    }
}
