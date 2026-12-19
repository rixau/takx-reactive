package dev.atakreactive.takx.javafx;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The host event routing table shared by every runtime copy in the JVM (#298, #302): {@code topic -> subscribers}, so
 * a page or plugin in one copy gets the events another copy's publishers send. Only routing lives here; validation,
 * canonical JSON, rate limits and pause queues stay in each copy (spec/behavior/hostevents.md).
 * <p>
 * Subscriptions are {@link HostRegistration}s held weakly: a copy whose class loader is dropped leaves no subscriber
 * behind. Fan-out takes a snapshot under the lock and delivers outside it, on the publishing thread, in subscription
 * order; nothing here waits, and no lock is held while a subscriber runs.
 */
final class HostEventTable
{
    static final HostEventTable INSTANCE = new HostEventTable();

    private final Map<String, List<WeakReference<HostRegistration>>> table = new HashMap<>(); // guarded by itself

    HostRegistration subscribe(String topic, HostEventSubscriber subscriber)
    {
        Objects.requireNonNull(topic, "topic");
        Objects.requireNonNull(subscriber, "subscriber");
        synchronized (table)
        {
            final List<WeakReference<HostRegistration>> subs = table.computeIfAbsent(topic, k -> new ArrayList<>());
            subs.removeIf(r -> dead(r.get()));
            for (WeakReference<HostRegistration> r : subs)
            {
                final HostRegistration reg = r.get();
                if (reg != null && reg.target() == subscriber) return reg; // idempotent (BHV-HE-05)
            }
            final HostRegistration[] self = new HostRegistration[1];
            final HostRegistration reg = new HostRegistration(subscriber, () -> remove(topic, self[0]));
            self[0] = reg;
            subs.add(new WeakReference<>(reg));
            return reg;
        }
    }

    private void remove(String topic, HostRegistration reg)
    {
        synchronized (table)
        {
            final List<WeakReference<HostRegistration>> subs = table.get(topic);
            if (subs == null) return;
            subs.removeIf(r -> r.get() == reg || dead(r.get()));
            if (subs.isEmpty()) table.remove(topic);
        }
    }

    /** Delivers to every open subscriber of exactly {@code topic}; returns how many it was handed to. Any thread. */
    int publish(String topic, String payload, String from, String panel, Object source)
    {
        Objects.requireNonNull(topic, "topic");
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(source, "source");
        final List<HostRegistration> snapshot = new ArrayList<>();
        synchronized (table)
        {
            final List<WeakReference<HostRegistration>> subs = table.get(topic);
            if (subs == null) return 0;
            subs.removeIf(r -> dead(r.get()));
            if (subs.isEmpty())
            {
                table.remove(topic);
                return 0;
            }
            for (WeakReference<HostRegistration> r : subs)
            {
                final HostRegistration reg = r.get();
                if (reg != null) snapshot.add(reg);
            }
        }
        int n = 0;
        for (HostRegistration reg : snapshot)
        {
            if (!reg.isOpen()) continue; // closed during this fan-out
            try
            {
                ((HostEventSubscriber) reg.target()).deliver(topic, payload, from, panel, source);
                n++;
            } catch (RuntimeException e)
            {
                TakxJavaFx.log.warn("[takx-reactive-javafx] host event {}: delivery to a subscriber failed", topic, e);
            }
        }
        return n;
    }

    /** Open subscribers of {@code topic}. Any thread. */
    int subscribers(String topic)
    {
        synchronized (table)
        {
            final List<WeakReference<HostRegistration>> subs = table.get(topic);
            if (subs == null) return 0;
            subs.removeIf(r -> dead(r.get()));
            if (subs.isEmpty()) table.remove(topic);
            return subs.size();
        }
    }

    /** Tests: topics with an entry (open or not yet expunged). */
    int topics()
    {
        synchronized (table)
        {
            return table.size();
        }
    }

    private static boolean dead(HostRegistration reg)
    {
        return reg == null || !reg.isOpen();
    }
}
