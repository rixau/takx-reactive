package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The slow-call watchdog (#190) in a real WebView ({@code asyncweb}): a page's slow synchronous call logs one warning
 * naming the plugin, bridge, method and duration, never an argument; fast calls log nothing; a call that hangs the
 * JavaFX thread is reported while it runs, by the watchdog thread, with the JavaFX thread's stack and the EDT's. With
 * {@code TAKX_REACTIVE_BENCH=1}, also measures what the timing costs a fast call. Needs a display (xvfb in CI).
 */
class SlowCallFxTest
{
    private static final Duration LOAD = Duration.ofSeconds(30);
    private final List<ReactivePanel> panels = new ArrayList<>();
    private final List<JFrame> frames = new ArrayList<>();
    private final List<String> lines = new CopyOnWriteArrayList<>();
    private final List<SlowTestBridge> bridges = new ArrayList<>();
    private SlowCallWatchdog watchdog;

    @AfterEach
    void cleanup() throws Exception
    {
        for (SlowTestBridge b : bridges) b.release.countDown();
        onEdt(() -> {
            for (ReactivePanel p : panels) p.destroy();
            for (JFrame f : frames) f.dispose();
            return null;
        });
        if (watchdog != null) watchdog.close();
    }

    private ReactivePanel panel(String owner, TestBridge core, SlowTestBridge api) throws Exception
    {
        bridges.add(api);
        final ReactivePanel p = onEdt(() -> ReactivePanel.builder(owner, SlowCallFxTest.class).webRoot("asyncweb")
                .bridge(core).addBridge("api", api).consoleSink((o, pn, m, s, l) -> { }).build());
        panels.add(p);
        await(owner + " page ready", () -> !core.ready.isEmpty());
        return p;
    }

    private SlowCallWatchdog testWatchdog(long warn, long hang)
    {
        watchdog = new SlowCallWatchdog(warn, hang, 60_000, lines::add, SlowCallWatchdog::isFxThread);
        return watchdog;
    }

    private static void cmd(ReactivePanel p, String op, String id, String method, String argsJson, int times)
    {
        p.emit("cmd", "{\"op\":\"" + op + "\",\"id\":" + Json.quote(id) + ",\"bridge\":\"api\",\"method\":"
                + Json.quote(method) + ",\"args\":" + argsJson + ",\"times\":" + times + "}");
    }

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
        await(name + " " + id + " (page reported " + b.events + ")", () -> report(b, name, id) != null);
        return report(b, name, id);
    }

    private String awaitLine(String containing) throws InterruptedException
    {
        await("a log line with \"" + containing + "\" (got " + lines + ")",
                () -> lines.stream().anyMatch(l -> l.contains(containing)));
        return lines.stream().filter(l -> l.contains(containing)).findFirst().orElseThrow();
    }

    @Test
    void aSlowSyncCallLogsOnceWithItsNamesAndNoArgumentAndFastCallsLogNothing() throws Exception
    {
        final TestBridge core = new TestBridge();
        final ReactivePanel p = panel("slow-fx", core, new SlowTestBridge());
        p.setSlowCallWatchdog(testWatchdog(150, 0));

        cmd(p, "call", "fast", "fast", "[]", 200);
        awaitReport(core, "returned", "fast#199");
        cmd(p, "call", "slow", "slow", "[300, \"hunter2-secret\"]", 1);
        assertEquals("slept", ((Map<?, ?>) awaitReport(core, "returned", "slow").get("sync")).get("value"));

        final String l = awaitLine("slow synchronous bridge call");
        assertTrue(l.startsWith("[takx-reactive] slow-fx: slow synchronous bridge call api.slow took "), l);
        assertTrue(l.contains(" ms on JavaFX Application Thread (warning at 150 ms)"), l);
        final long ms = Long.parseLong(l.replaceAll("^.* took (\\d+) ms .*$", "$1"));
        assertTrue(ms >= 300 && ms < 10_000, l);
        assertEquals(1, lines.size(), "only the slow call, once: " + lines);
        for (String x : lines) assertFalse(x.contains("hunter2") || x.contains("300,"), "an argument was logged: " + x);
    }

    @Test
    void aCallThatHangsTheFxThreadIsReportedWhileItRunsWithTheFxAndEdtStacks() throws Exception
    {
        final TestBridge core = new TestBridge();
        final SlowTestBridge api = new SlowTestBridge();
        final ReactivePanel p = panel("hang-fx", core, api);
        p.setSlowCallWatchdog(testWatchdog(150, 600));

        final long t0 = System.nanoTime();
        cmd(p, "call", "hang", "hang", "[]", 1);
        await("the hang to start", () -> api.hanging.get() == 1);
        final String r = awaitLine("is still running");
        final long after = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        // Reported while the JavaFX thread is still blocked: the page hasn't had its answer.
        assertEquals(null, report(core, "returned", "hang"));
        assertTrue(after < 600 + 150 + 2_000, "reported after " + after + " ms");
        assertTrue(r.startsWith("[takx-reactive] hang-fx: synchronous bridge call api.hang is still running after "), r);
        assertTrue(r.contains("JavaFX Application Thread stack:") && r.contains("SlowTestBridge.hang"), r);
        assertTrue(r.contains("(the EDT) stack:"), r);

        api.release.countDown();
        assertEquals("released", ((Map<?, ?>) awaitReport(core, "returned", "hang").get("sync")).get("value"));
        awaitLine("api.hang returned after ");
        assertEquals(1, lines.stream().filter(x -> x.contains("is still running")).count(), String.valueOf(lines));
    }

    /**
     * What the timing costs a fast call: the page makes N synchronous calls to a method that returns at once, with the
     * runtime's watchdog and with none (alternating rounds, median), and the watchdog's enter/exit pair alone. Prints
     * the numbers for the PR; asserts only a loose bound. Off unless TAKX_REACTIVE_BENCH=1 (CI doesn't time things).
     */
    @Test
    void benchmarkTheCostOfTimingAFastCall() throws Exception
    {
        Assumptions.assumeTrue("1".equals(System.getenv("TAKX_REACTIVE_BENCH")), "TAKX_REACTIVE_BENCH=1 to run");
        final TestBridge core = new TestBridge();
        final ReactivePanel p = panel("bench-fx", core, new SlowTestBridge());
        final int n = 20_000;
        final int rounds = 9;
        final double[] on = new double[rounds];
        final double[] off = new double[rounds];
        for (int warm = 0; warm < 3; warm++) bench(p, core, "w" + warm, n); // JIT both paths
        p.setSlowCallWatchdog(null);
        for (int warm = 0; warm < 3; warm++) bench(p, core, "x" + warm, n);
        for (int i = 0; i < rounds; i++)
        {
            p.setSlowCallWatchdog(SlowCallWatchdog.shared());
            on[i] = bench(p, core, "on" + i, n);
            p.setSlowCallWatchdog(null);
            off[i] = bench(p, core, "off" + i, n);
        }
        final double mOn = median(on), mOff = median(off);
        // The enter/exit pair alone, as on the JavaFX thread (tracked, the hang chain written and cleared).
        final SlowCallWatchdog w = new SlowCallWatchdog(250, 3_000, 60_000, x -> { }, t -> true);
        final BridgeDispatch d = new BridgeDispatch("bench", "api", new SlowTestBridge());
        final double[] pair = new double[rounds];
        for (int i = 0; i < rounds + 3; i++)
        {
            final int m = 5_000_000;
            final long t0 = System.nanoTime();
            for (int j = 0; j < m; j++) w.exit(w.enter(d, "fast"));
            if (i >= 3) pair[i - 3] = (System.nanoTime() - t0) / (double) m;
        }
        System.out.printf("[bench #190] page -> Java fast sync call, %d calls x %d rounds (median): watchdog on %.0f ns/call,"
                + " off %.0f ns/call, difference %.0f ns (%.1f%%); enter+exit alone %.1f ns (rounds on %s off %s)%n", n,
                rounds, mOn, mOff, mOn - mOff, 100 * (mOn - mOff) / mOff, median(pair), Arrays.toString(round(on)),
                Arrays.toString(round(off)));
        assertTrue(median(pair) < 1_000, "enter+exit took " + median(pair) + " ns");
    }

    private static double bench(ReactivePanel p, TestBridge core, String id, int n) throws InterruptedException
    {
        cmd(p, "bench", id, "fast", "[]", n);
        final Map<String, Object> r = awaitReport(core, "bench", id);
        return ((Number) r.get("ms")).doubleValue() * 1e6 / n;
    }

    private static double median(double[] v)
    {
        final double[] s = v.clone();
        Arrays.sort(s);
        return s[s.length / 2];
    }

    private static long[] round(double[] v)
    {
        return Arrays.stream(v).mapToLong(Math::round).toArray();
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
