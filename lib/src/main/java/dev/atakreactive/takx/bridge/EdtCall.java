package dev.atakreactive.takx.bridge;

import javax.swing.SwingUtilities;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs a bridge read on TAKX's UI thread (the EDT) and waits for it with a timeout, per the write contract
 * (docs/decisions/0000-write-contract-sync.md). Bridge methods run on the JavaFX thread, so this is the one
 * permitted direction of waiting: the JavaFX thread waits on the EDT, never the other way round. Called on the EDT
 * itself, it runs the read inline and never waits.
 */
public final class EdtCall
{
    /** Default wait for a read. The spike measured about 3 ms for a round trip. */
    public static final long DEFAULT_TIMEOUT_MS = 2_000;

    private EdtCall()
    {
    }

    /** The read didn't finish on the EDT within its timeout. */
    public static final class TimeoutError extends RuntimeException
    {
        TimeoutError(String message)
        {
            super(message);
        }
    }

    /** {@link #read(Callable, long)} with {@link #DEFAULT_TIMEOUT_MS}. */
    public static <T> T read(Callable<T> read)
    {
        return read(read, DEFAULT_TIMEOUT_MS);
    }

    /**
     * Runs {@code read} on the EDT and returns its result. Waits at most {@code timeoutMs}; on timeout the read is
     * cancelled if it hasn't started and {@link TimeoutError} is thrown. Exceptions from {@code read} are rethrown
     * (checked ones wrapped in a RuntimeException).
     */
    public static <T> T read(Callable<T> read, long timeoutMs)
    {
        if (SwingUtilities.isEventDispatchThread())
        {
            return call(read);
        }
        final FutureTask<T> task = new FutureTask<>(read);
        SwingUtilities.invokeLater(task);
        try
        {
            return task.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e)
        {
            task.cancel(false);
            throw new TimeoutError("EDT read timed out after " + timeoutMs + " ms");
        } catch (InterruptedException e)
        {
            task.cancel(false);
            Thread.currentThread().interrupt();
            throw new TimeoutError("interrupted while waiting for the EDT");
        } catch (ExecutionException e)
        {
            final Throwable c = e.getCause();
            if (c instanceof RuntimeException re) throw re;
            if (c instanceof Error err) throw err;
            throw new RuntimeException(c);
        }
    }

    private static <T> T call(Callable<T> read)
    {
        try
        {
            return read.call();
        } catch (RuntimeException e)
        {
            throw e;
        } catch (Exception e)
        {
            throw new RuntimeException(e);
        }
    }
}
