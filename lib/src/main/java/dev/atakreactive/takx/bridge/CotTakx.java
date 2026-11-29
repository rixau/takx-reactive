package dev.atakreactive.takx.bridge;

import gov.tak.api.comms.commo.ICommonCommoManager;
import gov.tak.api.comms.commo.ICotEventListener;
import gov.tak.api.comms.commo.ICotEventSender;
import gov.tak.api.cot.CoordinatedTime;
import gov.tak.api.cot.detail.GroupDetailHandler;
import gov.tak.api.cot.event.CotAttribute;
import gov.tak.api.cot.event.CotDetail;
import gov.tak.api.cot.event.CotEvent;
import gov.tak.api.cot.importer.ImportResult;
import gov.tak.api.engine.map.coords.IGeoPoint;
import gov.tak.api.maps.MapItem;
import gov.tak.api.maps.PointMapItem;
import gov.tak.api.maps.coords.GeoPoint;
import gov.takx.api.mapobject.IMapObject;
import gov.takx.api.mapobject.IMapObjectManager;
import gov.takx.api.mapobject.IMarkerMapObject;
import gov.takx.api.mapobject.MapObjectOptions;
import gov.takx.api.mapobject.MapObjectSpec;
import gov.takx.commons.file.FileUtils;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * {@link CotHost} on TAKX 5.8 (docs/decisions/49-cot-send-receive.md; facts from {@code javap}/{@code cfr} on TAKX's
 * {@code platform}/{@code client} jars):
 * <ul>
 * <li><b>Network:</b> {@code ICotEventSender.broadcastEvent} (TAKX's {@code CotEventSender}: {@code
 * ICommonCommoManager.broadcastCoT}) and {@code sendEvent(event, contactUids)} (addressed; unknown contacts are
 * skipped and logged by TAKX).</li>
 * <li><b>Internal CoT</b> is applied by the bridge, on the EDT, never handed to TAKX's {@code ICotEventReceiver}:
 * that entry only queues the event, and TAKX's importer later updates whatever {@code Marker} holds the uid, with no
 * owner check (#67 review round 1). A new track is built with {@code getOrCreateMapObject} using TAKX's CoT marker
 * family and type ({@code gov.tak.cot/Marker}, as TAKX's {@code MarkerImporter}), the <b>uid as the unit id</b> (so the
 * manager key is {@code gov.tak.cot/Marker/<uid>} and a second create of the uid returns the first object), TAKX's
 * transient marker options, and its initial CoT marker properties and the event's fields set in the initializer. A
 * re-send sets the same fields on the owned object ({@link #apply}), as {@code MarkerImporter} and
 * {@code ContactDetailHandler} do.</li>
 * <li><b>Receiving:</b> an {@link ICotEventListener} on {@code ICommonCommoManager}, which TAKX calls on commo's
 * thread for every valid event.</li>
 * </ul>
 * Only loaded inside TAKX: its types need TAKX's runtime.
 */
final class CotTakx implements CotHost
{
    private final TakxServices services;
    private final Map<Listener, Relay> relays = new ConcurrentHashMap<>();

    CotTakx(TakxServices services)
    {
        this.services = services;
    }

    @Override
    public long nowMs()
    {
        return CoordinatedTime.currentTimeMillis();
    }

    @Override
    public boolean available(boolean external, boolean internal)
    {
        if (external && services.find(ICotEventSender.class).isEmpty()) return false;
        return !internal || services.find(IMapObjectManager.class).isPresent();
    }

    @Override
    public Object event(String xml)
    {
        final CotEvent e = CotEvent.parse(xml);
        return e != null && e.isValid() ? e : null;
    }

    @Override
    public boolean keepsUid(String uid)
    {
        return uid.equals(FileUtils.sanitizeForFilename(uid));
    }

    @Override
    public IMapObject createTrack(CotJson.Out out, Object event, Consumer<IMapObject> initializer)
    {
        final String callsign = out.callsign();
        final MapObjectSpec spec = MapObjectSpec.builder(IMarkerMapObject.MARKER_FAMILY, IMarkerMapObject.MARKER_TYPE, out.uid)
                .uid(out.uid)
                .cotType(out.type)
                .cotEvent((CotEvent) event)
                .mapObjectOptions(MapObjectOptions.TRANSIENT_MARKER_OPTIONS)
                .geoPoint(new GeoPoint(out.lat, out.lng))
                .name(callsign != null && !callsign.isEmpty() ? callsign : out.uid)
                .initializer(initializer)
                .build();
        try
        {
            return services.get(IMapObjectManager.class).getOrCreateMapObject(spec);
        } catch (RuntimeException e)
        {
            TakxBridge.log.warn("[takx-reactive] sendCot: TAKX failed to create the track {}", out.uid, e);
            return null;
        }
    }

    @Override
    public void broadcast(Object event)
    {
        services.get(ICotEventSender.class).broadcastEvent((CotEvent) event);
    }

    @Override
    public void sendTo(Object event, Collection<String> uids)
    {
        services.get(ICotEventSender.class).sendEvent((CotEvent) event, uids);
    }

    @Override
    public void apply(MapItem track, CotJson.Out out, Object event)
    {
        final PointMapItem p = (PointMapItem) track;
        // As MarkerImporter: "importing" holds TAKX's icon adapter (MarkerIconAdapter.adaptIfNotImporting) until every
        // field is set; adapting on a half-applied __group (a team before its role) throws in TAKX's RolesManager.
        p.setMetaBoolean("importing", true);
        try
        {
            p.setPoint(new GeoPoint(out.lat, out.lng, out.alt));
            if (!out.type.equals(p.getCotType())) p.setCotType(out.type);
            p.setMetaString("how", out.how);
            final String callsign = out.callsign();
            if (callsign != null && !callsign.isEmpty())
            {
                p.setTitle(callsign);
                p.setMetaString("callsign", callsign);
            }
            // As TAKX's import: the kernel's GroupDetailHandler with __group, MarkerImporter's clearing without it.
            for (Map.Entry<String, Object> e : CotJson.groupMeta(out, GroupDetailHandler::ensureValidGroup).entrySet())
            {
                if (e.getValue() == null) p.getAttributeSet().removeAttribute(e.getKey());
                else if (e.getValue() instanceof Boolean b) p.setMetaBoolean(e.getKey(), b);
                else p.setMetaString(e.getKey(), (String) e.getValue());
            }
            p.setMetaLong("autoStaleDuration", out.staleSeconds * 1000 * 3 / 2);
            // As MarkerImporter: TAKX's "Last Report" (stale in/for, the report dialog) reads the latest event.
            p.setLatestCotEvent((CotEvent) event);
        } finally
        {
            try
            {
                p.setMetaBoolean("importing", false); // TAKX adapts the icon now, once
            } catch (RuntimeException e)
            {
                TakxBridge.log.warn("[takx-reactive] sendCot: TAKX's icon update for {} failed; the track is applied", out.uid, e);
            }
            p.setMetaLong("lastUpdateTime", CoordinatedTime.currentTimeMillis());
        }
    }

    @Override
    public void listen(Listener l)
    {
        final Relay r = new Relay(l);
        if (relays.putIfAbsent(l, r) == null) services.get(ICommonCommoManager.class).addCotEventListener(r);
    }

    @Override
    public void unlisten(Listener l)
    {
        final Relay r = relays.remove(l);
        if (r != null) services.get(ICommonCommoManager.class).removeCotEventListener(r);
    }

    /** TAKX's initial properties of a CoT marker ({@code MarkerImporter.setInitialProperties}). */
    @Override
    public void initialize(IMapObject o, String how)
    {
        o.setMetaLong("lastUpdateTime", CoordinatedTime.currentTimeMillis());
        if (o instanceof IMarkerMapObject m) m.setStyle(m.getStyle() | 8); // TAKX's CoT marker style bit, as its importer
        o.setMetaString("how", how);
        o.setMetaString("entry", "CoT");
        o.setAllowDrag(false);
        o.setMetaBoolean("movable", false);
        o.setMetaBoolean("removable", true);
        o.setMetaBoolean("editable", true);
    }

    /** A received TAKX event as {@link CotJson.In}. Any thread. */
    static CotJson.In read(CotEvent e)
    {
        final CotJson.In in = new CotJson.In();
        in.uid = e.getUID();
        in.type = e.getType();
        in.how = e.getHow();
        in.time = e.getTime() == null ? 0 : e.getTime().getMilliseconds();
        in.stale = e.getStale() == null ? 0 : e.getStale().getMilliseconds();
        final IGeoPoint p = e.getPoint();
        if (p != null)
        {
            in.lat = p.getLatitude();
            in.lng = p.getLongitude();
            in.hae = p.getAltitude();
        }
        final CotDetail d = e.getDetail();
        in.detail = d == null ? null : node(d, 0);
        return in;
    }

    /** Deeper detail trees are cut here (the codec writes at most 64 levels). */
    static final int MAX_DETAIL_DEPTH = 32;

    private static CotJson.Node node(CotDetail d, int depth)
    {
        final CotJson.Node n = new CotJson.Node(d.getElementName());
        final CotAttribute[] attrs = d.getAttributes();
        if (attrs != null) for (CotAttribute a : attrs) n.attr(a.getName(), a.getValue());
        if (depth < MAX_DETAIL_DEPTH)
        {
            final List<CotDetail> children = d.getChildren();
            if (children != null) for (CotDetail c : children) n.child(node(c, depth + 1));
        }
        n.text = d.getInnerText();
        return n;
    }

    /** The listener TAKX's commo manager calls. A named class (Jandex). */
    static final class Relay implements ICotEventListener
    {
        private static final CompletableFuture<ImportResult> IGNORED = CompletableFuture.completedFuture(ImportResult.IGNORE);
        private final Listener listener;

        Relay(Listener listener)
        {
            this.listener = listener;
        }

        @Override
        public CompletableFuture<ImportResult> cotEventReceived(CotEvent e)
        {
            try
            {
                if (e != null) listener.received(read(e));
            } catch (RuntimeException ex)
            {
                TakxBridge.log.warn("[takx-reactive] cotReceived: reading a received event failed; dropped", ex);
            }
            return IGNORED;
        }
    }
}
