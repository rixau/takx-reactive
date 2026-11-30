package dev.atakreactive.takx.example.perf;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Summary statistics for the Perf harness (#103): count, mean, p50, p95 and max of a list of samples. Percentiles are
 * nearest-rank (the smallest sample with at least p% of the samples at or below it), the same rule as
 * {@code example/web/src/perf/stats.ts}, so a number in a check's detail and one the table script derives from the
 * raw JSON agree. Pure; tested by {@code PerfStatsTest}.
 */
public final class PerfStats
{
    /** A summary; every field is NaN (and {@code n} 0) for no samples. */
    public record Summary(int n, double mean, double p50, double p95, double max)
    {
        /** "n=3 mean=1.5 p95=3 max=3", one decimal. */
        public String text()
        {
            if (n == 0) return "n=0";
            return "n=" + n + " mean=" + fmt(mean) + " p50=" + fmt(p50) + " p95=" + fmt(p95) + " max=" + fmt(max);
        }
    }

    private PerfStats()
    {
    }

    public static Summary summarize(Collection<? extends Number> samples)
    {
        final List<Double> s = new ArrayList<>();
        for (Number v : samples) if (v != null && Double.isFinite(v.doubleValue())) s.add(v.doubleValue());
        if (s.isEmpty()) return new Summary(0, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
        s.sort(null);
        double sum = 0;
        for (double v : s) sum += v;
        return new Summary(s.size(), sum / s.size(), percentile(s, 50), percentile(s, 95), s.get(s.size() - 1));
    }

    /** Nearest-rank percentile of an ascending, non-empty list: the sample at rank ceil(p/100 * n). */
    static double percentile(List<Double> ascending, double p)
    {
        final int n = ascending.size();
        final int rank = (int) Math.ceil(p / 100.0 * n);
        return ascending.get(Math.min(n, Math.max(1, rank)) - 1);
    }

    /** One decimal, no trailing ".0". */
    public static String fmt(double d)
    {
        final double r = Math.round(d * 10) / 10.0;
        return r == Math.rint(r) ? Long.toString((long) r) : Double.toString(r);
    }
}
