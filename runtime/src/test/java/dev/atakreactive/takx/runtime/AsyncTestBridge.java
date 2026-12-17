package dev.atakreactive.takx.runtime;

import javafx.application.Platform;

import javax.swing.SwingUtilities;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** #189's custom bridge: async methods that block, fail, time out, and a synchronous one. Public, as WebKit requires. */
public class AsyncTestBridge
{
    /** Released by the test; {@link #block} waits for it, bounded. */
    final CountDownLatch release = new CountDownLatch(1);
    /** Counted down each time {@link #block} starts waiting. */
    final AtomicInteger entered = new AtomicInteger();
    /** Each async call's thread: name, daemon, whether it was the JavaFX thread or the EDT. */
    final List<String> threads = new CopyOnWriteArrayList<>();
    final AtomicInteger interrupted = new AtomicInteger();
    final AtomicInteger returnedLate = new AtomicInteger();

    private void record()
    {
        final Thread t = Thread.currentThread();
        threads.add(t.getName() + " daemon=" + t.isDaemon() + " fx=" + Platform.isFxApplicationThread() + " edt="
                + SwingUtilities.isEventDispatchThread());
    }

    @BridgeMethod(async = true)
    public String block(String v) throws InterruptedException
    {
        record();
        entered.incrementAndGet();
        try
        {
            if (!release.await(25, TimeUnit.SECONDS)) return "never released";
        } catch (InterruptedException e)
        {
            interrupted.incrementAndGet();
            throw e;
        }
        returnedLate.incrementAndGet();
        return "got " + v;
    }

    @BridgeMethod(async = true)
    public int number()
    {
        record();
        return 42;
    }

    @BridgeMethod(async = true)
    public boolean yes()
    {
        return true;
    }

    @BridgeMethod(async = true)
    public void nothing()
    {
        record();
    }

    @BridgeMethod(async = true)
    public String nothingThere()
    {
        return null;
    }

    @BridgeMethod(async = true)
    public String boom()
    {
        throw new IllegalStateException("nope");
    }

    @BridgeMethod(async = true)
    public String echo(Object o)
    {
        return "echo " + o;
    }

    @BridgeMethod(async = true, timeoutMillis = 300)
    public String hang() throws InterruptedException
    {
        try
        {
            Thread.sleep(20_000);
        } catch (InterruptedException e)
        {
            interrupted.incrementAndGet();
            throw e;
        }
        return "late";
    }

    /** Synchronous, on the JavaFX thread. */
    @BridgeMethod
    public String ping()
    {
        return "pong fx=" + Platform.isFxApplicationThread();
    }
}
