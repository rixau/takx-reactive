package dev.atakreactive.takx.fixture.arsenal;

import dev.atakreactive.takx.runtime.ReactiveDocking;
import dev.atakreactive.takx.runtime.ReactivePanel;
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

/**
 * The Arsenal-shaped fixture (#184): a plugin shaped like a real third-party store plugin (#157). Built outside the
 * {@code init} scaffold against the published artifacts, its page uses only its own bridges (no SDK), and its bridges
 * do network I/O against {@link FakeApi}, which this plugin runs on loopback in TAKX's own process.
 *
 * <ul>
 *   <li>{@code window._authBridge}: {@link AuthBridge}, an async sign-in (#189) whose state is also pushed as an
 *   event.</li>
 *   <li>{@code window._apiBridge}: {@link ApiBridge}, a short synchronous request and a long async one (#189).</li>
 *   <li>The route {@code /x/icon/}: {@link IconRoute}, an image that needs the session, fetched in Java and served on
 *   the panel's own origin (#227, #230), so the page shows it with a plain relative {@code <img src>}.</li>
 *   <li>{@code window._storeBridge}: {@link StoreBridge}, the store (#231): installs plugins from its catalog into
 *   TAKX's {@code plugins/} and hot-loads them through {@code TakxPlugins}, and reports its own jar and TAKX's
 *   deployed jars.</li>
 * </ul>
 * No core bridge (#188): the panel registers only these two, so its page has no {@code window._takx} and no map,
 * marker, CoT or preference API. The plugin still carries the takx-reactive bridge jar, which is what the runtime checks
 * its version against.
 * <p>
 * It landed with the 0.1 workarounds a real plugin needed, each marked {@code WORKAROUND(#N)}; each 0.2 ticket that
 * replaced one changed the fixture to the supported API (fixtures/arsenal-shaped/README.md lists them). No test code:
 * fixtures/arsenal-shaped/e2e drives the page from outside through the panel test hook.
 */
@AppPlugin(
        spec = @PluginSpecification(
                family = ArsenalShapedPlugin.FAMILY,
                type = ArsenalShapedPlugin.TYPE,
                version = TakxReactiveBuildInfo.VERSION,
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
    static final String STORE_BRIDGE = "_storeBridge";
    /** Events pushed to the page. */
    static final String AUTH_EVENT = "fixture-auth";

    static final Logger log = LoggerFactory.getLogger(PLUGIN_ID);

    private final IUISpaceManager uiSpaceManager;

    private FakeApi api;
    private AuthState auth;
    private StoreBridge store;
    private volatile ReactivePanel panel; // created and destroyed on the EDT

    @Inject
    public ArsenalShapedPlugin(IUISpaceManager uiSpaceManager)
    {
        this.uiSpaceManager = uiSpaceManager;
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
        if (auth == null) auth = new AuthState();
        if (store == null)
        {
            try
            {
                store = StoreBridge.forTakx();
            } catch (IOException e)
            {
                log.error("[arsenal-shaped] the store's catalog could not be read", e);
                return;
            }
        }
        log.info("[arsenal-shaped] {} start(), fake API at {}", TakxReactiveBuildInfo.VERSION, api.baseUrl());
        SwingUtilities.invokeLater(this::showPanel);
    }

    /** EDT. */
    private void showPanel()
    {
        if (panel != null) return;
        final ApiClient client = new ApiClient(api.baseUrl(), auth);
        // Long calls are async bridge methods (#189): the runtime runs them on the plugin's bridge threads, so the
        // plugin needs no worker pool of its own.
        final AuthBridge authBridge = new AuthBridge(client, auth);
        final ApiBridge apiBridge = new ApiBridge(client);
        final StoreBridge storeBridge = store;
        final ReactivePanel p = ReactivePanel.builder(PLUGIN_ID, ArsenalShapedPlugin.class)
                // The session state is state-like: while the panel is hidden only its latest value is kept (#186).
                .latestOnlyWhilePaused(AUTH_EVENT)
                // Custom bridges only (#188): no .bridge(new TakxBridge(...)), so the page has no window._takx.
                .addBridge(AUTH_BRIDGE, authBridge)
                .addBridge(API_BRIDGE, apiBridge)
                .addBridge(STORE_BRIDGE, storeBridge)
                // The session-protected icon (#230): <img src="x/icon/fixture"> in the page, fetched here with the
                // session. Replaces 0.1's base64 data: URI over the bridge (#149).
                .addRoute(IconRoute.PREFIX, new IconRoute(client))
                .build();
        authBridge.attach(p);
        storeBridge.attach(p);
        final URL icon = ArsenalShapedPlugin.class.getClassLoader().getResource("icons/fixture.png");
        ReactiveDocking.dock(uiSpaceManager, p, TITLE, icon);
        panel = p;
        log.info("[arsenal-shaped] panel docked at {}", p.origin());
    }

    @Override
    public void stop()
    {
        log.info("[arsenal-shaped] stop()");
        final FakeApi a = api;
        api = null;
        if (a != null) a.close();
        final StoreBridge s = store;
        store = null;
        if (s != null) s.close();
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
}
