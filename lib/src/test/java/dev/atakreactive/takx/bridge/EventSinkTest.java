package dev.atakreactive.takx.bridge;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The event path: canonical, script-safe JSON for every event (BHV-TX-03, defect BHV-HI-14), subscriptions, pages. */
class EventSinkTest
{
    private final EventSink sink = new EventSink();
    private final FakeTarget page = new FakeTarget();

    @Test
    void emitPassesCanonicalScriptSafeJsonForEveryEvent()
    {
        sink.attach(page);
        // Not only preferenceChanged (atak-reactive's one escaped event): any event, any plugin JSON.
        sink.emitText("myEvent", "{ \"s\" : \"a\u2028b\u2029c</script>\" , \"n\": 1.0 }");
        sink.emitText("nothing", null);
        assertEquals(List.of("myEvent {\"s\":\"a\\u2028b\\u2029c\\u003c/script\\u003e\",\"n\":1}", "nothing null"),
                page.deliver());
    }

    @Test
    void textThatIsNotOneJsonValueIsDropped()
    {
        sink.attach(page);
        sink.emitText("evil", "1);window._takx.x();(1");
        sink.emitText("two", "{\"a\":1},\"from\":\"x\"");
        sink.emitText("nan", "NaN");
        assertEquals(List.of(), page.deliver());
    }

    @Test
    void eventsBeforeThePanelExistsAreDropped()
    {
        sink.emitText("early", "{}");
        sink.emitEncoded("early", "{}", null);
        sink.attach(page);
        assertEquals(List.of(), page.deliver());
    }

    @Test
    void emitIfSubscribedBuildsAndSendsOnlyWhileSubscribed()
    {
        sink.attach(page);
        final AtomicInteger built = new AtomicInteger();
        assertFalse(sink.emitIfSubscribed("mapClick", () -> {
            built.incrementAndGet();
            return "{}";
        }));
        assertEquals(0, built.get(), "nothing is built for an event nobody wants");
        sink.subscribe("mapClick");
        assertTrue(sink.emitIfSubscribed("mapClick", () -> "{\"lat\":1}"));
        assertEquals(List.of("mapClick {\"lat\":1}"), page.deliver());

        sink.emitIfSubscribed("mapClick", () -> "{\"lat\":2}");
        sink.unsubscribe("mapClick"); // before the JavaFX thread delivers it
        assertEquals(List.of(), page.deliver());

        sink.subscribe("mapClick");
        sink.emitIfSubscribed("mapClick", () -> "{\"lat\":3}");
        sink.pageLoading();
        sink.subscribe("mapClick"); // the new page subscribes again; the old page's event still doesn't reach it
        assertEquals(List.of(), page.deliver());
    }

    /** Review round 2 on PR #58: a reload (and the new page's subscribe) racing the subscription check. */
    @Test
    void aReloadDuringTheSubscriptionCheckDoesNotLetTheOldPagesEventThrough()
    {
        sink.attach(page);
        sink.subscribe("mapClick");
        sink.duringSubscriptionCheckForTest = () -> {
            sink.duringSubscriptionCheckForTest = null;
            sink.pageLoading();
            sink.subscribe("mapClick"); // the new page subscribes before the old event is delivered
        };
        sink.emitIfSubscribed("mapClick", () -> "\"old page click\"");
        assertEquals(List.of(), page.deliver());
        sink.emitIfSubscribed("mapClick", () -> "\"new page click\"");
        assertEquals(List.of("mapClick \"new page click\""), page.deliver());
    }

    /** An event built before an unsubscribe is not delivered after a re-subscribe on the same page (BHV-CO-04). */
    @Test
    void anUnsubscribeAndResubscribeDropsTheEventBuiltBefore()
    {
        sink.attach(page);
        sink.subscribe("itemSelected");
        sink.emitIfSubscribed("itemSelected", () -> "1");
        sink.unsubscribe("itemSelected");
        sink.subscribe("itemSelected");
        assertEquals(List.of(), page.deliver());
    }

    @Test
    void pageLoadingClearsSubscriptionsAndTellsTheirListeners()
    {
        final List<String> changes = new ArrayList<>();
        sink.onSubscription("a", now -> changes.add("a " + now));
        sink.subscribe("a");
        sink.subscribe("a");
        sink.subscribe("b");
        sink.subscribe("");
        sink.subscribe(null);
        final long before = sink.page();
        sink.pageLoading();
        assertEquals(List.of("a true", "a false"), changes);
        assertEquals(java.util.Set.of(), sink.subscriptions());
        assertTrue(sink.page() != before);
    }
}
