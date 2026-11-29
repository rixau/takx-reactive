package dev.atakreactive.takx.bridge;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Shape option parsing (#48): defaults, colours, points, JSON null, TAKX's limits (BHV-GE-03..09, -12). */
class ShapeArgsTest
{
    private static Map<String, Object> o(String json)
    {
        return JsonArgs.object(json);
    }

    private static void invalid(Runnable r)
    {
        assertThrows(BridgeCalls.InvalidInput.class, r::run);
    }

    @Test
    void colours()
    {
        assertEquals(0x80FF0000, ShapeArgs.color("#80FF0000"));
        assertEquals(0x80FF0000, ShapeArgs.color("80ff0000"), "# optional, either case");
        assertEquals(0xFF336699, ShapeArgs.color("#336699"), "6 digits: alpha FF");
        assertEquals(0x00000000, ShapeArgs.color("#00000000"));
        for (String bad : new String[] {"red", "#FFF", "#FF00000", "#FF0000000", "#GG0000", "", "#", "#+FFFFF"})
        {
            invalid(() -> ShapeArgs.color(bad));
        }
    }

    @Test
    void addShapeDefaultsAndKinds()
    {
        final ShapesHost.ShapeSpec s = ShapeArgs.shape(o("{\"points\":[{\"lat\":1,\"lng\":2,\"alt\":3},{\"lat\":1,\"lng\":3},{\"lat\":2,\"lng\":3}]}"));
        assertEquals(ShapesHost.POLYGON, s.kind);
        assertEquals("Shape", s.title);
        assertEquals(0xFFFF0000, s.strokeColor);
        assertEquals(0x33FF0000, s.fillColor);
        assertEquals(1.0, s.strokeWeight);
        assertTrue(s.editable);
        assertTrue(s.archive);
        assertNull(s.uid);
        assertArrayEquals(new double[] {1, 2, 3}, s.points.get(0), "alt honoured");
        assertEquals(2, s.points.get(1).length, "missing alt is unknown, not 0");
        final ShapesHost.ShapeSpec line = ShapeArgs.shape(o("{\"closed\":false,\"points\":[{\"lat\":1,\"lng\":2},{\"lat\":1,\"lng\":3}],"
                + "\"editable\":false,\"archive\":false,\"strokeWeight\":2.5,\"uid\":\"u\",\"title\":\"T\"}"));
        assertEquals(ShapesHost.POLYLINE, line.kind);
        assertFalse(line.editable);
        assertFalse(line.archive);
        assertEquals(2.5, line.strokeWeight);
        assertEquals("u", line.uid);
        assertEquals("T", line.title);
    }

    @Test
    void jsonNullIsAbsentNeverTheStringNull()
    {
        final ShapesHost.ShapeSpec s = ShapeArgs.circle(o("{\"center\":{\"lat\":1,\"lng\":2},\"radius\":5,\"uid\":null,\"title\":null,"
                + "\"strokeColor\":null,\"rings\":null,\"archive\":null}"));
        assertNull(s.uid);
        assertEquals("Circle", s.title);
        assertEquals(0xFFFF0000, s.strokeColor);
        assertEquals(1, s.rings);
        assertTrue(s.archive);
        assertNull(ShapeArgs.circle(o("{\"center\":{\"lat\":1,\"lng\":2},\"radius\":5,\"uid\":\"\"}")).uid, "'' generates one");
    }

    @Test
    void takxsVertexMinimumsAndRectangleCorners()
    {
        invalid(() -> ShapeArgs.shape(o("{\"points\":[]}")));
        invalid(() -> ShapeArgs.shape(o("{\"points\":[{\"lat\":1,\"lng\":2},{\"lat\":1,\"lng\":3}]}")));
        invalid(() -> ShapeArgs.shape(o("{\"closed\":false,\"points\":[{\"lat\":1,\"lng\":2}]}")));
        invalid(() -> ShapeArgs.rectangle(o("{\"points\":[{\"lat\":1,\"lng\":2},{\"lat\":1,\"lng\":3},{\"lat\":2,\"lng\":3}]}")));
        final ShapesHost.ShapeSpec r = ShapeArgs.rectangle(o("{\"points\":[{\"lat\":1,\"lng\":2,\"alt\":9},{\"lat\":1,\"lng\":3},"
                + "{\"lat\":2,\"lng\":3},{\"lat\":2,\"lng\":2}]}"));
        assertEquals(4, r.points.size());
        assertEquals(2, r.points.get(0).length, "rectangle corners are 2-D");
        assertEquals("Rectangle", r.title);
        assertEquals(0xFFFFFFFF, r.strokeColor);
        assertEquals(0, r.fillColor);
    }

    @Test
    void pointsAndNumbersAreValidated()
    {
        invalid(() -> ShapeArgs.shape(o("{\"points\":[{\"lat\":\"x\",\"lng\":2},{\"lat\":1,\"lng\":3},{\"lat\":2,\"lng\":3}]}")));
        invalid(() -> ShapeArgs.shape(o("{\"points\":[{\"lat\":91,\"lng\":2},{\"lat\":1,\"lng\":3},{\"lat\":2,\"lng\":3}]}")));
        invalid(() -> ShapeArgs.shape(o("{\"points\":[{\"lng\":2},{\"lat\":1,\"lng\":3},{\"lat\":2,\"lng\":3}]}")));
        invalid(() -> ShapeArgs.shape(o("{\"points\":[1,2,3]}")));
        invalid(() -> ShapeArgs.shape(o("{\"points\":{}}")));
        invalid(() -> ShapeArgs.shape(o("{}")));
        invalid(() -> ShapeArgs.circle(o("{\"radius\":5}")));
        invalid(() -> ShapeArgs.circle(o("{\"center\":{\"lat\":1,\"lng\":2},\"radius\":0}")));
        invalid(() -> ShapeArgs.circle(o("{\"center\":{\"lat\":1,\"lng\":2},\"radius\":\"5\"}")));
        invalid(() -> ShapeArgs.circle(o("{\"center\":{\"lat\":1,\"lng\":2},\"radius\":5,\"rings\":1.5}")));
        invalid(() -> ShapeArgs.circle(o("{\"center\":{\"lat\":1,\"lng\":2},\"radius\":5,\"rings\":0}")));
        invalid(() -> ShapeArgs.circle(o("{\"center\":{\"lat\":1,\"lng\":2},\"radius\":5,\"strokeColor\":\"red\"}")));
        invalid(() -> ShapeArgs.circle(o("{\"center\":{\"lat\":1,\"lng\":2},\"radius\":5,\"editable\":\"yes\"}")));
        invalid(() -> ShapeArgs.ellipse(o("{\"center\":{\"lat\":0,\"lng\":0},\"width\":10,\"length\":0}")));
        invalid(() -> ShapeArgs.ellipse(o("{\"center\":{\"lat\":0,\"lng\":0},\"width\":10}")));
        invalid(() -> ShapeArgs.shape(o("{\"strokeWeight\":-1,\"points\":[{\"lat\":1,\"lng\":2},{\"lat\":1,\"lng\":3},{\"lat\":2,\"lng\":3}]}")));
        assertEquals(25, ShapeArgs.circle(o("{\"center\":{\"lat\":1,\"lng\":2},\"radius\":5,\"rings\":25}")).rings);
    }

    @Test
    void ellipseAxesAndAngle()
    {
        final ShapesHost.ShapeSpec e = ShapeArgs.ellipse(o("{\"center\":{\"lat\":1,\"lng\":2},\"width\":400,\"length\":200}"));
        assertEquals(400.0, e.width);
        assertEquals(200.0, e.length);
        assertEquals(0.0, e.angle, "default 0");
        assertEquals("Ellipse", e.title);
        assertEquals(0xFF00FF00, e.strokeColor);
        assertEquals(0x33FFFF00, e.fillColor);
    }

    @Test
    void updateValidatesEveryPresentKey()
    {
        final ShapesHost.ShapeChange c = ShapeArgs.change(o("{\"radius\":900,\"width\":5,\"title\":\"x\",\"closed\":false,"
                + "\"strokeColor\":\"#00FF00\",\"angle\":-30,\"fillColor\":null}"));
        assertEquals(900.0, c.radius);
        assertEquals(5.0, c.width);
        assertEquals(0xFF00FF00, c.strokeColor);
        assertEquals(-30.0, c.angle);
        assertNull(c.fillColor);
        assertEquals(Boolean.FALSE, c.closed);
        invalid(() -> ShapeArgs.change(o("{\"title\":\"x\",\"strokeColor\":\"red\"}")));
        invalid(() -> ShapeArgs.change(o("{\"width\":0}")));
        invalid(() -> ShapeArgs.change(o("{\"points\":[]}")));
        invalid(() -> ShapeArgs.change(o("{\"center\":{\"lat\":1}}")));
        invalid(() -> ShapeArgs.change(o("{\"closed\":\"no\"}")));
        assertTrue(ShapeArgs.change(o("{}")).fits(ShapesHost.RECTANGLE));
        final ShapesHost.ShapeChange two = ShapeArgs.change(o("{\"points\":[{\"lat\":1,\"lng\":1},{\"lat\":2,\"lng\":2}]}"));
        assertFalse(two.fits(ShapesHost.RECTANGLE));
        assertFalse(two.fits(ShapesHost.POLYGON));
        assertTrue(two.fits(ShapesHost.POLYLINE));
        assertTrue(two.fits(ShapesHost.CIRCLE), "points don't apply to a circle: ignored");
    }
}
