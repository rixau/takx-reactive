package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A bridge on a {@link FakeMapItemsHost}, attached to a fake panel, for the markers and map items tests (#46). The
 * test thread plays the JavaFX thread; writes queue to the real EDT ({@link #settle}).
 */
final class MapItemsRig
{
    static final String PLUGIN = "this-plugin";
    static final String OTHER = "other-plugin";

    final FakeMapItemsHost host;
    final FakeScheduler scheduler = new FakeScheduler();
    final FakeTarget target = new FakeTarget();
    final BridgeContext ctx;
    final TakxBridge bridge;

    MapItemsRig()
    {
        this(new FakeMapItemsHost(), PLUGIN);
    }

    /** Another bridge (another panel or plugin) on the same map. */
    MapItemsRig(FakeMapItemsHost host, String owner)
    {
        this.host = host;
        this.ctx = new BridgeContext(TakxServices.withFakes(null, Map.of(MapItemsHost.class, host)), new BridgeCalls(5_000),
                scheduler);
        this.bridge = new TakxBridge(() -> "5.8.0", ctx);
        ctx.attach(owner, target, target);
    }

    /** Runs everything queued to the EDT and the posted JavaFX tasks (pending-create releases). */
    void settle() throws Exception
    {
        Edt.drain();
        target.runFx();
        Edt.drain();
    }

    /** Flushes the item stream's batch and returns what the page would get. */
    List<String> flush() throws Exception
    {
        Edt.drain();
        Edt.run(() -> scheduler.advance(1_000));
        return target.deliver();
    }

    /** The mapItemsChanged payloads delivered so far, parsed. */
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> batches() throws Exception
    {
        final List<Map<String, Object>> out = new ArrayList<>();
        for (String s : flush())
        {
            if (!s.startsWith("mapItemsChanged ")) continue;
            out.add((Map<String, Object>) Json.parse(s.substring("mapItemsChanged ".length())));
        }
        return out;
    }

    /** Tags {@code s} as {@code owner}'s, as a create through that plugin's bridge would have. */
    static FakeMapItemsHost.State owned(FakeMapItemsHost.State s, String owner)
    {
        s.meta.put(Ownership.OWNER_KEY, owner);
        return s;
    }

    /** An item's serializer input from a {@code types/MapItemData.json} value (the inverse of the serializer). */
    @SuppressWarnings("unchecked")
    static MapItemSerializer.Item item(Map<String, Object> v)
    {
        final MapItemSerializer.Item i = new MapItemSerializer.Item();
        i.uid = (String) v.get("uid");
        i.type = (String) v.get("type");
        i.title = (String) v.get("title");
        i.lat = (Double) v.get("lat");
        i.lng = (Double) v.get("lng");
        i.alt = (Double) v.get("alt");
        i.visible = (Boolean) v.get("visible");
        i.group = (String) v.get("group");
        i.callsign = (String) v.get("callsign");
        i.team = (String) v.get("team");
        i.speed = (Double) v.get("speed");
        i.bearing = (Double) v.get("bearing");
        i.remarks = (String) v.get("remarks");
        i.how = (String) v.get("how");
        i.editable = (Boolean) v.get("editable");
        i.movable = (Boolean) v.get("movable");
        i.iconUri = (String) v.get("iconUri");
        i.point = !v.containsKey("points") && !v.containsKey("radius") && !v.containsKey("width") && v.get("lat") != null;
        if (v.containsKey("points"))
        {
            i.points = new ArrayList<>();
            for (Object o : (List<Object>) v.get("points"))
            {
                final Map<String, Object> p = (Map<String, Object>) o;
                i.points.add(p.containsKey("alt") ? new double[] {(Double) p.get("lat"), (Double) p.get("lng"), (Double) p.get("alt")}
                        : new double[] {(Double) p.get("lat"), (Double) p.get("lng")});
            }
        }
        i.closed = (Boolean) v.get("closed");
        i.strokeColor = argb((String) v.get("strokeColor"));
        i.fillColor = argb((String) v.get("fillColor"));
        i.strokeWeight = (Double) v.get("strokeWeight");
        i.radius = (Double) v.get("radius");
        i.rings = (Double) v.get("rings");
        i.width = (Double) v.get("width");
        i.length = (Double) v.get("length");
        i.angle = (Double) v.get("angle");
        return i;
    }

    private static Integer argb(String c)
    {
        return c == null ? null : (int) Long.parseLong(c.substring(1), 16);
    }

    /** A fixture's MapItemData case value by name. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> typeCase(String name)
    {
        for (Map<String, Object> c : Fixtures.cases("types/MapItemData.json"))
        {
            if (name.equals(c.get("name"))) return (Map<String, Object>) c.get("value");
        }
        throw new IllegalArgumentException("no MapItemData case " + name);
    }

    /** Puts the fixture item {@code name} on the fake map (its read() is exactly the fixture's value). */
    FakeMapItemsHost.State fixtureItem(String name)
    {
        final Map<String, Object> v = typeCase(name);
        final FakeMapItemsHost.State s = v.containsKey("points") || v.containsKey("radius") || v.containsKey("width")
                ? host.shape((String) v.get("uid")) : host.add((String) v.get("uid"));
        s.fixed = item(v);
        return s;
    }
}
