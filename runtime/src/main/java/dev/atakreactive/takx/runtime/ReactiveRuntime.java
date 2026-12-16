package dev.atakreactive.takx.runtime;

import gov.takx.api.plugin.annotations.LibraryDependency;
import javafx.application.Platform;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The shared JavaFX runtime: one per TAKX process, owned by this plugin jar
 * ({@code plugin.takx-reactive-runtime}). App plugins reach it with
 * {@code @PluginDependency("plugin.takx-reactive-runtime")} and never bundle JavaFX themselves.
 * <p>
 * The runtime is a library plugin: it has no {@code @AppPlugin} and nothing to start. It initialises itself once,
 * the first time an app plugin creates a {@link ReactivePanel} (see docs/decisions/6-runtime-library-plugin.md).
 * <p>
 * {@code jdk.jsobject} ({@code netscape.javascript.JSObject}) isn't in the {@code jdk} boot module TAKX gives
 * plugins, so it is declared here; TAKX's dependency generator adds it to this plugin's module and to the private
 * module holding the bundled OpenJFX jars (spike FINDINGS, gotcha 1).
 */
@LibraryDependency("jdk.jsobject")
public final class ReactiveRuntime
{
    static final Logger log = LoggerFactory.getLogger("takx-reactive-runtime");

    /** JavaFX's WebKit HTTP loader switch (FINDINGS gotcha 2). JVM-wide, read once by NetworkContext. */
    static final String HTTP2_LOADER_PROPERTY = "com.sun.webkit.useHTTP2Loader";
    /** JavaFX's GTK scale (#155): the scale WebViews render at on Linux, set to Java2D's when nothing else sets it. */
    static final String GLASS_GTK_SCALE_PROPERTY = "glass.gtk.uiScale";

    private static final Object lock = new Object();
    private static final AtomicInteger initCount = new AtomicInteger();
    private static final AtomicInteger jfxPanelCount = new AtomicInteger();
    private static final AtomicLong firstJfxPanelMillis = new AtomicLong(-1);
    private static final AtomicLong lastJfxPanelMillis = new AtomicLong(-1);
    private static volatile boolean initialized;
    private static final AtomicInteger openPanels = new AtomicInteger();
    private static final List<WeakReference<Object>> webViews = new ArrayList<>(); // guarded by itself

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
     * as the dev-server override (docs/decisions/7-release-build.md). Stamped at build time; also in the jar manifest
     * as {@code TAKX-Reactive-Build}.
     */
    public static boolean isReleaseBuild()
    {
        return DevMode.releaseBuild();
    }

    /**
     * Sets the process-wide JavaFX state, once. Must run before the first JFXPanel exists and before any WebView
     * loads; {@link ReactivePanel} calls it first thing. Any thread; never waits on the JavaFX thread.
     */
    static void ensureInitialized()
    {
        if (initialized) return;
        synchronized (lock)
        {
            if (initialized) return;
            // Without this, removing the last JFXPanel (an app plugin's stop()) ends the FX runtime for the rest of
            // the JVM, and it can't be started again (gotcha 7). Nothing in the runtime ever calls Platform.exit().
            Platform.setImplicitExit(false);
            // JavaFX 18+ loads http through java.net.http.HttpClient, which sends an h2c Upgrade on plain http; a
            // server with an 'upgrade' listener (Vite's HMR) never answers it and the page hangs. The flag is a
            // static final read once per JVM, so only the runtime sets it, here, before any WebView exists. It
            // affects every JavaFX WebView in TAKX (docs/decisions/6-http2-loader-flag.md).
            final String previous = System.setProperty(HTTP2_LOADER_PROPERTY, "false");
            if (previous != null && !"false".equals(previous))
            {
                log.warn("[takx-reactive] {}={} was set; the runtime overrides it to false", HTTP2_LOADER_PROPERTY,
                        previous);
            }
            syncJavaFxScale();
            initialized = true;
            final int n = initCount.incrementAndGet();
            log.info("[takx-reactive] runtime {} ({} build) initialised (init #{}, implicitExit={}, {}={}, java {}, "
                    + "thread {})", version(), isReleaseBuild() ? "release" : "DEV", n, Platform.isImplicitExit(),
                    HTTP2_LOADER_PROPERTY,
                    System.getProperty(HTTP2_LOADER_PROPERTY), System.getProperty("java.version"),
                    Thread.currentThread().getName());
        }
        // The panel test hook (#150): only if asked for, and only in a dev build; a release build logs and refuses.
        // Starts on its own thread, so the EDT creating the first panel never waits for it.
        TestHookGate.startIfAsked();
    }

    /**
     * Linux, #155 (docs/decisions/155-hidpi-zoom.md): a Java2D scale set only for Java (-Dsun.java2d.uiScale, or
     * J2D_UISCALE) doesn't reach JavaFX, which takes its scale from GTK (GDK_SCALE or the desktop's XSETTINGS). The
     * JFXPanel is then the right size but the page is rendered at 1x and stretched: blurry. Before the toolkit starts,
     * JavaFX is given Java2D's scale, unless -Dglass.gtk.uiScale or GDK_SCALE already says what it is.
     */
    private static void syncJavaFxScale()
    {
        try
        {
            if (java.awt.GraphicsEnvironment.isHeadless()) return;
            final double java2d = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice()
                    .getDefaultConfiguration().getDefaultTransform().getScaleX();
            final String v = glassScaleFor(System.getProperty("os.name"), System.getProperty(GLASS_GTK_SCALE_PROPERTY),
                    System.getenv("GDK_SCALE"), java2d);
            if (v == null) return;
            System.setProperty(GLASS_GTK_SCALE_PROPERTY, v);
            log.info("[takx-reactive] Java2D scale {} and no GTK scale for JavaFX: set -D{}={} so pages render at it "
                    + "(if the JavaFX toolkit isn't started yet)", java2d, GLASS_GTK_SCALE_PROPERTY, v);
        } catch (RuntimeException | LinkageError e)
        {
            log.warn("[takx-reactive] could not read Java2D's scale: {}", e.toString());
        }
    }

    /** The {@code glass.gtk.uiScale} to set, or null to leave JavaFX's scale alone. */
    static String glassScaleFor(String osName, String glassProperty, String gdkScale, double java2dScale)
    {
        if (osName == null || !osName.toLowerCase(java.util.Locale.ROOT).startsWith("linux")) return null;
        if (glassProperty != null || (gdkScale != null && !gdkScale.isBlank())) return null;
        if (!(java2dScale > 1) || java2dScale > 8) return null;
        return String.valueOf(java2dScale);
    }

    /**
     * The JavaFX classes whose static initialisers need each other and that the EDT and the JavaFX thread would
     * otherwise initialise at the same time. {@code javafx.scene.Node}'s initialiser registers itself with
     * {@code com.sun.javafx.scene.NodeHelper}, whose initialiser in turn forces {@code Node}'s. The first WebView
     * initialises them from {@code Node} on the JavaFX thread, while docking the first panel initialises them from
     * {@code NodeHelper} on the EDT ({@code JFXPanel.addNotify} uses {@code SwingNodeHelper}, a {@code NodeHelper}).
     * If both start together, each thread waits for the other's class initialisation lock and TAKX's EDT hangs for
     * good (#41; docs/decisions/41-javafx-class-init-deadlock.md).
     */
    static final String[] SCENE_GRAPH_CLASSES = {"javafx.scene.Node", "com.sun.javafx.scene.NodeHelper"};

    private static volatile boolean sceneGraphInitialized;
    /** JFXPanels that existed when {@link #initializeSceneGraphClasses} ran (-1: not yet): must be >= 1 (toolkit up). */
    private static volatile int jfxPanelsAtSceneGraphInit = -1;

    /**
     * Initialises {@link #SCENE_GRAPH_CLASSES} on the calling thread (the EDT). {@link ReactivePanel} calls it right
     * after creating its {@code JFXPanel} and before it queues anything to the JavaFX thread or is docked: then
     * neither the EDT (docking) nor the JavaFX thread (the first WebView) can enter the cycle through the other
     * class. It has to come after the first {@code JFXPanel}: {@code Node.<clinit>} calls
     * {@code PerformanceTracker.logEvent}, which calls {@code Toolkit.getToolkit()}; before the toolkit exists that
     * would create it here, on the EDT, and wait for the Quantum render thread (~150 ms), work {@code JFXPanel}
     * otherwise does on a helper thread while the EDT keeps pumping. Once the toolkit exists both initialisers only
     * set static fields and read it, so this doesn't wait on any JavaFX thread. Entering through {@code Node} is
     * safe even if the JavaFX thread enters {@code Node} at the same time; the cycle needs one thread to come in
     * through {@code NodeHelper}. Idempotent; logs how long the EDT spent.
     */
    static void initializeSceneGraphClasses()
    {
        if (sceneGraphInitialized) return;
        jfxPanelsAtSceneGraphInit = jfxPanelCount.get();
        final long t0 = System.nanoTime();
        final ClassLoader loader = Platform.class.getClassLoader();
        for (String name : SCENE_GRAPH_CLASSES)
        {
            try
            {
                Class.forName(name, true, loader);
            } catch (ClassNotFoundException | LinkageError e)
            {
                log.warn("[takx-reactive] could not initialise {} up front; the first panel may race the JavaFX "
                        + "thread for it", name, e);
            }
        }
        sceneGraphInitialized = true;
        log.info("[takx-reactive] scene graph classes initialised on {} in {} us (#41)",
                Thread.currentThread().getName(), (System.nanoTime() - t0) / 1000);
    }

    /** True once {@link #initializeSceneGraphClasses} has run. Any thread. */
    static boolean sceneGraphInitialized()
    {
        return sceneGraphInitialized;
    }

    /** Tests: JFXPanels created before the scene graph classes were initialised (-1 if they haven't been). */
    static int jfxPanelsAtSceneGraphInit()
    {
        return jfxPanelsAtSceneGraphInit;
    }

    /** Called by ReactivePanel after creating its JFXPanel. The first one starts the FX toolkit. */
    static void jfxPanelCreated(long millis)
    {
        final int n = jfxPanelCount.incrementAndGet();
        firstJfxPanelMillis.compareAndSet(-1, millis);
        lastJfxPanelMillis.set(millis);
        log.info("[takx-reactive] JFXPanel #{} created in {} ms{}", n, millis,
                n == 1 ? " (JavaFX toolkit started)" : " (JavaFX toolkit already running)");
    }

    static void panelOpened()
    {
        openPanels.incrementAndGet();
    }

    static void panelDestroyed()
    {
        openPanels.decrementAndGet();
    }

    /** FX thread: tracks {@code webView} weakly, for {@link #liveWebViews()}. */
    static void webViewCreated(Object webView)
    {
        synchronized (webViews)
        {
            webViews.removeIf(r -> r.get() == null);
            webViews.add(new WeakReference<>(webView));
        }
    }

    /**
     * A handle on the host event bus for an app plugin's Java code, bound to {@code pluginId}: it publishes as that
     * plugin ({@code from: pluginId}, {@code panel: null}) and subscribes listeners that run on the EDT. Close it in
     * the plugin's {@code stop()}. Use the same id as the plugin's {@code ReactivePanel.builder(owner, ...)}: it is
     * the plugin's topic namespace. Any thread; needs no panel and never touches JavaFX.
     * (docs/decisions/30-host-event-bus.md; {@link HostEvents}.)
     *
     * @throws IllegalArgumentException {@code pluginId} isn't {@code [a-z0-9._-]{1,64}} (nor {@code .}/{@code ..}),
     *                                  or is reserved ({@code takx}, {@code unknown})
     */
    public static HostEvents hostEvents(String pluginId)
    {
        return HostEventBus.instance().handle(pluginId);
    }

    /** Panels created and not yet destroyed, in all plugins. Any thread. */
    public static int openPanels()
    {
        return openPanels.get();
    }

    /**
     * WebViews created by the runtime that haven't been garbage collected yet. A destroyed panel's WebView only
     * leaves this count after a GC, so callers that check for leaks request one first. Any thread.
     */
    public static int liveWebViews()
    {
        synchronized (webViews)
        {
            webViews.removeIf(r -> r.get() == null);
            return webViews.size();
        }
    }

    /** A snapshot of the runtime's state, for checks and diagnostics. Any thread. */
    public static Diagnostics diagnostics()
    {
        return new Diagnostics(version(), initCount.get(), Platform.isImplicitExit(),
                System.getProperty(HTTP2_LOADER_PROPERTY), jfxPanelCount.get(), firstJfxPanelMillis.get(),
                lastJfxPanelMillis.get());
    }

    /**
     * Runtime state snapshot.
     *
     * @param version            runtime version
     * @param initCount          how often the runtime initialised (1 once any panel exists)
     * @param implicitExit       JavaFX's implicit-exit flag (must be false)
     * @param http2LoaderFlag    value of {@code com.sun.webkit.useHTTP2Loader}
     * @param jfxPanels          JFXPanels created so far in this JVM
     * @param firstJfxPanelMillis time the first JFXPanel took (it starts the FX toolkit), -1 if none yet
     * @param lastJfxPanelMillis time the latest JFXPanel took, -1 if none yet
     */
    public record Diagnostics(String version, int initCount, boolean implicitExit, String http2LoaderFlag,
                              int jfxPanels, long firstJfxPanelMillis, long lastJfxPanelMillis)
    {
    }
}
