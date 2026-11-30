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
    /** A summary; every field is NaN (and {@code n} 0) for no samples. {@code sd}: sample standard deviation (n-1). */
    public record Summary(int n, double mean, double p50, double p95, double max, double sd)
    {
        /** "n=3 mean=1.5 p50=1 p95=3 max=3 sd=1", one decimal. */
        public String text()
        {
            if (n == 0) return "n=0";
            return "n=" + n + " mean=" + fmt(mean) + " p50=" + fmt(p50) + " p95=" + fmt(p95) + " max=" + fmt(max)
                    + " sd=" + fmt(sd);
        }
    }

    private PerfStats()
    {
    }

    public static Summary summarize(Collection<? extends Number> samples)
    {
        final List<Double> s = new ArrayList<>();
        for (Number v : samples) if (v != null && Double.isFinite(v.doubleValue())) s.add(v.doubleValue());
        if (s.isEmpty()) return new Summary(0, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
        s.sort(null);
        double sum = 0;
        for (double v : s) sum += v;
        final double mean = sum / s.size();
        double sq = 0;
        for (double v : s) sq += (v - mean) * (v - mean);
        final double sd = s.size() < 2 ? Double.NaN : Math.sqrt(sq / (s.size() - 1));
        return new Summary(s.size(), mean, percentile(s, 50), percentile(s, 95), s.get(s.size() - 1), sd);
    }

    /** Nearest-rank percentile of an ascending, non-empty list: the sample at rank ceil(p/100 * n). */
    static double percentile(List<Double> ascending, double p)
    {
        final int n = ascending.size();
        final int rank = (int) Math.ceil(p / 100.0 * n);
        return ascending.get(Math.min(n, Math.max(1, rank)) - 1);
    }

    /**
     * The leak check's verdict on RSS (MB) read at the same settled point of each scenario run in one TAKX process
     * (review round 1 on PR #127: WebKit's memory isn't on the Java heap). A leak keeps growing: the last run's growth
     * is over {@code thresholdMb} and at least half the run before's. Warm-up and allocator retention level off. Null
     * when there is no leak; otherwise the reason. Fewer than three readings can't tell the two apart: null.
     */
    public static String rssLeak(List<Double> rss, double thresholdMb)
    {
        if (rss.size() < 3) return null;
        for (Double d : rss) if (d == null) return null;
        final int n = rss.size();
        final double last = rss.get(n - 1) - rss.get(n - 2);
        final double before = rss.get(n - 2) - rss.get(n - 3);
        if (last > thresholdMb && last >= 0.5 * before)
        {
            return "RSS still grows by " + fmt(last) + " MB in the last run (" + fmt(before) + " MB the run before; threshold "
                    + fmt(thresholdMb) + " MB)";
        }
        return null;
    }

    /** One decimal, no trailing ".0". */
    public static String fmt(double d)
    {
        final double r = Math.round(d * 10) / 10.0;
        return r == Math.rint(r) ? Long.toString((long) r) : Double.toString(r);
    }
}
