package dev.atakreactive.takx.example.perf;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.Delayed;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #390: stopping the churn is ordered. No task of a stopped churn sends a message after the stop, whether it was
 * queued after the stop cancelled the pending ones (a period still scheduling its slices) or already running. The load
 * thread is a {@link Manual} one, so the interleavings are exact: no sleeps, no real timers.
 */
class PerfLoadStopTest
{
    /** Every message the load sent, and how many after {@link #stopped}. */
    private final List<String> sent = new ArrayList<>();
    private int afterStop;
    private boolean stopped;
    private Runnable onMove = () -> {
    };

    private PerfLoad load(Manual exec)
    {
        return new PerfLoad((uid, type, lat, lng, callsign, stale) -> {
            sent.add(uid);
            if (stopped) afterStop++;
            if (!uid.equals(PerfLoad.PROBE_UID)) onMove.run();
            return true;
        }, prefix -> 0, (s, d) -> {
        }, exec);
    }

    @Test
    void aSliceScheduledAfterTheStopSendsNothing() throws Exception
    {
        final Manual exec = new Manual();
        final PerfLoad load = load(exec);
        load.create(4);
        sent.clear();
        // 1 Hz, spread 0.08 of the 1000 ms period: 4 slices of 20 ms, one item each.
        load.churn(1, 0, 0.08);
        final Manual.Task mover = exec.periodic.get(0);
        // The stop comes while the period is scheduling its slices: after the first, before the second is queued.
        exec.onSchedule = n -> {
            if (n == 2)
            {
                load.stopChurn();
                stopped = true;
            }
        };
        mover.run();
        exec.onSchedule = n -> {
        };
        exec.runOneShots();
        assertTrue(stopped);
        assertEquals(0, afterStop, "slices of the stopped churn moved items after the stop: " + sent);
        load.remove();
        exec.runOneShots();
        assertEquals(0, afterStop, "items moved after remove(): " + sent);
    }

    @Test
    void aSliceRunningAtTheStopSendsNoMore() throws Exception
    {
        final Manual exec = new Manual();
        final PerfLoad load = load(exec);
        load.create(4);
        sent.clear();
        // 1 Hz, spread 0.04: 2 slices of 2 items. The stop comes from another thread while the first slice is sending.
        load.churn(1, 0, 0.04);
        exec.periodic.get(0).run();
        onMove = () -> {
            if (!stopped)
            {
                stopped = true;
                load.stopChurn();
            }
        };
        exec.runOneShots();
        assertEquals(1, sent.size(), "one move before the stop: " + sent);
        assertEquals(0, afterStop, "the running slice kept sending after the stop: " + sent);
    }

    @Test
    void aNewChurnDoesNotRunTheOldOnesSlices() throws Exception
    {
        final Manual exec = new Manual();
        final PerfLoad load = load(exec);
        load.create(4);
        sent.clear();
        load.churn(1, 0, 0.08);
        final Manual.Task oldMover = exec.periodic.get(0);
        exec.onSchedule = n -> {
            if (n == 1) load.churn(0, 0, 0); // restarted with no moves while the old period queues its slices
        };
        oldMover.run();
        exec.onSchedule = n -> {
        };
        exec.runOneShots();
        assertEquals(List.of(), sent, "the old churn's slices moved items after the restart");
    }

    /**
     * A load thread that runs nothing by itself: {@code submit} runs at once (on the caller, as the one load thread
     * would), scheduled tasks wait for {@link #runOneShots} or a {@link Task#run} of a periodic one.
     */
    static final class Manual extends AbstractExecutorService implements ScheduledExecutorService
    {
        final List<Task> oneShots = new ArrayList<>();
        final List<Task> periodic = new ArrayList<>();
        java.util.function.IntConsumer onSchedule = n -> {
        };
        private int scheduled;

        static final class Task extends FutureTask<Object> implements ScheduledFuture<Object>
        {
            private final boolean repeats;

            Task(Callable<Object> c, boolean repeats)
            {
                super(c);
                this.repeats = repeats;
            }

            @Override
            public void run()
            {
                if (isCancelled()) return;
                if (repeats) runAndReset();
                else super.run();
            }

            @Override
            public long getDelay(TimeUnit unit)
            {
                return 0;
            }

            @Override
            public int compareTo(Delayed o)
            {
                return 0;
            }
        }

        /** Runs every one-shot task queued so far and those they queue, in order; cancelled ones don't run. */
        void runOneShots()
        {
            while (!oneShots.isEmpty()) oneShots.remove(0).run();
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit)
        {
            return schedule(Executors.callable(command), delay, unit);
        }

        @Override
        public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit)
        {
            @SuppressWarnings("unchecked")
            final Task t = new Task((Callable<Object>) callable, false);
            oneShots.add(t);
            onSchedule.accept(++scheduled);
            @SuppressWarnings("unchecked")
            final ScheduledFuture<V> f = (ScheduledFuture<V>) (ScheduledFuture<?>) t;
            return f;
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit)
        {
            final Task t = new Task(Executors.callable(command), true);
            periodic.add(t);
            return t;
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit)
        {
            return scheduleAtFixedRate(command, initialDelay, delay, unit);
        }

        @Override
        public void execute(Runnable command)
        {
            command.run();
        }

        @Override
        public void shutdown()
        {
        }

        @Override
        public List<Runnable> shutdownNow()
        {
            return List.of();
        }

        @Override
        public boolean isShutdown()
        {
            return false;
        }

        @Override
        public boolean isTerminated()
        {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit)
        {
            return true;
        }
    }
}
