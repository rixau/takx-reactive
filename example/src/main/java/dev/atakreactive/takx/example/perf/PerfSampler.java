package dev.atakreactive.takx.example.perf;

import javax.swing.SwingUtilities;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Samples TAKX's own process from inside it while the Perf harness runs (#103): CPU (process CPU time over wall time,
 * 100 = one core), Java heap in use, resident set size ({@code /proc/self/status} VmRSS; null where there is no
 * {@code /proc}), and how late a task posted to the EDT runs (EDT lag).
 * <p>
 * <b>Every sample lies wholly inside one phase</b> (review round 1 on PR #127): an interval starts when the previous
 * one ends or when the phase changes, and {@link #phase} closes the open interval at the boundary, so the sample
 * carries the phase that was current for all of it. The last sample of a phase is therefore shorter than
 * {@code intervalMs}; its length is in {@link Sample#durMs}. Transitions (opening and closing a panel, a GC, a
 * panel's setup) are phases of their own, named with a leading {@code ~}, which the tables leave out.
 * <p>
 * It also watches the threading rule (EDT never waits on the JavaFX thread): every {@link #WATCH_MS} it reads the
 * EDT's stack ({@link #waitsOnFx}). Never waits on the EDT or the JavaFX thread itself. Samples are capped at
 * {@link #MAX_SAMPLES}.
 */
public final class PerfSampler
{
    /** One sample over [{@code tMs - durMs}, {@code tMs}]. {@code rssMb} is null without /proc. */
    public record Sample(long tMs, long durMs, int run, String phase, double cpuPct, double heapMb, Double rssMb,
            long edtLagMs)
    {
    }

    static final long WATCH_MS = 50;
    static final int MAX_SAMPLES = 100_000;
    private static final double MB = 1024.0 * 1024.0;

    private final long intervalMs;
    private final List<Sample> samples = new CopyOnWriteArrayList<>();
    private final MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
    private final com.sun.management.OperatingSystemMXBean os = osBean();
    private final AtomicLong edtPostedAt = new AtomicLong();
    private final AtomicLong edtLastLag = new AtomicLong();
    private final AtomicLong fxWaits = new AtomicLong();
    private volatile String firstFxWait;
    private final AtomicLong fxInternal = new AtomicLong();
    private volatile String firstFxInternal;
    private volatile Thread edt;
    private final Object lock = new Object();
    // Guarded by lock: the open interval's phase, and when it and its CPU reading started.
    private int run;
    private String phase = "none";
    private long intervalStartNanos;
    private long intervalStartCpu;
    private boolean running;
    private Thread thread;
    private Thread watcher;

    public PerfSampler(long intervalMs)
    {
        this.intervalMs = Math.max(100, intervalMs);
    }

    private static com.sun.management.OperatingSystemMXBean osBean()
    {
        final java.lang.management.OperatingSystemMXBean b = ManagementFactory.getOperatingSystemMXBean();
        return b instanceof com.sun.management.OperatingSystemMXBean s ? s : null;
    }

    public long intervalMs()
    {
        return intervalMs;
    }

    /** Starts sampling (idempotent; again after {@link #stop}). */
    public void start()
    {
        synchronized (lock)
        {
            if (running) return;
            running = true;
            intervalStartNanos = System.nanoTime();
            intervalStartCpu = cpuNanos();
            SwingUtilities.invokeLater(() -> edt = Thread.currentThread());
            thread = new Thread(this::loop, "takx-reactive-example-perf-sampler");
            thread.setDaemon(true);
            thread.start();
            watcher = new Thread(this::watch, "takx-reactive-example-perf-edt-watch");
            watcher.setDaemon(true);
            watcher.start();
        }
    }

    /** Closes the open interval and stops both threads. */
    public void stop()
    {
        synchronized (lock)
        {
            if (!running) return;
            closeInterval();
            running = false;
            lock.notifyAll();
        }
        final Thread w = watcher;
        if (w != null) w.interrupt();
    }

    public boolean running()
    {
        synchronized (lock)
        {
            return running;
        }
    }

    /** Closes the open interval (tagged with the phase so far) and starts one for {@code run}/{@code phase}. */
    public void phase(int run, String phase)
    {
        synchronized (lock)
        {
            if (running) closeInterval();
            this.run = run;
            this.phase = phase == null ? "none" : phase;
            lock.notifyAll();
        }
    }

    public String currentPhase()
    {
        synchronized (lock)
        {
            return phase;
        }
    }

    public int currentRun()
    {
        synchronized (lock)
        {
            return run;
        }
    }

    public List<Sample> samples()
    {
        return List.copyOf(samples);
    }

    /** Samples of {@code run}/{@code phase}. */
    public List<Sample> samples(int run, String phase)
    {
        final List<Sample> out = new ArrayList<>();
        for (Sample s : samples) if (s.run() == run && s.phase().equals(phase)) out.add(s);
        return out;
    }

    /** Samples at least half an interval long: the ones a CPU or EDT-lag statistic should use. */
    public List<Sample> fullSamples(int run, String phase)
    {
        final List<Sample> out = new ArrayList<>();
        for (Sample s : samples(run, phase)) if (s.durMs() * 2 >= intervalMs) out.add(s);
        return out;
    }

    public long fxWaits()
    {
        return fxWaits.get();
    }

    public String firstFxWait()
    {
        return firstFxWait;
    }

    /** Times the EDT was seen waiting inside JavaFX's own code (JFXPanel), not a violation. */
    public long fxInternalWaits()
    {
        return fxInternal.get();
    }

    public String firstFxInternalWait()
    {
        return firstFxInternal;
    }

    /**
     * Heap in use right after a full GC, in MB: the least of up to six GCs 100 ms apart (until two agree), since a single
     * {@code System.gc()} sometimes returned with garbage still counted (seen in TAKX: 1651 MB against 339 MB live). Runs the GCs on the
     * calling thread: call it in a {@code ~} phase.
     */
    public double heapAfterGcMb()
    {
        double least = Double.MAX_VALUE;
        double last = Double.MAX_VALUE;
        for (int i = 0; i < 6; i++)
        {
            System.gc();
            final double used = memory.getHeapMemoryUsage().getUsed() / MB;
            least = Math.min(least, used);
            // Two full GCs in a row that agree: done. (A GC can be skipped while JavaFX/WebKit hold a JNI critical
            // region, and the load keeps allocating meanwhile.)
            if (i >= 2 && Math.abs(used - last) < 2) break;
            last = used;
            try
            {
                Thread.sleep(100);
            } catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return least;
    }

    /** Heap committed (reserved from the OS) now, in MB. */
    public double heapCommittedMb()
    {
        return memory.getHeapMemoryUsage().getCommitted() / MB;
    }

    private void loop()
    {
        while (true)
        {
            postEdtProbe();
            synchronized (lock)
            {
                if (!running) return;
                final long due = intervalStartNanos + intervalMs * 1_000_000;
                final long waitMs = (due - System.nanoTime()) / 1_000_000;
                if (waitMs > 0)
                {
                    try
                    {
                        lock.wait(waitMs);
                    } catch (InterruptedException e)
                    {
                        return;
                    }
                    continue; // woken by a phase change (interval already closed) or early: recompute
                }
                closeInterval();
            }
        }
    }

    /** Records the open interval as a sample of the current phase and opens the next. Caller holds the lock. */
    private void closeInterval()
    {
        final long now = System.nanoTime();
        final long cpu = cpuNanos();
        final long durNanos = now - intervalStartNanos;
        if (durNanos >= 1_000_000 && samples.size() < MAX_SAMPLES)
        {
            final double cpuPct = cpu < 0 || intervalStartCpu < 0 ? Double.NaN
                    : 100.0 * (cpu - intervalStartCpu) / durNanos;
            final long posted = edtPostedAt.get();
            final long lag = posted != 0 ? (now - posted) / 1_000_000 : edtLastLag.get();
            samples.add(new Sample(System.currentTimeMillis(), durNanos / 1_000_000, run, phase, cpuPct,
                    memory.getHeapMemoryUsage().getUsed() / MB, rssMb(), lag));
        }
        intervalStartNanos = now;
        intervalStartCpu = cpu;
    }

    private void postEdtProbe()
    {
        if (!edtPostedAt.compareAndSet(0, System.nanoTime())) return; // the last one hasn't run yet
        SwingUtilities.invokeLater(() -> {
            final long at = edtPostedAt.getAndSet(0);
            if (at != 0) edtLastLag.set((System.nanoTime() - at) / 1_000_000);
        });
    }

    private long cpuNanos()
    {
        return os == null ? -1 : os.getProcessCpuTime();
    }

    /** VmRSS in MB, or null where there is no /proc. */
    public static Double rssMb()
    {
        try
        {
            for (String line : Files.readAllLines(Path.of("/proc/self/status")))
            {
                if (!line.startsWith("VmRSS:")) continue;
                final String kb = line.substring(6).trim().split("\\s+")[0];
                return Long.parseLong(kb) / 1024.0;
            }
        } catch (IOException | RuntimeException e)
        {
            // not Linux
        }
        return null;
    }

    /**
     * RSS outside the Java heap, in MB: total RSS less the resident part of the heap's reservation, read from
     * {@code /proc/self/smaps} (review round 1 on PR #127: WebKit's and native memory without the GC's sawtooth; RSS
     * less the <i>committed</i> heap went negative, since committed heap isn't all resident). Null without /proc or
     * when the heap's reservation can't be found.
     */
    public static Double nonHeapRssMb()
    {
        try
        {
            final Long heapKb = heapResidentKb(Files.readAllLines(Path.of("/proc/self/smaps")), Runtime.getRuntime().maxMemory());
            final Double rss = rssMb();
            return heapKb == null || rss == null ? null : rss - heapKb / 1024.0;
        } catch (IOException | RuntimeException e)
        {
            return null;
        }
    }

    /**
     * The resident kB of the Java heap in {@code smaps}: the run of address-contiguous anonymous mappings whose total
     * size is the heap's reservation ({@code maxHeapBytes}, within 10% + 64 MB; the reservation is split where parts are
     * committed and parts aren't). Null if no run matches. Pure, for {@code PerfSamplerTest}.
     */
    static Long heapResidentKb(List<String> smaps, long maxHeapBytes)
    {
        final long maxKb = maxHeapBytes / 1024;
        long runStart = -1;
        long runEnd = -1;
        long runSizeKb = 0;
        long runRssKb = 0;
        long bestRssKb = -1;
        long curStart = -1;
        long curEnd = -1;
        boolean curAnon = false;
        long curSizeKb = 0;
        long curRssKb = 0;
        // Each mapping: header line, then "Size:", "Rss:" ... ; flush a mapping when the next header starts.
        final List<String> lines = new ArrayList<>(smaps);
        lines.add("0-0 ---p 00000000 00:00 0");
        for (String line : lines)
        {
            final int sp = line.indexOf(' ');
            final int dash = line.indexOf('-');
            final boolean header = dash > 0 && sp > dash && line.substring(0, dash).chars().allMatch(c -> Character.digit(c, 16) >= 0);
            if (header)
            {
                if (curStart >= 0)
                {
                    if (curAnon && curStart == runEnd)
                    {
                        runEnd = curEnd;
                        runSizeKb += curSizeKb;
                        runRssKb += curRssKb;
                    } else
                    {
                        if (runStart >= 0 && matches(runSizeKb, maxKb)) bestRssKb = Math.max(bestRssKb, runRssKb);
                        if (curAnon)
                        {
                            runStart = curStart;
                            runEnd = curEnd;
                            runSizeKb = curSizeKb;
                            runRssKb = curRssKb;
                        } else
                        {
                            runStart = runEnd = -1;
                            runSizeKb = runRssKb = 0;
                        }
                    }
                }
                curStart = Long.parseUnsignedLong(line.substring(0, dash), 16);
                curEnd = Long.parseUnsignedLong(line.substring(dash + 1, sp), 16);
                // Anonymous: no path after the inode column.
                final String[] f = line.trim().split("\\s+");
                curAnon = f.length <= 5;
                curSizeKb = 0;
                curRssKb = 0;
            } else if (line.startsWith("Size:"))
            {
                curSizeKb = kb(line);
            } else if (line.startsWith("Rss:"))
            {
                curRssKb = kb(line);
            }
        }
        if (runStart >= 0 && matches(runSizeKb, maxKb)) bestRssKb = Math.max(bestRssKb, runRssKb);
        return bestRssKb < 0 ? null : bestRssKb;
    }

    private static boolean matches(long sizeKb, long maxKb)
    {
        return sizeKb >= maxKb * 0.95 && sizeKb <= maxKb * 1.1 + 64 * 1024;
    }

    private static long kb(String line)
    {
        return Long.parseLong(line.replaceAll("[^0-9]", ""));
    }

    private void watch()
    {
        while (running())
        {
            try
            {
                Thread.sleep(WATCH_MS);
            } catch (InterruptedException e)
            {
                return;
            }
            final Thread t = edt;
            if (t == null) continue;
            final Thread.State st = t.getState();
            if (st != Thread.State.WAITING && st != Thread.State.TIMED_WAITING && st != Thread.State.BLOCKED) continue;
            final StackTraceElement[] stack = t.getStackTrace();
            if (waitsOnFx(stack))
            {
                if (fxWaits.incrementAndGet() == 1) firstFxWait = st + " " + top(stack, 40);
            } else if (inFx(stack))
            {
                if (fxInternal.incrementAndGet() == 1) firstFxInternal = st + " " + top(stack, 40);
            }
        }
    }

    /**
     * Whether a waiting EDT stack breaks the threading rule: it holds a JavaFX/WebKit frame and is blocked in a hand-off
     * that waits for another thread's answer ({@code runAndWait}, a future, a latch), or a takx-reactive frame (other than
     * {@link PaintClock}'s paint-pass wrapper) is on it. JavaFX's own render lock inside {@code JFXPanel}'s paint is
     * {@link #inFx} only (reported, not a violation).
     */
    static boolean waitsOnFx(StackTraceElement[] stack)
    {
        if (!inFx(stack)) return false;
        for (StackTraceElement e : stack)
        {
            final String c = e.getClassName();
            final String m = e.getMethodName();
            // PaintClock wraps every Swing paint pass during a session, so its frame sits under JFXPanel's own paint.
            if (c.startsWith("dev.atakreactive.") && !c.startsWith(PaintClock.class.getName())) return true;
            if (m.equals("runAndWait") || (c.equals("java.util.concurrent.FutureTask") && m.equals("get"))
                    || (c.equals("java.util.concurrent.CountDownLatch") && m.equals("await"))) return true;
        }
        return false;
    }

    /** Whether a JavaFX or WebKit frame is on the stack. */
    static boolean inFx(StackTraceElement[] stack)
    {
        for (StackTraceElement e : stack)
        {
            final String c = e.getClassName();
            if (c.startsWith("javafx.") || c.startsWith("com.sun.javafx.") || c.startsWith("com.sun.webkit.")) return true;
        }
        return false;
    }

    static String top(StackTraceElement[] stack, int n)
    {
        final StringBuilder b = new StringBuilder();
        for (int i = 0; i < Math.min(n, stack.length); i++) b.append(i == 0 ? "" : " < ").append(stack[i]);
        return b.toString();
    }
}
