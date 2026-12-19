package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import javax.swing.SwingUtilities;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The runtime's own event channel (#185) in a real WebView: src/test/resources/channelweb has no SDK and no
 * {@code window.__atakBridge}; its first script (a classic script in {@code <head>}) listens for {@code takx:<name>}
 * events before any injection, and a second listener is added only after {@code takxready}, like a bundle that starts
 * late. Needs a display (CI runs it under xvfb-run).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class EventChannelFxTest
{
    private static final Duration LOAD = Duration.ofSeconds(30);
    /** How long ownAtakBridgeGetsEachEventExactlyOnce holds the page between a fence's two recordings (#294). */
    private static final Duration FENCE_GAP = Duration.ofMillis(300);

    private static final ByteArrayOutputStream captured = new ByteArrayOutputStream();
    private static TestBridge bridge;
    private static ReactivePanel panel;

    @BeforeAll
    static void panelWithEventsBeforeTheFirstInjection() throws Exception
    {
        bridge = new TestBridge();
        final PrintStream err = System.err;
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try
        {
            panel = onEdt(() -> {
                final ReactivePanel p = ReactivePanel.builder("channel-plugin", EventChannelFxTest.class)
                        .webRoot("channelweb").bridge(bridge).build();
                // Queued behind the WebView's creation, so they reach the JavaFX thread long before the page has
                // loaded: no page holds the channel yet.
                p.emit("before-a", "1");
                p.emit("before-b", "2");
                return p;
            });
            await("takxready", () -> !bridge.ready.isEmpty());
        } finally
        {
            System.setErr(err);
        }
    }

    @AfterAll
    static void cleanup() throws Exception
    {
        if (panel != null) onEdt(() -> {
            panel.destroy();
            return null;
        });
    }

    /** Synchronous host check: the page's first script already sees TakxReactive/<version>, and no bridge yet. */
    @Test
    @Order(1)
    void firstScriptSeesTheUserAgentTokenBeforeAnyInjection()
    {
        final String ready = bridge.ready.get(0);
        assertTrue(ready.contains("\"inTakxAtFirstScript\":true"), ready);
        assertTrue(ready.contains(ReactivePanel.USER_AGENT_TOKEN + "/" + ReactiveRuntime.version() + "\""), ready);
        assertTrue(ready.contains("\"takxAtFirstScript\":\"undefined\""), ready); // the script ran before injection
        assertTrue(ready.contains("\"atakBridge\":\"undefined\""), ready); // nothing defined the 0.1 event global
    }

    /** An event emitted before the first injection is dropped, and the log says so once per panel, naming it. */
    @Test
    @Order(1)
    void eventBeforeTheChannelIsLoggedOncePerPanel()
    {
        final String log = captured.toString(StandardCharsets.UTF_8);
        assertTrue(log.contains("channel-plugin: event \"before-a\" dropped: no page holds the event channel"), log);
        assertEquals(1, log.split("no page holds the event channel", -1).length - 1, log);
        assertTrue(bridge.events.stream().noneMatch(e -> e.contains("before-")), bridge.events.toString());
    }

    /** A page with no SDK and no __atakBridge gets emit() through a listener its first script added. */
    @Test
    @Order(2)
    void pageWithoutSdkOrAtakBridgeReceivesEmit() throws Exception
    {
        final int from = bridge.events.size();
        panel.emit("early", "{\"n\":1}");
        await("the early listener", () -> bridge.eventsSince(from).contains("early {\"n\":1}"));
        panel.emit("early", null);
        await("null data", () -> bridge.eventsSince(from).contains("early null"));
        assertEquals(List.of("early {\"n\":1}", "early null"), bridge.eventsSince(from));
    }

    /** A listener added only after takxready (a late bundle) still gets events. */
    @Test
    @Order(2)
    void listenerAddedAfterTakxreadyReceivesEmit() throws Exception
    {
        final int from = bridge.events.size();
        panel.emit("late", "\"x\"");
        await("the late listener", () -> bridge.eventsSince(from).contains("late \"x\""));
    }

    @Test
    @Order(2)
    void aThrowingListenerDoesNotStopTheOthers() throws Exception
    {
        final int from = bridge.events.size();
        panel.emit("throws", "3");
        await("the second listener", () -> bridge.eventsSince(from).contains("after-throw 3"));
    }

    /**
     * A page that defines window.__atakBridge itself still gets every event there, and each listener exactly once: the
     * channel listener once, the page's own emit once. A shim marked _takxShim (the SDK's, which re-dispatches on the
     * channel) is skipped.
     */
    @Test
    @Order(3)
    void ownAtakBridgeGetsEachEventExactlyOnce() throws Exception
    {
        // The page records a fence twice in one delivery, early from the channel and then own-early from its own
        // __atakBridge. Holding the page after the first makes the gap between them wide on every run (#294), so a
        // settle that returned on the first recording would let own-early land among the events under test.
        bridge.afterRecord = r -> {
            if (r.startsWith("early \"fence-")) pause(FENCE_GAP);
        };
        try
        {
            ownAtakBridgeChecks();
        } finally
        {
            bridge.afterRecord = null;
        }
    }

    private static void ownAtakBridgeChecks() throws Exception
    {
        settle("own-bridge", "{\"shim\":false}", "own-bridge-set false");
        // The fence reached the channel and then the page's own __atakBridge, and settle returned after both.
        final List<String> fence = bridge.eventsSince(bridge.events.size() - 2);
        assertTrue(fence.get(0).startsWith("early \"fence-") && fence.get(1).equals("own-" + fence.get(0)),
                fence.toString());
        int from = bridge.events.size();
        panel.emit("twice", "7");
        panel.emit("marker", "8"); // only the page's own __atakBridge gets it; events arrive in order
        final int f1 = from;
        await("the marker", () -> bridge.eventsSince(f1).contains("own-marker 8"));
        assertEquals(List.of("channel-twice 7", "own-twice 7", "own-marker 8"), bridge.eventsSince(from));
        // The delivering flag is set only while the runtime calls the page's own emit, not during the channel dispatch,
        // and is gone afterwards.
        from = bridge.events.size();
        panel.emit("flag-check", null);
        panel.emit("marker", "9");
        final int f3 = from;
        await("the marker", () -> bridge.eventsSince(f3).contains("own-marker 9"));
        assertEquals(List.of("channel-flag undefined", "own-flag flag-check", "own-flag-check null", "own-marker 9"),
                bridge.eventsSince(from));
        assertEquals("undefined", fxScript("typeof window.__takxDelivering"));

        settle("own-bridge", "{\"shim\":true}", "own-bridge-set true");
        from = bridge.events.size();
        panel.emit("twice", "9");
        panel.emit("no-bridge", null);
        final int f2 = from;
        await("the fence", () -> bridge.eventsSince(f2).contains("no-bridge-set true"));
        assertEquals(List.of("channel-twice 9", "no-bridge-set true"), bridge.eventsSince(from));
    }

    /**
     * A page's own __atakBridge that wraps a channel shim (#221): the delivering flag carries the event's name, so the
     * shim ignores only the forwarded event. A wrapper that maps map-a to map-b delivers map-b once, and the forwarded
     * event still arrives once.
     */
    @Test
    @Order(4)
    void wrapperOverTheShimMapsToAnotherEventAndForwardsOnce() throws Exception
    {
        settle("wrap-shim", null, "wrap-shim-set true");
        int from = bridge.events.size();
        panel.emit("map-a", "5");
        panel.emit("early", "\"fence-a\"");
        final int f1 = from;
        await("the fence", () -> bridge.eventsSince(f1).contains("early \"fence-a\""));
        assertEquals(List.of("channel-map-a 5", "channel-map-b 5", "early \"fence-a\""), bridge.eventsSince(from));

        from = bridge.events.size();
        panel.emit("fwd", "6");
        panel.emit("early", "\"fence-f\"");
        final int f2 = from;
        await("the fence", () -> bridge.eventsSince(f2).contains("early \"fence-f\""));
        assertEquals(List.of("channel-fwd 6", "early \"fence-f\""), bridge.eventsSince(from));
        assertEquals("undefined", fxScript("typeof window.__takxDelivering"));
        settle("no-bridge", null, "no-bridge-set true");
    }

    /**
     * Emits {@code event}, waits for {@code expect}, then for a fence event, so nothing of it arrives later. Returns
     * only after the fence's last delivery (#294): one emit is one JavaFX task that dispatches on the channel (the
     * page records {@code early <fence>}) and then calls a page's own {@code __atakBridge.emit} (which records
     * {@code own-early <fence>}), so seeing the first recording doesn't mean the task is done. A JavaFX round trip
     * after it does: the task that recorded it has finished by then, whichever bridge the page has.
     */
    private static void settle(String event, String json, String expect) throws Exception
    {
        final int from = bridge.events.size();
        panel.emit(event, json);
        await(expect, () -> bridge.eventsSince(from).contains(expect));
        final String fence = "\"fence-" + System.nanoTime() + "\"";
        panel.emit("early", fence);
        await("the fence", () -> bridge.eventsSince(from).contains("early " + fence));
        fxScript("0");
    }

    private static void pause(Duration d)
    {
        try
        {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
        }
    }

    private static String fxScript(String script) throws Exception
    {
        final FutureTask<String> t = new FutureTask<>(() -> String.valueOf(PanelFx.webView(panel).getEngine().executeScript(script)));
        javafx.application.Platform.runLater(t);
        return t.get(10, TimeUnit.SECONDS);
    }

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(60, TimeUnit.SECONDS);
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException
    {
        final long deadline = System.nanoTime() + LOAD.toNanos();
        while (!condition.getAsBoolean())
        {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(20);
        }
    }
}
