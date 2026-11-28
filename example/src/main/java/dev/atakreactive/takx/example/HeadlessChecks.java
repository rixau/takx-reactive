package dev.atakreactive.takx.example;

import dev.atakreactive.takx.bridge.TakxBridge;
import dev.atakreactive.takx.runtime.ReactivePanel;
import dev.atakreactive.takx.runtime.ReactiveRuntime;
import dev.atakreactive.takx.runtime.RuntimeCompatibility;
import gov.takx.api.plugin.app.IImmutableAppInstance;

import javax.swing.SwingUtilities;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Headless checks for the shared runtime (#6), written through the results channel of scripts/takx-session.sh
 * (scripts/README.md). Runs only when {@code TAKX_REACTIVE_RESULTS_DIR} is set; otherwise does nothing.
 * Every wait is a condition with a deadline, never a fixed sleep. Runs on its own thread: it waits on the EDT
 * (never the other way round) and never on the JavaFX thread.
 * <p>
 * Check sets ({@code TAKX_REACTIVE_CHECKS}):
 * <ul>
 * <li>{@code phase1}: the Phase 1 exit check (#11): panel docked pinned, page from 127.0.0.1, {@code takxready}
 * received, the version handshake against version.txt, SDK/bridge/runtime compatible, a timed Java -> JS event round
 * trip, the page's own checks (a timed JS -> Java call and what Home shows, through the {@code run-checks} channel
 * in {@code example/web/src/checks/}), and that Home shows the error for a mismatched bridge.</li>
 * <li>{@code wrong-bridge-version}: {@code phase1} with the docked panel's bridge claiming another patch version
 * (same major.minor, so the runtime accepts it and the SDK must flag it). The handshake and compatibility checks are
 * expected to fail; that run shows they catch it.</li>
 * <li>{@code all} (default): {@code phase1}, then the runtime's storage and hardening checks (#6, #7), the custom
 * bridge checks ({@link BridgeChecks}, #10), one plugin stop/start through the app instance, and
 * {@link LifecycleChecks} (#8), with the Test page's checks ({@code test-page}) after {@code phase1}'s.
 * {@code lifecycle} skips the single restart; {@code no-restart} skips both;
 * {@code popout} only runs the pop-out diagnosis; {@code bridges} only runs {@link BridgeChecks}.</li>
 * <li>{@code test-page}: only the Test page's checks (#32, {@code example/web/src/checks/testPage.ts}), each
 * reported as {@code test-page:<id>} (pass, or skip with its reason until Phase 3 adds the bridge method), plus
 * {@code test-page-ran} ({@link TestPageVerdict}).</li>
 * </ul>
 * Page checks are registered in the web app and reported back through the custom bridge
 * {@code window.exampleChecks} ({@link ExampleChecksBridge}); the Test page feeds the same channel.
 * <p>
 * In a {@code takx-session.sh --runs N} session (#17) TAKX itself is restarted on the same ProjectData. The first
 * run also stores a session-specific {@code localStorage} value and waits until WebKit has it on disk; later runs
 * ({@code TAKX_REACTIVE_RUN} > 1) check that TAKX's saved layout has the panel pinned, that the panel comes back
 * pinned, and that the value survived the TAKX restart.
 */
final class HeadlessChecks
{
    static final String RESULTS_ID = ExamplePlugin.OWNER;
    private static final AtomicBoolean started = new AtomicBoolean();
    static final long PAGE_DEADLINE_MS = 30_000;
    static final String SET_PHASE1 = "phase1";
    static final String SET_WRONG_BRIDGE = HeadlessGate.SET_WRONG_BRIDGE;
    /** The page checks {@code phase1} must report (example/web/src/checks/phase1.ts). */
    static final List<String> PHASE1_PAGE_CHECKS = List.of("takxready-received", "user-agent-token", "js-to-java-call", "home-connected",
            "home-versions", "home-versions-compatible");
    static final String SET_TEST_PAGE = "test-page";
    /**
     * Test page checks (#32) that must pass on any TAKX, Phase 2 included: pure TypeScript, or only the core bridge
     * and {@code window._takxPanel}. The rest may skip until Phase 3 adds their bridge methods; these keep a broken
     * page from passing on skips ({@link TestPageVerdict}).
     */
    static final List<String> TEST_PAGE_REQUIRED_PASSES = List.of("bridge-connected", "sdk-version", "hooks-mounted",
            "events-on-off", "use-dropdown-visible", "to-mgrs", "to-utm", "from-mgrs-roundtrip", "from-utm-roundtrip",
            "format-coordinate", "distance-to", "host-event-topic-rules", "cleanup");

    private record Check(String id, String status, String detail, long ms)
    {
    }

    interface Body
    {
        String run() throws Exception;
    }

    private final ExamplePlugin plugin;
    private final Path dir;
    private final String set;
    private final List<Check> checks = new ArrayList<>();

    private HeadlessChecks(ExamplePlugin plugin, Path dir, String set)
    {
        this.plugin = plugin;
        this.dir = dir;
        this.set = set;
    }

    /** The docked panel's bridge version override: see {@link HeadlessGate#bridgeVersionOverride}. */
    static String mainBridgeVersionOverride()
    {
        return HeadlessGate.bridgeVersionOverride(System.getenv(), ExampleBuildInfo.TAKX_REACTIVE_VERSION);
    }

    static String sameLineOtherVersion()
    {
        return HeadlessGate.sameLineOtherVersion(ExampleBuildInfo.TAKX_REACTIVE_VERSION);
    }

    /** Starts the checks once per JVM, if a session asked for them ({@link HeadlessGate}: null = interactive). */
    static void startOnce(ExamplePlugin plugin)
    {
        final String set = HeadlessGate.checkSet(System.getenv());
        if (set == null) return; // interactive run: no checks, no results
        if (!started.compareAndSet(false, true)) return; // a later start() of the same JVM (the restart check)
        final String dir = HeadlessGate.resultsDir(System.getenv());
        ExamplePlugin.log.info("[example] headless checks '{}' -> {}", set, dir);
        final Thread t = new Thread(() -> new HeadlessChecks(plugin, Path.of(dir), set).run(), "takx-reactive-example-checks");
        t.setDaemon(true);
        t.start();
    }

    private void run()
    {
        final String startedAt = Instant.now().toString();
        try
        {
            if ("bridges".equals(set))
            {
                waitFor("the panel", () -> ExamplePlugin.currentPanel, PAGE_DEADLINE_MS);
                new BridgeChecks(this, plugin).run();
            } else if ("popout".equals(set))
            {
                // Pop-out diagnosis only (#8): docs/decisions/8-popout-snap-back.md.
                waitFor("the panel", () -> ExamplePlugin.currentPanel, PAGE_DEADLINE_MS);
                new LifecycleChecks(this, plugin).popoutDiagnosis();
            } else if (SET_TEST_PAGE.equals(set))
            {
                final ReactivePanel p = waitFor("the panel", () -> ExamplePlugin.currentPanel, PAGE_DEADLINE_MS);
                final ExampleBridge b = ExamplePlugin.currentBridge;
                waitFor("the page's takxready", () -> b.ready.isEmpty() ? null : true, PAGE_DEADLINE_MS);
                testPageChecks(p, b, ExamplePlugin.currentChecks);
            } else if (RUN > 1)
            {
                afterTakxRestart();
            } else
            {
                final boolean phase1Only = SET_PHASE1.equals(set) || SET_WRONG_BRIDGE.equals(set);
                firstStart(phase1Only);
                if (!phase1Only)
                {
                    if (!"no-restart".equals(set) && !"lifecycle".equals(set)) restart();
                    if (!"no-restart".equals(set)) new LifecycleChecks(this, plugin).run();
                }
                if (RUNS > 1) prepareTakxRestart();
            }
        } catch (Throwable e)
        {
            checks.add(new Check("checks-ran", "fail", "check runner failed: " + e, 0));
        }
        write(startedAt);
    }

    private void firstStart(boolean phase1Only)
    {
        final ReactivePanel[] p = new ReactivePanel[1];
        final ExampleBridge[] b = new ExampleBridge[1];
        final ExampleChecksBridge[] cb = new ExampleChecksBridge[1];
        check("runtime-initialised-once", () -> {
            p[0] = waitFor("the panel", () -> ExamplePlugin.currentPanel, PAGE_DEADLINE_MS);
            b[0] = ExamplePlugin.currentBridge;
            cb[0] = ExamplePlugin.currentChecks;
            final ReactiveRuntime.Diagnostics d = ReactiveRuntime.diagnostics();
            expect(d.initCount() == 1, "runtime initialised " + d.initCount() + " times");
            expect(!d.implicitExit(), "Platform implicit exit is on");
            expect("false".equals(d.http2LoaderFlag()), "useHTTP2Loader=" + d.http2LoaderFlag());
            expect(d.jfxPanels() == 1, d.jfxPanels() + " JFXPanels before the first page");
            return "runtime " + d.version() + ", init 1x, implicitExit=false, useHTTP2Loader=false, first JFXPanel "
                    + d.firstJfxPanelMillis() + " ms";
        });
        if (p[0] == null) return;
        pageChecks("", p[0], b[0]);
        handshakeChecks(p[0], b[0]);
        check("emit-round-trip", () -> {
            final long t0 = System.nanoTime();
            final String marker = "{\"t\":" + t0 + "}";
            b[0].emit("echo", marker); // TakxBridge.emit -> window.__atakBridge -> the SDK's on('echo') listener
            final long arrived = waitFor("the echo event back from the page", () -> b[0].eventArrivals.get("echo " + marker),
                    10_000);
            return "Java emit -> window.__atakBridge -> SDK on('echo') listener -> _takx.eventReceived in "
                    + (arrived - t0) / 1000 + " us";
        });
        phase1PageChecks(p[0], b[0], cb[0]);
        mismatchChecks();
        check("console-routed", () -> {
            waitFor("console lines tagged " + ExamplePlugin.OWNER, () -> p[0].consoleLines() > 0 ? true : null, 10_000);
            return p[0].consoleLines() + " console line(s) routed to " + ExamplePlugin.OWNER;
        });
        if (phase1Only) return;
        testPageChecks(p[0], b[0], cb[0]);
        storageChecks(p[0], b[0]);
        hardeningChecks(p[0], b[0]);
        new BridgeChecks(this, plugin).run();
    }

    // --- page checks (example/web/src/checks/)

    /** Slack Java adds to each page check's own deadline before it gives up on it. */
    static final long PAGE_CHECK_SLACK_MS = envLong("TAKX_REACTIVE_PAGE_CHECK_SLACK_MS", 5_000);

    /**
     * What Home must show, as Java knows it, sent with run-checks so the page compares against Java's values rather
     * than the SDK's. Real values from Java's own sources, unless the bridge fakes a field.
     */
    private Map<String, String> expectedVersions(ExampleBridge bridge)
    {
        final Map<String, String> m = new LinkedHashMap<>();
        m.put("sdk", ExampleBuildInfo.TAKX_REACTIVE_VERSION);
        m.put("bridge", bridge.getBridgeVersion());
        m.put("bridgeTakx", bridge.fakes.getOrDefault("bridgeTakx", dev.atakreactive.takx.bridge.BridgeInfo.TAKX_VERSION));
        m.put("runtime", bridge.fakes.getOrDefault("runtime", ReactiveRuntime.version()));
        m.put("takx", bridge.fakes.getOrDefault("takx", plugin.takxVersion()));
        return m;
    }

    /**
     * Ground truth for the Test page (#32, testPage.ts {@code truth}), read by Java from TAKX itself, so a check can't
     * pass on a value only the bridge (or a hook's fallback) reports. Empty in Phase 2: no bridge has these methods
     * yet, so the checks skip before they look. The Phase 3 ticket that adds a method adds its key here, or its
     * checks fail ("Java sent no expected ..."):
     * <ul>
     * <li>{@code selfLocation}: {@code {"lat":..,"lng":..}} from TAKX's self marker, or {@code null} for no fix;</li>
     * <li>{@code mapCenter}: {@code {"lat":..,"lng":..}} from the map camera;</li>
     * <li>{@code mapGroups}: root map group names, '|'-joined, in the bridge's order;</li>
     * <li>{@code coordinateFormat}: TAKX's coordinate display format, which Java first sets to something other than
     * {@code dd} (the SDK's fallback) in the session's throw-away ProjectData.</li>
     * </ul>
     * Never filled for {@link StubFeatureBridge}: the stub check proves those checks then fail.
     */
    private Map<String, String> testPageTruth(ExampleBridge bridge)
    {
        return new LinkedHashMap<>();
    }

    private static String json(Map<String, String> m)
    {
        final StringBuilder b = new StringBuilder("{");
        for (Map.Entry<String, String> e : m.entrySet())
        {
            if (b.length() > 1) b.append(',');
            b.append(str(e.getKey())).append(':').append(str(e.getValue()));
        }
        return b.append('}').toString();
    }

    /**
     * Asks the page to run its check set {@code set} (event {@code run-checks}) and collects what it reports as it
     * goes. Waits for progress, not for the whole set ({@link PageCheckRun#stopReason}): each planned check gets its
     * own deadline plus {@link #PAGE_CHECK_SLACK_MS} after the previous result. Planned checks that never report are
     * returned as failed. Fails only if the page announces no plan or an empty one.
     */
    List<PageCheckRun.Result> runPageChecks(String set, ReactivePanel panel, ExampleBridge bridge,
            ExampleChecksBridge channel) throws Exception
    {
        final String runId = set + "-" + System.nanoTime();
        final Map<String, String> expected = expectedVersions(bridge);
        expected.putAll(testPageTruth(bridge));
        panel.emit("run-checks", "{\"set\":" + str(set) + ",\"runId\":" + str(runId) + ",\"expect\":"
                + json(expected) + "}");
        final String planText = waitFor("the page's plan for '" + set + "'", () -> channel.plans.get(runId),
                PAGE_DEADLINE_MS);
        final List<PageCheckRun.Planned> plan = PageCheckRun.parsePlan(planText);
        expect(!plan.isEmpty(), "the page has no '" + set + "' checks");
        long progressAt = System.nanoTime();
        int reported = 0;
        String stop;
        while (true)
        {
            final int now = (int) channel.results.stream().filter(c -> c.runId().equals(runId)).count();
            if (now != reported)
            {
                reported = now;
                progressAt = System.nanoTime();
            }
            stop = PageCheckRun.stopReason(plan, reported, channel.done.containsKey(runId),
                    (System.nanoTime() - progressAt) / 1_000_000, PAGE_CHECK_SLACK_MS);
            if (stop != null) break;
            Thread.sleep(25);
        }
        final List<PageCheckRun.Result> got = channel.results.stream().filter(c -> c.runId().equals(runId)).toList();
        return PageCheckRun.complete(runId, plan, got, stop);
    }

    /** Records page results as checks named {@code <prefix><id>}. */
    private void recordPageChecks(String prefix, List<PageCheckRun.Result> list)
    {
        for (PageCheckRun.Result c : list)
        {
            final String status = List.of("pass", "fail", "skip").contains(c.status()) ? c.status() : "fail";
            ExamplePlugin.log.info("[example] check {}{} {} ({} ms): {}", prefix, c.id(), status, c.ms(), c.detail());
            checks.add(new Check(prefix + c.id(), status, c.detail(), c.ms()));
        }
    }

    /** The page's phase1 checks, each recorded as {@code page:<id>}, then the runner's own deadline check. */
    private void phase1PageChecks(ReactivePanel panel, ExampleBridge bridge, ExampleChecksBridge channel)
    {
        final List<PageCheckRun.Result> got = new ArrayList<>();
        check("page-checks-ran", () -> {
            got.addAll(runPageChecks(SET_PHASE1, panel, bridge, channel));
            final List<String> ids = got.stream().map(PageCheckRun.Result::id).toList();
            expect(ids.containsAll(PHASE1_PAGE_CHECKS), "the page reported " + ids + ", expected " + PHASE1_PAGE_CHECKS);
            return "the page ran " + ids + " and reported each through window.exampleChecks.reportCheck";
        });
        recordPageChecks("page:", got);
        check("page-runner-deadlines", () -> {
            // runner-selftest: before-hang passes, hangs never settles (1 s deadline), after-hang passes.
            final List<PageCheckRun.Result> r = runPageChecks("runner-selftest", panel, bridge, channel);
            final String seen = r.stream().map(c -> c.id() + "=" + c.status()).toList().toString();
            expect(r.size() == 3, "got " + seen);
            expect(r.get(0).id().equals("before-hang") && r.get(0).status().equals("pass"), "got " + seen);
            expect(r.get(1).id().equals("hangs") && r.get(1).status().equals("fail")
                    && r.get(1).detail().contains("deadline"), "got " + seen + ": " + r.get(1).detail());
            expect(r.get(2).id().equals("after-hang") && r.get(2).status().equals("pass"), "got " + seen);
            return "a check that never settles failed alone after " + r.get(1).ms() + " ms (\"" + r.get(1).detail()
                    + "\"); the checks before and after it reported pass";
        });
    }

    /**
     * The Test page's checks (#32), each recorded as {@code test-page:<id>} with the page's own status (a skip stays a
     * skip, with its reason), then {@code test-page-ran}: the page ran the set and {@link TestPageVerdict} found no
     * problem (required passes, skip reasons, no skip for a method the bridge has).
     */
    private void testPageChecks(ReactivePanel panel, ExampleBridge bridge, ExampleChecksBridge channel)
    {
        final List<PageCheckRun.Result> got = new ArrayList<>();
        final Exception[] error = new Exception[1];
        try
        {
            got.addAll(runPageChecks(SET_TEST_PAGE, panel, bridge, channel));
        } catch (Exception e)
        {
            error[0] = e;
        }
        recordPageChecks("test-page:", got);
        stubBridgeCheck();
        check("test-page-ran", () -> {
            if (error[0] != null) throw error[0];
            final List<String> problems = TestPageVerdict.problems(got, TEST_PAGE_REQUIRED_PASSES, methodsOf(bridge),
                    methodsOf(channel));
            expect(problems.isEmpty(), String.join("; ", problems));
            return "the page ran " + got.size() + " Test page checks (" + TestPageVerdict.counts(got) + "); "
                    + TEST_PAGE_REQUIRED_PASSES.size() + " required checks passed, every skip names its reason";
        });
    }

    private static Set<String> methodsOf(Object o)
    {
        final Set<String> out = new HashSet<>();
        for (java.lang.reflect.Method m : o.getClass().getMethods()) out.add(m.getName());
        return out;
    }

    /** Test page checks a do-nothing bridge ({@link StubFeatureBridge}) must fail; the self-location ones may skip (no fix). */
    static final List<String> STUB_MUST_FAIL = List.of("get-map-center", "get-map-groups", "use-map-groups",
            "map-group-create-remove", "get-coordinate-format", "use-coordinate-format", "use-map-items-sees-marker",
            "get-map-item", "use-map-item-sees-update", "item-meta", "get-preference-reads-back", "use-preference",
            "preference-hostile-read");
    static final List<String> STUB_MUST_NOT_PASS = List.of("get-self-location", "use-self-location", "pan-to",
            "get-preference-absent-key");

    /**
     * Runs the Test page on a second panel whose bridge is {@link StubFeatureBridge} and requires every check of a
     * stubbed feature to fail (or, for self location with no fix, skip), never pass. Its results are not recorded as
     * checks of their own (they are meant to fail); the detail lists them.
     */
    private void stubBridgeCheck()
    {
        check("test-page-stub-bridge", () -> {
            final StubFeatureBridge sb = new StubFeatureBridge(plugin.programEnvironment());
            final ExampleChecksBridge sc = new ExampleChecksBridge();
            final ReactivePanel other = onEdt(() -> ReactivePanel.builder(ExamplePlugin.OWNER + "-stub-bridge",
                    ExamplePlugin.class).bridge(sb).addBridge(ExampleChecksBridge.NAME, sc).build());
            try
            {
                waitFor("the stub panel's page", () -> sb.ready.isEmpty() ? null : true, PAGE_DEADLINE_MS);
                final List<PageCheckRun.Result> got = runPageChecks(SET_TEST_PAGE, other, sb, sc);
                final List<String> bad = new ArrayList<>();
                final List<String> seen = new ArrayList<>();
                for (String id : STUB_MUST_FAIL) stubExpect(got, id, false, bad, seen);
                for (String id : STUB_MUST_NOT_PASS) stubExpect(got, id, true, bad, seen);
                expect(bad.isEmpty(), "a do-nothing bridge passed or skipped: " + String.join("; ", bad));
                return "against a do-nothing bridge (" + TestPageVerdict.counts(got) + "): " + String.join("; ", seen);
            } finally
            {
                onEdt(() -> {
                    other.destroy();
                    return null;
                });
            }
        });
    }

    private static void stubExpect(List<PageCheckRun.Result> got, String id, boolean skipOk, List<String> bad, List<String> seen)
    {
        final PageCheckRun.Result r = got.stream().filter(c -> c.id().equals(id)).findFirst().orElse(null);
        if (r == null)
        {
            bad.add(id + " not reported");
            return;
        }
        final String line = id + " " + r.status() + ": " + r.detail();
        if ("fail".equals(r.status()) || (skipOk && "skip".equals(r.status()))) seen.add(line);
        else bad.add(line);
    }

    /** A mismatched bridge is shown on Home (SDK check) or refused (runtime check). */
    private void mismatchChecks()
    {
        check("version-mismatch-shown", () -> {
            // Same major.minor, other patch: the runtime loads the page, and the SDK and Home must flag it.
            final String version = sameLineOtherVersion();
            // Every Home row gets a value no other row shows, so a row bound to the wrong field fails home-versions
            // (in a real session runtime = SDK and bridge TAKX = TAKX). The runtime's own check reads only
            // getBridgeVersion(), so it still sees a same-line bridge.
            final ExampleBridge mb = new ExampleBridge(plugin.programEnvironment(), version,
                    Map.of("bridgeTakx", "5.8.991", "runtime", HeadlessGate.sameLineOtherVersion(version), "takx", "5.8.992"));
            final Map<String, String> rows = expectedVersions(mb);
            expect(new HashSet<>(rows.values()).size() == rows.size(), "the mismatch panel's rows are not distinct: " + rows);
            final ExampleChecksBridge mc = new ExampleChecksBridge();
            final ReactivePanel other = onEdt(() -> ReactivePanel.builder(ExamplePlugin.OWNER + "-sdk-mismatch",
                    ExamplePlugin.class).bridge(mb).addBridge(ExampleChecksBridge.NAME, mc).build());
            try
            {
                final RuntimeCompatibility.Result r = other.compatibility();
                expect(r.status() == RuntimeCompatibility.Status.COMPATIBLE, "the runtime refused " + version + ": " + r);
                waitFor("the mismatched panel's page", () -> mb.ready.isEmpty() ? null : true, PAGE_DEADLINE_MS);
                final List<PageCheckRun.Result> got = runPageChecks("home-mismatch", other, mb, mc);
                recordPageChecks("page:mismatch-panel:", got);
                final List<String> bad = got.stream().filter(c -> !"pass".equals(c.status()))
                        .map(c -> c.id() + " " + c.status() + ": " + c.detail()).toList();
                expect(bad.isEmpty(), String.join("; ", bad));
                final PageCheckRun.Result shown = got.stream().filter(c -> c.id().equals("home-shows-version-error"))
                        .findFirst().orElseThrow(() -> new AssertionError("no home-shows-version-error result"));
                expect(shown.detail().contains("Version mismatch"), "no mismatch text: " + shown.detail());
                return "bridge " + version + " (runtime " + r.status() + ", SDK " + ExampleBuildInfo.TAKX_REACTIVE_VERSION
                        + "): every row shows its own distinct value " + rows + " and " + shown.detail();
            } finally
            {
                onEdt(() -> {
                    other.destroy();
                    return null;
                });
            }
        });
        check("version-mismatch-refused", () -> {
            // A bridge from another runtime line (a plugin built for 9.9.x): the runtime must refuse it loudly.
            final TakxBridge wrong = new MismatchedBridge(plugin.programEnvironment());
            final ReactivePanel bad = onEdt(() -> ReactivePanel.builder(ExamplePlugin.OWNER + "-mismatch",
                    ExamplePlugin.class).bridge(wrong).build());
            try
            {
                final RuntimeCompatibility.Result r = bad.compatibility();
                expect(r.status() == RuntimeCompatibility.Status.INCOMPATIBLE, "accepted: " + r);
                Thread.sleep(2_000); // nothing to wait for: the page must never load
                expect(bad.injections() == 0, "bridge injected " + bad.injections() + "x");
                return r.problem();
            } finally
            {
                onEdt(() -> {
                    bad.dispose();
                    return null;
                });
            }
        });
    }

    /** The version handshake and event subscriptions (#9), from what the page reported on takxready. */
    private void handshakeChecks(ReactivePanel panel, ExampleBridge bridge)
    {
        final String expected = ExampleBuildInfo.TAKX_REACTIVE_VERSION; // version.txt, stamped by example/build.gradle
        check("bridge-version-handshake", () -> {
            final String json = bridge.ready.isEmpty() ? "" : bridge.ready.get(0);
            final String v = json.replaceAll(".*\"versions\":(\\{[^}]*}).*", "$1");
            expect(bridge.getBridgeVersion().equals(expected), "bridge reports " + bridge.getBridgeVersion()
                    + ", version.txt is " + expected);
            expect(json.contains("\"bridge\":\"" + expected + "\""), "page's getBridgeVersion(): " + v);
            expect(json.contains("\"sdk\":\"" + expected + "\""), "page's SDK_VERSION: " + v);
            expect(json.contains("\"runtime\":\"" + ReactiveRuntime.version() + "\""), "page's runtime version: " + v);
            final String takx = plugin.takxVersion();
            expect(takx != null && json.contains("\"takx\":\"" + takx + "\""), "page's TAKX version (TAKX: " + takx + "): " + v);
            return "version.txt " + expected + "; getBridgeVersion() in Java and in the page match it; page reports " + v;
        });
        check("versions-compatible", () -> {
            final String json = bridge.ready.isEmpty() ? "" : bridge.ready.get(0);
            final String v = json.replaceAll(".*\"versions\":(\\{[^}]*}).*", "$1");
            expect(json.contains("\"native\":true"), "page not connected: " + v);
            expect(json.contains("\"mismatch\":null"), "the SDK reports a mismatch: " + v);
            final RuntimeCompatibility.Result r = panel.compatibility();
            expect(r.status() == RuntimeCompatibility.Status.COMPATIBLE, "runtime check: " + r);
            return "SDK = bridge (getVersionInfo().mismatch null); bridge " + bridge.getBridgeVersion() + " on runtime "
                    + ReactiveRuntime.version() + ": " + r.status();
        });
        check("event-subscriptions-replayed", () -> {
            for (String e : List.of("echo", "storage-set", "storage-get"))
            {
                waitFor("subscription to " + e, () -> bridge.isSubscribed(e) ? true : null, 10_000);
            }
            final String json = bridge.ready.isEmpty() ? "" : bridge.ready.get(0);
            final boolean replayed = json.contains("\"subscribedBeforeBridge\":true");
            return "Java sees " + bridge.subscriptions() + (replayed
                    ? ", subscribed before window._takx existed, so they arrived through the takxready replay"
                    : ", subscribed after injection (direct)");
        });
    }

    /**
     * A bridge claiming another runtime line. A named class on purpose: TAKX 5.8 indexes plugin jars with Jandex
     * 2.4.3, which fails on an anonymous class declared inside a lambda (its EnclosingMethod has no method; NPE in
     * IndexWriterV2.writeByteTable) and then refuses to deploy the whole plugin. Seen in TAKX (#9).
     */
    static final class MismatchedBridge extends TakxBridge
    {
        MismatchedBridge(gov.takx.api.configuration.IProgramEnvironment env)
        {
            super(env);
        }

        @Override
        public String getBridgeVersion()
        {
            return "9.9.0";
        }
    }

    static final String STORAGE_KEY = "takx-reactive-check";
    private final String storageValue = "v-" + System.nanoTime();
    private String firstOrigin;

    /** Asks the page to set or get a localStorage key; returns the page's reply {"key":..,"value":..}. */
    private static String storage(ReactivePanel panel, ExampleBridge bridge, String op, String value) throws Exception
    {
        return storage(panel, bridge, op, STORAGE_KEY, value);
    }

    /** {@code key} and {@code value} are [A-Za-z0-9-] only (no JSON escaping needed). */
    private static String storage(ReactivePanel panel, ExampleBridge bridge, String op, String key, String value)
            throws Exception
    {
        final int before = bridge.events.size();
        panel.emit(op, "{\"key\":\"" + key + "\"" + (value == null ? "" : ",\"value\":\"" + value + "\"") + "}");
        return waitFor("the page's storage reply", () -> {
            for (int i = before; i < bridge.events.size(); i++)
            {
                final String e = bridge.events.get(i);
                if (e.startsWith("storage ")) return e.substring("storage ".length());
            }
            return null;
        }, 10_000);
    }

    private void storageChecks(ReactivePanel panel, ExampleBridge bridge)
    {
        firstOrigin = panel.origin();
        check("localstorage-write", () -> {
            final String reply = storage(panel, bridge, "storage-set", storageValue);
            expect(reply.contains(storageValue), "read back " + reply);
            return "wrote " + STORAGE_KEY + "=" + storageValue + " on " + firstOrigin;
        });
        check("storage-in-projectdata", () -> {
            final String pd = plugin.projectDataDirectory();
            final java.nio.file.Path dir = panel.webViewDataDirectory();
            expect(pd != null && dir.toAbsolutePath().normalize().startsWith(java.nio.file.Path.of(pd).toAbsolutePath().normalize()),
                    dir + " is not under ProjectData " + pd);
            expect(dir.endsWith(java.nio.file.Path.of(ExamplePlugin.OWNER, "webview")), "not keyed by plugin id: " + dir);
            waitFor("WebKit files in " + dir, () -> {
                try (var files = java.nio.file.Files.walk(dir))
                {
                    return files.anyMatch(java.nio.file.Files::isRegularFile) ? true : null;
                }
            }, 10_000);
            return dir.toString();
        });
        check("storage-isolated-between-plugins", () -> {
            // A second plugin id, same jar and page: it must get its own origin and storage.
            final String otherId = ExamplePlugin.OWNER + "-isolation";
            final ExampleBridge ob = new ExampleBridge(plugin.programEnvironment());
            final ReactivePanel other = onEdt(() -> ReactivePanel.builder(otherId, ExamplePlugin.class).bridge(ob).build());
            try
            {
                waitFor("the second plugin's page", () -> ob.ready.isEmpty() ? null : true, PAGE_DEADLINE_MS);
                final String reply = storage(other, ob, "storage-get", null);
                expect(reply.contains("\"value\":null"), "second plugin read " + reply);
                expect(!other.origin().equals(panel.origin()), "same origin " + other.origin());
                expect(!other.webViewDataDirectory().equals(panel.webViewDataDirectory()), "same data dir");
                return otherId + " on " + other.origin() + " sees no " + STORAGE_KEY + " (" + other.webViewDataDirectory() + ")";
            } finally
            {
                onEdt(() -> {
                    other.destroy();
                    return null;
                });
            }
        });
    }

    /** The checks for a freshly docked panel. */
    private void pageChecks(String suffix, ReactivePanel panel, ExampleBridge bridge)
    {
        check("panel-docked-pinned" + suffix, () -> {
            // Pinned panels are showing as soon as they dock; a flap stays collapsed until clicked.
            try
            {
                waitFor("the docked panel to show", () -> onEdt(panel::isShowing) ? true : null, PAGE_DEADLINE_MS);
            } catch (AssertionError e)
            {
                throw new AssertionError(e.getMessage() + "; hierarchy: " + onEdt(() -> hierarchy(panel)));
            }
            final String hierarchy = onEdt(() -> hierarchy(panel));
            // docking-frames puts a pinned dockable in the split station; an auto-hide flap lives in a FlapWindow.
            expect(!hierarchy.contains("Flap"), "docked as a flap: " + hierarchy);
            return "showing, " + onEdt(() -> panel.getWidth() + "x" + panel.getHeight()) + ", " + hierarchy;
        });
        check("page-from-loopback" + suffix, () -> {
            final String json = waitFor("takxready -> _takx.pageReady()",
                    () -> bridge.ready.isEmpty() ? null : bridge.ready.get(0), PAGE_DEADLINE_MS);
            expect(panel.pageUrl().matches("http://127\\.0\\.0\\.1:\\d+/[A-Za-z0-9_-]{43}/"), "page url "
                    + panel.origin() + "/<not the token form>");
            expect(json.contains("\"href\":\"" + panel.pageUrl()), "page reported another location");
            return panel.origin() + "/<session token>/";
        });
        check("secure-context" + suffix, () -> {
            final String json = bridge.ready.isEmpty() ? "" : bridge.ready.get(0);
            for (String key : List.of("secureContext", "randomUUID", "localStorage"))
            {
                expect(json.contains("\"" + key + "\":true"), key + " not true: " + json);
            }
            return "isSecureContext, crypto.randomUUID and localStorage work";
        });
        check("bridge-injected" + suffix, () -> {
            expect(panel.injections() >= 1, "no injection");
            expect(panel.pageUrl().equals(panel.bridgeLocation()), "bridge not at the panel's page");
            return "window._takx injected " + panel.injections() + "x and takxready dispatched; the page called the bridge";
        });
    }

    /**
     * The runtime's hardening (#7): release build, session token, CSP, loopback binding and the navigation lock.
     * The "outside" origin is a plain socket on another 127.0.0.1 port that would accept anything; nothing may reach
     * it. Every wait is a condition (a blocked count or the page's report), not a sleep.
     */
    private void hardeningChecks(ReactivePanel panel, ExampleBridge bridge)
    {
        check("release-build", () -> {
            expect(ReactiveRuntime.isReleaseBuild(), "the runtime is a dev build");
            final String devVar = "TAKX_REACTIVE_DEV_URL_" + ExamplePlugin.OWNER.toUpperCase().replaceAll("[^A-Z0-9]", "_");
            final String devUrl = System.getenv(devVar);
            if (devUrl != null) expect(!panel.pageUrl().startsWith(devUrl), "release build loaded " + devVar);
            return "runtime is a release build" + (devUrl == null ? "" : "; " + devVar + "=" + devUrl
                    + " was set and ignored (page from " + panel.origin() + ")");
        });
        check("token-required", () -> {
            for (String path : new String[]{"/", "/index.html", "/assets/"})
            {
                final int status = httpStatus(panel.origin() + path, null);
                expect(status == 403, "GET " + path + " without the token -> " + status);
            }
            final String[] csp = new String[1];
            final int ok = httpStatus(panel.pageUrl(), csp);
            expect(ok == 200, "GET with the token -> " + ok);
            expect(csp[0] != null && csp[0].contains("script-src 'self'") && csp[0].contains("connect-src 'self'"),
                    "CSP " + csp[0]);
            return "/, /index.html, /assets/ without the token -> 403; with it -> 200 and CSP: " + csp[0];
        });
        check("loopback-only", () -> {
            final int port = Integer.parseInt(panel.origin().replaceAll(".*:(\\d+)$", "$1"));
            final StringBuilder refused = new StringBuilder();
            for (String host : new String[]{"127.0.0.2", "::1"})
            {
                expect(!connects(host, port), "asset server reachable on " + host);
                refused.append(host).append(' ');
            }
            expect(connects("127.0.0.1", port), "control: 127.0.0.1 refused");
            return "127.0.0.1:" + port + " connects; refused on " + refused.toString().trim();
        });
        try (Outside outside = new Outside())
        {
            for (String how : new String[]{"location", "link", "blank", "open", "form"})
            {
                check("navigation-blocked-" + how, () -> {
                    final long before = panel.blockedNavigations();
                    final int events = bridge.events.size();
                    panel.emit("attempt", "{\"how\":\"" + how + "\",\"url\":\"" + outside.url + "/" + how + "\"}");
                    // Blocked by the navigation lock, or (a form post) refused by the CSP's form-action first.
                    final String[] by = new String[1];
                    waitFor(how + " to be blocked", () -> {
                        if (panel.blockedNavigations() > before) return by[0] = "navigation lock";
                        for (int i = events; i < bridge.events.size(); i++)
                        {
                            final String e = bridge.events.get(i);
                            if (e.startsWith("attempt {\"how\":\"csp\"") && e.contains("/" + how)) return by[0] = "CSP: " + e;
                        }
                        return null;
                    }, 10_000);
                    if (how.equals("open"))
                    {
                        waitFor("window.open's result", () -> bridge.events.subList(events, bridge.events.size()).stream()
                                .anyMatch(e -> e.contains("\"how\":\"open\",\"result\":\"null\"")) ? true : null, 10_000);
                    }
                    stillOnItsPage(panel, bridge, how);
                    expect(outside.hits() == 0, outside.hits() + " connection(s) reached the outside origin");
                    return "blocked by " + by[0] + ", page still on its origin and answering, outside origin got 0 "
                            + "connections";
                });
            }
            for (String how : new String[]{"fetch", "xhr", "script"})
            {
                check("csp-blocks-" + how, () -> {
                    final String result = attempt(panel, bridge, how, outside.url + "/csp-" + how);
                    expect(!result.startsWith("status") && !result.equals("loaded"), how + " got through: " + result);
                    expect(outside.hits() == 0, outside.hits() + " connection(s) reached the outside origin");
                    return how + " to another origin: " + result + "; outside origin got 0 connections";
                });
            }
            check("tokenless-fetch-403", () -> {
                final String result = attempt(panel, bridge, "tokenless", null);
                expect(result.equals("status 403"), result);
                return "fetch(location.origin + '/index.html') from the page -> " + result;
            });
            check("page-still-works", () -> {
                stillOnItsPage(panel, bridge, "all attempts");
                expect(outside.hits() == 0, outside.hits() + " connection(s) reached the outside origin");
                return "after every attempt: same page, bridge held, events answered, " + panel.blockedNavigations()
                        + " navigation(s) blocked, 0 connections to the outside origin";
            });
            // Last: it moves the location (the restart check below gets a new panel anyway).
            check("spa-route-keeps-bridge", () -> {
                final int injections = panel.injections();
                final String href = attempt(panel, bridge, "hash", null);
                expect(href.endsWith("#/route"), "the page's location is " + href);
                expect(panel.bridgeLocation() != null, "bridge dropped after a hash route change");
                final String marker = "{\"after\":\"route\"}";
                panel.emit("echo", marker);
                waitFor("the page to answer after the route change",
                        () -> bridge.events.contains("echo " + marker) ? true : null, 10_000);
                expect(panel.injections() == injections, "the page was reloaded");
                final String l = panel.bridgeLocation();
                return "location.hash route change: bridge kept, events delivered, no reload; bridgeLocation "
                        + (l != null && l.endsWith("#/route") ? "followed the route" : "stayed at the page URL (JavaFX "
                        + "reported no location change)");
            });
        } catch (IOException e)
        {
            checks.add(new Check("hardening-setup", "fail", "could not open the outside socket: " + e, 0));
        }
    }

    /** Asks the page to try {@code how} and returns what it reported. */
    private static String attempt(ReactivePanel panel, ExampleBridge bridge, String how, String url) throws Exception
    {
        final String prefix = "attempt {\"how\":\"" + how + "\",\"result\":\"";
        final int before = bridge.events.size();
        panel.emit("attempt", "{\"how\":\"" + how + "\",\"url\":" + (url == null ? "null" : "\"" + url + "\"") + "}");
        final String e = waitFor(how + " report", () -> {
            for (int i = before; i < bridge.events.size(); i++)
            {
                if (bridge.events.get(i).startsWith(prefix)) return bridge.events.get(i);
            }
            return null;
        }, 10_000);
        return e.substring(prefix.length(), e.length() - 2);
    }

    private static void stillOnItsPage(ReactivePanel panel, ExampleBridge bridge, String after) throws Exception
    {
        expect(panel.pageUrl().equals(panel.bridgeLocation()), "the page left after " + after);
        final String marker = "{\"after\":\"" + after + "\"}";
        panel.emit("echo", marker);
        waitFor("the page to answer after " + after, () -> bridge.events.contains("echo " + marker) ? true : null, 10_000);
    }

    private static int httpStatus(String url, String[] csp) throws IOException
    {
        final java.net.HttpURLConnection c = (java.net.HttpURLConnection) java.net.URI.create(url).toURL().openConnection();
        c.setConnectTimeout(2000);
        c.setReadTimeout(2000);
        try
        {
            final int status = c.getResponseCode();
            if (csp != null) csp[0] = c.getHeaderField("Content-Security-Policy");
            return status;
        } finally
        {
            c.disconnect();
        }
    }

    private static boolean connects(String host, int port)
    {
        try (java.net.Socket s = new java.net.Socket())
        {
            s.connect(new java.net.InetSocketAddress(java.net.InetAddress.getByName(host), port), 1000);
            return true;
        } catch (IOException e)
        {
            return false;
        }
    }

    /** Another origin on this machine that counts every connection made to it. */
    private static final class Outside implements AutoCloseable
    {
        final java.net.ServerSocket socket;
        final String url;
        private final java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();

        Outside() throws IOException
        {
            socket = new java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"));
            url = "http://127.0.0.1:" + socket.getLocalPort();
            final Thread t = new Thread(() -> {
                while (!socket.isClosed())
                {
                    try (java.net.Socket c = socket.accept())
                    {
                        hits.incrementAndGet();
                        ExamplePlugin.log.warn("[example] the outside origin got a connection");
                        c.getOutputStream().write(("HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\n"
                                + "Content-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    } catch (IOException e)
                    {
                        // closed
                    }
                }
            }, "takx-reactive-example-outside");
            t.setDaemon(true);
            t.start();
        }

        int hits()
        {
            return hits.get();
        }

        @Override
        public void close() throws IOException
        {
            socket.close();
        }
    }

    private void restart()
    {
        final ReactivePanel before = ExamplePlugin.currentPanel;
        final int jfxPanelsBefore = ReactiveRuntime.diagnostics().jfxPanels();
        final boolean[] restarted = new boolean[1];
        check("plugin-stop-start", () -> {
            final IImmutableAppInstance app = plugin.appInstance();
            expect(app != null, "no app instance");
            app.stop();
            waitFor("the panel to be removed", () -> ExamplePlugin.currentPanel == null ? true : null, 15_000);
            app.start();
            waitFor("a new panel", () -> {
                final ReactivePanel p = ExamplePlugin.currentPanel;
                return p != null && p != before ? p : null;
            }, PAGE_DEADLINE_MS);
            restarted[0] = true;
            return "stopped and started through IImmutableAppInstance (running=" + app.isRunning() + ")";
        });
        if (!restarted[0]) return;
        final ReactivePanel panel = ExamplePlugin.currentPanel;
        final ExampleBridge bridge = ExamplePlugin.currentBridge;
        pageChecks("-after-restart", panel, bridge);
        check("origin-stable-after-restart", () -> {
            expect(panel.origin().equals(firstOrigin), firstOrigin + " -> " + panel.origin());
            return panel.origin();
        });
        check("localstorage-survived-restart", () -> {
            final String reply = storage(panel, bridge, "storage-get", null);
            expect(reply.contains(storageValue), "after stop/start the page read " + reply);
            return STORAGE_KEY + "=" + storageValue + " still there";
        });
        check("no-shared-webview-store", () -> {
            final java.io.File[] files = new java.io.File(System.getProperty("user.home"), ".java/webview/localstorage")
                    .listFiles();
            final String port = firstOrigin.replaceAll(".*:(\\d+)$", "$1");
            if (files != null)
            {
                for (java.io.File f : files)
                {
                    expect(!f.getName().contains("127.0.0.1_" + port + "."), "shared store written: " + f);
                }
            }
            return "nothing for port " + port + " in ~/.java/webview/localstorage";
        });
        check("fx-runtime-survived-restart", () -> {
            final ReactiveRuntime.Diagnostics d = ReactiveRuntime.diagnostics();
            expect(d.initCount() == 1, "runtime initialised " + d.initCount() + " times");
            expect(!d.implicitExit(), "Platform implicit exit is on");
            expect(d.jfxPanels() == jfxPanelsBefore + 1,
                    d.jfxPanels() + " JFXPanels, expected " + (jfxPanelsBefore + 1));
            expect(d.lastJfxPanelMillis() < 1000, "second JFXPanel took " + d.lastJfxPanelMillis() + " ms");
            return "second JFXPanel created in " + d.lastJfxPanelMillis() + " ms (first: " + d.firstJfxPanelMillis()
                    + " ms), runtime still init 1x, page reloaded";
        });
    }

    // --- TAKX restart (takx-session.sh --runs, #17)

    private static final int RUN = envInt("TAKX_REACTIVE_RUN");
    private static final int RUNS = envInt("TAKX_REACTIVE_RUNS");
    static final String RESTART_KEY = "takx-reactive-takx-restart";

    /** Session-specific, so a value left by anything but this session's earlier run can't match. */
    private static String restartValue() throws Exception
    {
        final byte[] h = java.security.MessageDigest.getInstance("SHA-256")
                .digest(System.getenv().getOrDefault("TAKX_SESSION_DIR", "").getBytes(StandardCharsets.UTF_8));
        final StringBuilder b = new StringBuilder("r-");
        for (int i = 0; i < 8; i++) b.append(String.format("%02x", h[i]));
        return b.toString();
    }

    /**
     * Run 1 of a multi-run session: store the restart value and wait until WebKit has written it to disk. WebKit
     * flushes localStorage on a ~1 s timer and nothing flushes it at exit (docs/decisions/6-asset-server-per-plugin.md),
     * so without this wait the session could stop TAKX before the value is saved.
     */
    private void prepareTakxRestart()
    {
        check("takx-restart-prepared", () -> {
            final ReactivePanel panel = waitFor("the panel", () -> ExamplePlugin.currentPanel, PAGE_DEADLINE_MS);
            final ExampleBridge bridge = ExamplePlugin.currentBridge;
            waitFor("the page", () -> bridge.ready.isEmpty() ? null : true, PAGE_DEADLINE_MS);
            final String value = restartValue();
            final String reply = storage(panel, bridge, "storage-set", RESTART_KEY, value);
            expect(reply.contains(value), "read back " + reply);
            final Path dir = panel.webViewDataDirectory();
            final Path file = waitFor("WebKit to write " + RESTART_KEY + " to disk under " + dir,
                    () -> fileContaining(dir, value), 15_000);
            return RESTART_KEY + "=" + value + " on " + panel.pageUrl() + ", on disk in " + dir.relativize(file);
        });
    }

    /** A regular file under {@code dir} holding {@code value} as UTF-16LE or UTF-8 (WebKit's SQLite store), or null. */
    private static Path fileContaining(Path dir, String value) throws IOException
    {
        final byte[][] needles = {value.getBytes(StandardCharsets.UTF_16LE), value.getBytes(StandardCharsets.UTF_8)};
        try (var files = Files.walk(dir))
        {
            for (Path f : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator)
            {
                final byte[] data = Files.readAllBytes(f);
                for (byte[] n : needles) if (indexOf(data, n) >= 0) return f;
            }
        }
        return null;
    }

    private static int indexOf(byte[] data, byte[] n)
    {
        outer:
        for (int i = 0; i + n.length <= data.length; i++)
        {
            for (int j = 0; j < n.length; j++) if (data[i + j] != n[j]) continue outer;
            return i;
        }
        return -1;
    }

    /** Later runs of a multi-run session: TAKX was stopped cleanly and started again on the same ProjectData. */
    private void afterTakxRestart()
    {
        // Read the saved layout before anything else; TAKX only rewrites Docking.xml when the project is saved.
        final String dockableId = "dev.atakreactive.takx.runtime.ReactivePanel:" + ExamplePlugin.TITLE;
        check("layout-saved-pinned", () -> {
            final String pd = plugin.projectDataDirectory();
            expect(pd != null, "no ProjectData directory");
            final List<String> found = new ArrayList<>();
            try (var files = Files.walk(Path.of(pd), 3))
            {
                for (Path f : (Iterable<Path>) files.filter(f -> f.getFileName().toString().equals("Docking.xml"))::iterator)
                {
                    final String xml = Files.readString(f, StandardCharsets.UTF_8);
                    final int a = xml.indexOf("<pinned>");
                    final int b = xml.indexOf("</pinned>");
                    final boolean pinned = a >= 0 && b > a && xml.substring(a, b).contains("\"" + dockableId + "\"");
                    found.add(Path.of(pd).relativize(f) + (pinned ? " (pinned)" : xml.contains(dockableId) ? " (not pinned)" : " (absent)"));
                }
            }
            expect(found.stream().anyMatch(f -> f.endsWith("(pinned)")),
                    "no saved Docking.xml lists " + dockableId + " as pinned: " + found);
            return String.join(", ", found);
        });
        final ReactivePanel panel;
        try
        {
            panel = waitFor("the panel", () -> ExamplePlugin.currentPanel, PAGE_DEADLINE_MS);
        } catch (Exception | AssertionError e)
        {
            check("panel-docked-pinned-after-takx-restart", () -> {
                throw new AssertionError(e.getMessage());
            });
            return;
        }
        final ExampleBridge bridge = ExamplePlugin.currentBridge;
        pageChecks("-after-takx-restart", panel, bridge);
        check("localstorage-survived-takx-restart", () -> {
            final String value = restartValue();
            final String reply = storage(panel, bridge, "storage-get", RESTART_KEY, null);
            expect(reply.contains("\"value\":\"" + value + "\""), "after the TAKX restart the page read " + reply
                    + ", expected " + value + " (origin " + panel.pageUrl() + ")");
            return RESTART_KEY + "=" + value + " still there on " + panel.pageUrl();
        });
    }

    private static long envLong(String name, long dflt)
    {
        try
        {
            return Math.max(0, Long.parseLong(System.getenv().getOrDefault(name, Long.toString(dflt))));
        } catch (NumberFormatException e)
        {
            return dflt;
        }
    }

    private static int envInt(String name)
    {
        try
        {
            return Math.max(1, Integer.parseInt(System.getenv().getOrDefault(name, "1")));
        } catch (NumberFormatException e)
        {
            return 1;
        }
    }

    // --- helpers

    void check(String id, Body body)
    {
        final long t0 = System.nanoTime();
        String status;
        String detail;
        try
        {
            detail = body.run();
            status = "pass";
        } catch (Throwable e)
        {
            status = "fail";
            detail = e.getMessage() != null ? e.getMessage() : e.toString();
        }
        final long ms = (System.nanoTime() - t0) / 1_000_000;
        ExamplePlugin.log.info("[example] check {} {} ({} ms): {}", id, status, ms, detail);
        checks.add(new Check(id, status, detail, ms));
    }

    static void expect(boolean ok, String failure)
    {
        if (!ok) throw new AssertionError(failure);
    }

    /** Polls {@code s} until it returns non-null, or fails after {@code ms}. */
    static <T> T waitFor(String what, Callable<T> s, long ms) throws Exception
    {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
        while (true)
        {
            final T v = s.call();
            if (v != null) return v;
            if (System.nanoTime() > deadline) throw new AssertionError("timed out after " + ms + " ms waiting for " + what);
            Thread.sleep(25);
        }
    }

    /** The panel's parent chain: class, visible, showing (EDT). */
    static String hierarchy(java.awt.Component c)
    {
        final StringBuilder b = new StringBuilder();
        for (java.awt.Component p = c; p != null; p = p.getParent())
        {
            if (b.length() > 0) b.append(" < ");
            b.append(p.getClass().getSimpleName()).append(p.isVisible() ? "" : "[hidden]")
                    .append(p.isShowing() ? "[showing]" : "");
        }
        return b.toString();
    }

    static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(10, TimeUnit.SECONDS);
    }

    private void write(String startedAt)
    {
        final StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"plugin\": ").append(str(RESULTS_ID))
                .append(",\n  \"version\": ").append(str(ExampleBuildInfo.VERSION))
                .append(",\n  \"runtimeVersion\": ").append(str(ReactiveRuntime.version()))
                .append(",\n  \"takxVersion\": ").append(str(plugin.takxVersion()))
                .append(",\n  \"checkSet\": ").append(str(set))
                .append(",\n  \"startedAt\": ").append(str(startedAt))
                .append(",\n  \"finishedAt\": ").append(str(Instant.now().toString()))
                .append(",\n  \"checks\": [");
        for (int i = 0; i < checks.size(); i++)
        {
            final Check c = checks.get(i);
            sb.append(i == 0 ? "\n" : ",\n").append("    { \"id\": ").append(str(c.id()))
                    .append(", \"status\": ").append(str(c.status()))
                    .append(", \"detail\": ").append(str(c.detail()))
                    .append(", \"ms\": ").append(c.ms()).append(" }");
        }
        sb.append("\n  ]\n}\n");
        try
        {
            Files.createDirectories(dir);
            final Path tmp = Files.createTempFile(dir, "." + RESULTS_ID, ".tmp");
            Files.writeString(tmp, sb, StandardCharsets.UTF_8);
            Files.move(tmp, dir.resolve(RESULTS_ID + ".json"), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            ExamplePlugin.log.info("[example] results written to {}", dir.resolve(RESULTS_ID + ".json"));
        } catch (IOException e)
        {
            ExamplePlugin.log.error("[example] could not write results", e);
        }
    }

    private static String str(String s)
    {
        if (s == null) return "null";
        final StringBuilder b = new StringBuilder("\"");
        for (char ch : s.toCharArray())
        {
            switch (ch)
            {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (ch < 0x20) b.append(String.format("\\u%04x", (int) ch));
                    else b.append(ch);
                }
            }
        }
        return b.append('"').toString();
    }
}
