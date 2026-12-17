package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.ReactiveRuntime;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TakxBridgeTest
{
    @Test
    void reportsRuntimeAndTakxVersions()
    {
        final AtomicReference<Boolean> onEdt = new AtomicReference<>();
        final TakxBridge b = new TakxBridge(() -> {
            onEdt.set(SwingUtilities.isEventDispatchThread());
            return "5.8.0.12";
        });
        assertEquals(ReactiveRuntime.version(), b.getRuntimeVersion());
        assertEquals("5.8.0.12", b.getTakxVersion());
        assertTrue(onEdt.get(), "TAKX state must be read on the EDT");
    }

    @Test
    void takxVersionFallsBackToUnknown()
    {
        assertEquals("unknown", new TakxBridge(() -> null).getTakxVersion());
        assertEquals("unknown", new TakxBridge(() -> {
            throw new IllegalStateException("no TAKX");
        }).getTakxVersion());
    }

    /** A bridge whose EDT reads time out after 200 ms. */
    private static TakxBridge withShortReads(AtomicInteger reads)
    {
        return new TakxBridge(() -> {
            reads.incrementAndGet();
            return "5.8.0";
        }, new BridgeContext(TakxServices.withFakes(null, Map.of()), new BridgeCalls(200),
                Batcher.SwingScheduler.INSTANCE));
    }

    /** Runs {@code body} while the EDT is held busy (as during TAKX's startup), then frees it. */
    private static void whileEdtBusy(Runnable body) throws Exception
    {
        final CountDownLatch busy = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        SwingUtilities.invokeLater(() -> {
            busy.countDown();
            try
            {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(busy.await(5, TimeUnit.SECONDS), "EDT never became busy");
        try
        {
            body.run();
        } finally
        {
            release.countDown();
        }
        SwingUtilities.invokeAndWait(() -> { }); // the EDT is free again for the next test
    }

    /**
     * #204: the page asks for TAKX's version at takxready, on the JavaFX thread, while TAKX's startup can keep the EDT
     * busy for longer than the read timeout. The version read when the panel was attached (on the EDT) answers
     * without waiting on the EDT.
     */
    @Test
    void primedTakxVersionAnswersWhileTheEdtIsBusy() throws Exception
    {
        final AtomicInteger reads = new AtomicInteger();
        final TakxBridge b = withShortReads(reads);
        SwingUtilities.invokeAndWait(b::primeTakxVersion); // what panelAttached does
        whileEdtBusy(() -> {
            final long t0 = System.nanoTime();
            assertEquals("5.8.0", b.getTakxVersion());
            assertTrue(System.nanoTime() - t0 < TimeUnit.MILLISECONDS.toNanos(150), "waited on the EDT");
        });
        assertEquals(1, reads.get());
    }

    /** Without the primed value a busy EDT still gives "unknown" (the #204 failure), and the next call reads again. */
    @Test
    void unprimedTakxVersionOnABusyEdtIsUnknownAndNotCached() throws Exception
    {
        final AtomicInteger reads = new AtomicInteger();
        final TakxBridge b = withShortReads(reads);
        whileEdtBusy(() -> assertEquals("unknown", b.getTakxVersion()));
        assertEquals("5.8.0", b.getTakxVersion());
        assertEquals("5.8.0", b.getTakxVersion());
        assertEquals(1, reads.get(), "a known version is read once");
    }

    @Test
    void primingSurvivesAFailingOrSilentTakx() throws Exception
    {
        final TakxBridge silent = new TakxBridge(() -> null);
        SwingUtilities.invokeAndWait(silent::primeTakxVersion);
        assertEquals("unknown", silent.getTakxVersion());
        final TakxBridge failing = new TakxBridge(() -> {
            throw new IllegalStateException("no TAKX");
        });
        SwingUtilities.invokeAndWait(failing::primeTakxVersion);
        assertEquals("unknown", failing.getTakxVersion());
    }

    @Test
    void subscriptionsAreTrackedAndClearedOnANewPage()
    {
        final TakxBridge b = new TakxBridge(() -> "x");
        b.subscribe("mapClick");
        b.subscribe("mapClick");
        b.subscribe("");
        b.subscribe(null);
        assertEquals(Set.of("mapClick"), b.subscriptions());
        assertTrue(b.isSubscribed("mapClick"));
        b.unsubscribe("mapClick");
        assertFalse(b.isSubscribed("mapClick"));
        b.subscribe("a");
        b.pageLoading("http://127.0.0.1:1/");
        assertEquals(Set.of(), b.subscriptions());
    }

    @Test
    void emitBeforeThePanelExistsIsDropped()
    {
        new TakxBridge(() -> "x").emit("e", "{}"); // no panel: no exception, nothing sent
    }
}
