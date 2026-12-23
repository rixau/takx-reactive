package dev.atakreactive.takx.example;

import dev.atakreactive.takx.example.perf.FrameRedaction;
import org.example.madeup.MadeUpLock;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The watchdog's diagnostics (#41): a stuck call fails with where it is stuck, and dumps name lock owners. */
class ThreadDumpsTest
{
    private static final Object MONITOR = new Object();

    /** Parks the calling thread until {@code release} counts down; a named method so it shows in stacks. */
    static Object stuckForTest(CountDownLatch release) throws InterruptedException
    {
        release.await(30, TimeUnit.SECONDS);
        return null;
    }

    @Test
    void aStuckCallFailsWithWhereItIsStuck() throws Exception
    {
        final CountDownLatch release = new CountDownLatch(1);
        try
        {
            final AssertionError e = assertThrows(AssertionError.class,
                    () -> ThreadDumps.runWithin("stuck call", () -> stuckForTest(release), 300));
            assertTrue(e.getMessage().startsWith("stuck call did not return within 300 ms; "), e.getMessage());
            assertTrue(e.getMessage().contains("thread takx-reactive-example-bounded"), e.getMessage());
            assertTrue(e.getMessage().contains("ThreadDumpsTest.stuckForTest"), e.getMessage());
            assertTrue(e.getMessage().contains("JavaFX thread not running"), e.getMessage());
        } finally
        {
            release.countDown();
        }
    }

    @Test
    void aCallThatReturnsOrThrowsInTimeIsPassedThrough() throws Exception
    {
        ThreadDumps.runWithin("quick", () -> null, 5_000);
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ThreadDumps.runWithin("throws", () -> {
                    throw new IllegalStateException("boom");
                }, 5_000));
        assertEquals("boom", e.getMessage());
    }

    @Test
    void theDumpShowsEveryThreadWithItsLocks() throws Exception
    {
        final CountDownLatch holding = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = new Thread(() -> {
            synchronized (MONITOR)
            {
                holding.countDown();
                try
                {
                    stuckForTest(release);
                } catch (InterruptedException ignored)
                {
                    // test ends
                }
            }
        }, "dump-test-holder");
        holder.start();
        final Thread waiter = new Thread(() -> {
            synchronized (MONITOR)
            {
                MONITOR.notifyAll();
            }
        }, "dump-test-waiter");
        try
        {
            assertTrue(holding.await(10, TimeUnit.SECONDS));
            waiter.start();
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (waiter.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(10);
            final Path dir = Files.createTempDirectory("dumps");
            final String file = ThreadDumps.write(dir, "t", "test reason");
            final String dump = Files.readString(Path.of(file));
            assertTrue(dump.startsWith("# test reason\n"), dump);
            assertTrue(dump.contains("\"dump-test-waiter\""), dump);
            assertTrue(dump.contains("BLOCKED on java.lang.Object@") && dump.contains("owned by \"dump-test-holder\""), dump);
            assertTrue(dump.contains("ThreadDumpsTest.stuckForTest"), dump);
            assertTrue(dump.contains("- locked java.lang.Object@"), dump);
        } finally
        {
            release.countDown();
            holder.join(10_000);
            waiter.join(10_000);
        }
    }

    /** #389: the summary goes into the results file, so frames outside JDK, JavaFX and takx-reactive are redacted. */
    @Test
    void theSummaryRedactsFramesOutsideTheAllowList()
    {
        final StackTraceElement[] stack = {new StackTraceElement("jdk.internal.misc.Unsafe", "park", null, -2),
                new StackTraceElement("app", null, null, "org.example.madeup.Dialog", "showModal", "Dialog.java", 7),
                new StackTraceElement("javafx.embed.swing.JFXPanel", "paintComponent", null, -1),
                new StackTraceElement("dev.atakreactive.takx.runtime.ReactivePanel", "paint", null, -1)};
        final String s = ThreadDumps.frames(stack);
        assertEquals(" at jdk.internal.misc.Unsafe.park < " + FrameRedaction.FRAME
                + " < javafx.embed.swing.JFXPanel.paintComponent < dev.atakreactive.takx.runtime.ReactivePanel.paint", s);
    }

    /**
     * #389: describe() (the watchdog's line in the results file) redacts the lock's class, the lock owner's and the
     * thread's own names and the frames that aren't allow-listed, and keeps the ones that are.
     */
    @Test
    void describeRedactsLocksThreadNamesAndFrames() throws Exception
    {
        final MadeUpLock lock = new MadeUpLock();
        final CountDownLatch holding = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = new Thread(() -> {
            try
            {
                lock.holdUntil(holding, release);
            } catch (InterruptedException ignored)
            {
                // test ends
            }
        }, "org.example.madeup.HolderThread");
        final Thread waiter = new Thread(lock::take, "org.example.madeup.WaiterThread");
        holder.start();
        try
        {
            assertTrue(holding.await(10, TimeUnit.SECONDS));
            waiter.start();
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (waiter.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(10);
            final ThreadInfo w = ManagementFactory.getThreadMXBean().getThreadInfo(waiter.getId(), Integer.MAX_VALUE);
            final String s = ThreadDumps.describe(w);
            assertFalse(s.contains("madeup") || s.contains("MadeUpLock") || s.contains("Thread\""), s);
            assertTrue(s.startsWith(FrameRedaction.THREAD + " BLOCKED on " + FrameRedaction.LOCK + " held by "
                    + FrameRedaction.THREAD + " at " + FrameRedaction.FRAME), s);
            final ThreadInfo h = ManagementFactory.getThreadMXBean().getThreadInfo(holder.getId(), Integer.MAX_VALUE);
            final String hs = ThreadDumps.describe(h);
            assertFalse(hs.contains("madeup") || hs.contains("MadeUpLock"), hs);
            assertTrue(hs.contains(" < " + FrameRedaction.FRAME), hs);
            assertTrue(hs.contains(" < " + ThreadDumpsTest.class.getName() + ".lambda$"), hs);
        } finally
        {
            release.countDown();
            holder.join(10_000);
            waiter.join(10_000);
        }
    }

    @Test
    void jdkJavaFxAndRepoThreadNamesAreKept()
    {
        for (String n : new String[] {"AWT-EventQueue-0", "JavaFX Application Thread", "QuantumRenderer-0", "main",
                "takx-reactive-example-bounded", "pool-3-thread-12", "ForkJoinPool.commonPool-worker-5"})
        {
            assertEquals(n, FrameRedaction.thread(n));
        }
        for (String n : new String[] {"org.example.madeup.Worker", "MadeUpScheduler-1", "AWT-EventQueue-0 madeup", ""})
        {
            assertEquals(FrameRedaction.THREAD, FrameRedaction.thread(n), n);
        }
    }
}
