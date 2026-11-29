package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;

import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.util.List;
import java.util.Objects;

/**
 * Location and camera: the self position, the map centre, panning; the implementation behind {@link LocationBridge}
 * (spec/contract/location.yaml), owned by #45. Decisions: docs/decisions/45-location-camera-coords.md. TAKX is reached
 * through {@link LocationTakx} ({@link LocationTakxServices} in TAKX), so the logic here is testable without TAKX's
 * native-backed geometry classes.
 * <ul>
 * <li><b>Self position</b> ({@link #getSelfLocation}, {@code selfLocationChanged}): TAKX's self marker, which TAKX's
 * location tracker moves on every fix; if it has no valid point (TAKX blanks it when "show self marker" is off), the
 * active location provider's fix. {@code 'null'} when neither has one. One payload for both (BHV-HO-43): {@code alt}
 * only when TAKX knows an HAE altitude, {@code bearing}/{@code speed} 0 when unknown.</li>
 * <li><b>Map centre</b>: the primary globe's centre, {@code {lat, lng}} only.</li>
 * <li><b>panTo</b>: validated on the JavaFX thread (non-finite or out-of-range input is a logged no-op), then queued
 * to the EDT. {@code zoom} is a web map zoom level; see {@link #rangeForZoom}.</li>
 * <li><b>{@code selfLocationChanged}</b>: a subscription stream ({@link BridgeContext#subscribedStream}) with
 * {@link BatchTiming#SELF_LOCATION}. While subscribed, a listener on the self marker's {@code Location} property
 * (fired by TAKX on every move, from any thread) and a {@value #SELF_POLL_MS} ms poll on the EDT (for a blanked or
 * replaced marker, and a fix that arrives after subscribing, BHV-HO-11) add to the batch. A flush reads the position
 * once and sends the latest value; no fix sends nothing. Pausing, page loads and destroy follow #44's stream rules.</li>
 * </ul>
 */
final class LocationDomain
{
    /** Nothing pending: #45 implemented the domain. */
    static final Pending PENDING = Pending.NONE;
    /** Events this domain emits. */
    static final List<String> EVENTS = List.of(SelfWatch.EVENT);

    /** How often the self position is polled while {@code selfLocationChanged} is subscribed. */
    static final long SELF_POLL_MS = 1_000;
    /** The equator's length (WGS84), the camera distance of zoom level 0. */
    static final double EARTH_CIRCUMFERENCE_M = 40_075_016.686;
    /** The highest zoom level {@link #rangeForZoom} distinguishes; TAKX clamps the camera distance anyway. */
    static final double MAX_ZOOM = 30;

    private final BridgeContext ctx;
    private final LocationTakx takx;
    private final SelfWatch self;

    LocationDomain(BridgeContext ctx)
    {
        this(ctx, new LocationTakxServices(ctx.services));
    }

    /** Tests: fake TAKX. */
    LocationDomain(BridgeContext ctx, LocationTakx takx)
    {
        this.ctx = ctx;
        this.takx = takx;
        this.self = new SelfWatch(ctx, takx);
    }

    // --- JS-facing (JavaFX thread)

    String getSelfLocation()
    {
        return ctx.calls.read("getSelfLocation", () -> {
            final String json = readSelf(takx);
            return json == null ? "null" : json;
        }, "null");
    }

    String getMapCenter()
    {
        return ctx.calls.read("getMapCenter", () -> mapCenter(takx.mapCenter()), "null");
    }

    void panTo(double lat, double lng, double zoom)
    {
        ctx.calls.run("panTo", () -> {
            JsonArgs.latitude(lat);
            JsonArgs.longitude(lng);
            if (!Double.isFinite(zoom)) throw new BridgeCalls.InvalidInput("zoom is not a finite number: " + zoom);
            ctx.calls.queue("panTo", new PanTask(takx, lat, lng, zoom > 0 ? rangeForZoom(zoom) : 0));
        });
    }

    /** The {@code selfLocationChanged} stream (tests). */
    EventStream<String> selfStream()
    {
        return self.stream;
    }

    // --- payloads

    /** The self position as JSON {@code SelfLocation}, or null when TAKX has none. EDT. */
    static String readSelf(LocationTakx takx)
    {
        LocationTakx.Fix fix = takx.markerFix(takx.selfMarker());
        if (fix == null) fix = takx.providerFix();
        return fix == null ? null : selfLocation(fix);
    }

    /**
     * The SelfLocation payload (BHV-HO-43): {@code alt} only when known, {@code bearing} in [0, 360) or 0,
     * {@code speed} in m/s or 0 (a negative or non-finite value is unknown).
     */
    static String selfLocation(LocationTakx.Fix fix)
    {
        final Json.Obj o = Json.obj().number("lat", fix.lat(), 0).number("lng", fix.lng(), 0).optional("alt", fix.alt());
        final double b = Double.isFinite(fix.bearing()) ? ((fix.bearing() % 360) + 360) % 360 : 0;
        final double s = Double.isFinite(fix.speed()) && fix.speed() >= 0 ? fix.speed() : 0;
        return o.number("bearing", b, 0).number("speed", s, 0).text();
    }

    /** The map centre as JSON {@code {lat, lng}} (never {@code alt}), or {@code 'null'} without one. */
    static String mapCenter(LocationTakx.Fix c)
    {
        if (c == null) return "null";
        return Json.obj().number("lat", c.lat(), 0).number("lng", c.lng(), 0).text();
    }

    /**
     * The camera distance, in metres, for a web map zoom level (the unit of {@code panTo}'s {@code zoom},
     * docs/decisions/45-location-camera-coords.md): zoom 0 is the equator's length away, and each level halves it
     * (zoom 12 ≈ 9.8 km, 16 ≈ 610 m). Levels above {@link #MAX_ZOOM} count as {@link #MAX_ZOOM}; TAKX clamps the
     * distance to its own limits.
     */
    static double rangeForZoom(double zoom)
    {
        return EARTH_CIRCUMFERENCE_M / Math.pow(2, Math.min(zoom, MAX_ZOOM));
    }

    /** {@code panTo}'s queued EDT work. A named class (Jandex). */
    static final class PanTask implements BridgeCalls.EdtTask
    {
        private final LocationTakx takx;
        final double lat;
        final double lng;
        final double range;

        PanTask(LocationTakx takx, double lat, double lng, double range)
        {
            this.takx = takx;
            this.lat = lat;
            this.lng = lng;
            this.range = range;
        }

        @Override
        public void run()
        {
            takx.flyTo(lat, lng, range);
        }
    }

    /**
     * The {@code selfLocationChanged} stream and its TAKX listeners (BHV-HO-06, -11; BHV-TX-07..09). Attached on the
     * EDT while the page is subscribed: a {@code Location} listener on the self marker and a poll every
     * {@value #SELF_POLL_MS} ms, which moves the listener if TAKX replaced the marker and adds to the batch when the
     * position it reads changed since the last poll or flush (so a blanked marker or a later first fix still reaches
     * the page). The serializer reads the position at flush time: the batch only says "something changed".
     * A named class (Jandex).
     */
    static final class SelfWatch implements EventStream.Hooks, EventStream.Serializer<String>
    {
        static final String EVENT = "selfLocationChanged";

        private final LocationTakx takx;
        private final BridgeContext ctx;
        final EventStream<String> stream;
        private final MarkerListener listener;
        // EDT only.
        private boolean attached;
        private Object marker;
        private Batcher.Cancellable poll;
        /** The position last polled or sent ({@code null}: none); the poll adds only on a change from it. */
        private String lastSeen;

        SelfWatch(BridgeContext ctx, LocationTakx takx)
        {
            this.ctx = ctx;
            this.takx = takx;
            this.listener = new MarkerListener(this);
            this.stream = ctx.subscribedStream(EVENT, BatchTiming.SELF_LOCATION, this, this);
        }

        @Override
        public void attach()
        {
            attached = true;
            lastSeen = readSelf(takx);
            followMarker();
            schedulePoll();
        }

        @Override
        public void detach()
        {
            attached = false;
            if (poll != null) poll.cancel();
            poll = null;
            if (marker != null) takx.unlisten(marker, listener);
            marker = null;
            lastSeen = null;
        }

        /** EDT: listens to the current self marker, moving the listener if TAKX replaced it. */
        private void followMarker()
        {
            final Object now = takx.selfMarker();
            if (now == marker) return;
            if (marker != null) takx.unlisten(marker, listener);
            marker = now;
            if (marker != null) takx.listen(marker, listener);
        }

        private void schedulePoll()
        {
            poll = ctx.scheduler.schedule(SELF_POLL_MS, new Poll(this));
        }

        /** EDT, every {@value #SELF_POLL_MS} ms while attached. */
        void poll()
        {
            if (!attached) return;
            try
            {
                followMarker();
                final String now = readSelf(takx);
                if (!Objects.equals(now, lastSeen))
                {
                    lastSeen = now;
                    if (now != null) stream.add("poll");
                }
            } catch (RuntimeException e)
            {
                TakxBridge.log.warn("[takx-reactive] {}: polling the self position failed", EVENT, e);
            } finally
            {
                if (attached) schedulePoll();
            }
        }

        /** Any thread: TAKX moved the self marker. */
        void markerMoved()
        {
            stream.add("marker");
        }

        /** EDT: the batch flushes; sends the current position, or nothing when TAKX has none. */
        @Override
        public String toJson(List<String> batch)
        {
            final String now = readSelf(takx);
            lastSeen = now;
            return now;
        }
    }

    /** The self marker's {@code Location} listener. A named class (Jandex). */
    static final class MarkerListener implements PropertyChangeListener
    {
        private final SelfWatch watch;

        MarkerListener(SelfWatch watch)
        {
            this.watch = watch;
        }

        @Override
        public void propertyChange(PropertyChangeEvent evt)
        {
            watch.markerMoved();
        }
    }

    /** One poll of {@link SelfWatch}. A named class (Jandex). */
    static final class Poll implements Runnable
    {
        private final SelfWatch watch;

        Poll(SelfWatch watch)
        {
            this.watch = watch;
        }

        @Override
        public void run()
        {
            watch.poll();
        }
    }
}
