package dev.atakreactive.takx.bridge;

import gov.takx.api.mapobject.IMapObject;

import java.util.Collection;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;

/**
 * Everything the CoT domain (#49) does to TAKX, in one seam: TAKX's CoT services in a real session ({@link CotTakx}),
 * a fake in JUnit (TAKX's {@code CotEvent} needs TAKX's XML stack). Items on the map, and the owner tag on them, are
 * read through {@link MapItemsHost} (#46), so ownership is checked on TAKX's real objects. Every method is EDT-only,
 * except where it says otherwise. Internal CoT is applied by the bridge itself ({@link #apply}), never through
 * TAKX's asynchronous import. Events are opaque here: whatever {@link #event} returned (a TAKX
 * {@code CotEvent}).
 */
interface CotHost
{
    /** A received event, read into {@link CotJson.In}. Called on the thread TAKX received it on. */
    interface Listener
    {
        void received(CotJson.In event);
    }

    /** TAKX's clock (CoT's coordinated time), epoch ms. Any thread. */
    long nowMs();

    /** Whether TAKX's services for this dispatch are there (the network sender, the local importer). */
    boolean available(boolean external, boolean internal);

    /** TAKX's event for the CoT {@code xml}, or null if TAKX finds it invalid. */
    Object event(String xml);

    /**
     * Whether TAKX's local CoT processing keeps {@code uid} as it is. TAKX strips characters it can't use in a file name
     * from a received uid ({@code CotEventReceiver}), so an event with such a uid would be applied to another uid.
     */
    boolean keepsUid(String uid);

    /**
     * Creates the track for a new uid with TAKX's create call, keyed by the uid (so a second create of the uid returns
     * the first object), passing {@code initializer} as the spec's initializer (run only for a newly built object).
     * Returns what the call returned (an existing object if TAKX found one under the key), or null if TAKX failed.
     */
    IMapObject createTrack(CotJson.Out out, Object event, Consumer<IMapObject> initializer);

    /** A new track's initial properties, inside TAKX's initializer: TAKX's own for a CoT marker. */
    void initialize(IMapObject track, String how);

    /** Sends {@code event} to TAKX's network outputs. */
    void broadcast(Object event);

    /** Sends {@code event} to the contacts {@code uids} only. */
    void sendTo(Object event, Collection<String> uids);

    /**
     * Applies an outbound event to {@code track}, a point item, as TAKX's CoT marker importer would ({@code
     * MarkerImporter}, {@code ContactDetailHandler}): position, CoT type, how, callsign and title, team and role, stale
     * duration ({@link CotJson#groupMeta}), and {@code event} as the item's latest CoT event (what TAKX's "Last
     * Report" shows). On the calling (EDT) thread, at once; also inside the create initializer for a new track.
     */
    void apply(gov.tak.api.maps.MapItem track, CotJson.Out out, Object event);

    /** Starts telling {@code l} about CoT TAKX receives from the network. */
    void listen(Listener l);

    void unlisten(Listener l);

    // --- one per bridge

    /** Hosts per bridge context. Weak, so a destroyed bridge's host goes with it. */
    Map<BridgeContext, CotHost> HOSTS = new WeakHashMap<>();

    /** The bridge's host: a fake registered with the bridge's {@link TakxServices} (JUnit), else TAKX's. EDT. */
    static CotHost of(BridgeContext ctx)
    {
        synchronized (HOSTS)
        {
            CotHost h = HOSTS.get(ctx);
            if (h == null)
            {
                try
                {
                    h = ctx.services.find(CotHost.class).orElse(null);
                } catch (TakxServices.Unavailable e)
                {
                    h = null; // CDI has no such bean: TAKX's own
                }
                if (h == null) h = new CotTakx(ctx.services);
                HOSTS.put(ctx, h);
            }
            return h;
        }
    }
}
