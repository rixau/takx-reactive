package dev.atakreactive.takx.bridge;

import javax.swing.SwingUtilities;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Test helpers for the EDT. */
final class Edt
{
    private Edt()
    {
    }

    /** Waits until everything queued to the EDT so far has run. */
    static void drain() throws Exception
    {
        call(() -> null);
    }

    /** Runs {@code c} on the EDT and returns its result (waits up to 10 s). */
    static <T> T call(Callable<T> c) throws Exception
    {
        final FutureTask<T> t = new FutureTask<>(c);
        SwingUtilities.invokeLater(t);
        return t.get(10, TimeUnit.SECONDS);
    }

    /** Runs {@code r} on the EDT and waits for it. */
    static void run(Runnable r) throws Exception
    {
        call(() -> {
            r.run();
            return null;
        });
    }
}
