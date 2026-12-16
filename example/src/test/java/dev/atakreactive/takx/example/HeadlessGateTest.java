package dev.atakreactive.takx.example;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** #11: without TAKX_REACTIVE_RESULTS_DIR nothing headless runs, nothing is written and no bridge version is faked. */
class HeadlessGateTest
{
    private static Map<String, String> env(String... kv)
    {
        final Map<String, String> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    @Test
    void unsetResultsDirIsInteractive()
    {
        for (Map<String, String> e : java.util.List.of(env(), env("TAKX_REACTIVE_CHECKS", "phase1"),
                env("TAKX_REACTIVE_CHECKS", "wrong-bridge-version"), env("TAKX_SESSION_DIR", "/tmp/s")))
        {
            assertNull(HeadlessGate.checkSet(e), e.toString());
            assertNull(HeadlessGate.resultsDir(e), e.toString());
            assertNull(HeadlessGate.bridgeVersionOverride(e, "0.1.0"), e.toString());
        }
    }

    @Test
    void emptyOrBlankResultsDirIsInteractive()
    {
        for (String dir : new String[]{"", " ", "\t"})
        {
            final Map<String, String> e = env("TAKX_REACTIVE_RESULTS_DIR", dir, "TAKX_REACTIVE_CHECKS", "wrong-bridge-version");
            assertNull(HeadlessGate.checkSet(e));
            assertNull(HeadlessGate.resultsDir(e));
            assertNull(HeadlessGate.bridgeVersionOverride(e, "0.1.0"));
        }
    }

    @Test
    void setResultsDirRunsTheNamedSetOrAll()
    {
        assertEquals("all", HeadlessGate.checkSet(env("TAKX_REACTIVE_RESULTS_DIR", "/r")));
        assertEquals("all", HeadlessGate.checkSet(env("TAKX_REACTIVE_RESULTS_DIR", "/r", "TAKX_REACTIVE_CHECKS", "")));
        assertEquals("phase1", HeadlessGate.checkSet(env("TAKX_REACTIVE_RESULTS_DIR", "/r", "TAKX_REACTIVE_CHECKS", "phase1")));
        assertEquals("/r", HeadlessGate.resultsDir(env("TAKX_REACTIVE_RESULTS_DIR", "/r")));
    }

    /** #150: a session driving the example through the panel test hook runs none of its checks. */
    @Test
    void theNoneSetRunsNothingAsInAnInteractiveRun()
    {
        final Map<String, String> e = env("TAKX_REACTIVE_RESULTS_DIR", "/r", "TAKX_REACTIVE_CHECKS", "none");
        assertNull(HeadlessGate.checkSet(e));
        assertNull(HeadlessGate.bridgeVersionOverride(e, "0.1.0"));
    }

    @Test
    void bridgeVersionIsFakedOnlyInAWrongBridgeSession()
    {
        assertEquals("0.1.999", HeadlessGate.bridgeVersionOverride(
                env("TAKX_REACTIVE_RESULTS_DIR", "/r", "TAKX_REACTIVE_CHECKS", "wrong-bridge-version"), "0.1.0"));
        assertNull(HeadlessGate.bridgeVersionOverride(env("TAKX_REACTIVE_RESULTS_DIR", "/r", "TAKX_REACTIVE_CHECKS", "phase1"), "0.1.0"));
        assertNull(HeadlessGate.bridgeVersionOverride(env("TAKX_REACTIVE_RESULTS_DIR", "/r"), "0.1.0"));
    }

    @Test
    void otherVersionStaysOnTheLineAndDiffers()
    {
        assertEquals("0.1.999", HeadlessGate.sameLineOtherVersion("0.1.0"));
        assertEquals("2.3.998", HeadlessGate.sameLineOtherVersion("2.3.999"));
    }
}
