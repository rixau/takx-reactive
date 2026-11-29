package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.ReactiveRuntime;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The core domain (#9) against its golden fixtures (spec/fixtures/methods), the way each Phase 3 domain runs its own
 * in a {@code <Domain>FixturesTest}: through {@link Fixtures#run}, so ContractTest sees the cases ran.
 */
class CoreFixturesTest
{
    @Test
    void getBridgeVersion() throws Exception
    {
        final TakxBridge b = new TakxBridge(() -> "5.8.0");
        // The build stamps version.txt: one case applies to a stamped build, the other to a build from source.
        int ran = 0;
        for (Map<String, Object> c : Fixtures.cases("methods/getBridgeVersion.json"))
        {
            if (c.get("returns").equals(b.getBridgeVersion()))
            {
                Fixtures.runCase("methods/getBridgeVersion.json", c, cc -> Fixtures.assertWire(cc.get("returns"), b.getBridgeVersion()));
                ran++;
            } else
            {
                Fixtures.notApplicable("methods/getBridgeVersion.json", (String) c.get("name"),
                        "this build reports " + b.getBridgeVersion());
            }
        }
        assertEquals(1, ran);
    }

    @Test
    void otherVersions() throws Exception
    {
        final TakxBridge b = new TakxBridge(() -> "5.8.0");
        Fixtures.run("methods/getBridgeTakxVersion.json", c -> Fixtures.assertWire(c.get("returns"), b.getBridgeTakxVersion()));
        Fixtures.run("methods/getRuntimeVersion.json", c -> Fixtures.assertWire(c.get("returns"), b.getRuntimeVersion()));
        assertEquals(ReactiveRuntime.version(), b.getRuntimeVersion());
    }

    @Test
    void getTakxVersion() throws Exception
    {
        Fixtures.run("methods/getTakxVersion.json", c -> {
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
        });
    }

    @Test
    void subscribeAndUnsubscribe() throws Exception
    {
        final TakxBridge b = new TakxBridge(() -> "5.8.0");
        Fixtures.run("methods/subscribe.json", c -> {
            final String event = (String) ((List<?>) c.get("args")).get(0);
            b.subscribe(event);
            assertTrue(b.isSubscribed(event));
        });
        Fixtures.run("methods/unsubscribe.json", c -> {
            final String event = (String) ((List<?>) c.get("args")).get(0);
            b.subscribe(event);
            b.unsubscribe(event);
            assertFalse(b.isSubscribed(event));
        });
    }
}
