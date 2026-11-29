package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.ReactiveRuntime;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The core domain (#9) against its golden fixtures (spec/fixtures/methods), as each Phase 3 domain does for its own. */
class CoreFixturesTest
{
    private static List<Object> returns(String fixture)
    {
        return Fixtures.cases(fixture).stream().map(c -> c.get("returns")).toList();
    }

    @Test
    void versions()
    {
        final TakxBridge b = new TakxBridge(() -> "5.8.0");
        // The build stamps version.txt (0.1.0): the fixture's "release build" case; a build from source gives the other.
        assertTrue(returns("methods/getBridgeVersion.json").contains(b.getBridgeVersion()), b.getBridgeVersion());
        Fixtures.assertWire(returns("methods/getBridgeTakxVersion.json").get(0), b.getBridgeTakxVersion());
        Fixtures.assertWire(returns("methods/getRuntimeVersion.json").get(0), b.getRuntimeVersion());
        assertEquals(ReactiveRuntime.version(), b.getRuntimeVersion());
    }

    @Test
    void takxVersion() throws Exception
    {
        for (Map<String, Object> c : Fixtures.cases("methods/getTakxVersion.json"))
        {
            final boolean timesOut = String.valueOf(c.get("given")).contains("timed out");
            final TakxBridge b = new TakxBridge(() -> "5.8.0", new BridgeContext(TakxServices.withFakes(null, Map.of()),
                    new BridgeCalls(200), new FakeScheduler()));
            if (timesOut)
            {
                try (BridgeCallsTest.BusyEdt busy = new BridgeCallsTest.BusyEdt())
                {
                    Fixtures.assertWire(c.get("returns"), b.getTakxVersion());
                }
            } else
            {
                Fixtures.assertWire(c.get("returns"), b.getTakxVersion());
            }
        }
    }

    @Test
    void subscribeAndUnsubscribe()
    {
        final TakxBridge b = new TakxBridge(() -> "5.8.0");
        for (Map<String, Object> c : Fixtures.cases("methods/subscribe.json"))
        {
            final String event = (String) ((List<?>) c.get("args")).get(0);
            b.subscribe(event);
            assertTrue(b.isSubscribed(event));
        }
        for (Map<String, Object> c : Fixtures.cases("methods/unsubscribe.json"))
        {
            final String event = (String) ((List<?>) c.get("args")).get(0);
            b.subscribe(event);
            b.unsubscribe(event);
            assertFalse(b.isSubscribed(event));
        }
    }
}
