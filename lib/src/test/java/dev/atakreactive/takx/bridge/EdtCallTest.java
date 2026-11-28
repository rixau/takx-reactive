package dev.atakreactive.takx.bridge;

import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The read path of the write contract: the caller waits on the EDT with a timeout; the EDT never waits. */
class EdtCallTest
{
    @Test
    void readRunsOnTheEdt()
    {
        assertEquals(Boolean.TRUE, EdtCall.read(SwingUtilities::isEventDispatchThread));
    }

    @Test
    void onTheEdtItRunsInlineInsteadOfWaiting() throws Exception
    {
        // If read() queued to the EDT and waited while already on it, this would deadlock until the timeout.
        final FutureTask<Long> t = new FutureTask<>(() -> {
            final long t0 = System.nanoTime();
            EdtCall.read(() -> "x", 10_000);
            return (System.nanoTime() - t0) / 1_000_000;
        });
        SwingUtilities.invokeLater(t);
        assertTrue(t.get(5, TimeUnit.SECONDS) < 1_000);
    }

    @Test
    void timesOutWhenTheEdtIsBusy() throws Exception
    {
        final CountDownLatch busy = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        SwingUtilities.invokeLater(() -> {
            busy.countDown();
            try
            {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(busy.await(5, TimeUnit.SECONDS));
        try
        {
            final long t0 = System.nanoTime();
            assertThrows(EdtCall.TimeoutError.class, () -> EdtCall.read(() -> "late", 200));
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 5_000);
        } finally
        {
            release.countDown();
        }
    }

    @Test
    void exceptionsFromTheReadAreRethrown()
    {
        assertThrows(IllegalStateException.class, () -> EdtCall.read(() -> {
            throw new IllegalStateException("boom");
        }));
    }
}
