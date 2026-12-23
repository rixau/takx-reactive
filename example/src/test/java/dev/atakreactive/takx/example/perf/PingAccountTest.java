package dev.atakreactive.takx.example.perf;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #390: a probe ping that didn't reach the page counts as coalesced only on evidence (the delivered pings around it came
 * in consecutive page batches), never as "sent minus delivered"; anything else is lost. The stress sets' check fails on
 * a lost ping, and the deadline sweep on a ping not painted.
 */
class PingAccountTest
{
    static final String PHASE = "deadline-react";

    static List<PerfSession.Ping> pings(int run, long... sent)
    {
        final List<PerfSession.Ping> l = new ArrayList<>();
        for (long s : sent) l.add(new PerfSession.Ping(run, PHASE, s, s));
        return l;
    }

    /** A React sample of the ping sent at {@code sent}: reached the page with batch number {@code batch}, painted. */
    static PerfSession.Latency got(int run, long sent, long batch)
    {
        return new PerfSession.Latency(run, PHASE, "react", sent, 40, 45, 60, 70, batch);
    }

    static PerfSession.Latency unpainted(int run, long sent, long batch)
    {
        return new PerfSession.Latency(run, PHASE, "react", sent, 40, 45, 60, -1, batch);
    }

    @Test
    void everyPingDelivered()
    {
        final PingAccount.Result r = PingAccount.of(PHASE, pings(1, 1000, 2000, 3000), List.of(got(1, 1000, 3), got(1, 2000, 6), got(1, 3000, 9)));
        assertEquals(new PingAccount.Result(3, 3, 3, 0, 0, List.of()), r);
    }

    @Test
    void coalescedWhenTheNeighboursCameInConsecutiveBatches()
    {
        // 2000 wasn't reported; 1000 came in batch 5 and 3000 in batch 6: 2000 sat in batch 6 and was replaced there.
        final PingAccount.Result r = PingAccount.of(PHASE, pings(1, 1000, 2000, 3000), List.of(got(1, 1000, 5), got(1, 3000, 6)));
        assertEquals(new PingAccount.Result(3, 2, 2, 1, 0, List.of()), r);
    }

    @Test
    void lostWhenBatchesFlushedInBetween()
    {
        // Batches 6 and 7 flushed between 1000's and 3000's: 2000 could have been in one of them, and wasn't.
        final PingAccount.Result r = PingAccount.of(PHASE, pings(1, 1000, 2000, 3000), List.of(got(1, 1000, 5), got(1, 3000, 8)));
        assertEquals(new PingAccount.Result(3, 2, 2, 0, 1, List.of(2000L)), r);
    }

    @Test
    void lostWithNoDeliveredPingAfterOrBefore()
    {
        // The issue's case: one ping of many reaches the page. Sent minus delivered would call 89 of 90 coalesced.
        final long[] sent = new long[90];
        for (int i = 0; i < sent.length; i++) sent[i] = 1000L * (i + 1);
        final PingAccount.Result r = PingAccount.of(PHASE, pings(1, sent), List.of(got(1, 1000, 3)));
        assertEquals(90, r.sent());
        assertEquals(1, r.delivered());
        assertEquals(0, r.coalesced());
        assertEquals(89, r.lost());
        // Nothing before the first ping of a run to compare with: lost, not coalesced.
        assertEquals(new PingAccount.Result(2, 1, 1, 0, 1, List.of(1000L)), PingAccount.of(PHASE, pings(1, 1000, 2000), List.of(got(1, 2000, 4))));
    }

    static PerfSession.Ping ping(int run, String phase, long sent)
    {
        return new PerfSession.Ping(run, phase, sent, sent);
    }

    static PerfSession.Latency got(int run, String phase, long sent, long batch)
    {
        return new PerfSession.Latency(run, phase, "react", sent, 40, 45, 60, 70, batch);
    }

    @Test
    void thePhasesFirstPingCoalescedIntoTheSecond()
    {
        // Review round 2: the delivered ping before it was sent in the transition before the phase.
        final List<PerfSession.Ping> sent = List.of(ping(1, "~settle-" + PHASE, 1000), ping(1, PHASE, 2000), ping(1, PHASE, 3000));
        final PingAccount.Result r = PingAccount.of(PHASE, sent, List.of(got(1, "~settle-" + PHASE, 1000, 5), got(1, PHASE, 3000, 6)));
        assertEquals(new PingAccount.Result(2, 1, 1, 1, 0, List.of()), r);
    }

    @Test
    void thePhasesLastPingCoalescedIntoTheDrainsFirst()
    {
        // The delivered ping after it was sent in the ~drain transition; the drain's own undelivered ping isn't judged.
        final String drain = "~drain-" + PHASE;
        final List<PerfSession.Ping> sent = List.of(ping(1, PHASE, 1000), ping(1, PHASE, 2000), ping(1, drain, 3000), ping(1, drain, 4000));
        final PingAccount.Result r = PingAccount.of(PHASE, sent, List.of(got(1, PHASE, 1000, 5), got(1, drain, 3000, 6)));
        assertEquals(new PingAccount.Result(2, 1, 1, 1, 0, List.of()), r);
        // With batches flushed in between, the same ping is lost.
        assertEquals(new PingAccount.Result(2, 1, 1, 0, 1, List.of(2000L)),
                PingAccount.of(PHASE, sent, List.of(got(1, PHASE, 1000, 5), got(1, drain, 3000, 8))));
    }

    @Test
    void runsAreAccountedApart()
    {
        // Run 2's first ping isn't coalesced into run 1's batches: the neighbours must be in its own run.
        final List<PerfSession.Ping> sent = new ArrayList<>(pings(1, 1000, 2000));
        sent.addAll(pings(2, 50_000, 51_000));
        final PingAccount.Result r = PingAccount.of(PHASE, sent, List.of(got(1, 1000, 5), got(1, 2000, 6), got(2, 51_000, 7)));
        assertEquals(new PingAccount.Result(4, 3, 3, 0, 1, List.of(50_000L)), r);
    }

    @Test
    void samplesForOtherPingsAndUnpaintedOnesAreNotCounted()
    {
        final PingAccount.Result r = PingAccount.of(PHASE, pings(1, 1000, 2000), List.of(unpainted(1, 1000, 2), got(1, 2000, 4), got(1, 9999, 5), got(2, 1000, 1)));
        assertEquals(new PingAccount.Result(2, 2, 1, 0, 0, List.of()), r);
    }

    private static PingAccount.Result r(int sent, int delivered, int painted, int coalesced, int lost)
    {
        return new PingAccount.Result(sent, delivered, painted, coalesced, lost, List.of());
    }

    @Test
    void deadlineSweepNeedsEveryPingPainted()
    {
        assertDoesNotThrow(() -> PingAccount.check("deadline", PHASE, r(90, 90, 90, 0, 0), 150, 1300));
        // The issue's case: 1 painted of 90, the rest "coalesced" by subtraction. It must fail however they're counted.
        final AssertionError e = assertThrows(AssertionError.class, () -> PingAccount.check("deadline", PHASE, r(90, 1, 1, 0, 89), 150, 1300));
        assertTrue(e.getMessage().contains("89 of 90 pings"), e.getMessage());
        assertThrows(AssertionError.class, () -> PingAccount.check("deadline", PHASE, r(90, 1, 1, 89, 0), 150, 1300));
        // A deadline as long as the ping interval lets two pings share a batch: coalesced ones pass, lost ones don't.
        assertDoesNotThrow(() -> PingAccount.check("deadline", PHASE, r(90, 60, 60, 30, 0), 2000, 1300));
        assertThrows(AssertionError.class, () -> PingAccount.check("deadline", PHASE, r(90, 60, 60, 29, 1), 2000, 1300));
        assertThrows(AssertionError.class, () -> PingAccount.check("deadline", PHASE, r(90, 60, 59, 30, 0), 2000, 1300));
    }

    @Test
    void saturationReportsCoalescingButFailsOnLoss()
    {
        assertDoesNotThrow(() -> PingAccount.check("saturation", "saturation-react", r(90, 10, 10, 80, 0), 300, 1300));
        assertThrows(AssertionError.class, () -> PingAccount.check("saturation", "saturation-react", r(90, 89, 89, 0, 1), 300, 1300));
        assertThrows(AssertionError.class, () -> PingAccount.check("saturation", "saturation-react", r(5, 0, 0, 0, 5), 300, 1300));
        // No probe: nothing to check.
        assertDoesNotThrow(() -> PingAccount.check("saturation", "saturation-react", r(0, 0, 0, 0, 0), 300, 0));
    }

    @Test
    void theIssuesCaseFailsEndToEnd()
    {
        // 1 painted of 90 sent, from the raw records to the check.
        final long[] sent = new long[90];
        for (int i = 0; i < sent.length; i++) sent[i] = 1300L * (i + 1);
        final PingAccount.Result a = PingAccount.of(PHASE, pings(1, sent), List.of(got(1, 1300, 3)));
        assertThrows(AssertionError.class, () -> PingAccount.check("deadline", PHASE, a, 300, 1300));
        assertThrows(AssertionError.class, () -> PingAccount.check("saturation", "saturation-react", a, 300, 1300));
    }
}
