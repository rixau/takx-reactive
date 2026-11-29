package dev.atakreactive.takx.bridge;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BHV-TX-09 with a fake clock: debounce plus deadline, atomic swap, clear. */
class BatcherTest
{
    private final FakeScheduler clock = new FakeScheduler();
    private final List<List<Integer>> flushes = new ArrayList<>();
    private final List<Long> flushTimes = new ArrayList<>();
    private final List<Long> flushGenerations = new ArrayList<>();
    private final Batcher<Integer> batcher = new Batcher<>(BatchTiming.MAP_ITEMS, clock, (b, g) -> {
        flushes.add(b);
        flushTimes.add(clock.now());
        flushGenerations.add(g);
    });

    private void add(int i)
    {
        batcher.add(i, batcher.generation());
    }

    @Test
    void aQuietBatchFlushesAfterTheDebounce()
    {
        add(1);
        clock.advance(50);
        add(2);
        clock.advance(99);
        assertEquals(List.of(), flushes);
        clock.advance(1);
        assertEquals(List.of(List.of(1, 2)), flushes);
        assertEquals(List.of(150L), flushTimes);
        assertEquals(0, clock.scheduled(), "a flush cancels both timers");
    }

    @Test
    void aSteadyFeedStillFlushesAtLeastEveryDeadline()
    {
        // One change every 20 ms for 2 s: the debounce (100 ms) never expires, the deadline (300 ms) does.
        int n = 0;
        for (long t = 0; t < 2_000; t += 20)
        {
            add(n++);
            clock.advance(20);
        }
        clock.advance(1_000);
        assertTrue(flushes.size() >= 6, "flushes: " + flushTimes);
        long last = 0;
        for (long at : flushTimes)
        {
            assertTrue(at - last <= BatchTiming.MAP_ITEMS.deadlineMs + 20, "gap before " + at + " in " + flushTimes);
            last = at;
        }
        assertEquals(n, flushes.stream().mapToInt(List::size).sum(), "no event lost");
        final List<Integer> all = new ArrayList<>();
        flushes.forEach(all::addAll);
        for (int i = 0; i < n; i++) assertEquals(i, all.get(i), "order kept");
    }

    @Test
    void anEventArrivingDuringAFlushLandsInTheNextBatch()
    {
        final List<List<Integer>> got = new ArrayList<>();
        final Batcher<Integer>[] self = new Batcher[1];
        self[0] = new Batcher<>(BatchTiming.COT, clock, (b, g) -> {
            got.add(b);
            if (got.size() == 1) self[0].add(99, self[0].generation()); // arrives while the first batch is serialized
        });
        self[0].add(1, self[0].generation());
        clock.advance(100);
        assertEquals(List.of(List.of(1)), got);
        assertEquals(1, self[0].pending());
        clock.advance(100);
        assertEquals(List.of(List.of(1), List.of(99)), got);
    }

    @Test
    void resetDropsThePendingBatchItsTimersAndOldGenerationAppends()
    {
        final long g0 = batcher.generation();
        add(1);
        add(2);
        final long g1 = batcher.reset();
        assertTrue(g1 != g0);
        assertEquals(false, batcher.add(9, g0), "an append checked before the reset is refused");
        assertEquals(0, batcher.pending());
        assertEquals(0, clock.scheduled());
        clock.advance(1_000);
        assertEquals(List.of(), flushes);
        add(3);
        clock.advance(100);
        assertEquals(List.of(List.of(3)), flushes);
        assertEquals(List.of(g1), flushGenerations, "the flush carries the batch's generation");
    }

    @Test
    void timingsHaveADeadlineAtOrAfterTheDebounce()
    {
        for (BatchTiming t : BatchTiming.values()) assertTrue(t.deadlineMs >= t.debounceMs, t.toString());
        assertEquals(100, BatchTiming.MAP_ITEMS.debounceMs);
        assertEquals(300, BatchTiming.MAP_ITEMS.deadlineMs);
    }
}
