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
 * {@code lifecycle} skips the single restart; {@code popout} only runs the pop-out diagnosis; {@code bridges} only
 * runs the custom bridge checks ({@link BridgeChecks}, #10; also part of {@code all}). #11 extends this into
 * the Phase 1 set.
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
            if ("bridges".equals(set))
            {
                waitFor("the panel", () -> ExamplePlugin.currentPanel, PAGE_DEADLINE_MS);
                new BridgeChecks(this, plugin).run();
            } else if ("popout".equals(set))
            {
                // Pop-out diagnosis only (#8): docs/decisions/8-popout-snap-back.md.
                waitFor("the panel", () -> ExamplePlugin.currentPanel, PAGE_DEADLINE_MS);
                new LifecycleChecks(this, plugin).popoutDiagnosis();
            } else if (RUN > 1)
            {
                afterTakxRestart();
            } else
            {
                firstStart();
                if (!"no-restart".equals(set) && !"lifecycle".equals(set)) restart();
                if (!"no-restart".equals(set)) new LifecycleChecks(this, plugin).run();
                if (RUNS > 1) prepareTakxRestart();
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
        handshakeChecks(p[0], b[0]);
        check("emit-round-trip", () -> {
            final long t0 = System.nanoTime();
            final String marker = "{\"t\":" + t0 + "}";
            b[0].emit("echo", marker); // TakxBridge.emit -> window.__atakBridge -> the SDK's on('echo') listener
            waitFor("the echo event back from the page", () -> b[0].events.contains("echo " + marker) ? true : null,
                    10_000);
            return "Java emit -> SDK listener -> Java bridge in " + (System.nanoTime() - t0) / 1000 + " us";
        });
        storageChecks(p[0], b[0]);
        hardeningChecks(p[0], b[0]);
        check("console-routed", () -> {
            waitFor("console lines tagged " + ExamplePlugin.OWNER, () -> p[0].consoleLines() > 0 ? true : null, 10_000);
            return p[0].consoleLines() + " console line(s) routed to " + ExamplePlugin.OWNER;
        });
        new BridgeChecks(this, plugin).run();
    }

    /** The version handshake and event subscriptions (#9), from what the page reported on takxready. */
    private void handshakeChecks(ReactivePanel panel, ExampleBridge bridge)
    {
        final String expected = ExampleBuildInfo.TAKX_REACTIVE_VERSION; // version.txt, stamped by example/build.gradle
        check("bridge-version-handshake", () -> {
            final String json = bridge.ready.isEmpty() ? "" : bridge.ready.get(0);
            expect(bridge.getBridgeVersion().equals(expected), "bridge reports " + bridge.getBridgeVersion()
                    + ", version.txt is " + expected);
            expect(json.contains("\"bridge\":\"" + expected + "\""), "page's getBridgeVersion(): " + json);
            expect(json.contains("\"sdk\":\"" + expected + "\""), "page's SDK_VERSION: " + json);
            expect(json.contains("\"runtime\":\"" + ReactiveRuntime.version() + "\""), "page's runtime version: " + json);
            final String takx = plugin.takxVersion();
            expect(takx != null && json.contains("\"takx\":\"" + takx + "\""), "page's TAKX version (TAKX: " + takx + "): " + json);
            expect(json.contains("\"native\":true") && json.contains("\"mismatch\":null"), "page saw a mismatch: " + json);
            final RuntimeCompatibility.Result r = panel.compatibility();
            expect(r.status() == RuntimeCompatibility.Status.COMPATIBLE, "runtime check: " + r);
            final String v = json.replaceAll(".*\"versions\":(\\{[^}]*}).*", "$1");
            return "version.txt " + expected + "; page reports " + v + "; runtime check " + r.status();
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
