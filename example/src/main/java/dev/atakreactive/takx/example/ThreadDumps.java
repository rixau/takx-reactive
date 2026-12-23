package dev.atakreactive.takx.example;

import dev.atakreactive.takx.example.perf.FrameRedaction;

import java.io.IOException;
import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.MonitorInfo;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * In-process thread dumps for the headless checks' watchdog (#41): what the EDT, the JavaFX thread and the check
 * thread are doing when a check is stuck. Uses {@link ThreadMXBean} only, so it works where no JDK tool can attach.
 * Never touches the EDT or the JavaFX thread.
 */
final class ThreadDumps
{
    /**
     * Logged (in the TAKX log) to ask {@code scripts/takx-session.sh} for a {@code jcmd} thread dump of TAKX, which
     * also shows class initialisation waits that {@link ThreadMXBean} can't name.
     */
    static final String SESSION_DUMP_MARKER = "[takx-session:thread-dump]";
    static final String EDT_PREFIX = "AWT-EventQueue";
    static final String FX_THREAD = "JavaFX Application Thread";
    private static final int SUMMARY_FRAMES = 4;

    private ThreadDumps()
    {
    }

    /**
     * Writes every thread's state, full stack and held locks, plus the JVM's own deadlock detection, to
     * {@code <dir>/threads-<tag>.txt}. Returns the file's path, or why it couldn't be written. Not redacted: a local
     * diagnostic in the session directory, never a results file ({@link #summary} is the part that is, #389).
     */
    static String write(Path dir, String tag, String reason)
    {
        final Path file = dir.resolve("threads-" + tag + ".txt");
        try
        {
            Files.createDirectories(dir);
            Files.writeString(file, render(reason), StandardCharsets.UTF_8);
            return file.toString();
        } catch (IOException | RuntimeException e)
        {
            return "not written (" + e + ")";
        }
    }

    static String render(String reason)
    {
        final ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        final StringBuilder b = new StringBuilder();
        b.append("# ").append(reason).append("\n# ").append(Instant.now()).append(", pid ")
                .append(ProcessHandle.current().pid()).append("\n");
        final long[] deadlocked = mx.isSynchronizerUsageSupported() ? mx.findDeadlockedThreads()
                : mx.findMonitorDeadlockedThreads();
        b.append("# JVM-detected deadlock (monitors and locks only, not class initialisation): ")
                .append(deadlocked == null ? "none" : deadlocked.length + " threads").append("\n\n");
        for (ThreadInfo t : mx.dumpAllThreads(mx.isObjectMonitorUsageSupported(), mx.isSynchronizerUsageSupported()))
        {
            appendThread(b, t);
        }
        return b.toString();
    }

    private static void appendThread(StringBuilder b, ThreadInfo t)
    {
        b.append('"').append(t.getThreadName()).append("\" #").append(t.getThreadId())
                .append(t.isDaemon() ? " daemon" : "").append(" ").append(t.getThreadState());
        if (t.getLockName() != null) b.append(" on ").append(t.getLockName());
        if (t.getLockOwnerName() != null)
        {
            b.append(" owned by \"").append(t.getLockOwnerName()).append("\" #").append(t.getLockOwnerId());
        }
        b.append('\n');
        final StackTraceElement[] stack = t.getStackTrace();
        final MonitorInfo[] monitors = t.getLockedMonitors();
        for (int i = 0; i < stack.length; i++)
        {
            b.append("\tat ").append(stack[i]).append('\n');
            for (MonitorInfo m : monitors)
            {
                if (m.getLockedStackDepth() == i) b.append("\t- locked ").append(m).append('\n');
            }
        }
        final LockInfo[] syncs = t.getLockedSynchronizers();
        if (syncs.length > 0)
        {
            b.append("\tLocked synchronizers:\n");
            for (LockInfo l : syncs) b.append("\t- ").append(l).append('\n');
        }
        b.append('\n');
    }

    /**
     * One line: state and top frames of the EDT, the JavaFX thread and {@code also} (the stuck thread, may be null),
     * e.g. {@code EDT AWT-EventQueue-0 RUNNABLE at java.lang.Class.forName0 < ... ; JavaFX thread ...}.
     */
    static String summary(Thread also)
    {
        final ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        final List<String> parts = new ArrayList<>();
        ThreadInfo edt = null;
        ThreadInfo fx = null;
        ThreadInfo other = null;
        for (ThreadInfo t : mx.dumpAllThreads(false, false))
        {
            if (t.getThreadName().startsWith(EDT_PREFIX) && edt == null) edt = t;
            else if (t.getThreadName().equals(FX_THREAD)) fx = t;
            else if (also != null && t.getThreadId() == also.getId()) other = t;
        }
        parts.add("EDT " + describe(edt));
        parts.add("JavaFX thread " + describe(fx));
        if (also != null)
        {
            parts.add("thread " + (other != null ? describe(other) : FrameRedaction.thread(also.getName()) + " not running"));
        }
        return String.join("; ", parts);
    }

    private static boolean isJdk(String className)
    {
        return className.startsWith("java.") || className.startsWith("jdk.") || className.startsWith("sun.");
    }

    static String describe(ThreadInfo t)
    {
        if (t == null) return "not running";
        // Goes into the results file: thread names, locks and frames are redacted (#389).
        final StringBuilder b = new StringBuilder(FrameRedaction.thread(t.getThreadName())).append(' ')
                .append(t.getThreadState());
        if (t.getLockName() != null) b.append(" on ").append(FrameRedaction.lock(t.getLockName()));
        if (t.getLockOwnerName() != null) b.append(" held by ").append(FrameRedaction.thread(t.getLockOwnerName()));
        return b.append(frames(t.getStackTrace())).toString();
    }

    /**
     * The top frame, then the first frames outside the JDK: where it waits, and whose code made it wait. The summary
     * goes into the results file, so frames outside the JDK, JavaFX and takx-reactive are redacted (#389).
     */
    static String frames(StackTraceElement[] s)
    {
        final StringBuilder b = new StringBuilder();
        int shown = 0;
        for (int i = 0; i < s.length && shown < SUMMARY_FRAMES; i++)
        {
            if (i > 0 && isJdk(s[i].getClassName())) continue;
            b.append(shown == 0 ? " at " : " < ").append(FrameRedaction.allowed(s[i])
                    ? s[i].getClassName() + "." + FrameRedaction.method(s[i]) : FrameRedaction.FRAME);
            shown++;
        }
        return b.toString();
    }

    /**
     * Runs {@code c} on its own daemon thread and fails if it hasn't returned within {@code ms}, saying where that
     * thread, the EDT and the JavaFX thread are. A call that doesn't return is left running.
     */
    static void runWithin(String what, Callable<?> c, long ms) throws Exception
    {
        final FutureTask<?> task = new FutureTask<>(c);
        final Thread t = new Thread(task, "takx-reactive-example-bounded");
        t.setDaemon(true);
        t.start();
        try
        {
            task.get(ms, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e)
        {
            throw new AssertionError(what + " did not return within " + ms + " ms; " + summary(t));
        } catch (ExecutionException e)
        {
            if (e.getCause() instanceof Exception ex) throw ex;
            if (e.getCause() instanceof Error err) throw err;
            throw e;
        }
    }
}
