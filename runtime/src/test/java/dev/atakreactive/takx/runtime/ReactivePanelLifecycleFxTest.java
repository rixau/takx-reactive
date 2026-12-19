package dev.atakreactive.takx.runtime;

import javafx.application.Platform;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The panel lifecycle with real Swing windows and a real WebView (#8, spec BHV-HI-24): moving the panel between
 * windows or hiding its window pauses it without reloading the page, only {@code destroy()} releases it. The Swing
 * operations are the ones TAKX's docking performs: reparenting (pop-out, dock rearranging), hiding the window
 * (an auto-hide flap collapsing), and removing the panel (removeComponent).
 */
class ReactivePanelLifecycleFxTest
{
    private static final Duration LOAD = Duration.ofSeconds(30);
    private static final long EDT_BUDGET_MS = 5_000;

    private final List<JFrame> frames = new ArrayList<>();
    private final List<ReactivePanel> panels = new ArrayList<>();

    @AfterEach
    void cleanup() throws Exception
    {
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
        return task.get(EDT_BUDGET_MS, TimeUnit.MILLISECONDS);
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

    /** EDT. A shown window holding {@code content} (or empty). */
    private JFrame frame(java.awt.Component content)
    {
        final JFrame f = new JFrame("lifecycle test");
        f.getContentPane().setLayout(new BorderLayout());
        if (content != null) f.getContentPane().add(content, BorderLayout.CENTER);
        f.setSize(400, 300);
        f.setVisible(true);
        frames.add(f);
        return f;
    }

    /** A panel shown in its own window, with the page loaded. */
    private ReactivePanel shownPanel(String owner, TestBridge b, JFrame[] frameOut) throws Exception
    {
        final ReactivePanel p = onEdt(() -> {
            final ReactivePanel panel = ReactivePanel.builder(owner, ReactivePanelLifecycleFxTest.class)
                    .webRoot("testweb").bridge(b).consoleSink((o, p_, m, s, l) -> { }).build();
            panels.add(panel);
            frameOut[0] = frame(panel);
            return panel;
        });
        await(owner + " page ready", () -> !b.ready.isEmpty());
        await(owner + " shown", () -> p.resumeCount() == 1);
        return p;
    }

    private static String reply(ReactivePanel p, TestBridge b, String event, String json, String prefix)
            throws InterruptedException
    {
        final int before = b.events.size();
        p.emit(event, json);
        await(prefix + " reply", () -> {
            for (int i = before; i < b.events.size(); i++) if (b.events.get(i).startsWith(prefix + " ")) return true;
            return false;
        });
        for (int i = before; i < b.events.size(); i++)
        {
            if (b.events.get(i).startsWith(prefix + " ")) return b.events.get(i).substring(prefix.length() + 1);
        }
        throw new AssertionError("unreachable");
    }

    /** The events in {@code events} named {@code name}. */
    private static List<String> named(List<String> events, String name)
    {
        return events.stream().filter(e -> e.startsWith(name + " ")).toList();
    }

    private static <T> T onFx(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        Platform.runLater(task);
        return task.get(EDT_BUDGET_MS, TimeUnit.MILLISECONDS);
    }

    private static List<String> visibility(TestBridge b)
    {
        final List<String> v = new ArrayList<>();
        for (String e : b.events) if (e.startsWith(ReactivePanel.VISIBLE_EVENT + " ")) v.add(e);
        return v;
    }

    // --- tests

    /** Pop-out and dock rearranging: the panel moves to another window. One pause, one resume, same page. */
    @Test
    void reparentingPausesAndResumesOnceAndKeepsThePage() throws Exception
    {
        final TestBridge b = new TestBridge();
        final JFrame[] first = new JFrame[1];
        final ReactivePanel p = shownPanel("lc-reparent", b, first);
        assertEquals("\"kept\"", reply(p, b, "memo-set", "{\"value\":\"kept\"}", "memo"));
        final List<String> events = new CopyOnWriteArrayList<>();
        p.addLifecycleListener(new ReactivePanel.LifecycleListener()
        {
            public void paused()
            {
                events.add("paused");
            }

            public void resumed()
            {
                events.add("resumed");
            }
        });

        for (int i = 1; i <= 3; i++)
        {
            onEdt(() -> {
                // What docking-frames does when it moves a dockable: remove from one parent, add to another.
                final JFrame target = frame(null);
                p.getParent().remove(p);
                target.getContentPane().add(p, BorderLayout.CENTER);
                target.validate();
                return null;
            });
            final int n = i;
            await("resume after move " + n, () -> p.resumeCount() == 1 + n);
            assertEquals(i, p.pauseCount(), "pauses after move " + i);
        }
        assertEquals(List.of("paused", "resumed", "paused", "resumed", "paused", "resumed"), events);
        assertFalse(p.isPaused());
        assertEquals("\"kept\"", reply(p, b, "memo-get", "{}", "memo"), "page state lost");
        assertEquals(1, p.injections(), "the page was reloaded");
        assertEquals(1, b.ready.size(), "the page was reloaded");
        // The first show happened before the page could listen (it reads that state from window._takxPanel).
        await("visibility events", () -> visibility(b).size() >= 6);
        assertEquals(List.of("dropDownVisible false", "dropDownVisible true",
                "dropDownVisible false", "dropDownVisible true", "dropDownVisible false", "dropDownVisible true"),
                visibility(b));
    }

    /**
     * An auto-hide flap collapsing hides the window: the panel pauses and events are queued (#186); on show the page
     * gets dropDownVisible true, then the queued events in order, each once.
     */
    @Test
    void hiddenWindowQueuesEventsAndDeliversThemInOrderAfterVisibleOnShow() throws Exception
    {
        final TestBridge b = new TestBridge();
        final JFrame[] f = new JFrame[1];
        final ReactivePanel p = shownPanel("lc-hide", b, f);
        assertEquals("\"x\"", reply(p, b, "memo-set", "{\"value\":\"x\"}", "memo"));

        onEdt(() -> {
            f[0].setVisible(false);
            return null;
        });
        await("pause", p::isPaused);
        assertEquals(1, p.pauseCount());
        final int before = b.events.size();
        for (int i = 1; i <= 3; i++) p.emit("while-paused", "{\"n\":" + i + "}");
        await("the events to be queued", () -> p.pausedQueueSize() == 3);
        Thread.sleep(200);
        assertEquals(List.of(), named(b.eventsSince(before), "while-paused"), "an event reached the paused page");

        onEdt(() -> {
            f[0].setVisible(true);
            return null;
        });
        await("resume", () -> !p.isPaused());
        await("the queued events", () -> named(b.eventsSince(before), "while-paused").size() >= 3);
        Thread.sleep(300); // nothing more arrives
        final List<String> after = b.eventsSince(before);
        assertEquals(List.of("while-paused {\"n\":1}", "while-paused {\"n\":2}", "while-paused {\"n\":3}"),
                named(after, "while-paused"), "in order, each once");
        assertTrue(after.indexOf("dropDownVisible true") >= 0
                && after.indexOf("dropDownVisible true") < after.indexOf("while-paused {\"n\":1}"),
                "visibility first: " + after);
        assertEquals(0, p.eventsDroppedWhilePaused(), "nothing overflowed");
        assertEquals(0, p.pausedQueueSize());
        assertEquals(2, p.resumeCount());
        assertEquals("\"x\"", reply(p, b, "memo-get", "{}", "memo"), "page state lost");
        assertEquals(1, p.injections());
    }

    /**
     * The queue is bounded (#186): overflow drops the oldest and counts it; a latest-only event keeps its last value,
     * takes no capacity and is never evicted; deliverIf is asked on resume, not when the event was queued.
     */
    @Test
    void pausedQueueOverflowsOldestFirstAndKeepsLatestOnlyValues() throws Exception
    {
        final TestBridge b = new TestBridge();
        final JFrame[] f = new JFrame[1];
        final ReactivePanel p = onEdt(() -> {
            final ReactivePanel panel = ReactivePanel.builder("lc-cap", ReactivePanelLifecycleFxTest.class)
                    .webRoot("testweb").bridge(b).consoleSink((o, p_, m, s, l) -> { })
                    .pausedQueueCapacity(3).latestOnlyWhilePaused("status").build();
            panels.add(panel);
            f[0] = frame(panel);
            return panel;
        });
        await("page ready", () -> !b.ready.isEmpty());
        await("shown", () -> p.resumeCount() == 1);
        onEdt(() -> {
            f[0].setVisible(false);
            return null;
        });
        await("pause", p::isPaused);
        final int before = b.events.size();
        final java.util.concurrent.atomic.AtomicBoolean wantedLater = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean unwantedLater = new java.util.concurrent.atomic.AtomicBoolean(true);
        p.emit("status", "\"s1\"");
        p.emit("e", "1");
        p.emit("e", "2");
        p.emit("status", "\"s2\"");
        p.emit("e", "3");
        p.emit("e", "4");                          // overflow: drops e 1
        p.emit("gated", "\"yes\"", wantedLater::get); // overflow: drops e 2
        p.emit("gated", "\"no\"", unwantedLater::get); // overflow: drops e 3
        p.emit("status", "\"s3\"");
        await("queued", () -> p.eventsDroppedWhilePaused() == 3 && p.pausedQueueSize() == 4);
        wantedLater.set(true);
        unwantedLater.set(false);
        onEdt(() -> {
            f[0].setVisible(true);
            return null;
        });
        await("resume", () -> !p.isPaused());
        await("the queued events", () -> b.eventsSince(before).contains("status \"s3\""));
        Thread.sleep(300);
        final List<String> got = new ArrayList<>();
        for (String e : b.eventsSince(before))
        {
            if (e.startsWith("e ") || e.startsWith("status ") || e.startsWith("gated ")) got.add(e);
        }
        assertEquals(List.of("e 4", "gated \"yes\"", "status \"s3\""), got);
        assertEquals(3, p.eventsDroppedWhilePaused(), "only overflow is counted");
        assertEquals(0, p.pausedQueueSize());
    }

    /** A hidden panel built with {@code configure}'s queue options; returns it with its window. */
    private ReactivePanel hiddenPanel(String owner, TestBridge b, JFrame[] f,
                                      java.util.function.UnaryOperator<ReactivePanel.Builder> configure) throws Exception
    {
        final ReactivePanel p = onEdt(() -> {
            final ReactivePanel panel = configure.apply(ReactivePanel.builder(owner, ReactivePanelLifecycleFxTest.class)
                    .webRoot("testweb").bridge(b).consoleSink((o, p_, m, s, l) -> { })).build();
            panels.add(panel);
            f[0] = frame(panel);
            return panel;
        });
        await("page ready", () -> !b.ready.isEmpty());
        await("shown", () -> p.resumeCount() == 1);
        onEdt(() -> {
            f[0].setVisible(false);
            return null;
        });
        await("pause", p::isPaused);
        return p;
    }

    /** The events named {@code e}, {@code __takxHostEvent} or {@code status} since {@code before}. */
    private static List<String> queuedKinds(TestBridge b, int before)
    {
        final List<String> got = new ArrayList<>();
        for (String e : b.eventsSince(before))
        {
            if (e.startsWith("e ") || e.startsWith(HostEventRules.CHANNEL + " ") || e.startsWith("status ")) got.add(e);
        }
        return got;
    }

    /**
     * The plugin's queued events are capped in bytes too (#226): an event that doesn't fit drops the oldest until it
     * does, each counted like a count overflow; one larger than the cap on its own is dropped and counted.
     */
    @Test
    void pausedQueueByteCapDropsTheOldestAndCountsThem() throws Exception
    {
        final TestBridge b = new TestBridge();
        final JFrame[] f = new JFrame[1];
        final ReactivePanel p = hiddenPanel("lc-bytes", b, f, x -> x.pausedQueueMaxBytes(4096));
        final int before = b.events.size();
        final String big = "\"" + "x".repeat(1500) + "\"";
        p.emit("e", "1");
        p.emit("e", big);
        p.emit("e", big);
        p.emit("e", big);                               // over 4 KiB: drops e 1 and the first big one
        p.emit("e", "\"" + "y".repeat(5000) + "\"");  // larger than the cap: dropped on its own
        p.emit("e", "2");
        await("queued", () -> p.eventsDroppedWhilePaused() == 3 && p.pausedQueueSize() == 3);
        assertTrue(p.pausedQueueBytes(false) <= 4096, "bytes held: " + p.pausedQueueBytes(false));
        onEdt(() -> {
            f[0].setVisible(true);
            return null;
        });
        await("resume", () -> !p.isPaused());
        await("the queued events", () -> b.eventsSince(before).contains("e 2"));
        Thread.sleep(300);
        assertEquals(List.of("e " + big, "e " + big, "e 2"), queuedKinds(b, before));
        assertEquals(3, p.eventsDroppedWhilePaused());
        assertEquals(0, p.pausedQueueBytes(false));
    }

    /**
     * Host events have their own budget (#226): another plugin flooding a subscribed topic while the panel is hidden
     * drops only older host events; the plugin's own queued events all arrive, in order, on show.
     */
    @Test
    void aFloodOfHostEventsWhileHiddenLeavesThePluginsOwnEventsIntact() throws Exception
    {
        final TestBridge b = new TestBridge();
        final JFrame[] f = new JFrame[1];
        final ReactivePanel p = hiddenPanel("lc-host-flood", b, f,
                x -> x.pausedQueueCapacity(3).pausedHostEventBudget(2, ReactivePanel.MIN_PAUSED_QUEUE_MAX_BYTES));
        final int before = b.events.size();
        p.emit("e", "1");
        p.emit("e", "2");
        for (int i = 1; i <= 50; i++) p.deliverHostEvent("{\"n\":" + i + "}", () -> true);
        p.emit("e", "3");
        await("queued", () -> p.pausedQueueSize() == 5);
        assertEquals(48, p.eventsDroppedWhilePaused(), "only host events overflowed");
        onEdt(() -> {
            f[0].setVisible(true);
            return null;
        });
        await("resume", () -> !p.isPaused());
        await("the queued events", () -> b.eventsSince(before).contains("e 3"));
        Thread.sleep(300);
        assertEquals(List.of("e 1", "e 2", HostEventRules.CHANNEL + " {\"n\":49}",
                HostEventRules.CHANNEL + " {\"n\":50}", "e 3"), queuedKinds(b, before));
        assertEquals(48, p.eventsDroppedWhilePaused());
    }

    /**
     * TAKX's showComponent attaches a collapsed panel twice (#184): resume, pause, resume. The queue is delivered on
     * the first resume and never again.
     */
    @Test
    void queuedEventsAreDeliveredOnceAcrossADoubleAttach() throws Exception
    {
        final TestBridge b = new TestBridge();
        final JFrame[] f = new JFrame[1];
        final ReactivePanel p = shownPanel("lc-double", b, f);
        onEdt(() -> {
            f[0].setVisible(false);
            return null;
        });
        await("pause", p::isPaused);
        final int before = b.events.size();
        p.emit("once", "1");
        await("queued", () -> p.pausedQueueSize() == 1);
        final JFrame transientWindow = onEdt(() -> frame(null));
        onEdt(() -> {
            transientWindow.getContentPane().add(p, BorderLayout.CENTER); // first attach: a transient window
            transientWindow.validate();
            return null;
        });
        await("first resume", () -> p.resumeCount() == 2);
        onEdt(() -> {
            transientWindow.getContentPane().remove(p);
            f[0].getContentPane().add(p, BorderLayout.CENTER);
            f[0].setVisible(true); // then the main window
            f[0].validate();
            return null;
        });
        await("second resume", () -> p.resumeCount() == 3);
        Thread.sleep(400);
        assertEquals(List.of("once 1"), named(b.eventsSince(before), "once"), "delivered exactly once");
        assertEquals(0, p.pausedQueueSize());
    }

    /** Events queued for a page never reach the next one (#186): a reload while paused discards them. */
    @Test
    void queuedEventsNeverCrossAPageLoad() throws Exception
    {
        final TestBridge b = new TestBridge();
        final JFrame[] f = new JFrame[1];
        final ReactivePanel p = shownPanel("lc-reload", b, f);
        onEdt(() -> {
            p.pause();
            return null;
        });
        assertTrue(p.isPaused());
        final int before = b.events.size();
        p.emit("for-old-page", "1");
        await("queued", () -> p.pausedQueueSize() == 1);
        onFx(() -> {
            PanelFx.webView(p).getEngine().reload();
            return null;
        });
        await("the reloaded page", () -> b.ready.size() == 2 && p.injections() == 2);
        assertEquals(0, p.pausedQueueSize(), "the new page's injection discards the old page's queue");
        p.emit("for-new-page", "2");
        await("queued for the new page", () -> p.pausedQueueSize() == 1);
        onEdt(() -> {
            p.resume();
            return null;
        });
        await("the new page's event", () -> !named(b.eventsSince(before), "for-new-page").isEmpty());
        Thread.sleep(300);
        assertEquals(List.of(), named(b.eventsSince(before), "for-old-page"), "crossed into the next page");
        assertEquals(List.of("for-new-page 2"), named(b.eventsSince(before), "for-new-page"));
    }

    /** destroy() frees the queue; nothing queued is delivered afterwards (#186). */
    @Test
    void destroyDiscardsTheQueue() throws Exception
    {
        final TestBridge b = new TestBridge();
        final JFrame[] f = new JFrame[1];
        final ReactivePanel p = shownPanel("lc-destroy-queue", b, f);
        onEdt(() -> {
            f[0].setVisible(false);
            return null;
        });
        await("pause", p::isPaused);
        final int before = b.events.size();
        p.emit("never", "1");
        await("queued", () -> p.pausedQueueSize() == 1);
        onEdt(() -> {
            p.destroy();
            return null;
        });
        assertEquals(0, p.pausedQueueSize(), "destroy() frees the queue");
        p.emit("never", "2");
        Thread.sleep(300);
        assertEquals(0, p.pausedQueueSize());
        assertEquals(List.of(), named(b.eventsSince(before), "never"));
    }

    /** BHV-HI-24: a pause the host asked for holds across detach and re-attach; a detach pause doesn't stick. */
    @Test
    void hostPauseHoldsAcrossDetachButDetachPauseDoesNot() throws Exception
    {
        final TestBridge b = new TestBridge();
        final JFrame[] f = new JFrame[1];
        final ReactivePanel p = shownPanel("lc-host", b, f);
        onEdt(() -> {
            p.pause();
            return null;
        });
        assertTrue(p.isPaused());
        assertEquals(1, p.pauseCount());
        onEdt(() -> {
            f[0].getContentPane().remove(p);
            f[0].getContentPane().add(p);
            f[0].validate();
            return null;
        });
        Thread.sleep(200);
        assertTrue(p.isPaused(), "re-attach resumed a panel the host paused");
        assertEquals(1, p.pauseCount());
        assertEquals(1, p.resumeCount());
        onEdt(() -> {
            p.resume();
            return null;
        });
        assertFalse(p.isPaused());
        assertEquals(2, p.resumeCount());

        // A detach pause is not the host's intent: re-attaching resumes.
        onEdt(() -> {
            f[0].getContentPane().remove(p);
            f[0].validate();
            return null;
        });
        await("detach pause", p::isPaused);
        onEdt(() -> {
            f[0].getContentPane().add(p);
            f[0].validate();
            return null;
        });
        await("re-attach resume", () -> !p.isPaused());
        assertEquals(2, p.pauseCount());
        assertEquals(3, p.resumeCount());
    }

    /** removeComponent takes the panel out of TAKX: that only pauses. destroy() releases it, once. */
    @Test
    void onlyDestroyReleasesTheWebViewBridgeAndAssetServer() throws Exception
    {
        final TestBridge b = new TestBridge();
        final JFrame[] f = new JFrame[1];
        final int panelsBefore = ReactiveRuntime.openPanels();
        final ReactivePanel p = shownPanel("lc-destroy", b, f);
        final WeakReference<Object> webView = new WeakReference<>(PanelFx.webView(p));
        assertTrue(webView.get() != null);
        assertEquals(1, AssetServers.leases("lc-destroy"));
        assertEquals(panelsBefore + 1, ReactiveRuntime.openPanels());

        onEdt(() -> {
            f[0].getContentPane().remove(p);
            f[0].validate();
            return null;
        });
        await("pause on removal", p::isPaused);
        Thread.sleep(300);
        assertFalse(p.isDestroyed(), "a detach destroyed the panel");
        assertTrue(p.holdsBridge());
        assertEquals(1, AssetServers.leases("lc-destroy"));
        assertEquals(1, p.injections());

        final List<String> destroyed = new CopyOnWriteArrayList<>();
        p.addLifecycleListener(new ReactivePanel.LifecycleListener()
        {
            public void destroyed()
            {
                destroyed.add("destroyed");
            }
        });
        onEdt(() -> {
            p.destroy();
            p.destroy();
            p.dispose(); // the #6 name, same call
            return null;
        });
        assertTrue(p.isDestroyed());
        assertEquals(List.of("destroyed"), destroyed);
        assertFalse(p.holdsBridge(), "the bridge object is still referenced");
        assertEquals(0, AssetServers.leases("lc-destroy"), "the asset server lease was not released");
        assertEquals(panelsBefore, ReactiveRuntime.openPanels());
        // The WebView can be collected even though the panel object itself is still referenced here (TAKX keeps a
        // removed component until the plugin docks its next one).
        await("the WebView to be collected", () -> {
            System.gc();
            return webView.get() == null;
        });
        // Never Platform.exit(): the toolkit still runs and still makes panels.
        assertFalse(Platform.isImplicitExit());
        final CountDownLatch fxAlive = new CountDownLatch(1);
        Platform.runLater(fxAlive::countDown);
        assertTrue(fxAlive.await(10, TimeUnit.SECONDS), "the FX thread is gone");
        // Re-attaching a destroyed panel doesn't bring it back.
        onEdt(() -> {
            f[0].getContentPane().add(p);
            f[0].validate();
            return null;
        });
        Thread.sleep(200);
        assertTrue(p.isDestroyed());
        assertEquals(1, p.injections());
    }

    /**
     * A page whose bundle runs after the load event (as in TAKX) and loads while the panel is paused reads the
     * real state at startup from window._takxPanel, then gets the change as an event.
     */
    @Test
    void pageLoadedWhilePausedReadsTheCurrentStateAtStartup() throws Exception
    {
        final TestBridge b = new TestBridge();
        final JFrame[] f = new JFrame[1];
        final ReactivePanel p = onEdt(() -> {
            final ReactivePanel panel = ReactivePanel.builder("lc-paused-load", ReactivePanelLifecycleFxTest.class)
                    .webRoot("bigweb").bridge(b).consoleSink((o, p_, m, s, l) -> { }).build();
            panels.add(panel);
            panel.pause(); // the host paused it before the page loaded
            f[0] = frame(panel);
            return panel;
        });
        await("the large bundle's ready()", () -> !b.ready.isEmpty());
        assertTrue(p.isPaused());
        assertTrue(b.ready.get(0).contains("\"visible\":false"), b.ready.get(0));
        onEdt(() -> {
            p.resume();
            return null;
        });
        await("dropDownVisible true", () -> b.events.contains("dropDownVisible true"));
    }

    /**
     * window._takxPanel.isVisible() always agrees with the last dropDownVisible the page received, even while the EDT
     * is still busy in the pause/resume (slow lifecycle listeners widen that window).
     */
    @Test
    void isVisibleAgreesWithTheLastDeliveredEvent() throws Exception
    {
        final TestBridge b = new TestBridge();
        final JFrame[] f = new JFrame[1];
        final ReactivePanel p = shownPanel("lc-agree", b, f);
        p.addLifecycleListener(new ReactivePanel.LifecycleListener()
        {
            private void slow()
            {
                try
                {
                    Thread.sleep(400); // the FX thread delivers the event meanwhile
                } catch (InterruptedException e)
                {
                    Thread.currentThread().interrupt();
                }
            }

            public void paused()
            {
                slow();
            }

            public void resumed()
            {
                slow();
            }
        });
        for (int i = 0; i < 2; i++)
        {
            onEdt(() -> {
                f[0].setVisible(false);
                return null;
            });
            onEdt(() -> {
                f[0].setVisible(true);
                return null;
            });
        }
        await("4 visibility reads", () -> b.events.stream().filter(e -> e.startsWith("visible-read ")).count() >= 4);
        final List<String> pairs = new ArrayList<>();
        String last = null;
        for (String e : b.events)
        {
            if (e.startsWith("dropDownVisible ")) last = e.substring("dropDownVisible ".length());
            if (e.startsWith("visible-read ")) pairs.add(last + "/" + e.substring("visible-read ".length()));
        }
        assertEquals(List.of("false/false", "true/true", "false/false", "true/true"), pairs);
    }

    /** A shown panel's page reads true at startup. */
    @Test
    void shownPageReadsVisibleAtStartup() throws Exception
    {
        final TestBridge b = new TestBridge();
        shownPanel("lc-shown-load", b, new JFrame[1]);
        assertTrue(b.ready.get(0).contains("\"visible\":true"), b.ready.get(0));
    }

    /** destroy() racing the WebView's creation: an attach after release must not keep the engine (and WebView). */
    @Test
    void injectorAttachedAfterReleaseHoldsNoEngine() throws Exception
    {
        final BridgeInjector late = new BridgeInjector("lc-race", new TestBridge());
        final BridgeInjector early = new BridgeInjector("lc-race", new TestBridge());
        late.release(); // destroy() ran first ...
        final FutureTask<Void> onFx = new FutureTask<>(() -> {
            late.attach(new javafx.scene.web.WebEngine(), new NavigationPolicy("http://127.0.0.1:9")); // ... then createWebView attached
            early.attach(new javafx.scene.web.WebEngine(), new NavigationPolicy("http://127.0.0.1:9"));
            return null;
        });
        Platform.runLater(onFx);
        onFx.get(30, TimeUnit.SECONDS);
        assertFalse(late.holdsEngine(), "attach after release kept the WebEngine");
        assertTrue(early.holdsEngine());
        early.release();
        assertFalse(early.holdsEngine());
    }

    /** destroy() in the same EDT turn as build(): no WebView stays reachable through the panel. */
    @Test
    void destroyRightAfterBuildLeavesNothingReachable() throws Exception
    {
        final ReactivePanel p = onEdt(() -> {
            final ReactivePanel panel = ReactivePanel.builder("lc-destroy-early", ReactivePanelLifecycleFxTest.class)
                    .webRoot("testweb").bridge(new TestBridge()).consoleSink((o, p_, m, s, l) -> { }).build();
            panel.destroy();
            return panel;
        });
        final CountDownLatch fx = new CountDownLatch(1);
        Platform.runLater(fx::countDown);
        assertTrue(fx.await(10, TimeUnit.SECONDS));
        assertTrue(p.isDestroyed());
        assertTrue(PanelFx.webView(p) == null);
        assertFalse(p.holdsBridge());
    }

    /** The threading rule: showing changes, pause, resume and destroy never wait on the FX thread. */
    @Test
    void lifecycleOnTheEdtNeverWaitsOnFx() throws Exception
    {
        final TestBridge b = new TestBridge();
        final JFrame[] f = new JFrame[1];
        final ReactivePanel p = shownPanel("lc-stalled", b, f);
        final CountDownLatch stalled = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        Platform.runLater(() -> {
            stalled.countDown();
            try
            {
                release.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(stalled.await(10, TimeUnit.SECONDS));
        try
        {
            final long t0 = System.nanoTime();
            onEdt(() -> {
                final JPanel other = new JPanel(new BorderLayout());
                f[0].getContentPane().remove(p);
                f[0].validate();
                other.add(p);
                f[0].getContentPane().add(other);
                f[0].validate();
                p.pause();
                p.resume();
                f[0].setVisible(false);
                f[0].setVisible(true);
                p.destroy();
                return null;
            });
            final long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(ms < EDT_BUDGET_MS, "EDT lifecycle work took " + ms + " ms with FX stalled");
        } finally
        {
            release.countDown();
        }
        assertTrue(p.isDestroyed());
    }
}
