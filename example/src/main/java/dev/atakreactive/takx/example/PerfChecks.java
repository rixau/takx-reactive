package dev.atakreactive.takx.example;

import dev.atakreactive.takx.example.perf.NativePerfPanel;
import dev.atakreactive.takx.example.perf.PaintClock;
import dev.atakreactive.takx.example.perf.PerfConfig;
import dev.atakreactive.takx.example.perf.PerfJson;
import dev.atakreactive.takx.example.perf.PerfLoad;
import dev.atakreactive.takx.example.perf.PerfSampler;
import dev.atakreactive.takx.example.perf.PerfSession;
import dev.atakreactive.takx.example.perf.PerfStats;
import dev.atakreactive.takx.runtime.Json;
import dev.atakreactive.takx.runtime.ReactivePanel;
import dev.atakreactive.takx.runtime.ReactiveRuntime;
import gov.takx.api.mapobject.IMapObject;
import gov.takx.api.mapobject.IMapObjectManager;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.atakreactive.takx.example.HeadlessChecks.expect;
import static dev.atakreactive.takx.example.HeadlessChecks.onEdt;
import static dev.atakreactive.takx.example.HeadlessChecks.waitFor;

/**
 * The headless Perf harness (#103): check sets {@code perf} (everything), {@code perf-scenario} (round trips and the
 * scenario, run {@link PerfConfig#runs} times in this TAKX process for the leak check) and {@code perf-compare} (the
 * React panel against the native Swing panel under the same CoT load). Settings come from
 * {@code TAKX_REACTIVE_PERF_*} ({@link PerfConfig}).
 * <p>
 * Java opens and closes the panel (the {@code closed} and {@code closed-after} phases: the docked panel collapsed to
 * its button, so paused) and samples TAKX ({@link PerfSampler}); the page drives every phase in between
 * ({@code example/web/src/perf/scenario.ts}) and tags samples through {@code window.examplePerf}. The load is CoT
 * into TAKX's receive path ({@link PerfLoad}). Everything measured goes, raw, into
 * {@code <session dir>/perf/perf-run<k>.json} (schema {@code takx-reactive-perf/1}), which
 * {@code example/web/scripts/perf-table.ts} turns into tables. The checks only prove the harness ran and its data is
 * whole; the numbers are #106's. The bridge stress sets ({@code perf-deadline}, {@code perf-saturation},
 * {@code perf-soak}, {@code perf-hidden}, {@code perf-bulk}, {@code perf-reload}; #382) are {@link PerfStress}'s.
 */
final class PerfChecks
{
    static final String SET_ALL = "perf";
    static final String SET_SCENARIO = "perf-scenario";
    static final String SET_COMPARE = "perf-compare";
    /** 3 (#382): pings carry their due time; page batch rows, load periods, the batch timing and {@code stress}. */
    static final String SCHEMA = "takx-reactive-perf/3";
    /** Phases the page must report for each scenario run, in order (scenario.ts SCENARIO_PHASES). */
    static final List<String> PAGE_PHASES = List.of("idle", "subscribed", "load", "loaded", "churn", "unsubscribed",
            "cleanup", "cleaned");
    static final List<String> COMPARE_PHASES = List.of("compare-none", "compare-react", "compare-native");

    static boolean isPerfSet(String set)
    {
        return SET_ALL.equals(set) || SET_SCENARIO.equals(set) || SET_COMPARE.equals(set) || PerfStress.SETS.contains(set);
    }

    private final HeadlessChecks hc;
    private final ExamplePlugin plugin;
    private final CotInjection cot;
    private final String set;
    private final String startedAt = Instant.now().toString();
    private Object roundTrips;
    private final List<Map<String, Object>> scenario = new ArrayList<>();
    private final Map<String, Object> compare = new LinkedHashMap<>();
    private final Map<String, Object> leak = new LinkedHashMap<>();
    private PerfStress stress;

    PerfChecks(HeadlessChecks hc, ExamplePlugin plugin, CotInjection cot, String set)
    {
        this.hc = hc;
        this.plugin = plugin;
        this.cot = cot;
        this.set = set;
    }

    void run() throws Exception
    {
        hc.check("perf-build", () -> {
            expect(ExampleBuildInfo.PERF, "this example jar was built without the Perf harness: build it with "
                    + "./gradlew :example:jar -PexamplePerf=true");
            return "example built with -PexamplePerf=true (Perf page, window.examplePerf, the native panel)";
        });
        if (!ExampleBuildInfo.PERF) return;
        final ReactivePanel p = hc.waitForPanel();
        final ExampleBridge b = ExamplePlugin.currentBridge;
        waitFor("the page's takxready", () -> b.ready.isEmpty() ? null : true, HeadlessChecks.PAGE_DEADLINE_MS);
        final PerfSession s = ExamplePlugin.currentPerf;
        expect(s != null, "the panel has no Perf session");
        final PerfConfig cfg = s.config();
        s.load(new PerfLoad(cot::receive, PerfChecks::removeByPrefix, (PerfLoad.PingListener) s::pingSent));
        s.phase(0, "~startup");
        paintClock = onEdt(() -> PaintClock.install(p));
        final boolean stressSet = PerfStress.SETS.contains(set);
        final boolean scenarioToo = !SET_COMPARE.equals(set) && !stressSet;
        final boolean compareToo = !SET_SCENARIO.equals(set) && !stressSet;
        stress = new PerfStress(this, b);
        long restoreDeadline = -1;
        try
        {
            hc.check("perf-page-shown", () -> {
                final String id = "show-" + System.nanoTime();
                s.emit("perf-show", "{\"runId\":" + PerfJson.str(id) + "}");
                final String r = waitFor("the Perf page", () -> s.result(id), 15_000);
                return "the page switched to Perf: " + r + "; paint point: " + paintPoint();
            });
            if (scenarioToo)
            {
                hc.check("perf-round-trips", () -> roundTrips(s, cfg));
                for (int run = 1; run <= cfg.runs(); run++)
                {
                    final int r = run;
                    hc.check("perf-scenario-run" + r, () -> scenarioRun(p, s, cfg, r));
                }
                hc.check("perf-leak", () -> leakCheck(cfg));
            }
            if (compareToo) hc.check("perf-compare", () -> compareRun(p, s, cfg));
            if (stressSet)
            {
                // The deadline override (DEADLINE_MS) applies to every stress set, so each records the timing it ran with.
                final long[] restore = {-1};
                hc.check("perf-batch-timing", () -> {
                    restore[0] = stress.applyDeadline(cfg);
                    return "map item batching for this session: " + stress.out.get("batchTiming");
                });
                restoreDeadline = restore[0];
                switch (set)
                {
                    case PerfStress.SET_DEADLINE -> hc.check(set, () -> stress.reactVsNone(p, s, cfg, "deadline"));
                    case PerfStress.SET_SATURATION -> hc.check(set, () -> stress.reactVsNone(p, s, cfg, "saturation"));
                    case PerfStress.SET_SOAK -> hc.check(set, () -> stress.soak(p, s, cfg));
                    case PerfStress.SET_HIDDEN -> hc.check(set, () -> stress.hidden(p, s, cfg));
                    case PerfStress.SET_BULK -> hc.check(set, () -> stress.bulk(p, s, cfg));
                    case PerfStress.SET_RELOAD -> hc.check(set, () -> stress.reload(p, s, cfg));
                    default -> throw new IllegalStateException(set);
                }
            }
            hc.check("perf-threading", () -> {
                final PerfSampler sm = s.sampler();
                expect(sm.fxWaits() == 0, "the EDT waited on JavaFX " + sm.fxWaits() + "x, first: " + sm.firstFxWait());
                final PerfStats.Summary lag = PerfStats.summarize(sm.samples().stream().map(PerfSampler.Sample::edtLagMs).toList());
                return "the EDT never waited on the JavaFX thread (EDT stack read every 50 ms; JFXPanel's own lock seen "
                        + sm.fxInternalWaits() + "x); EDT lag ms " + lag.text();
            });
        } finally
        {
            if (restoreDeadline > 0)
            {
                try
                {
                    dev.atakreactive.takx.example.perf.DeadlineOverride.set(restoreDeadline);
                } catch (ReflectiveOperationException | RuntimeException e)
                {
                    ExamplePlugin.log.warn("[example] could not restore the map item batch deadline", e);
                }
            }
            s.phase(0, PerfSession.DONE);
            final Path out = write(s, cfg);
            hc.check("perf-results-written", () -> {
                expect(out != null, "could not write the perf JSON");
                return out + " (" + Files.size(out) + " bytes, " + s.sampler().samples().size() + " samples, "
                        + s.latencies().size() + " latency samples, " + s.pings().size() + " pings)";
            });
            final PerfLoad l = s.load();
            if (l != null) l.shutdown();
            onEdt(() -> {
                PaintClock.uninstall();
                s.closeNative();
                plugin.ui().showComponent(p);
                return null;
            });
        }
    }

    private boolean paintClock;

    private String paintPoint()
    {
        return paintClock ? "end of the EDT paint pass that drew it (React: the JFXPanel's paint after the page's frame)"
                : "renderer call (native) / the page's second animation frame (React): no PaintClock";
    }

    // --- round trips

    private String roundTrips(PerfSession s, PerfConfig cfg) throws Exception
    {
        final String id = "roundtrips-" + System.nanoTime();
        s.phase(0, "~round-trips");
        s.emit("perf-roundtrips", "{\"runId\":" + PerfJson.str(id) + ",\"n\":" + cfg.roundTrips() + "}");
        final String json = waitFor("the page's round trips", () -> s.result(id), 120_000);
        roundTrips = new PerfJson.Raw(json);
        final Map<?, ?> m = (Map<?, ?>) Json.parse(json);
        final List<String> parts = new ArrayList<>();
        for (String k : List.of("syncRead", "queuedWrite", "queuedWriteApplied", "eventDelivery"))
        {
            final Object v = m.get(k);
            expect(v instanceof Map<?, ?>, "no " + k + " in " + json);
            final Map<?, ?> st = (Map<?, ?>) v;
            expect(st.get("samples") instanceof List<?> l && !l.isEmpty(), k + " has no samples: " + st);
            final List<Number> xs = new ArrayList<>();
            for (Object o : (List<?>) st.get("samples")) xs.add((Number) o);
            parts.add(k + " ms " + PerfStats.summarize(xs).text());
        }
        return String.join("; ", parts);
    }

    // --- the scenario

    /** GC, settle, then heap after the GC and RSS: in a {@code ~} phase, so no measured phase carries them. */
    Map<String, Object> settledMemory(PerfSession s, int run, String phase, long settleMs) throws Exception
    {
        s.phase(run, phase);
        final double heap = s.sampler().heapAfterGcMb();
        Thread.sleep(settleMs);
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("heapAfterGcMb", heap);
        m.put("rssMb", PerfSampler.rssMb());
        m.put("heapCommittedMb", s.sampler().heapCommittedMb());
        // RSS less the heap's resident pages (smaps): WebKit, JavaFX, native and JVM memory outside the heap, without the
        // heap's sawtooth.
        m.put("nonHeapRssMb", PerfSampler.nonHeapRssMb());
        return m;
    }

    private String scenarioRun(ReactivePanel p, PerfSession s, PerfConfig cfg, int run) throws Exception
    {
        final Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("run", run);
        scenario.add(rec);
        // closed: the docked panel collapsed to its button (paused, page kept).
        s.phase(run, "~close");
        setShown(p, false);
        rec.put("closedSettled", settledMemory(s, run, "~gc-closed", cfg.settleMs()));
        s.phase(run, "closed");
        Thread.sleep(cfg.phaseMs());
        s.phase(run, "~open");
        setShown(p, true);
        final String id = "scenario-" + run + "-" + System.nanoTime();
        rec.put("runId", id);
        s.emit("perf-run", "{\"runId\":" + PerfJson.str(id) + ",\"run\":" + run + ",\"config\":" + cfg.json() + "}");
        final long budget = 4 * cfg.phaseMs() + 2 * cfg.churnMs() + 90_000;
        final String json = waitFor("the page's scenario run " + run, () -> s.result(id), budget);
        rec.put("page", new PerfJson.Raw(json));
        s.phase(run, "~close");
        setShown(p, false);
        s.phase(run, "closed-after");
        Thread.sleep(cfg.phaseMs());
        // The leak check's reading: after closed-after, outside it.
        rec.put("closedAfterSettled", settledMemory(s, run, "~gc-closed-after", cfg.settleMs()));
        s.phase(run, "~open");
        setShown(p, true);
        s.phase(run, "~between-runs");

        final Map<?, ?> m = (Map<?, ?>) Json.parse(json);
        expect(m.get("error") == null, "the page's scenario failed: " + m.get("error"));
        final List<String> seen = new ArrayList<>();
        for (PerfSession.Phase ph : s.phases()) if (ph.run() == run && !ph.name().startsWith("~")) seen.add(ph.name());
        final List<String> want = new ArrayList<>(List.of("closed"));
        want.addAll(PAGE_PHASES);
        want.add("closed-after");
        expect(seen.equals(want), "phases " + seen + ", expected " + want);
        final Map<?, ?> metrics = (Map<?, ?>) m.get("metrics");
        expect(metrics != null, "no metrics: " + json);
        expect(Boolean.TRUE.equals(metrics.get("load.consistent")), "the page never saw all " + cfg.items()
                + " items: " + metrics.get("load.seen"));
        expect(Boolean.TRUE.equals(metrics.get("cleanup.consistent")), "items left after cleanup: " + metrics.get("cleanup.seen"));
        final Number unsubscribedEvents = (Number) metrics.get("unsubscribed.eventsReceived");
        expect(unsubscribedEvents != null && unsubscribedEvents.intValue() == 0,
                "mapItemsChanged reached the page with no hook mounted: " + unsubscribedEvents);
        final Number churnEvents = (Number) metrics.get("churn.eventsReceived");
        if (cfg.items() > 0 && cfg.hz() > 0) expect(churnEvents != null && churnEvents.intValue() > 0, "no batches during churn");
        final List<String> phaseText = new ArrayList<>();
        for (String ph : want)
        {
            final PerfStats.Summary cpu = PerfStats.summarize(s.sampler().fullSamples(run, ph).stream()
                    .map(PerfSampler.Sample::cpuPct).toList());
            phaseText.add(ph + " cpu " + (cpu.n() == 0 ? "n/a" : PerfStats.fmt(cpu.mean()) + "% (n=" + cpu.n() + ")"));
        }
        return "run " + run + ": " + String.join(", ", phaseText) + "; load " + intText(metrics.get("load.timeToConsistentMs"))
                + " ms to all " + intText(metrics.get("load.seen")) + " items (" + metrics.get("load.driver") + "); churn "
                + intText(churnEvents) + " batches; unsubscribed 0 batches";
    }

    @SuppressWarnings("unchecked")
    private String leakCheck(PerfConfig cfg)
    {
        expect(scenario.size() == cfg.runs(), "only " + scenario.size() + " of " + cfg.runs() + " scenario runs");
        final List<Double> heaps = new ArrayList<>();
        final List<Double> rss = new ArrayList<>();
        final List<Double> totalRss = new ArrayList<>();
        for (Map<String, Object> r : scenario)
        {
            final Map<String, Object> m = (Map<String, Object>) r.get("closedAfterSettled");
            expect(m != null, "run " + r.get("run") + " never reached closed-after");
            heaps.add((Double) m.get("heapAfterGcMb"));
            // Judged on RSS outside the Java heap (WebKit, JavaFX, native): the committed heap moves with the GC.
            rss.add((Double) m.get("nonHeapRssMb"));
            totalRss.add((Double) m.get("rssMb"));
        }
        leak.put("closedAfterHeapAfterGcMb", heaps);
        leak.put("closedAfterNonHeapRssMb", rss);
        leak.put("closedAfterRssMb", totalRss);
        leak.put("rssThresholdMb", cfg.leakRssMb());
        final boolean noRss = rss.stream().anyMatch(java.util.Objects::isNull);
        final String rssLeak = PerfStats.rssLeak(rss, cfg.leakRssMb());
        final String heapLeak = PerfStats.rssLeak(heaps, cfg.leakRssMb() / 4);
        leak.put("rssVerdict", noRss ? "no RSS here" : rss.size() < 3 ? "inconclusive (fewer than 3 runs)"
                : rssLeak == null ? "levels off" : "leak: " + rssLeak);
        leak.put("heapVerdict", heaps.size() < 3 ? "inconclusive (fewer than 3 runs)" : heapLeak == null ? "levels off" : "leak: " + heapLeak);
        final String text = "after closed-after, GC and " + cfg.settleMs() + " ms settle, per run in one TAKX process: Java heap "
                + fmt(new ArrayList<>(heaps)) + " MB (" + leak.get("heapVerdict") + "), RSS outside the Java heap (WebKit, JavaFX, native) "
                + fmt(new ArrayList<>(rss)) + " MB (" + leak.get("rssVerdict") + "; deltas " + deltas(rss) + "), total RSS "
                + fmt(new ArrayList<>(totalRss)) + " MB";
        expect(rssLeak == null && heapLeak == null, text);
        return text;
    }

    private static String deltas(List<Double> v)
    {
        final List<String> out = new ArrayList<>();
        for (int i = 1; i < v.size(); i++)
        {
            out.add(v.get(i) == null || v.get(i - 1) == null ? "n/a" : (v.get(i) >= v.get(i - 1) ? "+" : "")
                    + PerfStats.fmt(v.get(i) - v.get(i - 1)));
        }
        return out.toString();
    }

    // --- React vs native

    private String compareRun(ReactivePanel p, PerfSession s, PerfConfig cfg) throws Exception
    {
        final PerfLoad load = s.load();
        s.phase(0, "~compare-setup");
        final int accepted = load.create(cfg.items());
        expect(accepted == cfg.items() + 1, "TAKX took " + accepted + " of " + (cfg.items() + 1) + " CoT messages");
        final int onMap = waitFor("the load's items on TAKX's map", () -> {
            final int n = onEdt(() -> countByPrefix(PerfLoad.UID_PREFIX));
            return n >= cfg.items() + 1 ? n : null;
        }, 60_000);
        compare.put("itemsOnMap", onMap);
        final List<Map<String, Object>> phases = new ArrayList<>();
        compare.put("phases", phases);
        load.churn(cfg.hz(), cfg.pingMs());
        try
        {
            for (int rep = 1; rep <= cfg.compareReps(); rep++)
            {
                for (String panel : PerfConfig.compareOrder(rep))
                {
                    final String name = "compare-" + panel;
                    s.phase(rep, "~setup-" + name);
                    showOnly(p, s, cfg, panel);
                    final Map<String, Object> rec = new LinkedHashMap<>();
                    rec.put("rep", rep);
                    rec.put("phase", name);
                    rec.put("before", settledMemory(s, rep, "~settle-" + name, cfg.settleMs()));
                    s.phase(rep, name);
                    rec.put("startMs", System.currentTimeMillis());
                    Thread.sleep(cfg.compareMs());
                    rec.put("endMs", System.currentTimeMillis());
                    // The last ping's paint, still credited to this phase (by its send time).
                    s.phase(rep, "~drain-" + name);
                    Thread.sleep(1_000);
                    rec.put("after", settledMemory(s, rep, "~gc-" + name, cfg.settleMs()));
                    phases.add(rec);
                    s.phase(rep, "~teardown-" + name);
                    teardown(s, panel);
                }
            }
            s.phase(0, "~compare-cleanup");
        } finally
        {
            load.stopChurn();
            compare.put("removed", load.remove());
            setShown(p, true);
        }
        final List<String> parts = new ArrayList<>();
        for (String panel : List.of("react", "native"))
        {
            final String phase = "compare-" + panel;
            final List<Long> paint = new ArrayList<>();
            for (PerfSession.Latency l : s.latencies())
            {
                if (l.panel().equals(panel) && l.phase().equals(phase) && l.paintMs() >= 0) paint.add(l.paintMs());
            }
            final long sent = s.pings().stream().filter(x -> x.phase().equals(phase)).count();
            expect(cfg.pingMs() == 0 || !paint.isEmpty(), panel + " panel painted none of " + sent + " pings in " + phase);
            parts.add(panel + ": " + paint.size() + "/" + sent + " pings painted, send->painted ms " + PerfStats.summarize(paint).text());
        }
        return cfg.items() + " items at " + cfg.hz() + " Hz by CoT, " + cfg.compareReps() + " reps x " + cfg.compareMs() / 1000
                + " s per panel, order alternated; paint point: " + paintPoint() + "; " + String.join("; ", parts);
    }

    /** Shows only {@code panel} ("none", "react" or "native") and waits until its list shows every item. */
    void showOnly(ReactivePanel p, PerfSession s, PerfConfig cfg, String panel) throws Exception
    {
        if (panel.equals("react"))
        {
            setShown(p, true);
            final String sub = "compare-sub-" + System.nanoTime();
            s.emit("perf-compare", "{\"runId\":" + PerfJson.str(sub) + ",\"subscribe\":true}");
            waitFor("the page's subscription", () -> s.result(sub), 15_000);
            final String ready = waitFor("the React list showing every item", () -> s.result(sub + "-ready"), 60_000);
            expect(ready.contains("\"complete\":true"), "the React list never showed every item: " + ready);
        } else
        {
            setShown(p, false);
            if (panel.equals("native"))
            {
                final NativePerfPanel np = onEdt(s::showNative);
                waitFor("the native list showing every item", () -> onEdt(np::rowCount) >= cfg.items() + 1 ? true : null, 60_000);
            }
        }
    }

    void teardown(PerfSession s, String panel) throws Exception
    {
        if (panel.equals("react"))
        {
            final String unsub = "compare-unsub-" + System.nanoTime();
            s.emit("perf-compare", "{\"runId\":" + PerfJson.str(unsub) + ",\"subscribe\":false}");
            waitFor("the page's unsubscription", () -> s.result(unsub), 15_000);
        } else if (panel.equals("native"))
        {
            onEdt(() -> {
                s.hideNative();
                return null;
            });
        }
    }

    /** Collapses the docked panel to its button (paused) or shows it again, and waits until it is so. */
    void setShown(ReactivePanel p, boolean shown) throws Exception
    {
        onEdt(() -> {
            if (shown) plugin.ui().showComponent(p);
            else plugin.ui().hideComponent(p);
            return null;
        });
        waitFor("the panel " + (shown ? "showing" : "collapsed"),
                () -> onEdt(p::isShowing) == shown && p.isPaused() != shown ? true : null, 10_000);
    }

    /** Deletes every map item whose uid starts with {@code prefix}, through TAKX's map object manager, on the EDT. */
    static int removeByPrefix(String prefix) throws Exception
    {
        return onEdt(() -> PerfSession.removeItems(HeadlessChecks.takxService(IMapObjectManager.class), prefix));
    }

    /** Map items whose uid starts with {@code prefix}. EDT. */
    static int countByPrefix(String prefix)
    {
        final IMapObjectManager m = HeadlessChecks.takxService(IMapObjectManager.class);
        if (m == null) return 0;
        int n = 0;
        for (IMapObject o : m.getMapObjects()) if (o.getUid() != null && o.getUid().startsWith(prefix)) n++;
        return n;
    }

    private static String intText(Object o)
    {
        return o instanceof Number n ? Long.toString(Math.round(n.doubleValue())) : String.valueOf(o);
    }

    private static String fmt(List<Object> l)
    {
        final List<String> out = new ArrayList<>();
        for (Object o : l) out.add(o instanceof Number n ? String.format(java.util.Locale.US, "%.1f", n.doubleValue()) : "n/a");
        return out.toString();
    }

    // --- the JSON

    private Path write(PerfSession s, PerfConfig cfg)
    {
        try
        {
            final String sessionDir = System.getenv("TAKX_SESSION_DIR");
            final String resultsDir = System.getenv("TAKX_REACTIVE_RESULTS_DIR");
            // Never in the results dir: the session reads every *.json there as a results file.
            final Path base = sessionDir != null && !sessionDir.isBlank() ? Path.of(sessionDir)
                    : Path.of(resultsDir).toAbsolutePath().getParent();
            final Path dir = base.resolve("perf");
            Files.createDirectories(dir);
            final int run = Math.max(1, HeadlessChecks.RUN);
            final Path out = dir.resolve("perf-run" + run + ".json");
            final Path tmp = Files.createTempFile(dir, ".perf", ".tmp");
            Files.writeString(tmp, PerfJson.encode(document(s, cfg)) + "\n", StandardCharsets.UTF_8);
            Files.move(tmp, out, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            ExamplePlugin.log.info("[example] perf results written to {}", out);
            return out;
        } catch (Exception e)
        {
            ExamplePlugin.log.error("[example] could not write the perf results", e);
            return null;
        }
    }

    private Map<String, Object> document(PerfSession s, PerfConfig cfg)
    {
        final Map<String, Object> d = new LinkedHashMap<>();
        d.put("schema", SCHEMA);
        d.put("set", set);
        d.put("takxRun", Math.max(1, HeadlessChecks.RUN));
        d.put("startedAt", startedAt);
        d.put("finishedAt", Instant.now().toString());
        final Map<String, Object> v = new LinkedHashMap<>();
        v.put("example", ExampleBuildInfo.VERSION);
        v.put("takxReactive", ExampleBuildInfo.TAKX_REACTIVE_VERSION);
        v.put("runtime", ReactiveRuntime.version());
        v.put("runtimeBuild", ReactiveRuntime.isReleaseBuild() ? "release" : "dev");
        v.put("takx", plugin.takxVersion());
        d.put("versions", v);
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version"));
        m.put("arch", System.getProperty("os.arch"));
        m.put("cpus", Runtime.getRuntime().availableProcessors());
        m.put("java", System.getProperty("java.vendor") + " " + System.getProperty("java.runtime.version"));
        m.put("maxHeapMb", Runtime.getRuntime().maxMemory() / (1024 * 1024));
        m.put("jvmArgs", ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .filter(a -> a.startsWith("-Xm") || a.startsWith("-XX:")).toList());
        d.put("machine", m);
        d.put("config", cfg.toMap());
        d.put("roundTrips", roundTrips);
        d.put("scenario", scenario);
        d.put("compare", compare);
        d.put("leak", leak);
        d.put("stress", stress == null ? Map.of() : stress.out);
        final Map<String, Object> t = new LinkedHashMap<>();
        t.put("edtFxWaits", s.sampler().fxWaits());
        t.put("firstEdtFxWait", s.sampler().firstFxWait());
        t.put("edtFxInternalWaits", s.sampler().fxInternalWaits());
        t.put("firstEdtFxInternalWait", s.sampler().firstFxInternalWait());
        d.put("threading", t);
        final List<Object> phases = new ArrayList<>();
        for (PerfSession.Phase ph : s.phases())
        {
            final Map<String, Object> x = new LinkedHashMap<>();
            x.put("run", ph.run());
            x.put("phase", ph.name());
            x.put("atMs", ph.atMs());
            phases.add(x);
        }
        d.put("phases", phases);
        // Raw rows, one array each, so tables can be regenerated from the file (#106).
        // Each sample lies wholly inside its phase (tMs is its end, durMs its length); phases named "~..." are
        // transitions (panel open/close, GC and settle, a panel's setup) and are left out of every table.
        d.put("sampleIntervalMs", s.sampler().intervalMs());
        d.put("sampleColumns", List.of("tMs", "durMs", "run", "phase", "cpuPct", "heapMb", "rssMb", "edtLagMs"));
        final List<Object> samples = new ArrayList<>();
        for (PerfSampler.Sample x : s.sampler().samples())
        {
            samples.add(row(x.tMs(), x.durMs(), x.run(), x.phase(), x.cpuPct(), x.heapMb(), x.rssMb(), x.edtLagMs()));
        }
        d.put("samples", samples);
        d.put("paintPoint", paintClock ? "edt-paint-pass" : "fallback");
        d.put("paintPointText", paintPoint());
        d.put("latencyColumns", List.of("run", "phase", "panel", "sentMs", "stage1Ms", "stage2Ms", "stage3Ms", "paintMs", "batches"));
        final List<Object> lat = new ArrayList<>();
        for (PerfSession.Latency l : s.latencies())
        {
            lat.add(row(l.run(), l.phase(), l.panel(), l.sentMs(), l.stage1Ms(), l.stage2Ms(), l.stage3Ms(), l.paintMs(), l.batches()));
        }
        d.put("latencies", lat);
        d.put("pingColumns", List.of("run", "phase", "sentMs", "dueMs"));
        final List<Object> pings = new ArrayList<>();
        for (PerfSession.Ping x : s.pings()) pings.add(row(x.run(), x.phase(), x.sentMs(), x.dueMs()));
        d.put("pings", pings);
        // #382: the mapItemsChanged batches the page counted (arrival on TAKX's clock, items in each), and the load's
        // move periods (due, first move, last move: a period that starts late shows a backlog upstream of the bridge).
        d.put("batchColumns", List.of("run", "phase", "atMs", "items"));
        final List<Object> batches = new ArrayList<>();
        for (PerfSession.Batch x : s.batches()) batches.add(row(x.run(), x.phase(), x.atMs(), x.items()));
        d.put("batches", batches);
        d.put("tickColumns", List.of("dueMs", "startMs", "endMs", "items"));
        final List<Object> ticks = new ArrayList<>();
        if (s.load() != null) for (PerfLoad.Tick x : s.load().ticks()) ticks.add(row(x.dueMs(), x.startMs(), x.endMs(), x.items()));
        d.put("ticks", ticks);
        return d;
    }

    private static List<Object> row(Object... cells)
    {
        final List<Object> r = new ArrayList<>();
        for (Object c : cells) r.add(c instanceof Double x && !Double.isFinite(x) ? null : c);
        return r;
    }
}
