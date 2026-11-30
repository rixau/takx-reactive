package dev.atakreactive.takx.example.perf;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The native panel's batching (#103): the same rule as the bridge's item stream ({@code lib}'s {@code Batcher} with
 * {@code BatchTiming.MAP_ITEMS}), so the native panel and the React panel pay the same delivery delay and the
 * difference between them is the WebView. A batch flushes when either of two timers fires: a <b>debounce</b> of
 * {@link #DEBOUNCE_MS} that every change re-arms, and a <b>deadline</b> of {@link #DEADLINE_MS} armed once when the
 * batch opens, so a steady feed still flushes at least every deadline. Changes are folded per uid (the latest row
 * wins; a removal drops the row), as {@code MapItemsBatch} folds the bridge's. {@code NativeBatchTimingTest} fails
 * if these values drift from the bridge's.
 * <p>
 * Any thread may {@link #put} or {@link #remove}; with {@link SwingScheduler} the timers fire, and the flush runs,
 * on the EDT, as the bridge's do.
 */
public final class NativeBatcher
{
    /** {@code BatchTiming.MAP_ITEMS.debounceMs}. */
    public static final long DEBOUNCE_MS = 100;
    /** {@code BatchTiming.MAP_ITEMS.deadlineMs}. */
    public static final long DEADLINE_MS = 300;

    /** Schedules a one-shot task; the result cancels it. */
    public interface Scheduler
    {
        Runnable schedule(long delayMs, Runnable task);
    }

    /** One-shot {@link javax.swing.Timer}s: they fire on the EDT. */
    public static final class SwingScheduler implements Scheduler
    {
        @Override
        public Runnable schedule(long delayMs, Runnable task)
        {
            final javax.swing.Timer t = new javax.swing.Timer((int) delayMs, new TimerAction(task));
            t.setRepeats(false);
            t.start();
            return t::stop;
        }
    }

    /** A named class (TAKX's Jandex indexer refuses anonymous classes declared in lambdas). */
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

    /** Receives a folded batch: uid -> the latest row, or null for a removal. */
    public interface Flush
    {
        void accept(Map<String, NativeRow> batch);
    }

    private final Scheduler scheduler;
    private final Flush flush;
    private final Object lock = new Object();
    // Guarded by lock.
    private Map<String, NativeRow> pending = new LinkedHashMap<>();
    private Runnable debounce;
    private Runnable deadline;
    private long epoch;

    public NativeBatcher(Scheduler scheduler, Flush flush)
    {
        this.scheduler = scheduler;
        this.flush = flush;
    }

    /** An added or changed item, read when seen. Any thread. */
    public void put(NativeRow row)
    {
        add(row.uid(), row);
    }

    /** A removed item. Any thread. */
    public void remove(String uid)
    {
        add(uid, null);
    }

    private void add(String uid, NativeRow row)
    {
        synchronized (lock)
        {
            pending.remove(uid); // keep arrival order of the latest change
            pending.put(uid, row);
            final long e = epoch;
            if (deadline == null) deadline = scheduler.schedule(DEADLINE_MS, () -> fire(e));
            if (debounce != null) debounce.run();
            debounce = scheduler.schedule(DEBOUNCE_MS, () -> fire(e));
        }
    }

    /** Drops the open batch and its timers. Any thread. */
    public void reset()
    {
        synchronized (lock)
        {
            cancel();
            pending = new LinkedHashMap<>();
            epoch++;
        }
    }

    private void fire(long forEpoch)
    {
        final Map<String, NativeRow> batch;
        synchronized (lock)
        {
            if (forEpoch != epoch || pending.isEmpty()) return;
            batch = pending;
            pending = new LinkedHashMap<>();
            cancel();
            epoch++;
        }
        flush.accept(batch);
    }

    private void cancel()
    {
        if (debounce != null) debounce.run();
        if (deadline != null) deadline.run();
        debounce = null;
        deadline = null;
    }
}
