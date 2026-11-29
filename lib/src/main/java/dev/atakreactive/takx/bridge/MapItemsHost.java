package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;
import gov.takx.api.mapobject.IMapObject;
import gov.takx.api.mapobject.IMapObjectManager;

import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;

/**
 * Everything the markers and map items domains (#46) do to TAKX's map, in one seam: TAKX's object model in a real
 * session ({@link MapItemsTakx}), a fake in JUnit (TAKX's concrete types, {@code GeoPoint} and {@code AttributeSet},
 * can't load outside TAKX). Items are TAKX's own {@link MapItem}s, so ownership ({@link Ownership}) reads the tag on
 * the real object. Every method is EDT-only, except where it says otherwise.
 * <p>
 * One host per bridge ({@link #of}), shared by {@link MarkersDomain} and {@link MapItemsDomain}, so a marker write
 * can raise the stream's explicit refresh ({@link #touch}, BHV-MI-05).
 */
interface MapItemsHost
{
    /** A new point marker: what {@code addMarker} creates. */
    final class MarkerSpec
    {
        final String uid;
        final double lat;
        final double lng;
        final String title;
        final String type;

        MarkerSpec(String uid, double lat, double lng, String title, String type)
        {
            this.uid = uid;
            this.lat = lat;
            this.lng = lng;
            this.title = title;
            this.type = type;
        }
    }

    /** A partial marker change (BHV-MI-07): null fields stay as they are. */
    final class MarkerChange
    {
        String title;
        String type;
        Double lat;
        Double lng;
        java.net.URI icon;
    }

    /** Map item changes, for the item stream. Called on the thread TAKX notifies on (usually the EDT). */
    interface ItemListener
    {
        void added(MapItem item);

        void removed(MapItem item);

        void changed(MapItem item);
    }

    /** The globe's selection and clicks. Called on the EDT. */
    interface SelectionListener
    {
        /** The user (or TAKX) selected {@code item}. */
        void selected(MapItem item);

        /** A left click on the globe, not on a map item, at a WGS84 point. */
        void click(double lat, double lng);

        /** A right click on the globe, not on a map item (the desktop's long press). */
        void longPress(double lat, double lng);
    }

    /** Every map item (markers, tracks, shapes, the self marker), visible or not. */
    List<MapItem> items();

    /** The first item with {@code uid}, or null. */
    default MapItem byUid(String uid)
    {
        if (uid == null) return null;
        for (MapItem i : items()) if (uid.equals(i.getUid())) return i;
        return null;
    }

    /**
     * The item {@code uid} names, for reads and writes on an existing item. Uids aren't unique in TAKX (decision §2):
     * among the items with {@code uid} that pass {@code kind} (null: any), the one carrying {@code owner}'s tag if there
     * is one, so a plugin's write never lands on another object while its own exists; otherwise the first in TAKX's
     * order ({@link IMapObjectManager#getMapObjects()}, then the self marker). Null if none. EDT.
     */
    default MapItem resolve(String uid, String owner, java.util.function.Predicate<MapItem> kind)
    {
        if (uid == null) return null;
        MapItem first = null;
        for (MapItem i : items())
        {
            if (!uid.equals(i.getUid()) || (kind != null && !kind.test(i))) continue;
            if (owner != null && Ownership.isOwnedBy(i, owner)) return i;
            if (first == null) first = i;
        }
        return first;
    }

    /** Whether {@code item} is still on the map (not deleted). Any thread. */
    boolean isOnMap(MapItem item);

    /** Whether {@code item} is a point marker (a point item, not a shape): what updateMarker/setMarkerIcon/removeMarker act on. */
    boolean isPointMarker(MapItem item);

    /** What the serializer needs from {@code item}. EDT, or the thread TAKX notified on (BHV-MI-27). */
    MapItemSerializer.Item read(MapItem item);

    /**
     * Creates a new marker with TAKX's create call, passing {@code initializer} as the spec's initializer (which TAKX
     * runs only for a newly built object). Returns what the call returned (an existing object if TAKX found one), or
     * null if TAKX failed to create it.
     */
    IMapObject createMarker(MarkerSpec spec, Consumer<IMapObject> initializer);

    /** Applies {@code change} to a point marker. */
    void applyMarker(MapItem item, MarkerChange change);

    /** Sets {@code item}'s icon (initializer and setMarkerIcon). */
    void setIcon(MapItem item, java.net.URI icon);

    /** Deletes {@code item} from TAKX. */
    void delete(MapItem item);

    /** Writes metadata: {@code value} is a String, Double or Boolean. */
    void setMeta(MapItem item, String key, Object value);

    /** Metadata as text by its stored type (BHV-MI-17), or null when absent or of another type. */
    String metaText(MapItem item, String key);

    /** Starts telling {@code l} about adds, removes and changes of every item. */
    void listen(ItemListener l);

    void unlisten(ItemListener l);

    /** Starts telling {@code l} about selections and globe clicks. False if TAKX has no globe to listen on. */
    boolean listenSelection(SelectionListener l);

    void unlistenSelection(SelectionListener l);

    /** Raises an explicit change for {@code item} to the item listeners (BHV-MI-05). */
    void touch(MapItem item);

    // --- one per bridge

    /** Hosts per bridge context. Weak, so a destroyed bridge's host goes with it. */
    Map<BridgeContext, MapItemsHost> HOSTS = new WeakHashMap<>();

    /**
     * The bridge's host: a fake registered with the bridge's {@link TakxServices} (JUnit), otherwise TAKX's
     * ({@link MapItemsTakx}). Created once per bridge. EDT.
     */
    static MapItemsHost of(BridgeContext ctx)
    {
        synchronized (HOSTS)
        {
            MapItemsHost h = HOSTS.get(ctx);
            if (h == null)
            {
                try
                {
                    h = ctx.services.find(MapItemsHost.class).orElse(null);
                } catch (TakxServices.Unavailable e)
                {
                    h = null; // CDI has no such bean: TAKX's own
                }
                if (h == null) h = new MapItemsTakx(ctx.services);
                HOSTS.put(ctx, h);
            }
            return h;
        }
    }
}
