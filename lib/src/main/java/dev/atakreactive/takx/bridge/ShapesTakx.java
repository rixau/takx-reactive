package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;
import gov.takx.api.coordinatesystem.ILocation;
import gov.takx.api.coordinatesystem.RaptorLocation;
import gov.takx.api.mapobject.IMapObject;
import gov.takx.api.mapobject.IMapObjectManager;
import gov.takx.api.mapobject.IShapeCircleMapObject;
import gov.takx.api.mapobject.IShapeEllipseMapObject;
import gov.takx.api.mapobject.IShapeMapObject;
import gov.takx.api.mapobject.IShapePathMapObject;
import gov.takx.api.mapobject.IShapePolygonMapObject;
import gov.takx.api.mapobject.IShapeRectangleMapObject;
import gov.takx.api.mapobject.MapObjectOption;
import gov.takx.api.mapobject.MapObjectOptions;
import gov.takx.api.mapobject.MapObjectSpec;
import gov.takx.api.shapes.IMutableShape;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * {@link ShapesHost} on TAKX 5.8's object model (#48; docs/decisions/48-shapes-on-takx.md).
 * <ul>
 * <li><b>Create.</b> TAKX's {@code IShapeService.create*MapObject} is not create-only (it returns whatever
 * {@code getOrCreateMapObject} finds under its key) and forces the uid to its prefix plus the shape's name. So the
 * bridge does what {@code ShapeService.initAndAddShape} does itself: {@link IMapObjectManager#getOrCreateMapObject}
 * with a {@link MapObjectSpec} of family {@value #FAMILY} and the kind's type ({@code Polygon}, {@code Polyline},
 * {@code Circle}, {@code Ellipse}, {@code Rectangle}, the names the shape service passes), a fresh unit id (so the
 * key is new), the caller's uid and the title as the name. TAKX builds the shape map object with an empty model of
 * that type; the initializer ({@link SetUp}) sets the model's key and {@code published=false} as the shape service
 * does, then the geometry and style through the map object's own {@code IMutable*} setters, before the owner stamp.
 * {@code archive:false} adds {@link MapObjectOption#NoPersistence}.</li>
 * <li><b>Kinds</b> come from the map object's interface: {@link IShapeCircleMapObject},
 * {@link IShapeEllipseMapObject}, {@link IShapeRectangleMapObject}, {@link IShapePolygonMapObject}, any other
 * {@link IShapePathMapObject} (a polyline); any other {@link IShapeMapObject} is {@link #OTHER}.</li>
 * <li><b>Delete</b> is {@link IMapObjectManager#deleteMapObject}, which is what {@code IShapeService.deleteShape} calls
 * (that method only knows the service's own shapes).</li>
 * </ul>
 * Only loaded inside TAKX: its types need TAKX's runtime.
 */
final class ShapesTakx implements ShapesHost
{
    /** The plugin family TAKX's shape service and drawing tools create shapes under. */
    static final String FAMILY = "gov.takx.TOOL";
    /** Prefix of the unit ids of shapes the bridge creates (the rest is random, so the key is always new). */
    static final String UNIT_ID_PREFIX = "takx-reactive-";

    private final TakxServices services;
    private volatile IMapObjectManager manager;

    ShapesTakx(TakxServices services)
    {
        this.services = services;
    }

    private IMapObjectManager manager()
    {
        IMapObjectManager m = manager;
        if (m == null)
        {
            m = services.get(IMapObjectManager.class);
            manager = m;
        }
        return m;
    }

    /** The map object type for a kind: the simple names TAKX's shape service uses ({@code Circle.class.getSimpleName()}). */
    static String type(String kind)
    {
        return switch (kind)
        {
            case POLYGON -> "Polygon";
            case POLYLINE -> "Polyline";
            case CIRCLE -> "Circle";
            case ELLIPSE -> "Ellipse";
            case RECTANGLE -> "Rectangle";
            default -> throw new IllegalArgumentException("kind " + kind);
        };
    }

    /** The CoT type TAKX's importers use for each kind (PolyShapeImporter, CircleImporter, EllipseImporter, RectangleImporter). */
    static String cotType(String kind)
    {
        return switch (kind)
        {
            case POLYGON, POLYLINE -> "u-d-f";
            case CIRCLE -> "u-d-c-c";
            case ELLIPSE -> "u-d-c-e";
            case RECTANGLE -> "u-d-r";
            default -> throw new IllegalArgumentException("kind " + kind);
        };
    }

    @Override
    public IMapObject create(ShapeSpec spec, Consumer<IMapObject> initializer)
    {
        final MapObjectSpec.Builder b = MapObjectSpec.builder(FAMILY, type(spec.kind), UNIT_ID_PREFIX + UUID.randomUUID())
                .uid(spec.uid)
                .name(spec.title)
                .location(anchor(spec))
                .cotType(cotType(spec.kind))
                .initializer(initializer);
        if (!spec.archive) b.mapObjectOptions(new MapObjectOptions(MapObjectOption.NoPersistence));
        try
        {
            return manager().getOrCreateMapObject(b.build());
        } catch (RuntimeException e)
        {
            TakxBridge.log.warn("[takx-reactive] TAKX failed to create {} {}", spec.kind, spec.uid, e);
            return null;
        }
    }

    /** The map object's location: the centre, or the first vertex (as an irregular shape's model sets it). */
    private static ILocation anchor(ShapeSpec spec)
    {
        if (spec.points != null && !spec.points.isEmpty()) return location(spec.points.get(0));
        return new RaptorLocation(spec.lat, spec.lng);
    }

    @Override
    public Consumer<IMapObject> setUp(ShapeSpec spec)
    {
        return new SetUp(spec);
    }

    /** The initializer's shape setup (before the owner stamp). A named class (Jandex). */
    static final class SetUp implements Consumer<IMapObject>
    {
        private final ShapeSpec spec;

        SetUp(ShapeSpec spec)
        {
            this.spec = spec;
        }

        @Override
        public void accept(IMapObject o)
        {
            final IShapeMapObject<?> s = (IShapeMapObject<?>) o;
            // As ShapeService.initAndAddShape: the model knows its map object's key (the map object's own empty model
            // already has it; TAKX refuses to change a key once set); not published to the network.
            final IMutableShape model = s.getAssociatedShape();
            if (model != null && model.getKey() == null) model.setKey(o.getKey());
            s.setPublished(false);
            switch (spec.kind)
            {
                case CIRCLE -> {
                    final IShapeCircleMapObject c = (IShapeCircleMapObject) s;
                    c.setLocation(new RaptorLocation(spec.lat, spec.lng));
                    c.setRadius(spec.radius);
                    c.setRingCount(spec.rings);
                }
                case ELLIPSE -> {
                    final IShapeEllipseMapObject e = (IShapeEllipseMapObject) s;
                    e.setLocation(new RaptorLocation(spec.lat, spec.lng));
                    e.setOrientation(spec.angle);
                    e.setAxes(spec.width / 2, spec.length / 2);
                }
                case RECTANGLE -> ((IShapeRectangleMapObject) s).setVertices(locations(spec.points));
                default -> ((IShapePathMapObject<?>) s).setVertices(locations(spec.points));
            }
            s.setLineColor(new Color(spec.strokeColor, true));
            s.setFillColor(new Color(spec.fillColor, true));
            s.setLineWidth(spec.strokeWeight);
            s.setEditable(spec.editable);
            s.setAllowDrag(spec.editable);
        }
    }

    @Override
    public String kind(MapItem item)
    {
        if (item instanceof IShapeCircleMapObject) return CIRCLE;
        if (item instanceof IShapeEllipseMapObject) return ELLIPSE;
        if (item instanceof IShapeRectangleMapObject) return RECTANGLE;
        if (item instanceof IShapePolygonMapObject) return POLYGON;
        if (item instanceof IShapePathMapObject<?>) return POLYLINE;
        if (item instanceof IShapeMapObject<?>) return OTHER;
        return null;
    }

    @Override
    public void apply(MapItem item, ShapeChange c)
    {
        final IShapeMapObject<?> s = (IShapeMapObject<?>) item;
        final String kind = kind(item);
        if (c.title != null) s.setTitle(c.title);
        if (c.strokeColor != null) s.setLineColor(new Color(c.strokeColor, true));
        if (c.fillColor != null) s.setFillColor(new Color(c.fillColor, true));
        if (c.strokeWeight != null) s.setLineWidth(c.strokeWeight);
        switch (kind)
        {
            case CIRCLE -> {
                final IShapeCircleMapObject circle = (IShapeCircleMapObject) s;
                if (c.center != null) circle.setLocation(new RaptorLocation(c.center[0], c.center[1]));
                if (c.radius != null) circle.setRadius(c.radius);
                if (c.rings != null) circle.setRingCount(c.rings);
            }
            case ELLIPSE -> {
                final IShapeEllipseMapObject e = (IShapeEllipseMapObject) s;
                if (c.center != null) e.setLocation(new RaptorLocation(c.center[0], c.center[1]));
                if (c.width != null || c.length != null)
                {
                    e.setAxes(c.width != null ? c.width / 2 : e.getSemiMajorAxis(), c.length != null ? c.length / 2 : e.getSemiMinorAxis());
                }
                if (c.angle != null) e.setOrientation(c.angle);
            }
            case RECTANGLE -> {
                if (c.points != null) ((IShapeRectangleMapObject) s).setVertices(locations2d(c.points));
            }
            case POLYGON, POLYLINE -> {
                // closed is validated and not applied: TAKX can't turn a polygon into a polyline in place (decision §4).
                if (c.points != null) ((IShapePathMapObject<?>) s).setVertices(locations(c.points));
            }
            default -> {
                // another kind of TAKX shape: only the common keys apply
            }
        }
    }

    @Override
    public void delete(MapItem item)
    {
        manager().deleteMapObject((IMapObject) item);
    }

    private static ILocation location(double[] p)
    {
        return p.length > 2 ? new RaptorLocation(p[0], p[1], p[2]) : new RaptorLocation(p[0], p[1]);
    }

    private static List<ILocation> locations(List<double[]> points)
    {
        final List<ILocation> out = new ArrayList<>(points.size());
        for (double[] p : points) out.add(location(p));
        return out;
    }

    /** Rectangle corners are 2-D (BHV-GE-04). */
    private static List<ILocation> locations2d(List<double[]> points)
    {
        final List<ILocation> out = new ArrayList<>(points.size());
        for (double[] p : points) out.add(new RaptorLocation(p[0], p[1]));
        return out;
    }
}
