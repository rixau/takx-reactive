package dev.atakreactive.takx.example;

import dev.atakreactive.takx.runtime.ReactivePanel;
import dev.atakreactive.takx.runtime.ReactiveRuntime;
import gov.takx.api.plugin.app.IImmutableAppInstance;

import javax.swing.SwingUtilities;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
 * Check set {@code all} (default) also stops and starts this plugin once through {@code IAppPluginManager}'s app
 * instance to show the FX runtime survives an app plugin's stop/start, then runs {@link LifecycleChecks} (#8).
 * {@code lifecycle} skips the single restart; {@code popout} only runs the pop-out diagnosis. #11 extends this into
 * the Phase 1 set.
 */
final class HeadlessChecks
{
    static final String RESULTS_ID = ExamplePlugin.OWNER;
    private static final AtomicBoolean started = new AtomicBoolean();
    static final long PAGE_DEADLINE_MS = 30_000;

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

    /** Starts the checks once per JVM, if a session asked for them. */
    static void startOnce(ExamplePlugin plugin)
    {
        final String dir = System.getenv("TAKX_REACTIVE_RESULTS_DIR");
        if (dir == null || dir.isEmpty()) return; // interactive run
        if (!started.compareAndSet(false, true)) return; // a later start() of the same JVM (the restart check)
        final String set = System.getenv().getOrDefault("TAKX_REACTIVE_CHECKS", "all");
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
            if ("popout".equals(set))
            {
                // Pop-out diagnosis only (#8): docs/decisions/8-popout-snap-back.md.
                waitFor("the panel", () -> ExamplePlugin.currentPanel, PAGE_DEADLINE_MS);
                new LifecycleChecks(this, plugin).popoutDiagnosis();
            } else
            {
                firstStart();
                if (!"no-restart".equals(set) && !"lifecycle".equals(set)) restart();
                if (!"no-restart".equals(set)) new LifecycleChecks(this, plugin).run();
            }
        } catch (Throwable e)
        {
            checks.add(new Check("checks-ran", "fail", "check runner failed: " + e, 0));
        }
        write(startedAt);
    }

    private void firstStart()
    {
        final ReactivePanel[] p = new ReactivePanel[1];
        final ExampleBridge[] b = new ExampleBridge[1];
        check("runtime-initialised-once", () -> {
            p[0] = waitFor("the panel", () -> ExamplePlugin.currentPanel, PAGE_DEADLINE_MS);
            b[0] = ExamplePlugin.currentBridge;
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
        check("emit-round-trip", () -> {
            final long t0 = System.nanoTime();
            final String marker = "{\"t\":" + t0 + "}";
            p[0].emit("echo", marker);
            waitFor("the echo event back from the page", () -> b[0].events.contains("echo " + marker) ? true : null,
                    10_000);
            return "Java emit -> page -> Java bridge in " + (System.nanoTime() - t0) / 1000 + " us";
        });
        storageChecks(p[0], b[0]);
        check("console-routed", () -> {
            waitFor("console lines tagged " + ExamplePlugin.OWNER, () -> p[0].consoleLines() > 0 ? true : null, 10_000);
            return p[0].consoleLines() + " console line(s) routed to " + ExamplePlugin.OWNER;
        });
    }

    static final String STORAGE_KEY = "takx-reactive-check";
    private final String storageValue = "v-" + System.nanoTime();
    private String firstOrigin;

    /** Asks the page to set or get a localStorage key; returns the page's reply {"key":..,"value":..}. */
    private static String storage(ReactivePanel panel, ExampleBridge bridge, String op, String value) throws Exception
    {
        final int before = bridge.events.size();
        panel.emit(op, "{\"key\":\"" + STORAGE_KEY + "\"" + (value == null ? "" : ",\"value\":\"" + value + "\"") + "}");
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
        firstOrigin = panel.pageUrl();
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
            final ExampleBridge ob = new ExampleBridge();
            final ReactivePanel other = onEdt(() -> ReactivePanel.builder(otherId, ExamplePlugin.class).bridge(ob).build());
            try
            {
                waitFor("the second plugin's page", () -> ob.ready.isEmpty() ? null : true, PAGE_DEADLINE_MS);
                final String reply = storage(other, ob, "storage-get", null);
                expect(reply.contains("\"value\":null"), "second plugin read " + reply);
                expect(!other.pageUrl().equals(panel.pageUrl()), "same origin " + other.pageUrl());
                expect(!other.webViewDataDirectory().equals(panel.webViewDataDirectory()), "same data dir");
                return otherId + " on " + other.pageUrl() + " sees no " + STORAGE_KEY + " (" + other.webViewDataDirectory() + ")";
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
            expect(panel.pageUrl().matches("http://127\\.0\\.0\\.1:\\d+/"), "page url " + panel.pageUrl());
            expect(json.contains("\"href\":\"" + panel.pageUrl()), "page reported " + json);
            return panel.pageUrl();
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
            expect(panel.pageUrl().equals(panel.bridgeLocation()), "bridge at " + panel.bridgeLocation());
            return "window._takx injected " + panel.injections() + "x and takxready dispatched; the page called the bridge";
        });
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
            expect(panel.pageUrl().equals(firstOrigin), firstOrigin + " -> " + panel.pageUrl());
            return panel.pageUrl();
        });
        check("localstorage-survived-restart", () -> {
            final String reply = storage(panel, bridge, "storage-get", null);
            expect(reply.contains(storageValue), "after stop/start the page read " + reply);
            return STORAGE_KEY + "=" + storageValue + " still there";
        });
        check("no-shared-webview-store", () -> {
            final java.io.File[] files = new java.io.File(System.getProperty("user.home"), ".java/webview/localstorage")
                    .listFiles();
            final String port = firstOrigin.replaceAll(".*:(\\d+)/$", "$1");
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
