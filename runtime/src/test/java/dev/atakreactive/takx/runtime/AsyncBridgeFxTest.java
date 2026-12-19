package dev.atakreactive.takx.runtime;

import javafx.application.Platform;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Async custom bridge methods (#189) in real WebViews ({@code asyncweb}): the page gets a promise at once, the method
 * runs on the plugin's named daemon bridge threads (never the JavaFX thread or the EDT), the promise settles with
 * converted values or a plain JS Error, a timeout rejects and interrupts, results never reach another page, a paused
 * panel gets its result on resume, destroy() cancels and shuts the executor, and one plugin's blocked call never delays
 * another's synchronous call. Every wait is bounded; no sleep is an assertion. Needs a display (xvfb in CI).
 */
class AsyncBridgeFxTest
{
    private static final Duration LOAD = Duration.ofSeconds(30);
    private final List<ReactivePanel> panels = new ArrayList<>();
    private final List<JFrame> frames = new ArrayList<>();

    @AfterEach
    void cleanup() throws Exception
    {
        onEdt(() -> {
            for (ReactivePanel p : panels) p.destroy();
            for (JFrame f : frames) f.dispose();
            return null;
        });
    }

    private ReactivePanel panel(String owner, TestBridge core, AsyncTestBridge bridge) throws Exception
    {
        final ReactivePanel p = onEdt(() -> ReactivePanel.builder(owner, AsyncBridgeFxTest.class).webRoot("asyncweb")
                .bridge(core).addBridge("api", bridge).consoleSink((o, pn, m, s, l) -> { }).build());
        panels.add(p);
        await(owner + " page ready", () -> !core.ready.isEmpty());
        return p;
    }

    /** The page calls {@code api.<method>(args)} ({@code times} times); ids are {@code id} or {@code id#i}. */
    private static void call(ReactivePanel p, String id, String method, String argsJson, int times)
    {
        p.emit("cmd", "{\"op\":\"call\",\"id\":" + Json.quote(id) + ",\"bridge\":\"api\",\"method\":"
                + Json.quote(method) + ",\"args\":" + argsJson + ",\"times\":" + times + "}");
    }

    private static void call(ReactivePanel p, String id, String method, String argsJson)
    {
        call(p, id, method, argsJson, 1);
    }

    /** The page's report {@code name} for call {@code id}, or null. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> report(TestBridge b, String name, String id)
    {
        for (String e : b.events)
        {
            if (!e.startsWith(name + " ")) continue;
            final Map<String, Object> m = (Map<String, Object>) Json.parse(e.substring(name.length() + 1));
            if (id.equals(m.get("id"))) return m;
        }
        return null;
    }

    private static Map<String, Object> awaitReport(TestBridge b, String name, String id) throws InterruptedException
    {
        try
        {
            await(name + " " + id, () -> report(b, name, id) != null);
        } catch (AssertionError e)
        {
            throw new AssertionError(e.getMessage() + "; the page reported " + b.events, e);
        }
        return report(b, name, id);
    }

    /** Settled either way: the rejected or resolved report. */
    private static boolean settled(TestBridge b, String id)
    {
        return report(b, "resolved", id) != null || report(b, "rejected", id) != null;
    }

    @Test
    void thePageGetsAPromiseThatSettlesWithConvertedValuesOrAPlainError() throws Exception
    {
        final TestBridge core = new TestBridge();
        final AsyncTestBridge api = new AsyncTestBridge();
        final ReactivePanel p = panel("async-one", core, api);

        call(p, "n", "number", "[]");
        call(p, "y", "yes", "[]");
        call(p, "v", "nothing", "[]");
        call(p, "z", "nothingThere", "[]");
        call(p, "s", "echo", "[\"x\"]");
        call(p, "boom", "boom", "[]");
        call(p, "obj", "echo", "[{\"a\":1}]");
        call(p, "argc", "echo", "[]");
        call(p, "sync", "ping", "[]");

        // A promise, at once, for every async call; the sync method still answers directly.
        for (String id : List.of("n", "y", "v", "z", "s", "boom", "obj", "argc"))
        {
            assertEquals(true, awaitReport(core, "returned", id).get("isPromise"), id);
        }
        assertEquals(Map.of("type", "string", "value", "pong fx=true"), awaitReport(core, "returned", "sync").get("sync"));

        assertEquals(Map.of("id", "n", "type", "number", "value", 42L), num(awaitReport(core, "resolved", "n")));
        assertEquals(true, awaitReport(core, "resolved", "y").get("value"));
        assertEquals("(undefined)", awaitReport(core, "resolved", "v").get("value"));
        assertEquals("object", awaitReport(core, "resolved", "z").get("type")); // null
        assertEquals("echo x", awaitReport(core, "resolved", "s").get("value"));

        // The method's exception: the same text a synchronous call throws, on a plain JS Error, nothing else on it.
        final Map<String, Object> boom = awaitReport(core, "rejected", "boom");
        assertEquals("java.lang.IllegalStateException: nope", boom.get("message"));
        assertEquals(true, boom.get("isError"));
        assertEquals(true, boom.get("proto"));
        assertEquals(List.of("column", "line", "message", "sourceURL", "stack").containsAll(stringList(boom.get("keys"))), true,
                "only a JS Error's own properties: " + boom.get("keys"));

        // A JS object can't go to a bridge thread; a wrong argument count rejects too. Neither ran the method.
        assertTrue(String.valueOf(awaitReport(core, "rejected", "obj").get("message")).contains("api.echo is async and "
                + "can't take a JS object"), String.valueOf(report(core, "rejected", "obj")));
        assertEquals("echo takes 1 argument", awaitReport(core, "rejected", "argc").get("message"));

        // Every call ran on the plugin's named daemon bridge threads, never the JavaFX thread or the EDT.
        assertEquals(2, api.threads.size(), String.valueOf(api.threads)); // number and nothing record theirs
        for (String t : api.threads)
        {
            assertTrue(t.matches("takx-reactive-async-one-bridge-[1-4] daemon=true fx=false edt=false"), t);
        }
        await("nothing pending", () -> p.asyncCalls().pending() == 0);
    }

    /** JSON numbers parse as Long or Double; compare as long. */
    private static Map<String, Object> num(Map<String, Object> m)
    {
        final Map<String, Object> out = new java.util.HashMap<>(m);
        out.put("value", ((Number) m.get("value")).longValue());
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object o)
    {
        return (List<String>) o;
    }

    /**
     * The isolation criterion: plugin A's async call blocks its bridge thread; meanwhile plugin B's synchronous call
     * answers and the JavaFX thread runs other work. Deterministic: A's method can't return until the test releases it,
     * so B's answer (and the FX probe) arriving at all proves neither waited for A.
     */
    @Test
    void aBlockedAsyncCallInOnePluginNeverDelaysAnotherPluginsSyncCallOrTheFxThread() throws Exception
    {
        final TestBridge coreA = new TestBridge();
        final AsyncTestBridge apiA = new AsyncTestBridge();
        final TestBridge coreB = new TestBridge();
        final AsyncTestBridge apiB = new AsyncTestBridge();
        final ReactivePanel a = panel("async-a", coreA, apiA);
        final ReactivePanel b = panel("async-b", coreB, apiB);

        call(a, "blocked", "block", "[\"a\"]");
        assertEquals(true, awaitReport(coreA, "returned", "blocked").get("isPromise"));
        await("A's method to be running", () -> apiA.entered.get() == 1);

        // While A's method is blocked: B's synchronous call (on the JavaFX thread, through B's page) answers ...
        call(b, "ping", "ping", "[]");
        assertEquals("pong fx=true", ((Map<?, ?>) awaitReport(coreB, "returned", "ping").get("sync")).get("value"));
        // ... B's own async call runs on B's threads, not behind A's ...
        call(b, "num", "number", "[]");
        assertEquals("number", awaitReport(coreB, "resolved", "num").get("type"));
        assertTrue(apiB.threads.get(0).startsWith("takx-reactive-async-b-bridge-"), apiB.threads.get(0));
        // ... and the JavaFX thread is free.
        final CountDownLatch fx = new CountDownLatch(1);
        Platform.runLater(fx::countDown);
        assertTrue(fx.await(10, TimeUnit.SECONDS), "the JavaFX thread was blocked");
        assertNull(report(coreA, "resolved", "blocked"), "A settled before it was released");
        // The page's GC runs while A's call is pending; the call's state must survive it (only Java referenced it).
        a.emit("cmd", "{\"op\":\"churn\",\"id\":\"gc\"}");
        awaitReport(coreA, "churned", "gc");
        assertEquals(0, apiA.returnedLate.get());

        apiA.release.countDown();
        assertEquals("got a", awaitReport(coreA, "resolved", "blocked").get("value"));
        assertTrue(apiA.threads.get(0).startsWith("takx-reactive-async-a-bridge-1 "), apiA.threads.get(0));
    }

    @Test
    void aTimeoutRejectsLogsThePluginAndMethodAndInterruptsTheCall() throws Exception
    {
        final TestBridge core = new TestBridge();
        final AsyncTestBridge api = new AsyncTestBridge();
        final ReactivePanel p = panel("async-timeout", core, api);
        final String log = captureStderr(() -> {
            call(p, "h", "hang", "[]");
            final Map<String, Object> r = awaitReport(core, "rejected", "h");
            assertEquals("api.hang timed out after 300 ms", r.get("message"));
            assertEquals(true, r.get("isError"));
            await("the call to be interrupted", () -> api.interrupted.get() == 1);
            await("the timeout's log line", () -> p.asyncCalls().timedOut() == 1);
        });
        assertTrue(log.contains("async-timeout: async bridge call window.api.hang timed out after 300 ms"), log);
        // Settled once: the interrupted method's own exception is dropped, not a second settle.
        call(p, "after", "number", "[]");
        awaitReport(core, "resolved", "after");
        assertEquals(1, core.events.stream().filter(e -> e.startsWith("rejected ")).count());
        assertEquals(0, p.asyncCalls().pending());
    }

    /** A result for a page that has reloaded never reaches the new page; the old page's call is cancelled. */
    @Test
    void aReloadDropsTheOldPagesResultsAndCancelsItsCalls() throws Exception
    {
        final TestBridge core = new TestBridge();
        final AsyncTestBridge api = new AsyncTestBridge();
        final ReactivePanel p = panel("async-reload", core, api);
        call(p, "old", "block", "[\"old\"]");
        await("the old page's call to be running", () -> api.entered.get() == 1);
        p.emit("cmd", "{\"op\":\"reload\"}");
        await("the reload", () -> core.ready.size() == 2);
        await("the old call to be cancelled", () -> api.interrupted.get() == 1);
        assertEquals(1, p.asyncCalls().discarded());
        assertEquals(0, p.asyncCalls().pending());
        // The new page works, and its first result arrives with nothing of the old call before it.
        call(p, "new", "number", "[]");
        awaitReport(core, "resolved", "new");
        assertFalse(settled(core, "old"), "the old call's result reached a page");
    }

    /**
     * Review round 1: a call the page makes while the runtime is still injecting (here from a setter on the bridge's
     * name, before takxready) belongs to the page being injected, so its result is delivered, and a reload after it
     * still works. Before the fix it was tagged with the old page number and its promise never settled.
     */
    @Test
    void aCallMadeDuringInjectionSettles() throws Exception
    {
        final TestBridge core = new TestBridge();
        final AsyncTestBridge api = new AsyncTestBridge();
        final ReactivePanel p = onEdt(() -> ReactivePanel.builder("async-setter", AsyncBridgeFxTest.class)
                .webRoot("asyncsetterweb").bridge(core).addBridge("api", api).consoleSink((o, pn, m, s, l) -> { })
                .build());
        panels.add(p);
        assertEquals(true, awaitReport(core, "returned", "during").get("isPromise"));
        final Map<String, Object> r = awaitReport(core, "resolved", "during");
        assertEquals("number", r.get("type"));
        assertEquals(42L, ((Number) r.get("value")).longValue());
        assertEquals(0, p.asyncCalls().discarded());
        await("nothing pending", () -> p.asyncCalls().pending() == 0);
    }

    /**
     * Review round 2: the page navigates away while its call runs, and the WebView then shows another same-origin
     * document that never gets the bridge (it stops its own load). The old page's result is discarded, never run in
     * that document; a page loaded afterwards gets the bridge and its own calls settle.
     */
    @Test
    void aResultNeverRunsInAnotherDocumentBeforeItsInjection() throws Exception
    {
        final TestBridge core = new TestBridge();
        final AsyncTestBridge api = new AsyncTestBridge();
        final ReactivePanel p = panel("async-nav", core, api);
        call(p, "old", "block", "[\"old\"]");
        await("the call to be running", () -> api.entered.get() == 1);
        p.emit("cmd", "{\"op\":\"go\",\"url\":\"other.html\"}");
        await("the other document", () -> p.bridgeLocation() == null
                && "[]".equals(evalQuietly(p, "window.__got === undefined ? null : JSON.stringify(window.__got)")));
        api.release.countDown();
        // Waits for the drop itself: a call stops being pending only once its drop is counted (#288; before, this
        // read 0 now and then on the Windows runner, the drop counted just after the call left the pending set).
        await("the result to be settled in Java", () -> p.asyncCalls().pending() == 0);
        assertEquals(1, p.asyncCalls().discarded());
        // Everything queued on the JavaFX thread before this has run: the result, had it been delivered, would be in it.
        assertEquals("[]", evalInPage(p, "JSON.stringify(window.__got)"), "the old page's result ran in another document");
        assertEquals(1, p.injections(), "the other document was injected: the test proves nothing");
        assertFalse(settled(core, "old"));

        // A page loaded afterwards gets the bridge, and its own calls settle.
        evalInPage(p, "location.href = 'index.html'; null");
        await("the next page", () -> core.ready.size() == 2);
        call(p, "new", "number", "[]");
        assertEquals("number", awaitReport(core, "resolved", "new").get("type"));
    }

    private static Object evalQuietly(ReactivePanel p, String js)
    {
        try
        {
            return evalInPage(p, js);
        } catch (Exception e)
        {
            return null;
        }
    }

    /** Runs {@code js} in the panel's current document (FX thread), whatever it is; the page needs no bridge. */
    private static Object evalInPage(ReactivePanel p, String js) throws Exception
    {
        final FutureTask<Object> t = new FutureTask<>(() -> {
            final javafx.scene.web.WebView v = PanelFx.webView(p);
            return v == null ? null : v.getEngine().executeScript(js);
        });
        Platform.runLater(t);
        return t.get(10, TimeUnit.SECONDS);
    }

    /** While the panel is hidden its result waits with its events (#186) and arrives when it is shown again. */
    @Test
    void aPausedPanelGetsItsResultOnResumeAfterTheEventsBeforeIt() throws Exception
    {
        final TestBridge core = new TestBridge();
        final AsyncTestBridge api = new AsyncTestBridge();
        final JFrame[] f = new JFrame[1];
        final ReactivePanel p = onEdt(() -> {
            final ReactivePanel panel = ReactivePanel.builder("async-paused", AsyncBridgeFxTest.class)
                    .webRoot("asyncweb").bridge(core).addBridge("api", api).consoleSink((o, pn, m, s, l) -> { }).build();
            panels.add(panel);
            f[0] = frame(panel);
            return panel;
        });
        await("page ready", () -> !core.ready.isEmpty());
        await("shown", () -> p.resumeCount() == 1);

        call(p, "held", "block", "[\"held\"]");
        await("the call to be running", () -> api.entered.get() == 1);
        onEdt(() -> {
            f[0].setVisible(false);
            return null;
        });
        await("pause", p::isPaused);
        p.emit("mark", "1");
        api.release.countDown();
        // Settled in Java and queued for the paused page: the event and the result.
        await("the result to be queued", () -> p.pausedQueueSize() == 2);
        assertFalse(settled(core, "held"), "the result reached the paused page");
        assertEquals(1, p.asyncCalls().pending(), "a queued result still counts as pending");

        onEdt(() -> {
            f[0].setVisible(true);
            return null;
        });
        assertEquals("got held", awaitReport(core, "resolved", "held").get("value"));
        final List<String> ev = core.events;
        int before = -1, resolved = -1;
        for (int i = 0; i < ev.size(); i++)
        {
            if (ev.get(i).startsWith("mark ")) before = i;
            if (ev.get(i).startsWith("resolved ")) resolved = i;
        }
        assertTrue(before >= 0 && before < resolved, "in order with the event emitted before it: " + ev);
        assertEquals(0, p.asyncCalls().pending());
        assertEquals(0, p.eventsDroppedWhilePaused());
    }

    @Test
    void destroyCancelsPendingCallsDropsTheirResultsAndShutsTheExecutor() throws Exception
    {
        final TestBridge core = new TestBridge();
        final AsyncTestBridge api = new AsyncTestBridge();
        final ReactivePanel p = panel("async-destroy", core, api);
        call(p, "d", "block", "[\"d\"]");
        await("the call to be running", () -> api.entered.get() == 1);
        assertTrue(BridgeExecutors.running("async-destroy"));
        onEdt(() -> {
            p.destroy();
            return null;
        });
        assertFalse(BridgeExecutors.running("async-destroy"), "destroy() left the executor running");
        await("the call to be interrupted", () -> api.interrupted.get() == 1);
        assertEquals(1, p.asyncCalls().discarded());
        assertEquals(0, p.asyncCalls().pending());
        await("the bridge thread to end", () -> Thread.getAllStackTraces().keySet().stream()
                .noneMatch(t -> t.getName().startsWith("takx-reactive-async-destroy-bridge-")));
    }

    /** Bounded: beyond ASYNC_PENDING_PER_PAGE pending calls, a call rejects at once and nothing else is lost. */
    @Test
    void tooManyPendingCallsRejectAtOnce() throws Exception
    {
        final TestBridge core = new TestBridge();
        final AsyncTestBridge api = new AsyncTestBridge();
        final ReactivePanel p = panel("async-many", core, api);
        final int cap = BridgeMethod.ASYNC_PENDING_PER_PAGE;
        call(p, "m", "block", "[\"m\"]", cap + 1);
        final Map<String, Object> over = awaitReport(core, "rejected", "m#" + cap);
        assertTrue(String.valueOf(over.get("message")).startsWith("api.block: too many async calls pending (" + cap
                + ")"), String.valueOf(over));
        await("the first calls to run", () -> api.entered.get() == BridgeMethod.ASYNC_THREADS);
        assertEquals(cap, p.asyncCalls().pending());
        api.release.countDown();
        await("every accepted call to resolve", () -> core.events.stream().filter(e -> e.startsWith("resolved ")).count() == cap);
        assertEquals(BridgeMethod.ASYNC_THREADS, api.threads.stream().map(t -> t.substring(0, t.indexOf(' '))).distinct()
                .count(), "bounded to the plugin's threads");
    }

    // --- helpers

    private interface Body
    {
        void run() throws Exception;
    }

    private static String captureStderr(Body body) throws Exception
    {
        final PrintStream err = System.err;
        final ByteArrayOutputStream log = new ByteArrayOutputStream();
        System.setErr(new PrintStream(new OutputStream()
        {
            @Override
            public void write(int b)
            {
                synchronized (log)
                {
                    log.write(b);
                }
                err.write(b);
            }
        }, true));
        try
        {
            body.run();
        } finally
        {
            System.setErr(err);
        }
        synchronized (log)
        {
            return log.toString();
        }
    }

    private JFrame frame(java.awt.Component content)
    {
        final JFrame f = new JFrame("async test");
        f.getContentPane().setLayout(new BorderLayout());
        f.getContentPane().add(content, BorderLayout.CENTER);
        f.setSize(400, 300);
        f.setVisible(true);
        frames.add(f);
        return f;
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
