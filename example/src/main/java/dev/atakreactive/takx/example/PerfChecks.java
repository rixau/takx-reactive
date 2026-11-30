package dev.atakreactive.takx.example;

import dev.atakreactive.takx.example.perf.NativePerfPanel;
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
 * whole; the numbers are #106's.
 */
final class PerfChecks
{
    static final String SET_ALL = "perf";
    static final String SET_SCENARIO = "perf-scenario";
    static final String SET_COMPARE = "perf-compare";
    static final String SCHEMA = "takx-reactive-perf/1";
    /** Phases the page must report for each scenario run, in order (scenario.ts SCENARIO_PHASES). */
    static final List<String> PAGE_PHASES = List.of("idle", "subscribed", "load", "loaded", "churn", "unsubscribed",
            "cleanup", "cleaned");
    static final List<String> COMPARE_PHASES = List.of("compare-none", "compare-react", "compare-native");

    static boolean isPerfSet(String set)
    {
        return SET_ALL.equals(set) || SET_SCENARIO.equals(set) || SET_COMPARE.equals(set);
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

    PerfChecks(HeadlessChecks hc, ExamplePlugin plugin, CotInjection cot, String set)
    {
        this.hc = hc;
        this.plugin = plugin;
        this.cot = cot;
        this.set = set;
    }

    void run() throws Exception
    {
        final ReactivePanel p = hc.waitForPanel();
        final ExampleBridge b = ExamplePlugin.currentBridge;
        waitFor("the page's takxready", () -> b.ready.isEmpty() ? null : true, HeadlessChecks.PAGE_DEADLINE_MS);
        final PerfSession s = ExamplePlugin.currentPerf;
        expect(s != null, "the panel has no Perf session");
        final PerfConfig cfg = s.config();
        s.load(new PerfLoad(cot::receive, PerfChecks::removeByPrefix, s::pingSent));
        s.phase(0, "startup");
        final boolean scenarioToo = !SET_COMPARE.equals(set);
        final boolean compareToo = !SET_SCENARIO.equals(set);
        try
        {
            hc.check("perf-page-shown", () -> {
                final String id = "show-" + System.nanoTime();
                s.emit("perf-show", "{\"runId\":" + PerfJson.str(id) + "}");
                final String r = waitFor("the Perf page", () -> s.result(id), 15_000);
                return "the page switched to Perf: " + r;
            });
            if (scenarioToo)
            {
                hc.check("perf-round-trips", () -> roundTrips(s, cfg));
                for (int run = 1; run <= cfg.runs(); run++)
                {
                    final int r = run;
                    hc.check("perf-scenario-run" + r, () -> scenarioRun(p, s, cfg, r));
                }
                hc.check("perf-leak", () -> leakCheck(s, cfg));
            }
            if (compareToo) hc.check("perf-compare", () -> compareRun(p, s, cfg));
            hc.check("perf-threading", () -> {
                final PerfSampler sm = s.sampler();
                expect(sm.fxWaits() == 0, "the EDT waited on JavaFX " + sm.fxWaits() + "x, first: " + sm.firstFxWait());
                final PerfStats.Summary lag = PerfStats.summarize(sm.samples().stream().map(PerfSampler.Sample::edtLagMs).toList());
                return "the EDT never waited on the JavaFX thread (EDT stack read every 50 ms; JFXPanel's own lock seen "
                        + sm.fxInternalWaits() + "x); EDT lag ms " + lag.text();
            });
        } finally
        {
            s.phase(0, "done");
            s.sampler().stop();
            final Path out = write(s, cfg);
            hc.check("perf-results-written", () -> {
                expect(out != null, "could not write the perf JSON");
                return out + " (" + Files.size(out) + " bytes, " + s.sampler().samples().size() + " samples, "
                        + s.latencies().size() + " latency samples, " + s.pings().size() + " pings)";
            });
            final PerfLoad l = s.load();
            if (l != null) l.shutdown();
            onEdt(() -> {
                s.closeNative();
                plugin.ui().showComponent(p);
                return null;
            });
        }
    }

    // --- round trips

    private String roundTrips(PerfSession s, PerfConfig cfg) throws Exception
    {
        final String id = "roundtrips-" + System.nanoTime();
        s.phase(0, "round-trips");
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
            expect(st.get("n") instanceof Number n && n.intValue() > 0, k + " has no samples: " + st);
            parts.add(k + " mean " + PerfStats.fmt(((Number) st.get("mean")).doubleValue()) + " ms p95 "
                    + PerfStats.fmt(((Number) st.get("p95")).doubleValue()) + " ms (n=" + ((Number) st.get("n")).intValue() + ")");
        }
        return String.join("; ", parts);
    }

    // --- the scenario

    private String scenarioRun(ReactivePanel p, PerfSession s, PerfConfig cfg, int run) throws Exception
    {
        final Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("run", run);
        scenario.add(rec);
        // closed: the docked panel collapsed to its button (paused, page kept).
        setShown(p, false);
        s.phase(run, "closed");
        Thread.sleep(cfg.phaseMs());
        rec.put("closedHeapAfterGcMb", s.sampler().heapAfterGcMb());
        setShown(p, true);
        final String id = "scenario-" + run + "-" + System.nanoTime();
        rec.put("runId", id);
        s.emit("perf-run", "{\"runId\":" + PerfJson.str(id) + ",\"run\":" + run + ",\"config\":" + cfg.json() + "}");
        final long budget = 4 * cfg.phaseMs() + 2 * cfg.churnMs() + 90_000;
        final String json = waitFor("the page's scenario run " + run, () -> s.result(id), budget);
        rec.put("page", new PerfJson.Raw(json));
        setShown(p, false);
        s.phase(run, "closed-after");
        Thread.sleep(cfg.phaseMs());
        rec.put("closedAfterHeapAfterGcMb", s.sampler().heapAfterGcMb());
        setShown(p, true);
        s.phase(run, "between-runs");

        final Map<?, ?> m = (Map<?, ?>) Json.parse(json);
        expect(m.get("error") == null, "the page's scenario failed: " + m.get("error"));
        final List<String> seen = new ArrayList<>();
        for (PerfSession.Phase ph : s.phases()) if (ph.run() == run) seen.add(ph.name());
        final List<String> want = new ArrayList<>(List.of("closed"));
        want.addAll(PAGE_PHASES);
        want.add("closed-after");
        expect(seen.subList(0, Math.min(seen.size(), want.size())).equals(want), "phases " + seen + ", expected " + want);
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
        for (String ph : seen.subList(0, want.size()))
        {
            final PerfStats.Summary cpu = PerfStats.summarize(s.sampler().samples(run, ph).stream().map(PerfSampler.Sample::cpuPct).toList());
            phaseText.add(ph + " cpu " + PerfStats.fmt(cpu.mean()) + "%");
        }
        return "run " + run + ": " + String.join(", ", phaseText) + "; load " + intText(metrics.get("load.timeToConsistentMs"))
                + " ms to all " + intText(metrics.get("load.seen")) + " items (" + metrics.get("load.driver") + "); churn "
                + intText(churnEvents) + " batches; unsubscribed 0 batches";
    }

    private String leakCheck(PerfSession s, PerfConfig cfg)
    {
        expect(scenario.size() == cfg.runs(), "only " + scenario.size() + " of " + cfg.runs() + " scenario runs");
        final List<Object> heaps = new ArrayList<>();
        final List<Object> rss = new ArrayList<>();
        for (Map<String, Object> r : scenario)
        {
            expect(r.get("closedAfterHeapAfterGcMb") != null, "run " + r.get("run") + " never reached closed-after");
            heaps.add(r.get("closedAfterHeapAfterGcMb"));
            final int run = (Integer) r.get("run");
            final List<Double> rs = new ArrayList<>();
            for (PerfSampler.Sample x : s.sampler().samples(run, "closed-after")) if (x.rssMb() != null) rs.add(x.rssMb());
            rss.add(rs.isEmpty() ? null : rs.get(rs.size() - 1));
        }
        leak.put("closedAfterHeapAfterGcMb", heaps);
        leak.put("closedAfterRssMb", rss);
        if (cfg.runs() < 2) return "one run only (TAKX_REACTIVE_PERF_RUNS=1): no leak comparison; heap after GC " + heaps;
        return "closed-after per run (the same TAKX process): heap after GC " + fmt(heaps) + " MB, RSS " + fmt(rss)
                + " MB. A leak grows again in run 2; one-time warm-up doesn't (numbers judged in #106)";
    }

    // --- React vs native

    private String compareRun(ReactivePanel p, PerfSession s, PerfConfig cfg) throws Exception
    {
        final PerfLoad load = s.load();
        s.phase(0, "compare-setup");
        final int accepted = load.create(cfg.items());
        expect(accepted == cfg.items() + 1, "TAKX took " + accepted + " of " + (cfg.items() + 1) + " CoT messages");
        final int onMap = waitFor("the load's items on TAKX's map", () -> {
            final int n = onEdt(() -> countByPrefix(PerfLoad.UID_PREFIX));
            return n >= cfg.items() + 1 ? n : null;
        }, 60_000);
        compare.put("itemsOnMap", onMap);
        load.churn(cfg.hz(), cfg.pingMs());
        try
        {
            // No panel showing: TAKX under the load on its own.
            setShown(p, false);
            s.phase(0, "compare-none");
            Thread.sleep(cfg.compareMs());

            // The React panel, subscribed.
            setShown(p, true);
            final String sub = "compare-sub-" + System.nanoTime();
            s.emit("perf-compare", "{\"runId\":" + PerfJson.str(sub) + ",\"subscribe\":true}");
            waitFor("the page's subscription", () -> s.result(sub), 15_000);
            waitFor("the React list showing every item", () -> {
                final String r = s.result(sub + "-ready");
                return r != null ? r : null;
            }, 60_000);
            s.phase(0, "compare-react");
            Thread.sleep(cfg.compareMs());
            final String unsub = "compare-unsub-" + System.nanoTime();
            s.emit("perf-compare", "{\"runId\":" + PerfJson.str(unsub) + ",\"subscribe\":false}");
            waitFor("the page's unsubscription", () -> s.result(unsub), 15_000);

            // The native panel, docked the same way; the React panel collapsed and unsubscribed.
            setShown(p, false);
            final NativePerfPanel np = onEdt(s::showNative);
            waitFor("the native list showing every item", () -> onEdt(np::rowCount) >= cfg.items() + 1 ? true : null, 60_000);
            s.phase(0, "compare-native");
            Thread.sleep(cfg.compareMs());
            onEdt(() -> {
                s.hideNative();
                return null;
            });
            s.phase(0, "compare-cleanup");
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
            for (PerfSession.Latency l : s.latencies()) if (l.panel().equals(panel) && l.phase().equals(phase)) paint.add(l.paintMs());
            final long sent = s.pings().stream().filter(x -> x.phase().equals(phase)).count();
            expect(cfg.pingMs() == 0 || !paint.isEmpty(), panel + " panel painted none of " + sent + " pings in " + phase);
            parts.add(panel + ": " + paint.size() + "/" + sent + " pings painted, send->painted ms "
                    + PerfStats.summarize(paint).text());
        }
        return cfg.items() + " items at " + cfg.hz() + " Hz by CoT, " + cfg.compareMs() / 1000 + " s per panel; "
                + String.join("; ", parts);
    }

    /** Collapses the docked panel to its button (paused) or shows it again, and waits until it is so. */
    private void setShown(ReactivePanel p, boolean shown) throws Exception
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
        return onEdt(() -> {
            final IMapObjectManager m = HeadlessChecks.takxService(IMapObjectManager.class);
            if (m == null) return 0;
            int n = 0;
            for (IMapObject o : new ArrayList<>(m.getMapObjects()))
            {
                if (o.getUid() != null && o.getUid().startsWith(prefix))
                {
                    m.deleteMapObject(o);
                    n++;
                }
            }
            return n;
        });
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
        d.put("sampleColumns", List.of("tMs", "run", "phase", "cpuPct", "heapMb", "rssMb", "edtLagMs"));
        final List<Object> samples = new ArrayList<>();
        for (PerfSampler.Sample x : s.sampler().samples())
        {
            samples.add(row(x.tMs(), x.run(), x.phase(), x.cpuPct(), x.heapMb(), x.rssMb(), x.edtLagMs()));
        }
        d.put("samples", samples);
        d.put("latencyColumns", List.of("run", "phase", "panel", "sentMs", "stage1Ms", "stage2Ms", "paintMs", "batches"));
        final List<Object> lat = new ArrayList<>();
        for (PerfSession.Latency l : s.latencies())
        {
            lat.add(row(l.run(), l.phase(), l.panel(), l.sentMs(), l.stage1Ms(), l.stage2Ms(), l.paintMs(), l.batches()));
        }
        d.put("latencies", lat);
        d.put("pingColumns", List.of("run", "phase", "sentMs"));
        final List<Object> pings = new ArrayList<>();
        for (PerfSession.Ping x : s.pings()) pings.add(row(x.run(), x.phase(), x.sentMs()));
        d.put("pings", pings);
        return d;
    }

    private static List<Object> row(Object... cells)
    {
        final List<Object> r = new ArrayList<>();
        for (Object c : cells) r.add(c instanceof Double x && !Double.isFinite(x) ? null : c);
        return r;
    }
}
