package dev.atakreactive.takx.example;

import dev.atakreactive.takx.bridge.TakxBridge;
import dev.atakreactive.takx.example.truth.TakxTruth;
import dev.atakreactive.takx.runtime.ReactivePanel;
import dev.atakreactive.takx.runtime.ReactiveRuntime;
import dev.atakreactive.takx.runtime.RuntimeCompatibility;
import gov.tak.api.location.ILocationProviderManager;
import gov.takx.api.globe.IGlobeManager;
import gov.takx.api.explorer.IExplorerManagerDelegate;
import gov.takx.api.mapobject.IMapObjectManager;
import gov.takx.api.plugin.app.IImmutableAppInstance;
import gov.takx.api.preferences.IUserPreferenceManager;

import javax.swing.SwingUtilities;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Set;
import dev.atakreactive.takx.runtime.Json;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Headless checks for the runtime the example bundles (#6, #309), written through the results channel of scripts/takx-session.sh
 * (scripts/README.md). Runs only when {@code TAKX_REACTIVE_RESULTS_DIR} is set; otherwise does nothing.
 * Every wait is a condition with a deadline, never a fixed sleep. Runs on its own thread: it waits on the EDT
 * (never the other way round) and never on the JavaFX thread.
 * <p>
 * A run always ends in a results file (#41): a watchdog thread writes it, with a failing {@code checks-ran} naming
 * the stuck step and where the EDT and the JavaFX thread are, if a step outlasts {@link #STEP_LIMIT_MS} or the
 * session's cap is near; {@code <id>.json.partial} holds every check so far; a panel that never docks fails with a
 * thread dump and skips the checks that need it. See scripts/README.md, "The example's watchdog".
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
 * {@code popout} only runs the pop-out diagnosis; {@code bridges} only runs {@link BridgeChecks};
 * {@code dropdown} only runs the {@code closeDropdown} checks ({@link LifecycleChecks#closeDropdownChecks}, #52).</li>
 * <li>{@code perf}, {@code perf-scenario}, {@code perf-compare}: the Perf harness ({@link PerfChecks}, #103).</li>
 * <li>{@code none}: nothing runs and nothing is written, as in an interactive run; for a session that drives the
 * example from outside through the dev runtime's panel test hook (#150, {@code example/e2e/}).</li>
 * <li>{@code test-page}: only the Test page's checks (#32, {@code example/web/src/checks/testPage.ts}), each
 * reported as {@code test-page:<id>} (pass, or skip with its reason until Phase 3 adds the bridge method), plus
 * {@code test-page-ran} ({@link TestPageVerdict}).</li>
 * <li>{@code demo}: the demo pages' checks (#137, {@code example/web/src/checks/demo.ts}), each reported as
 * {@code demo:<id>}: the page's own buttons drive Map, Settings and Events, and each result is compared with
 * {@link TakxTruth} (or, for the host event, with what the plugin's Java side received). Then {@code demo-ran}.
 * With {@code --runs 2}, run 1 leaves a marker, a circle, a group and a preference behind, and run 2's
 * {@code demo-nothing-persisted} checks that only the preference came back.</li>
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
    /** How long emit-round-trip waits after the echo's first arrival before counting arrivals (#185). */
    static final long ECHO_SETTLE_MS = 500;
    static final String SET_DEMO = "demo";
    /** The Test page's {@code ui-scale} check alone (#155; testPage.ts UI_SCALE_SET). */
    static final String SET_UI_SCALE = "ui-scale";
    /**
     * Test page checks (#32) that must pass on any TAKX, Phase 2 included: pure TypeScript, or only the core bridge
     * and {@code window._takxPanel}. The rest may skip until Phase 3 adds their bridge methods; these keep a broken
     * page from passing on skips ({@link TestPageVerdict}).
     */
    static final List<String> TEST_PAGE_REQUIRED_PASSES = List.of("bridge-connected", "sdk-version", "hooks-mounted",
            "events-on-off", "event-channel-once", "use-dropdown-visible", "to-mgrs", "to-utm", "from-mgrs-roundtrip", "from-utm-roundtrip",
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
    /** Appended by the check thread, read by the watchdog. */
    private final List<Check> checks = new CopyOnWriteArrayList<>();
    private final TakxTruth truth;
    /** CoT arriving as if from the network, for the Test page's stream check (#49); not ground truth. */
    private final CotInjection cotInjection;
    /** What the check thread is doing now, and since when (nanoTime); read by the watchdog. */
    private volatile String step = "starting";
    private volatile long stepSince = System.nanoTime();
    private volatile boolean finished;
    /** Set by whoever writes the results file first: the check thread at the end, or the watchdog. */
    private final AtomicBoolean written = new AtomicBoolean();
    private String startedAt;

    private HeadlessChecks(ExamplePlugin plugin, Path dir, String set)
    {
        this.plugin = plugin;
        this.dir = dir;
        this.set = set;
        this.truth = new TakxTruth(plugin.programEnvironment(), takxService(IMapObjectManager.class),
                takxService(IGlobeManager.class), takxService(ILocationProviderManager.class),
                takxService(IUserPreferenceManager.class), takxService(IExplorerManagerDelegate.class));
        this.cotInjection = new CotInjection(takxService(gov.tak.api.comms.commo.ICommonCommoManager.class));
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
        final HeadlessChecks hc = new HeadlessChecks(plugin, Path.of(dir), set);
        final Thread t = new Thread(hc::run, "takx-reactive-example-checks");
        t.setDaemon(true);
        final Thread w = new Thread(hc::watch, "takx-reactive-example-watchdog");
        w.setDaemon(true);
        hc.checkThread = t;
        t.start();
        w.start();
    }

    private volatile Thread checkThread;

    private void run()
    {
        startedAt = Instant.now().toString();
        try
        {
            if ("bridges".equals(set))
            {
                waitForPanel();
                new BridgeChecks(this, plugin).run();
            } else if ("dropdown".equals(set))
            {
                // closeDropdown in each dock state only (#52).
                waitForPanel();
                waitFor("the page's takxready", () -> ExamplePlugin.currentBridge.ready.isEmpty() ? null : true,
                        PAGE_DEADLINE_MS);
                new LifecycleChecks(this, plugin).closeDropdownChecks();
            } else if ("popout".equals(set))
            {
                // Pop-out diagnosis only (#8): #8.
                waitForPanel();
                new LifecycleChecks(this, plugin).popoutDiagnosis();
            } else if (PerfChecks.isPerfSet(set))
            {
                // The Perf harness (#103): round trips, the scenario and the React/native comparison; raw numbers in
                // <session dir>/perf/, not in the results file.
                new PerfChecks(this, plugin, cotInjection, set).run();
            } else if (SET_DEMO.equals(set))
            {
                final ReactivePanel p = waitForPanel();
                final ExampleBridge b = ExamplePlugin.currentBridge;
                waitFor("the page's takxready", () -> b.ready.isEmpty() ? null : true, PAGE_DEADLINE_MS);
                demoChecks(p, b, ExamplePlugin.currentChecks);
            } else if (SET_UI_SCALE.equals(set))
            {
                // The UI scale check alone (#155), for quick sessions at 1x and 2x.
                final ReactivePanel p = waitForPanel();
                final ExampleBridge b = ExamplePlugin.currentBridge;
                waitFor("the page's takxready", () -> b.ready.isEmpty() ? null : true, PAGE_DEADLINE_MS);
                recordPageChecks("ui-scale:", runPageChecks(SET_UI_SCALE, p, b, ExamplePlugin.currentChecks));
            } else if (SET_TEST_PAGE.equals(set))
            {
                final ReactivePanel p = waitForPanel();
                final ExampleBridge b = ExamplePlugin.currentBridge;
                waitFor("the page's takxready", () -> b.ready.isEmpty() ? null : true, PAGE_DEADLINE_MS);
                testPageChecks(p, b, ExamplePlugin.currentChecks);
            } else if (RUN > 1)
            {
                afterTakxRestart();
            } else
            {
                final boolean phase1Only = SET_PHASE1.equals(set) || SET_WRONG_BRIDGE.equals(set);
                if (!firstStart(phase1Only))
                {
                    // No panel: the plugin stop/start, lifecycle and TAKX-restart checks all need one, and stopping
                    // the app through TAKX while its EDT is stuck would only hang this thread too (#41).
                    ExamplePlugin.log.warn("[example] the panel never docked; skipping the checks that need it");
                    step("done");
                    finished = true;
                    write(null);
                    return;
                }
                if (!phase1Only)
                {
                    if (!"no-restart".equals(set) && !"lifecycle".equals(set)) restart();
                    if (!"no-restart".equals(set)) new LifecycleChecks(this, plugin).run();
                }
                if (RUNS > 1) prepareTakxRestart();
            }
        } catch (Throwable e)
        {
            add(new Check("checks-ran", "fail", "check runner failed: " + e, 0));
        }
        step("done");
        finished = true;
        write(null);
    }

    /** Runs the first-start checks; false if the panel never docked (nothing else can run). */
    private boolean firstStart(boolean phase1Only)
    {
        final ReactivePanel[] p = new ReactivePanel[1];
        final ExampleBridge[] b = new ExampleBridge[1];
        final ExampleChecksBridge[] cb = new ExampleChecksBridge[1];
        check("runtime-initialised-once", () -> {
            p[0] = waitForPanel();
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
        if (p[0] == null) return false;
        pageChecks("", p[0], b[0]);
        handshakeChecks(p[0], b[0]);
        check("emit-round-trip", () -> {
            final long t0 = System.nanoTime();
            final String marker = "{\"t\":" + t0 + "}";
            b[0].emit("echo", marker); // TakxBridge.emit -> takx:echo on window (#185) -> the SDK's on('echo') listener
            final long arrived = waitFor("the echo event back from the page", () -> b[0].eventArrivals.get("echo " + marker),
                    10_000);
            // Exactly once (#185): the runtime dispatches on the channel and skips the SDK's marked __atakBridge shim,
            // so a second arrival would mean the event was delivered twice. Count after a settle window.
            Thread.sleep(ECHO_SETTLE_MS);
            final long copies = b[0].events.stream().filter(e -> e.equals("echo " + marker)).count();
            expect(copies == 1, "the page reported the echo " + copies + " times, want exactly 1");
            return "Java emit -> takx:echo channel -> SDK on('echo') listener -> _takx.eventReceived in "
                    + (arrived - t0) / 1000 + " us; arrived exactly once (" + ECHO_SETTLE_MS + " ms settle)";
        });
        phase1PageChecks(p[0], b[0], cb[0]);
        mismatchChecks();
        check("console-routed", () -> {
            waitFor("console lines tagged " + ExamplePlugin.OWNER, () -> p[0].consoleLines() > 0 ? true : null, 10_000);
            return p[0].consoleLines() + " console line(s) routed to " + ExamplePlugin.OWNER;
        });
        if (phase1Only) return true;
        testPageChecks(p[0], b[0], cb[0]);
        storageChecks(p[0], b[0]);
        hardeningChecks(p[0], b[0]);
        new BridgeChecks(this, plugin).run();
        return true;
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
        return runPageChecks(set, panel, bridge, channel, Map.of());
    }

    /** {@link #runPageChecks}, sending {@code extra} along with the expected values. */
    List<PageCheckRun.Result> runPageChecks(String set, ReactivePanel panel, ExampleBridge bridge,
            ExampleChecksBridge channel, Map<String, String> extra) throws Exception
    {
        final String runId = set + "-" + System.nanoTime();
        final Map<String, String> expected = expectedVersions(bridge);
        // From TAKX, never from the bridge under test (TakxTruth has no access to one).
        expected.putAll(onEdt(truth::read));
        // The panel's size in Swing px, for the ui-scale check (#155): Swing's, not the bridge's or the runtime's.
        expected.put("panelSwingSize", onEdt(() -> "{\"width\":" + panel.getWidth() + ",\"height\":"
                + panel.getHeight() + "}"));
        expected.put("uiScaleDiag", onEdt(() -> UiScaleDiag.describe(panel)));
        expected.putAll(extra);
        expected.put("headless", "true");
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
            add(new Check(prefix + c.id(), status, c.detail(), c.ms()));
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
            onEdt(() -> {
                truth.prepare();
                return null;
            });
            channel.selfMover = truth::moveSelf;
            channel.scaleReader = truth::metresPerPixel;
            channel.shapeTruth = truth;
            channel.cotReader = truth::cotTrack;
            channel.cotInjector = cotInjection;
            waitForStillCamera();
            got.addAll(runPageChecks(SET_TEST_PAGE, panel, bridge, channel));
        } catch (Exception e)
        {
            error[0] = e;
        }
        recordPageChecks("test-page:", got);
        mapGroupVisibilityCheck(bridge);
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

    // --- demo pages (#137, example/web/src/checks/demo.ts)

    /** What the demo's Map page creates and names (MapPage.tsx), for the TAKX-restart check. */
    static final String DEMO_GROUP = "takx-reactive example";
    /** The Settings page's string key (SettingsPage.tsx {@code SETTINGS.callsign}). */
    static final String DEMO_PREF_KEY = "demo.callsign";

    /**
     * The demo pages' checks: in run 2 of a {@code --runs 2} session first {@code demo-nothing-persisted}, then the
     * page's {@code demo} set (each as {@code demo:<id>}), then {@code demo-ran}: every planned check reported, and
     * every one passed except {@code leave-for-restart}, which skips in a one-run session.
     */
    private void demoChecks(ReactivePanel panel, ExampleBridge bridge, ExampleChecksBridge channel) throws Exception
    {
        final String tag = restartValue();
        if (RUN > 1)
        {
            check("demo-nothing-persisted", () -> {
                // Read before the page creates anything in this run.
                final List<String> owned = onEdt(() -> truth.ownedUids(ExamplePlugin.OWNER));
                expect(owned.isEmpty(), "map objects owned by " + ExamplePlugin.OWNER + " came back after the TAKX restart: " + owned);
                expect(!onEdt(() -> truth.hasGroupNamed(DEMO_GROUP)), "the group '" + DEMO_GROUP + "' came back after the TAKX restart");
                final String pref = onEdt(() -> truth.pluginPreference(ExamplePlugin.OWNER, DEMO_PREF_KEY));
                expect(("demo-" + tag).equals(pref), DEMO_PREF_KEY + " is " + pref + " after the restart, run 1 left demo-" + tag);
                return "after the TAKX restart TAKX holds no map object owned by " + ExamplePlugin.OWNER + " and no group '"
                        + DEMO_GROUP + "'; " + DEMO_PREF_KEY + " kept run 1's demo-" + tag;
            });
        }
        final List<PageCheckRun.Result> got = new ArrayList<>();
        final Exception[] error = new Exception[1];
        try
        {
            onEdt(() -> {
                truth.prepare();
                return null;
            });
            channel.shapeTruth = truth;
            channel.cotReader = truth::cotTrack;
            channel.demoReader = this::demoTruth;
            got.addAll(runPageChecks(SET_DEMO, panel, bridge, channel,
                    Map.of("sessionTag", tag, "run", String.valueOf(Math.max(RUN, 1)), "runs", String.valueOf(Math.max(RUNS, 1)))));
        } catch (Exception e)
        {
            error[0] = e;
        }
        recordPageChecks("demo:", got);
        check("demo-ran", () -> {
            if (error[0] != null) throw error[0];
            expect(!got.isEmpty(), "the page reported no demo checks");
            final List<String> bad = got.stream()
                    .filter(c -> !"pass".equals(c.status()) && !(RUNS <= 1 && "leave-for-restart".equals(c.id()) && "skip".equals(c.status())))
                    .map(c -> c.id() + " " + c.status() + ": " + c.detail()).toList();
            expect(bad.isEmpty(), String.join("; ", bad));
            return "the page ran " + got.size() + " demo checks (" + TestPageVerdict.counts(got) + ") through its own buttons";
        });
    }

    /** {@link ExampleChecksBridge#demoTruth}'s reader. EDT. */
    private String demoTruth(String what, String arg)
    {
        return switch (what)
        {
            case "preference" -> String.valueOf(truth.pluginPreference(ExamplePlugin.OWNER, arg));
            case "visible" -> String.valueOf(truth.isVisible(arg));
            case "owned" -> jsonArray(truth.ownedUids(ExamplePlugin.OWNER));
            case "group" -> String.valueOf(truth.hasGroupNamed(arg));
            case "inbox" -> {
                final StringBuilder b = new StringBuilder("[");
                for (dev.atakreactive.takx.runtime.HostEvent e : ExamplePlugin.demoInbox)
                {
                    if (b.length() > 1) b.append(',');
                    b.append("{\"from\":").append(str(e.from())).append(",\"panel\":").append(e.panel() == null ? "null" : str(e.panel()))
                            .append(",\"payload\":").append(e.payloadJson()).append('}');
                }
                yield b.append(']').toString();
            }
            default -> "null";
        };
    }

    private static String jsonArray(List<String> l)
    {
        final StringBuilder b = new StringBuilder("[");
        for (String v : l)
        {
            if (b.length() > 1) b.append(',');
            b.append(str(v));
        }
        return b.append(']').toString();
    }

    /**
     * {@code setGroupVisible} in TAKX (#47 review round 1): in {@code Friendly}, hiding changes only the plugin's own
     * marker, never one the plugin doesn't own, and showing brings it back. Visibility is read through
     * {@link TakxTruth}, never the bridge.
     */
    private void mapGroupVisibilityCheck(ExampleBridge bridge)
    {
        check("map-group-visibility", () -> {
            final String foreign = "takx-reactive-foreign-" + System.nanoTime();
            final String[] mine = new String[1];
            try
            {
                expect(onEdt(() -> truth.addForeignMarker(foreign, 38.91, -77.04)), "TAKX didn't create the foreign marker");
                mine[0] = onFx(() -> bridge.addMarker("{\"lat\":38.92,\"lng\":-77.04,\"type\":\"a-f-G\",\"title\":\"Group visibility\"}"));
                expect(!"null".equals(mine[0]), "addMarker returned null");
                waitFor("both markers in TAKX's Friendly group", () -> onEdt(() -> "Friendly".equals(truth.explorerGroupOf(mine[0]))
                        && "Friendly".equals(truth.explorerGroupOf(foreign))) ? true : null, 10_000);
                expect("true".equals(onFx(() -> bridge.setGroupVisible("Friendly", "false"))), "setGroupVisible(false) returned false");
                waitFor("the plugin's marker hidden", () -> Boolean.FALSE.equals(onEdt(() -> truth.isVisible(mine[0]))) ? true : null, 10_000);
                expect(Boolean.TRUE.equals(onEdt(() -> truth.isVisible(foreign))), "the foreign marker was hidden too");
                expect("true".equals(onFx(() -> bridge.setGroupVisible("Friendly", "true"))), "setGroupVisible(true) returned false");
                waitFor("the plugin's marker shown", () -> Boolean.TRUE.equals(onEdt(() -> truth.isVisible(mine[0]))) ? true : null, 10_000);
                return "Friendly: " + mine[0] + " hidden and shown again, " + foreign + " (not the plugin's) stayed visible";
            } finally
            {
                if (mine[0] != null && !"null".equals(mine[0])) onFx(() -> bridge.removeMarker(mine[0]));
                onEdt(() -> {
                    truth.deleteMapObject(foreign);
                    return null;
                });
            }
        });
    }

    private static Set<String> methodsOf(Object o)
    {
        final Set<String> out = new HashSet<>();
        for (java.lang.reflect.Method m : o.getClass().getMethods()) out.add(m.getName());
        return out;
    }

    /**
     * Test page checks that may pass against {@link StubFeatureBridge}: the required ones (no Phase 3 method), the
     * write-acceptance checks (a call returned true/a uid), and those that only show a method exists or that the SDK
     * kept its own bookkeeping. Every other check must fail or skip there.
     */
    static final List<String> STUB_MAY_PASS;

    static
    {
        final List<String> l = new ArrayList<>(TEST_PAGE_REQUIRED_PASSES);
        l.addAll(List.of("close-dropdown-available", "get-managed-uids", "preferences-start-clean", "add-marker",
                "update-marker", "remove-marker", "add-shape", "update-shape", "remove-shape", "add-circle", "remove-circle",
                "add-ellipse", "remove-ellipse", "add-rectangle", "remove-rectangle", "send-cot-internal", "set-preference",
                "remove-preference"));
        // The theme comes from the runtime (user style sheet and injection), not from window._takx (#52): a stub
        // bridge gets it too. These checks still compare against TakxTruth's own UIManager reading.
        // ui-scale (#155) checks the runtime's zoom, which a stub bridge doesn't change.
        l.addAll(List.of("theme-tokens", "theme-used-by-page", "ui-scale"));
        STUB_MAY_PASS = List.copyOf(l);
    }

    /**
     * Runs the Test page on a second panel whose bridge is {@link StubFeatureBridge} and requires every check outside
     * {@link #STUB_MAY_PASS} to fail or skip. Its results are not recorded as checks of their own (they are meant to
     * fail).
     */
    private void stubBridgeCheck()
    {
        check("test-page-stub-bridge", () -> {
            final StubFeatureBridge sb = new StubFeatureBridge(plugin.programEnvironment());
            // Its typed-preference writer writes the main plugin's store, which the stub panel (its own owner, so its
            // own store) doesn't listen to: the typed checks see no event against the stub.
            final ExampleChecksBridge sc = new ExampleChecksBridge();
            sc.selfMover = truth::moveSelf; // the stub must fail selfLocationChanged on a real move, not on a refusal
            sc.scaleReader = truth::metresPerPixel; // and pan-to-zoom on TAKX's real scale
            sc.shapeTruth = truth; // and the shape checks on TAKX's real shapes
            sc.cotReader = truth::cotTrack; // and the CoT checks on real CoT arriving and TAKX's real map
            sc.cotInjector = cotInjection;
            final ReactivePanel other = onEdt(() -> ReactivePanel.builder(ExamplePlugin.OWNER + "-stub-bridge",
                    ExamplePlugin.class).bridge(sb).addBridge(ExampleChecksBridge.NAME, sc).build());
            try
            {
                waitFor("the stub panel's page", () -> sb.ready.isEmpty() ? null : true, PAGE_DEADLINE_MS);
                final List<PageCheckRun.Result> got = runPageChecks(SET_TEST_PAGE, other, sb, sc);
                final List<String> bad = TestPageVerdict.stubProblems(got, STUB_MAY_PASS);
                expect(bad.isEmpty(), "against a do-nothing bridge: " + String.join("; ", bad));
                final long notPass = got.stream().filter(c -> !"pass".equals(c.status())).count();
                return "against a do-nothing bridge with plausible constants (" + TestPageVerdict.counts(got) + "): all "
                        + notPass + " checks outside the allowlist failed or skipped; none skipped for a missing method";
            } finally
            {
                onEdt(() -> {
                    other.destroy();
                    return null;
                });
            }
        });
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
                        waitFor("window.open's result", () -> bridge.events.stream().skip(events)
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
            add(new Check("hardening-setup", "fail", "could not open the outside socket: " + e, 0));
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
            // Bounded: TAKX's stop() and start() wait for its EDT, and a check must never hang the runner (#41).
            ThreadDumps.runWithin("IImmutableAppInstance.stop()", () -> {
                app.stop();
                return null;
            }, APP_CALL_DEADLINE_MS);
            waitFor("the panel to be removed", () -> ExamplePlugin.currentPanel == null ? true : null, 15_000);
            ThreadDumps.runWithin("IImmutableAppInstance.start()", () -> {
                app.start();
                return null;
            }, APP_CALL_DEADLINE_MS);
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

    static final int RUN = envInt("TAKX_REACTIVE_RUN");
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
     * flushes localStorage on a ~1 s timer and nothing flushes it at exit (#6),
     * so without this wait the session could stop TAKX before the value is saved.
     */
    private void prepareTakxRestart()
    {
        check("takx-restart-prepared", () -> {
            final ReactivePanel panel = waitForPanel();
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
        check("preference-saved-for-takx-restart", () -> {
            final ExampleBridge bridge = ExamplePlugin.currentBridge;
            final String value = restartValue();
            expect("true".equals(bridge.setPreference(PREF_RESTART_KEY, value)), "setPreference returned false");
            expect(value.equals(bridge.getPreference(PREF_RESTART_KEY)), "the value didn't read back");
            // The bridge saves TAKX's user preferences a second after a write; TAKX also saves them at exit.
            final Path file = plugin.programEnvironment().getInstanceUserPreferencesFile().toPath();
            waitFor("TAKX's user preferences file " + file + " to hold " + value,
                    () -> Files.isRegularFile(file) && Files.readString(file, StandardCharsets.UTF_8).contains(value) ? true : null,
                    10_000);
            return PREF_RESTART_KEY + "=" + value + " saved in " + file;
        });
        check("shape-archived-for-takx-restart", () -> {
            // #48, BHV-GE-10 / BHV-TX-11: an archived shape survives the TAKX restart with its owner tag and the
            // plugin acts on it again; a non-archived one doesn't come back.
            final ExampleBridge bridge = ExamplePlugin.currentBridge;
            final String kept = restartShapeUid();
            final String temp = kept + "-temp";
            final String circle = "{\"center\":{\"lat\":38.8977,\"lng\":-77.0365},\"radius\":321,\"title\":\"before\",";
            expect(kept.equals(bridge.addCircle(circle + "\"uid\":\"" + kept + "\"}")), "addCircle (archived) refused");
            expect(temp.equals(bridge.addCircle(circle + "\"archive\":false,\"uid\":\"" + temp + "\"}")), "addCircle (not archived) refused");
            expect("true".equals(bridge.updateShape(kept, "{\"title\":\"" + RESTART_SHAPE_TITLE + "\"}")), "updateShape returned false");
            final String t = waitFor("TAKX to hold " + kept + " with the updated title and the owner tag", () -> {
                final String v = onEdt(() -> truth.shape(kept));
                return v.contains("\"owner\":\"" + ExamplePlugin.OWNER + "\"") && v.contains("\"title\":\"" + RESTART_SHAPE_TITLE + "\"") ? v : null;
            }, 10_000);
            expect(!"null".equals(onEdt(() -> truth.shape(temp))), "the non-archived circle isn't on the map");
            return kept + " (archived) and " + temp + " (not archived) created; TAKX: " + t;
        });
        check("map-group-saved-for-takx-restart", () -> {
            final ExampleBridge bridge = ExamplePlugin.currentBridge;
            final String name = restartGroup();
            expect("true".equals(onFx(() -> bridge.createMapGroup(name, ""))), "createMapGroup returned false");
            waitFor("group " + name + " in getMapGroups", () -> onFx(bridge::getMapGroups).contains(Json.quote(name)) ? true : null,
                    10_000);
            return name + " created by the plugin (#47); destroy() removes it when TAKX stops";
        });
    }

    /** The title {@code shape-archived-for-takx-restart} gives its archived circle after creating it (#48). */
    static final String RESTART_SHAPE_TITLE = "takx-reactive restart circle";

    /** Session-specific uid of that circle. */
    private static String restartShapeUid() throws Exception
    {
        return "takx-reactive-restart-shape-" + restartValue();
    }

    /** A map group the plugin creates in run 1, which must not outlive the TAKX restart (#47, BHV-TX-10/11). */
    private static String restartGroup() throws Exception
    {
        return "takx-reactive-restart-" + restartValue();
    }

    /** Runs {@code c} on the JavaFX thread, where WebKit calls the bridge, and waits for it. */
    private <T> T onFx(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        waitForPanel().runOnFxLater(task);
        return task.get(15, TimeUnit.SECONDS);
    }

    /** A preference the bridge writes in run 1 and reads after the TAKX restart (#50); not a Test page key. */
    static final String PREF_RESTART_KEY = "takx-reactive.takx-restart";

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
            panel = waitForPanel();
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
        check("preference-survived-takx-restart", () -> {
            final String value = restartValue();
            final String read = bridge.getPreference(PREF_RESTART_KEY);
            expect(value.equals(read), "after the TAKX restart getPreference read " + read + ", expected " + value);
            expect("true".equals(bridge.removePreference(PREF_RESTART_KEY)), "removePreference returned false");
            expect("null".equals(bridge.getPreference(PREF_RESTART_KEY)), "still there after removePreference");
            return PREF_RESTART_KEY + "=" + value + " read back after the TAKX restart, then removed";
        });
        check("shape-archived-survived-takx-restart", () -> {
            final String kept = restartShapeUid();
            final String temp = kept + "-temp";
            final String t = waitFor("TAKX to reload " + kept, () -> {
                final String v = onEdt(() -> truth.shape(kept));
                return "null".equals(v) ? null : v;
            }, 15_000);
            expect(t.contains("\"owner\":\"" + ExamplePlugin.OWNER + "\""), "the owner tag didn't survive: " + t);
            expect(t.contains("\"title\":\"" + RESTART_SHAPE_TITLE + "\""), "the update before the restart was lost: " + t);
            expect(t.contains("\"radius\":321.0"), "radius: " + t);
            expect("null".equals(onEdt(() -> truth.shape(temp))), "the non-archived circle came back: " + temp);
            final String listed = bridge.getPluginShapes();
            expect(listed.contains("\"uid\":\"" + kept + "\""), "getPluginShapes doesn't list it: " + listed);
            expect("true".equals(bridge.updateShape(kept, "{\"radius\":222}")), "updateShape returned false");
            waitFor("TAKX's radius 222", () -> onEdt(() -> truth.shape(kept)).contains("\"radius\":222.0") ? true : null, 5_000);
            expect("true".equals(bridge.removeShape(kept)), "removeShape returned false");
            waitFor(kept + " to leave the map", () -> "null".equals(onEdt(() -> truth.shape(kept))) ? true : null, 5_000);
            return kept + " reloaded with its owner tag and title, listed, updated and removed; " + temp + " gone";
        });
        check("map-group-gone-after-takx-restart", () -> {
            // Run 1's panel was destroyed when TAKX stopped, which removed its group (BHV-TX-10). TAKX saves its
            // Explorer before that, so the group must not have been saved, or it would be back here with no owner.
            final String name = restartGroup();
            final String q = Json.quote(name);
            expect(!onFx(bridge::getMapGroups).contains(q), name + " came back after the TAKX restart");
            expect("true".equals(onFx(() -> bridge.createMapGroup(name, ""))), "createMapGroup refused the name");
            waitFor("group " + name + " in getMapGroups", () -> onFx(bridge::getMapGroups).contains(q) ? true : null, 10_000);
            expect("false".equals(onFx(() -> bridge.createMapGroup(name, ""))), "createMapGroup accepted a name the plugin owns");
            expect("true".equals(onFx(() -> bridge.removeMapGroup(name))), "removeMapGroup refused the plugin's own group");
            waitFor("group " + name + " gone", () -> onFx(bridge::getMapGroups).contains(q) ? null : true, 10_000);
            return name + " not back after the TAKX restart; created, owned and removed again";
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
        step(id);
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
        add(new Check(id, status, detail, ms));
        step("after " + id);
    }

    /** Records a check and rewrites the partial results file, so a later hang or crash loses nothing before it. */
    private void add(Check c)
    {
        checks.add(c);
        if (!written.get()) writeFile(RESULTS_ID + PARTIAL_SUFFIX, render(checks, true));
    }

    /** Names what the check thread does next, for the watchdog. */
    private void step(String what)
    {
        step = what;
        stepSince = System.nanoTime();
    }

    // --- watchdog (#41)

    /** The partial results file: every check so far, rewritten after each one; removed when the results are written. */
    static final String PARTIAL_SUFFIX = ".json.partial";
    /** The longest a single step may run before the watchdog writes the results without it. */
    static final long STEP_LIMIT_MS = envLong("TAKX_REACTIVE_STEP_LIMIT_MS", 300_000);
    /** The watchdog writes the results this long before the session's cap at the latest. */
    static final long DEADLINE_MARGIN_MS = envLong("TAKX_REACTIVE_DEADLINE_MARGIN_MS", 45_000);
    /** How long IImmutableAppInstance.stop()/start() may take. */
    static final long APP_CALL_DEADLINE_MS = 20_000;

    /**
     * Watchdog thread: if the check thread is stuck in one step for {@link #STEP_LIMIT_MS}, or the session's cap
     * ({@code TAKX_SESSION_DEADLINE}, epoch seconds) is less than {@link #DEADLINE_MARGIN_MS} away, it writes the
     * results file with every check so far plus a failing {@code checks-ran} naming the stuck step and where the
     * EDT, the JavaFX thread and the check thread are, saves a thread dump, and asks the session script for one
     * too. A hang then shows as a failed check with a reason instead of missing results. Never touches the EDT or
     * the JavaFX thread.
     */
    private void watch()
    {
        final long deadlineMs = envLong("TAKX_SESSION_DEADLINE", 0) * 1000;
        while (!finished && !written.get())
        {
            final long stuckMs = (System.nanoTime() - stepSince) / 1_000_000;
            final boolean nearCap = deadlineMs > 0 && System.currentTimeMillis() > deadlineMs - DEADLINE_MARGIN_MS;
            if (stuckMs > STEP_LIMIT_MS || nearCap)
            {
                fire(step, stuckMs, nearCap ? "the session's cap is less than " + DEADLINE_MARGIN_MS / 1000 + " s away"
                        : "the step limit is " + STEP_LIMIT_MS / 1000 + " s");
                return;
            }
            try
            {
                Thread.sleep(500);
            } catch (InterruptedException e)
            {
                return;
            }
        }
    }

    private void fire(String stuckStep, long stuckMs, String why)
    {
        final String dump = ThreadDumps.write(dumpDir(), "example-run" + Math.max(RUN, 1), "example check '" + stuckStep
                + "' stuck for " + stuckMs / 1000 + " s");
        ExamplePlugin.log.warn("{} example check '{}' stuck for {} s ({}); writing results without it. Thread dump: {}",
                ThreadDumps.SESSION_DUMP_MARKER, stuckStep, stuckMs / 1000, why, dump);
        final Thread t = checkThread;
        add(new Check("checks-ran", "fail", "watchdog: '" + stuckStep + "' still running after " + stuckMs / 1000
                + " s (" + why + "); results written without the rest. " + ThreadDumps.summary(t) + "; thread dump: "
                + dump, stuckMs));
        write("watchdog");
    }

    private Path dumpDir()
    {
        final String s = System.getenv("TAKX_SESSION_DIR");
        return s != null && !s.isEmpty() ? Path.of(s) : dir;
    }

    static void expect(boolean ok, String failure)
    {
        if (!ok) throw new AssertionError(failure);
    }

    /**
     * Waits for the docked panel ({@link #PAGE_DEADLINE_MS}). If it never comes, the failure says where the EDT and the
     * JavaFX thread are, and a thread dump is saved and asked of the session script while TAKX still runs (#41).
     */
    ReactivePanel waitForPanel() throws Exception
    {
        try
        {
            return waitFor("the panel", () -> ExamplePlugin.currentPanel, PAGE_DEADLINE_MS);
        } catch (AssertionError e)
        {
            final String dump = ThreadDumps.write(dumpDir(), "example-run" + Math.max(RUN, 1) + "-no-panel",
                    "the panel did not dock within " + PAGE_DEADLINE_MS + " ms");
            ExamplePlugin.log.warn("{} the example panel did not dock within {} ms; thread dump: {}",
                    ThreadDumps.SESSION_DUMP_MARKER, PAGE_DEADLINE_MS, dump);
            throw new AssertionError(e.getMessage() + "; " + ThreadDumps.summary(null) + "; thread dump: " + dump);
        }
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

    /**
     * TAKX flies its camera at startup, so the map centre {@link TakxTruth} reads must have stopped moving before the
     * page compares getMapCenter with it (#45, seen in TAKX: the truth was read mid-flight). Waits until TAKX's centre
     * has held still for 1 s, at most 20 s; then the check itself reports any difference.
     */
    private void waitForStillCamera() throws Exception
    {
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        String last = null;
        long since = System.nanoTime();
        while (System.nanoTime() < end)
        {
            final String c = onEdt(truth::read).get("mapCenter");
            if (c == null) return;
            if (!c.equals(last))
            {
                last = c;
                since = System.nanoTime();
            } else if (System.nanoTime() - since >= TimeUnit.SECONDS.toNanos(1))
            {
                return;
            }
            Thread.sleep(200);
        }
        ExamplePlugin.log.warn("[example] TAKX's map centre was still moving after 20 s: {}", last);
    }

    /**
     * A TAKX service from CDI for {@link TakxTruth}, or null (logged) if TAKX has none: the truth's key is then
     * missing and its checks fail with "Java sent no expected ...". Not through the bridge (#32 3a).
     */
    static <T> T takxService(Class<T> type)
    {
        try
        {
            final jakarta.enterprise.inject.Instance<T> i = jakarta.enterprise.inject.spi.CDI.current().select(type);
            if (i.isResolvable()) return i.get();
            ExamplePlugin.log.warn("[example] TAKX has no {} for the Test page's ground truth", type.getName());
        } catch (RuntimeException | LinkageError e)
        {
            ExamplePlugin.log.warn("[example] looking up {} for the Test page's ground truth failed", type.getName(), e);
        }
        return null;
    }

    static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(10, TimeUnit.SECONDS);
    }

    /**
     * Writes the results file once: by the check thread when it finishes ({@code by} null), or by the watchdog. The
     * other one then writes nothing.
     */
    private void write(String by)
    {
        if (!written.compareAndSet(false, true))
        {
            ExamplePlugin.log.warn("[example] results were already written by the watchdog; the check thread finished "
                    + "later with {} checks", checks.size());
            return;
        }
        if (writeFile(RESULTS_ID + ".json", render(checks, false)))
        {
            ExamplePlugin.log.info("[example] results written to {}{}", dir.resolve(RESULTS_ID + ".json"),
                    by == null ? "" : " (by the " + by + ")");
            try
            {
                Files.deleteIfExists(dir.resolve(RESULTS_ID + PARTIAL_SUFFIX));
            } catch (IOException e)
            {
                ExamplePlugin.log.warn("[example] could not remove the partial results file", e);
            }
        }
    }

    private String render(List<Check> list, boolean partial)
    {
        final StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"plugin\": ").append(str(RESULTS_ID))
                .append(",\n  \"version\": ").append(str(ExampleBuildInfo.VERSION))
                .append(",\n  \"runtimeVersion\": ").append(str(ReactiveRuntime.version()))
                .append(",\n  \"takxVersion\": ").append(str(plugin.takxVersion()))
                .append(",\n  \"checkSet\": ").append(str(set))
                .append(",\n  \"startedAt\": ").append(str(startedAt))
                .append(partial ? ",\n  \"partial\": true" : "")
                .append(",\n  \"finishedAt\": ").append(str(Instant.now().toString()))
                .append(",\n  \"checks\": [");
        final List<Check> snapshot = List.copyOf(list);
        for (int i = 0; i < snapshot.size(); i++)
        {
            final Check c = snapshot.get(i);
            sb.append(i == 0 ? "\n" : ",\n").append("    { \"id\": ").append(str(c.id()))
                    .append(", \"status\": ").append(str(c.status()))
                    .append(", \"detail\": ").append(str(c.detail()))
                    .append(", \"ms\": ").append(c.ms()).append(" }");
        }
        sb.append("\n  ]\n}\n");
        return sb.toString();
    }

    /** Writes {@code name} in the results dir through a temp file and a rename, so it is never read half-written. */
    private synchronized boolean writeFile(String name, String content)
    {
        try
        {
            ResultsFile.write(dir, "." + RESULTS_ID, name, content);
            return true;
        } catch (IOException e)
        {
            ExamplePlugin.log.error("[example] could not write {}", name, e);
            return false;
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
