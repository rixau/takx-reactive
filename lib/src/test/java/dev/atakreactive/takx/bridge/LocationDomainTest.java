package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #45 beyond the fixtures: {@code panTo}'s validation and zoom unit, and the {@code selfLocationChanged} stream with a
 * fake clock (BHV-HO-06, -11, BHV-TX-07..09).
 */
class LocationDomainTest
{
    private static final String EVENT = "selfLocationChanged";

    private final FakeLocation takx = new FakeLocation();
    private final FakeScheduler clock = new FakeScheduler();
    private final FakeTarget page = new FakeTarget();
    private final BridgeContext ctx = new BridgeContext(TakxServices.withFakes(null, Map.of()), new BridgeCalls(500), clock);
    private final LocationDomain location = new LocationDomain(ctx, takx);

    /** Moves the fake clock on the EDT, where TAKX's timers (polls and flushes) run. */
    private void advance(long ms) throws Exception
    {
        Edt.run(() -> clock.advance(ms));
    }

    private void subscribe() throws Exception
    {
        ctx.events.subscribe(EVENT);
        Edt.drain();
    }

    /** The lat of each delivered selfLocationChanged. */
    private List<Double> delivered()
    {
        return page.deliver().stream().map(s -> {
            assertTrue(s.startsWith(EVENT + " "), s);
            return ((Number) ((Map<?, ?>) Json.parse(s.substring(EVENT.length() + 1))).get("lat")).doubleValue();
        }).toList();
    }

    // --- panTo

    @Test
    void panToRefusesInvalidInputOnTheCallingThreadAndQueuesNothing() throws Exception
    {
        final double[][] bad = {{91, 0, 0}, {-90.5, 0, 0}, {0, 180.5, 0}, {0, -181, 0}, {Double.NaN, 0, 0},
                {0, Double.POSITIVE_INFINITY, 0}, {0, 0, Double.NaN}, {0, 0, Double.NEGATIVE_INFINITY}};
        for (double[] a : bad) location.panTo(a[0], a[1], a[2]);
        Edt.drain();
        assertEquals(List.of(), takx.flights.stream().map(f -> f[0] + "," + f[1]).toList());
        location.panTo(90, -180, -3);
        Edt.drain();
        assertEquals(1, takx.flights.size(), "the range's edges are valid");
        assertEquals(0, takx.flights.get(0)[2], "zoom <= 0 keeps the zoom");
    }

    @Test
    void panToReturnsBeforeTheCameraMoves() throws Exception
    {
        try (BridgeCallsTest.BusyEdt busy = new BridgeCallsTest.BusyEdt())
        {
            location.panTo(10, 20, 0);
            assertEquals(List.of(), takx.flights, "applied while the EDT was busy");
        }
        Edt.drain();
        assertEquals(1, takx.flights.size());
    }

    /** TAK's metres per pixel for camera distance d: MapSceneModel.gsd = 2·d·tan(fov/2) / height. */
    private static double takxMetresPerPixel(double range, LocationTakx.View v)
    {
        return 2 * range * Math.tan(Math.toRadians(v.fovDegrees()) / 2) / v.heightPx();
    }

    @Test
    void zoomGivesAWebMapLevelsMetresPerPixelInTakxsView()
    {
        // Web Mercator: level 0 is 156,543 m/px at the equator; each level halves it; cos(lat) away from it.
        assertEquals(156_543.034, LocationDomain.metresPerPixel(0, 0), 0.001);
        assertEquals(LocationDomain.metresPerPixel(12, 0) / 2, LocationDomain.metresPerPixel(13, 0), 1e-9);
        assertEquals(LocationDomain.metresPerPixel(12, 0) * Math.cos(Math.toRadians(60)), LocationDomain.metresPerPixel(12, 60), 1e-9);
        assertEquals(LocationDomain.metresPerPixel(30, 0), LocationDomain.metresPerPixel(1000, 0), 0, "capped");
        // Whatever TAKX's view, the distance gives TAKX that level's metres per pixel at the target latitude.
        for (LocationTakx.View v : List.of(new LocationTakx.View(45, 900), new LocationTakx.View(45, 400),
                new LocationTakx.View(60, 1600)))
        {
            for (double lat : new double[] {0, 38.9, -70})
            {
                for (double z : new double[] {3, 12, 17.5})
                {
                    final double want = LocationDomain.metresPerPixel(z, lat);
                    assertEquals(want, takxMetresPerPixel(LocationDomain.rangeForZoom(z, lat, v), v), want * 1e-9,
                            "zoom " + z + " at " + lat + " in " + v);
                }
            }
        }
        // A taller globe needs a longer distance for the same scale (the old C/2^z ignored it).
        assertEquals(2 * LocationDomain.rangeForZoom(12, 38.9, new LocationTakx.View(45, 450)),
                LocationDomain.rangeForZoom(12, 38.9, new LocationTakx.View(45, 900)), 1e-6);
        assertEquals(LocationDomain.MIN_RANGE_M, LocationDomain.rangeForZoom(12, 90, new LocationTakx.View(45, 900)), 0, "pole");
    }

    @Test
    void panToReadsTakxsViewOnTheEdtAndKeepsTheZoomWithoutOne() throws Exception
    {
        takx.view = new LocationTakx.View(45, 600);
        location.panTo(38.9, -77, 12);
        Edt.drain();
        assertEquals(LocationDomain.rangeForZoom(12, 38.9, takx.view), takx.flights.get(0)[2], 1e-9);
        takx.view = null;
        location.panTo(38.9, -77, 12);
        Edt.drain(); // the null view must be what the queued task reads
        takx.view = new LocationTakx.View(45, 0);
        location.panTo(38.9, -77, 12);
        Edt.drain();
        assertEquals(0, takx.flights.get(1)[2], "no globe view: the zoom is kept, not guessed");
        assertEquals(0, takx.flights.get(2)[2], "a view with no height: the zoom is kept");
    }

    // --- selfLocationChanged

    @Test
    void markerMovesAreCoalescedToTheLatestWithADebounceAndADeadline() throws Exception
    {
        ctx.attach("plugin-a", page);
        subscribe();
        assertEquals(1, takx.marker.listeners.size(), "listens to the self marker while subscribed");
        // A fast feed: a fix every 100 ms for 3 s never goes quiet for the debounce, so the deadline flushes.
        for (int i = 1; i <= 30; i++)
        {
            takx.marker.move(LocationTakx.Fix.at(i, 0));
            advance(100);
        }
        final List<Double> got = delivered();
        assertTrue(got.size() >= 2 && got.size() <= 3, "about one event a second, got " + got);
        assertTrue(got.stream().allMatch(lat -> lat >= 1 && lat <= 30), got::toString);
        advance(BatchTiming.SELF_LOCATION.deadlineMs);
        final List<Double> rest = delivered();
        assertEquals(30.0, rest.isEmpty() ? got.get(got.size() - 1) : rest.get(rest.size() - 1), "the last fix is sent");
    }

    @Test
    void nothingIsListenedToOrSentWhileNotSubscribed() throws Exception
    {
        ctx.attach("plugin-a", page);
        takx.marker.move(LocationTakx.Fix.at(1, 1));
        advance(5_000);
        assertEquals(List.of(), page.deliver());
        assertEquals(0, takx.marker.listeners.size());
        subscribe();
        ctx.events.unsubscribe(EVENT);
        Edt.drain();
        assertEquals(0, takx.marker.listeners.size(), "the listener is removed on unsubscribe");
        assertEquals(0, clock.scheduled(), "the poll stops on unsubscribe");
        takx.marker.move(LocationTakx.Fix.at(2, 2));
        advance(5_000);
        assertEquals(List.of(), page.deliver());
    }

    @Test
    void aFixThatArrivesAfterSubscribingIsDeliveredEvenWithTheMarkerBlank() throws Exception
    {
        // BHV-HO-11: subscribed with no fix; then a provider fix while TAKX's marker stays blank ("show self" off).
        ctx.attach("plugin-a", page);
        subscribe();
        advance(3 * LocationDomain.SELF_POLL_MS);
        assertEquals(List.of(), page.deliver(), "no fix, no event");
        takx.providerFix = LocationTakx.Fix.at(5, 6);
        advance(LocationDomain.SELF_POLL_MS + BatchTiming.SELF_LOCATION.debounceMs);
        assertEquals(List.of(5.0), delivered());
        advance(5 * LocationDomain.SELF_POLL_MS);
        assertEquals(List.of(), page.deliver(), "an unchanged position is not sent again by the poll");
    }

    @Test
    void aSelfMarkerCreatedOrReplacedAfterSubscribingIsFollowed() throws Exception
    {
        final FakeLocation.Marker first = takx.marker;
        takx.marker = null;
        ctx.attach("plugin-a", page);
        subscribe();
        takx.marker = first;
        advance(LocationDomain.SELF_POLL_MS);
        assertEquals(1, first.listeners.size(), "the poll attached to the new marker");
        first.move(LocationTakx.Fix.at(7, 7));
        advance(BatchTiming.SELF_LOCATION.debounceMs);
        assertEquals(List.of(7.0), delivered());
        final FakeLocation.Marker second = new FakeLocation.Marker();
        takx.marker = second;
        advance(LocationDomain.SELF_POLL_MS);
        assertEquals(0, first.listeners.size(), "left the replaced marker");
        assertEquals(1, second.listeners.size());
        second.move(LocationTakx.Fix.at(8, 8));
        advance(BatchTiming.SELF_LOCATION.debounceMs);
        assertEquals(List.of(8.0), delivered());
    }

    @Test
    void whilePausedMovesAreDroppedAndNothingIsReplayedOnResume() throws Exception
    {
        ctx.attach("plugin-a", page);
        subscribe();
        page.paused = true;
        ctx.pausedOrResumed();
        takx.marker.move(LocationTakx.Fix.at(3, 3));
        advance(BatchTiming.SELF_LOCATION.deadlineMs);
        page.paused = false;
        ctx.pausedOrResumed();
        assertEquals(List.of(), page.deliver(), "BHV-TX-07: the page re-reads on dropDownVisible true instead");
        takx.marker.move(LocationTakx.Fix.at(4, 4));
        advance(BatchTiming.SELF_LOCATION.debounceMs);
        assertEquals(List.of(4.0), delivered(), "events flow again after resume");
    }

    @Test
    void aPageLoadDetachesTheListenersAndTheNewPageMustSubscribeAgain() throws Exception
    {
        ctx.attach("plugin-a", page);
        subscribe();
        ctx.pageLoading();
        Edt.drain();
        assertEquals(0, takx.marker.listeners.size());
        takx.marker.move(LocationTakx.Fix.at(9, 9));
        advance(5_000);
        assertEquals(List.of(), page.deliver());
    }

    @Test
    void losingTheFixSendsNothing() throws Exception
    {
        ctx.attach("plugin-a", page);
        takx.marker.fix = LocationTakx.Fix.at(1, 1);
        subscribe();
        takx.marker.move(null);
        advance(5_000);
        assertEquals(List.of(), page.deliver(), "selfLocationChanged has no null payload");
    }

    @Test
    void theSelfPayloadNormalisesWhatTakxDoesNotKnow()
    {
        assertEquals(Map.of("lat", 1.0, "lng", 2.0, "bearing", 350.0, "speed", 0.0),
                Json.parse(LocationDomain.selfLocation(new LocationTakx.Fix(1, 2, Double.NaN, -10, -1))));
        assertEquals(Map.of("lat", 1.0, "lng", 2.0, "bearing", 0.0, "speed", 0.0),
                Json.parse(LocationDomain.selfLocation(new LocationTakx.Fix(1, 2, Double.POSITIVE_INFINITY, Double.NaN,
                        Double.POSITIVE_INFINITY))));
        assertEquals(Map.of("lat", 1.0, "lng", 2.0, "alt", 5.0, "bearing", 0.0, "speed", 2.0),
                Json.parse(LocationDomain.selfLocation(new LocationTakx.Fix(1, 2, 5, 360, 2))));
    }

    @Test
    void theStreamIsTheDomainsOwnAndDeclared()
    {
        assertEquals(EVENT, location.selfStream().event());
        assertEquals(List.of(EVENT), LocationDomain.EVENTS);
        assertTrue(ctx.streams().contains(location.selfStream()));
    }
}
