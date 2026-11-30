package dev.atakreactive.takx.example.perf;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The Perf harness's settings (#103), from the environment a session passes to TAKX
 * ({@code TAKX_REACTIVE_PERF_<NAME>=<value> scripts/takx-session.sh ...}), with defaults that keep a session well
 * inside its 10-minute cap. #106 varies them per session. Pure; {@code PerfConfigTest}.
 *
 * @param items     load generator items ({@code ITEMS})
 * @param hz        moves per item per second during churn ({@code HZ}; 0: only the probe pings)
 * @param phaseMs   length of each steady phase of the scenario ({@code PHASE_MS})
 * @param churnMs   length of the churn and unsubscribed phases ({@code CHURN_MS})
 * @param compareMs length of each phase of the React/native comparison ({@code COMPARE_MS})
 * @param pingMs    latency probe interval ({@code PING_MS})
 * @param sampleMs  sampler interval ({@code SAMPLE_MS})
 * @param runs      scenario runs in one TAKX process, for the leak check ({@code RUNS})
 * @param roundTrips iterations of each bridge round trip ({@code ROUND_TRIPS})
 * @param compareReps repetitions of the React/native comparison, panel order alternating ({@code COMPARE_REPS})
 * @param settleMs  quiet time after the GC before a measured comparison phase ({@code SETTLE_MS})
 * @param leakRssMb RSS growth between the last two scenario runs that counts as a leak if it doesn't level off
 *                  ({@code LEAK_RSS_MB})
 */
public record PerfConfig(int items, double hz, long phaseMs, long churnMs, long compareMs, long pingMs, long sampleMs,
        int runs, int roundTrips, int compareReps, long settleMs, double leakRssMb)
{
    public static final String ENV_PREFIX = "TAKX_REACTIVE_PERF_";

    public static PerfConfig defaults()
    {
        return new PerfConfig(100, 1, 5_000, 10_000, 15_000, 1_000, 1_000, 3, 50, 2, 2_000, 128);
    }

    public static PerfConfig from(Map<String, String> env)
    {
        final PerfConfig d = defaults();
        return new PerfConfig(
                (int) clamp(num(env, "ITEMS", d.items), 0, 2_000),
                clamp(num(env, "HZ", d.hz), 0, 20),
                (long) clamp(num(env, "PHASE_MS", d.phaseMs), 500, 120_000),
                (long) clamp(num(env, "CHURN_MS", d.churnMs), 500, 300_000),
                (long) clamp(num(env, "COMPARE_MS", d.compareMs), 1_000, 300_000),
                (long) clamp(num(env, "PING_MS", d.pingMs), 0, 60_000),
                (long) clamp(num(env, "SAMPLE_MS", d.sampleMs), 100, 60_000),
                (int) clamp(num(env, "RUNS", d.runs), 1, 5),
                (int) clamp(num(env, "ROUND_TRIPS", d.roundTrips), 1, 1_000),
                (int) clamp(num(env, "COMPARE_REPS", d.compareReps), 1, 10),
                (long) clamp(num(env, "SETTLE_MS", d.settleMs), 0, 60_000),
                clamp(num(env, "LEAK_RSS_MB", d.leakRssMb), 1, 100_000));
    }

    private static double num(Map<String, String> env, String name, double dflt)
    {
        final String v = env.get(ENV_PREFIX + name);
        if (v == null || v.isBlank()) return dflt;
        try
        {
            final double d = Double.parseDouble(v.trim());
            return Double.isFinite(d) ? d : dflt;
        } catch (NumberFormatException e)
        {
            return dflt;
        }
    }

    private static double clamp(double v, double lo, double hi)
    {
        return Math.max(lo, Math.min(hi, v));
    }

    /**
     * Panel order of comparison repetition {@code rep} (1-based), alternated (review round 1 on PR #127): odd reps go
     * none, react, native; even reps native, react, none, so neither panel is always measured after the other.
     */
    public static java.util.List<String> compareOrder(int rep)
    {
        return rep % 2 == 1 ? java.util.List.of("none", "react", "native") : java.util.List.of("native", "react", "none");
    }

    /** As a JSON-ready map, keys as the page and the results JSON name them. */
    public Map<String, Object> toMap()
    {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        m.put("hz", hz);
        m.put("phaseMs", phaseMs);
        m.put("churnMs", churnMs);
        m.put("compareMs", compareMs);
        m.put("pingMs", pingMs);
        m.put("sampleMs", sampleMs);
        m.put("runs", runs);
        m.put("roundTrips", roundTrips);
        m.put("compareReps", compareReps);
        m.put("settleMs", settleMs);
        m.put("leakRssMb", leakRssMb);
        return m;
    }

    /** The JSON the page receives ({@code examplePerf.config()}, {@code perf-run}). */
    public String json()
    {
        final StringBuilder b = new StringBuilder("{");
        for (Map.Entry<String, Object> e : toMap().entrySet())
        {
            if (b.length() > 1) b.append(',');
            b.append('"').append(e.getKey()).append("\":").append(PerfJson.num(((Number) e.getValue()).doubleValue()));
        }
        return b.append('}').toString();
    }
}
