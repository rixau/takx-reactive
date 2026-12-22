package dev.atakreactive.takx.example;

import dev.atakreactive.takx.example.perf.FrameRedaction;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
}
