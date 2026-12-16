package dev.atakreactive.takx.example;

import java.util.Map;

/**
 * Whether this TAKX run is a headless check session, decided from the environment in one place (#11). Pure: it
 * reads only the map it is given, so {@code HeadlessGateTest} proves an interactive run (no
 * {@code TAKX_REACTIVE_RESULTS_DIR}) runs no checks, writes nothing and never fakes a bridge version.
 */
final class HeadlessGate
{
    static final String RESULTS_DIR = "TAKX_REACTIVE_RESULTS_DIR";
    static final String CHECKS = "TAKX_REACTIVE_CHECKS";
    static final String DEFAULT_SET = "all";
    static final String SET_WRONG_BRIDGE = "wrong-bridge-version";
    /**
     * A session that drives the example only from outside, through the dev runtime's panel test hook (#150,
     * {@code example/e2e/}): the plugin runs no checks and writes nothing, exactly as in an interactive run.
     */
    static final String SET_NONE = "none";

    private HeadlessGate()
    {
    }

    /** The results directory, or null for an interactive run (unset or blank). */
    static String resultsDir(Map<String, String> env)
    {
        final String dir = env.get(RESULTS_DIR);
        return dir == null || dir.isBlank() ? null : dir;
    }

    /**
     * The check set to run, or null for an interactive run (or the set {@code none}). A session without a set name
     * runs {@code all}.
     */
    static String checkSet(Map<String, String> env)
    {
        if (resultsDir(env) == null) return null;
        final String set = env.get(CHECKS);
        if (SET_NONE.equals(set)) return null;
        return set == null || set.isBlank() ? DEFAULT_SET : set;
    }

    /**
     * The version the docked panel's bridge claims instead of version.txt: only in a headless
     * {@code wrong-bridge-version} session; null otherwise, so an interactive run always uses the real version.
     */
    static String bridgeVersionOverride(Map<String, String> env, String repoVersion)
    {
        return SET_WRONG_BRIDGE.equals(checkSet(env)) ? sameLineOtherVersion(repoVersion) : null;
    }

    /**
     * A version on {@code v}'s major.minor with another patch: the runtime accepts it
     * (docs/decisions/9-runtime-compatibility-rule.md), the SDK must not (it compares exactly).
     */
    static String sameLineOtherVersion(String v)
    {
        final String[] p = v.split("\\.");
        final String line = p.length >= 2 ? p[0] + "." + p[1] : "0.0";
        final String other = line + ".999";
        return other.equals(v) ? line + ".998" : other;
    }
}
