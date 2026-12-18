package dev.atakreactive.takx.runtime;

import netscape.javascript.JSObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #288, without a WebView: {@link AsyncCalls}'s counters. Every dropped result is counted exactly once, and counted
 * before the call stops being pending, so a test (or anything else) that waits for {@code pending() == 0} reads the
 * final {@code discarded()}. Here the "JavaFX thread" is whichever thread runs the delivery.
 */
class AsyncCallsCountTest
{
    /** An async bridge that answers at once. */
    public static class Quick
    {
        @BridgeMethod(async = true)
        public int number()
        {
            return 42;
        }
    }

    /** The call's page object: only its {@code k} is read. */
    private static final class CallObject extends JSObject
    {
        private final int k;

        CallObject(int k)
        {
            this.k = k;
        }

        @Override
        public Object call(String methodName, Object... args)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public Object eval(String s)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public Object getMember(String name)
        {
            return "k".equals(name) ? k : null;
        }

        @Override
        public void setMember(String name, Object value)
        {
        }

        @Override
        public void removeMember(String name)
        {
        }

        @Override
        public Object getSlot(int index)
        {
            return null;
        }

        @Override
        public void setSlot(int index, Object value)
        {
        }
    }

    private final BridgeDispatch dispatch = new BridgeDispatch("async-count", "api", new Quick());
    private final BridgeSurface.Exposed number = BridgeSurface.of(Quick.class).method("number");
    private AsyncCalls calls;
    private ExecutorService fx;

    @AfterEach
    void cleanup()
    {
        if (calls != null) calls.close();
        if (fx != null) fx.shutdownNow();
    }

    private void start(int k)
    {
        calls.start(dispatch, number, () -> 42, new CallObject(k));
    }

    /**
     * A result that settled, whose page a new page then replaced before its delivery ran, is counted once: by the
     * new page's drop, not again by the delivery that finds its page gone. Before #288 neither counted it.
     */
    @Test
    void aResultDroppedByANewPageBeforeItsDeliveryIsCountedOnce() throws Exception
    {
        final BlockingQueue<AsyncCalls.Result> delivered = new LinkedBlockingQueue<>();
        calls = new AsyncCalls("async-count", () -> 1, (page, result) -> delivered.add(result));
        start(0);
        final AsyncCalls.Result r = delivered.poll(10, TimeUnit.SECONDS);
        assertNotNull(r, "the call never settled");
        assertEquals(1, calls.pending(), "settled, not yet delivered: still pending");

        calls.pageChanged();
        assertEquals(0, calls.pending());
        assertEquals(1, calls.discarded());
        r.discard(); // the delivery: its page is gone
        assertEquals(1, calls.discarded(), "counted twice");
        assertFalse(r.claim(), "a dropped result was delivered");
        assertEquals(1, calls.discarded());
    }

    /** The same through a delivery that would run it: it doesn't, and the drop is still counted once. */
    @Test
    void aResultDroppedByANewPageIsNeverDeliveredAfterwards() throws Exception
    {
        final BlockingQueue<AsyncCalls.Result> delivered = new LinkedBlockingQueue<>();
        calls = new AsyncCalls("async-count", () -> 1, (page, result) -> delivered.add(result));
        start(0);
        final AsyncCalls.Result r = delivered.poll(10, TimeUnit.SECONDS);
        assertNotNull(r, "the call never settled");
        calls.pageChanged();
        assertFalse(r.claim());
        r.discard();
        assertEquals(1, calls.discarded());
        assertEquals(0, calls.pending());
    }

    /** A delivered result isn't counted as dropped, and a later drop of it changes nothing. */
    @Test
    void aDeliveredResultIsNeverCountedAsDropped() throws Exception
    {
        final BlockingQueue<AsyncCalls.Result> delivered = new LinkedBlockingQueue<>();
        calls = new AsyncCalls("async-count", () -> 1, (page, result) -> delivered.add(result));
        start(0);
        final AsyncCalls.Result r = delivered.poll(10, TimeUnit.SECONDS);
        assertNotNull(r, "the call never settled");
        assertTrue(r.claim());
        assertEquals(0, calls.pending());
        r.discard();
        calls.pageChanged();
        assertEquals(0, calls.discarded());
    }

    /**
     * The ticket's race (#288): the delivery drops the result on its own thread while the test polls. The moment
     * {@code pending()} reads 0, {@code discarded()} must already count the drop. Before the fix the call left the
     * pending set first and was counted after, and a poll between the two read 0 dropped (the Windows CI flake of
     * AsyncBridgeFxTest.aResultNeverRunsInAnotherDocumentBeforeItsInjection). Polled without sleeping, so the window,
     * if there is one, is hit within a few thousand calls; bounded by a deadline.
     */
    @Test
    void aCallIsCountedAsDroppedBeforeItStopsBeingPending() throws Exception
    {
        fx = Executors.newSingleThreadExecutor(r -> {
            final Thread t = new Thread(r, "async-count-fx");
            t.setDaemon(true);
            return t;
        });
        calls = new AsyncCalls("async-count", () -> 1, (page, result) -> fx.execute(result::discard));
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        final int rounds = 20_000;
        for (int i = 0; i < rounds && System.nanoTime() < deadline; i++)
        {
            start(i);
            while (calls.pending() != 0)
            {
                if (System.nanoTime() > deadline) throw new AssertionError("round " + i + ": the call never ended");
                Thread.onSpinWait();
            }
            assertEquals(i + 1, calls.discarded(), "round " + i + ": no longer pending, but its drop not counted yet");
        }
    }
}
