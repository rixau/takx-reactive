package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.javafx.TakxJavaFx;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The runtime's host event bus on the JavaFX host's routing table (#304), from plugin Java code: no WebView, no
 * display. The host holds registrations weakly, so the runtime copy must hold every open one itself (PR #328 review).
 */
class HostEventsViaHostTest
{
    private static void await(String what, java.util.function.BooleanSupplier c) throws InterruptedException
    {
        final long end = System.nanoTime() + 10_000_000_000L;
        while (!c.getAsBoolean())
        {
            if (System.nanoTime() > end) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(20);
        }
    }

    /** Subscribes through a handle and drops every reference to the handle and the subscription. */
    private static void subscribeAndForget(String id, String topic, List<String> got)
    {
        ReactiveRuntime.hostEvents(id).subscribe(topic, e -> got.add(e.from() + "|" + e.payloadJson()));
    }

    private static void collectGarbage() throws InterruptedException
    {
        for (int i = 0; i < 5; i++)
        {
            System.gc();
            Thread.sleep(50);
        }
    }

    @Test
    void aForgottenHandleStaysSubscribedThroughTheHost() throws Exception
    {
        final List<String> got = new CopyOnWriteArrayList<>();
        subscribeAndForget("viahost-sub", "viahost-pub/news", got);
        assertEquals(1, TakxJavaFx.hostEventSubscribers("viahost-pub/news"));
        collectGarbage();
        // Still in the host's table after GCs: the copy's bus holds the registration, as in 0.2.
        assertEquals(1, TakxJavaFx.hostEventSubscribers("viahost-pub/news"));
        assertTrue(HostEventBus.instance().hostRegistrations() >= 1);

        final HostEvents pub = ReactiveRuntime.hostEvents("viahost-pub");
        collectGarbage(); // again, right before the publish: nothing but the copy's own map holds the registration
        try
        {
            pub.publish("viahost-pub/news", "{\"n\":1}");
            await("the forgotten subscription's event", () -> got.contains("viahost-pub|{\"n\":1}"));
        } finally
        {
            pub.close();
        }
    }

    @Test
    void handlesClaimTheirIdAndCloseUnsubscribesFromTheHost() throws Exception
    {
        final HostEvents h = ReactiveRuntime.hostEvents("viahost-close");
        assertTrue(TakxJavaFx.claimedPlugins().contains("viahost-close"), TakxJavaFx.claimedPlugins().toString());
        h.subscribe("viahost-close/a", e -> { });
        h.subscribe("viahost-close/b", e -> { });
        assertEquals(1, TakxJavaFx.hostEventSubscribers("viahost-close/a"));
        h.close();
        assertEquals(0, TakxJavaFx.hostEventSubscribers("viahost-close/a"));
        assertEquals(0, TakxJavaFx.hostEventSubscribers("viahost-close/b"));
        // The claim outlives the handle: the same plugin gets it back for its next handle or panel.
        final HostEvents again = ReactiveRuntime.hostEvents("viahost-close");
        again.close();
        // Reserved ids are refused before anything is claimed.
        assertThrows(IllegalArgumentException.class, () -> ReactiveRuntime.hostEvents("takx"));
    }
}
