package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;
import gov.takx.api.mapobject.IMapObject;

import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;

/**
 * What the shapes domain (#48) does to TAKX's shapes, in one seam: TAKX's object model in a real session
 * ({@link ShapesTakx}), a fake in JUnit. Finding items, serializing them and raising the stream's refresh go through
 * the map items host ({@link MapItemsHost}), shared with #46; this seam only builds, changes, classifies and deletes
 * shapes. Every method is EDT-only.
 */
interface ShapesHost
{
    /** {@link ShapeSpec#kind} values. Plain strings: no enum with constructor arguments in the bridge (Jandex). */
    String POLYGON = "polygon";
    String POLYLINE = "polyline";
    String CIRCLE = "circle";
    String ELLIPSE = "ellipse";
    String RECTANGLE = "rectangle";
    /** A TAKX shape of a kind the bridge doesn't create (arrow, range fan, bullseye, square, ...). */
    String OTHER = "other";

    /** A new shape: what {@code addShape}/{@code addCircle}/{@code addEllipse}/{@code addRectangle} create. */
    final class ShapeSpec
    {
        String kind;
        String uid;
        String title;
        /** Polygon, polyline, rectangle: {lat, lng} or {lat, lng, alt}. */
        List<double[]> points;
        /** Circle, ellipse: the centre. */
        double lat;
        double lng;
        double radius;
        int rings = 1;
        /** Ellipse: full extents in metres and the rotation in degrees (docs/decisions/48-shapes-on-takx.md §3). */
        double width;
        double length;
        double angle;
        int strokeColor;
        int fillColor;
        double strokeWeight = 1;
        boolean editable = true;
        boolean archive = true;
    }

    /** A partial change (BHV-GE-12): null fields stay as they are. */
    final class ShapeChange
    {
        List<double[]> points;
        Boolean closed;
        String title;
        Integer strokeColor;
        Integer fillColor;
        Double strokeWeight;
        double[] center;
        Double radius;
        Integer rings;
        Double width;
        Double length;
        Double angle;

        /**
         * Whether the change can apply to a shape of {@code kind}: a rectangle's {@code points} must be exactly 4
         * corners, a polygon's at least 3 and a polyline's at least 2 (TAKX's minimum vertex counts). Keys that don't
         * apply to the kind are ignored (BHV-GE-12).
         */
        boolean fits(String kind)
        {
            if (points == null || kind == null) return true;
            return switch (kind)
            {
                case RECTANGLE -> points.size() == 4;
                case POLYGON -> points.size() >= 3;
                case POLYLINE -> points.size() >= 2;
                default -> true;
            };
        }
    }

    /**
     * Creates a new shape with TAKX's create call, passing {@code initializer} as the spec's initializer (TAKX runs it
     * only for a newly built object). Returns what the call returned (an existing object if TAKX found one under the
     * key), or null if TAKX failed to create it.
     */
    IMapObject create(ShapeSpec spec, Consumer<IMapObject> initializer);

    /**
     * What the initializer does to the new object before TAKX registers it: geometry, style, editability. The
     * domain wraps it in the owner stamp ({@link Ownership.StampingInitializer}).
     */
    Consumer<IMapObject> setUp(ShapeSpec spec);

    /** The shape's kind ({@link #POLYGON} ... {@link #OTHER}), or null if {@code item} isn't a shape. */
    String kind(MapItem item);

    /** Applies {@code change} to a shape (keys that don't fit its kind are ignored). */
    void apply(MapItem item, ShapeChange change);

    /** Deletes the shape from TAKX. */
    void delete(MapItem item);

    // --- one per bridge

    /** Hosts per bridge context. Weak, so a destroyed bridge's host goes with it. */
    Map<BridgeContext, ShapesHost> HOSTS = new WeakHashMap<>();

    /**
     * The bridge's host: a fake registered with the bridge's {@link TakxServices} (JUnit), otherwise TAKX's
     * ({@link ShapesTakx}). Created once per bridge. EDT.
     */
    static ShapesHost of(BridgeContext ctx)
    {
        synchronized (HOSTS)
        {
            ShapesHost h = HOSTS.get(ctx);
            if (h == null)
            {
                try
                {
                    h = ctx.services.find(ShapesHost.class).orElse(null);
                } catch (TakxServices.Unavailable e)
                {
                    h = null; // CDI has no such bean: TAKX's own
                }
                if (h == null) h = new ShapesTakx(ctx.services);
                HOSTS.put(ctx, h);
            }
            return h;
        }
    }
}
