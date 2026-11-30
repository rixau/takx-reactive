package dev.atakreactive.takx.runtime;

import com.sun.javafx.webkit.Accessor;
import com.sun.webkit.PolicyClient;
import com.sun.webkit.WebPage;
import javafx.application.Platform;
import javafx.scene.web.WebEngine;

import java.lang.reflect.Field;
import java.net.URL;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Keeps a WebView on its page's origin (rixau/atak-reactive#94, docs/decisions/7-navigation-lock.md). Three layers,
 * all deciding with {@link NavigationPolicy}:
 * <ol>
 *   <li><b>WebKit's navigation policy.</b> JavaFX has no public "should override URL loading" hook, but its
 *   {@code WebPage} asks a {@link PolicyClient} before every navigation, redirect, form submit and new window, in
 *   every frame, before any request is sent. {@code WebEngine} leaves that client null (allow all); the lock sets
 *   it. The field is private, so it is set reflectively; the runtime bundles the exact OpenJFX version it was
 *   written for (21.0.5), and a test fails if this stops working.</li>
 *   <li><b>No popups.</b> {@code window.open} goes to the engine's popup handler, which returns no window.</li>
 *   <li><b>Location guard.</b> If the page's location ever moves to another origin anyway (layer 1 unavailable, or a
 *   path WebKit doesn't ask about), the load is cancelled and the panel's own page loaded again.</li>
 * </ol>
 * Every block is counted and logged (URLs shortened and with session tokens redacted). Installed on the FX thread
 * before the first load.
 */
final class NavigationLock
{
    /** Log every block up to this many, then one in {@link #LOG_EVERY}, so a page can't flood the TAKX log. */
    private static final int LOG_FIRST = 20;
    private static final int LOG_EVERY = 100;
    private static final int MAX_URL_IN_LOG = 200;

    private final String owner;
    private final NavigationPolicy policy;
    private final String homeUrl;
    private final AtomicLong blocked = new AtomicLong();
    private volatile boolean policyClientInstalled;
    /** Dev builds only (#77): the dev-server waiting page's exception, or null. */
    private final DevServerWait devWait;

    private NavigationLock(String owner, NavigationPolicy policy, String homeUrl, DevServerWait devWait)
    {
        this.owner = owner;
        this.policy = policy;
        this.homeUrl = homeUrl;
        this.devWait = devWait;
    }

    /**
     * Locks {@code eng} to {@code policy}'s origin. FX thread, before the engine's first load.
     *
     * @param homeUrl         the page the guard reloads if the page got away anyway
     * @param usePolicyClient false only in tests of the fallback guard
     */
    static NavigationLock install(WebEngine eng, NavigationPolicy policy, String owner, String homeUrl,
                                  boolean usePolicyClient)
    {
        return install(eng, policy, owner, homeUrl, usePolicyClient, null);
    }

    /**
     * As above, plus (dev builds only) the dev-server waiting page's exception: the runtime's own load of that page,
     * and from it a move to exactly the configured dev URL ({@link DevServerWait#exception}). A release build never
     * has one: {@link DevServerWait#create} returns null there.
     */
    static NavigationLock install(WebEngine eng, NavigationPolicy policy, String owner, String homeUrl,
                                  boolean usePolicyClient, DevServerWait devWait)
    {
        if (!Platform.isFxApplicationThread()) throw new IllegalStateException("not on the JavaFX thread");
        if (devWait != null && RuntimeBuildInfo.RELEASE) throw new IllegalStateException("dev-only exception in a release build");
        final NavigationLock lock = new NavigationLock(owner, policy, homeUrl, devWait);
        if (usePolicyClient) lock.installPolicyClient(eng);
        eng.setCreatePopupHandler(features -> {
            lock.block(NavigationPolicy.Action.NEW_WINDOW, "(window.open)");
            return null; // no window: window.open returns null
        });
        eng.locationProperty().addListener((obs, old, location) -> lock.guard(eng, location));
        return lock;
    }

    private void installPolicyClient(WebEngine eng)
    {
        try
        {
            final WebPage page = Accessor.getPageFor(eng);
            final Field f = WebPage.class.getDeclaredField("policyClient");
            f.setAccessible(true);
            if (f.get(page) != null)
            {
                ReactiveRuntime.log.warn("[takx-reactive] {}: the WebView already has a navigation policy; replacing it",
                        owner);
            }
            f.set(page, new Client());
            policyClientInstalled = true;
        } catch (ReflectiveOperationException | RuntimeException e)
        {
            // Only the location guard is left: navigations are still stopped, but after their request went out.
            ReactiveRuntime.log.error("[takx-reactive] {}: could not install the WebView navigation policy ({}); "
                    + "falling back to the location guard", owner, e.toString());
        }
    }

    /**
     * Loads the panel's page, failing closed. FX thread. In a release build, a missing policy hook (layer 1) means
     * a navigation's request could reach another origin before the guard stops it, so the page is not loaded at
     * all: the panel shows a static error page and the runtime logs an error. A dev build loads it with a warning.
     *
     * @return true if the page was loaded
     */
    boolean load(WebEngine eng, String url, boolean release)
    {
        if (!Platform.isFxApplicationThread()) throw new IllegalStateException("not on the JavaFX thread");
        if (policyClientInstalled)
        {
            eng.load(url);
            return true;
        }
        if (!release)
        {
            ReactiveRuntime.log.warn("[takx-reactive] {}: DEV BUILD: loading without the WebView navigation policy "
                    + "(location guard only)", owner);
            eng.load(url);
            return true;
        }
        ReactiveRuntime.log.error("[takx-reactive] {}: NOT loading the panel's page: the WebView navigation policy "
                + "could not be installed on this JavaFX, so the page could send requests to other origins. This "
                + "runtime needs the OpenJFX it bundles (21.0.5) on the class path.", owner);
        eng.loadContent(BLOCKED_PAGE);
        return false;
    }

    /** Shown instead of the page when the lock can't be put in place. Static: no script, nothing to load. */
    static final String BLOCKED_PAGE = "<!doctype html><html><head><meta charset=\"utf-8\"><title>Blocked</title></head>"
            + "<body style=\"font-family:sans-serif;padding:1em\"><h3 id=\"takx-reactive-blocked\">This panel can't be "
            + "shown safely</h3><p>The takx-reactive runtime could not lock this WebView to its page, so it didn't "
            + "load it. See the TAKX log.</p></body></html>";

    /** True if WebKit's navigation policy is in place (layer 1). */
    boolean policyClientInstalled()
    {
        return policyClientInstalled;
    }

    /** Navigations blocked so far. Any thread. */
    long blocked()
    {
        return blocked.get();
    }

    private boolean decide(NavigationPolicy.Action action, URL url)
    {
        final String s = url == null ? null : url.toExternalForm();
        if (devWait != null)
        {
            final Boolean d = devWait.decide(action, s);
            if (d != null)
            {
                if (!d) block(action, s);
                return d;
            }
        }
        if (policy.allows(action, s)) return true;
        block(action, s);
        return false;
    }

    private void block(NavigationPolicy.Action action, String url)
    {
        final long n = blocked.incrementAndGet();
        if (n <= LOG_FIRST || n % LOG_EVERY == 0)
        {
            ReactiveRuntime.log.warn("[takx-reactive] {}: blocked {} to {} (only {} is allowed; {} blocked so far)",
                    owner, action.name().toLowerCase(java.util.Locale.ROOT).replace('_', ' '), forLog(url),
                    policy.origin(), n);
        }
    }

    private void guard(WebEngine eng, String location)
    {
        if (devWait != null)
        {
            devWait.locationChanged(location);
            if (devWait.guardAllows(location)) return;
        }
        if (location == null || location.isEmpty() || policy.allows(NavigationPolicy.Action.NAVIGATE, location)) return;
        block(NavigationPolicy.Action.NAVIGATE, location);
        ReactiveRuntime.log.warn("[takx-reactive] {}: the page left {} anyway; stopping that load and reloading the "
                + "panel's page", owner, policy.origin());
        Platform.runLater(() -> {
            eng.getLoadWorker().cancel();
            eng.load(homeUrl);
        });
    }

    /** A URL for the log: tokens redacted, control characters escaped, at most {@value #MAX_URL_IN_LOG} chars. */
    static String forLog(String url)
    {
        if (url == null) return "(no URL)";
        final String r = SessionToken.redact(url);
        final StringBuilder b = new StringBuilder();
        for (int i = 0; i < r.length() && b.length() < MAX_URL_IN_LOG; i++)
        {
            final char c = r.charAt(i);
            if (c < 0x20 || c == 0x7f) b.append(String.format("\\x%02x", (int) c));
            else b.append(c);
        }
        if (b.length() >= MAX_URL_IN_LOG && r.length() > MAX_URL_IN_LOG) b.append("…");
        return b.toString();
    }

    /** WebKit's questions, on the FX thread. */
    private final class Client implements PolicyClient
    {
        @Override
        public boolean permitNavigateAction(long frame, URL url)
        {
            return decide(NavigationPolicy.Action.NAVIGATE, url);
        }

        @Override
        public boolean permitRedirectAction(long frame, URL url)
        {
            return decide(NavigationPolicy.Action.REDIRECT, url);
        }

        @Override
        public boolean permitAcceptResourceAction(long frame, URL url)
        {
            return true; // what to do with a response already allowed by the checks above; nothing new is loaded
        }

        @Override
        public boolean permitSubmitDataAction(long frame, URL url, String method)
        {
            return decide(NavigationPolicy.Action.SUBMIT, url);
        }

        @Override
        public boolean permitResubmitDataAction(long frame, URL url, String method)
        {
            return decide(NavigationPolicy.Action.SUBMIT, url);
        }

        @Override
        public boolean permitEnableScriptsAction(long frame, URL url)
        {
            return true;
        }

        @Override
        public boolean permitNewPageAction(long frame, URL url)
        {
            return decide(NavigationPolicy.Action.NEW_WINDOW, url);
        }

        @Override
        public boolean permitClosePageAction(long frame)
        {
            return true;
        }
    }
}
