package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;
import gov.takx.api.mapobject.IMapObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * CoT send and receive: the implementation behind {@link CotBridge} (spec/contract/cot.yaml), owned by #49
 * (docs/decisions/49-cot-send-receive.md). WebKit calls it on the JavaFX thread through the interface's default
 * methods. TAKX is reached through {@link CotHost} ({@link CotTakx} in TAKX) and the map through {@link MapItemsHost}.
 * <ul>
 * <li><b>{@code sendCot}</b> (BHV-CO-07/08, BHV-TX-11): on the JavaFX thread the event, then {@code stale}, then
 * {@code dispatch} are checked ({@link CotJson}), and internal CoT must be an atom type ({@code a-…}); then one read
 * hop builds TAKX's event at the host's time and, for {@code internal}/{@code both}, checks the uid: every item with it
 * must carry this plugin's owner tag, else {@code 'uid not owned: <uid>'}. The answer is then {@code 'true'} and one
 * EDT task ({@link Dispatch}) checks the ownership again and, in that task, creates the track for a new uid (keyed by
 * the uid, stamped and filled in TAKX's initializer) or applies the event to the point marker carrying this plugin's
 * tag, and sends to the network ({@code external}, {@code both}). If the re-check or the create fails, nothing is
 * sent, the network part included. TAKX's asynchronous import ({@code ICotEventReceiver}) is never used: it would
 * apply the event later to whatever item holds the uid then (#67 review round 1).</li>
 * <li><b>{@code sendCotToContacts}</b> (BHV-CO-09): network only, addressed; no ownership check.</li>
 * <li><b>{@code cotReceived}</b>: a refcounted stream ({@link BatchTiming#COT}) fed by TAKX's commo CoT listener,
 * coalesced by uid at flush ({@link CotJson#batch}); page loads, pausing and destroy follow #44's stream rules.</li>
 * </ul>
 */
final class CotDomain
{
    /** Every method and event is implemented. */
    static final Pending PENDING = Pending.NONE;
    /** Events this domain emits. */
    static final List<String> EVENTS = List.of(Receiver.EVENT);

    /** What the page gets when nothing else applies (TAKX has no CoT service, or a read hop failed). */
    static final String NOT_AVAILABLE = "CoT sending not available";
    static final String INVALID_CONTACTS = "invalid contact uids";

    /** A dispatch target (TY-CotDispatchTarget). */
    static final class Target
    {
        final boolean external;
        final boolean internal;

        private Target(boolean external, boolean internal)
        {
            this.external = external;
            this.internal = internal;
        }

        static Target of(String dispatch)
        {
            if ("external".equals(dispatch)) return new Target(true, false);
            if ("internal".equals(dispatch)) return new Target(false, true);
            if ("both".equals(dispatch)) return new Target(true, true);
            throw new CotJson.Refused("invalid dispatch target: " + dispatch);
        }
    }

    private final BridgeContext ctx;
    private final Receiver receiver;

    CotDomain(BridgeContext ctx)
    {
        this.ctx = ctx;
        this.receiver = new Receiver(this);
    }

    private CotHost host()
    {
        return CotHost.of(ctx);
    }

    private MapItemsHost map()
    {
        return MapItemsHost.of(ctx);
    }

    /**
     * Whether TAKX imports CoT of {@code type} as a marker the bridge can create and own: atoms ({@code a-…}), except
     * the ones TAKX's importer filters out ({@code CotImporterManager}: {@code a-u-X}, {@code a-f-G-E-S-rad…}).
     */
    static boolean ownableType(String type)
    {
        return type.startsWith("a-") && !type.equals("a-u-X") && !type.startsWith("a-f-G-E-S-rad");
    }

    // --- sendCot

    String sendCot(String cotJson, String dispatch)
    {
        return ctx.calls.write("sendCot", NOT_AVAILABLE, () -> {
            final CotJson.Out out;
            final Target target;
            try
            {
                final Map<String, Object> o = CotJson.parse(cotJson);
                out = CotJson.outbound(o);
                out.staleSeconds = CotJson.staleSeconds(o);
                target = Target.of(dispatch);
                if (target.internal && !ownableType(out.type))
                {
                    throw CotJson.Refused.invalidEvent("only atom types (a-…) can be sent internally, not " + out.type);
                }
            } catch (CotJson.Refused r)
            {
                return BridgeCalls.Write.refused(r.result);
            }
            final String owner = ctx.owner();
            if (target.internal && owner == null) return BridgeCalls.Write.refused(NOT_AVAILABLE);
            final Prepared p = ctx.calls.read("sendCot", () -> prepare(out, target, owner), Prepared.UNAVAILABLE);
            if (p.result != null) return BridgeCalls.Write.refused(p.result);
            return BridgeCalls.Write.accepted(new Dispatch(this, out, target, owner, p.event));
        });
    }

    /** The read hop's answer: an error string, or TAKX's event. */
    static final class Prepared
    {
        static final Prepared UNAVAILABLE = new Prepared(NOT_AVAILABLE, null);

        final String result;
        final Object event;

        Prepared(String result, Object event)
        {
            this.result = result;
            this.event = event;
        }
    }

    /** EDT: builds TAKX's event and checks what the page can't see from the JavaFX thread (BHV-CO-08's order). */
    private Prepared prepare(CotJson.Out out, Target target, String owner)
    {
        final CotHost h = host();
        final Object event = h.event(CotJson.xml(out, h.nowMs()));
        if (event == null) return new Prepared("invalid CoT event: TAKX refused it", null);
        if (target.internal)
        {
            if (!h.keepsUid(out.uid))
            {
                return new Prepared("invalid CoT event: uid " + out.uid + " has characters TAKX removes from a local uid", null);
            }
            if (!ownable(out.uid, owner)) return new Prepared("uid not owned: " + out.uid, null);
            final List<MapItem> existing = itemsWith(out.uid);
            if (!existing.isEmpty() && pointMarker(existing) == null)
            {
                return new Prepared("invalid CoT event: uid " + out.uid + " is not a point item", null);
            }
        }
        if (!h.available(target.external, target.internal)) return Prepared.UNAVAILABLE;
        return new Prepared(null, event);
    }

    /** Whether every item with {@code uid} carries {@code owner}'s tag (true when there is none). EDT. */
    private boolean ownable(String uid, String owner)
    {
        for (MapItem i : itemsWith(uid)) if (!Ownership.isOwnedBy(i, owner)) return false;
        return true;
    }

    /** The first point marker among {@code items}, or null. EDT. */
    private MapItem pointMarker(List<MapItem> items)
    {
        final MapItemsHost m = map();
        for (MapItem i : items) if (m.isPointMarker(i)) return i;
        return null;
    }

    private List<MapItem> itemsWith(String uid)
    {
        final List<MapItem> out = new ArrayList<>();
        for (MapItem i : map().items()) if (uid.equals(i.getUid())) out.add(i);
        return out;
    }

    /**
     * sendCot's EDT task: check, create and stamp, send, all in this task (BHV-TX-11). A named class (Jandex).
     */
    static final class Dispatch implements BridgeCalls.EdtTask
    {
        private final CotDomain d;
        private final CotJson.Out out;
        private final Target target;
        private final String owner;
        private final Object event;

        Dispatch(CotDomain d, CotJson.Out out, Target target, String owner, Object event)
        {
            this.d = d;
            this.out = out;
            this.target = target;
            this.owner = owner;
            this.event = event;
        }

        @Override
        public void run()
        {
            final CotHost h = d.host();
            MapItem track = null;
            if (target.internal)
            {
                final List<MapItem> existing = d.itemsWith(out.uid);
                for (MapItem i : existing)
                {
                    if (!Ownership.isOwnedBy(i, owner))
                    {
                        TakxBridge.log.info("[takx-reactive] sendCot: {} is no longer this plugin's; nothing sent", out.uid);
                        return;
                    }
                }
                if (existing.isEmpty())
                {
                    // The new track is built, stamped and given the event's fields inside TAKX's create call.
                    if (!createTrack(h)) return;
                } else
                {
                    track = d.pointMarker(existing);
                    if (track == null)
                    {
                        TakxBridge.log.info("[takx-reactive] sendCot: {} is not a point item; nothing sent", out.uid);
                        return;
                    }
                }
            }
            if (target.external) h.broadcast(event);
            // A re-send: applied here, to the object that carries this plugin's tag now (BHV-TX-11), never through
            // TAKX's asynchronous import, which would update whatever holds the uid when it runs (#67 review round 1).
            if (track != null) h.apply(track, out, event);
        }

        /** Creates and stamps the new track; false (nothing sent) if TAKX returned an object it already had. */
        private boolean createTrack(CotHost h)
        {
            final Ownership.StampingInitializer stamp = new Ownership.StampingInitializer(owner, new SetUp(h, out, event));
            final IMapObject made = h.createTrack(out, event, stamp);
            if (stamp.createdNew(made)) return true;
            TakxBridge.log.info("[takx-reactive] sendCot: TAKX returned an existing object for {}; refused, nothing sent", out.uid);
            return false;
        }
    }

    /** A new track's initial properties and the event's fields, before TAKX registers it. A named class (Jandex). */
    static final class SetUp implements Consumer<IMapObject>
    {
        private final CotHost host;
        private final CotJson.Out out;
        private final Object event;

        SetUp(CotHost host, CotJson.Out out, Object event)
        {
            this.host = host;
            this.out = out;
            this.event = event;
        }

        @Override
        public void accept(IMapObject o)
        {
            host.initialize(o, out.how);
            host.apply(o, out, event);
        }
    }

    // --- sendCotToContacts

    String sendCotToContacts(String cotJson, String contactUidsJson)
    {
        return ctx.calls.write("sendCotToContacts", NOT_AVAILABLE, () -> {
            final CotJson.Out out;
            final List<String> uids;
            try
            {
                final Map<String, Object> o = CotJson.parse(cotJson);
                out = CotJson.outbound(o);
                out.staleSeconds = CotJson.staleSeconds(o);
                uids = contactUids(contactUidsJson);
            } catch (CotJson.Refused r)
            {
                return BridgeCalls.Write.refused(r.result);
            }
            final Prepared p = ctx.calls.read("sendCotToContacts", () -> prepare(out, new Target(true, false), null),
                    Prepared.UNAVAILABLE);
            if (p.result != null) return BridgeCalls.Write.refused(p.result);
            return BridgeCalls.Write.accepted(new SendToContacts(this, p.event, uids));
        });
    }

    /** A non-empty JSON array of non-empty strings, else {@code 'invalid contact uids'} (BHV-CO-09). */
    static List<String> contactUids(String json)
    {
        final List<Object> a;
        try
        {
            a = JsonArgs.array(json);
        } catch (BridgeCalls.InvalidInput e)
        {
            throw new CotJson.Refused(INVALID_CONTACTS);
        }
        if (a.isEmpty()) throw new CotJson.Refused(INVALID_CONTACTS);
        final List<String> out = new ArrayList<>(a.size());
        for (Object o : a)
        {
            if (!(o instanceof String s) || s.isEmpty()) throw new CotJson.Refused(INVALID_CONTACTS);
            out.add(s);
        }
        return List.copyOf(out);
    }

    /** sendCotToContacts' EDT task. A named class (Jandex). */
    static final class SendToContacts implements BridgeCalls.EdtTask
    {
        private final CotDomain d;
        private final Object event;
        private final List<String> uids;

        SendToContacts(CotDomain d, Object event, List<String> uids)
        {
            this.d = d;
            this.event = event;
            this.uids = uids;
        }

        @Override
        public void run()
        {
            d.host().sendTo(event, uids);
        }
    }

    // --- the stream

    void startCotStream()
    {
        ctx.calls.run("startCotStream", receiver.stream::start);
    }

    void stopCotStream()
    {
        ctx.calls.run("stopCotStream", receiver.stream::stop);
    }

    /** The {@code cotReceived} stream (tests). */
    EventStream<CotJson.In> stream()
    {
        return receiver.stream;
    }

    /**
     * The {@code cotReceived} stream and its TAKX listener (BHV-CO-02..05, -29, -30). TAKX's commo listener is attached
     * on the EDT while the page's count is above 0; each received event is read when it arrives and appended; a flush
     * coalesces by uid ({@link CotJson#batch}). A named class (Jandex).
     */
    static final class Receiver implements EventStream.Hooks, EventStream.Serializer<CotJson.In>, CotHost.Listener
    {
        static final String EVENT = "cotReceived";

        private final CotDomain d;
        final EventStream<CotJson.In> stream;

        Receiver(CotDomain d)
        {
            this.d = d;
            this.stream = d.ctx.refcountedStream(EVENT, BatchTiming.COT, this, this);
        }

        @Override
        public void attach()
        {
            d.host().listen(this);
        }

        @Override
        public void detach()
        {
            d.host().unlisten(this);
        }

        @Override
        public void received(CotJson.In event)
        {
            if (CotJson.receivable(event)) stream.add(event);
        }

        @Override
        public String toJson(List<CotJson.In> batch)
        {
            return CotJson.batch(batch);
        }
    }
}
