package dev.atakreactive.takx.bridge;

import javax.swing.Timer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Coalesces a stream's events into batches (spec/behavior/takx.md BHV-TX-09). A batch flushes when either of two
 * timers fires: a <b>debounce</b> that every new event re-arms, and a <b>deadline</b> armed once when the batch opens
 * and never re-armed until it flushes, so a steady feed still flushes at least every deadline (BHV-HI-15). Appending,
 * arming and swapping the batch out happen under one lock; the flush callback runs outside it, so an event arriving
 * during a flush lands in the next batch and none is lost (BHV-HI-02, BHV-CO-03). {@link #clear} drops the pending
 * batch and cancels both timers; a timer that already fired for a cleared batch does nothing.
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
    private final Consumer<List<T>> flush;
    private final Object lock = new Object();

    // Guarded by lock.
    private List<T> pending = new ArrayList<>();
    private Cancellable debounce;
    private Cancellable deadline;
    private long epoch; // bumped on every swap and clear; a timer for an older epoch does nothing

    Batcher(BatchTiming timing, Scheduler scheduler, Consumer<List<T>> flush)
    {
        this.timing = timing;
        this.scheduler = scheduler;
        this.flush = flush;
    }

    /** Adds {@code item} to the open batch, opening one (and arming its deadline) if there is none. Any thread. */
    void add(T item)
    {
        synchronized (lock)
        {
            pending.add(item);
            final long e = epoch;
            if (deadline == null) deadline = scheduler.schedule(timing.deadlineMs, () -> fire(e));
            if (debounce != null) debounce.cancel();
            debounce = scheduler.schedule(timing.debounceMs, () -> fire(e));
        }
    }

    /** Drops the pending batch, if any, and cancels its timers. Any thread. */
    void clear()
    {
        synchronized (lock)
        {
            cancelTimers();
            pending = new ArrayList<>();
            epoch++;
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
        synchronized (lock)
        {
            if (forEpoch != epoch || pending.isEmpty()) return;
            batch = pending;
            pending = new ArrayList<>();
            cancelTimers();
            epoch++;
        }
        flush.accept(batch);
    }

    private void cancelTimers()
    {
        if (debounce != null) debounce.cancel();
        if (deadline != null) deadline.cancel();
        debounce = null;
        deadline = null;
    }
}
