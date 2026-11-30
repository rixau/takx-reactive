package dev.atakreactive.takx.runtime;

import javafx.application.Platform;
import javafx.concurrent.Worker;
import javafx.scene.web.WebEngine;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * <b>Dev builds only</b> (#77, docs/decisions/77-dev-server-reconnect.md): a panel whose dev server
 * ({@link DevMode}) doesn't answer shows a small waiting page instead of WebKit's load error, and moves to the dev
 * server once it answers.
 * <ul>
 *   <li><b>The page.</b> Served by the plugin's own asset server under its session token
 *   ({@code /<token>/__takx-reactive/dev-wait/?p=<id>}), so it gets the same CSP as every asset response: no inline
 *   script; its retry loop is the served file {@code wait.js}. Its files are resources of the dev build only
 *   ({@code runtime/src/devOnly/resources}); a release jar doesn't contain them, and {@link AssetServer} only routes
 *   here when {@code RuntimeBuildInfo.RELEASE} is false.</li>
 *   <li><b>When.</b> Whenever a top-level load fails while the panel is on its dev server: the first load (the dev
 *   server isn't up yet) or a reload after a restart (the HMR shim reloads, and the server is gone again).</li>
 *   <li><b>Retry policy.</b> {@code wait.js} asks {@code status}, a same-origin route (the CSP allows no fetch to the
 *   dev server). The runtime probes the dev URL from the asset server's thread and answers {@code up} (any HTTP status
 *   below 500), {@code down} or {@code paused}, with the delay before the next try: {@link #BACKOFF_MS}, 1 s, 2 s,
 *   4 s, then 5 s for as long as the server is down. The script never stops: a failed fetch retries after the cap,
 *   and after it navigates it keeps going in case the navigation didn't happen. The backoff restarts only when a dev
 *   page loads, so a server that answers the probe but fails the load can't make a tight loop.</li>
 *   <li><b>Navigation lock.</b> The panel stays locked to its dev server's origin. {@link #exception} adds exactly two
 *   moves: the runtime's own load of this waiting page, and from the waiting page to exactly the configured dev
 *   URL. The waiting page never gets the bridge (it is on another origin).</li>
 *   <li><b>Lifecycle.</b> While the panel is paused (8-panel-lifecycle.md) the status route doesn't probe and says
 *   {@code paused}. On resume the runtime re-arms: the backoff restarts and the waiting page is loaded again, which
 *   checks at once.</li>
 * </ul>
 * Threading: the status route runs on the asset server's threads, {@link #setPaused} on the EDT (a volatile write
 * and at most one {@code runLater}), everything that touches the WebEngine on the JavaFX thread.
 */
final class DevServerWait
{
    /** The route under the session token. */
    static final String PATH = "/__takx-reactive/dev-wait/";
    /** Where the page's files are, next to this class, in the dev build only. */
    static final String RESOURCES = "devwait/";
    /** Delay before the n-th retry; the last value repeats for as long as the server is down. */
    static final int[] BACKOFF_MS = {1000, 2000, 4000, 5000};
    static final int CAP_MS = BACKOFF_MS[BACKOFF_MS.length - 1];
    /** How often a paused panel's waiting page asks (it doesn't probe while paused). Tests raise it. */
    static volatile int pausedRetryMs = CAP_MS;
    private static final int PROBE_CONNECT_MS = 1000;
    private static final int PROBE_READ_MS = 2000;

    private static final Map<String, DevServerWait> live = new ConcurrentHashMap<>();
    private static final SecureRandom random = new SecureRandom();
    private static final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        final Thread t = new Thread(r, "takx-reactive-dev-wait");
        t.setDaemon(true);
        return t;
    });

    private final String owner;
    private final String devUrl;
    private final String waitUrl;
    private final String id;
    private final AssetServer server;
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicInteger shown = new AtomicInteger();
    private final AtomicInteger probes = new AtomicInteger();
    private final AtomicInteger rearms = new AtomicInteger();
    private volatile long notBefore;
    private volatile boolean paused;
    private volatile boolean destroyed;
    private volatile boolean outageLogged;
    /** Mirror of {@link #waitPageUp} for other threads (tests). */
    private volatile boolean waiting;
    // JavaFX thread only (eng is dropped on close(), so a destroyed panel that is still referenced can't keep its
    // WebView: 8-panel-lifecycle.md).
    private volatile WebEngine eng;
    private boolean waitPageUp;
    private boolean loadingWaitPage;

    private DevServerWait(String owner, String devUrl, AssetServer server)
    {
        this.owner = owner;
        this.devUrl = devUrl;
        this.server = server;
        final byte[] b = new byte[16];
        random.nextBytes(b);
        this.id = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        this.waitUrl = server.indexUrl() + PATH.substring(1) + "?p=" + id;
    }

    /**
     * The waiting page for a panel on {@code devUrl}, served by {@code server}; null in a release build (always), with
     * no dev URL, or if this dev build lacks the page's files.
     */
    static DevServerWait create(String owner, String devUrl, AssetServer server)
    {
        if (RuntimeBuildInfo.RELEASE || devUrl == null) return null;
        if (resource("index.html") == null || resource("wait.js") == null)
        {
            ReactiveRuntime.log.error("[takx-reactive] {}: this dev build has no dev-server waiting page; a dev server "
                    + "that isn't up shows WebKit's load error", owner);
            return null;
        }
        final DevServerWait w = new DevServerWait(owner, devUrl, server);
        live.put(w.id, w);
        return w;
    }

    /** True if this build carries the waiting page's files (dev builds only). */
    static boolean pageAvailable()
    {
        return resource("index.html") != null;
    }

    private static byte[] resource(String name)
    {
        try (InputStream in = DevServerWait.class.getResourceAsStream(RESOURCES + name))
        {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e)
        {
            return null;
        }
    }

    /** The delay before retry {@code n} (0-based): 1 s, 2 s, 4 s, then 5 s. */
    static int backoff(int n)
    {
        return BACKOFF_MS[Math.max(0, Math.min(n, BACKOFF_MS.length - 1))];
    }

    String waitUrl()
    {
        return waitUrl;
    }

    String devUrl()
    {
        return devUrl;
    }

    /** Times the waiting page was put up. Any thread. */
    int shown()
    {
        return shown.get();
    }

    /** Probes of the dev server so far. Any thread. */
    int probes()
    {
        return probes.get();
    }

    /** Times a resume re-armed the retry. Any thread. */
    int rearms()
    {
        return rearms.get();
    }

    /** True while the runtime shows (or is loading) the waiting page. Any thread. */
    boolean waiting()
    {
        return waiting;
    }

    // ------------------------------------------------------------------------------------------------------------
    // The asset server's route (asset server threads).

    /** True if {@code path} (after the session token) is this route. */
    static boolean handles(String path)
    {
        return path.startsWith(PATH);
    }

    /**
     * Answers {@code GET /<token>/__takx-reactive/dev-wait/{,index.html,wait.js,status}?p=<id>} for {@code server}.
     * Only a waiting page created for this very server answers; anything else is 404. Never touches JavaFX.
     */
    static AssetRouter.Response route(AssetServer server, String method, String path, String rawQuery)
    {
        if (RuntimeBuildInfo.RELEASE) return AssetRouter.Response.text(404, "not found");
        if (!"GET".equals(method) && !"HEAD".equals(method)) return AssetRouter.Response.text(405, "method not allowed");
        final String file = path.substring(PATH.length());
        if (file.equals("wait.js"))
        {
            final byte[] js = resource("wait.js");
            return js == null ? AssetRouter.Response.text(404, "not found")
                    : new AssetRouter.Response(200, "text/javascript; charset=utf-8", js);
        }
        final DevServerWait w = live.get(param(rawQuery, "p"));
        if (w == null || w.server != server) return AssetRouter.Response.text(404, "not found");
        return switch (file)
        {
            case "", "index.html" -> w.page();
            case "status" -> w.status();
            default -> AssetRouter.Response.text(404, "not found");
        };
    }

    private AssetRouter.Response page()
    {
        final byte[] html = resource("index.html");
        if (html == null) return AssetRouter.Response.text(404, "not found");
        final String s = new String(html, StandardCharsets.UTF_8).replace("{{DEV_URL}}", escapeHtml(devUrl));
        return new AssetRouter.Response(200, "text/html; charset=utf-8", s.getBytes(StandardCharsets.UTF_8));
    }

    /** {@code {"state":"up|down|paused","url":...,"retryMs":n}}. Probes the dev server unless paused or too soon. */
    AssetRouter.Response status()
    {
        final String state;
        final long retryMs;
        final long wait = (notBefore - System.nanoTime()) / 1_000_000;
        if (destroyed)
        {
            state = "down";
            retryMs = CAP_MS;
        } else if (paused)
        {
            state = "paused";
            retryMs = pausedRetryMs;
        } else if (wait > 0)
        {
            state = "down";
            retryMs = wait;
        } else if (probe())
        {
            state = "up";
            retryMs = CAP_MS; // if the page is still here then, the navigation didn't happen: try again
            if (outageLogged)
            {
                outageLogged = false;
                ReactiveRuntime.log.info("[takx-reactive] {}: the dev server {} answers again; loading it", owner,
                        devUrl);
            }
        } else
        {
            state = "down";
            retryMs = backoff(attempts.getAndIncrement());
        }
        final String json = "{\"state\":\"" + state + "\",\"url\":" + Js.string(devUrl) + ",\"retryMs\":" + retryMs
                + "}";
        return new AssetRouter.Response(200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
    }

    /** True if the dev server answers HTTP (any status below 500). Asset server thread; at most ~3 s. */
    boolean probe()
    {
        probes.incrementAndGet();
        HttpURLConnection c = null;
        try
        {
            c = (HttpURLConnection) URI.create(devUrl).toURL().openConnection(Proxy.NO_PROXY);
            c.setConnectTimeout(PROBE_CONNECT_MS);
            c.setReadTimeout(PROBE_READ_MS);
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setRequestProperty("Accept", "text/html");
            final int code = c.getResponseCode();
            return code > 0 && code < 500;
        } catch (IOException | RuntimeException e)
        {
            return false;
        } finally
        {
            if (c != null) c.disconnect();
        }
    }

    private static String param(String rawQuery, String name)
    {
        if (rawQuery == null) return "";
        for (String kv : rawQuery.split("&"))
        {
            if (kv.startsWith(name + "=")) return kv.substring(name.length() + 1);
        }
        return "";
    }

    private static String escapeHtml(String s)
    {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    // ------------------------------------------------------------------------------------------------------------
    // The WebView side (JavaFX thread).

    /** FX thread, before the first load: shows the waiting page whenever a top-level load fails. */
    void attach(WebEngine engine)
    {
        requireFx();
        this.eng = engine;
        engine.getLoadWorker().stateProperty().addListener((obs, old, state) -> {
            if (state == Worker.State.FAILED) loadFailed();
            else if (state == Worker.State.SUCCEEDED) loaded();
        });
    }

    private void loaded()
    {
        final boolean wasWaitPage = loadingWaitPage;
        loadingWaitPage = false;
        final WebEngine e = eng;
        if (wasWaitPage || e == null || sameUrl(e.getLocation(), waitUrl)) return;
        // A page other than the waiting page loaded: the outage is over, the backoff starts again next time.
        attempts.set(0);
        notBefore = 0;
    }

    private void loadFailed()
    {
        if (destroyed || eng == null) return;
        if (loadingWaitPage)
        {
            // Can't happen while the asset server runs; never give up, but don't spin either.
            loadingWaitPage = false;
            ReactiveRuntime.log.error("[takx-reactive] {}: the dev-server waiting page failed to load; trying {} again "
                    + "in {} ms", owner, devUrl, CAP_MS);
            timer.schedule(() -> Platform.runLater(() -> {
                final WebEngine e = eng;
                if (!destroyed && e != null) e.load(devUrl);
            }), CAP_MS, TimeUnit.MILLISECONDS);
            return;
        }
        // Back off between a failed load and the next probe, so a server that answers the probe but fails the
        // load can't cause a tight loop. The first failure of an outage probes at once.
        final int n = attempts.getAndIncrement();
        notBefore = n == 0 ? 0 : System.nanoTime() + backoff(n - 1) * 1_000_000L;
        if (!outageLogged)
        {
            outageLogged = true;
            ReactiveRuntime.log.warn("[takx-reactive] {}: DEV BUILD: the dev server {} is not answering; showing the "
                    + "waiting page and retrying ({} ms, then up to every {} ms)", owner, devUrl, BACKOFF_MS[0], CAP_MS);
        }
        showWaitPage();
    }

    private void showWaitPage()
    {
        final WebEngine e = eng;
        if (e == null) return;
        waitPageUp = true;
        waiting = true;
        loadingWaitPage = true;
        shown.incrementAndGet();
        e.load(waitUrl);
    }

    /** FX thread: on resume, if the panel is waiting, restart the backoff and check at once (a fresh waiting page). */
    void rearm()
    {
        requireFx();
        if (destroyed || eng == null || !waitPageUp) return;
        rearms.incrementAndGet();
        attempts.set(0);
        notBefore = 0;
        ReactiveRuntime.log.info("[takx-reactive] {}: panel resumed while waiting for the dev server {}; checking now",
                owner, devUrl);
        showWaitPage();
    }

    /** EDT: the panel's lifecycle gate. A resume re-arms the retry on the JavaFX thread; never waits. */
    void setPaused(boolean nowPaused)
    {
        final boolean was = paused;
        paused = nowPaused;
        if (was && !nowPaused && !destroyed) Platform.runLater(this::rearm);
    }

    /** Tests without JavaFX: the paused flag alone, no re-arm. */
    void setPausedForTest(boolean nowPaused)
    {
        paused = nowPaused;
    }

    /** Any thread: the panel was destroyed. */
    void close()
    {
        destroyed = true;
        waiting = false;
        eng = null;
        live.remove(id);
    }

    /** FX thread, the lock's location listener: the WebView left the waiting page. */
    void locationChanged(String location)
    {
        if (location == null || location.isEmpty() || sameUrl(location, waitUrl)) return;
        waitPageUp = false;
        waiting = false;
    }

    /** FX thread: the lock's location guard lets the WebView be on the waiting page the runtime put up. */
    boolean guardAllows(String location)
    {
        return waitPageUp && sameUrl(location, waitUrl);
    }

    /** FX thread, from WebKit's policy client: {@link #exception} with the WebView's current location. */
    Boolean decide(NavigationPolicy.Action action, String target)
    {
        final WebEngine e = eng;
        return exception(action, target, e == null ? null : e.getLocation(), waitPageUp, waitUrl, devUrl);
    }

    /**
     * The navigation lock's dev-build exception, as a pure function. {@code null}: it doesn't apply, the panel's own
     * origin policy decides (the dev server's origin). Otherwise the decision:
     * <ul>
     *   <li>Only while the runtime has put the waiting page up ({@code waitPageUp}); never otherwise.</li>
     *   <li>A navigation to exactly {@code waitUrl}: allowed (the runtime's own load of it).</li>
     *   <li>From the waiting page ({@code current} is {@code waitUrl}): a navigation to exactly {@code devUrl} is
     *   allowed; every other navigation, form submit or new window is refused. A redirect (of the dev URL's load)
     *   is left to the origin policy.</li>
     * </ul>
     */
    static Boolean exception(NavigationPolicy.Action action, String target, String current, boolean waitPageUp,
                             String waitUrl, String devUrl)
    {
        if (!waitPageUp) return null;
        if (action == NavigationPolicy.Action.NAVIGATE && sameUrl(target, waitUrl)) return Boolean.TRUE;
        if (!sameUrl(current, waitUrl)) return null;
        if (action == NavigationPolicy.Action.REDIRECT) return null;
        return action == NavigationPolicy.Action.NAVIGATE && sameUrl(target, devUrl);
    }

    /** Same URL, ignoring the fragment and an empty vs {@code /} path; scheme and host case-insensitive. */
    static boolean sameUrl(String a, String b)
    {
        if (a == null || b == null) return false;
        final String na = normal(a);
        return na != null && na.equals(normal(b));
    }

    private static String normal(String url)
    {
        try
        {
            final URI u = new URI(url);
            if (u.getScheme() == null || u.getRawAuthority() == null || u.getRawUserInfo() != null) return null;
            final String path = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
            final String scheme = u.getScheme().toLowerCase(Locale.ROOT);
            int port = u.getPort();
            if (port < 0) port = scheme.equals("http") ? 80 : scheme.equals("https") ? 443 : -1;
            return scheme + "://" + String.valueOf(u.getHost()).toLowerCase(Locale.ROOT) + ":" + port + path
                    + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
        } catch (URISyntaxException e)
        {
            return null;
        }
    }

    private static void requireFx()
    {
        if (!Platform.isFxApplicationThread()) throw new IllegalStateException("not on the JavaFX thread");
    }
}
