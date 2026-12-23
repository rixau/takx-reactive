package dev.atakreactive.takx.example.perf;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Where every probe ping sent in a React phase went (#390): delivered to the page, coalesced away, or lost.
 * <p>
 * The probe is one uid, so the bridge's per-uid coalescing at flush can replace a ping with a later one. That is
 * counted only on evidence, never as "sent minus delivered": a ping that didn't reach the page is <b>coalesced</b> when,
 * in the same run, the delivered pings just before it ({@code h}) and just after it ({@code j}) came in consecutive
 * page batches ({@code j}'s batch count at most one above {@code h}'s, {@link PerfSession.Latency#batches}). It reached
 * the bridge after {@code h}'s batch flushed (else it would have replaced {@code h}) and before {@code j} (the feed is
 * one thread, in order), and no batch flushed in between, so it sat in the batch that carried {@code j} and was
 * replaced there. Anything else (batches flushed between {@code h} and {@code j}, no delivered ping after it, none
 * before it in the run) is <b>lost</b>.
 * <p>
 * Only the phase's own pings are judged, but their neighbours are looked for among all the run's pings (review round 2
 * on #395): the first ping of a phase may be coalesced into the second while the one before it was delivered in the
 * phase before (a {@code ~settle-...} transition), and the last into the first ping of the {@code ~drain-...} after it.
 */
public final class PingAccount
{
    /** The tally for one phase; {@code lostSentMs}: the send times of the lost pings, in order. */
    public record Result(int sent, int delivered, int painted, int coalesced, int lost, List<Long> lostSentMs)
    {
    }

    private PingAccount()
    {
    }

    /**
     * Accounts for the pings sent in {@code phase}, from all the session's {@code pings} and the React panel's
     * {@code samples} of them (every phase: the neighbours may be outside it). A sample with {@code stage1Ms >= 0} means
     * the ping reached the page; {@code paintMs >= 0}, that it was painted.
     */
    public static Result of(String phase, Collection<PerfSession.Ping> pings, Collection<PerfSession.Latency> samples)
    {
        // run -> sent ms -> the page's batch count when it was delivered, or null (not delivered); and the judged ones
        final Map<Integer, TreeMap<Long, Long>> byRun = new TreeMap<>();
        final Map<Integer, java.util.Set<Long>> judged = new TreeMap<>();
        for (PerfSession.Ping p : pings)
        {
            byRun.computeIfAbsent(p.run(), k -> new TreeMap<>()).put(p.sentMs(), null);
            if (p.phase().equals(phase)) judged.computeIfAbsent(p.run(), k -> new java.util.HashSet<>()).add(p.sentMs());
        }
        int painted = 0;
        for (PerfSession.Latency l : samples)
        {
            final TreeMap<Long, Long> run = byRun.get(l.run());
            if (run == null || !run.containsKey(l.sentMs())) continue;
            if (l.stage1Ms() >= 0) run.put(l.sentMs(), l.batches());
            if (l.paintMs() >= 0 && judged.getOrDefault(l.run(), java.util.Set.of()).contains(l.sentMs())) painted++;
        }
        int sent = 0;
        int delivered = 0;
        int coalesced = 0;
        final List<Long> lost = new ArrayList<>();
        for (Map.Entry<Integer, TreeMap<Long, Long>> r : byRun.entrySet())
        {
            final TreeMap<Long, Long> run = r.getValue();
            final java.util.Set<Long> mine = judged.getOrDefault(r.getKey(), java.util.Set.of());
            for (Map.Entry<Long, Long> e : run.entrySet())
            {
                if (!mine.contains(e.getKey())) continue;
                sent++;
                if (e.getValue() != null)
                {
                    delivered++;
                    continue;
                }
                final Long before = deliveredBatch(run, e.getKey(), false);
                final Long after = deliveredBatch(run, e.getKey(), true);
                if (before != null && after != null && after <= before + 1) coalesced++;
                else lost.add(e.getKey());
            }
        }
        return new Result(sent, delivered, painted, coalesced, lost.size(), List.copyOf(lost));
    }

    /**
     * The stress sets' ping check for {@code prefix}'s set ({@code deadline} or {@code saturation}), on {@code phase}'s
     * tally; throws {@link AssertionError}. Nothing may be lost in either set. The deadline sweep also needs every ping
     * painted while the deadline is below the ping interval (two pings can't share a batch then), and at a longer one
     * every delivered ping. Saturation reports how many got through, and needs at least one.
     */
    public static void check(String prefix, String phase, Result a, long deadlineMs, long pingMs)
    {
        if (pingMs <= 0) return;
        expect(a.lost() == 0, a.lost() + " of " + a.sent() + " pings sent in " + phase + " lost (neither delivered nor"
                + " coalesced into the next one's batch), sent at " + a.lostSentMs());
        if (prefix.equals("deadline"))
        {
            if (deadlineMs > 0 && deadlineMs < pingMs) expect(a.painted() == a.sent(), "the React panel painted " + a.painted()
                    + " of " + a.sent() + " pings (deadline " + deadlineMs + " ms, pings every " + pingMs + " ms: every one must be painted)");
            else expect(a.painted() == a.delivered(), "the React panel painted " + a.painted() + " of " + a.delivered() + " pings delivered");
        } else
        {
            expect(a.delivered() > 0, "no ping reached the page in " + phase + " (" + a.sent() + " sent)");
        }
    }

    private static void expect(boolean ok, String failure)
    {
        if (!ok) throw new AssertionError(failure);
    }

    /** The batch count of the nearest delivered ping sent after (or before) {@code sentMs}, or null. */
    private static Long deliveredBatch(TreeMap<Long, Long> run, long sentMs, boolean after)
    {
        for (Map.Entry<Long, Long> e = after ? run.higherEntry(sentMs) : run.lowerEntry(sentMs); e != null;
                e = after ? run.higherEntry(e.getKey()) : run.lowerEntry(e.getKey()))
        {
            if (e.getValue() != null) return e.getValue();
        }
        return null;
    }
}
