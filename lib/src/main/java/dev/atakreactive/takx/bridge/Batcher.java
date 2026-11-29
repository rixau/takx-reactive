package dev.atakreactive.takx.bridge;

import javax.swing.Timer;
import java.util.ArrayList;
import java.util.List;

/**
 * Coalesces a stream's events into batches (spec/behavior/takx.md BHV-TX-09). A batch flushes when either of two
 * timers fires: a <b>debounce</b> that every new event re-arms, and a <b>deadline</b> armed once when the batch opens
 * and never re-armed until it flushes, so a steady feed still flushes at least every deadline (BHV-HI-15). Appending,
 * arming and swapping the batch out happen under one lock; the flush callback runs outside it, so an event arriving
 * during a flush lands in the next batch and none is lost (BHV-HI-02, BHV-CO-03).
 * <p>
 * <b>Generations</b> (review round 1 on PR #58). {@link #reset} drops the pending batch, cancels both timers and starts
 * a new generation, all under the lock. {@link #add} appends only if the caller's generation is still current, and
 * the swap hands the flush the generation the batch was collected in, read under the same lock. So whatever runs
 * between the swap and the flush (a page load and the new page's start, a stop and a start), the flush knows which
 * generation its batch belongs to, and the stream drops it on a mismatch.
 * <p>
 * Any thread may {@link #add}. With the {@link SwingScheduler} the timers fire, and the flush runs, on the EDT, where
 * a serializer may read TAKX state.
 */
final class Batcher<T>
{
    /** Schedules a one-shot task. */
    interface Scheduler
    {
        /** Runs {@code task} once after {@code delayMs}; the result cancels it if it hasn't run. */
        Cancellable schedule(long delayMs, Runnable task);
    }

    /** A scheduled task that can still be cancelled. */
    interface Cancellable
    {
        void cancel();
    }

    /** The real scheduler: a one-shot {@link Timer}, which fires on the EDT and needs no thread of its own. */
    static final class SwingScheduler implements Scheduler
    {
        static final SwingScheduler INSTANCE = new SwingScheduler();

        @Override
        public Cancellable schedule(long delayMs, Runnable task)
        {
            final Timer t = new Timer((int) Math.max(0, Math.min(Integer.MAX_VALUE, delayMs)), new TimerAction(task));
            t.setRepeats(false);
            t.start();
            return t::stop;
        }
    }

    /** The Timer's listener. A named class (TAKX's Jandex indexer refuses anonymous classes in lambdas). */
    static final class TimerAction implements java.awt.event.ActionListener
    {
        private final Runnable task;

        TimerAction(Runnable task)
        {
            this.task = task;
        }

        @Override
        public void actionPerformed(java.awt.event.ActionEvent e)
        {
            task.run();
        }
    }

    private final BatchTiming timing;
    private final Scheduler scheduler;
    /** Receives a swapped-out batch and the generation it was collected in. */
    interface Flush<T>
    {
        void accept(List<T> batch, long generation);
    }

    private final Flush<T> flush;
    /** Tests only: runs between the swap and the flush, where a race would land. */
    volatile Runnable afterSwapForTest;
    private final Object lock = new Object();

    // Guarded by lock.
    private List<T> pending = new ArrayList<>();
    private Cancellable debounce;
    private Cancellable deadline;
    private long epoch; // bumped on every swap and reset; a timer for an older epoch does nothing
    private long generation; // bumped only by reset

    Batcher(BatchTiming timing, Scheduler scheduler, Flush<T> flush)
    {
        this.timing = timing;
        this.scheduler = scheduler;
        this.flush = flush;
    }

    /**
     * Adds {@code item} to the open batch if {@code forGeneration} is still the current generation, opening a batch
     * (and arming its deadline) if there is none. Returns false, and adds nothing, if a reset came in between. Any
     * thread.
     */
    boolean add(T item, long forGeneration)
    {
        synchronized (lock)
        {
            if (forGeneration != generation) return false;
            pending.add(item);
            final long e = epoch;
            if (deadline == null) deadline = scheduler.schedule(timing.deadlineMs, () -> fire(e));
            if (debounce != null) debounce.cancel();
            debounce = scheduler.schedule(timing.debounceMs, () -> fire(e));
            return true;
        }
    }

    /** The current generation. Any thread. */
    long generation()
    {
        synchronized (lock)
        {
            return generation;
        }
    }

    /** Drops the pending batch, cancels its timers and starts a new generation; returns it. Any thread. */
    long reset()
    {
        synchronized (lock)
        {
            cancelTimers();
            pending = new ArrayList<>();
            epoch++;
            return ++generation;
        }
    }

    /** Events in the open batch. Any thread. */
    int pending()
    {
        synchronized (lock)
        {
            return pending.size();
        }
    }

    private void fire(long forEpoch)
    {
        final List<T> batch;
        final long gen;
        synchronized (lock)
        {
            if (forEpoch != epoch || pending.isEmpty()) return;
            batch = pending;
            gen = generation;
            pending = new ArrayList<>();
            cancelTimers();
            epoch++;
        }
        final Runnable hook = afterSwapForTest;
        if (hook != null) hook.run();
        flush.accept(batch, gen);
    }

    private void cancelTimers()
    {
        if (debounce != null) debounce.cancel();
        if (deadline != null) deadline.cancel();
        debounce = null;
        deadline = null;
    }
}
