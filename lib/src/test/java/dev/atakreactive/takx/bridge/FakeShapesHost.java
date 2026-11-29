package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;
import gov.takx.api.mapobject.IMapObject;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * A fake of TAKX's shapes for the shapes domain (#48), on a {@link FakeMapItemsHost}: a shape is a fake item with
 * {@code shape = true} whose serializer input ({@code State.fixed}) this fake keeps in step with its geometry, so
 * {@code getPluginShapes} and the item stream read what TAKX would ({@code MapItemsTakx.readShape}).
 */
final class FakeShapesHost implements ShapesHost
{
    /** One fake shape's geometry and style. */
    static final class Shape
    {
        String kind;
        List<double[]> points;
        double lat;
        double lng;
        double radius;
        int rings = 1;
        double width;
        double length;
        double angle;
        int strokeColor = 0xFF00FFFF;
        int fillColor = 0xB200FFFF;
        double strokeWeight = 3;
        boolean editable = true;
        boolean archived = true;
    }

    final FakeMapItemsHost map;
    final Map<MapItem, Shape> shapes = new IdentityHashMap<>();
    final List<String> calls = new CopyOnWriteArrayList<>();
    /** If set, create() returns this (an existing object) without running the initializer. */
    volatile IMapObject createReturnsExisting;
    /** If set, runs inside create() before TAKX would build the object (another thread's create). */
    volatile Runnable duringCreate;

    FakeShapesHost(FakeMapItemsHost map)
    {
        this.map = map;
    }

    /** A shape someone else put on the map (TAKX's user, another plugin): {@code owner} null for none. */
    FakeMapItemsHost.State shape(String uid, String kind, String owner)
    {
        final FakeMapItemsHost.State s = map.shape(uid);
        final Shape g = new Shape();
        g.kind = kind;
        g.lat = 38.8977;
        g.lng = -77.0365;
        g.radius = 100;
        g.points = new ArrayList<>(List.of(new double[] {1, 1}, new double[] {1, 2}, new double[] {2, 2}, new double[] {2, 1}));
        shapes.put(s.proxy, g);
        if (owner != null) s.meta.put(Ownership.OWNER_KEY, owner);
        sync(s);
        return s;
    }

    Shape of(String uid)
    {
        final FakeMapItemsHost.State s = map.state(uid);
        return s == null ? null : shapes.get(s.proxy);
    }

    @Override
    public IMapObject create(ShapeSpec spec, Consumer<IMapObject> initializer)
    {
        calls.add("create " + spec.kind + " " + spec.uid);
        final Runnable r = duringCreate;
        if (r != null) r.run();
        final IMapObject existing = createReturnsExisting;
        if (existing != null) return existing;
        final FakeMapItemsHost.State s = map.shape(spec.uid);
        s.title = spec.title;
        s.type = ShapesTakx.cotType(spec.kind);
        s.group = "Drawing Objects";
        final Shape g = new Shape();
        g.kind = spec.kind;
        g.archived = spec.archive;
        shapes.put(s.proxy, g);
        initializer.accept(s.proxy);
        sync(s);
        map.appear(s);
        return s.proxy;
    }

    @Override
    public Consumer<IMapObject> setUp(ShapeSpec spec)
    {
        return new SetUp(this, spec);
    }

    /** The fake initializer's setup. */
    static final class SetUp implements Consumer<IMapObject>
    {
        private final FakeShapesHost host;
        private final ShapeSpec spec;

        SetUp(FakeShapesHost host, ShapeSpec spec)
        {
            this.host = host;
            this.spec = spec;
        }

        @Override
        public void accept(IMapObject o)
        {
            final Shape g = host.shapes.get(o);
            g.points = spec.points;
            g.lat = spec.lat;
            g.lng = spec.lng;
            g.radius = spec.radius;
            g.rings = spec.rings;
            g.width = spec.width;
            g.length = spec.length;
            g.angle = spec.angle;
            g.strokeColor = spec.strokeColor;
            g.fillColor = spec.fillColor;
            g.strokeWeight = spec.strokeWeight;
            g.editable = spec.editable;
        }
    }

    @Override
    public String kind(MapItem item)
    {
        final Shape g = shapes.get(item);
        return g == null ? null : g.kind;
    }

    @Override
    public void apply(MapItem item, ShapeChange c)
    {
        final FakeMapItemsHost.State s = map.state(item);
        final Shape g = shapes.get(item);
        calls.add("apply " + s.uid);
        if (c.title != null) s.title = c.title;
        if (c.strokeColor != null) g.strokeColor = c.strokeColor;
        if (c.fillColor != null) g.fillColor = c.fillColor;
        if (c.strokeWeight != null) g.strokeWeight = c.strokeWeight;
        switch (g.kind)
        {
            case CIRCLE -> {
                if (c.center != null)
                {
                    g.lat = c.center[0];
                    g.lng = c.center[1];
                }
                if (c.radius != null) g.radius = c.radius;
                if (c.rings != null) g.rings = c.rings;
            }
            case ELLIPSE -> {
                if (c.center != null)
                {
                    g.lat = c.center[0];
                    g.lng = c.center[1];
                }
                if (c.width != null) g.width = c.width;
                if (c.length != null) g.length = c.length;
                if (c.angle != null) g.angle = c.angle;
            }
            case RECTANGLE, POLYGON, POLYLINE -> {
                if (c.points != null) g.points = c.points;
            }
            default -> {
            }
        }
        sync(s);
    }

    @Override
    public void delete(MapItem item)
    {
        final FakeMapItemsHost.State s = map.state(item);
        calls.add("delete " + s.uid);
        map.disappear(s);
    }

    /** What TAKX's readShape would give for {@code s} (MapItemsTakx.readShape). */
    void sync(FakeMapItemsHost.State s)
    {
        final Shape g = shapes.get(s.proxy);
        final MapItemSerializer.Item i = new MapItemSerializer.Item();
        i.uid = s.uid;
        i.type = s.type;
        i.title = s.title;
        i.visible = s.visible;
        i.group = s.group;
        i.callsign = "";
        i.team = "";
        i.remarks = "";
        i.how = "";
        i.editable = g.editable;
        i.movable = g.editable;
        i.strokeColor = g.strokeColor;
        i.fillColor = g.fillColor;
        i.strokeWeight = g.strokeWeight;
        switch (g.kind)
        {
            case CIRCLE -> {
                i.lat = g.lat;
                i.lng = g.lng;
                i.radius = g.radius;
                i.rings = (double) g.rings;
            }
            case ELLIPSE -> {
                i.lat = g.lat;
                i.lng = g.lng;
                i.width = g.width;
                i.length = g.length;
                i.angle = g.angle;
            }
            default -> {
                i.points = g.points;
                i.closed = !POLYLINE.equals(g.kind);
            }
        }
        s.fixed = i;
    }
}
