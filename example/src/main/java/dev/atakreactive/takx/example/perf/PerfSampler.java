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
 * {@code /proc}), and how late a task posted to the EDT runs (EDT lag). Each sample is tagged with the run and phase
 * current when it was taken ({@link #phase}).
 * <p>
 * It also watches the threading rule (EDT never waits on the JavaFX thread): every {@link #WATCH_MS} it reads the
 * EDT's stack, and a stack that is parked or waiting with a JavaFX or WebKit frame on it counts as a violation
 * ({@link #fxWaits}, first stack kept). Never waits on the EDT or the JavaFX thread itself.
 */
public final class PerfSampler
{
    /** One sample. {@code rssMb} is null without /proc. */
    public record Sample(long tMs, int run, String phase, double cpuPct, double heapMb, Double rssMb, long edtLagMs)
    {
    }

    static final long WATCH_MS = 50;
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
    private volatile int run;
    private volatile String phase = "none";
    private volatile boolean running;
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

    /** Starts sampling (idempotent). */
    public synchronized void start()
    {
        if (running) return;
        running = true;
        SwingUtilities.invokeLater(() -> edt = Thread.currentThread());
        thread = new Thread(this::loop, "takx-reactive-example-perf-sampler");
        thread.setDaemon(true);
        thread.start();
        watcher = new Thread(this::watch, "takx-reactive-example-perf-edt-watch");
        watcher.setDaemon(true);
        watcher.start();
    }

    public synchronized void stop()
    {
        running = false;
        if (thread != null) thread.interrupt();
        if (watcher != null) watcher.interrupt();
    }

    /** Tags later samples with {@code run} and {@code phase}. Any thread. */
    public void phase(int run, String phase)
    {
        this.run = run;
        this.phase = phase == null ? "none" : phase;
    }

    public String currentPhase()
    {
        return phase;
    }

    public int currentRun()
    {
        return run;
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

    /** Heap in use right after a full GC, in MB: the leak check's reading. Runs a GC on the calling thread. */
    public double heapAfterGcMb()
    {
        System.gc();
        return memory.getHeapMemoryUsage().getUsed() / MB;
    }

    private void loop()
    {
        long lastCpu = cpuNanos();
        long lastWall = System.nanoTime();
        while (running)
        {
            postEdtProbe();
            try
            {
                Thread.sleep(intervalMs);
            } catch (InterruptedException e)
            {
                return;
            }
            final long cpu = cpuNanos();
            final long wall = System.nanoTime();
            final double cpuPct = cpu < 0 || lastCpu < 0 ? Double.NaN : 100.0 * (cpu - lastCpu) / Math.max(1, wall - lastWall);
            lastCpu = cpu;
            lastWall = wall;
            final long posted = edtPostedAt.get();
            // Still not run: it is at least this late.
            final long lag = posted != 0 ? (System.nanoTime() - posted) / 1_000_000 : edtLastLag.get();
            samples.add(new Sample(System.currentTimeMillis(), run, phase, cpuPct,
                    memory.getHeapMemoryUsage().getUsed() / MB, rssMb(), lag));
        }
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
    static Double rssMb()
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

    private void watch()
    {
        while (running)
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
                if (fxWaits.incrementAndGet() == 1) firstFxWait = st + " " + top(stack, 12);
            } else if (inFx(stack))
            {
                if (fxInternal.incrementAndGet() == 1) firstFxInternal = st + " " + top(stack, 12);
            }
        }
    }

    /**
     * Whether a waiting EDT stack breaks the threading rule: it holds a JavaFX/WebKit frame and is blocked in a hand-off
     * that waits for another thread's answer ({@code runAndWait}, a future, a latch), or a takx-reactive frame is the one
     * waiting. JavaFX's own short lock inside {@code JFXPanel}'s paint is {@link #inFx} only (reported, not a violation).
     */
    static boolean waitsOnFx(StackTraceElement[] stack)
    {
        if (!inFx(stack)) return false;
        for (StackTraceElement e : stack)
        {
            final String c = e.getClassName();
            final String m = e.getMethodName();
            if (c.startsWith("dev.atakreactive.")) return true;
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
