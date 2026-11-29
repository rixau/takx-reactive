package dev.atakreactive.takx.bridge;

import gov.takx.api.coordinatesystem.CoordinateSystem;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The coords domain (#45) against methods/getCoordinateFormat.json, through {@link Fixtures#run}, plus the mapping of
 * every TAKX 5.8 {@code CoordinateSystem} and the fallbacks (BHV-GE-29).
 */
class CoordsFixturesTest
{
    private final FakeLocation takx = new FakeLocation();
    private final CoordsDomain coords = new CoordsDomain(new BridgeContext(TakxServices.withFakes(null, takx.services()),
            new BridgeCalls(200), new FakeScheduler()));

    @Test
    void getCoordinateFormat() throws Exception
    {
        Fixtures.run("methods/getCoordinateFormat.json", c -> {
            final String given = String.valueOf(c.get("given"));
            takx.coordinateSystem = given.contains("no coordinate system") ? null
                    : named(given.substring(given.indexOf("CoordinateSystem.") + "CoordinateSystem.".length()));
            Fixtures.assertWire(c.get("returns"), coords.getCoordinateFormat());
            assertEquals(0, takx.monitorsOpen.get(), "the preference monitor was not disposed");
        });
    }

    /** By name without {@code valueOf}, whose reflection needs WorldWind (not on the test class path). */
    private static CoordinateSystem named(String name)
    {
        for (CoordinateSystem cs : CoordinateSystem.values()) if (cs.name().equals(name)) return cs;
        throw new AssertionError("no CoordinateSystem." + name);
    }

    @Test
    void everyTakx58CoordinateSystemMapsAndNothingIsUtm()
    {
        final Map<CoordinateSystem, String> want = Map.of(CoordinateSystem.DECIMAL_DEGREES, "dd",
                CoordinateSystem.DM_DEGREES, "dm", CoordinateSystem.DMS_DEGREES, "dms", CoordinateSystem.MGRS, "mgrs");
        assertEquals(want.keySet().size(), CoordinateSystem.values().length, "TAKX's CoordinateSystem changed");
        for (CoordinateSystem cs : CoordinateSystem.values()) assertEquals(want.get(cs), CoordsDomain.format(cs), cs.name());
        assertEquals("dd", CoordsDomain.format(null));
    }

    @Test
    void withoutThePreferenceServiceOrOnATimeoutItIsDd() throws Exception
    {
        final CoordsDomain none = new CoordsDomain(new BridgeContext(TakxServices.withFakes(null, Map.of()),
                new BridgeCalls(200), new FakeScheduler()));
        assertEquals("dd", none.getCoordinateFormat());
        takx.coordinateSystem = CoordinateSystem.MGRS;
        try (BridgeCallsTest.BusyEdt busy = new BridgeCallsTest.BusyEdt())
        {
            assertEquals("dd", coords.getCoordinateFormat());
        }
        assertEquals("mgrs", coords.getCoordinateFormat());
    }
}
