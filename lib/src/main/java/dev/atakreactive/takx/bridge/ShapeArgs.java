package dev.atakreactive.takx.bridge;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Parsing the shape options a page passes (spec/contract/shapes.yaml TY-ShapeOptions, TY-CircleOptions,
 * TY-EllipseOptions, TY-RectangleOptions, TY-ShapeUpdateOptions), on the JavaFX thread. Pure: no TAKX type, so JUnit
 * runs it directly. Everything invalid throws {@link BridgeCalls.InvalidInput} (BHV-GE-01, BHV-GE-03, BHV-GE-04,
 * BHV-GE-05: JSON {@code null} counts as absent; wrong types, non-finite numbers and out-of-range coordinates are
 * invalid).
 */
final class ShapeArgs
{
    /** TAKX's minimum vertex counts (gov.takx.dataservices.shapes.Polygon/Polyline.getMinVertexCount). */
    static final int MIN_POLYGON_POINTS = 3;
    static final int MIN_POLYLINE_POINTS = 2;
    /** TAKX's ring count range (IRingedShape.MIN_RING_COUNT, MAX_RING_COUNT). */
    static final int MIN_RINGS = 1;
    static final int MAX_RINGS = 25;

    private ShapeArgs()
    {
    }

    // --- creates (defaults: BHV-GE-06..09)

    /** {@code addShape}: a polygon when {@code closed} (default), else a polyline. */
    static ShapesHost.ShapeSpec shape(Map<String, Object> o)
    {
        final ShapesHost.ShapeSpec s = common(o, "Shape", 0xFFFF0000, 0x33FF0000);
        final boolean closed = JsonArgs.bool(o, "closed", Boolean.TRUE);
        s.kind = closed ? ShapesHost.POLYGON : ShapesHost.POLYLINE;
        s.points = points(o.get("points"), true);
        final int min = closed ? MIN_POLYGON_POINTS : MIN_POLYLINE_POINTS;
        if (s.points.size() < min)
        {
            throw new BridgeCalls.InvalidInput((closed ? "a polygon" : "a polyline") + " needs at least " + min
                    + " points in TAKX, got " + s.points.size());
        }
        return s;
    }

    /** {@code addCircle}. */
    static ShapesHost.ShapeSpec circle(Map<String, Object> o)
    {
        final ShapesHost.ShapeSpec s = common(o, "Circle", 0xFFFF0000, 0x33000000);
        s.kind = ShapesHost.CIRCLE;
        final double[] c = center(o.get("center"));
        s.lat = c[0];
        s.lng = c[1];
        s.radius = positive(o, "radius");
        final Integer rings = rings(o);
        s.rings = rings == null ? 1 : rings;
        return s;
    }

    /** {@code addEllipse}. */
    static ShapesHost.ShapeSpec ellipse(Map<String, Object> o)
    {
        final ShapesHost.ShapeSpec s = common(o, "Ellipse", 0xFF00FF00, 0x33FFFF00);
        s.kind = ShapesHost.ELLIPSE;
        final double[] c = center(o.get("center"));
        s.lat = c[0];
        s.lng = c[1];
        s.width = positive(o, "width");
        s.length = positive(o, "length");
        s.angle = JsonArgs.number(o, "angle", 0.0);
        return s;
    }

    /** {@code addRectangle}: exactly four corners in perimeter order, 2-D. */
    static ShapesHost.ShapeSpec rectangle(Map<String, Object> o)
    {
        final ShapesHost.ShapeSpec s = common(o, "Rectangle", 0xFFFFFFFF, 0x00000000);
        s.kind = ShapesHost.RECTANGLE;
        s.points = points(o.get("points"), false);
        if (s.points.size() != 4) throw new BridgeCalls.InvalidInput("a rectangle needs exactly 4 corners, got " + s.points.size());
        return s;
    }

    /** The options every create shares: title, colours, line width, editable, archive, uid. */
    private static ShapesHost.ShapeSpec common(Map<String, Object> o, String title, int stroke, int fill)
    {
        final ShapesHost.ShapeSpec s = new ShapesHost.ShapeSpec();
        s.title = JsonArgs.string(o, "title", title);
        s.strokeColor = colorOr(o, "strokeColor", stroke);
        s.fillColor = colorOr(o, "fillColor", fill);
        s.strokeWeight = strokeWeight(o, 1.0);
        s.editable = JsonArgs.bool(o, "editable", Boolean.TRUE);
        s.archive = JsonArgs.bool(o, "archive", Boolean.TRUE);
        final String uid = JsonArgs.string(o, "uid", null);
        s.uid = uid == null || uid.isEmpty() ? null : uid;
        return s;
    }

    // --- updateShape (BHV-GE-12): every present key is validated, whatever the shape's kind

    static ShapesHost.ShapeChange change(Map<String, Object> o)
    {
        final ShapesHost.ShapeChange c = new ShapesHost.ShapeChange();
        if (JsonArgs.has(o, "points")) c.points = points(o.get("points"), true);
        c.closed = JsonArgs.bool(o, "closed", null);
        c.title = JsonArgs.string(o, "title", null);
        if (JsonArgs.has(o, "strokeColor")) c.strokeColor = color(JsonArgs.string(o, "strokeColor", null));
        if (JsonArgs.has(o, "fillColor")) c.fillColor = color(JsonArgs.string(o, "fillColor", null));
        if (JsonArgs.has(o, "strokeWeight")) c.strokeWeight = strokeWeight(o, null);
        if (JsonArgs.has(o, "center")) c.center = center(o.get("center"));
        if (JsonArgs.has(o, "radius")) c.radius = positive(o, "radius");
        c.rings = rings(o);
        if (JsonArgs.has(o, "width")) c.width = positive(o, "width");
        if (JsonArgs.has(o, "length")) c.length = positive(o, "length");
        c.angle = JsonArgs.number(o, "angle", null);
        return c;
    }

    // --- values

    /**
     * A colour (BHV-GE-03): hex, {@code #} optional; 8 digits are AARRGGBB, 6 digits RRGGBB with alpha FF. Any other
     * length, or a non-hex digit, is invalid. Returns ARGB.
     */
    static int color(String text)
    {
        if (text == null) throw new BridgeCalls.InvalidInput("missing colour");
        final String hex = text.startsWith("#") ? text.substring(1) : text;
        if (hex.length() != 6 && hex.length() != 8) throw new BridgeCalls.InvalidInput("colour " + text + " is not #RRGGBB or #AARRGGBB");
        for (int i = 0; i < hex.length(); i++)
        {
            if (Character.digit(hex.charAt(i), 16) < 0) throw new BridgeCalls.InvalidInput("colour " + text + " has a non-hex digit");
        }
        final long v = Long.parseLong(hex, 16);
        return hex.length() == 6 ? (int) (0xFF000000L | v) : (int) v;
    }

    private static int colorOr(Map<String, Object> o, String key, int fallback)
    {
        final String text = JsonArgs.string(o, key, null);
        return text == null ? fallback : color(text);
    }

    /** A finite number above 0 (radius, width, length). */
    private static double positive(Map<String, Object> o, String key)
    {
        final double v = JsonArgs.requiredNumber(o, key);
        if (!(v > 0)) throw new BridgeCalls.InvalidInput(key + " must be above 0, got " + v);
        return v;
    }

    /** A line width: finite and not negative. */
    private static Double strokeWeight(Map<String, Object> o, Double fallback)
    {
        final Double v = JsonArgs.number(o, "strokeWeight", fallback);
        if (v != null && v < 0) throw new BridgeCalls.InvalidInput("strokeWeight must not be negative, got " + v);
        return v;
    }

    /** {@code rings}: a whole number in TAKX's range, or null when absent. */
    private static Integer rings(Map<String, Object> o)
    {
        final Double v = JsonArgs.number(o, "rings", null);
        if (v == null) return null;
        if (v != Math.rint(v) || v < MIN_RINGS || v > MAX_RINGS)
        {
            throw new BridgeCalls.InvalidInput("rings must be a whole number from " + MIN_RINGS + " to " + MAX_RINGS + ", got " + v);
        }
        return v.intValue();
    }

    /** A centre: {lat, lng} (2-D; an {@code alt} is validated and not used, BHV-GE-04). */
    static double[] center(Object v)
    {
        if (v == null) throw new BridgeCalls.InvalidInput("missing center");
        final double[] p = point(v);
        return new double[] {p[0], p[1]};
    }

    /** A non-empty list of points; {@code withAlt}: keep a point's {@code alt} (BHV-GE-04). */
    static List<double[]> points(Object v, boolean withAlt)
    {
        if (v == null) throw new BridgeCalls.InvalidInput("missing points");
        if (!(v instanceof List<?> list)) throw new BridgeCalls.InvalidInput("points is not an array");
        if (list.isEmpty()) throw new BridgeCalls.InvalidInput("points is empty");
        final List<double[]> out = new ArrayList<>(list.size());
        for (Object e : list)
        {
            final double[] p = point(e);
            out.add(withAlt || p.length == 2 ? p : new double[] {p[0], p[1]});
        }
        return out;
    }

    /** One GeoPoint: {lat, lng} or {lat, lng, alt}; lat and lng finite and in range, alt finite if present. */
    @SuppressWarnings("unchecked")
    static double[] point(Object v)
    {
        if (!(v instanceof Map<?, ?>)) throw new BridgeCalls.InvalidInput("a point is not an object");
        final Map<String, Object> m = (Map<String, Object>) v;
        final double lat = JsonArgs.latitude(JsonArgs.requiredNumber(m, "lat"));
        final double lng = JsonArgs.longitude(JsonArgs.requiredNumber(m, "lng"));
        final Double alt = JsonArgs.number(m, "alt", null);
        return alt == null ? new double[] {lat, lng} : new double[] {lat, lng, alt};
    }
}
