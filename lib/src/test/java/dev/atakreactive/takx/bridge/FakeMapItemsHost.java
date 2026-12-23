package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;
import gov.takx.api.mapobject.IMapObject;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * A fake TAKX map for the markers and map items domains (#46): items are {@link IMapObject} proxies over a
 * {@link State}, so {@link Ownership} reads and stamps the real tag path ({@code getMetaString}/{@code setMetaString}).
 * Meta keeps its stored type, like TAKX's {@code AttributeSet}.
 */
final class FakeMapItemsHost implements MapItemsHost
{
    /** One fake item's state. */
    static final class State
    {
        String uid;
        String type = "a-u-G";
        String title = "";
        Double lat;
        Double lng;
        Double alt;
        boolean shape;
        boolean visible = true;
        String group;
        double speed = Double.NaN;
        double bearing = Double.NaN;
        String remarks = "";
        String iconUri;
        boolean allowDrag;
        final Map<String, Object> meta = new LinkedHashMap<>();
        boolean onMap = true;
        IMapObject proxy;
        /** If set, read() returns exactly this (serializer fixtures). */
        MapItemSerializer.Item fixed;
    }

    static
    {
        allowTestIcons();
    }

    /** Lets asset:// resolve the test resources (icons/rally.png) as the plugin's own, as the jar's entries are in TAKX. */
    static void allowTestIcons()
    {
        final java.net.URL u = FakeMapItemsHost.class.getClassLoader().getResource("icons/rally.png");
        final String root = u.toString().substring(0, u.toString().length() - "icons/rally.png".length());
        if (!MarkerIcons.pluginRoots.contains(root)) MarkerIcons.pluginRoots.add(root);
    }

    final List<State> items = new CopyOnWriteArrayList<>();
    /** If set, runs inside read() (to hold a serialization open while another thread acts). */
    volatile Runnable duringRead;
    /** If set, runs in isOnMap() after the answer is known (to hold a checked change open while another thread acts). */
    volatile Runnable afterIsOnMap;
    final List<ItemListener> itemListeners = new CopyOnWriteArrayList<>();
    final List<SelectionListener> selectionListeners = new CopyOnWriteArrayList<>();
    final List<String> calls = new CopyOnWriteArrayList<>();
    /** If set, createMarker returns this (an existing object) without running the initializer. */
    volatile IMapObject createReturnsExisting;
    /** If set, runs inside createMarker before TAKX would build the object (another thread's create). */
    volatile Runnable duringCreate;
    volatile boolean globeAvailable = true;
    /** If set, runs once right after the next items() call (to land a change between a read hop and its task). */
    volatile Runnable afterItems;

    State add(String uid)
    {
        final State s = new State();
        s.uid = uid;
        s.proxy = proxy(s);
        items.add(s);
        return s;
    }

    State marker(String uid, double lat, double lng, String title)
    {
        final State s = add(uid);
        s.lat = lat;
        s.lng = lng;
        s.title = title;
        return s;
    }

    State shape(String uid)
    {
        final State s = add(uid);
        s.shape = true;
        s.type = "u-d-f";
        return s;
    }

    State state(String uid)
    {
        for (State s : items) if (s.uid.equals(uid)) return s;
        return null;
    }

    /** The object TAKX is building (inside createMarker, before it is registered). */
    private volatile State creating;

    State state(MapItem item)
    {
        final State c = creating;
        if (c != null && c.proxy == item) return c;
        for (State s : items) if (s.proxy == item) return s;
        throw new IllegalArgumentException("not a fake item: " + item);
    }

    /** Adds {@code s} as TAKX would (listeners told). */
    void appear(State s)
    {
        if (!items.contains(s)) items.add(s);
        for (ItemListener l : itemListeners) l.added(s.proxy);
    }

    /**
     * Items taken off the map: TAKX's object outlives its removal, so a listener still holding it can read it
     * ({@link #read}); every other call treats it as unknown.
     */
    final List<State> retired = new CopyOnWriteArrayList<>();

    /** Removes {@code s} as TAKX would (listeners told). */
    void disappear(State s)
    {
        s.onMap = false;
        if (!retired.contains(s)) retired.add(s);
        items.remove(s);
        for (ItemListener l : itemListeners) l.removed(s.proxy);
    }

    /** A property change TAKX would report. */
    void change(State s)
    {
        for (ItemListener l : itemListeners) l.changed(s.proxy);
    }

    private IMapObject proxy(State s)
    {
        return (IMapObject) Proxy.newProxyInstance(IMapObject.class.getClassLoader(), new Class<?>[] {IMapObject.class},
                (p, m, a) -> switch (m.getName())
                {
                    case "getUid" -> s.uid;
                    case "getCotType" -> s.type;
                    case "getTitle" -> s.title;
                    case "getMetaString" -> {
                        final Object v = s.meta.get(a[0]);
                        java.util.Objects.requireNonNull((String) a[1], "'param1' must not be null (as TAKX)");
                        if (v != null && !(v instanceof String))
                        {
                            // As TAKX's AttributeSet: a getter of the wrong type throws.
                            throw new IllegalArgumentException("Wrong type for '" + a[0] + "'; wanted String, got "
                                    + v.getClass().getSimpleName());
                        }
                        yield v != null ? v : a[1];
                    }
                    case "setMetaString" -> {
                        s.meta.put((String) a[0], a[1]);
                        yield null;
                    }
                    case "setMetaBoolean" -> {
                        s.meta.put((String) a[0], a[1]);
                        yield null;
                    }
                    case "setMetaDouble" -> {
                        s.meta.put((String) a[0], a[1]);
                        yield null;
                    }
                    case "hasMetaValue" -> s.meta.containsKey((String) a[0]);
                    case "setAllowDrag" -> {
                        s.allowDrag = (Boolean) a[0];
                        yield null;
                    }
                    case "toString" -> "Fake(" + s.uid + ")";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    // --- MapItemsHost

    @Override
    public List<MapItem> items()
    {
        final List<MapItem> out = new ArrayList<>();
        for (State s : items) out.add(s.proxy);
        final Runnable r = afterItems;
        if (r != null)
        {
            afterItems = null;
            r.run();
        }
        return out;
    }

    @Override
    public boolean isOnMap(MapItem item)
    {
        boolean on = false;
        for (State s : items)
        {
            if (s.proxy == item)
            {
                on = s.onMap;
                break;
            }
        }
        final Runnable r = afterIsOnMap;
        if (r != null) r.run();
        return on;
    }

    @Override
    public boolean isPointMarker(MapItem item)
    {
        return !state(item).shape;
    }

    @Override
    public MapItemSerializer.Item read(MapItem item)
    {
        State s = null;
        for (State r : retired) if (r.proxy == item && !items.contains(r)) s = r;
        if (s == null) s = state(item);
        final Runnable dr = duringRead;
        if (dr != null) dr.run();
        if (s.fixed != null) return s.fixed;
        final MapItemSerializer.Item i = new MapItemSerializer.Item();
        i.uid = s.uid;
        i.type = s.type;
        i.title = s.title;
        i.point = !s.shape;
        i.lat = s.lat;
        i.lng = s.lng;
        i.alt = s.alt;
        i.visible = s.visible;
        i.group = s.group;
        i.callsign = s.meta.get("callsign") instanceof String c ? c : "";
        i.team = s.meta.get("team") instanceof String t ? t : "";
        i.how = s.meta.get("how") instanceof String h ? h : "";
        i.remarks = s.remarks;
        i.speed = s.speed;
        i.bearing = s.bearing;
        i.editable = s.meta.get("editable") instanceof Boolean b ? b : s.allowDrag;
        i.movable = s.meta.get("movable") instanceof Boolean b ? b : s.allowDrag;
        i.iconUri = s.iconUri;
        return i;
    }

    @Override
    public IMapObject createMarker(MarkerSpec spec, Consumer<IMapObject> initializer)
    {
        calls.add("create " + spec.uid);
        final Runnable r = duringCreate;
        if (r != null) r.run();
        final IMapObject existing = createReturnsExisting;
        if (existing != null) return existing;
        final State s = new State();
        s.uid = spec.uid;
        s.lat = spec.lat;
        s.lng = spec.lng;
        s.title = spec.title;
        s.type = spec.type;
        s.group = "Markers";
        s.proxy = proxy(s);
        creating = s;
        try
        {
            initializer.accept(s.proxy);
        } finally
        {
            creating = null;
        }
        appear(s);
        return s.proxy;
    }

    @Override
    public void applyMarker(MapItem item, MarkerChange c)
    {
        final State s = state(item);
        calls.add("apply " + s.uid);
        if (c.title != null) s.title = c.title;
        if (c.type != null) s.type = c.type;
        if (c.lat != null && c.lng != null)
        {
            s.lat = c.lat;
            s.lng = c.lng;
        }
        if (c.icon != null) s.iconUri = c.icon.toString();
    }

    @Override
    public void setIcon(MapItem item, URI icon)
    {
        final State s = state(item);
        calls.add("icon " + s.uid);
        s.iconUri = icon.toString();
    }

    @Override
    public void delete(MapItem item)
    {
        final State s = state(item);
        calls.add("delete " + s.uid);
        disappear(s);
    }

    @Override
    public void setMeta(MapItem item, String key, Object value)
    {
        final State s = state(item);
        calls.add("meta " + s.uid + " " + key);
        s.meta.put(key, value);
        if ("remarks".equals(key) && value instanceof String r) s.remarks = r;
    }

    @Override
    public String metaText(MapItem item, String key)
    {
        final Object v = state(item).meta.get(key);
        return MapItemsMeta.text(v == null ? null : v.getClass(), typedMeta(v), key);
    }

    /** A MapItem whose typed getters return {@code v}, for {@link MapItemsMeta#text(Class, MapItem, String)}. */
    private static MapItem typedMeta(Object v)
    {
        return (MapItem) Proxy.newProxyInstance(MapItem.class.getClassLoader(), new Class<?>[] {MapItem.class},
                (p, m, a) -> switch (m.getName())
                {
                    case "getMetaString", "getMetaDouble", "getMetaInteger", "getMetaLong", "getMetaBoolean" -> v;
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    @Override
    public void listen(ItemListener l)
    {
        calls.add("listen");
        itemListeners.add(l);
    }

    @Override
    public void unlisten(ItemListener l)
    {
        calls.add("unlisten");
        itemListeners.remove(l);
    }

    @Override
    public boolean listenSelection(SelectionListener l)
    {
        if (!globeAvailable) return false;
        calls.add("listenSelection");
        selectionListeners.add(l);
        return true;
    }

    @Override
    public void unlistenSelection(SelectionListener l)
    {
        calls.add("unlistenSelection");
        selectionListeners.remove(l);
    }

    @Override
    public void touch(MapItem item)
    {
        for (ItemListener l : itemListeners) l.changed(item);
    }
}
