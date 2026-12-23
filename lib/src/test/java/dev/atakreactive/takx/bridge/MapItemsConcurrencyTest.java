package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Concurrent mutation of the map item stream (#382 item 9, #391; atak-reactive spec BHV-MI-26, BHV-MI-41). Every test
 * checks one thing: the store the page builds from the delivered batches, applied exactly as the SDK's
 * {@code MapItemStore} applies them (removed, then updated, then added), equals a fresh {@code getMapItemsSnapshot}.
 * <p>
 * The three races that can break that are forced, one interleaving each, with the fakes' hooks and latches, so each
 * test fails on every run if its guard is gone (#391 has the mutation results):
 * <ul>
 * <li>an update that passed the on-map check, paused right after the check or while being serialized, when the item is
 * removed: the removal must wait for it ({@code MapItemsDomain}'s change lock, which holds the check, the
 * serialization and the append), or the update is delivered after the removal and re-adds the item;</li>
 * <li>a change enqueued while a batch is swapped out, from another thread inside the swap and on the flushing thread
 * right after it: it must land, whole, in the next batch ({@code Batcher}'s atomic swap), or it is lost;</li>
 * <li>a change notified after its item left the map: it must be dropped (the on-map check, BHV-MI-25), or it re-adds
 * the item.</li>
 * </ul>
 * The randomized stress test only claims what it checks: after many threads change, add and remove items while
 * batches flush, nothing is left in the open batch and the delivered store equals the map. Its race windows are
 * narrow, so it is a smoke test for lost or misordered changes, not proof of any one guard.
 */
class MapItemsConcurrencyTest
{
    static final int ITEMS = 500;
    static final int THREADS = 4;
    static final int CHANGES_PER_THREAD = 4_000;
    /** A mutator releases one EDT removal every this many changes (paces the remover without sleeping). */
    static final int CHANGES_PER_REMOVAL = 250;
    static final int REMOVALS = 60;
    /** How long a forced interleaving waits for a thread to reach its point before the test fails. */
    static final long WAIT_MS = 10_000;

    // --- forced interleavings

    /** Update serialized, then removal, then update published: the removal waits for the update (the change lock). */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void anUpdateSerializedWhenItsItemIsRemovedIsNeverDeliveredAfterTheRemoval() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        final FakeMapItemsHost.State m = r.host.marker("m", 38.0, -77.0, "A");
        r.host.marker("k", 38.1, -77.1, "K");
        final Map<String, Object> store = startAndSeed(r);

        final CountDownLatch serializing = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread updater = new Thread(() -> {
            try
            {
                m.title = "B";
                r.host.change(m);
            } catch (Throwable e)
            {
                failure.compareAndSet(null, e);
            }
        }, "updater");
        r.host.duringRead = () -> {
            if (Thread.currentThread() != updater) return;
            serializing.countDown(); // past the on-map check, serializing m
            awaitOrFail(release, failure);
        };
        updater.start();
        assertTrue(serializing.await(WAIT_MS, TimeUnit.MILLISECONDS), "the update reached its serialization");

        // TAKX takes m off the map, then notifies the removal (on its own thread here, so the EDT can still flush).
        final Thread remover = new Thread(() -> {
            try
            {
                r.host.disappear(m);
            } catch (Throwable e)
            {
                failure.compareAndSet(null, e);
            }
        }, "remover");
        remover.start();
        awaitBlockedOnOrDone(remover, changeLock(r));
        // Whatever reached the stream so far is flushed and delivered: without the lock, the removal alone.
        deliverInto(r, store);

        release.countDown();
        join(updater);
        join(remover);
        if (failure.get() != null) throw new AssertionError("a thread failed", failure.get());
        deliverInto(r, store);

        assertStoreIsTheMap(r, store);
        assertFalse(store.containsKey("m"), "m was removed");
    }

    /**
     * Update checked (on the map), then removal, then update appended: the on-map check and the append are one step
     * under the change lock, so the removal can't slip in between and flush first (review round 2 on PR #396).
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aRemovalCannotLandBetweenAnUpdatesOnMapCheckAndItsAppend() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        final FakeMapItemsHost.State m = r.host.marker("m", 38.0, -77.0, "A");
        r.host.marker("k", 38.1, -77.1, "K");
        final Map<String, Object> store = startAndSeed(r);

        final CountDownLatch checked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread updater = new Thread(() -> {
            try
            {
                m.title = "B";
                r.host.change(m);
            } catch (Throwable e)
            {
                failure.compareAndSet(null, e);
            }
        }, "updater");
        r.host.afterIsOnMap = () -> {
            if (Thread.currentThread() != updater) return;
            r.host.afterIsOnMap = null;
            checked.countDown(); // the update has seen m on the map
            awaitOrFail(release, failure);
        };
        updater.start();
        assertTrue(checked.await(WAIT_MS, TimeUnit.MILLISECONDS), "the update reached its on-map check");

        final Thread remover = new Thread(() -> {
            try
            {
                r.host.disappear(m);
            } catch (Throwable e)
            {
                failure.compareAndSet(null, e);
            }
        }, "remover");
        remover.start();
        awaitBlockedOnOrDone(remover, changeLock(r));
        // Without the check under the lock, the removal is appended now and flushed alone.
        deliverInto(r, store);

        release.countDown();
        join(updater);
        join(remover);
        if (failure.get() != null) throw new AssertionError("a thread failed", failure.get());
        deliverInto(r, store);

        assertStoreIsTheMap(r, store);
        assertFalse(store.containsKey("m"), "m was removed");
    }

    /** A change from another thread while the flush swaps the batch out (inside the swap's lock) is not lost. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aChangeEnqueuedDuringTheSwapLandsInTheNextBatch() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        final FakeMapItemsHost.State a = r.host.marker("a", 38.0, -77.0, "A");
        final FakeMapItemsHost.State b = r.host.marker("b", 38.1, -77.1, "B");
        final Map<String, Object> store = startAndSeed(r);

        a.title = "A2";
        r.host.change(a); // opens the batch the flush will swap out
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicReference<Thread> adder = new AtomicReference<>();
        final Object batcherLock = batcherLock(r);
        // The swap cancels the batch's timers; the first cancel runs this, on the flushing thread, mid-swap.
        r.scheduler.onNextCancel = () -> {
            final Thread t = new Thread(() -> {
                try
                {
                    b.title = "during swap";
                    r.host.change(b);
                } catch (Throwable e)
                {
                    failure.compareAndSet(null, e);
                }
            }, "adder");
            adder.set(t);
            t.start();
            try
            {
                awaitBlockedOnOrDone(t, batcherLock);
            } catch (Throwable e)
            {
                failure.compareAndSet(null, e);
            }
        };
        deliverInto(r, store);
        assertTrue(adder.get() != null, "the flush swapped a batch out");
        join(adder.get());
        if (failure.get() != null) throw new AssertionError("a thread failed", failure.get());
        deliverInto(r, store);

        assertEquals(0, r.bridge.domains.mapItems.stream.pending(), "nothing left in the open batch");
        assertStoreIsTheMap(r, store);
        assertEquals("during swap", title(store, "b"));
        assertEquals("A2", title(store, "a"));
    }

    /** A change on the flushing thread between the swap and the flush is not lost (nor cleared with the old batch). */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aChangeEnqueuedRightAfterTheSwapLandsInTheNextBatch() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        final FakeMapItemsHost.State a = r.host.marker("a", 38.0, -77.0, "A");
        final FakeMapItemsHost.State b = r.host.marker("b", 38.1, -77.1, "B");
        final Map<String, Object> store = startAndSeed(r);

        a.title = "A2";
        r.host.change(a);
        final AtomicBoolean ran = new AtomicBoolean();
        final Batcher<MapItemsBatch.Change> batcher = r.bridge.domains.mapItems.stream.batcher();
        batcher.afterSwapForTest = () -> {
            batcher.afterSwapForTest = null;
            ran.set(true);
            b.title = "after swap";
            r.host.change(b);
        };
        deliverInto(r, store);
        assertTrue(ran.get(), "the flush swapped a batch out");
        deliverInto(r, store);

        assertEquals(0, r.bridge.domains.mapItems.stream.pending(), "nothing left in the open batch");
        assertStoreIsTheMap(r, store);
        assertEquals("after swap", title(store, "b"));
        assertEquals("A2", title(store, "a"));
    }

    /** A change notified after its item's removal has been delivered is dropped (BHV-MI-25: the on-map check). */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aChangeNotifiedAfterItsItemLeftTheMapIsDropped() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        final FakeMapItemsHost.State m = r.host.marker("m", 38.0, -77.0, "A");
        r.host.marker("k", 38.1, -77.1, "K");
        final Map<String, Object> store = startAndSeed(r);

        Edt.run(() -> r.host.disappear(m));
        deliverInto(r, store);
        assertFalse(store.containsKey("m"));
        // TAKX's object outlives its removal; a CoT thread still holding it changes it and notifies.
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread late = new Thread(() -> {
            try
            {
                m.title = "late";
                r.host.change(m);
            } catch (Throwable e)
            {
                failure.compareAndSet(null, e);
            }
        }, "late-change");
        late.start();
        join(late);
        if (failure.get() != null) throw new AssertionError("a thread failed", failure.get());
        deliverInto(r, store);

        assertStoreIsTheMap(r, store);
        assertFalse(store.containsKey("m"), "m was removed");
    }

    // --- randomized stress

    @RepeatedTest(3)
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
        final Map<String, Object> store = startAndSeed(r);
        assertEquals(ITEMS, store.size());
        final ConcurrentLinkedQueue<String> violations = new ConcurrentLinkedQueue<>();
        final int[] batches = {0};

        final AtomicBoolean done = new AtomicBoolean();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final CountDownLatch start = new CountDownLatch(1);
        final Semaphore removalsDue = new Semaphore(0);
        final AtomicInteger mutatorsLeft = new AtomicInteger(THREADS);
        final List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < THREADS; t++)
        {
            final int id = t;
            threads.add(new Thread(() -> {
                try
                {
                    start.await();
                    mutate(r.host, owned.get(id), id, removalsDue);
                } catch (Throwable e)
                {
                    failure.compareAndSet(null, e);
                } finally
                {
                    mutatorsLeft.decrementAndGet();
                }
            }, "mutator-" + t));
        }
        // The EDT removes items while the mutators change them (BHV-MI-41's race: update off the EDT, removal on it),
        // paced by the mutators' progress.
        final Thread remover = new Thread(() -> {
            try
            {
                start.await();
                final Random rnd = new Random(7);
                int k = 0;
                while (k < REMOVALS)
                {
                    if (!removalsDue.tryAcquire(20, TimeUnit.MILLISECONDS))
                    {
                        if (mutatorsLeft.get() == 0) break;
                        continue;
                    }
                    k++;
                    final List<FakeMapItemsHost.State> mine = owned.get(rnd.nextInt(THREADS));
                    final FakeMapItemsHost.State s;
                    synchronized (mine)
                    {
                        s = mine.isEmpty() ? null : mine.get(rnd.nextInt(mine.size()));
                    }
                    if (s != null) Edt.run(() -> r.host.disappear(s));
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
        for (Thread t : threads) join(t);
        done.set(true);
        join(flusher);
        if (failure.get() != null) throw new AssertionError("a thread failed", failure.get());

        // Quiescence: everything queued to the EDT has run, every open batch flushed and delivered.
        r.settle();
        Edt.run(() -> r.scheduler.advance(10_000));
        apply(store, r.target.deliver(), violations, batches);
        assertEquals(0, r.bridge.domains.mapItems.stream.pending(), "nothing left in the open batch");

        assertTrue(violations.isEmpty(), "BHV-MI-41: " + violations);
        assertTrue(batches[0] > 1, "the mutation spanned several batches: " + batches[0]);
        assertStoreIsTheMap(r, store);
    }

    /** One background thread: moves and retitles its items, and now and then removes one and adds a new one. */
    private static void mutate(FakeMapItemsHost host, List<FakeMapItemsHost.State> mine, int id, Semaphore removalsDue)
    {
        final Random rnd = new Random(1_000 + id);
        int added = 0;
        for (int k = 0; k < CHANGES_PER_THREAD; k++)
        {
            if (k % CHANGES_PER_REMOVAL == 0) removalsDue.release();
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

    // --- helpers

    /** Starts the stream and seeds the page's store from a snapshot, as the SDK does. */
    private static Map<String, Object> startAndSeed(MapItemsRig r) throws Exception
    {
        r.bridge.startMapItemStream();
        r.settle();
        final Map<String, Object> store = new LinkedHashMap<>();
        for (Object o : (List<?>) Json.parse(r.bridge.getMapItemsSnapshot())) store.put(uid(o), o);
        return store;
    }

    /** Flushes whatever the stream holds (on the EDT, as the Swing timers do) and applies what the page gets. */
    private static void deliverInto(MapItemsRig r, Map<String, Object> store) throws Exception
    {
        Edt.run(() -> r.scheduler.advance(10_000));
        final ConcurrentLinkedQueue<String> violations = new ConcurrentLinkedQueue<>();
        apply(store, r.target.deliver(), violations, new int[1]);
        assertTrue(violations.isEmpty(), "BHV-MI-41: " + violations);
    }

    private static void assertStoreIsTheMap(MapItemsRig r, Map<String, Object> store)
    {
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

    @SuppressWarnings("unchecked")
    private static String title(Map<String, Object> store, String uid)
    {
        final Object o = store.get(uid);
        return o == null ? null : (String) ((Map<String, Object>) o).get("title");
    }

    private static Object changeLock(MapItemsRig r) throws Exception
    {
        return field(r.bridge.domains.mapItems, MapItemsDomain.class, "changeLock");
    }

    private static Object batcherLock(MapItemsRig r) throws Exception
    {
        return field(r.bridge.domains.mapItems.stream.batcher(), Batcher.class, "lock");
    }

    private static Object field(Object owner, Class<?> type, String name) throws Exception
    {
        final Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    /**
     * Waits until {@code t} is blocked entering {@code lock}'s monitor (the guard holds it back) or has finished (no
     * guard held it). Fails if it does neither within {@link #WAIT_MS}.
     */
    private static void awaitBlockedOnOrDone(Thread t, Object lock)
    {
        final int id = System.identityHashCode(lock);
        final long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
        while (System.nanoTime() < until)
        {
            if (t.getState() == Thread.State.TERMINATED) return;
            if (t.getState() == Thread.State.BLOCKED)
            {
                final ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(t.getId());
                final LockInfo li = info == null ? null : info.getLockInfo();
                if (li != null && li.getIdentityHashCode() == id && info.getThreadState() == Thread.State.BLOCKED) return;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError(t.getName() + " neither blocked on the lock nor finished within " + WAIT_MS + " ms: "
                + t.getState());
    }

    private static void awaitOrFail(CountDownLatch l, AtomicReference<Throwable> failure)
    {
        try
        {
            if (!l.await(WAIT_MS, TimeUnit.MILLISECONDS)) failure.compareAndSet(null, new AssertionError("not released"));
        } catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            failure.compareAndSet(null, e);
        }
    }

    private static void join(Thread t) throws InterruptedException
    {
        t.join(WAIT_MS * 3);
        if (t.isAlive()) throw new AssertionError(t.getName() + " still running");
    }
}
