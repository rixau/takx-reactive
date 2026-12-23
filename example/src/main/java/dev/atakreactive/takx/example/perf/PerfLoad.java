package dev.atakreactive.takx.example.perf;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;

/**
 * The Perf harness's load generator (#103): map items created and moved at a set rate by CoT handed to TAKX's own
 * commo receive entry ({@link CotFeed}, the example's {@code CotInjection}), which is how items arrive in the field.
 * TAKX parses each message and its importer creates or moves the marker on its CoT thread, so both panels' listeners
 * fire on TAKX's own threads, as for network CoT. Nothing is sent to the network.
 * <ul>
 * <li>{@link #create}: {@code n} friendly ground markers {@code takx-reactive-perf-<i>} titled {@code PERF <i>}, plus the
 * latency probe {@link #PROBE_UID}.</li>
 * <li>{@link #churn}: every item moved {@code hz} times a second (a small circle, so every update is a real change),
 * and the probe re-sent every {@code pingMs} with the title {@code LAT-<send ms>} ({@link LatencyTitle}). Either rate
 * may be 0. Each ping's send time, and the time it was due, go to the ping listener. With a {@code spread} (#382) the
 * moves of one period are sent in slices over that fraction of it instead of in one burst: a continuous feed, as
 * atak-reactive's {@code cot-load.py}. Each period's start, end and how late it started are kept ({@link #ticks}): a
 * period that can't finish in time shows where a backlog forms, upstream of the bridge.</li>
 * <li>{@link #remove}: stops the churn and deletes every {@code takx-reactive-perf-} item through TAKX
 * ({@link Remover}).</li>
 * </ul>
 * <b>Stopping is ordered</b> (#390): each churn is a generation, and {@link #stopChurn} ends it. Every task of a churn
 * (a period, a slice, a ping) checks its generation before each message it sends, so none sends after the stop, even
 * one queued (a slice a period was still scheduling) or already running when the stop came. {@link #remove} waits
 * for the task running at the stop to finish before it deletes anything, so nothing re-creates an item after it.
 * One thread of its own; never the EDT or the JavaFX thread.
 */
public final class PerfLoad
{
    public static final String UID_PREFIX = "takx-reactive-perf-";
    public static final String PROBE_UID = UID_PREFIX + "probe";
    static final String TYPE = "a-f-G";
    /** Stale time of every message: longer than any session, so TAKX never marks an item stale mid-run. */
    static final long STALE_SECONDS = 3_600;
    static final double BASE_LAT = 38.8977;
    static final double BASE_LNG = -77.0365;

    /** CoT into TAKX's receive path. */
    public interface CotFeed
    {
        boolean receive(String uid, String type, double lat, double lng, String callsign, long staleSeconds);
    }

    /** Deletes every map item whose uid starts with the prefix, through TAKX; returns how many. */
    public interface Remover
    {
        int remove(String uidPrefix) throws Exception;
    }

    /** A probe ping was sent at {@code sentMs}; it was due at {@code dueMs} (later if the load thread was behind). */
    public interface PingListener
    {
        void sent(long sentMs, long dueMs);
    }

    /** One move period: when it was due, when its first move started and its last ended, and how many items moved. */
    public record Tick(long dueMs, long startMs, long endMs, int items)
    {
    }

    /** A slice of a spread period: about this long. */
    static final long SLICE_MS = 20;

    private final CotFeed feed;
    private final Remover remover;
    private final PingListener pingSent;
    private final java.util.List<Tick> ticks = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final ScheduledExecutorService exec;
    private volatile int items;
    private volatile long step;
    private ScheduledFuture<?> mover; // guarded by this
    private ScheduledFuture<?> pinger; // guarded by this
    /** A spread period's slices not run yet: cancelled with the churn (they would do nothing anyway, see {@link #gen}). */
    private final java.util.Queue<ScheduledFuture<?>> slicesPending = new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** The current churn's generation; {@link #stopChurn} moves it on, which ends every task of the churn before. */
    private volatile long gen;

    public PerfLoad(CotFeed feed, Remover remover, LongConsumer pingSent)
    {
        this(feed, remover, (sent, due) -> pingSent.accept(sent));
    }

    public PerfLoad(CotFeed feed, Remover remover, PingListener pingSent)
    {
        this(feed, remover, pingSent, Executors.newSingleThreadScheduledExecutor(new Daemon()));
    }

    /** With the load thread given: one thread (tests: one that runs tasks when told). */
    PerfLoad(CotFeed feed, Remover remover, PingListener pingSent, ScheduledExecutorService exec)
    {
        this.feed = feed;
        this.remover = remover;
        this.pingSent = pingSent;
        this.exec = exec;
    }

    /** A named thread factory (Jandex). */
    static final class Daemon implements ThreadFactory
    {
        @Override
        public Thread newThread(Runnable r)
        {
            final Thread t = new Thread(r, "takx-reactive-example-perf-load");
            t.setDaemon(true);
            return t;
        }
    }

    public static String uid(int i)
    {
        return UID_PREFIX + i;
    }

    public int items()
    {
        return items;
    }

    /** Sends {@code n} items and the probe; returns how many TAKX accepted. Blocks until sent (on the load thread). */
    public int create(int n) throws Exception
    {
        return exec.submit(() -> {
            items = Math.max(0, n);
            int ok = feed.receive(PROBE_UID, TYPE, BASE_LAT, BASE_LNG, LatencyTitle.PREFIX + "0", STALE_SECONDS) ? 1 : 0;
            for (int i = 0; i < items; i++)
            {
                final double[] p = position(i, 0);
                if (feed.receive(uid(i), TYPE, p[0], p[1], "PERF " + i, STALE_SECONDS)) ok++;
            }
            return ok;
        }).get(60, TimeUnit.SECONDS);
    }

    /** Where item {@code i} is at step {@code s}: a circle of 100-300 m around its own spot. */
    static double[] position(int i, long s)
    {
        final double angle = (s / 20.0) * Math.PI * 2 + i;
        final double r = 0.001 + (i % 10) * 0.0002;
        final double lat = BASE_LAT + ((i % 40) - 20) * 0.002 + Math.sin(angle) * r;
        final double lng = BASE_LNG + ((i / 40) - 6) * 0.002 + Math.cos(angle) * r;
        return new double[] {lat, lng};
    }

    /** Starts moving every item {@code hz} times a second and pinging every {@code pingMs} (0 = off). */
    public synchronized void churn(double hz, long pingMs)
    {
        churn(hz, pingMs, 0);
    }

    /**
     * As {@link #churn(double, long)}, with each period's moves spread over {@code spread} of it (0: one burst) in
     * slices of about {@link #SLICE_MS}.
     */
    public synchronized void churn(double hz, long pingMs, double spread)
    {
        stopChurn();
        final long g = gen;
        final long t0 = System.currentTimeMillis();
        if (hz > 0)
        {
            final long period = Math.max(1, Math.round(1000 / hz));
            final int slices = (int) Math.max(1, Math.floor(spread * period / SLICE_MS));
            final long[] k = {0};
            mover = exec.scheduleAtFixedRate(() -> {
                if (gen != g) return;
                final long due = t0 + period * ++k[0];
                if (slices == 1) moveSlice(g, ++step, 0, 1, due, System.currentTimeMillis(), true);
                else spreadTick(g, ++step, slices, due);
            }, period, period, TimeUnit.MILLISECONDS);
        }
        if (pingMs > 0)
        {
            final long[] k = {0};
            pinger = exec.scheduleAtFixedRate(() -> {
                if (gen == g) ping(t0 + pingMs / 2 + pingMs * k[0]++);
            }, pingMs / 2, pingMs, TimeUnit.MILLISECONDS);
        }
    }

    /** Schedules a spread period's slices at their due times (from the period's due start) on the load thread. */
    private void spreadTick(long g, long s, int slices, long due)
    {
        final long[] first = {-1};
        slicesPending.removeIf(java.util.concurrent.Future::isDone);
        for (int j = 0; j < slices; j++)
        {
            final int slice = j;
            final long delay = Math.max(0, due + slice * SLICE_MS - System.currentTimeMillis());
            slicesPending.add(exec.schedule(() -> {
                if (first[0] < 0) first[0] = System.currentTimeMillis();
                moveSlice(g, s, slice, slices, due, first[0], slice == slices - 1);
            }, delay, TimeUnit.MILLISECONDS));
        }
    }

    /**
     * Moves the items of slice {@code slice} of {@code slices} while churn {@code g} lasts; the last one records the
     * period's {@link Tick}.
     */
    private void moveSlice(long g, long s, int slice, int slices, long due, long started, boolean last)
    {
        final int n = items;
        final int from = (int) ((long) n * slice / slices);
        final int to = (int) ((long) n * (slice + 1) / slices);
        for (int i = from; i < to; i++)
        {
            if (gen != g) return;
            final double[] p = position(i, s);
            feed.receive(uid(i), TYPE, p[0], p[1], "PERF " + i, STALE_SECONDS);
        }
        if (last) ticks.add(new Tick(due, started, System.currentTimeMillis(), n));
    }

    /** Every move period so far. */
    public java.util.List<Tick> ticks()
    {
        return java.util.List.copyOf(ticks);
    }

    public synchronized void stopChurn()
    {
        gen++; // first: from here on, no task of the churn before sends anything
        if (mover != null) mover.cancel(false);
        if (pinger != null) pinger.cancel(false);
        for (ScheduledFuture<?> f; (f = slicesPending.poll()) != null; ) f.cancel(false);
        mover = null;
        pinger = null;
    }

    /** Waits until everything queued on the load thread so far has run. */
    public void drain() throws Exception
    {
        exec.submit(() -> null).get(60, TimeUnit.SECONDS);
    }

    private void ping(long due)
    {
        final long sent = System.currentTimeMillis();
        if (feed.receive(PROBE_UID, TYPE, BASE_LAT, BASE_LNG, LatencyTitle.of(sent), STALE_SECONDS)) pingSent.sent(sent, due);
    }

    /** Stops the churn and deletes every perf item; returns how many TAKX deleted. */
    public int remove() throws Exception
    {
        stopChurn();
        drain();
        items = 0;
        return remover.remove(UID_PREFIX);
    }

    public void shutdown()
    {
        stopChurn();
        exec.shutdownNow();
    }
}
