package dev.atakreactive.takx.bridge;

import gov.takx.api.mapobject.IMapObject;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A fake of TAKX's CoT services for the CoT domain (#49), on a {@link FakeMapItemsHost} map. Events are the CoT XML
 * the bridge built; {@link #apply} records the fields on the fake item.
 */
final class FakeCotHost implements CotHost
{
    final FakeMapItemsHost map;
    /** Every TAKX call, in order: "broadcast uid", "sendTo uid [a, b]", "create uid", "apply uid". */
    final List<String> calls = new CopyOnWriteArrayList<>();
    /** The events sent to the network, as XML. */
    final List<String> sent = new CopyOnWriteArrayList<>();
    final List<Listener> listeners = new CopyOnWriteArrayList<>();
    /** Each item's latest CoT event (TAKX: {@code MapItem.setLatestCotEvent}), as XML. */
    final java.util.Map<FakeMapItemsHost.State, String> latest = new java.util.concurrent.ConcurrentHashMap<>();
    volatile long now = 1_764_288_000_000L;
    volatile boolean sender = true;
    volatile boolean receiver = true;
    /** If true, TAKX refuses every event it parses. */
    volatile boolean refuseEvents;

    FakeCotHost(FakeMapItemsHost map)
    {
        this.map = map;
    }

    @Override
    public long nowMs()
    {
        return now;
    }

    @Override
    public boolean available(boolean external, boolean internal)
    {
        return (!external || sender) && (!internal || receiver);
    }

    @Override
    public Object event(String xml)
    {
        return refuseEvents ? null : xml;
    }

    @Override
    public boolean keepsUid(String uid)
    {
        return !uid.matches(".*[/\\\\:*?\"<>|].*") && !uid.contains("..");
    }

    @Override
    public IMapObject createTrack(CotJson.Out out, Object event, Consumer<IMapObject> initializer)
    {
        calls.add("create " + out.uid);
        return map.createMarker(new MapItemsHost.MarkerSpec(out.uid, out.lat, out.lng, out.uid, out.type), initializer);
    }

    @Override
    public void initialize(IMapObject track, String how)
    {
        track.setMetaString("how", how);
        track.setMetaString("entry", "CoT");
        track.setAllowDrag(false);
        track.setMetaBoolean("movable", false);
        track.setMetaBoolean("removable", true);
        track.setMetaBoolean("editable", true);
    }

    @Override
    public void broadcast(Object event)
    {
        calls.add("broadcast " + attr(event, "uid"));
        sent.add((String) event);
    }

    @Override
    public void sendTo(Object event, Collection<String> uids)
    {
        calls.add("sendTo " + attr(event, "uid") + " " + uids);
        sent.add((String) event);
    }

    @Override
    public void apply(gov.tak.api.maps.MapItem track, CotJson.Out out, Object event)
    {
        final FakeMapItemsHost.State s = map.state(track);
        calls.add("apply " + out.uid);
        s.lat = out.lat;
        s.lng = out.lng;
        s.alt = out.alt;
        s.type = out.type;
        s.meta.put("how", out.how);
        final String callsign = out.callsign();
        if (callsign != null && !callsign.isEmpty())
        {
            s.title = callsign;
            s.meta.put("callsign", callsign);
        }
        for (java.util.Map.Entry<String, Object> e : CotJson.groupMeta(out, gov.tak.api.cot.detail.GroupDetailHandler::ensureValidGroup).entrySet())
        {
            if (e.getValue() == null) s.meta.remove(e.getKey());
            else s.meta.put(e.getKey(), e.getValue());
        }
        latest.put(s, (String) event);
        s.meta.put("autoStaleDuration", out.staleSeconds * 1500);
        if (map.items.contains(s)) map.change(s);
    }

    @Override
    public void listen(Listener l)
    {
        listeners.add(l);
    }

    @Override
    public void unlisten(Listener l)
    {
        listeners.remove(l);
    }

    /** CoT arriving from the network, on the calling thread (TAKX: commo's). */
    void receive(CotJson.In e)
    {
        for (Listener l : listeners) l.received(e);
    }

    /** Calls of one kind ("broadcast", "create", "apply", "sendTo"). */
    long count(String kind)
    {
        return calls.stream().filter(c -> c.startsWith(kind + " ")).count();
    }

    /** An attribute of the event's XML (the first with that name). */
    static String attr(Object xml, String name)
    {
        final Matcher m = Pattern.compile(" " + name + "=\"([^\"]*)\"").matcher((String) xml);
        return m.find() ? m.group(1) : null;
    }
}
