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
        assertEquals(new PerfStats.Summary(4, 2.5, 2, 4, 4), s);
        assertEquals("n=4 mean=2.5 p50=2 p95=4 max=4", s.text());
        final PerfStats.Summary none = PerfStats.summarize(List.of());
        assertEquals(0, none.n());
        assertTrue(Double.isNaN(none.mean()));
        assertEquals("n=0", none.text());
        final List<Integer> twenty = new ArrayList<>();
        for (int i = 1; i <= 20; i++) twenty.add(i);
        assertEquals(19, PerfStats.summarize(twenty).p95());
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
