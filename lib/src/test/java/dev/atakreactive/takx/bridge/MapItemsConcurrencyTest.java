package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Concurrent mutation of the map item stream (#382 item 9; atak-reactive spec BHV-MI-26, BHV-MI-41): 500 items changed,
 * added and removed from several background threads (TAKX's CoT threads) while the EDT removes items too and batches
 * flush and are delivered as they would be. After quiescence, the store the page builds from the delivered batches,
 * exactly as the SDK's {@code MapItemStore} applies them (removed, then updated, then added), must equal a fresh
 * {@code getMapItemsSnapshot}. A change lost between threads, appended to a batch already swapped out, or an update
 * delivered after its item's removal makes them differ.
 */
class MapItemsConcurrencyTest
{
    static final int ITEMS = 500;
    static final int THREADS = 4;
    static final int CHANGES_PER_THREAD = 4_000;

    @RepeatedTest(5)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void theDeliveredStoreEqualsAFreshSnapshotAfterConcurrentMutation() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        final List<List<FakeMapItemsHost.State>> owned = new ArrayList<>();
        for (int t = 0; t < THREADS; t++) owned.add(new ArrayList<>());
        for (int i = 0; i < ITEMS; i++)
        {
            // Each item is changed by one thread only (as TAKX's per-item CoT handling), so the fake's plain fields are
            // never written by two threads; removals by the EDT race every thread.
            owned.get(i % THREADS).add(r.host.marker("item-" + i, 38.0 + i * 1e-3, -77.0, "T" + i));
        }
        r.bridge.startMapItemStream();
        r.settle();

        // The page: seeded from a snapshot once the stream runs (the SDK's order), then every delivered batch applied.
        final Map<String, Object> store = new LinkedHashMap<>();
        for (Object o : (List<?>) Json.parse(r.bridge.getMapItemsSnapshot())) store.put(uid(o), o);
        assertEquals(ITEMS, store.size());
        final ConcurrentLinkedQueue<String> violations = new ConcurrentLinkedQueue<>();
        final int[] batches = {0};

        final AtomicBoolean done = new AtomicBoolean();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final CountDownLatch start = new CountDownLatch(1);
        final List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < THREADS; t++)
        {
            final int id = t;
            threads.add(new Thread(() -> {
                try
                {
                    start.await();
                    mutate(r.host, owned.get(id), id);
                } catch (Throwable e)
                {
                    failure.compareAndSet(null, e);
                }
            }, "mutator-" + t));
        }
        // The EDT removes items while the mutators change them (BHV-MI-41's race: update off the EDT, removal on it).
        final Thread remover = new Thread(() -> {
            try
            {
                start.await();
                final Random rnd = new Random(7);
                for (int k = 0; k < 60 && !done.get(); k++)
                {
                    final List<FakeMapItemsHost.State> mine = owned.get(rnd.nextInt(THREADS));
                    final FakeMapItemsHost.State s;
                    synchronized (mine)
                    {
                        s = mine.isEmpty() ? null : mine.get(rnd.nextInt(mine.size()));
                    }
                    if (s != null) Edt.run(() -> r.host.disappear(s));
                    Thread.sleep(1);
                }
            } catch (Throwable e)
            {
                failure.compareAndSet(null, e);
            }
        }, "edt-remover");
        threads.add(remover);
        // Batches flush on the EDT (the Swing timers' thread) and are delivered while the mutation goes on.
        final Thread flusher = new Thread(() -> {
            try
            {
                start.await();
                while (!done.get())
                {
                    Edt.run(() -> r.scheduler.advance(50));
                    apply(store, r.target.deliver(), violations, batches);
                }
            } catch (Throwable e)
            {
                failure.compareAndSet(null, e);
            }
        }, "flusher");
        threads.forEach(Thread::start);
        flusher.start();
        start.countDown();
        for (Thread t : threads) t.join();
        done.set(true);
        flusher.join();
        if (failure.get() != null) throw new AssertionError("a thread failed", failure.get());

        // Quiescence: everything queued to the EDT has run, every open batch flushed and delivered.
        r.settle();
        Edt.run(() -> r.scheduler.advance(10_000));
        apply(store, r.target.deliver(), violations, batches);
        assertEquals(0, r.bridge.domains.mapItems.stream.pending(), "nothing left in the open batch");

        assertTrue(violations.isEmpty(), "BHV-MI-41: " + violations);
        assertTrue(batches[0] > 1, "the mutation spanned several batches: " + batches[0]);
        final Map<String, Object> fresh = new LinkedHashMap<>();
        for (Object o : (List<?>) Json.parse(r.bridge.getMapItemsSnapshot())) fresh.put(uid(o), o);
        assertFalse(fresh.isEmpty());
        final List<String> missing = fresh.keySet().stream().filter(u -> !store.containsKey(u)).sorted().toList();
        final List<String> extra = store.keySet().stream().filter(u -> !fresh.containsKey(u)).sorted().toList();
        assertTrue(missing.isEmpty() && extra.isEmpty(), "the delivered store differs from the map: missing " + missing
                + ", removed from the map but still delivered " + extra);
        for (Map.Entry<String, Object> e : fresh.entrySet())
        {
            assertEquals(e.getValue(), store.get(e.getKey()), "item " + e.getKey() + " as delivered vs as on the map");
        }
    }

    /** One background thread: moves and retitles its items, and now and then removes one and adds a new one. */
    private static void mutate(FakeMapItemsHost host, List<FakeMapItemsHost.State> mine, int id)
    {
        final Random rnd = new Random(1_000 + id);
        int added = 0;
        for (int k = 0; k < CHANGES_PER_THREAD; k++)
        {
            final FakeMapItemsHost.State s;
            synchronized (mine)
            {
                if (mine.isEmpty()) return;
                s = mine.get(rnd.nextInt(mine.size()));
            }
            if (k % 97 == 0)
            {
                synchronized (mine)
                {
                    mine.remove(s);
                }
                host.disappear(s);
                final FakeMapItemsHost.State n = host.marker("new-" + id + "-" + added++, 39.0 + rnd.nextDouble(), -78.0, "N");
                host.appear(n);
                synchronized (mine)
                {
                    mine.add(n);
                }
                continue;
            }
            move(host, s, rnd, "T" + k);
        }
        // A last change of every item this thread holds, all threads at once: each item's final state is set here, so
        // a change lost now leaves the page with an older state than the map's.
        final List<FakeMapItemsHost.State> last;
        synchronized (mine)
        {
            last = new ArrayList<>(mine);
        }
        for (FakeMapItemsHost.State s : last) move(host, s, rnd, "last");
    }

    private static void move(FakeMapItemsHost host, FakeMapItemsHost.State s, Random rnd, String title)
    {
        s.lat = 38.0 + rnd.nextDouble();
        s.lng = -77.0 - rnd.nextDouble();
        s.title = title;
        host.change(s);
    }

    /** Applies delivered mapItemsChanged payloads as MapItemStore.handleEvent does: removed, updated, added. */
    @SuppressWarnings("unchecked")
    private static void apply(Map<String, Object> store, List<String> delivered, ConcurrentLinkedQueue<String> violations,
            int[] batches)
    {
        for (String s : delivered)
        {
            if (!s.startsWith("mapItemsChanged ")) continue;
            batches[0]++;
            final Map<String, Object> b = (Map<String, Object>) Json.parse(s.substring("mapItemsChanged ".length()));
            final List<Object> removed = (List<Object>) b.get("removed");
            final List<Object> updated = (List<Object>) b.get("updated");
            final List<Object> added = (List<Object>) b.get("added");
            for (Object u : updated)
            {
                if (removed.contains(uid(u))) violations.add(uid(u) + " in removed and updated of one batch");
            }
            for (Object u : removed) store.remove((String) u);
            for (Object o : updated) store.put(uid(o), o);
            for (Object o : added) store.put(uid(o), o);
        }
    }

    @SuppressWarnings("unchecked")
    private static String uid(Object item)
    {
        return (String) ((Map<String, Object>) item).get("uid");
    }
}
