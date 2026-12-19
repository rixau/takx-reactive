package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.javafx.TakxJavaFx;
import gov.takx.api.plugin.annotations.LibraryDependency;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The takx-reactive runtime: a library each app plugin bundles, relocated into the plugin's own package by the
 * takx-reactive Gradle plugin, so plugins on different takx-reactive versions share one TAKX (#298, #304). It runs on
 * the JavaFX host, {@code plugin.takx-reactive-javafx} ({@code @PluginDependency("plugin.takx-reactive-javafx")} on the
 * plugin class), which owns OpenJFX and the process-wide JavaFX setup; this copy initialises through it the first time
 * the plugin creates a {@link ReactivePanel}, then starts its own per-copy services.
 * <p>
 * {@code jdk.jsobject} ({@code netscape.javascript.JSObject}) isn't in the {@code jdk} boot module TAKX gives
 * plugins, so it is declared here as well as on the host: TAKX's dependency generator adds it to the module of the
 * plugin that bundles this class (relocation spike, #300).
 */
@LibraryDependency("jdk.jsobject")
public final class ReactiveRuntime
{
    static final Logger log = LoggerFactory.getLogger("takx-reactive-runtime");

    private static final Object lock = new Object();
    private static volatile boolean initialized;
    /** How often this copy initialised: 1 once it has (tests, #304). */
    private static final java.util.concurrent.atomic.AtomicInteger copyInits = new java.util.concurrent.atomic.AtomicInteger();

    private ReactiveRuntime()
    {
    }

    /** This runtime's version, from version.txt. */
    public static String version()
    {
        return RuntimeBuildInfo.VERSION;
    }

    /**
     * True for a release build of the runtime, the default. A release build ignores every debug-only feature, such
     * as the dev-server override (#7). Stamped at build time; also in the jar manifest
     * as {@code TAKX-Reactive-Build}.
     */
    public static boolean isReleaseBuild()
    {
        return DevMode.releaseBuild();
    }

    /** True once this copy's {@link #ensureInitialized} has run (JavaFX may be up). Any thread. */
    static boolean initialized()
    {
        return initialized;
    }

    /** Tests (#304): how often this runtime copy initialised itself (0, then 1). */
    static int copyInits()
    {
        return copyInits.get();
    }

    /**
     * Initialises this runtime copy, once: first the JavaFX host's process-wide setup
     * ({@link TakxJavaFx#ensureInitialized()}, once per JVM whichever plugin comes first: implicit exit off, the
     * HTTP/2 loader off, the GTK scale), then this copy's own services (the panel test hook in a dev build; the asset
     * server, bridge executors and watchdog start with their first panel). Must run before the first JFXPanel;
     * {@link ReactivePanel} calls it first thing. Any thread; never waits on the JavaFX thread.
     *
     * @throws IllegalStateException the JavaFX host is missing or too old ({@link JavaFxHost#problem()}), or it
     *                               refused to start JavaFX (another copy of JavaFX runs in this JVM)
     */
    static void ensureInitialized()
    {
        ensureInitialized(null);
    }

    /**
     * {@link #ensureInitialized()} for a panel of {@code owner}: also starts this copy's panel test hook, if asked for
     * in a dev build, named for the owner of the copy's first panel ({@code <dir>/plugins/<owner>/}, #306).
     *
     * @param owner the plugin id of the panel being created; null starts no hook
     */
    static void ensureInitialized(String owner)
    {
        JavaFxHost.requireUsable();
        TakxJavaFx.ensureInitialized();
        if (initialized) return;
        synchronized (lock)
        {
            if (initialized) return;
            initialized = true;
            copyInits.incrementAndGet();
            log.info("[takx-reactive] runtime {} ({} build, package {}) initialised on JavaFX host {} (API {}, this "
                    + "runtime needs {}; host init #{}, thread {})", version(), isReleaseBuild() ? "release" : "DEV",
                    ReactiveRuntime.class.getPackageName(), TakxJavaFx.hostVersion(), TakxJavaFx.apiLevel(),
                    JavaFxHost.REQUIRED_API, TakxJavaFx.diagnostics().initCount(), Thread.currentThread().getName());
        }
        // The panel test hook (#150): only if asked for, and only in a dev build; a release build logs and refuses.
        // Starts on its own thread, so the EDT creating the first panel never waits for it. One hook per runtime copy,
        // in a directory of its plugin's (#306).
        if (owner != null) TestHookGate.startIfAsked(owner);
    }

    /**
     * A handle on the host event bus for an app plugin's Java code, bound to {@code pluginId}: it publishes as that
     * plugin ({@code from: pluginId}, {@code panel: null}) and subscribes listeners that run on the EDT. Close it in
     * the plugin's {@code stop()}. Use the same id as the plugin's {@code ReactivePanel.builder(owner, ...)}: it is
     * the plugin's topic namespace. Any thread; needs no panel and never touches JavaFX. The plugin id is claimed from
     * the JavaFX host for this plugin (#304), as a panel's owner is: events go through the host's routing table, so
     * pages and Java code of other plugins, each with its own runtime, get them too.
     * (#30; {@link HostEvents}.)
     *
     * @throws IllegalArgumentException {@code pluginId} isn't {@code [a-z0-9._-]{1,64}} (nor {@code .}/{@code ..}),
     *                                  or is reserved ({@code takx}, {@code unknown})
     * @throws IllegalStateException    the JavaFX host is missing or too old, or another plugin in this TAKX already
     *                                  claimed {@code pluginId}
     */
    public static HostEvents hostEvents(String pluginId)
    {
        return HostEventBus.instance().handle(pluginId);
    }

    /**
     * Panels created and not yet destroyed, in all plugins in this TAKX: the sum the JavaFX host keeps over every
     * plugin's claim (#304). 0 if the host is missing or too old. Any thread.
     */
    public static int openPanels()
    {
        return JavaFxHost.usable() ? TakxJavaFx.openPanels() : 0;
    }

    /**
     * WebViews of takx-reactive panels, in all plugins, that haven't been garbage collected yet (the host counts every
     * WebView routed to a runtime's console). A destroyed panel's WebView only leaves this count after a GC, so callers
     * that check for leaks request one first. 0 if the host is missing or too old. Any thread.
     */
    public static int liveWebViews()
    {
        return JavaFxHost.usable() ? TakxJavaFx.liveWebViews() : 0;
    }

    /**
     * A snapshot of the JavaFX state, for checks and diagnostics: this runtime's version and the JavaFX host's
     * process-wide figures. Any thread.
     *
     * @throws IllegalStateException the JavaFX host's classes can't be linked
     */
    public static Diagnostics diagnostics()
    {
        if (JavaFxHost.installedApi() < 1) JavaFxHost.requireUsable();
        final TakxJavaFx.Diagnostics d = TakxJavaFx.diagnostics();
        return new Diagnostics(version(), d.initCount(), d.implicitExit(), d.http2LoaderFlag(), d.jfxPanels(),
                d.firstJfxPanelMillis(), d.lastJfxPanelMillis());
    }

    /**
     * Runtime state snapshot. Since 0.3 the figures other than {@code version} are the JavaFX host's, for the whole
     * TAKX (#304).
     *
     * @param version            runtime version
     * @param initCount          how often the JavaFX setup ran (1 once any panel exists, whichever plugin opened it)
     * @param implicitExit       JavaFX's implicit-exit flag (must be false)
     * @param http2LoaderFlag    value of {@code com.sun.webkit.useHTTP2Loader}
     * @param jfxPanels          JFXPanels created so far in this JVM, by every plugin
     * @param firstJfxPanelMillis time the first JFXPanel took (it starts the FX toolkit), -1 if none yet
     * @param lastJfxPanelMillis time the latest JFXPanel took, -1 if none yet
     */
    public record Diagnostics(String version, int initCount, boolean implicitExit, String http2LoaderFlag,
                              int jfxPanels, long firstJfxPanelMillis, long lastJfxPanelMillis)
    {
    }
}
