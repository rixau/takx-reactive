package dev.atakreactive.takx.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** #190's custom bridge: synchronous methods that are fast, slow, or hang until released. Public, as WebKit requires. */
public class SlowTestBridge
{
    /** Released by the test; {@link #hang} waits for it, bounded. */
    final CountDownLatch release = new CountDownLatch(1);
    final AtomicInteger hanging = new AtomicInteger();

    @BridgeMethod
    public int fast()
    {
        return 1;
    }

    /** Sleeps {@code ms}; the argument is never logged (the test passes a secret-looking one to show it). */
    @BridgeMethod
    public String slow(int ms, String secret) throws InterruptedException
    {
        Thread.sleep(ms);
        return "slept";
    }

    /** Blocks the calling (JavaFX) thread until the test releases it, at most 20 s. */
    @BridgeMethod
    public String hang() throws InterruptedException
    {
        hanging.incrementAndGet();
        return release.await(20, TimeUnit.SECONDS) ? "released" : "gave up";
    }
}
