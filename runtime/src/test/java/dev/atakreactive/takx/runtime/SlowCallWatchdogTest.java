package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The slow-call watchdog (#190) without JavaFX: a slow call logs once with the plugin, bridge, method and duration; a
 * fast one logs nothing; the rate limit counts what it left out; a hanging call is reported while it runs, within its
 * threshold, with the stack of the thread it runs on; thresholds come from system properties. Every wait is bounded.
 */
class SlowCallWatchdogTest
{
    private final List<String> lines = new CopyOnWriteArrayList<>();
    private SlowCallWatchdog watchdog;

    @AfterEach
    void close()
    {
        if (watchdog != null) watchdog.close();
    }

    private SlowCallWatchdog watchdog(long warn, long hang, long interval)
    {
        watchdog = new SlowCallWatchdog(warn, hang, interval, lines::add, t -> true);
        watchdog.ensureStarted();
        return watchdog;
    }

    private static BridgeDispatch dispatch(String owner, String name)
    {
        return new BridgeDispatch(owner, name, new SlowTestBridge());
    }

    private static void call(SlowCallWatchdog w, BridgeDispatch d, String method, long sleepMs) throws InterruptedException
    {
        final SlowCallWatchdog.Frame f = w.enter(d, method);
        try
        {
            if (sleepMs > 0) Thread.sleep(sleepMs);
        } finally
        {
            w.exit(f);
        }
    }

    @Test
    void aSlowCallLogsOnceNamingPluginBridgeMethodAndDuration() throws Exception
    {
        final SlowCallWatchdog w = watchdog(50, 0, 60_000);
        final BridgeDispatch d = dispatch("my-plugin", "_api");
        call(w, d, "slow", 80);
        assertEquals(1, lines.size(), String.valueOf(lines));
        final String l = lines.get(0);
        assertTrue(l.startsWith("[takx-reactive] my-plugin: slow synchronous bridge call _api.slow took "), l);
        final long ms = Long.parseLong(l.replaceAll("^.* took (\\d+) ms .*$", "$1"));
        assertTrue(ms >= 80 && ms < 5_000, l);
        assertTrue(l.contains(" ms on " + Thread.currentThread().getName() + " (warning at 50 ms)"), l);
        assertTrue(l.contains("@BridgeMethod(async = true)"), l);
    }

    @Test
    void aFastCallLogsNothing() throws Exception
    {
        final SlowCallWatchdog w = watchdog(50, 200, 60_000);
        final BridgeDispatch d = dispatch("my-plugin", "_api");
        for (int i = 0; i < 1_000; i++) call(w, d, "fast", 0);
        call(w, d, "fast", 5);
        Thread.sleep(300); // past the hang threshold: nothing is running, so the watchdog reports nothing either
        assertEquals(List.of(), lines);
    }

    @Test
    void theRateLimitLogsOncePerMethodAndCountsWhatItLeftOut() throws Exception
    {
        final SlowCallWatchdog w = watchdog(20, 0, 300);
        final BridgeDispatch d = dispatch("p", "_api");
        call(w, d, "slow", 30);
        call(w, d, "slow", 30);
        call(w, d, "slow", 45);
        call(w, d, "other", 30); // another method has its own limit
        assertEquals(2, lines.size(), String.valueOf(lines));
        assertTrue(lines.get(1).contains("_api.other took"), lines.get(1));
        Thread.sleep(350);
        call(w, d, "slow", 30);
        assertEquals(3, lines.size(), String.valueOf(lines));
        final String l = lines.get(2);
        assertTrue(l.contains("_api.slow took") && l.contains("; 2 more slow calls of it since the last warning, up to "), l);
        final long max = Long.parseLong(l.replaceAll("^.*up to (\\d+) ms.*$", "$1"));
        assertTrue(max >= 45, l);
        // Another plugin's method of the same name is another method.
        call(w, dispatch("q", "_api"), "slow", 30);
        assertEquals(4, lines.size(), String.valueOf(lines));
    }

    @Test
    void theCoreBridgeGetsTheEdtAdvice() throws Exception
    {
        final SlowCallWatchdog w = watchdog(10, 0, 60_000);
        call(w, dispatch("p", BridgeInjector.BRIDGE_GLOBAL), "getSelfLocation", 20);
        assertTrue(lines.get(0).contains("_takx.getSelfLocation took") && lines.get(0).contains("EDT was busy or blocked"),
                lines.get(0));
    }

    /** A recognisable frame for the hang report's stack. */
    private static void parkHere(CountDownLatch release) throws InterruptedException
    {
        assertTrue(release.await(20, TimeUnit.SECONDS));
    }

    @Test
    void aHangingCallIsReportedWhileItRunsWithinItsThresholdWithItsStack() throws Exception
    {
        final SlowCallWatchdog w = watchdog(50, 300, 60_000);
        final BridgeDispatch d = dispatch("hung-plugin", "_api");
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch entered = new CountDownLatch(1);
        final long[] t0 = new long[1];
        final Thread caller = new Thread(() -> {
            try
            {
                final SlowCallWatchdog.Frame outer = w.enter(d, "outer");
                try
                {
                    final SlowCallWatchdog.Frame f = w.enter(d, "hang");
                    t0[0] = System.nanoTime();
                    entered.countDown();
                    try
                    {
                        parkHere(release);
                    } finally
                    {
                        w.exit(f);
                    }
                } finally
                {
                    w.exit(outer);
                }
            } catch (InterruptedException ignored)
            {
                // the test failed and gave up
            }
        }, "fake-fx-thread");
        caller.setDaemon(true);
        caller.start();
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (lines.isEmpty() && System.nanoTime() < deadline) Thread.sleep(5);
        final long reportedAfter = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0[0]);
        assertEquals(1, lines.size(), "reported once, while it runs: " + lines);
        assertTrue(caller.isAlive(), "the call is still running");
        // Within the threshold plus one watchdog period (hang/4 = 75 ms), with slack for a loaded machine.
        assertTrue(reportedAfter >= 300 && reportedAfter < 300 + 75 + 600, "reported after " + reportedAfter + " ms");
        final String r = lines.get(0);
        assertTrue(r.startsWith("[takx-reactive] hung-plugin: synchronous bridge call _api.hang is still running after "), r);
        assertTrue(r.contains(" on fake-fx-thread (reported at 300 ms)"), r);
        assertTrue(r.contains("fake-fx-thread stack:") && r.contains("SlowCallWatchdogTest.parkHere"), r);
        // The innermost call is the one reported; the outer one isn't reported again for the same hang.
        Thread.sleep(400);
        assertEquals(1, lines.stream().filter(x -> x.contains("is still running")).count(), String.valueOf(lines));

        release.countDown();
        caller.join(10_000);
        assertFalse(caller.isAlive());
        assertTrue(lines.stream().anyMatch(x -> x.contains("_api.hang returned after ")
                && x.contains("(it was reported as still running at 300 ms)")), String.valueOf(lines));
    }

    /**
     * Review round 1: an outer call that is reported as hung, then re-enters the page, which makes an inner call that
     * hangs too. That is one freeze of the thread, so one hang report. Both calls still log how they ended.
     */
    @Test
    void staggeredNestedHangsAreOneFreezeAndOneReport() throws Exception
    {
        final SlowCallWatchdog w = watchdog(50, 300, 60_000);
        final BridgeDispatch d = dispatch("p", "_api");
        final SlowCallWatchdog.Frame outer = w.enter(d, "outer");
        try
        {
            Thread.sleep(500);
            final SlowCallWatchdog.Frame inner = w.enter(d, "inner");
            try
            {
                Thread.sleep(600);
            } finally
            {
                w.exit(inner);
            }
        } finally
        {
            w.exit(outer);
        }
        Thread.sleep(200); // a watchdog pass after both returned: nothing more
        final List<String> hangs = lines.stream().filter(x -> x.contains("is still running")).toList();
        assertEquals(1, hangs.size(), String.valueOf(lines));
        assertTrue(hangs.get(0).contains("_api.outer is still running"), hangs.get(0));
        assertTrue(lines.stream().anyMatch(x -> x.contains("_api.inner took ")), String.valueOf(lines));
        assertTrue(lines.stream().anyMatch(x -> x.contains("_api.outer returned after ")), String.valueOf(lines));
    }

    @Test
    void thresholdsComeFromSystemPropertiesWithDefaults()
    {
        final SlowCallWatchdog def = SlowCallWatchdog.fromProperties(k -> null);
        assertEquals(250, def.warnMillis());
        assertEquals(3_000, def.hangMillis());
        final Map<String, String> p = Map.of(SlowCallWatchdog.WARN_PROPERTY, "100", SlowCallWatchdog.HANG_PROPERTY, "0",
                SlowCallWatchdog.LOG_INTERVAL_PROPERTY, "nope");
        final SlowCallWatchdog set = SlowCallWatchdog.fromProperties(p::get);
        assertEquals(100, set.warnMillis());
        assertEquals(0, set.hangMillis()); // off
        assertEquals(60_000, SlowCallWatchdog.millis(p::get, SlowCallWatchdog.LOG_INTERVAL_PROPERTY, 60_000));
    }

    @Test
    void offMeansOff() throws Exception
    {
        final SlowCallWatchdog w = watchdog(0, 0, 0);
        call(w, dispatch("p", "_api"), "slow", 30);
        assertEquals(List.of(), lines);
    }
}
