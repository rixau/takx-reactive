package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A bridge on a {@link FakeCotHost} and its {@link FakeMapItemsHost} map, attached to a fake panel, for the CoT tests
 * (#49). The test thread plays the JavaFX thread; writes queue to the real EDT ({@link #settle}).
 */
final class CotRig
{
    static final String PLUGIN = MapItemsRig.PLUGIN;
    static final String OTHER = MapItemsRig.OTHER;

    final FakeMapItemsHost map;
    final FakeCotHost cot;
    final FakeScheduler scheduler = new FakeScheduler();
    final FakeTarget target = new FakeTarget();
    final BridgeContext ctx;
    final TakxBridge bridge;

    CotRig()
    {
        this(new FakeCotHost(new FakeMapItemsHost()), PLUGIN);
    }

    /** Another plugin's bridge on the same TAKX. */
    CotRig(FakeCotHost cot, String owner)
    {
        this.cot = cot;
        this.map = cot.map;
        this.ctx = new BridgeContext(TakxServices.withFakes(null, Map.of(MapItemsHost.class, map, CotHost.class, cot)),
                new BridgeCalls(5_000), scheduler);
        this.bridge = new TakxBridge(() -> "5.8.0", ctx);
        ctx.attach(owner, target, target);
    }

    CotDomain domain()
    {
        return Domains.of(bridge).cot;
    }

    /** Runs everything queued to the EDT and the posted JavaFX tasks. */
    void settle() throws Exception
    {
        Edt.drain();
        target.runFx();
        Edt.drain();
    }

    /** Lets the batch flush and returns the cotReceived payloads the page would get, parsed. */
    @SuppressWarnings("unchecked")
    List<List<Map<String, Object>>> batches() throws Exception
    {
        Edt.drain();
        Edt.run(() -> scheduler.advance(1_000));
        final List<List<Map<String, Object>>> out = new ArrayList<>();
        for (String s : target.deliver())
        {
            if (!s.startsWith("cotReceived ")) continue;
            out.add((List<Map<String, Object>>) Json.parse(s.substring("cotReceived ".length())));
        }
        return out;
    }

    /** A valid outbound event. */
    static String cot(String uid, String type, double lat, double lng)
    {
        return "{\"uid\":" + Json.quote(uid) + ",\"type\":" + Json.quote(type) + ",\"lat\":" + Json.number(lat)
                + ",\"lng\":" + Json.number(lng) + ",\"stale\":60}";
    }

    /** A received event from a {@code CotEventData} value (the inverse of {@link CotJson#event}). */
    @SuppressWarnings("unchecked")
    static CotJson.In in(Map<String, Object> v)
    {
        final CotJson.In e = new CotJson.In();
        e.uid = (String) v.get("uid");
        e.type = (String) v.get("type");
        e.how = (String) v.get("how");
        e.lat = (Double) v.get("lat");
        e.lng = (Double) v.get("lng");
        e.hae = v.get("alt") == null ? CotJson.UNKNOWN : (Double) v.get("alt");
        e.time = ((Double) v.get("time")).longValue();
        e.stale = ((Double) v.get("stale")).longValue();
        final Map<String, Object> d = (Map<String, Object>) v.get("detail");
        e.detail = d == null || d.isEmpty() ? null : node("detail", d);
        return e;
    }

    @SuppressWarnings("unchecked")
    static CotJson.Node node(String name, Map<String, Object> o)
    {
        final CotJson.Node n = new CotJson.Node(name);
        for (Map.Entry<String, Object> e : o.entrySet())
        {
            if (e.getKey().equals("_text")) n.text = (String) e.getValue();
            else if (e.getValue() instanceof String s) n.attr(e.getKey(), s);
            else n.child(node(e.getKey(), (Map<String, Object>) e.getValue()));
        }
        return n;
    }

    /** A simple received event. */
    static CotJson.In in(String uid, double lat, double lng)
    {
        final CotJson.In e = new CotJson.In();
        e.uid = uid;
        e.type = "a-f-G";
        e.how = "m-g";
        e.lat = lat;
        e.lng = lng;
        e.hae = 10;
        e.time = 1;
        e.stale = 2;
        return e;
    }
}
