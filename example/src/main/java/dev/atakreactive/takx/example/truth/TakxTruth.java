package dev.atakreactive.takx.example.truth;

import gov.takx.api.configuration.IProgramEnvironment;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Ground truth for the Test page (#32, testPage.ts {@code truth}), read from TAKX itself. It is built from the
 * program environment only and never sees a bridge, so a value can't be copied from what the bridge under test
 * reports (review round 2): don't add a bridge, a panel or {@code ExamplePlugin.currentBridge} to it.
 * <p>
 * It lives in a package of its own (#44 review round 1), so the compiler keeps it away from the example's
 * package-private state ({@code ExamplePlugin.currentBridge}, {@code currentPanel}, {@code currentChecks}: the bridge
 * and what the page reported), and {@code TakxTruthSourceGuardTest} allows it only TAKX and JDK types, with no
 * reflection.
 * <p>
 * Empty in Phase 2: no bridge has these methods yet, so the page skips before it looks. Inside a headless session a
 * check whose bridge method exists but whose key is missing fails ("Java sent no expected ..."), so each Phase 3
 * ticket below adds its part here, through TAKX's own APIs (docs/decisions/32-test-page-port.md):
 * <ul>
 * <li>location and camera: {@link #prepare} sets a known self position (a session's ProjectData has no fix, and a
 * null fix fails); {@code selfLocation} = {@code {"lat":..,"lng":..}} read back from TAKX's self marker;
 * {@code mapCenter} = {@code {"lat":..,"lng":..}} from the map camera;</li>
 * <li>map groups: {@code mapGroups} = root group names, '|'-joined, in the bridge's order;</li>
 * <li>coordinate format: {@link #prepare} sets TAKX's coordinate display format to something other than {@code dd}
 * (the SDK's fallback); {@code coordinateFormat} = that format read back from TAKX's preference.</li>
 * </ul>
 */
public final class TakxTruth
{
    @SuppressWarnings("unused") // Phase 3 reads TAKX through it
    private final IProgramEnvironment env;

    public TakxTruth(IProgramEnvironment env)
    {
        this.env = env;
    }

    /** Puts TAKX into the known state the Test page checks against (Phase 3: self position, coordinate format). */
    public void prepare()
    {
    }

    /** The values the page compares against, as {@code run-checks}' {@code expect} entries. */
    public Map<String, String> read()
    {
        return new LinkedHashMap<>();
    }
}
