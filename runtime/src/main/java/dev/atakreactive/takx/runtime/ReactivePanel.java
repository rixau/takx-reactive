package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.javafx.PluginClaim;
import dev.atakreactive.takx.javafx.TakxJavaFx;
import javafx.application.Platform;
import javafx.concurrent.Worker;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;

import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import java.awt.Component;
import java.awt.Window;
import java.awt.event.HierarchyEvent;
import java.awt.event.HierarchyListener;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.beans.PropertyChangeListener;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A Swing panel showing an app plugin's bundled React page in a JavaFX WebView. App plugins create it on the EDT
 * and dock it with {@link ReactiveDocking} (pinned by default). It needs no JavaFX in the app plugin: the JavaFX host
 * ({@code plugin.takx-reactive-javafx}) owns the toolkit, and the runtime the plugin bundles owns the asset server,
 * the bridge injection and console routing.
 * <p>
 * <b>The JavaFX host</b> (#304). A panel needs the host at the API level this runtime was built for. If the installed
 * host is older, the panel shows "JavaFX host too old: needs API N, installed M" instead of the page (in a WebView,
 * through the host's first API, which every host has); if the host's classes can't be loaded at all, a plain Swing
 * message says so. Neither loads the plugin's page or starts its asset server ({@link #hostProblem()}).
 *
 * <pre>{@code
 * // in the app plugin, on the EDT
 * panel = ReactivePanel.builder("my-plugin", MyPlugin.class)
 *         .bridge(new TakxBridge(programEnvironment)) // window._takx (optional: what @takx-reactive/sdk calls)
 *         .addBridge("myPlugin", myPluginApi)   // window.myPlugin (optional, any number)
 *                                               // the page calls only @BridgeMethod methods of each (#187)
 *         .build();
 *
 * // a page that needs only its own bridges: no window._takx, so no map, marker, CoT or preference API (#188)
 * panel = ReactivePanel.builder("my-plugin", MyPlugin.class)
 *         .addBridge("myPlugin", myPluginApi)
 *         .build();
 * ReactiveDocking.dock(uiSpaceManager, panel, "My Plugin", iconUrl);
 * // in stop(), on the EDT
 * uiSpaceManager.removeComponent(panel);
 * panel.destroy();
 * }</pre>
 *
 * <b>Lifecycle: detaching pauses, only the host destroys</b> (spec BHV-HI-24; #8).
 * When TAKX takes the panel off screen (an auto-hide flap collapses, the panel is reparented into a pop-out window,
 * the dock is rearranged), it <i>pauses</i>: the page gets {@code dropDownVisible false} and {@link #emit} queues
 * events instead of delivering them. The WebView, the page and its JS state are kept; nothing reloads. When it is
 * shown again it <i>resumes</i>: the page gets {@code dropDownVisible true}, then the queued events, in order (#186;
 * see {@link Builder#pausedQueueCapacity} and {@link Builder#latestOnlyWhilePaused}). Each detach and re-attach is
 * exactly one pause and one resume. A host that hides the panel itself calls {@link #pause()} / {@link #resume()}; that is
 * recorded as its intent, which a detach never changes. Only the host calls {@link #destroy()}, from its
 * {@code stop()}. Before it is first shown the panel is neither paused nor resumed: the page loads and receives
 * events.
 * <p>
 * <b>Threading.</b> Construction, {@link #pause()}, {@link #resume()} and {@link #destroy()} run on the EDT;
 * {@link #emit} runs on any thread. None of
 * them ever waits on the JavaFX thread: everything JavaFX-side is queued with {@code Platform.runLater}
 * (BHV-TX-04). Bridge methods are called by WebKit on the JavaFX thread.
 */
public final class ReactivePanel extends JPanel
{
    private final String owner;
    private final String panelName;
    /**
     * The JFXPanel ({@link PanelFx}), typed as a Swing component so that this class links without JavaFX (#304); null
     * for a panel whose host can't be linked at all.
     */
    private final JComponent fxPanel;
    private final BridgeInjector injector;
    private final AssetServers.Lease assets;
    private final String pageUrl;
    private final NavigationPolicy navigationPolicy;
    /** True for a URL a plugin route of this panel's asset server answers (#227). */
    private final java.util.function.Predicate<String> routePage;
    private volatile NavigationLock navigationLock; // set on the FX thread
    /** Dev builds with a dev URL only (#77): the waiting page shown while the dev server doesn't answer. */
    private final DevServerWait devWait;
    /** Dev builds with a dev URL only (#230); null otherwise. */
    private final DevRoutes devRoutes;
    private final ConsoleRouter.Sink consoleSink;
    private final Path webViewDir;
    private final RuntimeCompatibility.Result compatibility;
    /** This plugin id's claim on the JavaFX host (#304); null if the host is missing or too old. */
    private final PluginClaim claim;
    /** Why the host can't run this panel ({@link JavaFxHost#problem()}), or null. */
    private final String hostProblem;
    private final long createdAt = System.nanoTime();
    /** Tests (#41): whether Node/NodeHelper were initialised when the WebView was queued to the FX thread. */
    private final boolean webViewQueuedAfterSceneGraphInit;
    /** Created on the FX thread. Package-private for {@link PanelFx#webView}; never in a method signature here. */
    volatile WebView view;
    private volatile boolean disposedForFx; // read on the FX thread
    private final PanelLifecycle lifecycle; // EDT only
    private final HierarchyListener showingListener = this::hierarchyChanged;
    private final List<LifecycleListener> listeners = new CopyOnWriteArrayList<>();
    // Mirrors of the lifecycle for other threads.
    private volatile PanelLifecycle.State lifecycleState = PanelLifecycle.State.NEW;
    private volatile int pauses;
    private volatile int resumes;
    private final PanelHostEvents hostEvents;
    // UI scale (#155): read on the EDT, applied to the WebView on the FX thread.
    private volatile double zoom = 1;
    private volatile String zoomSource = "not read yet";
    private final int cssWidth;  // Builder.preferredSize, in CSS px: Swing px = CSS px x zoom (#155)
    private final int cssHeight;
    private Class<?> watchedUiScale; // EDT: FlatLaf's UIScale class this panel listens to, or null
    private final PropertyChangeListener scaleListener = e -> {
        // FlatLaf's userScaleFactor or UIManager's lookAndFeel (any thread), or this panel's graphicsConfiguration
        // (EDT; moved to another screen). Re-read later on the EDT, once a new look and feel has its defaults.
        final String n = e.getPropertyName();
        if ("userScaleFactor".equals(n) || "lookAndFeel".equals(n) || "graphicsConfiguration".equals(n))
        {
            SwingUtilities.invokeLater(this::refreshZoom);
        }
    };

    /**
     * The event the page gets when the panel is paused or resumed: {@code dropDownVisible} with {@code true} or
     * {@code false}, the name {@code useDropdownVisible} in {@code @atak-reactive/sdk} listens for. It only reports
     * changes; the page reads the current value at startup from {@code window._takxPanel.isVisible()}
     * ({@link PanelInfo}), since in TAKX its bundle usually runs after the load event.
     */
    public static final String VISIBLE_EVENT = "dropDownVisible";

    /** The default of {@link Builder#pausedQueueCapacity} (#186). */
    public static final int DEFAULT_PAUSED_QUEUE_CAPACITY = BridgeInjector.DEFAULT_PAUSED_QUEUE_CAPACITY;
    /** The largest {@link Builder#pausedQueueCapacity} (#186). */
    public static final int MAX_PAUSED_QUEUE_CAPACITY = BridgeInjector.MAX_PAUSED_QUEUE_CAPACITY;
    /** The default of {@link Builder#pausedQueueMaxBytes}: 8 MiB (#226). */
    public static final long DEFAULT_PAUSED_QUEUE_MAX_BYTES = BridgeInjector.DEFAULT_PAUSED_QUEUE_MAX_BYTES;
    /** The smallest byte cap {@link Builder#pausedQueueMaxBytes} and {@link Builder#pausedHostEventBudget} take: 1 KiB. */
    public static final long MIN_PAUSED_QUEUE_MAX_BYTES = BridgeInjector.MIN_PAUSED_QUEUE_MAX_BYTES;
    /** The largest byte cap {@link Builder#pausedQueueMaxBytes} and {@link Builder#pausedHostEventBudget} take: 64 MiB. */
    public static final long MAX_PAUSED_QUEUE_MAX_BYTES = BridgeInjector.MAX_PAUSED_QUEUE_MAX_BYTES;
    /** The default event count of {@link Builder#pausedHostEventBudget} (#226). */
    public static final int DEFAULT_PAUSED_HOST_EVENT_CAPACITY = BridgeInjector.DEFAULT_PAUSED_HOST_EVENT_CAPACITY;
    /** The default byte cap of {@link Builder#pausedHostEventBudget}: 2 MiB (#226). */
    public static final long DEFAULT_PAUSED_HOST_EVENT_MAX_BYTES = BridgeInjector.DEFAULT_PAUSED_HOST_EVENT_MAX_BYTES;
    /** How long a {@link RouteHandler} may take before the page gets {@code 504}, unless its route says otherwise (#227). */
    public static final long DEFAULT_ROUTE_TIMEOUT_MILLIS = 10_000;
    /** The longest timeout a route may have: 2 minutes. */
    public static final long MAX_ROUTE_TIMEOUT_MILLIS = 120_000;
    /** The largest body a {@link RouteResponse} may have: 16 MiB. */
    public static final int MAX_ROUTE_BODY_BYTES = 16 * 1024 * 1024;
    /**
     * Route threads per asset server (#227): this many handlers run at once; up to {@link #ROUTE_QUEUE} more requests
     * wait, and the next one gets {@code 503}.
     */
    public static final int ROUTE_THREADS = 4;
    /** Route requests that may wait for a route thread per asset server; the next one gets {@code 503} (#227). */
    public static final int ROUTE_QUEUE = 32;

    /**
     * Told about the panel's pause, resume and destroy, on the EDT. This is where an app plugin stops and restarts
     * the producers of its events (rixau/atak-reactive#88).
     */
    public interface LifecycleListener
    {
        /**
         * The panel was taken off screen or the host paused it. Events are queued until it resumes (bounded: see
         * {@link Builder#pausedQueueCapacity}), so a producer that can pause should still stop here.
         */
        default void paused()
        {
        }

        /** The panel is on screen and running again (also called on its first show). */
        default void resumed()
        {
        }

        /** The host destroyed the panel. Called once. */
        default void destroyed()
        {
        }
    }

    private ReactivePanel(Builder b)
    {
        super(new BorderLayout());
        if (!SwingUtilities.isEventDispatchThread())
        {
            throw new IllegalStateException("ReactivePanel must be created on the EDT");
        }
        this.owner = b.owner;
        this.consoleSink = b.consoleSink;
        this.lifecycle = new PanelLifecycle(new LifecycleEffects());
        this.compatibility = checkCompatibility(b.owner, b.bridge, b.loader);
        this.hostProblem = null;
        // The JavaFX host's process-wide setup (implicit exit off, the HTTP/2 flag), then this copy's own, before the
        // first JFXPanel.
        ReactiveRuntime.ensureInitialized();
        // The plugin id, claimed before its first panel: the host's panel counts are the sum over claims (#302).
        this.claim = JavaFxHost.claim(owner);
        // The panel test hook, named for this owner, only once the id is this plugin's (#306 review): a copy whose
        // claim is refused never opens a hook for another plugin's id.
        ReactiveRuntime.startTestHook(owner);

        // The host creates the JFXPanel (the first one starts the FX toolkit, on a helper thread while the EDT keeps
        // pumping), then initialises Node/NodeHelper before anything is queued to the FX thread or the panel is
        // docked, so docking (EDT) and the first WebView (FX thread) can't deadlock initialising them (#41).
        fxPanel = PanelFx.newJfxPanel();

        webViewDir = RuntimeData.webViewDir(owner);
        try
        {
            Files.createDirectories(webViewDir);
            assets = AssetServers.acquire(owner, b.loader, b.webRoot, RuntimeData.portFile(owner, b.webRoot),
                    List.copyOf(b.routes.values()));
        } catch (IOException e)
        {
            throw new UncheckedIOException("could not start the asset server for " + owner, e);
        }
        // Release builds never take a dev-server override (#7).
        final String devUrl = DevMode.devUrl(owner, DevMode.releaseBuild(), System::getProperty, System::getenv);
        pageUrl = devUrl != null ? devUrl : assets.server().indexUrl();
        // Null in a release build (devUrl is always null there, and create() refuses anyway).
        devWait = DevServerWait.create(owner, devUrl, assets.server());
        navigationPolicy = new NavigationPolicy(NavigationPolicy.originOf(pageUrl));
        injector = new BridgeInjector(owner, b.bridge, b.custom.snapshot());
        // A plugin route's document never gets the bridges (#227), whichever panel of the server registered it.
        final AssetServer server = assets.server();
        // Dev builds with a dev URL (#230): the dev proxy answers route URLs on the dev origin; they are route pages too.
        devRoutes = DevRoutes.create(owner, devUrl, server);
        final DevRoutes dr = devRoutes;
        routePage = dr == null ? server::isRouteUrl : url -> server.isRouteUrl(url) || dr.isDevRouteUrl(url);
        injector.setRoutePage(routePage);
        injector.setPausedQueue(b.pausedQueueCapacity, b.latestOnly); // #186
        injector.setPausedQueueBytes(b.pausedQueueMaxBytes, b.pausedHostEventCapacity, b.pausedHostEventMaxBytes); // #226
        panelName = PanelNames.acquire(owner, b.panelName != null ? b.panelName : PanelNames.fromWebRoot(b.webRoot));
        injector.setPanelInfo(new PanelInfo(injector::visibleOnFx));
        hostEvents = new PanelHostEvents(HostEventBus.instance(), owner, panelName, this::deliverHostEvent);
        injector.setPageLoadingHook(hostEvents::pageLoading);
        ThemeWatcher.register(injector); // TAKX's look and feel as CSS custom properties (#52)
        // TAKX's UI scale as the WebView's zoom (#155), before the WebView is queued, so its first page has it.
        refreshZoom();
        UIManager.addPropertyChangeListener(scaleListener);
        addPropertyChangeListener("graphicsConfiguration", scaleListener);

        add(fxPanel, BorderLayout.CENTER);
        cssWidth = b.width;
        cssHeight = b.height;
        applyPreferredSize();
        // SHOWING_CHANGED covers every way TAKX takes the panel off screen: removed from its parent (pop-out
        // reparenting, removeComponent), or an ancestor hidden (a collapsing flap window).
        addHierarchyListener(showingListener);
        claim.panelOpened();

        // Only after newJfxPanel above, which initialised the scene graph classes: the WebView initialises Node on the
        // FX thread (#41).
        webViewQueuedAfterSceneGraphInit = TakxJavaFx.diagnostics().sceneGraphInitialized();
        // The panel test hook's registry (#150): dev builds only; a release build never registers a panel.
        if (!RuntimeBuildInfo.RELEASE) PanelRegistry.add(this);
        Platform.runLater(new Fx()::createWebView);
    }

    /**
     * A panel that only says why the JavaFX host can't run it (#304): the installed host is older than
     * {@link JavaFxHost#REQUIRED_API}, or its classes can't be linked. It loads no page, starts no asset server, claims
     * no plugin id and calls nothing above the host's first API level. With a host of level 1 or later the message is
     * a static page in a WebView ({@link VersionErrorPage#hostTooOld}); without one, a plain Swing text, since there
     * is no JavaFX setup to go through. EDT.
     */
    private ReactivePanel(Builder b, String problem)
    {
        super(new BorderLayout());
        if (!SwingUtilities.isEventDispatchThread())
        {
            throw new IllegalStateException("ReactivePanel must be created on the EDT");
        }
        this.owner = b.owner;
        this.consoleSink = b.consoleSink;
        this.lifecycle = new PanelLifecycle(new LifecycleEffects());
        this.compatibility = checkCompatibility(b.owner, b.bridge, b.loader);
        this.hostProblem = problem;
        this.claim = null;
        this.assets = null;
        this.pageUrl = null;
        this.navigationPolicy = null;
        this.routePage = null;
        this.devWait = null;
        this.devRoutes = null;
        this.webViewDir = RuntimeData.webViewDir(owner);
        this.panelName = b.panelName != null ? b.panelName : PanelNames.fromWebRoot(b.webRoot);
        this.injector = new BridgeInjector(owner, null);
        this.hostEvents = new PanelHostEvents(HostEventBus.instance(), owner, panelName, (envelope, wanted) -> { });
        this.cssWidth = b.width;
        this.cssHeight = b.height;
        applyPreferredSize();
        addHierarchyListener(showingListener);
        ReactiveRuntime.log.error("[takx-reactive] {}: {} The panel says so instead of showing the plugin's page.",
                owner, problem);
        final int installed = JavaFxHost.installedApi();
        if (installed >= 1)
        {
            // Level 1 API only: every host has newJfxPanel(), which also applies the host's process-wide setup.
            fxPanel = PanelFx.newJfxPanel();
            add(fxPanel, BorderLayout.CENTER);
            webViewQueuedAfterSceneGraphInit = false; // not asked: the host's diagnostics may not have it
            final String html = VersionErrorPage.hostTooOld(owner, JavaFxHost.REQUIRED_API, installed,
                    JavaFxHost.hostVersion());
            Platform.runLater(() -> new Fx().showHostProblem(html));
        } else
        {
            fxPanel = null;
            webViewQueuedAfterSceneGraphInit = false;
            final JTextArea text = new JTextArea(VersionErrorPage.plainText(owner, problem));
            text.setName(VersionErrorPage.HOST_PROBLEM_ID);
            text.setEditable(false);
            text.setLineWrap(true);
            text.setWrapStyleWord(true);
            add(text, BorderLayout.CENTER);
        }
    }


    /** EDT, from {@link #destroy()}: the host-problem panel has only its message to drop. */
    private void destroyHostProblemPanel()
    {
        if (fxPanel != null)
        {
            Platform.runLater(new Fx()::releaseHostProblemView);
        }
        ReactiveRuntime.log.info("[takx-reactive] {}: panel destroyed (it showed the JavaFX host problem)", owner);
    }

    /**
     * Why the installed JavaFX host can't run this panel ("JavaFX host too old: needs API N, installed M, ..."), or
     * null when it runs the plugin's page (#304). A panel with a host problem shows that message and nothing else.
     * Any thread.
     */
    public String hostProblem()
    {
        return hostProblem;
    }


    /**
     * The token the runtime appends to the WebView's user agent: {@code TakxReactive/<runtime version>}. Set before the
     * first load, so a page's very first script can tell synchronously that it runs inside TAKX
     * ({@code navigator.userAgent.includes('TakxReactive/')}), before any bridge is injected (#185). The SDK reads it
     * the same way (sdk/src/bridge/native.ts, #25).
     */
    public static final String USER_AGENT_TOKEN = "TakxReactive";

    /** {@code base} (WebKit's default user agent) plus {@code TakxReactive/<runtime version>}. */
    static String userAgent(String base)
    {
        final String token = USER_AGENT_TOKEN + "/" + ReactiveRuntime.version();
        return base == null || base.isEmpty() ? token : base + " " + token;
    }

    /**
     * EDT. The bridge/runtime version handshake (#9): the core bridge's version if it is a {@link PanelBridge};
     * otherwise, with no core bridge or another object as one (#188), the version of the takx-reactive bridge jar the
     * plugin carries, read through its class loader ({@link BridgeJarVersion}). Skipped, with a warning, only when
     * the plugin has neither.
     */
    static RuntimeCompatibility.Result checkCompatibility(String owner, Object bridge, ClassLoader loader)
    {
        String bridgeVersion;
        if (bridge instanceof PanelBridge pb)
        {
            try
            {
                bridgeVersion = pb.getBridgeVersion();
            } catch (RuntimeException | LinkageError e)
            {
                bridgeVersion = "unreadable (" + e + ")";
            }
        } else
        {
            bridgeVersion = BridgeJarVersion.of(loader);
            final String core = bridge == null ? "no core bridge"
                    : "core bridge " + bridge.getClass().getName() + " is not a takx-reactive bridge";
            if (bridgeVersion == null)
            {
                ReactiveRuntime.log.warn("[takx-reactive] {}: {} and the plugin carries no takx-reactive bridge jar ({}"
                        + " not found); no version check. Keep dev.atakreactive:takx-bridge in the plugin jar "
                        + "(the scaffold's implementation dependency) so a runtime of another major.minor is refused "
                        + "(#188)", owner, core, BridgeJarVersion.BRIDGE_INFO_CLASS);
                return new RuntimeCompatibility.Result(RuntimeCompatibility.Status.SKIPPED, RuntimeCompatibility.UNKNOWN,
                        ReactiveRuntime.version(), null);
            }
            ReactiveRuntime.log.info("[takx-reactive] {}: {}; checking the plugin's takx-reactive bridge jar ({}) "
                    + "instead (#188)", owner, core, bridgeVersion);
        }
        final RuntimeCompatibility.Result r = RuntimeCompatibility.check(bridgeVersion);
        switch (r.status())
        {
            case COMPATIBLE -> ReactiveRuntime.log.info("[takx-reactive] {}: bridge {} on runtime {}: compatible", owner,
                    r.bridgeVersion(), r.runtimeVersion());
            case SKIPPED -> ReactiveRuntime.log.warn("[takx-reactive] {}: bridge {} on runtime {}: version check skipped "
                    + "(a build from source has no version to compare)", owner, r.bridgeVersion(), r.runtimeVersion());
            case INCOMPATIBLE -> ReactiveRuntime.log.error("[takx-reactive] {}: version mismatch, the page is not loaded: {}",
                    owner, r.problem());
        }
        return r;
    }

    /** The bridge/runtime version check made when this panel was built. A failed check means no page is loaded. */
    public RuntimeCompatibility.Result compatibility()
    {
        return compatibility;
    }

    /** Tests (#41): true if Node/NodeHelper were initialised before this panel queued its WebView. */
    boolean webViewQueuedAfterSceneGraphInit()
    {
        return webViewQueuedAfterSceneGraphInit;
    }

    /** Tests: the dev-server waiting page (dev builds with a dev URL only), or null. */
    DevServerWait devServerWait()
    {
        return devWait;
    }

    /** Tests (#227): route documents the bridge injector refused. */
    long routePagesRefused()
    {
        return injector.routePagesRefused();
    }


    /** The plugin this panel belongs to (its log and console tag). */
    public String owner()
    {
        return owner;
    }

    /**
     * This panel's name within its plugin: the one given to {@link Builder#panelName} (default: the web root), with
     * {@code -2}, {@code -3}, ... appended if another live panel of the plugin already has it. Its console lines are
     * tagged {@code [console:<owner>/<panel name>]}.
     */
    public String panelName()
    {
        return panelName;
    }

    /** The JS names of this panel's custom bridges ({@link Builder#addBridge}), in registration order. Any thread. */
    public List<String> bridgeNames()
    {
        return injector.customNames();
    }

    /**
     * Every page call to this panel's bridges runs through {@code i} (#187; #189/#190 and tests), on the thread the
     * method runs on (the JavaFX thread, or the plugin's bridge thread for an async method). Any thread.
     */
    void setBridgeInterceptor(BridgeDispatch.Interceptor i)
    {
        injector.setInterceptor(i);
    }

    /** Tests (#190): this panel's synchronous bridge calls are timed by {@code w}, not the runtime's watchdog. */
    void setSlowCallWatchdog(SlowCallWatchdog w)
    {
        injector.setWatchdog(w);
    }

    /** This panel's async bridge calls (#189). Any thread. */
    AsyncCalls asyncCalls()
    {
        return injector.asyncCalls();
    }

    /** The plugin's WebView user data directory ({@code <ProjectData>/takx-reactive/<owner>/webview}). */
    public Path webViewDataDirectory()
    {
        return webViewDir;
    }

    /**
     * The page this panel loads: {@code http://127.0.0.1:<port>/<session token>/}. It holds the asset server's
     * session token, which is what lets the WebView read the bundle: don't log it or hand it out; use
     * {@link #origin()} for logs.
     */
    public String pageUrl()
    {
        return pageUrl;
    }

    /** The origin the page is served from and locked to: {@code http://127.0.0.1:<port>}. No token. */
    public String origin()
    {
        return navigationPolicy == null ? null : navigationPolicy.origin();
    }

    /** Navigations, redirects, form submits and new windows this panel's page tried and the runtime blocked. Any thread. */
    public long blockedNavigations()
    {
        final NavigationLock l = navigationLock;
        return l == null ? 0 : l.blocked();
    }

    /** The location of the page currently holding the bridge, or null before injection. Any thread. */
    public String bridgeLocation()
    {
        return injector.injectedLocation();
    }

    /** How many times the bridge has been injected (once per page load). Any thread. */
    public int injections()
    {
        return injector.injections();
    }

    /** Console lines routed to this panel's owner so far (all of its panels). Any thread. */
    public long consoleLines()
    {
        return ConsoleRouter.instance().count(owner);
    }

    /** Console lines routed to this panel alone so far (tagged {@code owner/panelName()}). Any thread. */
    public long panelConsoleLines()
    {
        return ConsoleRouter.instance().countForPanel(owner, panelName);
    }

    /**
     * Pushes an event to the page on the runtime's event channel (#185): a DOM {@code CustomEvent} named
     * {@code takx:<event>} on {@code window}, its {@code detail} the parsed JSON, which any page can listen for (the
     * SDK's {@code on} does); a page that defines {@code window.__atakBridge.emit} itself also gets it there. Any
     * thread; queues to the JavaFX thread and returns at once. Dropped while no page holds the bridge (the first such
     * drop is logged, once per panel). While the panel is paused it is queued and delivered when the panel resumes,
     * after {@code dropDownVisible true}, if the same page still holds the bridge then (#186; bounded, see
     * {@link Builder#pausedQueueCapacity} and {@link Builder#latestOnlyWhilePaused}). JSON that doesn't parse is
     * logged and dropped; it is never run as script.
     *
     * @param json the event data as a JSON text; null sends {@code null}
     * @throws IllegalArgumentException {@code event} starts with {@code __takx}: the runtime's own channels, such as
     *                                  the host event bus's {@code __takxHostEvent}, can't be sent from here
     */
    public void emit(String event, String json)
    {
        if (fxPanel == null) return; // no JavaFX (the host is missing): no page to send it to
        injector.emit(event, json);
    }

    /**
     * {@link #emit(String, String)}, but delivered only if {@code deliverIf} still returns true when the event
     * reaches the JavaFX thread; it is called there, once, just before the script would run (for an event queued
     * while the panel was paused, when the queue is delivered on resume). For a producer that
     * can be stopped while its events are queued (a stream the page stopped, a page that was replaced). It must be
     * quick and must not block.
     *
     * @throws IllegalArgumentException {@code event} starts with {@code __takx} (as {@link #emit(String, String)})
     */
    public void emit(String event, String json, java.util.function.BooleanSupplier deliverIf)
    {
        Objects.requireNonNull(deliverIf, "deliverIf");
        if (fxPanel == null) return; // no JavaFX (the host is missing): no page to send it to
        injector.emit(event, json, deliverIf);
    }

    /**
     * The host event bus's delivery to this panel's page (#30, Phase 3 step 2):
     * package-private, so only the runtime's bus reaches {@code __takxHostEvent}. Pause-gated (queued while paused,
     * #186, under the host events' own budget, {@link Builder#pausedHostEventBudget}, #226), queued with {@code runLater}; any thread, never waits.
     */
    void deliverHostEvent(String envelope, java.util.function.BooleanSupplier stillWanted)
    {
        injector.emitHostEvent(envelope, stillWanted);
    }

    // --- the page's host event bus methods, for the bridge (lib's HostEventsBridge). JavaFX thread.

    /**
     * The page publishes {@code payloadJson} on {@code topic} as this panel: stamped {@code from} = {@link #owner()},
     * {@code panel} = {@link #panelName()}. The bridge's {@code publishHostEvent}. Returns {@code "true"} or
     * {@code "refused:<reason>"} (topic, namespace, reserved, size, payload, rate, bytes; spec/contract/hostevents.yaml);
     * the count and byte limits are this panel's. Never throws for the page's input; delivers nothing before it
     * returns. JavaFX thread only, where WebKit calls the bridge.
     *
     * @throws IllegalStateException not on the JavaFX thread
     */
    public String publishHostEvent(String topic, String payloadJson)
    {
        requireFx("publishHostEvent");
        return hostEvents.publish(topic, payloadJson);
    }

    /**
     * The page subscribes to {@code topic} (exact): its events reach the page until it unsubscribes or the next page
     * load. Idempotent; an invalid topic, or a page's 257th, is ignored and logged. JavaFX thread only.
     */
    public void subscribeHostEvent(String topic)
    {
        requireFx("subscribeHostEvent");
        hostEvents.subscribe(topic);
    }

    /** The page unsubscribes from {@code topic}. Idempotent. JavaFX thread only. */
    public void unsubscribeHostEvent(String topic)
    {
        requireFx("unsubscribeHostEvent");
        hostEvents.unsubscribe(topic);
    }

    /** Host event publishes this panel's pages had refused so far. Any thread. */
    public long hostEventRefusals()
    {
        return hostEvents.refusals();
    }

    /** Tests: the panel's bus state. */
    PanelHostEvents hostEvents()
    {
        return hostEvents;
    }

    private static void requireFx(String what)
    {
        if (!Platform.isFxApplicationThread()) throw new IllegalStateException(what + " runs on the JavaFX thread");
    }

    /**
     * Runs {@code task} on the JavaFX thread later, where WebKit calls the bridge, and returns at once: it never
     * waits, so it is safe on the EDT (BHV-TX-04). For a bridge's state that only the
     * JavaFX thread touches, such as #44's "accepted, not yet applied" create uids, which an EDT task releases this
     * way. Exceptions are logged. Any thread.
     */
    public void runOnFxLater(Runnable task)
    {
        Objects.requireNonNull(task, "task");
        if (fxPanel == null)
        {
            ReactiveRuntime.log.warn("[takx-reactive] {}: runOnFxLater ignored: no JavaFX (the JavaFX host is missing)",
                    owner);
            return;
        }
        Platform.runLater(() -> {
            try
            {
                task.run();
            } catch (RuntimeException e)
            {
                ReactiveRuntime.log.warn("[takx-reactive] {}: a task posted to the JavaFX thread failed", owner, e);
            }
        });
    }

    /**
     * The host wants the panel paused, for example because it hid the panel in its own UI. Recorded as the host's
     * intent: the panel stays paused across detach and re-attach until {@link #resume()}. EDT.
     */
    public void pause()
    {
        requireEdt("pause()");
        lifecycle.hostPause();
        sync();
    }

    /**
     * The host wants the panel running (the default). It resumes as soon as it is also on screen. EDT.
     */
    public void resume()
    {
        requireEdt("resume()");
        lifecycle.hostResume();
        sync();
    }

    /** Adds a listener for pause, resume and destroy (called on the EDT). Any thread. */
    public void addLifecycleListener(LifecycleListener l)
    {
        listeners.add(Objects.requireNonNull(l, "listener"));
    }

    /** Removes a listener added with {@link #addLifecycleListener}. Any thread. */
    public void removeLifecycleListener(LifecycleListener l)
    {
        listeners.remove(l);
    }

    /** True while the panel is paused (off screen, or paused by the host). Any thread. */
    public boolean isPaused()
    {
        return lifecycleState == PanelLifecycle.State.PAUSED;
    }

    /** True while the host has asked for the panel to stay paused ({@link #pause()}), on screen or not. EDT. */
    boolean hostWantsPaused()
    {
        return !lifecycle.hostResumed();
    }

    /** True after {@link #destroy()}. Any thread. */
    public boolean isDestroyed()
    {
        return lifecycleState == PanelLifecycle.State.DESTROYED;
    }

    /** How many times the panel has paused so far. Any thread. */
    public int pauseCount()
    {
        return pauses;
    }

    /** How many times the panel has resumed so far (its first show counts). Any thread. */
    public int resumeCount()
    {
        return resumes;
    }

    /**
     * Events dropped because the paused panel's queue was full (#186): each overflow drops the oldest queued event
     * of the same budget, whether the count or the byte cap was reached (#226; the plugin's events and host events
     * have separate budgets, see {@link Builder#pausedQueueMaxBytes} and {@link Builder#pausedHostEventBudget}). An
     * event too large for its byte cap on its own is dropped and counted too.
     * Events queued and delivered on resume, a "latest only" value replaced by a newer one, and events discarded
     * because the page was replaced or the panel destroyed are not counted. (Before 0.2 every event sent while paused
     * was dropped and counted here.) Any thread.
     */
    public long eventsDroppedWhilePaused()
    {
        return injector.droppedWhilePaused();
    }

    /** Events queued for the panel's resume right now (#186). Any thread. */
    int pausedQueueSize()
    {
        return injector.pausedQueueSize();
    }

    /** Bytes queued right now for the plugin's events ({@code host} false) or host events (#226). Any thread. */
    long pausedQueueBytes(boolean host)
    {
        return injector.pausedQueueBytes(host);
    }

    /**
     * True while the panel still references its bridges (the core bridge, custom bridges and the runtime's
     * {@code window._takxPanel} object), so until {@link #destroy()}, with or without a core bridge (#188). Any thread.
     */
    public boolean holdsBridge()
    {
        return injector.holdsBridge();
    }

    /**
     * Destroys the panel: releases the WebView (the page is blanked and the WebView dropped from the panel), the
     * reference to the bridge object, and this panel's hold on the plugin's asset server (the server keeps running,
     * so the plugin's next panel gets the same origin). Async bridge calls still pending are cancelled (interrupted,
     * their results dropped) and the panel's hold on the plugin's bridge executor is released: the plugin's last
     * panel shuts it down, without waiting for it (#189). Only the host calls it, from its {@code stop()}, after
     * removing the panel from TAKX; nothing in the runtime does. EDT; idempotent. Never calls
     * {@code Platform.exit()}: the FX runtime is shared by every plugin and can't be restarted in this JVM.
     * <p>
     * State the page saves in its last second may not reach disk (WebKit writes {@code localStorage} on a ~1 s
     * timer; #6).
     */
    public void destroy()
    {
        requireEdt("destroy()");
        if (!lifecycle.destroy()) return;
        sync();
        removeHierarchyListener(showingListener);
        UIManager.removePropertyChangeListener(scaleListener);
        removePropertyChangeListener("graphicsConfiguration", scaleListener);
        watchUiScale(null);
        disposedForFx = true;
        hostEvents.destroy();
        ThemeWatcher.unregister(injector);
        injector.release();
        if (devWait != null) devWait.close();
        if (hostProblem != null)
        {
            destroyHostProblemPanel();
            return;
        }
        Platform.runLater(new Fx()::releaseView);
        assets.close();
        if (!RuntimeBuildInfo.RELEASE) PanelRegistry.remove(this);
        PanelNames.release(owner, panelName);
        claim.panelClosed();
        ReactiveRuntime.log.info("[takx-reactive] {}: panel destroyed (paused {}x, resumed {}x)", owner, pauses,
                resumes);
    }

    /**
     * Same as {@link #destroy()}.
     *
     * @deprecated use {@link #destroy()}; kept until the branches written against the #6 name are merged.
     */
    @Deprecated
    public void dispose()
    {
        destroy();
    }

    /** EDT: Swing reports the panel's showing state changed. */
    /**
     * The zoom of this panel's WebView: how many Swing px one CSS px of its page takes. TAKX's UI scale (FlatLaf's user
     * scale factor; 1 for another look and feel), or {@code -Dtakx.reactive.zoom.<plugin id>} if set
     * (#155). A Java2D scale is not in it: the {@code JFXPanel} renders at that by itself.
     * Any thread.
     */
    public double uiZoom()
    {
        return zoom;
    }

    /** Where {@link #uiZoom()} came from, for logs and diagnostics. Any thread. */
    public String uiZoomSource()
    {
        return zoomSource;
    }

    /**
     * EDT: reads TAKX's UI scale (or the plugin's override) and, if it changed, hands it to the WebView on the FX
     * thread and to the theme's font size. Never waits on the FX thread (BHV-TX-04).
     */
    private void refreshZoom()
    {
        if (lifecycleState == PanelLifecycle.State.DESTROYED) return;
        watchUiScale(UiZoom.flatLafUiScaleClass());
        final UiZoom.Reading r = UiZoom.read(owner, System::getProperty, UiZoom::flatLafUserScale);
        final boolean first = "not read yet".equals(zoomSource);
        final boolean changed = r.zoom() != zoom;
        zoomSource = r.source();
        if (!first && !changed) return;
        zoom = r.zoom();
        injector.setZoom(r.zoom());
        final java.awt.GraphicsConfiguration gc = getGraphicsConfiguration();
        ReactiveRuntime.log.info("[takx-reactive] {}: page zoom {} ({}; Java2D scale {})", owner, r.zoom(), r.source(),
                gc == null ? "not on screen yet" : gc.getDefaultTransform().getScaleX());
        if (first) return; // createWebView applies it; the constructor sets the preferred size
        applyPreferredSize();
        revalidate();
        final double z = r.zoom();
        Platform.runLater(() -> {
            final WebView v = view;
            if (v != null && !disposedForFx) v.setZoom(z);
        });
    }

    /** EDT: the preferred size, {@link Builder#preferredSize} in CSS px, in Swing px at the current zoom. */
    private void applyPreferredSize()
    {
        setPreferredSize(new Dimension((int) Math.round(cssWidth * zoom), (int) Math.round(cssHeight * zoom)));
    }

    /** EDT: listens to FlatLaf's {@code UIScale} class {@code c} (null: none), instead of the one before. */
    private void watchUiScale(Class<?> c)
    {
        if (c == watchedUiScale) return;
        if (watchedUiScale != null) UiZoom.listen(watchedUiScale, scaleListener, false);
        watchedUiScale = c != null && UiZoom.listen(c, scaleListener, true) ? c : null;
    }

    private void hierarchyChanged(HierarchyEvent e)
    {
        if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) == 0) return;
        lifecycle.showing(isShowing());
        sync();
    }

    /** EDT. Applies the lifecycle's state to the event gate and the cross-thread mirrors. */
    private void sync()
    {
        if (fxPanel != null) injector.setPaused(lifecycle.eventsBlocked()); // none: no JavaFX to hand events to
        // A paused panel's waiting page doesn't probe the dev server; a resume re-arms it (#77). Never waits.
        if (devWait != null) devWait.setPaused(lifecycle.eventsBlocked());
        lifecycleState = lifecycle.state();
        pauses = lifecycle.pauses();
        resumes = lifecycle.resumes();
    }

    private static void requireEdt(String what)
    {
        if (!SwingUtilities.isEventDispatchThread()) throw new IllegalStateException(what + " must run on the EDT");
    }

    /** Where the panel is now, for the log: its window and nearest docking-frames station. EDT. */
    private String where()
    {
        final Window w = SwingUtilities.getWindowAncestor(this);
        String dock = null;
        for (Component c = getParent(); c != null && dock == null; c = c.getParent())
        {
            final String n = c.getClass().getSimpleName();
            if (n.contains("Station") || n.contains("Flap") || n.contains("Screen")) dock = n;
        }
        return "window=" + (w == null ? "none" : w.getClass().getSimpleName()) + ", dock=" + dock;
    }

    /** Runs on the EDT, inside the lifecycle calls above. */
    private final class LifecycleEffects implements PanelLifecycle.Effects
    {
        @Override
        public void paused(PanelLifecycle.Cause cause)
        {
            // Tell the page before the gate closes; the visibility event itself is never gated.
            if (fxPanel != null)
            {
                injector.emitVisibility(VISIBLE_EVENT, false);
                injector.setPaused(true);
            }
            ReactiveRuntime.log.info("[takx-reactive] {}: panel paused ({}, pause #{}; {})", owner,
                    cause.name().toLowerCase(), lifecycle.pauses(), where());
            for (LifecycleListener l : listeners) call(l::paused);
        }

        @Override
        public void resumed(PanelLifecycle.Cause cause)
        {
            // Visibility first, then open the gate: the page sees dropDownVisible true before the events queued while
            // paused (#186), which setPaused(false) delivers on the JavaFX thread right after it.
            if (fxPanel != null)
            {
                injector.emitVisibility(VISIBLE_EVENT, true);
                injector.setPaused(false);
            }
            ReactiveRuntime.log.info("[takx-reactive] {}: panel resumed ({}, resume #{}; {})", owner,
                    cause.name().toLowerCase(), lifecycle.resumes(), where());
            for (LifecycleListener l : listeners) call(l::resumed);
        }

        @Override
        public void destroyed()
        {
            for (LifecycleListener l : listeners) call(l::destroyed);
        }

        private void call(Runnable r)
        {
            try
            {
                r.run();
            } catch (RuntimeException e)
            {
                ReactiveRuntime.log.warn("[takx-reactive] {}: lifecycle listener failed", owner, e);
            }
        }
    }

    /**
     * Starts a panel for an app plugin.
     *
     * @param owner  the plugin's id ({@code [a-z0-9._-]}, at most 64; unique per plugin; not {@code takx} or
     *               {@code unknown}, which the runtime reserves): its host event namespace; tags its log and console lines, and keys
     *               its asset server, origin and WebView storage. Keep it the same across versions of the plugin,
     *               or the page's localStorage starts empty.
     * @param anchor a class of the app plugin; its class loader supplies the bundled {@code web/} files
     */
    public static Builder builder(String owner, Class<?> anchor)
    {
        return new Builder(owner, anchor.getClassLoader());
    }

    /** Builds a {@link ReactivePanel}. */
    public static final class Builder
    {
        private final String owner;
        private final ClassLoader loader;
        private String webRoot = "web";
        private Object bridge;
        private final BridgeNames custom = new BridgeNames();
        private String panelName;
        private int width = 460;
        private int height = 900;
        private ConsoleRouter.Sink consoleSink = ConsoleRouter.LOG;
        private int pausedQueueCapacity = DEFAULT_PAUSED_QUEUE_CAPACITY;
        private long pausedQueueMaxBytes = DEFAULT_PAUSED_QUEUE_MAX_BYTES;
        private int pausedHostEventCapacity = DEFAULT_PAUSED_HOST_EVENT_CAPACITY;
        private long pausedHostEventMaxBytes = DEFAULT_PAUSED_HOST_EVENT_MAX_BYTES;
        private final java.util.Set<String> latestOnly = new java.util.LinkedHashSet<>();
        private final java.util.Map<String, Routes.Route> routes = new java.util.LinkedHashMap<>();

        private Builder(String owner, ClassLoader loader)
        {
            if (!RuntimeData.validId(owner))
            {
                throw new IllegalArgumentException("owner must match [a-z0-9._-]{1,64}: " + owner);
            }
            if (HostEventRules.RESERVED_IDS.contains(owner))
            {
                // A panel must never be stamped from: "takx" on the host event bus, nor share the console's
                // fallback tag (#30, reserved plugin ids).
                throw new IllegalArgumentException("owner " + owner + " is reserved by the runtime "
                        + HostEventRules.RESERVED_IDS);
            }
            this.owner = owner;
            this.loader = Objects.requireNonNull(loader, "class loader");
        }

        /**
         * Folder of the bundle in the plugin jar (default {@code web}); its {@code index.html} is loaded. Each root
         * gets its own server and origin (so its own localStorage) under the plugin's data folder.
         */
        public Builder webRoot(String root)
        {
            if (!RuntimeData.validRoot(root)) throw new IllegalArgumentException("invalid web root: " + root);
            this.webRoot = root;
            return this;
        }

        /**
         * The core bridge, exposed to the page as {@code window._takx}: a JS object with one function per
         * {@link BridgeMethod} method of {@code bridge}, never the object itself (#187). The functions call it on the
         * JavaFX thread (an async method on the plugin's bridge threads, #189). The panel keeps a strong reference to it. A {@link PanelBridge} (the takx-reactive bridge) has
         * its version checked against the runtime's before the page loads.
         * <p>
         * <b>Optional</b> (#188). It is what {@code @takx-reactive/sdk} calls ({@code new TakxBridge(programEnvironment)}):
         * the map, markers, CoT, preferences and the host event bus. A page that needs only the plugin's own
         * bridges leaves it out, and then has no {@code window._takx} at all:
         * <pre>{@code
         * panel = ReactivePanel.builder(PLUGIN_ID, MyPlugin.class)
         *         .addBridge("_auth", authBridge)   // window._auth
         *         .addBridge("_api", apiBridge)     // window._api
         *         .build();                         // no window._takx
         * }</pre>
         * Without it the page still gets {@code window._takxPanel}, its custom bridges, {@code takxready} and every
         * {@link ReactivePanel#emit} event; the SDK's host functions throw {@code NoCoreBridgeError} and its hooks
         * return their empty values. The version check then reads the takx-reactive bridge jar the plugin carries
         * (see {@link #build()}).
         *
         * @throws IllegalArgumentException {@code bridge} marks a method that can't be exposed ({@link BridgeMethod})
         */
        public Builder bridge(Object bridge)
        {
            Objects.requireNonNull(bridge, "bridge");
            BridgeSurface.of(bridge.getClass()); // a bad mark fails here, with the plugin's stack
            this.bridge = bridge;
            return this;
        }

        /**
         * Adds a custom bridge: {@code bridge} is exposed to this panel's page as {@code window.<name>}, next to
         * {@code window._takx}. The name is explicit and used as given, never derived from the class name, so
         * minification and package names can't change it (rixau/atak-reactive#81;
         * #10).
         * <ul>
         *   <li>{@code name} must be an ASCII JS identifier ({@code [A-Za-z_$][A-Za-z0-9_$]*}, at most 64
         *   characters) and not reserved: not {@code _takx}, {@code _takxPanel}, {@code __atakBridge} or
         *   {@code _atak}, nothing starting with {@code _takx}, {@code __takx} or {@code __atak}, no JS reserved
         *   word, no {@code Object.prototype} member ({@code __proto__}, {@code constructor}, {@code toString}, ...)
         *   and no browser global such as {@code window}, {@code location} or {@code fetch}.</li>
         *   <li>A name can be registered once per panel; a second {@code addBridge} with it throws. Nothing is
         *   ever replaced.</li>
         *   <li>Bridges belong to this panel: another panel (of this or another plugin) using the same name has its
         *   own object, and neither page sees the other's.</li>
         *   <li>{@code bridge} must be an instance of a named public class. The panel keeps a strong reference to it
         *   until {@link ReactivePanel#destroy()} and sets its page object on every page load, after
         *   {@code window._takx} and before {@code takxready}, only into a page on the panel's own origin. If the page
         *   won't take it (a throwing or read-only {@code window.<name>}), that is logged as an error and everything
         *   else is still injected.</li>
         *   <li><b>The page can call only the methods marked {@link BridgeMethod}</b> (#187). {@code window.<name>} is
         *   a frozen JS object with one function per marked method, never {@code bridge} itself: unmarked public
         *   methods, public fields and everything inherited from {@code Object} ({@code getClass()} included) are
         *   unreachable, and a method's result reaches the page only as a string, number, boolean or null. A mark on
         *   an interface method covers its implementations. A bridge with no marked method logs a warning naming it
         *   when the panel is built; each panel logs every bridge's methods at its first injection.
         *   {@link BridgeMethods#exposedBy} lists them for a unit test.</li>
         *   <li>Marked methods run on the JavaFX thread, which every panel shares: keep them short. A method that does
         *   network I/O or anything else that can block is {@code @BridgeMethod(async = true)} (#189): the page gets a
         *   {@code Promise} and the method runs on the plugin's bridge threads, with a timeout
         *   ({@link BridgeMethod#async()}). <b>Never call AWT</b> ({@code java.awt.Desktop}, {@code Toolkit},
         *   {@code JOptionPane}) <b>or blocking I/O from a synchronous method</b>: it can freeze all of TAKX (#147); a
         *   slow synchronous call is logged by the runtime's slow-call watchdog (#190; README, "Custom bridges").</li>
         * </ul>
         *
         * @throws IllegalArgumentException the name is invalid, reserved or already used on this panel, the object
         *                                  isn't of a named public class, or it marks a method that can't be exposed
         *                                  ({@link BridgeMethod})
         */
        public Builder addBridge(String name, Object bridge)
        {
            if (bridge != null) BridgeSurface.of(bridge.getClass()); // a bad mark fails here, with the plugin's stack
            custom.add(name, bridge);
            return this;
        }

        /**
         * This panel's name within the plugin, for its console tag {@code [console:<owner>/<name>]}
         * ({@code [a-z0-9._-]}, at most 64). Default: the web root. Two live panels of a plugin never share a tag
         * ({@link ReactivePanel#panelName()}).
         */
        public Builder panelName(String name)
        {
            if (!RuntimeData.validId(name)) throw new IllegalArgumentException("panel name must match [a-z0-9._-]{1,64}: " + name);
            this.panelName = name;
            return this;
        }

        /**
         * Preferred size in CSS px of the page (default 460 x 900): in Swing px it is this times the panel's zoom
         * ({@link ReactivePanel#uiZoom()}), so a panel takes the same share of a scaled TAKX as of an unscaled one.
         */
        public Builder preferredSize(int width, int height)
        {
            this.width = width;
            this.height = height;
            return this;
        }

        /**
         * How many events the panel queues while it is paused (#186; default {@value ReactivePanel#DEFAULT_PAUSED_QUEUE_CAPACITY},
         * at most {@value ReactivePanel#MAX_PAUSED_QUEUE_CAPACITY}). They are delivered in order when it resumes,
         * after {@code dropDownVisible true}. When the queue is full the oldest queued event is dropped and counted
         * in {@link ReactivePanel#eventsDroppedWhilePaused()}. Events named in {@link #latestOnlyWhilePaused} don't
         * count toward it. {@code 0} queues nothing: every event the plugin sends while paused is dropped, as in 0.1.
         * The queued events' size is capped too ({@link #pausedQueueMaxBytes}). Host events (the host event bus) don't
         * count toward either: they have their own budget ({@link #pausedHostEventBudget}), so they never push the
         * plugin's events out (#226).
         *
         * @throws IllegalArgumentException {@code capacity} is negative or above the maximum
         */
        public Builder pausedQueueCapacity(int capacity)
        {
            if (capacity < 0 || capacity > MAX_PAUSED_QUEUE_CAPACITY)
            {
                throw new IllegalArgumentException("pausedQueueCapacity must be 0.." + MAX_PAUSED_QUEUE_CAPACITY
                        + ": " + capacity);
            }
            this.pausedQueueCapacity = capacity;
            return this;
        }

        /**
         * How many bytes of the plugin's own events the panel queues while it is paused (#226; default
         * {@value ReactivePanel#DEFAULT_PAUSED_QUEUE_MAX_BYTES} bytes, 8 MiB; {@value ReactivePanel#MIN_PAUSED_QUEUE_MAX_BYTES}
         * to {@value ReactivePanel#MAX_PAUSED_QUEUE_MAX_BYTES}). An event's size is the UTF-8 size of the script that
         * delivers it: its name and JSON as escaped JS string literals (quotes and backslashes count twice, {@code <} and
         * {@code >} six times; typical JSON about 1.2–1.5 times its raw size) and about 300 bytes. When a new event doesn't fit, the oldest queued events
         * are dropped until it does, and counted in {@link ReactivePanel#eventsDroppedWhilePaused()}, as for
         * {@link #pausedQueueCapacity}; an event larger than the cap on its own is dropped and counted. Events named in
         * {@link #latestOnlyWhilePaused} don't count toward it; host events have their own budget
         * ({@link #pausedHostEventBudget}).
         *
         * @throws IllegalArgumentException {@code maxBytes} is outside the range
         */
        public Builder pausedQueueMaxBytes(long maxBytes)
        {
            BridgeInjector.requireBytes("pausedQueueMaxBytes", maxBytes);
            this.pausedQueueMaxBytes = maxBytes;
            return this;
        }

        /**
         * The budget of host events (the host event bus, other plugins' publishes) queued while the panel is paused
         * (#226): at most {@code capacity} events (default {@value ReactivePanel#DEFAULT_PAUSED_HOST_EVENT_CAPACITY},
         * 0 to {@value ReactivePanel#MAX_PAUSED_QUEUE_CAPACITY}) and {@code maxBytes} bytes (default
         * {@value ReactivePanel#DEFAULT_PAUSED_HOST_EVENT_MAX_BYTES}, 2 MiB; the range of {@link #pausedQueueMaxBytes}).
         * Separate from the plugin's own budget: a flood of host events drops only older host events, never the
         * plugin's queued events, and the reverse. Overflow drops the oldest host event and is counted in
         * {@link ReactivePanel#eventsDroppedWhilePaused()}. {@code capacity 0} drops every host event sent while
         * paused.
         *
         * @throws IllegalArgumentException a value is outside its range
         */
        public Builder pausedHostEventBudget(int capacity, long maxBytes)
        {
            if (capacity < 0 || capacity > MAX_PAUSED_QUEUE_CAPACITY)
            {
                throw new IllegalArgumentException("pausedHostEventBudget capacity must be 0.."
                        + MAX_PAUSED_QUEUE_CAPACITY + ": " + capacity);
            }
            BridgeInjector.requireBytes("pausedHostEventBudget maxBytes", maxBytes);
            this.pausedHostEventCapacity = capacity;
            this.pausedHostEventMaxBytes = maxBytes;
            return this;
        }

        /**
         * Events that keep only their latest value while the panel is paused (#186): for a state-like event (sign-in
         * status, a selection, a connection state) a newer emit replaces the queued one, so on resume the page gets
         * just the current value, at the position of that last emit. Each such name takes one slot, never counts
         * toward {@link #pausedQueueCapacity} and is never dropped by its overflow. Applies only while paused; a
         * {@code deliverIf} is checked for the kept value when it is delivered. Can be called more than once; names
         * add up.
         *
         * @throws IllegalArgumentException a name is null, empty, or reserved for the runtime ({@code __takx...})
         */
        public Builder latestOnlyWhilePaused(String... events)
        {
            for (String e : Objects.requireNonNull(events, "events"))
            {
                if (e == null || e.isEmpty()) throw new IllegalArgumentException("event name is null or empty");
                BridgeInjector.refuseReserved(e);
                latestOnly.add(e);
            }
            return this;
        }

        /**
         * Serves {@code prefix} on the panel's asset server with {@code handler} (#227): the page loads the plugin's own
         * sub-resources from its own origin, for example an image the plugin fetches with its credential, which never
         * reaches the page:
         * <pre>{@code
         * panel = ReactivePanel.builder(PLUGIN_ID, MyPlugin.class)
         *         .addRoute("/x/icon/", req -> {            // a route thread, never the JavaFX thread or the EDT
         *             if (!req.path().matches("[0-9]{1,9}")) return RouteResponse.notFound();
         *             final byte[] png = api.fetchIcon(req.path()); // with the plugin's session, in Java
         *             return png == null ? RouteResponse.notFound() : RouteResponse.ok("image/png", png);
         *         })
         *         .build();
         * // the page: <img src="x/icon/42">  (relative to index.html)
         * }</pre>
         * <ul>
         *   <li><b>Prefix:</b> starts and ends with {@code /}, one or more segments of {@code [A-Za-z0-9._-]} (not
         *   {@code .} or {@code ..}), at most 128 characters; not {@code /} and nothing under {@code /__takx}, the
         *   runtime's. It is relative to the bundle's {@code index.html}: {@code /x/icon/} answers
         *   {@code http://127.0.0.1:<port>/<session token>/x/icon/...}. The longest matching prefix wins, and a route
         *   wins over the bundle's files under its prefix. A prefix can be added once per builder.</li>
         *   <li><b>Requests:</b> only after the asset server's session-token check, so other local processes still
         *   get {@code 403}. Only {@code GET} and {@code HEAD} reach the handler (others: {@code 405}). The handler
         *   gets the method, the path below the prefix and the raw query ({@link RouteRequest}); a path with
         *   {@code .}/{@code ..} or empty segments, backslashes or control characters is {@code 400} without calling
         *   it.</li>
         *   <li><b>Responses</b> ({@link RouteResponse}): status, content type and body only. The handler can't set
         *   headers or redirect, and can't serve JavaScript; at most {@link ReactivePanel#MAX_ROUTE_BODY_BYTES} bytes.
         *   Every response gets the asset server's headers, with a stricter policy than the page's: a route document
         *   (HTML, SVG) opened in a frame is sandboxed with no script; the navigation lock refuses to open a route
         *   as the panel's page, and the bridges are never injected into one. Use routes for images, fonts, media,
         *   styles and data the page fetches.</li>
         *   <li><b>Threads:</b> the handler runs on the asset server's route threads
         *   ({@value ReactivePanel#ROUTE_THREADS}, named {@code takx-reactive-<plugin id>-route-N}), never on the
         *   JavaFX thread, the EDT or the threads serving the bundle, so it may do network I/O. A handler that doesn't
         *   answer within {@value ReactivePanel#DEFAULT_ROUTE_TIMEOUT_MILLIS} ms (see
         *   {@link #addRoute(String, RouteHandler, java.time.Duration)}) gets {@code 504} and is interrupted; with
         *   every thread busy and {@value ReactivePanel#ROUTE_QUEUE} requests waiting, the next is {@code 503}; a handler that
         *   throws gets {@code 500}. Each is logged with the plugin and prefix, the request path's session token
         *   redacted; the query is never logged.</li>
         *   <li><b>Lifetime:</b> panels with the same web root share one asset server, so a route is served to all
         *   their pages while the panel that added it lives. Two such panels may add one prefix only with the same
         *   handler object and timeout ({@link #build()} throws otherwise). When the panel is destroyed its routes
         *   go: the server, kept for the rest of the TAKX run, holds no handler of a stopped plugin, and requests
         *   for the prefix fall through to the bundle ({@code 404}).</li>
         *   <li><b>Dev server:</b> with a dev-server override the page's origin is the dev server's, so a relative
         *   route URL doesn't reach the asset server.</li>
         * </ul>
         *
         * @throws IllegalArgumentException the prefix is invalid, reserved or already added to this builder
         */
        public Builder addRoute(String prefix, RouteHandler handler)
        {
            return addRoute(prefix, handler, java.time.Duration.ofMillis(DEFAULT_ROUTE_TIMEOUT_MILLIS));
        }

        /**
         * {@link #addRoute(String, RouteHandler)} with its own timeout: 1 ms to
         * {@value ReactivePanel#MAX_ROUTE_TIMEOUT_MILLIS} ms.
         *
         * @throws IllegalArgumentException as there, or the timeout is out of range
         */
        public Builder addRoute(String prefix, RouteHandler handler, java.time.Duration timeout)
        {
            Objects.requireNonNull(handler, "handler");
            Objects.requireNonNull(timeout, "timeout");
            final long ms;
            try
            {
                ms = timeout.toMillis();
            } catch (ArithmeticException e)
            {
                throw new IllegalArgumentException("route timeout out of range: " + timeout);
            }
            final Routes.Route r = new Routes.Route(prefix, handler, ms);
            if (routes.containsKey(prefix)) throw new IllegalArgumentException("route " + prefix + " added twice");
            routes.put(prefix, r);
            return this;
        }

        /** Tests: where console lines go instead of the TAKX log. */
        Builder consoleSink(ConsoleRouter.Sink sink)
        {
            this.consoleSink = Objects.requireNonNull(sink, "sink");
            return this;
        }

        /**
         * Creates the panel. EDT only; starts loading the page.
         * <p>
         * Every bridge is optional (#188): a panel may have a core bridge ({@link #bridge}), custom bridges
         * ({@link #addBridge}), both, or none (a page that only receives {@link ReactivePanel#emit} events and reads
         * {@code window._takxPanel}). Before the page loads, the plugin's takx-reactive version is checked against the
         * runtime's: the core bridge's {@link PanelBridge#getBridgeVersion()} if it is one, else the version of the
         * takx-reactive bridge jar ({@code dev.atakreactive:takx-bridge}) in the plugin's own jar, read through the
         * class loader of the builder's anchor class. A different major.minor shows an error page instead of the
         * plugin's page ({@link ReactivePanel#compatibility()}). A plugin with neither is not checked (a warning says
         * so). Since 0.3 the Gradle plugin bundles the runtime and the bridge at one version, so this is a backstop for a
         * jar put together another way (#304).
         */
        public ReactivePanel build()
        {
            // The JavaFX host first (#304): too old, or not there at all, gets a panel that says so instead.
            final String problem = JavaFxHost.problem();
            final ReactivePanel panel = problem == null ? new ReactivePanel(this) : new ReactivePanel(this, problem);
            if (bridge instanceof PanelBridge pb)
            {
                try
                {
                    pb.panelAttached(panel);
                } catch (RuntimeException e)
                {
                    panel.dispose();
                    throw e;
                }
            }
            return panel;
        }
    }

    /**
     * Everything of this panel whose method signatures (lambdas included) name JavaFX types (#304). AWT's Component
     * constructor reflects over every declared method of {@code ReactivePanel}, which resolves their parameter and
     * return types: in TAKX, JavaFX comes from the JavaFX host's private module, so without the host a JavaFX type in
     * one of them would make every panel fail with {@code NoClassDefFoundError} before the "host missing" message could
     * be shown. This inner class is only loaded on the JavaFX thread, once the host is known to be there.
     */
    private final class Fx
    {
        /** FX thread. */
        void createWebView()
        {
            if (disposedForFx) return;
            final long t0 = System.nanoTime();
            final WebView v = new WebView();
            final WebEngine eng = v.getEngine();
            v.setZoom(zoom); // #155: one CSS px = TAKX's UI scale in Swing px; refreshZoom re-applies changes
            // The plugin's own WebKit storage (localStorage, IndexedDB, cookies) under ProjectData, instead of the
            // user's shared ~/.java/webview where every plugin and port would mix. Must be set before the first load.
            eng.setUserDataDirectory(webViewDir.toFile());
            // Before the first load, so it holds for every script of every page (the bundle and a dev server alike): the
            // SDK's marker that it runs inside TAKX, where it must never fall back to its mock bridge (PR #33).
            eng.setUserAgent(userAgent(eng.getUserAgent()));
            // Through the JavaFX host's one console listener, before any page can log (#304).
            ConsoleRouter.instance().registerWithHost(v, owner, panelName, navigationPolicy.origin(), consoleSink);
            eng.setOnError(ev -> ReactiveRuntime.log.warn("[takx-reactive] {}: WebEngine error: {}", owner,
                    SessionToken.redact(ev.getMessage())));
            // Before the first load: the page may only navigate within its own origin (#7).
            navigationLock = NavigationLock.install(eng, navigationPolicy, owner, pageUrl, true, devWait, routePage);
            injector.attach(eng, navigationPolicy);
            if (devRoutes != null) devRoutes.attach(eng); // tells the dev proxy where the routes are (#230)
            if (devWait != null)
            {
                devWait.attach(eng); // a dev server that doesn't answer gets the waiting page (#77)
                injector.setRuntimePage(location -> DevServerWait.sameUrl(location, devWait.waitUrl()));
            }
            eng.getLoadWorker().stateProperty().addListener((obs, old, state) -> {
                if (state == Worker.State.SUCCEEDED && eng.getLocation() != null
                        && !eng.getLocation().isEmpty())
                {
                    ReactiveRuntime.log.info("[takx-reactive] {}: page loaded {} ({} ms after panel creation)", owner,
                            NavigationLock.forLogWithoutQuery(eng.getLocation()), (System.nanoTime() - createdAt) / 1_000_000);
                }
            });
            PanelFx.show(fxPanel, v);
            view = v;
            if (!compatibility.compatible())
            {
                // The page is never loaded, so the bridge is never injected: show why instead of a blank or half-working
                // panel. The error is also in the log (checkCompatibility). loadContent has no URL to navigate to, so the
                // navigation lock allows it, as it does its own fail-closed page.
                eng.loadContent(VersionErrorPage.bridgeMismatch(owner, compatibility));
                return;
            }
            ReactiveRuntime.log.info("[takx-reactive] {}: WebView created in {} ms; loading {} (navigation locked to {}{})",
                    owner, (System.nanoTime() - t0) / 1_000_000, SessionToken.redact(pageUrl), navigationPolicy.origin(),
                    navigationLock.policyClientInstalled() ? "" : ", location guard only");
            // Fails closed: a release build doesn't load the page if the navigation lock isn't fully in place.
            navigationLock.load(eng, pageUrl, DevMode.releaseBuild());
        }

        /** FX thread: the host-problem page, static, without script. */
        void showHostProblem(String html)
        {
            if (disposedForFx) return;
            final WebView v = new WebView();
            final WebEngine eng = v.getEngine();
            eng.setJavaScriptEnabled(false);
            try
            {
                Files.createDirectories(webViewDir);
                eng.setUserDataDirectory(webViewDir.toFile()); // never the user's shared ~/.java/webview
            } catch (IOException e)
            {
                ReactiveRuntime.log.warn("[takx-reactive] {}: could not create {}: {}", owner, webViewDir, e.toString());
            }
            eng.loadContent(html);
            PanelFx.show(fxPanel, v);
            view = v;
        }

        /** FX thread, from {@link #destroy()}. */
        void releaseView()
        {
            final WebView v = view;
            view = null;
            if (v != null)
            {
                v.getEngine().load(null);
                // #119: while the page is still loading (any fetch in flight), WebPage.open doesn't load at once: it
                // posts the native open to the FX queue, and that posted call doesn't check whether the page was
                // disposed. If the WebView were collected before it ran, WebKit's Disposer could destroy the page
                // first and the deferred open would crash the JVM (SIGSEGV in WebPage.twkOpen), taking TAKX down.
                // Keep the WebView reachable until a task queued after that open has run (the FX queue is FIFO).
                // The console route stays open until then too, so what the page logs while it unloads (pagehide,
                // unload, a deferred open; #119) is still tagged with this panel and redacted by the runtime, which
                // knows its tokens exactly, instead of going to the host's unrouted fallback (#304 review).
                Platform.runLater(() -> {
                    ConsoleRouter.instance().unregister(v);
                    java.lang.ref.Reference.reachabilityFence(v);
                });
            }
            // On the FX thread: from the EDT, JFXPanel.setScene would wait for the FX thread.
            PanelFx.clear(fxPanel);
            injector.release(); // again, after createWebView has certainly finished attaching
        }

        /** FX thread, from {@link #destroyHostProblemPanel()}. */
        void releaseHostProblemView()
        {
            final WebView v = view;
            view = null;
            if (v != null)
            {
                v.getEngine().load(null);
                Platform.runLater(() -> java.lang.ref.Reference.reachabilityFence(v)); // #119, as destroy() does
            }
            PanelFx.clear(fxPanel);
        }
    }
}
