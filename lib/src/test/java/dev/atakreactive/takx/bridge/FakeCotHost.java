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
 * the bridge built. {@link #importLocally} plays TAKX's importer ({@code MarkerImporter}): it finds the item by uid
 * and moves it, or, for an atom type, creates an untagged one, as TAKX does for CoT it receives.
 */
final class FakeCotHost implements CotHost
{
    final FakeMapItemsHost map;
    /** Every TAKX call, in order: "broadcast uid", "sendTo uid [a, b]", "import uid", "create uid". */
    final List<String> calls = new CopyOnWriteArrayList<>();
    /** The events handed to TAKX, network or local, as XML. */
    final List<String> sent = new CopyOnWriteArrayList<>();
    final List<Listener> listeners = new CopyOnWriteArrayList<>();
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
    public void importLocally(Object event)
    {
        final String uid = attr(event, "uid");
        calls.add("import " + uid);
        sent.add((String) event);
        final double lat = Double.parseDouble(attr(event, "lat"));
        final double lng = Double.parseDouble(attr(event, "lon"));
        final String type = attr(event, "type");
        FakeMapItemsHost.State found = null;
        for (FakeMapItemsHost.State s : map.items) if (s.uid.equals(uid)) found = s;
        if (found != null)
        {
            found.lat = lat;
            found.lng = lng;
            found.type = type;
            map.change(found);
        } else if (CotDomain.ownableType(type))
        {
            map.appear(map.marker(uid, lat, lng, uid)); // TAKX's own, untagged
        }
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

    /** Calls of one kind ("broadcast", "import", "create", "sendTo"). */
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
