package dev.atakreactive.takx.example.perf;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** #103: settings from TAKX_REACTIVE_PERF_*, clamped, with defaults that fit a session's 10-minute cap. */
class PerfConfigTest
{
    @Test
    void defaultsWithoutTheEnvironment()
    {
        assertEquals(PerfConfig.defaults(), PerfConfig.from(Map.of()));
    }

    @Test
    void readsClampsAndIgnoresBadValues()
    {
        final PerfConfig c = PerfConfig.from(Map.of("TAKX_REACTIVE_PERF_ITEMS", "500", "TAKX_REACTIVE_PERF_HZ", "0",
                "TAKX_REACTIVE_PERF_RUNS", "9", "TAKX_REACTIVE_PERF_PING_MS", "nope", "TAKX_REACTIVE_PERF_PHASE_MS", "1"));
        assertEquals(500, c.items());
        assertEquals(0, c.hz());
        assertEquals(5, c.runs());
        assertEquals(PerfConfig.defaults().pingMs(), c.pingMs());
        assertEquals(500, c.phaseMs());
    }

    @Test
    void stressSettings()
    {
        // #382: the deadline is 0 (the library's) or at least the 100 ms debounce; the hidden backlog stays below the
        // runtime's default paused queue; the soak lasts at least a minute.
        assertEquals(0, PerfConfig.from(Map.of("TAKX_REACTIVE_PERF_DEADLINE_MS", "0")).deadlineMs());
        assertEquals(100, PerfConfig.from(Map.of("TAKX_REACTIVE_PERF_DEADLINE_MS", "20")).deadlineMs());
        assertEquals(150, PerfConfig.from(Map.of("TAKX_REACTIVE_PERF_DEADLINE_MS", "150")).deadlineMs());
        assertEquals(0.95, PerfConfig.from(Map.of("TAKX_REACTIVE_PERF_SPREAD", "3")).spread());
        assertEquals(250, PerfConfig.from(Map.of("TAKX_REACTIVE_PERF_HIDDEN_EVENTS", "1000")).hiddenEvents());
        assertEquals(60_000, PerfConfig.from(Map.of("TAKX_REACTIVE_PERF_SOAK_MS", "1000")).soakMs());
    }

    @Test
    void jsonForThePage()
    {
        assertEquals("{\"items\":100,\"hz\":1,\"phaseMs\":5000,\"churnMs\":10000,\"compareMs\":15000,\"pingMs\":1000,"
                + "\"sampleMs\":1000,\"runs\":3,\"roundTrips\":50,\"compareReps\":2,\"settleMs\":2000,\"leakRssMb\":128,\"deadlineMs\":0,"
                + "\"spread\":0,\"soakMs\":300000,\"soakCheckMs\":60000,\"hiddenEvents\":200,\"reloads\":3,\"bulkReps\":5}",
                PerfConfig.defaults().json());
        assertEquals(2.5, PerfConfig.from(Map.of("TAKX_REACTIVE_PERF_HZ", "2.5")).hz());
    }
}
