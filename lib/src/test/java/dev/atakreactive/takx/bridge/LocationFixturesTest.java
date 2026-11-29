package dev.atakreactive.takx.bridge;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The location domain (#45) against its golden fixtures: methods/getSelfLocation, getMapCenter, panTo and
 * events/selfLocationChanged, through {@link Fixtures#run} so ContractTest sees every case ran.
 */
class LocationFixturesTest
{
    private final FakeLocation takx = new FakeLocation();
    private final FakeScheduler clock = new FakeScheduler();
    private final FakeTarget page = new FakeTarget();
    private final BridgeContext ctx = new BridgeContext(TakxServices.withFakes(null, Map.of()), new BridgeCalls(200), clock);
    private final LocationDomain location = new LocationDomain(ctx, takx);

    private static final LocationTakx.Fix FULL = new LocationTakx.Fix(38.8977, -77.0365, 15.2, 45, 1.5);
    private static final LocationTakx.Fix NO_ALT = LocationTakx.Fix.at(38.8977, -77.0365);

    /** The fixture's "given" as TAKX state: the fix case has a full fix, the other an unknown altitude, no course. */
    private void given(String given, boolean onTheMarker)
    {
        takx.marker.fix = null;
        takx.providerFix = null;
        if (given.contains("no self position")) return;
        final LocationTakx.Fix f = given.contains("HAE 15.2") ? FULL : NO_ALT;
        if (onTheMarker) takx.marker.fix = f;
        else takx.providerFix = f;
    }

    @Test
    void getSelfLocation() throws Exception
    {
        Fixtures.run("methods/getSelfLocation.json", c -> {
            final String given = String.valueOf(c.get("given"));
            // From TAKX's self marker, and the same answer from the provider's fix when the marker is blank.
            given(given, true);
            Fixtures.assertWire(c.get("returns"), location.getSelfLocation());
            given(given, false);
            Fixtures.assertWire(c.get("returns"), location.getSelfLocation());
        });
    }

    @Test
    void getMapCenter() throws Exception
    {
        Fixtures.run("methods/getMapCenter.json", c -> {
            final String given = String.valueOf(c.get("given"));
            if (given.contains("no primary globe"))
            {
                takx.center = null;
                Fixtures.assertWire(c.get("returns"), location.getMapCenter());
                // The other half of the case: the EDT read timed out.
                takx.center = LocationTakx.Fix.at(1, 2);
                try (BridgeCallsTest.BusyEdt busy = new BridgeCallsTest.BusyEdt())
                {
                    Fixtures.assertWire(c.get("returns"), location.getMapCenter());
                }
            } else
            {
                takx.center = new LocationTakx.Fix(38.8977, -77.0365, 120, 0, 0); // a centre never sends alt
                Fixtures.assertWire(c.get("returns"), location.getMapCenter());
            }
        });
    }

    @Test
    void panTo() throws Exception
    {
        Fixtures.run("methods/panTo.json", c -> {
            takx.flights.clear();
            final List<?> a = (List<?>) c.get("args");
            final double lat = ((Number) a.get(0)).doubleValue();
            final double lng = ((Number) a.get(1)).doubleValue();
            final double zoom = ((Number) a.get(2)).doubleValue();
            location.panTo(lat, lng, zoom);
            Edt.drain();
            if (String.valueOf(c.get("name")).startsWith("out of range"))
            {
                assertTrue(takx.flights.isEmpty(), "an out-of-range panTo was queued");
            } else
            {
                assertEquals(1, takx.flights.size());
                assertArrayEquals(new double[] {lat, lng, zoom > 0 ? LocationDomain.rangeForZoom(zoom, lat, takx.view) : 0},
                        takx.flights.get(0));
            }
        });
    }

    @Test
    void selfLocationChanged() throws Exception
    {
        ctx.attach("plugin-a", page);
        ctx.events.subscribe("selfLocationChanged");
        Edt.drain();
        Fixtures.run("events/selfLocationChanged.json", c -> {
            final Object payload = c.get("payload");
            final boolean full = ((Map<?, ?>) payload).containsKey("alt");
            takx.marker.move(full ? FULL : NO_ALT);
            Edt.run(() -> clock.advance(BatchTiming.SELF_LOCATION.debounceMs));
            final List<String> got = page.deliver();
            assertEquals(1, got.size(), got::toString);
            assertTrue(got.get(0).startsWith("selfLocationChanged "), got.get(0));
            Fixtures.assertWire(Map.of("json", payload, "schema", "SelfLocation"), got.get(0).substring("selfLocationChanged ".length()));
        });
    }
}
