package dev.atakreactive.takx.example;

import dev.atakreactive.takx.example.perf.DeadlineOverride;
import dev.atakreactive.takx.example.perf.PerfConfig;
import dev.atakreactive.takx.example.perf.PerfJson;
import dev.atakreactive.takx.example.perf.PerfLoad;
import dev.atakreactive.takx.example.perf.PerfSampler;
import dev.atakreactive.takx.example.perf.PerfSession;
import dev.atakreactive.takx.example.perf.PerfStats;
import dev.atakreactive.takx.example.perf.PingAccount;
import dev.atakreactive.takx.example.perf.SessionDeadline;
import dev.atakreactive.takx.example.perf.StreamProbe;
import dev.atakreactive.takx.runtime.Json;
import dev.atakreactive.takx.runtime.ReactivePanel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.atakreactive.takx.example.HeadlessChecks.expect;
import static dev.atakreactive.takx.example.HeadlessChecks.onEdt;
import static dev.atakreactive.takx.example.HeadlessChecks.waitFor;

/**
 * The bridge stress cases (#382), after atak-reactive's (rixau/atak-reactive#36, #39, #40, #41; its
 * {@code example/PERF.md}). Each is a check set of its own, run by {@link PerfChecks} in a perf build only:
 * <ul>
 * <li>{@code perf-deadline} (item 4): the React panel against no panel under one load, with the map item stream's
 * batch deadline set for the session ({@code DEADLINE_MS}, {@link DeadlineOverride}); the page counts the batches.</li>
 * <li>{@code perf-saturation} (item 5): the same at a load TAKX can't keep up with; every probe ping is accounted for as
 * delivered to the page or coalesced away, and the load thread's lateness shows a backlog upstream of the bridge.</li>
 * <li>{@code perf-soak} (item 6): the React panel open under churn for {@code SOAK_MS}, with memory and liveness
 * checkpoints every {@code SOAK_CHECK_MS}.</li>
 * <li>{@code perf-hidden} (item 7): the panel collapsed under load, with and without the hook mounted; on reopen,
 * every plugin event emitted while hidden arrives in order and the list's store equals TAKX's map.</li>
 * <li>{@code perf-bulk} (item 8): every load item removed in one burst; the list empties and its store equals the map.</li>
 * <li>{@code perf-reload} (item 10): the page reloaded while subscribed; the stream's start count never drifts.</li>
 * </ul>
 * Phase names: {@code deadline-none}, {@code deadline-react}, {@code saturation-none}, {@code saturation-react},
 * {@code soak}, {@code hidden-none}, {@code hidden-subscribed}, {@code bulk-remove}; transitions are {@code ~...} as
 * everywhere in the harness. The raw rows go into the perf JSON (schema {@code takx-reactive-perf/3}).
 */
final class PerfStress
{
    static final String SET_DEADLINE = "perf-deadline";
    static final String SET_SATURATION = "perf-saturation";
    static final String SET_SOAK = "perf-soak";
    static final String SET_HIDDEN = "perf-hidden";
    static final String SET_BULK = "perf-bulk";
    static final String SET_RELOAD = "perf-reload";
    static final List<String> SETS = List.of(SET_DEADLINE, SET_SATURATION, SET_SOAK, SET_HIDDEN, SET_BULK, SET_RELOAD);

    private final PerfChecks pc;
    private final ExampleBridge bridge;
    /** What each case recorded, for the JSON's {@code stress}. */
    final Map<String, Object> out = new LinkedHashMap<>();

    PerfStress(PerfChecks pc, ExampleBridge bridge)
    {
        this.pc = pc;
        this.bridge = bridge;
    }

    /** Sends {@code event} with a fresh run id (and {@code extra}, JSON members) and waits for the page's answer. */
    private static String ask(PerfSession s, String event, String extra, long ms) throws Exception
    {
        final String id = event + "-" + System.nanoTime();
        s.emit(event, "{\"runId\":" + PerfJson.str(id) + (extra == null || extra.isEmpty() ? "" : "," + extra) + "}");
        return waitFor("the page's answer to " + event, () -> s.result(id), ms);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> obj(String json)
    {
        return (Map<String, Object>) Json.parse(json);
    }

    private static double num(Object o)
    {
        return o instanceof Number n ? n.doubleValue() : Double.NaN;
    }

    /** Creates the load's items and waits until TAKX has them all. */
    private static int createAndWait(PerfLoad load, PerfConfig cfg) throws Exception
    {
        final int accepted = load.create(cfg.items());
        expect(accepted == cfg.items() + 1, "TAKX took " + accepted + " of " + (cfg.items() + 1) + " CoT messages");
        return waitFor("the load's items on TAKX's map", () -> {
            final int n = onEdt(() -> PerfChecks.countByPrefix(PerfLoad.UID_PREFIX));
            return n >= cfg.items() + 1 ? n : null;
        }, 60_000);
    }

    /** Starts the page's batch count. */
    private static void countBatches(PerfSession s) throws Exception
    {
        ask(s, "perf-batches", "\"op\":\"start\"", 15_000);
    }

    /** Stops the page's batch count and records its rows for {@code run}/{@code phase}; returns how many. */
    private static int stopCounting(PerfSession s, int run, String phase) throws Exception
    {
        final Map<String, Object> m = obj(ask(s, "perf-batches", "\"op\":\"stop\"", 15_000));
        final List<long[]> rows = new ArrayList<>();
        for (Object o : (List<?>) m.get("batches"))
        {
            final List<?> r = (List<?>) o;
            rows.add(new long[] {Math.round(num(r.get(0))), Math.round(num(r.get(1)))});
        }
        s.batches(run, phase, rows);
        return rows.size();
    }

    // --- items 4 and 5: the deadline sweep and saturation

    /**
     * The React panel against no panel (the order alternating per repetition), {@code COMPARE_REPS} times
     * {@code COMPARE_MS}, under {@code ITEMS} at {@code HZ} spread over {@code SPREAD} of each period, with the
     * session's deadline. {@code prefix} names the phases ({@code deadline} or {@code saturation}).
     */
    String reactVsNone(ReactivePanel p, PerfSession s, PerfConfig cfg, String prefix) throws Exception
    {
        final Map<String, Object> rec = new LinkedHashMap<>();
        out.put(prefix, rec);
        final List<Map<String, Object>> phases = new ArrayList<>();
        rec.put("phases", phases);
        final PerfLoad load = s.load();
        s.phase(0, "~" + prefix + "-setup");
        rec.put("itemsOnMap", createAndWait(load, cfg));
        load.churn(cfg.hz(), cfg.pingMs(), cfg.spread());
        try
        {
            for (int rep = 1; rep <= cfg.compareReps(); rep++)
            {
                for (String panel : rep % 2 == 1 ? List.of("none", "react") : List.of("react", "none"))
                {
                    final String name = prefix + "-" + panel;
                    s.phase(rep, "~setup-" + name);
                    pc.showOnly(p, s, cfg, panel);
                    final Map<String, Object> r = new LinkedHashMap<>();
                    r.put("rep", rep);
                    r.put("phase", name);
                    r.put("before", pc.settledMemory(s, rep, "~settle-" + name, cfg.settleMs()));
                    if (panel.equals("react")) countBatches(s);
                    s.phase(rep, name);
                    r.put("startMs", System.currentTimeMillis());
                    Thread.sleep(cfg.compareMs());
                    r.put("endMs", System.currentTimeMillis());
                    if (panel.equals("react")) r.put("batches", stopCounting(s, rep, name));
                    // Pings sent in the phase that are still on their way are credited to it by their send time.
                    s.phase(rep, "~drain-" + name);
                    Thread.sleep(Math.max(1_000, 2 * cfg.pingMs()));
                    r.put("after", pc.settledMemory(s, rep, "~gc-" + name, cfg.settleMs()));
                    phases.add(r);
                    s.phase(rep, "~teardown-" + name);
                    pc.teardown(s, panel);
                }
            }
            s.phase(0, "~" + prefix + "-cleanup");
        } finally
        {
            load.stopChurn();
            rec.put("removed", load.remove());
            pc.setShown(p, true);
        }
        // The data is whole: every react phase got batches, no ping was reported twice or for another phase, and every
        // ping sent in a react phase was delivered to the page or coalesced away on evidence (#390, PingAccount).
        final String react = prefix + "-react";
        final List<PerfSession.Ping> sent = s.pings().stream().filter(x -> x.phase().equals(react)).toList();
        final List<PerfSession.Latency> lat = s.latencies().stream()
                .filter(l -> l.phase().equals(react) && l.panel().equals("react")).toList();
        expect(lat.stream().map(PerfSession.Latency::sentMs).distinct().count() == lat.size(), "a ping was reported twice");
        expect(lat.stream().allMatch(l -> sent.stream().anyMatch(x -> x.sentMs() == l.sentMs())),
                "a latency sample for a ping not sent in " + react);
        final int batches = s.batches().stream().filter(b -> b.phase().equals(react)).mapToInt(b -> 1).sum();
        if (cfg.items() > 0 && cfg.hz() > 0) expect(batches > 0, "no batches reached the page in " + react);
        if (prefix.equals("deadline"))
        {
            for (Map<String, Object> r : phases)
            {
                if (r.get("phase").equals(react)) expect(((Number) r.get("batches")).intValue() > 0, "rep " + r.get("rep") + ": no batches");
            }
        }
        // Judged on the phase's pings; their neighbours may be in the transitions around it (#390 review round 2).
        final PingAccount.Result pings = PingAccount.of(react, s.pings(),
                s.latencies().stream().filter(l -> l.panel().equals("react")).toList());
        PingAccount.check(prefix, react, pings, sessionDeadlineMs(), cfg.pingMs());
        final long delivered = pings.delivered();
        final long painted = pings.painted();
        rec.put("pingsSent", pings.sent());
        rec.put("pingsDelivered", pings.delivered());
        rec.put("pingsCoalesced", pings.coalesced());
        rec.put("pingsLost", pings.lost());
        rec.put("pingsPainted", pings.painted());
        final double gapMs = cadence(s, react);
        final PerfStats.Summary paint = PerfStats.summarize(lat.stream().filter(l -> l.paintMs() >= 0).map(PerfSession.Latency::paintMs).toList());
        final List<PerfLoad.Tick> ticks = load.ticks();
        final PerfStats.Summary late = PerfStats.summarize(ticks.stream().map(t -> t.startMs() - t.dueMs()).toList());
        return cfg.items() + " items at " + cfg.hz() + " Hz, spread " + cfg.spread() + ", deadline " + deadlineText(cfg) + "; "
                + cfg.compareReps() + " reps x " + cfg.compareMs() / 1000 + " s per panel; react: " + batches + " batches, cadence "
                + PerfStats.fmt(gapMs) + " ms; pings " + sent.size() + " sent, " + delivered + " delivered, " + pings.coalesced()
                + " coalesced, " + pings.lost() + " lost, " + painted + " painted, send->painted ms " + paint.text() + "; load periods " + ticks.size()
                + ", start late ms " + late.text();
    }

    /** The map item stream's deadline this session ran with, as {@link #applyDeadline} read it; 0 if unknown. */
    private long sessionDeadlineMs()
    {
        return out.get("batchTiming") instanceof Map<?, ?> t && t.get("deadlineMs") instanceof Number n ? n.longValue() : 0;
    }

    /** Mean gap between the page's batches within each counted phase of {@code phase}, pooled. */
    private static double cadence(PerfSession s, String phase)
    {
        final Map<Integer, List<Long>> byRun = new LinkedHashMap<>();
        for (PerfSession.Batch b : s.batches()) if (b.phase().equals(phase)) byRun.computeIfAbsent(b.run(), k -> new ArrayList<>()).add(b.atMs());
        double sum = 0;
        int n = 0;
        for (List<Long> at : byRun.values())
        {
            for (int i = 1; i < at.size(); i++)
            {
                sum += at.get(i) - at.get(i - 1);
                n++;
            }
        }
        return n == 0 ? Double.NaN : sum / n;
    }

    private static String deadlineText(PerfConfig cfg)
    {
        return cfg.deadlineMs() > 0 ? cfg.deadlineMs() + " ms (set for the session)" : "the library's";
    }

    /** The session's deadline override; undone by {@link #restoreDeadline} (#390). */
    final SessionDeadline deadline = new SessionDeadline(new SessionDeadline.Reflective());

    /**
     * Applies {@code DEADLINE_MS} (perf build only: this class is reached only from the perf check sets) and records
     * the stream's timing for the JSON. Whatever it set, {@link #restoreDeadline} undoes, even when its check failed.
     */
    void applyDeadline(PerfConfig cfg) throws Exception
    {
        out.put("batchTiming", deadline.apply(cfg.deadlineMs()));
    }

    /** Puts back the deadline {@link #applyDeadline} replaced, if it set one. */
    void restoreDeadline() throws Exception
    {
        deadline.restore();
    }

    // --- item 6: the soak

    String soak(ReactivePanel p, PerfSession s, PerfConfig cfg) throws Exception
    {
        final Map<String, Object> rec = new LinkedHashMap<>();
        out.put("soak", rec);
        final List<Map<String, Object>> points = new ArrayList<>();
        rec.put("checkpoints", points);
        final PerfLoad load = s.load();
        s.phase(1, "~soak-setup");
        rec.put("itemsOnMap", createAndWait(load, cfg));
        load.churn(cfg.hz(), cfg.pingMs(), cfg.spread());
        try
        {
            pc.showOnly(p, s, cfg, "react");
            countBatches(s);
            final long t0 = System.currentTimeMillis();
            rec.put("startMs", t0);
            points.add(checkpoint(s, 1, t0, t0));
            long last = t0;
            while (System.currentTimeMillis() - t0 < cfg.soakMs())
            {
                s.phase(1, "soak");
                Thread.sleep(Math.min(cfg.soakCheckMs(), Math.max(1, cfg.soakMs() - (System.currentTimeMillis() - t0))));
                final long now = System.currentTimeMillis();
                points.add(checkpoint(s, 1, last, t0));
                last = now;
            }
            rec.put("endMs", System.currentTimeMillis());
            rec.put("batches", stopCounting(s, 1, "soak"));
            s.phase(1, "~soak-teardown");
            pc.teardown(s, "react");
        } finally
        {
            load.stopChurn();
            rec.put("removed", load.remove());
            pc.setShown(p, true);
        }
        final long soaked = (Long) rec.get("endMs") - (Long) rec.get("startMs");
        expect(soaked >= cfg.soakMs(), "the soak lasted " + soaked + " ms of " + cfg.soakMs());
        for (int i = 0; i < points.size(); i++)
        {
            final Map<String, Object> c = points.get(i);
            expect(Boolean.TRUE.equals(c.get("pageAnswered")), "the page didn't answer at " + c.get("atS") + " s");
            if (cfg.pingMs() > 0 && i > 0) // the first checkpoint is the start: no window before it
            {
                expect(((Number) c.get("painted")).intValue() > 0, "no ping painted in the window ending at " + c.get("atS") + " s");
            }
        }
        final PerfStats.Summary lag = PerfStats.summarize(s.sampler().fullSamples(1, "soak").stream().map(PerfSampler.Sample::edtLagMs).toList());
        return cfg.items() + " items at " + cfg.hz() + " Hz for " + soaked / 1000 + " s with the React panel open; " + points.size()
                + " checkpoints, heap after GC " + series(points, "heapAfterGcMb") + " MB, RSS outside the heap "
                + series(points, "nonHeapRssMb") + " MB; EDT lag ms " + lag.text();
    }

    /** A soak checkpoint: GC, memory, the page's answer, and the pings painted since {@code since}. */
    private Map<String, Object> checkpoint(PerfSession s, int run, long since, long t0) throws Exception
    {
        s.phase(run, "~soak-check");
        final Map<String, Object> c = new LinkedHashMap<>();
        final long now = System.currentTimeMillis();
        c.put("atS", (now - t0) / 1000.0);
        c.put("heapAfterGcMb", s.sampler().heapAfterGcMb());
        c.put("nonHeapRssMb", PerfSampler.nonHeapRssMb());
        c.put("rssMb", PerfSampler.rssMb());
        c.put("painted", s.latencies().stream().filter(l -> l.panel().equals("react") && l.paintMs() >= 0
                && l.sentMs() >= since && l.sentMs() < now).count());
        boolean answered;
        try
        {
            ask(s, "perf-alive", "", 15_000);
            answered = true;
        } catch (Exception e)
        {
            answered = false;
        }
        c.put("pageAnswered", answered);
        return c;
    }

    private static String series(List<Map<String, Object>> points, String key)
    {
        final List<String> v = new ArrayList<>();
        for (Map<String, Object> c : points) v.add(c.get(key) instanceof Number n ? PerfStats.fmt(n.doubleValue()) : "n/a");
        return v.toString();
    }

    // --- item 7: the hidden panel

    String hidden(ReactivePanel p, PerfSession s, PerfConfig cfg) throws Exception
    {
        final Map<String, Object> rec = new LinkedHashMap<>();
        out.put("hidden", rec);
        final List<Map<String, Object>> phases = new ArrayList<>();
        final List<Map<String, Object>> reopens = new ArrayList<>();
        rec.put("phases", phases);
        rec.put("reopen", reopens);
        final PerfLoad load = s.load();
        s.phase(0, "~hidden-setup");
        rec.put("itemsOnMap", createAndWait(load, cfg));
        load.churn(cfg.hz(), cfg.pingMs(), cfg.spread());
        try
        {
            for (int rep = 1; rep <= cfg.compareReps(); rep++)
            {
                for (String which : rep % 2 == 1 ? List.of("none", "subscribed") : List.of("subscribed", "none"))
                {
                    final String name = "hidden-" + which;
                    s.phase(rep, "~setup-" + name);
                    // Mount or unmount the hook while the panel is on screen (a hidden page gets its events later).
                    if (which.equals("subscribed"))
                    {
                        pc.showOnly(p, s, cfg, "react");
                        ask(s, "perf-hidden-reset", "", 15_000);
                    } else
                    {
                        pc.setShown(p, true);
                        pc.teardown(s, "react");
                    }
                    pc.setShown(p, false);
                    final Map<String, Object> r = new LinkedHashMap<>();
                    r.put("rep", rep);
                    r.put("phase", name);
                    r.put("before", pc.settledMemory(s, rep, "~settle-" + name, cfg.settleMs()));
                    final long droppedBefore = p.eventsDroppedWhilePaused();
                    s.phase(rep, name);
                    r.put("startMs", System.currentTimeMillis());
                    int emitted = 0;
                    if (which.equals("subscribed") && cfg.hiddenEvents() > 0)
                    {
                        final long every = Math.max(1, cfg.compareMs() / cfg.hiddenEvents());
                        final long end = System.currentTimeMillis() + cfg.compareMs();
                        while (emitted < cfg.hiddenEvents() && System.currentTimeMillis() < end)
                        {
                            s.emit("perf-hidden-tick", "{\"seq\":" + emitted++ + "}");
                            Thread.sleep(every);
                        }
                        Thread.sleep(Math.max(0, end - System.currentTimeMillis()));
                    } else
                    {
                        Thread.sleep(cfg.compareMs());
                    }
                    r.put("endMs", System.currentTimeMillis());
                    r.put("eventsEmitted", emitted);
                    if (which.equals("subscribed")) reopens.add(reopen(p, s, cfg, load, rep, emitted, droppedBefore));
                    r.put("after", pc.settledMemory(s, rep, "~gc-" + name, cfg.settleMs()));
                    phases.add(r);
                    s.phase(rep, "~teardown-" + name);
                    pc.setShown(p, true);
                    pc.teardown(s, which.equals("subscribed") ? "react" : "none");
                }
            }
            s.phase(0, "~hidden-cleanup");
        } finally
        {
            load.stopChurn();
            rec.put("removed", load.remove());
            pc.setShown(p, true);
        }
        final List<String> parts = new ArrayList<>();
        for (Map<String, Object> r : reopens)
        {
            expect(Boolean.TRUE.equals(r.get("storeWhole")), "rep " + r.get("rep") + ": the list's store differs from TAKX's map after reopening: " + r.get("diff"));
            expect(num(r.get("ticksReceived")) == num(r.get("ticksEmitted")), "rep " + r.get("rep") + ": " + r.get("ticksReceived")
                    + " of " + r.get("ticksEmitted") + " events emitted while hidden arrived");
            expect(Boolean.TRUE.equals(r.get("inOrder")), "rep " + r.get("rep") + ": the hidden backlog arrived out of order");
            expect(num(r.get("droppedWhilePaused")) == 0, "rep " + r.get("rep") + ": the runtime dropped " + r.get("droppedWhilePaused") + " events while paused");
            parts.add("rep " + r.get("rep") + ": " + Math.round(num(r.get("ticksReceived"))) + "/" + r.get("ticksEmitted") + " events in order, store whole "
                    + PerfStats.fmt(num(r.get("storeWholeAfterShownMs"))) + " ms after showing");
        }
        expect(!reopens.isEmpty(), "no hidden-subscribed phase");
        return cfg.items() + " items at " + cfg.hz() + " Hz, panel collapsed " + cfg.compareMs() / 1000 + " s per phase, "
                + cfg.compareReps() + " reps; " + String.join("; ", parts);
    }

    /**
     * Shows the panel again after a hidden-subscribed phase, with the load stopped first so the map holds still, and
     * asks the page whether the backlog arrived whole. Restarts the load.
     */
    private Map<String, Object> reopen(ReactivePanel p, PerfSession s, PerfConfig cfg, PerfLoad load, int rep, int emitted,
            long droppedBefore) throws Exception
    {
        s.phase(rep, "~hidden-quiesce");
        load.stopChurn();
        load.drain();
        Thread.sleep(1_500); // TAKX's last moves land, and the open batch flushes (dropped: the panel is paused)
        s.phase(rep, "~hidden-reopen");
        final long shownAt = System.currentTimeMillis();
        pc.setShown(p, true);
        final Map<String, Object> r = new LinkedHashMap<>();
        r.put("rep", rep);
        r.put("ticksEmitted", emitted);
        r.put("shownAt", shownAt);
        r.putAll(obj(ask(s, "perf-hidden-check", "\"expect\":" + emitted + ",\"shownAt\":" + shownAt, 90_000)));
        r.put("droppedWhilePaused", p.eventsDroppedWhilePaused() - droppedBefore);
        load.churn(cfg.hz(), cfg.pingMs(), cfg.spread());
        return r;
    }

    // --- item 8: bulk removal

    String bulk(ReactivePanel p, PerfSession s, PerfConfig cfg) throws Exception
    {
        final List<Map<String, Object>> reps = new ArrayList<>();
        out.put("bulk", reps);
        final PerfLoad load = s.load();
        pc.setShown(p, true);
        try
        {
            for (int rep = 1; rep <= cfg.bulkReps(); rep++)
            {
                s.phase(rep, "~bulk-create");
                createAndWait(load, cfg);
                pc.showOnly(p, s, cfg, "react"); // subscribed, every item listed
                final String id = "perf-bulk-" + System.nanoTime();
                s.emit("perf-bulk", "{\"runId\":" + PerfJson.str(id) + "}");
                waitFor("the page watching", () -> s.result(id), 15_000);
                s.phase(rep, "bulk-remove");
                final long t0 = System.currentTimeMillis();
                final int removed = load.remove(); // one EDT task deletes them all
                final long t1 = System.currentTimeMillis();
                final Map<String, Object> e = obj(waitFor("the list emptying", () -> s.result(id + "-empty"), 90_000));
                s.phase(rep, "~bulk-check");
                final Map<String, Object> r = new LinkedHashMap<>();
                r.put("rep", rep);
                r.put("items", cfg.items() + 1);
                r.put("removed", removed);
                r.put("removeCallMs", t1 - t0);
                r.put("timeToEmptyMs", num(e.get("emptyAt")) - t0);
                r.put("firstBatchMs", e.get("firstBatchAt") == null ? null : num(e.get("firstBatchAt")) - t0);
                r.put("batches", e.get("batches"));
                r.put("removalBatches", e.get("removalBatches"));
                r.put("removedItems", e.get("removedItems"));
                r.put("empty", e.get("empty"));
                r.put("takxLeft", onEdt(() -> PerfChecks.countByPrefix(PerfLoad.UID_PREFIX)));
                final Map<String, Object> st = obj(ask(s, "perf-store-check", "", 30_000));
                r.put("storeWhole", st.get("whole"));
                r.put("diff", st.get("diff"));
                reps.add(r);
                pc.teardown(s, "react");
            }
        } finally
        {
            load.remove();
            pc.setShown(p, true);
        }
        final List<String> parts = new ArrayList<>();
        for (Map<String, Object> r : reps)
        {
            expect(Boolean.TRUE.equals(r.get("empty")), "rep " + r.get("rep") + ": the list never emptied");
            expect(num(r.get("takxLeft")) == 0, "rep " + r.get("rep") + ": " + r.get("takxLeft") + " load items left on TAKX's map");
            expect(num(r.get("removed")) == cfg.items() + 1, "rep " + r.get("rep") + ": TAKX removed " + r.get("removed"));
            expect(Boolean.TRUE.equals(r.get("storeWhole")), "rep " + r.get("rep") + ": the store differs from the map: " + r.get("diff"));
            parts.add(PerfStats.fmt(num(r.get("timeToEmptyMs"))) + " ms in " + Math.round(num(r.get("removalBatches"))) + " batch(es)");
        }
        return cfg.bulkReps() + " x " + (cfg.items() + 1) + " items removed in one burst; list empty after " + String.join(", ", parts);
    }

    // --- item 10: page reloads while subscribed

    String reload(ReactivePanel p, PerfSession s, PerfConfig cfg) throws Exception
    {
        final Map<String, Object> rec = new LinkedHashMap<>();
        out.put("reload", rec);
        final List<Map<String, Object>> reps = new ArrayList<>();
        rec.put("reloads", reps);
        final PerfLoad load = s.load();
        s.phase(0, "~reload-setup");
        createAndWait(load, cfg);
        load.churn(cfg.hz(), cfg.pingMs(), cfg.spread());
        try
        {
            pc.setShown(p, true);
            pc.teardown(s, "react");
            Thread.sleep(500);
            final int unsubscribed = StreamProbe.count(bridge);
            pc.showOnly(p, s, cfg, "react");
            final int subscribed = StreamProbe.count(bridge);
            rec.put("countUnsubscribed", unsubscribed);
            rec.put("countSubscribed", subscribed);
            expect(subscribed == unsubscribed + 1, "mounting the hook took the count from " + unsubscribed + " to " + subscribed);
            for (int k = 1; k <= cfg.reloads(); k++)
            {
                s.phase(k, "~reload");
                final int readyBefore = bridge.ready.size();
                final int injBefore = p.injections();
                ask(s, "perf-reload", "", 15_000);
                waitFor("the reloaded page's takxready", () -> bridge.ready.size() > readyBefore ? true : null, 60_000);
                final Map<String, Object> r = new LinkedHashMap<>();
                r.put("reload", k);
                r.put("injections", p.injections() - injBefore);
                r.put("countAfterReload", StreamProbe.count(bridge));
                ask(s, "perf-show", "", 15_000);
                pc.showOnly(p, s, cfg, "react");
                r.put("countSubscribed", StreamProbe.count(bridge));
                r.put("active", StreamProbe.active(bridge));
                countBatches(s);
                Thread.sleep(3_000);
                r.put("batches", stopCounting(s, k, "~reload-flow"));
                reps.add(r);
            }
            pc.teardown(s, "react");
            Thread.sleep(500);
            rec.put("countAfterUnsubscribe", StreamProbe.count(bridge));
        } finally
        {
            load.stopChurn();
            rec.put("removed", load.remove());
            pc.setShown(p, true);
        }
        final int sub = ((Number) rec.get("countSubscribed")).intValue();
        for (Map<String, Object> r : reps)
        {
            expect(num(r.get("injections")) >= 1, "reload " + r.get("reload") + ": the page was not reloaded");
            expect(num(r.get("countSubscribed")) == sub, "reload " + r.get("reload") + ": start count " + r.get("countSubscribed")
                    + " with the hook mounted, " + sub + " before any reload (drift)");
            expect(Boolean.TRUE.equals(r.get("active")), "reload " + r.get("reload") + ": the stream is not collecting");
            if (cfg.hz() > 0 && cfg.items() > 0) expect(num(r.get("batches")) > 0, "reload " + r.get("reload") + ": no batches after it");
        }
        expect(num(rec.get("countAfterUnsubscribe")) == num(rec.get("countUnsubscribed")), "start count "
                + rec.get("countAfterUnsubscribe") + " after the last unmount, " + rec.get("countUnsubscribed") + " before");
        return cfg.reloads() + " reloads while subscribed under " + cfg.items() + " items at " + cfg.hz() + " Hz: start count "
                + rec.get("countUnsubscribed") + " unsubscribed, " + sub + " subscribed, the same after every reload ("
                + reps.stream().map(r -> String.valueOf(r.get("countSubscribed"))).toList() + "), "
                + rec.get("countAfterUnsubscribe") + " after the last unmount; batches flowed after each";
    }
}
