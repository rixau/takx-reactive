package dev.atakreactive.takx.bridge;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** A fake clock for {@link Batcher}: tasks run, on the test thread, only when {@link #advance} passes their time. */
final class FakeScheduler implements Batcher.Scheduler
{
    private final List<Task> tasks = new ArrayList<>();
    private long now;
    private long seq;
    /**
     * If set, runs once, on the cancelling thread, at the start of the next {@link Batcher.Cancellable#cancel} (a
     * batch swap cancels its timers inside the {@link Batcher}'s lock, so another thread can be made to act there).
     */
    volatile Runnable onNextCancel;

    private final class Task implements Batcher.Cancellable
    {
        final long at;
        final long order;
        final Runnable run;
        boolean cancelled;

        Task(long at, long order, Runnable run)
        {
            this.at = at;
            this.order = order;
            this.run = run;
        }

        @Override
        public void cancel()
        {
            final Runnable hook = onNextCancel;
            if (hook != null)
            {
                onNextCancel = null;
                hook.run();
            }
            cancelled = true;
        }
    }

    @Override
    public synchronized Batcher.Cancellable schedule(long delayMs, Runnable task)
    {
        final Task t = new Task(now + delayMs, seq++, task);
        tasks.add(t);
        return t;
    }

    long now()
    {
        return now;
    }

    /** Moves the clock forward by {@code ms}, running every due task in time order. */
    void advance(long ms)
    {
        final long until = now + ms;
        while (true)
        {
            final Task next;
            synchronized (this)
            {
                tasks.removeIf(t -> t.cancelled);
                next = tasks.stream().filter(t -> t.at <= until)
                        .min(Comparator.<Task>comparingLong(t -> t.at).thenComparingLong(t -> t.order)).orElse(null);
                if (next == null)
                {
                    now = until;
                    return;
                }
                tasks.remove(next);
                now = Math.max(now, next.at);
            }
            next.run.run();
        }
    }

    /** Live (not cancelled) scheduled tasks. */
    synchronized int scheduled()
    {
        return (int) tasks.stream().filter(t -> !t.cancelled).count();
    }
}
