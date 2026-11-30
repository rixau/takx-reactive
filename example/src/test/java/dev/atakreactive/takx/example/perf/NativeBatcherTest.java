package dev.atakreactive.takx.example.perf;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** #103: the native panel batches like the bridge's item stream: debounce re-armed, deadline armed once, per-uid fold. */
class NativeBatcherTest
{
    /** A clock the test advances; tasks fire in time order. */
    static final class FakeScheduler implements NativeBatcher.Scheduler
    {
        record Task(long at, Runnable run, boolean[] cancelled)
        {
        }

        long now;
        final List<Task> tasks = new ArrayList<>();

        @Override
        public Runnable schedule(long delayMs, Runnable task)
        {
            final boolean[] c = {false};
            tasks.add(new Task(now + delayMs, task, c));
            return () -> c[0] = true;
        }

        void advance(long ms)
        {
            final long end = now + ms;
            while (true)
            {
                Task next = null;
                for (Task t : tasks) if (!t.cancelled()[0] && t.at() <= end && (next == null || t.at() < next.at())) next = t;
                if (next == null) break;
                tasks.remove(next);
                now = next.at();
                next.run().run();
            }
            now = end;
            for (Iterator<Task> it = tasks.iterator(); it.hasNext(); ) if (it.next().cancelled()[0]) it.remove();
        }
    }

    private static NativeRow row(String uid, String title)
    {
        return new NativeRow(uid, title, "a-f-G", 1.0, 2.0, 0);
    }

    @Test
    void quietFeedFlushesAfterTheDebounce()
    {
        final FakeScheduler s = new FakeScheduler();
        final List<Map<String, NativeRow>> flushed = new ArrayList<>();
        final NativeBatcher b = new NativeBatcher(s, flushed::add);
        b.put(row("a", "1"));
        s.advance(NativeBatcher.DEBOUNCE_MS - 1);
        assertTrue(flushed.isEmpty());
        s.advance(1);
        assertEquals(1, flushed.size());
    }

    @Test
    void steadyFeedStillFlushesAtTheDeadline()
    {
        final FakeScheduler s = new FakeScheduler();
        final List<Long> at = new ArrayList<>();
        final NativeBatcher b = new NativeBatcher(s, m -> at.add(s.now));
        // A change every 50 ms keeps re-arming the debounce; only the deadline can flush.
        for (int i = 0; i < 20; i++)
        {
            b.put(row("a", "v" + i));
            s.advance(50);
        }
        // The change at a flush opens the next batch, so flushes come exactly a deadline apart.
        assertEquals(List.of(NativeBatcher.DEADLINE_MS, 2 * NativeBatcher.DEADLINE_MS, 3 * NativeBatcher.DEADLINE_MS), at.subList(0, 3));
    }

    @Test
    void foldsPerUidLatestWinsAndRemovalDropsTheRow()
    {
        final FakeScheduler s = new FakeScheduler();
        final List<Map<String, NativeRow>> flushed = new ArrayList<>();
        final NativeBatcher b = new NativeBatcher(s, flushed::add);
        b.put(row("a", "1"));
        b.put(row("b", "1"));
        b.put(row("a", "2"));
        b.remove("b");
        s.advance(NativeBatcher.DEADLINE_MS);
        assertEquals(1, flushed.size());
        assertEquals(List.of("a", "b"), List.copyOf(flushed.get(0).keySet()));
        assertEquals("2", flushed.get(0).get("a").title());
        assertNull(flushed.get(0).get("b"));
    }

    @Test
    void resetDropsTheOpenBatch()
    {
        final FakeScheduler s = new FakeScheduler();
        final List<Map<String, NativeRow>> flushed = new ArrayList<>();
        final NativeBatcher b = new NativeBatcher(s, flushed::add);
        b.put(row("a", "1"));
        b.reset();
        s.advance(1_000);
        assertTrue(flushed.isEmpty());
    }
}
