package dev.atakreactive.takx.fixture.arsenal;

import dev.atakreactive.takx.bridge.TakxBridge;
import dev.atakreactive.takx.runtime.ReactiveDocking;
import dev.atakreactive.takx.runtime.ReactivePanel;
import gov.takx.api.configuration.IProgramEnvironment;
import gov.takx.api.plugin.annotations.AppPlugin;
import gov.takx.api.plugin.annotations.PluginDependency;
import gov.takx.api.plugin.annotations.PluginDescriptor;
import gov.takx.api.plugin.annotations.PluginSpecification;
import gov.takx.api.plugin.app.AAppPlugin;
import gov.takx.api.plugin.support.SupportedPlatformVersion;
import gov.takx.api.ui.IUISpaceManager;
import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.SwingUtilities;
import java.io.IOException;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The Arsenal-shaped fixture (#184): a plugin shaped like a real third-party store plugin (#157). Built outside the
 * {@code init} scaffold against the published artifacts, its page uses only its own bridges (no SDK), and its bridges
 * do network I/O against {@link FakeApi}, which this plugin runs on loopback in TAKX's own process.
 *
 * <ul>
 *   <li>{@code window._authBridge}: {@link AuthBridge}, sign-in whose result arrives later as an event.</li>
 *   <li>{@code window._apiBridge}: {@link ApiBridge}, a short synchronous request, a long one on a worker thread, and
 *   an image as a {@code data:} URI.</li>
 *   <li>{@code window._fixtureDock}: {@link DockBridge}, hides and shows the panel the way a person does from TAKX's
 *   dock, because the panel test hook can't (yet) do that from outside.</li>
 * </ul>
 * It carries the 0.1 workarounds a real plugin needs, each marked {@code WORKAROUND(#N)} with the ticket that is
 * expected to remove it (fixtures/arsenal-shaped/README.md lists them). No test code: fixtures/arsenal-shaped/e2e
 * drives the page from outside through the panel test hook.
 */
@AppPlugin(
        spec = @PluginSpecification(
                family = ArsenalShapedPlugin.FAMILY,
                type = ArsenalShapedPlugin.TYPE,
                version = FixtureBuildInfo.VERSION,
                iconPath = "icons/fixture.png",
                minimumSupportedVersion = SupportedPlatformVersion.V5_8),
        descriptor = @PluginDescriptor(
                name = ArsenalShapedPlugin.TYPE,
                description = "takx-reactive test fixture shaped like a store plugin",
                longDescription = "takx-reactive's Arsenal-shaped fixture: custom bridges only, network I/O against "
                        + "a loopback fake API, driven from outside through the panel test hook."))
@PluginDependency("plugin.takx-reactive-runtime")
public class ArsenalShapedPlugin extends AAppPlugin
{
    static final String FAMILY = "dev.atakreactive.takx.fixture.arsenal";
    static final String TYPE = "Arsenal-shaped fixture";
    /** takx-reactive's plugin id: the panel's origin, its storage and its log tag. */
    static final String PLUGIN_ID = "arsenal-shaped";
    static final String TITLE = "Arsenal-shaped fixture";

    /** The JS names the page reads (web/src/bridge-contract.json). */
    static final String AUTH_BRIDGE = "_authBridge";
    static final String API_BRIDGE = "_apiBridge";
    static final String DOCK_BRIDGE = "_fixtureDock";
    /** Events pushed to the page. */
    static final String AUTH_EVENT = "fixture-auth";
    static final String API_EVENT = "fixture-api";

    static final Logger log = LoggerFactory.getLogger(PLUGIN_ID);

    private final IUISpaceManager uiSpaceManager;
    private final IProgramEnvironment programEnvironment;

    private FakeApi api;
    private ExecutorService workers;
    private AuthState auth;
    private volatile ReactivePanel panel; // created and destroyed on the EDT

    @Inject
    public ArsenalShapedPlugin(IUISpaceManager uiSpaceManager, IProgramEnvironment programEnvironment)
    {
        this.uiSpaceManager = uiSpaceManager;
        this.programEnvironment = programEnvironment;
    }

    @Override
    public void start()
    {
        try
        {
            if (api == null) api = FakeApi.start();
        } catch (IOException e)
        {
            log.error("[arsenal-shaped] the fake API did not start", e);
            return;
        }
        if (workers == null || workers.isShutdown()) workers = Executors.newFixedThreadPool(2, daemonThreads());
        if (auth == null) auth = new AuthState();
        log.info("[arsenal-shaped] {} start(), fake API at {}", FixtureBuildInfo.VERSION, api.baseUrl());
        SwingUtilities.invokeLater(this::showPanel);
    }

    /** EDT. */
    private void showPanel()
    {
        if (panel != null) return;
        final ApiClient client = new ApiClient(api.baseUrl(), auth);
        final AuthBridge authBridge = new AuthBridge(client, auth, workers);
        final ApiBridge apiBridge = new ApiBridge(client, workers);
        final DockBridge dockBridge = new DockBridge(uiSpaceManager);
        final ReactivePanel p = ReactivePanel.builder(PLUGIN_ID, ArsenalShapedPlugin.class)
                // WORKAROUND(#151, removed by #188): the builder requires a core bridge, so the page gets TakxBridge's whole API
                // (map, markers, CoT, preferences) although it uses none of it. Removed when a panel can be built
                // with custom bridges only.
                .bridge(new TakxBridge(programEnvironment))
                .addBridge(AUTH_BRIDGE, authBridge)
                .addBridge(API_BRIDGE, apiBridge)
                .addBridge(DOCK_BRIDGE, dockBridge)
                .build();
        authBridge.attach(p);
        apiBridge.attach(p);
        dockBridge.attach(p);
        final URL icon = ArsenalShapedPlugin.class.getClassLoader().getResource("icons/fixture.png");
        ReactiveDocking.dock(uiSpaceManager, p, TITLE, icon);
        panel = p;
        log.info("[arsenal-shaped] panel docked at {}", p.origin());
    }

    @Override
    public void stop()
    {
        log.info("[arsenal-shaped] stop()");
        final ExecutorService w = workers;
        workers = null;
        if (w != null) w.shutdownNow();
        final FakeApi a = api;
        api = null;
        if (a != null) a.close();
        SwingUtilities.invokeLater(this::hidePanel);
    }

    /** EDT. */
    private void hidePanel()
    {
        final ReactivePanel p = panel;
        if (p == null) return;
        panel = null;
        uiSpaceManager.removeComponent(p);
        p.destroy();
    }

    @Override
    public void shutdown()
    {
        log.info("[arsenal-shaped] shutdown()");
    }

    private static java.util.concurrent.ThreadFactory daemonThreads()
    {
        final AtomicInteger n = new AtomicInteger();
        return r -> {
            final Thread t = new Thread(r, "arsenal-shaped-worker-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }
}
