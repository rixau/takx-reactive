package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Streams: refcount, pageLoading reset, no event after the last stop, pre-panel and paused drops (BHV-TX-06..09). */
class EventStreamTest
{
    private final FakeScheduler clock = new FakeScheduler();
    private final FakeTarget page = new FakeTarget();
    private final BridgeContext ctx = new BridgeContext(TakxServices.withFakes(null, Map.of()), new BridgeCalls(500), clock);
    private final List<String> hookCalls = new CopyOnWriteArrayList<>();
    private final AtomicInteger serialized = new AtomicInteger();
    private final EventStream<String> stream = ctx.refcountedStream("cotReceived", BatchTiming.COT, batch -> {
        serialized.incrementAndGet();
        return Json.encode(batch);
    }, new RecordingHooks(hookCalls));

    /** Records attach/detach and the thread they ran on. */
    static final class RecordingHooks implements EventStream.Hooks
    {
        final List<String> calls;

        RecordingHooks(List<String> calls)
        {
            this.calls = calls;
        }

        @Override
        public void attach()
        {
            calls.add("attach" + (SwingUtilities.isEventDispatchThread() ? "" : " OFF THE EDT"));
        }

        @Override
        public void detach()
        {
            calls.add("detach" + (SwingUtilities.isEventDispatchThread() ? "" : " OFF THE EDT"));
        }
    }

    private void attach()
    {
        ctx.attach("plugin-a", page);
    }

    @Test
    void eventsBeforeThePanelExistsAreDroppedNotBuffered() throws Exception
    {
        // BHV-TX-08: a TAKX listener firing at project load, before the plugin's start() built the panel.
        stream.add("MapObjectAdded at project load");
        assertEquals(0, stream.pending());
        attach();
        stream.add("before any page started the stream");
        assertEquals(0, stream.pending());
        stream.start();
        clock.advance(1_000);
        assertEquals(List.of(), page.deliver(), "nothing from before the panel or the start is replayed");
        Edt.drain();
        assertEquals(List.of("attach"), hookCalls);
    }

    @Test
    void batchesAreEmittedWhileStartedWithTheCodecsEscapes()
    {
        attach();
        stream.start();
        stream.add("a\u2028b");
        stream.add("</script>");
        clock.advance(100);
        assertEquals(List.of("cotReceived [\"a\\u2028b\",\"\\u003c/script\\u003e\"]"), page.deliver());
    }

    @Test
    void listenersAttachOnTheFirstStartAndDetachOnTheLastStopOnTheEdt() throws Exception
    {
        attach();
        stream.start();
        Edt.drain();
        stream.start();
        stream.stop();
        Edt.drain();
        assertEquals(List.of("attach"), hookCalls);
        assertEquals(1, stream.count());
        stream.stop();
        stream.stop(); // a stop with nothing started is ignored
        Edt.drain();
        assertEquals(List.of("attach", "detach"), hookCalls);
        // A start and stop before the EDT got to them attach nothing: the queued sync follows the state, not history.
        try (BridgeCallsTest.BusyEdt busy = new BridgeCallsTest.BusyEdt())
        {
            stream.start();
            stream.stop();
        }
        Edt.drain();
        assertEquals(List.of("attach", "detach"), hookCalls);
        assertEquals(0, stream.count());
    }

    @Test
    void noEventAfterTheLastStopEvenIfAlreadyOnItsWay()
    {
        attach();
        stream.start();
        stream.add("x");
        clock.advance(100); // flushed and queued to the JavaFX thread, not delivered yet
        assertEquals(1, page.queued.size());
        stream.stop();
        stream.add("after stop");
        clock.advance(1_000);
        assertEquals(List.of(), page.deliver(), "the queued batch is dropped on delivery, nothing new is sent");
    }

    @Test
    void aStopDropsThePendingBatch()
    {
        attach();
        stream.start();
        stream.add("pending");
        stream.stop();
        assertEquals(0, stream.pending());
        stream.start();
        clock.advance(1_000);
        assertEquals(List.of(), page.deliver());
    }

    @Test
    void pageLoadingResetsTheCountThePendingBatchAndTheListeners() throws Exception
    {
        attach();
        stream.start();
        Edt.drain();
        stream.add("old page");
        ctx.pageLoading();
        assertEquals(0, stream.count());
        assertEquals(0, stream.pending());
        clock.advance(1_000);
        assertEquals(List.of(), page.deliver());
        Edt.drain();
        assertEquals(List.of("attach", "detach"), hookCalls);
    }

    @Test
    void twoReloadsThenOneStopFromTheNewPageStopsTheStream() throws Exception
    {
        // spec BHV-TX-06's check: the SDK starts the stream again on every takxready without a matching stop.
        attach();
        stream.start();
        ctx.pageLoading();
        stream.start();
        ctx.pageLoading();
        stream.start();
        Edt.drain();
        assertEquals(1, stream.count());
        stream.stop();
        stream.add("x");
        clock.advance(1_000);
        assertEquals(List.of(), page.deliver());
        Edt.drain();
        assertEquals("detach", hookCalls.get(hookCalls.size() - 1));
    }

    @Test
    void aBatchQueuedForTheOldPageNeverReachesTheNewOne()
    {
        attach();
        stream.start();
        stream.add("old");
        clock.advance(100);
        ctx.pageLoading();
        stream.start(); // the new page's takxready
        assertEquals(List.of(), page.deliver());
    }

    // Review round 1 on PR #58: the three gaps where an old generation's events could leak. Each hook runs exactly
    // where the race lands; before the fix each of these delivered the old event.

    @Test
    void aPageLoadAndANewStartBetweenTheSwapAndTheFlushDropTheOldPagesBatch()
    {
        attach();
        stream.start();
        stream.add("old page event");
        stream.batcher().afterSwapForTest = () -> {
            ctx.pageLoading();
            stream.start(); // the new page's takxready
        };
        clock.advance(100);
        assertEquals(List.of(), page.deliver());
        assertEquals(1, stream.count());
    }

    @Test
    void aStopAndAStartBetweenTheSwapAndTheFlushDropTheBatchFromBeforeTheStop()
    {
        attach();
        stream.start();
        stream.add("before the stop");
        stream.batcher().afterSwapForTest = () -> {
            stream.stop();
            stream.start();
        };
        clock.advance(100);
        assertEquals(List.of(), page.deliver());
    }

    @Test
    void anAddRacingAPageLoadAndRestartIsNotAppendedToTheNewPagesBatch()
    {
        attach();
        stream.start();
        stream.beforeAppendForTest = () -> {
            stream.beforeAppendForTest = null;
            ctx.pageLoading();
            stream.start();
        };
        stream.add("checked while the old page was active");
        assertEquals(0, stream.pending());
        stream.add("new page event");
        clock.advance(100);
        assertEquals(List.of("cotReceived [\"new page event\"]"), page.deliver());
    }

    @Test
    void whilePausedBatchesAreDroppedUnserializedAndPauseOrResumeDropsPending()
    {
        attach();
        stream.start();
        page.paused = true;
        stream.add("while paused");
        clock.advance(100);
        assertEquals(0, serialized.get(), "no serialization for a paused panel");
        assertEquals(List.of(), page.deliver());
        stream.add("just before resume");
        page.paused = false;
        ctx.pausedOrResumed(); // the panel resumed; the page re-reads on dropDownVisible true
        assertEquals(0, stream.pending());
        clock.advance(1_000);
        assertEquals(List.of(), page.deliver());
        stream.add("after resume");
        clock.advance(100);
        assertEquals(List.of("cotReceived [\"after resume\"]"), page.deliver());
        assertEquals(1, stream.count(), "the stream kept running while paused");
    }

    @Test
    void destroyStopsEveryStream() throws Exception
    {
        attach();
        final List<String> destroyed = new CopyOnWriteArrayList<>();
        ctx.onDestroyed(() -> destroyed.add("domain cleanup"));
        stream.start();
        Edt.drain();
        stream.add("x");
        Edt.run(ctx::panelDestroyed);
        Edt.run(ctx::panelDestroyed); // once
        assertEquals(0, stream.count());
        clock.advance(1_000);
        assertEquals(List.of(), page.deliver());
        assertEquals(List.of("domain cleanup"), destroyed);
        Edt.drain();
        assertEquals(List.of("attach", "detach"), hookCalls);
    }

    @Test
    void aSubscriptionStreamRunsWhileThePageIsSubscribed() throws Exception
    {
        final List<String> calls = new CopyOnWriteArrayList<>();
        final EventStream<Double> s = ctx.subscribedStream("selfLocationChanged", BatchTiming.SELF_LOCATION,
                batch -> Json.obj().number("lat", batch.get(batch.size() - 1), 0).text(), new RecordingHooks(calls));
        attach();
        s.add(1.0);
        assertEquals(0, s.pending());
        ctx.events.subscribe("selfLocationChanged");
        Edt.drain();
        s.add(2.0);
        s.add(3.0);
        clock.advance(250);
        assertEquals(List.of("selfLocationChanged {\"lat\":3}"), page.deliver());
        s.add(4.0);
        clock.advance(250);
        ctx.events.unsubscribe("selfLocationChanged");
        assertEquals(List.of(), page.deliver(), "unsubscribed before delivery");
        Edt.drain();
        ctx.events.subscribe("selfLocationChanged");
        Edt.drain();
        ctx.pageLoading();
        assertTrue(!s.active());
        Edt.drain();
        assertEquals(List.of("attach", "detach", "attach", "detach"), calls);
    }

    @Test
    void aSerializerFailureDropsOnlyThatBatch()
    {
        final EventStream<String> s = ctx.refcountedStream("mapItemsChanged", BatchTiming.MAP_ITEMS, batch -> {
            if (batch.contains("bad")) throw new IllegalStateException("boom");
            return Json.encode(batch);
        }, null);
        attach();
        s.start();
        s.add("bad");
        clock.advance(100);
        s.add("good");
        clock.advance(100);
        assertEquals(List.of("mapItemsChanged [\"good\"]"), page.deliver());
    }
}
