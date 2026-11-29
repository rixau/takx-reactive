package dev.atakreactive.takx.bridge;

import gov.tak.api.comms.commo.ICommonCommoManager;
import gov.tak.api.comms.commo.ICotEventListener;
import gov.tak.api.comms.commo.ICotEventSender;
import gov.tak.api.cot.CoordinatedTime;
import gov.tak.api.cot.ICotEventReceiver;
import gov.tak.api.cot.event.CotAttribute;
import gov.tak.api.cot.event.CotDetail;
import gov.tak.api.cot.event.CotEvent;
import gov.tak.api.cot.importer.ImportResult;
import gov.tak.api.engine.map.coords.IGeoPoint;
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
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * {@link CotHost} on TAKX 5.8 (docs/decisions/49-cot-send-receive.md; facts from {@code javap}/{@code cfr} on TAKX's
 * {@code platform}/{@code client} jars):
 * <ul>
 * <li><b>Network:</b> {@code ICotEventSender.broadcastEvent} (TAKX's {@code CotEventSender}: {@code
 * ICommonCommoManager.broadcastCoT}) and {@code sendEvent(event, contactUids)} (addressed; unknown contacts are
 * skipped and logged by TAKX).</li>
 * <li><b>Local processing:</b> {@code ICotEventReceiver.cotEventReceived}, TAKX's own entry for received CoT
 * ({@code CotEventReceiver}): it queues the event to its "CoT Event Dispatcher" thread, whose importers find the item
 * by uid ({@code IMapObjectPersist.findMapObjectByUid}) and update it in place ({@code MarkerImporter}: point, type,
 * how, details, stale) or create one. It does <b>not</b> pass the event to {@code ICommonCommoManager}'s CoT
 * listeners: those see only what commo received from the network.</li>
 * <li><b>Tracks the bridge creates:</b> {@code getOrCreateMapObject} with TAKX's CoT marker family and type
 * ({@code gov.tak.cot/Marker}, as TAKX's {@code MarkerImporter}), the <b>uid as the unit id</b> (so the manager key
 * is {@code gov.tak.cot/Marker/<uid>} and a second create of the uid returns the first object), TAKX's transient
 * marker options and its initial CoT marker properties, then {@link #importLocally} applies the event to it.</li>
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
        return !internal || (services.find(ICotEventReceiver.class).isPresent() && services.find(IMapObjectManager.class).isPresent());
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
    public void importLocally(Object event)
    {
        final CotEvent e = (CotEvent) event;
        final CompletableFuture<ImportResult> f = services.get(ICotEventReceiver.class).cotEventReceived(e);
        if (f != null) f.whenComplete(new LogImport(e.getUID()));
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

    /** Logs how TAKX's local processing of a sent event ended. A named class (Jandex). */
    static final class LogImport implements BiConsumer<ImportResult, Throwable>
    {
        private final String uid;

        LogImport(String uid)
        {
            this.uid = uid;
        }

        @Override
        public void accept(ImportResult r, Throwable t)
        {
            if (t != null) TakxBridge.log.warn("[takx-reactive] sendCot: TAKX failed to process {} locally", uid, t);
            else TakxBridge.log.debug("[takx-reactive] sendCot: TAKX processed {} locally: {}", uid, r);
        }
    }
}
