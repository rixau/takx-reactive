package org.example.madeup;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A lock whose class, and the method holding it, are outside FrameRedaction's allow-list, for ThreadDumpsTest (#389).
 * The package is made up: it stands for any code other than the JDK's, JavaFX's and this repo's.
 */
public final class MadeUpLock
{
    /** Holds this lock until {@code release} counts down, after counting {@code holding} down. */
    public synchronized void holdUntil(CountDownLatch holding, CountDownLatch release) throws InterruptedException
    {
        holding.countDown();
        release.await(30, TimeUnit.SECONDS);
    }

    /** Takes this lock (blocks while another thread holds it). */
    public synchronized void take()
    {
        notifyAll();
    }
}
