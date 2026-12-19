package dev.atakreactive.takx.example;

import dev.atakreactive.takx.example.perf.PerfBridge;
import dev.atakreactive.takx.example.perf.PerfConfig;
import dev.atakreactive.takx.example.perf.PerfSession;
import dev.atakreactive.takx.runtime.HostEvent;
import dev.atakreactive.takx.runtime.HostEvents;
import dev.atakreactive.takx.runtime.ReactiveDocking;
import dev.atakreactive.takx.runtime.ReactivePanel;
import dev.atakreactive.takx.runtime.ReactiveRuntime;
import gov.takx.api.configuration.IProgramEnvironment;
import gov.takx.api.plugin.annotations.AppPlugin;
import gov.takx.api.plugin.annotations.PluginDependency;
import gov.takx.api.plugin.annotations.PluginDescriptor;
import gov.takx.api.plugin.annotations.PluginSpecification;
import gov.takx.api.plugin.app.AAppPlugin;
import gov.takx.api.plugin.app.IImmutableAppInstance;
import gov.takx.api.plugin.support.SupportedPlatformVersion;
import gov.takx.api.ui.IUISpaceManager;
import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.SwingUtilities;
import java.awt.Rectangle;
import java.net.URL;
import java.util.Deque;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * Example app plugin: docks a {@link ReactivePanel} showing the bundled {@code web/} page. It has no JavaFX of its
 * own: it carries its own copy of the runtime and the bridge, relocated into its package by the build (#309), and the
 * JavaFX host plugin ({@code plugin.takx-reactive-javafx}) provides OpenJFX and its once-per-process setup. The page
 * is the Home page: connection state and every version (#11).
 */
@AppPlugin(
        spec = @PluginSpecification(
                family = ExamplePlugin.FAMILY,
                type = ExamplePlugin.TYPE,
                version = ExampleBuildInfo.VERSION,
                iconPath = "icons/example.png",
                minimumSupportedVersion = SupportedPlatformVersion.V5_8),
        descriptor = @PluginDescriptor(
                name = ExamplePlugin.DISPLAY_NAME,
                description = "Example React panel for takx-reactive",
                longDescription = "Example plugin for takx-reactive: a React UI in a docked TAKX panel."))
@PluginDependency("plugin.takx-reactive-javafx")
public class ExamplePlugin extends AAppPlugin
{
    static final String FAMILY = "dev.atakreactive.takx.example";
    /** The TAKX app type: scripts, docs and tests start the example as {@code dev.atakreactive.takx.example/<TYPE>}. */
    static final String TYPE = "takx-reactive Example";
    /**
     * The {@code @PluginDescriptor} name, the name TAKX and plugin stores list the example under. Kept apart from
     * {@link #TYPE}: a store keeps the name a plugin was first published under and refuses an upload that changes it
     * (#323), while the app type stays what every {@code --app} uses.
     */
    static final String DISPLAY_NAME = "TAKX Reactive Example";
    /** Tags this plugin's log and console lines; also its results id. */
    static final String OWNER = "takx-reactive-example";
    static final String TITLE = "takx-reactive Example";
    /** The main panel's custom bridge: its JS name and its label. */
    static final String MAIN_CUSTOM_BRIDGE = "exampleMain";

    static final Logger log = LoggerFactory.getLogger(OWNER);

    /**
     * The example's Java side of the host event bus (#51): it answers every event on {@link #HOST_PING} with the same
     * payload on {@link #HOST_PONG}, published from Java, so the page sees {@code panel: null} (Test page check
     * {@code host-event-from-java}).
     */
    static final String HOST_PING = OWNER + "/java/ping";
    static final String HOST_PONG = OWNER + "/java/pong";
    /**
     * The plugin's inbox the Events page publishes on (#137, EventsPage.tsx {@code INBOX}). Its Java side listens too
     * and keeps the last {@link #INBOX_KEPT} events, so the demo checks can see the page's message arrive outside the
     * page.
     */
    static final String DEMO_INBOX = OWNER + "/inbox/demo";
    static final int INBOX_KEPT = 20;
    static final Deque<HostEvent> demoInbox = new ConcurrentLinkedDeque<>();

    /** The panel currently docked (or null) and its bridge, for the headless checks. */
    static volatile ReactivePanel currentPanel;
    static volatile ExampleBridge currentBridge;
    static volatile ExampleChecksBridge currentChecks;
    /** The Perf harness of the docked panel (#103): its page's {@code window.examplePerf}. */
    static volatile PerfSession currentPerf;

    private final IUISpaceManager uiSpaceManager;
    private final IProgramEnvironment programEnvironment;
    private ReactivePanel panel; // EDT only
    private volatile HostEvents hostEvents;

    @Inject
    public ExamplePlugin(IUISpaceManager uiSpaceManager, IProgramEnvironment programEnvironment)
    {
        this.uiSpaceManager = uiSpaceManager;
        this.programEnvironment = programEnvironment;
    }

    @Override
    public void start()
    {
        log.info("[example] {} start() on {}", ExampleBuildInfo.VERSION, Thread.currentThread().getName());
        startHostEvents();
        SwingUtilities.invokeLater(this::showPanel);
        HeadlessChecks.startOnce(this);
    }

    /** The plugin's handle on the host event bus; closed in {@link #stop()}. */
    private void startHostEvents()
    {
        if (hostEvents != null) return;
        final HostEvents h = ReactiveRuntime.hostEvents(OWNER);
        // Listeners run on the EDT; publishing from there never waits on the JavaFX thread.
        h.subscribe(HOST_PING, e -> h.publish(HOST_PONG, e.payloadJson()));
        h.subscribe(DEMO_INBOX, e -> {
            log.info("[example] {} from {} (panel {}): {}", DEMO_INBOX, e.from(), e.panel(), e.payloadJson());
            demoInbox.addFirst(e);
            while (demoInbox.size() > INBOX_KEPT) demoInbox.pollLast();
        });
        hostEvents = h;
    }

    /** EDT. */
    private void showPanel()
    {
        if (panel != null) return;
        final ExampleBridge bridge = new ExampleBridge(programEnvironment, HeadlessChecks.mainBridgeVersionOverride());
        final ExampleChecksBridge checksBridge = new ExampleChecksBridge();
        // The Perf page's channel (#103), only in a perf build (-PexamplePerf=true). TAKX's map object manager is looked
        // up only when it is needed (the native panel, removing the load's items).
        final PerfSession perf = ExampleBuildInfo.PERF ? new PerfSession(PerfConfig.from(System.getenv()), uiSpaceManager,
                () -> HeadlessChecks.takxService(gov.takx.api.mapobject.IMapObjectManager.class)) : null;
        // Custom bridges (#10): the page check channel, and one so the stop/start cycles show if destroyed panels
        // keep theirs.
        final ReactivePanel.Builder b = ReactivePanel.builder(OWNER, ExamplePlugin.class).bridge(bridge)
                .addBridge(ExampleChecksBridge.NAME, checksBridge)
                .addBridge(MAIN_CUSTOM_BRIDGE, new ExampleCustomBridge(MAIN_CUSTOM_BRIDGE));
        if (perf != null) b.addBridge(PerfBridge.NAME, new PerfBridge(perf));
        panel = b.build();
        if (perf != null) perf.attach(panel);
        final URL icon = ExamplePlugin.class.getClassLoader().getResource("icons/example_tab.png");
        // Where the panel goes when it is popped out (also what IUISpaceManager.showExternalizedComponent needs).
        ReactiveDocking.dock(uiSpaceManager, ReactiveDocking.descriptor(panel, TITLE, icon)
                .setExternalizedRect(new Rectangle(120, 120, 480, 720)).build(), panel);
        currentBridge = bridge;
        currentChecks = checksBridge;
        currentPerf = perf;
        currentPanel = panel;
    }

    @Override
    public void stop()
    {
        log.info("[example] stop() on {}", Thread.currentThread().getName());
        final HostEvents h = hostEvents;
        hostEvents = null;
        if (h != null) h.close(); // before the panel is destroyed, or the runtime logs the handle as a leak
        SwingUtilities.invokeLater(this::hidePanel);
    }

    /** EDT. */
    private void hidePanel()
    {
        if (panel == null) return;
        final PerfSession perf = currentPerf;
        if (perf != null) perf.shutdown();
        currentPerf = null;
        uiSpaceManager.removeComponent(panel);
        // Only the host destroys the panel; TAKX moving or hiding it just pauses it (#8).
        panel.destroy();
        panel = null;
        currentPanel = null;
        currentBridge = null;
        currentChecks = null;
    }

    @Override
    public void shutdown()
    {
        log.info("[example] shutdown()");
    }

    IUISpaceManager ui()
    {
        return uiSpaceManager;
    }

    /** This plugin's app instance, for the headless stop/start check. */
    IImmutableAppInstance appInstance()
    {
        return delegate == null ? null : delegate.getMyAppInstance();
    }

    IProgramEnvironment programEnvironment()
    {
        return programEnvironment;
    }

    String projectDataDirectory()
    {
        try
        {
            return programEnvironment.getProjectDataDirectory();
        } catch (RuntimeException e)
        {
            return null;
        }
    }

    String takxVersion()
    {
        try
        {
            return programEnvironment.getPlatformVersionString();
        } catch (RuntimeException e)
        {
            return null;
        }
    }
}
