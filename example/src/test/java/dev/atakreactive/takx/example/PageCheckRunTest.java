package dev.atakreactive.takx.example;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** #11: page check runs wait per check, and a check that never reports is failed by name, keeping the others. */
class PageCheckRunTest
{
    private static final List<PageCheckRun.Planned> PLAN = PageCheckRun.parsePlan("a 1000\nhangs 2000\nc 1000");

    @Test
    void parsesThePlanAndSkipsBadLines()
    {
        assertEquals(List.of(new PageCheckRun.Planned("x", 5), new PageCheckRun.Planned("y", 10)),
                PageCheckRun.parsePlan("x 5\n\nbad\nz notanumber\ny 10\n"));
        assertTrue(PageCheckRun.parsePlan(null).isEmpty());
    }

    @Test
    void waitsPerCheckNotForTheWholeSet()
    {
        // One result in: the next check ('hangs') gets its own 2000 ms deadline + slack, measured from that result.
        assertNull(PageCheckRun.stopReason(PLAN, 1, false, 6_999, 5_000)); // hangs: 2000 + 5000
        final String stop = PageCheckRun.stopReason(PLAN, 1, false, 7_001, 5_000);
        assertNotNull(stop);
        assertTrue(stop.contains("'hangs'") && stop.contains("2000 ms"), stop);
        // A long set is fine as long as results keep coming.
        assertNull(PageCheckRun.stopReason(PageCheckRun.parsePlan("a 1000\n".repeat(500)), 499, false, 10, 5_000));
    }

    @Test
    void stopsWhenDoneOrEverythingReported()
    {
        assertEquals("", PageCheckRun.stopReason(PLAN, 1, true, 0, 0));
        assertEquals("", PageCheckRun.stopReason(PLAN, 3, false, 0, 0));
    }

    @Test
    void namesEveryCheckThatNeverReportedAndKeepsTheRest()
    {
        final List<PageCheckRun.Result> got = List.of(new PageCheckRun.Result("r", "a", "pass", "ok", 3));
        final List<PageCheckRun.Result> all = PageCheckRun.complete("r", PLAN, got, "no result from 'hangs'");
        assertEquals(3, all.size());
        assertEquals("pass", all.get(0).status());
        assertEquals("hangs", all.get(1).id());
        assertEquals("fail", all.get(1).status());
        assertTrue(all.get(1).detail().contains("never reported") && all.get(1).detail().contains("'hangs'"));
        assertEquals("c", all.get(2).id());
        assertEquals("fail", all.get(2).status());
    }
}
