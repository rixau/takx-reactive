package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;
import gov.takx.api.mapobject.IMapObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Markers: create, update, remove (the plugin's own, BHV-TX-11), icons: the implementation behind {@link MarkersBridge} (spec/contract/markers.yaml), owned by #46.
 * WebKit calls it on the JavaFX thread through the interface's default methods. It reaches TAKX and the page only
 * through {@link BridgeContext}: {@code ctx.calls} for reads and writes, {@code ctx.services} for TAKX services,
 * {@code ctx.events} and {@code ctx.refcountedStream}/{@code subscribedStream} for events, {@link Ownership}
 * for the owner tag.
 * <ul>
 * <li>{@code addMarker} validates on the JavaFX thread, answers the uid at once and creates on the EDT
 * ({@link BridgeCalls#create}). A caller's uid already on the map is refused with a read hop; the create task checks
 * again and creates and stamps nothing if the uid appeared meanwhile. The owner tag is stamped in TAKX's
 * initializer, which runs only for a new object ({@link Ownership.StampingInitializer}); a create whose initializer
 * didn't run is refused. Never adopts.</li>
 * <li>{@code updateMarker}/{@code setMarkerIcon} act on any point marker; {@code removeMarker} only on one carrying
 * this plugin's tag, re-checked in the removal task ({@link BridgeCalls#guardedWrite}).</li>
 * <li>Markers created through this panel are removed when it is destroyed, each only if it still carries the tag
 * (BHV-TX-10).</li>
 * <li>Icons: {@link MarkerIcons}. {@code iconColor} is accepted and ignored (TAKX 5.8 has no tint, BHV-MI-09).</li>
 * </ul>
 */
final class MarkersDomain
{
    /**
     * {@code bridge.ts} methods and events of this domain not implemented yet. #46 empties it; ContractTest fails
     * on a method or event that is neither implemented nor listed, and on a listed one that is implemented.
     */
    static final Pending PENDING = Pending.NONE;
    /** Events this domain emits (a name moves here from {@link #PENDING}). */
    static final List<String> EVENTS = List.of();

    static final String DEFAULT_TITLE = "Marker";
    static final String DEFAULT_TYPE = "a-u-G";
    /** {@code how} of a bridge-created marker (BHV-MI-04). */
    static final String HOW = "h-g-i-g-o";

    private final BridgeContext ctx;
    /** Uids created through this panel and not removed through it: what destroy() removes (BHV-TX-10). EDT only. */
    private final Set<String> createdHere = new LinkedHashSet<>();

    MarkersDomain(BridgeContext ctx)
    {
        this.ctx = ctx;
        ctx.onDestroyed(new RemoveCreated(this));
    }

    private MapItemsHost host()
    {
        return MapItemsHost.of(ctx);
    }

    // --- addMarker

    String addMarker(String optionsJson)
    {
        return ctx.calls.create("addMarker", ctx.pendingCreates, () -> {
            final Map<String, Object> o = JsonArgs.object(optionsJson);
            final double lat = JsonArgs.latitude(JsonArgs.requiredNumber(o, "lat"));
            final double lng = JsonArgs.longitude(JsonArgs.requiredNumber(o, "lng"));
            final String title = JsonArgs.string(o, "title", DEFAULT_TITLE);
            final String type = nonEmptyOr(JsonArgs.string(o, "type", null), DEFAULT_TYPE);
            final String given = JsonArgs.string(o, "uid", null);
            final String iconUri = JsonArgs.string(o, "iconUri", null);
            JsonArgs.number(o, "iconColor", null); // validated; no tint in TAKX 5.8 (BHV-MI-09)
            JsonArgs.string(o, "group", null); // validated; TAKX's group comes from the type (BHV-MI-02)
            final java.net.URI icon = iconUri == null ? null : MarkerIcons.resolve(iconUri);
            if (iconUri != null && icon == null)
            {
                TakxBridge.log.info("[takx-reactive] addMarker: icon {} can't be loaded; TAKX's icon for the type is used", iconUri);
            }
            final String uid;
            if (given == null || given.isEmpty())
            {
                uid = UUID.randomUUID().toString();
            } else
            {
                uid = given;
                // BHV-MI-01: a uid already on the map is refused. A pending create of it is refused by create().
                if (!ctx.pendingCreates.contains(uid))
                {
                    final Boolean taken = ctx.calls.read("addMarker", () -> host().byUid(uid) != null, Boolean.TRUE);
                    if (taken) throw new BridgeCalls.InvalidInput("uid " + uid + " is already on the map");
                }
            }
            return new BridgeCalls.Create(uid, new CreateMarker(this,
                    new MapItemsHost.MarkerSpec(uid, lat, lng, title, type), icon));
        });
    }

    /** The EDT side of addMarker. A named class (Jandex). */
    static final class CreateMarker implements BridgeCalls.EdtCreate
    {
        private final MarkersDomain d;
        private final MapItemsHost.MarkerSpec spec;
        private final java.net.URI icon;

        CreateMarker(MarkersDomain d, MapItemsHost.MarkerSpec spec, java.net.URI icon)
        {
            this.d = d;
            this.spec = spec;
            this.icon = icon;
        }

        @Override
        public boolean create()
        {
            final MapItemsHost host = d.host();
            final String owner = d.ctx.owner();
            if (owner == null || d.ctx.isDestroyed()) return false;
            // Check again in the creating task (BHV-TX-11): if the uid appeared, create and stamp nothing.
            if (host.byUid(spec.uid) != null)
            {
                TakxBridge.log.info("[takx-reactive] addMarker: {} appeared on the map before the create ran; nothing created", spec.uid);
                return false;
            }
            final Ownership.StampingInitializer stamp = new Ownership.StampingInitializer(owner, new SetUp(host, icon));
            final IMapObject made = host.createMarker(spec, stamp);
            if (!stamp.createdNew(made))
            {
                TakxBridge.log.info("[takx-reactive] addMarker: TAKX returned an existing object for {}; refused, nothing stamped", spec.uid);
                return false;
            }
            d.createdHere.add(spec.uid);
            return true;
        }
    }

    /** What the initializer sets on the new marker before TAKX registers it (BHV-MI-04). A named class (Jandex). */
    static final class SetUp implements Consumer<IMapObject>
    {
        private final MapItemsHost host;
        private final java.net.URI icon;

        SetUp(MapItemsHost host, java.net.URI icon)
        {
            this.host = host;
            this.icon = icon;
        }

        @Override
        public void accept(IMapObject o)
        {
            o.setMetaString("how", HOW);
            o.setMetaBoolean("editable", true);
            o.setMetaBoolean("movable", true);
            o.setAllowDrag(true);
            if (icon != null) host.setIcon(o, icon);
        }
    }

    // --- updateMarker, setMarkerIcon

    String updateMarker(String uid, String optionsJson)
    {
        final MapItemsHost.MarkerChange change = new MapItemsHost.MarkerChange();
        return ctx.calls.guardedWrite("updateMarker", ctx.pendingCreates, uid, () -> {
            JsonArgs.nonEmpty("uid", uid);
            final Map<String, Object> o = JsonArgs.object(optionsJson);
            change.title = JsonArgs.string(o, "title", null);
            change.type = JsonArgs.string(o, "type", null);
            final Double lat = JsonArgs.number(o, "lat", null);
            final Double lng = JsonArgs.number(o, "lng", null);
            if (lat != null && lng != null)
            {
                change.lat = JsonArgs.latitude(lat);
                change.lng = JsonArgs.longitude(lng);
            }
            final String iconUri = JsonArgs.string(o, "iconUri", null);
            JsonArgs.number(o, "iconColor", null);
            if (iconUri != null)
            {
                change.icon = MarkerIcons.resolve(iconUri);
                if (change.icon == null) throw new BridgeCalls.InvalidInput("icon " + iconUri + " can't be loaded");
            }
        }, () -> pointMarker(uid), m -> m != null, m -> {
            host().applyMarker(m, change);
            host().touch(m);
        });
    }

    String setMarkerIcon(String uid, String optionsJson)
    {
        final java.net.URI[] icon = new java.net.URI[1];
        return ctx.calls.guardedWrite("setMarkerIcon", ctx.pendingCreates, uid, () -> {
            JsonArgs.nonEmpty("uid", uid);
            final Map<String, Object> o = JsonArgs.object(optionsJson);
            final String iconUri = JsonArgs.string(o, "iconUri", null);
            JsonArgs.number(o, "iconColor", null); // no tint in TAKX 5.8 (BHV-MI-09)
            if (iconUri == null) throw new BridgeCalls.InvalidInput("missing iconUri");
            icon[0] = MarkerIcons.resolve(iconUri);
            if (icon[0] == null) throw new BridgeCalls.InvalidInput("icon " + iconUri + " can't be loaded");
        }, () -> pointMarker(uid), m -> m != null, m -> {
            host().setIcon(m, icon[0]);
            host().touch(m);
        });
    }

    /** The first point marker with {@code uid}, or null. EDT. */
    private MapItem pointMarker(String uid)
    {
        final MapItemsHost h = host();
        for (MapItem i : h.items()) if (uid.equals(i.getUid()) && h.isPointMarker(i)) return i;
        return null;
    }

    // --- removeMarker

    String removeMarker(String uid)
    {
        final String owner = ctx.owner();
        final Predicate<MapItem> ours = Ownership.ownedBy(owner);
        return ctx.calls.guardedWrite("removeMarker", ctx.pendingCreates, uid, () -> {
            JsonArgs.nonEmpty("uid", uid);
            if (owner == null) throw new BridgeCalls.InvalidInput("no panel yet");
        }, () -> ownedPointMarker(uid, owner), ours, m -> {
            host().delete(m);
            createdHere.remove(uid);
        });
    }

    /** The point marker with {@code uid} carrying {@code owner}'s tag, or null. EDT. */
    private MapItem ownedPointMarker(String uid, String owner)
    {
        final MapItemsHost h = host();
        for (MapItem i : h.items())
        {
            if (uid.equals(i.getUid()) && h.isPointMarker(i) && Ownership.isOwnedBy(i, owner)) return i;
        }
        return null;
    }

    /** destroy(): removes what this panel created, each only if it still carries the tag (BHV-TX-10). EDT. */
    void removeCreated()
    {
        final String owner = ctx.owner();
        if (owner == null || createdHere.isEmpty()) return;
        final MapItemsHost h = host();
        final List<String> uids = new ArrayList<>(createdHere);
        createdHere.clear();
        for (String uid : uids)
        {
            try
            {
                final MapItem m = ownedPointMarker(uid, owner);
                if (m != null) h.delete(m);
            } catch (RuntimeException e)
            {
                TakxBridge.log.warn("[takx-reactive] destroy: removing marker {} failed", uid, e);
            }
        }
    }

    /** Uids created through this panel (tests). EDT. */
    Set<String> createdHere()
    {
        return Set.copyOf(createdHere);
    }

    private static String nonEmptyOr(String s, String fallback)
    {
        return s == null || s.isEmpty() ? fallback : s;
    }

    /** The destroy hook. A named class (Jandex). */
    static final class RemoveCreated implements Runnable
    {
        private final MarkersDomain d;

        RemoveCreated(MarkersDomain d)
        {
            this.d = d;
        }

        @Override
        public void run()
        {
            d.removeCreated();
        }
    }
}
