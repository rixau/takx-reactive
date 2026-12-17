package dev.atakreactive.takx.runtime;

import javafx.application.Platform;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The host event bus with real panels, WebViews, the JavaFX thread and the EDT (#51; #30
 * Phase 3 step 5; spec BHV-HE-04/05): an event from plugin A's page reaches plugin B's page stamped {@code from: A}
 * and A's own page with {@code self: true}, never before the publish returns; a paused B drops it; a page load drops
 * the page's topics; plugin Java publishes with {@code panel: null} and listens on the EDT; the public emit can't
 * reach {@code __takxHostEvent}; nothing waits on a blocked JavaFX thread; and the registry holds up to the EDT, the
 * JavaFX thread and a pool thread changing it at once.
 */
class HostEventFxTest
{
    private static final Duration LOAD = Duration.ofSeconds(30);
    private static final String CHANNEL = HostEventRules.CHANNEL + " ";

    private final List<JFrame> frames = new ArrayList<>();
    private final List<ReactivePanel> panels = new ArrayList<>();
    private final List<HostEvents> handles = new ArrayList<>();

    @AfterEach
    void cleanup() throws Exception
    {
        for (HostEvents h : handles) h.close();
        onEdt(() -> {
            for (ReactivePanel p : panels) p.destroy();
            for (JFrame f : frames) f.dispose();
            return null;
        });
    }

    // --- helpers

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(10, TimeUnit.SECONDS);
    }

    private static <T> T onFx(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        Platform.runLater(task);
        return task.get(10, TimeUnit.SECONDS);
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

    private ReactivePanel shownPanel(String owner, TestBridge b) throws Exception
    {
        final ReactivePanel p = onEdt(() -> {
            final ReactivePanel panel = ReactivePanel.builder(owner, HostEventFxTest.class).webRoot("testweb").bridge(b)
                    .consoleSink((o, p_, m, s, l) -> { }).build();
            panels.add(panel);
            final JFrame f = new JFrame("host events " + owner);
            f.getContentPane().setLayout(new BorderLayout());
            f.getContentPane().add(panel, BorderLayout.CENTER);
            f.setSize(300, 200);
            f.setVisible(true);
            frames.add(f);
            return panel;
        });
        await(owner + " page ready", () -> !b.ready.isEmpty());
        await(owner + " shown", () -> p.resumeCount() == 1);
        return p;
    }

    /** The host event envelopes the page received, parsed. */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> received(TestBridge b)
    {
        final List<Map<String, Object>> out = new ArrayList<>();
        for (String e : b.events) if (e.startsWith(CHANNEL)) out.add((Map<String, Object>) Json.parse(e.substring(CHANNEL.length())));
        return out;
    }

    private HostEvents handle(String id)
    {
        final HostEvents h = ReactiveRuntime.hostEvents(id);
        handles.add(h);
        return h;
    }

    // --- tests

    @Test
    void anEventFromAReachesBStampedAndAGetsItsOwnEchoAndAPausedBQueuesIt() throws Exception
    {
        final TestBridge ba = new TestBridge();
        final TestBridge bb = new TestBridge();
        final ReactivePanel a = shownPanel("he-a", ba);
        final ReactivePanel b = shownPanel("he-b", bb);
        onFx(() -> {
            a.subscribeHostEvent("he-a/news");
            b.subscribeHostEvent("he-a/news");
            return null;
        });
        // Published on the JavaFX thread, as WebKit calls the bridge: nothing is delivered before it returns.
        final String sentAndSeen = onFx(() -> a.publishHostEvent("he-a/news",
                "{\"from\":\"he-b\",\"panel\":\"forged\",\"self\":false}") + " " + received(ba).size() + received(bb).size());
        assertEquals("true 00", sentAndSeen);
        await("B gets it", () -> received(bb).size() == 1);
        await("A gets its echo", () -> received(ba).size() == 1);
        final Map<String, Object> atB = received(bb).get(0);
        assertEquals("he-a", atB.get("from"));
        assertEquals("testweb", atB.get("panel"));
        assertEquals(false, atB.get("self"));
        assertEquals("he-a/news", atB.get("topic"));
        assertEquals(Map.of("from", "he-b", "panel", "forged", "self", false), atB.get("payload"));
        assertEquals(true, received(ba).get(0).get("self"));
        assertEquals("he-a", received(ba).get(0).get("from"));

        // B paused: queued, not dropped (#186), and delivered on resume before anything sent after it. A still gets
        // its echo.
        onEdt(() -> {
            b.pause();
            return null;
        });
        final long droppedBefore = b.eventsDroppedWhilePaused();
        assertEquals("true", onFx(() -> a.publishHostEvent("he-a/news", "2")));
        await("A's second echo", () -> received(ba).size() == 2);
        await("B queues it", () -> b.pausedQueueSize() == 1);
        Thread.sleep(200);
        assertEquals(1, received(bb).size(), "a host event reached the paused page");
        onEdt(() -> {
            b.resume();
            return null;
        });
        assertEquals("true", onFx(() -> a.publishHostEvent("he-a/news", "3")));
        await("B after resume", () -> received(bb).size() == 3);
        assertEquals(2.0, received(bb).get(1).get("payload"), "the queued event, first");
        assertEquals(3.0, received(bb).get(2).get("payload"));
        assertEquals(droppedBefore, b.eventsDroppedWhilePaused(), "nothing overflowed");
        assertEquals(0, b.pausedQueueSize());

        // Inbox: B may publish into A's inbox, not into A's namespace.
        onFx(() -> {
            a.subscribeHostEvent("he-a/inbox/req");
            return null;
        });
        assertEquals("refused:namespace", onFx(() -> b.publishHostEvent("he-a/other", "1")));
        assertEquals("true", onFx(() -> b.publishHostEvent("he-a/inbox/req", "{\"uid\":\"u1\"}")));
        await("A's inbox", () -> received(ba).stream().anyMatch(e -> "he-a/inbox/req".equals(e.get("topic"))));
        final Map<String, Object> req = received(ba).stream().filter(e -> "he-a/inbox/req".equals(e.get("topic"))).findFirst().orElseThrow();
        assertEquals("he-b", req.get("from"));
    }

    @Test
    void thePublicEmitCanNotReachTheBusChannel() throws Exception
    {
        final TestBridge tb = new TestBridge();
        final ReactivePanel p = shownPanel("he-emit", tb);
        assertThrows(IllegalArgumentException.class, () -> p.emit("__takxHostEvent", "{\"payload\":1,\"from\":\"x\"}"));
        assertThrows(IllegalArgumentException.class, () -> p.emit("__takxHostEvent", "{}", () -> true));
        assertThrows(IllegalArgumentException.class, () -> p.emit("__takxOther", "null"));
        p.emit("takx-ok", "1");
        await("an ordinary event still goes through", () -> tb.events.stream().anyMatch(e -> e.startsWith("takx-ok ")));
        assertTrue(received(tb).isEmpty());
    }

    @Test
    void reservedOwnersAreRefusedByTheBuilder() throws Exception
    {
        for (String id : List.of("takx", "unknown"))
        {
            final IllegalArgumentException e = onEdt(() -> {
                try
                {
                    ReactivePanel.builder(id, HostEventFxTest.class);
                    return null;
                } catch (IllegalArgumentException x)
                {
                    return x;
                }
            });
            assertTrue(e != null && e.getMessage().contains("reserved"), id);
        }
    }

    @Test
    void aPageLoadDropsThePagesTopics() throws Exception
    {
        final TestBridge tb = new TestBridge();
        final ReactivePanel p = shownPanel("he-reload", tb);
        onFx(() -> {
            p.subscribeHostEvent("he-reload/x");
            return null;
        });
        assertEquals(1, HostEventBus.instance().subscribers("he-reload/x"));
        final int before = p.injections();
        p.emit("reload", "null");
        await("the reload's injection", () -> p.injections() > before);
        assertTrue(p.hostEvents().topics().isEmpty());
        assertEquals(0, HostEventBus.instance().subscribers("he-reload/x"));
        handle("he-reload").publish("he-reload/x", "1");
        Thread.sleep(300);
        assertTrue(received(tb).isEmpty(), "the new page didn't subscribe");
    }

    @Test
    void pluginJavaPublishesWithNoPanelAndListensOnTheEdt() throws Exception
    {
        final TestBridge tb = new TestBridge();
        final ReactivePanel p = shownPanel("he-page", tb);
        onFx(() -> {
            p.subscribeHostEvent("he-page/inbox/hello");
            return null;
        });
        final HostEvents java = handle("he-java");
        java.publish("he-page/inbox/hello", "{\"n\":1}");
        await("the page gets the Java event", () -> received(tb).size() == 1);
        final Map<String, Object> e = received(tb).get(0);
        assertEquals("he-java", e.get("from"));
        assertTrue(e.containsKey("panel") && e.get("panel") == null, "panel: null");
        assertEquals(false, e.get("self"));

        final List<String> threads = new CopyOnWriteArrayList<>();
        final List<HostEvent> got = new CopyOnWriteArrayList<>();
        java.subscribe("he-page/announce", ev -> {
            threads.add(SwingUtilities.isEventDispatchThread() ? "edt" : Thread.currentThread().getName());
            got.add(ev);
        });
        assertEquals("true", onFx(() -> p.publishHostEvent("he-page/announce", "[1,2]")));
        await("the Java listener", () -> got.size() == 1);
        assertEquals(List.of("edt"), threads);
        assertEquals(new HostEvent("he-page/announce", "[1,2]", "he-page", "testweb", false), got.get(0));
    }

    /** The EDT never waits on the JavaFX thread: with it blocked, Java publishes, closes and destroy all return. */
    @Test
    void nothingWaitsOnABlockedJavaFxThread() throws Exception
    {
        final TestBridge tb = new TestBridge();
        final ReactivePanel p = shownPanel("he-block", tb);
        onFx(() -> {
            p.subscribeHostEvent("he-block/x");
            return null;
        });
        final HostEvents h = handle("he-block");
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch blocked = new CountDownLatch(1);
        Platform.runLater(() -> {
            blocked.countDown();
            try
            {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
        });
        try
        {
            assertTrue(blocked.await(5, TimeUnit.SECONDS));
            final long ms = onEdt(() -> {
                final long t0 = System.nanoTime();
                for (int i = 0; i < 50; i++) h.publish("he-block/x", "{\"i\":" + i + "}");
                h.subscribe("he-block/y", ev -> { }).close();
                return (System.nanoTime() - t0) / 1_000_000;
            });
            assertTrue(ms < 1000, "EDT publishes took " + ms + " ms with the JavaFX thread blocked");
        } finally
        {
            release.countDown();
        }
        await("all 50, in order", () -> received(tb).size() == 50);
        for (int i = 0; i < 50; i++) assertEquals(Map.of("i", (double) i), received(tb).get(i).get("payload"), "FIFO");
    }

    /**
     * The registry under concurrent change (30-..., step 5): the EDT, the JavaFX thread and a pool thread subscribe,
     * unsubscribe and publish on the same topics at once. No exception, and the registry ends exactly as the last
     * operations of each thread leave it.
     */
    @Test
    void theRegistryHoldsUpToThreeThreadsAtOnce() throws Exception
    {
        onEdt(javafx.embed.swing.JFXPanel::new); // the JavaFX toolkit, as a panel starts it
        final HostEventBus bus = new HostEventBus(System::nanoTime, Runnable::run, t -> { });
        final List<Throwable> errors = new CopyOnWriteArrayList<>();
        final List<String> delivered = new CopyOnWriteArrayList<>();
        final PanelHostEvents page = new PanelHostEvents(bus, "plugin-fx", "main", (env, ok) -> delivered.add(env));
        final HostEvents edtHandle = bus.handle("plugin-edt");
        final HostEvents poolHandle = bus.handle("plugin-pool");
        final int topics = 40;
        final int rounds = 400;
        final CountDownLatch done = new CountDownLatch(3);
        final List<HostEvents.Subscription> edtSubs = new CopyOnWriteArrayList<>();
        final List<HostEvents.Subscription> poolSubs = new CopyOnWriteArrayList<>();

        final Runnable fx = () -> {
            try
            {
                for (int r = 0; r < rounds; r++)
                {
                    final String t = "shared/t" + (r % topics);
                    page.subscribe(t);
                    page.publish("plugin-fx/x", "1");
                    if (r < rounds - topics || (r % topics) % 2 == 1) page.unsubscribe(t);
                }
            } catch (Throwable e)
            {
                errors.add(e);
            } finally
            {
                done.countDown();
            }
        };
        final Runnable edt = () -> churn(edtHandle, edtSubs, topics, rounds, 3, errors, done);
        final Runnable pool = () -> churn(poolHandle, poolSubs, topics, rounds, 5, errors, done);
        final ExecutorService exec = Executors.newSingleThreadExecutor();
        try
        {
            Platform.runLater(fx);
            SwingUtilities.invokeLater(edt);
            exec.execute(pool);
            assertTrue(done.await(30, TimeUnit.SECONDS));
        } finally
        {
            exec.shutdownNow();
        }
        assertEquals(List.of(), errors);
        for (int i = 0; i < topics; i++)
        {
            final int expected = (i % 2 == 0 ? 1 : 0) + (i % 3 == 0 ? 1 : 0) + (i % 5 == 0 ? 1 : 0);
            assertEquals(expected, bus.subscribers("shared/t" + i), "shared/t" + i);
        }
        final int[] expectedTopics = {0};
        for (int i = 0; i < topics; i++) if (i % 2 == 0 || i % 3 == 0 || i % 5 == 0) expectedTopics[0]++;
        assertEquals(expectedTopics[0], bus.topics().stream().filter(t -> t.startsWith("shared/")).count(),
                "empty topics left the map");
        edtHandle.close();
        poolHandle.close();
        page.destroy();
        assertTrue(bus.topics().isEmpty());
    }

    /** Subscribes and closes on every topic; keeps the last subscription of topics divisible by {@code keep}. */
    private static void churn(HostEvents h, List<HostEvents.Subscription> subs, int topics, int rounds, int keep,
            List<Throwable> errors, CountDownLatch done)
    {
        try
        {
            for (int r = 0; r < rounds; r++)
            {
                final int i = r % topics;
                final HostEvents.Subscription s = h.subscribe("shared/t" + i, ev -> { });
                h.publish(h.pluginId() + "/x", "{\"r\":" + r + "}");
                h.publish("shared/inbox/x", "1");
                if (r < rounds - topics || i % keep != 0) s.close();
                else subs.add(s);
            }
        } catch (Throwable e)
        {
            errors.add(e);
        } finally
        {
            done.countDown();
        }
    }
}
