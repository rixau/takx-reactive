package dev.atakreactive.takx.example.perf;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** #103: the probe maths, nearest-rank like example/web/src/perf/stats.ts (same cases as test/stats.test.ts). */
class PerfStatsTest
{
    @Test
    void nearestRankPercentiles()
    {
        final List<Double> s = new ArrayList<>();
        for (int i = 1; i <= 10; i++) s.add((double) i);
        assertEquals(5, PerfStats.percentile(s, 50));
        assertEquals(10, PerfStats.percentile(s, 95));
        assertEquals(9, PerfStats.percentile(s, 90));
        assertEquals(7, PerfStats.percentile(List.of(7.0), 95));
    }

    @Test
    void summarizeSortsAndSkipsNonFinite()
    {
        final PerfStats.Summary s = PerfStats.summarize(Arrays.asList(3, 1, null, Double.NaN, 2, 4));
        assertEquals(4, s.n());
        assertEquals(2.5, s.mean());
        assertEquals(2, s.p50());
        assertEquals(4, s.p95());
        assertEquals(1.291, Math.round(s.sd() * 1000) / 1000.0);
        assertEquals("n=4 mean=2.5 p50=2 p95=4 max=4 sd=1.3", s.text());
        assertTrue(Double.isNaN(PerfStats.summarize(List.of(5)).sd()));
        final PerfStats.Summary none = PerfStats.summarize(List.of());
        assertEquals(0, none.n());
        assertTrue(Double.isNaN(none.mean()));
        assertEquals("n=0", none.text());
        final List<Integer> twenty = new ArrayList<>();
        for (int i = 1; i <= 20; i++) twenty.add(i);
        assertEquals(19, PerfStats.summarize(twenty).p95());
    }

    @Test
    void rssLeakNeedsGrowthThatDoesNotLevelOff()
    {
        // Warm-up: big first step, then flat.
        assertEquals(null, PerfStats.rssLeak(List.of(2300.0, 2700.0, 2720.0), 128));
        // Retention that shrinks to under half the step before: not a leak even over the threshold.
        assertEquals(null, PerfStats.rssLeak(List.of(2000.0, 2500.0, 2700.0), 128));
        // Keeps growing by about the same amount: a leak.
        assertTrue(PerfStats.rssLeak(List.of(2000.0, 2300.0, 2580.0), 128).contains("280"));
        // Fewer than three readings, or a missing one: can't tell.
        assertEquals(null, PerfStats.rssLeak(List.of(2000.0, 3000.0), 128));
        assertEquals(null, PerfStats.rssLeak(Arrays.asList(2000.0, null, 3000.0), 128));
    }

    @Test
    void comparisonOrderAlternates()
    {
        assertEquals(List.of("none", "react", "native"), PerfConfig.compareOrder(1));
        assertEquals(List.of("native", "react", "none"), PerfConfig.compareOrder(2));
        assertEquals(PerfConfig.compareOrder(1), PerfConfig.compareOrder(3));
    }

    @Test
    void probeTitles()
    {
        assertEquals(1732990000123L, LatencyTitle.sent(LatencyTitle.of(1732990000123L)));
        for (String t : Arrays.asList("LAT-", "LAT-12a", "PERF 1", "lat-5", null, "LAT-0", "LAT-123456789012345678901"))
        {
            assertEquals(0, LatencyTitle.sent(t), String.valueOf(t));
        }
        assertEquals(42, new NativeRow("u", "LAT-42", "a-f-G", 1.0, 2.0, 0).probeSent());
    }

    @Test
    void json()
    {
        assertEquals("{\n  \"a\": [1,2.5,null,\"x\\\"\"],\n  \"b\": {\"k\":1}\n}",
                PerfJson.encode(new java.util.LinkedHashMap<>(java.util.Map.of("a", Arrays.asList(1, 2.5, Double.NaN, "x\"")))) // single key
                        .replace("\n}", ",\n  \"b\": {\"k\":1}\n}"));
        assertEquals("[\n  [1,\"p\"],\n  [2,null]\n]", PerfJson.encode(List.of(Arrays.asList(1, "p"), Arrays.asList(2, null))));
    }
}
