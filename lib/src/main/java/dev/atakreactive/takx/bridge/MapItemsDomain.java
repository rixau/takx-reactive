package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import gov.tak.api.maps.MapItem;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Reading map items, the item stream, item metadata, selection and map clicks: the implementation behind {@link MapItemsBridge} (spec/contract/mapitems.yaml), owned by #46.
 * WebKit calls it on the JavaFX thread through the interface's default methods. It reaches TAKX and the page only
 * through {@link BridgeContext}: {@code ctx.calls} for reads and writes, {@code ctx.services} for TAKX services,
 * {@code ctx.events} and {@code ctx.refcountedStream}/{@code subscribedStream} for events, {@link Ownership}
 * for the owner tag.
 * <ul>
 * <li><b>Reads</b> ({@code getMapItemsSnapshot}, {@code getMapItem}, {@code getPluginMarkers},
 * {@code getItemMeta}) hop to the EDT and serialize there ({@link MapItemSerializer}). They queue behind earlier
 * writes, so {@code setItemMeta} then {@code getItemMeta} reads the new value (BHV-HI-26).</li>
 * <li><b>The item stream</b> ({@code mapItemsChanged}) is a refcounted {@link EventStream}: TAKX's add/remove
 * listener and a change listener per item attach on 0 → 1 and detach at 0, the count resets on page load, and a
 * flush while paused is dropped. Each change is serialized when seen; {@link MapItemsBatch} folds a batch per uid,
 * never emitting an update after a removal (BHV-MI-41). Change notifications for an item no longer on the map are
 * ignored (BHV-MI-25).</li>
 * <li><b>Metadata writes</b> are guarded writes on any item; reserved {@code takx-reactive.*} keys are refused
 * (BHV-TX-11); each write raises an update (BHV-MI-05).</li>
 * <li><b>itemSelected, mapClick, mapLongPress</b> come from the globe's select listener, attached on the EDT while
 * the page subscribes to any of them, and are sent only to a subscribed page ({@link EventSink#emitIfSubscribed}).</li>
 * </ul>
 */
final class MapItemsDomain
{
    /**
     * {@code bridge.ts} methods and events of this domain not implemented yet. #46 empties it; ContractTest fails
     * on a method or event that is neither implemented nor listed, and on a listed one that is implemented.
     */
    static final Pending PENDING = Pending.NONE;
    /** Events this domain emits (a name moves here from {@link #PENDING}). */
    static final List<String> EVENTS = List.of("mapItemsChanged", "itemSelected", "mapClick", "mapLongPress");

    static final String ITEMS_CHANGED = "mapItemsChanged";
    static final String ITEM_SELECTED = "itemSelected";
    static final String MAP_CLICK = "mapClick";
    static final String MAP_LONG_PRESS = "mapLongPress";

    private final BridgeContext ctx;
    final EventStream<MapItemsBatch.Change> stream;
    private final StreamRelay relay = new StreamRelay(this);
    private final SelectionRelay selection = new SelectionRelay(this);
    private boolean selectionAttached; // EDT
    /** Orders change capture against removals ({@link #itemChanged}). */
    private final Object changeLock = new Object();
    /** Tests only: runs inside {@link #itemChanged}'s lock, before anything is checked. */
    volatile Runnable inChangeLockForTest;

    MapItemsDomain(BridgeContext ctx)
    {
        this.ctx = ctx;
        this.stream = ctx.refcountedStream(ITEMS_CHANGED, BatchTiming.MAP_ITEMS, MapItemsBatch::serialize,
                new StreamHooks(this));
        final SelectionWanted wanted = new SelectionWanted(this);
        for (String e : List.of(ITEM_SELECTED, MAP_CLICK, MAP_LONG_PRESS)) ctx.events.onSubscription(e, wanted);
        ctx.onDestroyed(new DetachSelection(this));
    }

    private MapItemsHost host()
    {
        return MapItemsHost.of(ctx);
    }

    // --- reads

    String getMapItemsSnapshot()
    {
        return ctx.calls.read("getMapItemsSnapshot", () -> list(host().items()), "[]");
    }

    String getMapItem(String uid)
    {
        if (uid == null || uid.isEmpty()) return "null";
        return ctx.calls.read("getMapItem", () -> {
            final MapItemsHost h = host();
            final MapItem i = h.resolve(uid, ctx.owner(), null);
            return i == null ? "null" : MapItemSerializer.toJson(h.read(i));
        }, "null");
    }

    String getPluginMarkers()
    {
        final String owner = ctx.owner();
        if (owner == null) return "[]";
        return ctx.calls.read("getPluginMarkers", () -> {
            final MapItemsHost h = host();
            final List<MapItem> mine = new ArrayList<>();
            for (MapItem i : h.items()) if (h.isPointMarker(i) && Ownership.isOwnedBy(i, owner)) mine.add(i);
            return list(mine);
        }, "[]");
    }

    /** MapItemData[] of {@code items}; an item that fails to serialize is skipped (BHV-MI-14). EDT. */
    private String list(List<MapItem> items)
    {
        final MapItemsHost h = host();
        final List<Object> out = new ArrayList<>();
        for (MapItem i : items)
        {
            try
            {
                out.add(MapItemSerializer.toObj(h.read(i)));
            } catch (RuntimeException e)
            {
                TakxBridge.log.debug("[takx-reactive] map item {} skipped: {}", safeUid(i), e.toString());
            }
        }
        return Json.encode(out);
    }

    private static String safeUid(MapItem i)
    {
        try
        {
            return i.getUid();
        } catch (RuntimeException e)
        {
            return "?";
        }
    }

    // --- the item stream

    void startMapItemStream()
    {
        ctx.calls.run("startMapItemStream", stream::start);
    }

    void stopMapItemStream()
    {
        ctx.calls.run("stopMapItemStream", stream::stop);
    }

    /**
     * A change seen by TAKX's listeners: serialized now (BHV-MI-27) and added to the open batch. Any thread.
     * <p>
     * <b>Ordering (BHV-MI-41, across batches; #46 review round 1):</b> the on-map check, the serialization and the
     * append of an add or update, and the append of a removal, all happen under {@link #changeLock}. TAKX takes an item
     * off the manager before it notifies the removal, so an update either sees the item gone (and is dropped) or is
     * appended before the removal, whichever batch either lands in. Without the lock, an update that passed the check
     * could be appended after the removal's batch had flushed, alone in a later batch, and the SDK store would re-add
     * the removed item. Serializing under the lock only serializes TAKX's own notifications; nothing under it waits on
     * another thread.
     */
    void itemChanged(MapItemsBatch.Kind kind, MapItem item)
    {
        if (!stream.active()) return;
        final String uid = safeUid(item);
        if (uid == null || uid.equals("?")) return;
        synchronized (changeLock)
        {
            final Runnable hook = inChangeLockForTest;
            if (hook != null) hook.run();
            try
            {
                switch (kind)
                {
                    case REMOVED -> stream.add(MapItemsBatch.Change.removed(uid));
                    case ADDED -> stream.add(MapItemsBatch.Change.added(uid, MapItemSerializer.toObj(host().read(item))));
                    case UPDATED -> {
                        if (!host().isOnMap(item)) return; // BHV-MI-25: off the map, dropped at the source
                        stream.add(MapItemsBatch.Change.updated(uid, MapItemSerializer.toObj(host().read(item))));
                    }
                }
            } catch (RuntimeException e)
            {
                TakxBridge.log.debug("[takx-reactive] mapItemsChanged: {} {} skipped: {}", kind, uid, e.toString());
            }
        }
    }

    /** The stream's TAKX listeners (EDT). A named class (Jandex). */
    static final class StreamHooks implements EventStream.Hooks
    {
        private final MapItemsDomain d;

        StreamHooks(MapItemsDomain d)
        {
            this.d = d;
        }

        @Override
        public void attach()
        {
            d.host().listen(d.relay);
        }

        @Override
        public void detach()
        {
            d.host().unlisten(d.relay);
        }
    }

    /** TAKX's item notifications into the stream. A named class (Jandex). */
    static final class StreamRelay implements MapItemsHost.ItemListener
    {
        private final MapItemsDomain d;

        StreamRelay(MapItemsDomain d)
        {
            this.d = d;
        }

        @Override
        public void added(MapItem item)
        {
            d.itemChanged(MapItemsBatch.Kind.ADDED, item);
        }

        @Override
        public void removed(MapItem item)
        {
            d.itemChanged(MapItemsBatch.Kind.REMOVED, item);
        }

        @Override
        public void changed(MapItem item)
        {
            d.itemChanged(MapItemsBatch.Kind.UPDATED, item);
        }
    }

    // --- metadata

    String setItemMeta(String uid, String key, String value)
    {
        return metaWrite("setItemMeta", uid, key, value);
    }

    String setItemMetaDouble(String uid, String key, double value)
    {
        if (!Double.isFinite(value)) return "false";
        return metaWrite("setItemMetaDouble", uid, key, value);
    }

    String setItemMetaBool(String uid, String key, boolean value)
    {
        return metaWrite("setItemMetaBool", uid, key, value);
    }

    private String metaWrite(String method, String uid, String key, Object value)
    {
        return ctx.calls.guardedWrite(method, ctx.pendingCreates, uid, () -> {
            JsonArgs.nonEmpty("uid", uid);
            JsonArgs.nonEmpty("key", key);
            if (value == null) throw new BridgeCalls.InvalidInput("missing value");
            if (Ownership.isReservedKey(key)) throw new BridgeCalls.InvalidInput(key + " is reserved");
        }, () -> host().resolve(uid, ctx.owner(), null), i -> i != null, i -> {
            host().setMeta(i, key, value);
            host().touch(i);
        });
    }

    String getItemMeta(String uid, String key)
    {
        if (uid == null || uid.isEmpty() || key == null || key.isEmpty()) return "null";
        return ctx.calls.read("getItemMeta", () -> {
            final MapItemsHost h = host();
            final MapItem i = h.resolve(uid, ctx.owner(), null);
            if (i == null) return "null";
            final String v = h.metaText(i, key);
            return v == null ? "null" : v;
        }, "null");
    }

    // --- selection and clicks

    /** Whether the page listens for any selection event. Any thread. */
    boolean selectionWanted()
    {
        return ctx.events.attached() && !ctx.isDestroyed() && (ctx.events.isSubscribed(ITEM_SELECTED)
                || ctx.events.isSubscribed(MAP_CLICK) || ctx.events.isSubscribed(MAP_LONG_PRESS));
    }

    /** EDT: attaches or detaches the select listener to match {@link #selectionWanted} (idempotent). */
    void syncSelection()
    {
        final boolean want = selectionWanted();
        if (want == selectionAttached) return;
        if (want) selectionAttached = host().listenSelection(selection);
        else
        {
            host().unlistenSelection(selection);
            selectionAttached = false;
        }
    }

    /** Whether the select listener is attached (tests). EDT. */
    boolean selectionAttached()
    {
        return selectionAttached;
    }

    void selected(MapItem item)
    {
        ctx.events.emitIfSubscribed(ITEM_SELECTED, () -> MapItemSerializer.itemSelected(host().read(item)));
    }

    void click(String event, double lat, double lng)
    {
        final String json = MapItemSerializer.mapClick(lat, lng);
        if (json == null) return;
        ctx.events.emitIfSubscribed(event, () -> json);
    }

    /** A subscription to a selection event changed (JavaFX thread): re-sync on the EDT. A named class (Jandex). */
    static final class SelectionWanted implements Consumer<Boolean>
    {
        private final MapItemsDomain d;

        SelectionWanted(MapItemsDomain d)
        {
            this.d = d;
        }

        @Override
        public void accept(Boolean subscribed)
        {
            d.ctx.calls.queue("selection listener", d::syncSelection);
        }
    }

    /** The destroy hook (EDT). A named class (Jandex). */
    static final class DetachSelection implements Runnable
    {
        private final MapItemsDomain d;

        DetachSelection(MapItemsDomain d)
        {
            this.d = d;
        }

        @Override
        public void run()
        {
            d.syncSelection();
        }
    }

    /** The globe's events into the page. A named class (Jandex). */
    static final class SelectionRelay implements MapItemsHost.SelectionListener
    {
        private final MapItemsDomain d;

        SelectionRelay(MapItemsDomain d)
        {
            this.d = d;
        }

        @Override
        public void selected(MapItem item)
        {
            d.selected(item);
        }

        @Override
        public void click(double lat, double lng)
        {
            d.click(MAP_CLICK, lat, lng);
        }

        @Override
        public void longPress(double lat, double lng)
        {
            d.click(MAP_LONG_PRESS, lat, lng);
        }
    }
}
