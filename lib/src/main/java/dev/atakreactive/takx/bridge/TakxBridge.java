package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.PanelBridge;
import dev.atakreactive.takx.runtime.ReactivePanel;
import dev.atakreactive.takx.runtime.ReactiveRuntime;
import gov.takx.api.configuration.IProgramEnvironment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * The core bridge, exposed to an app plugin's page as {@code window._takx} by the shared runtime. The JS-facing
 * methods match {@code @atak-reactive/sdk}'s {@code NativeBridge} where one exists ({@code getBridgeVersion},
 * {@code subscribe}, {@code unsubscribe}).
 *
 * <pre>{@code
 * // in the app plugin, on the EDT
 * bridge = new TakxBridge(programEnvironment);
 * panel = ReactivePanel.builder("my-plugin", MyPlugin.class).bridge(bridge).build();
 * ...
 * if (bridge.isSubscribed("myEvent")) bridge.emit("myEvent", "{\"n\":1}");
 * }</pre>
 *
 * <b>Threading.</b> WebKit calls the JS-facing methods on the JavaFX thread. Reads of TAKX state hop to the EDT
 * and wait with a timeout ({@link EdtCall}); nothing here makes the EDT wait on the JavaFX thread.
 * {@link #emit} can be called from any thread and returns at once.
 * <p>
 * Public methods are visible to the page, including the Java-facing ones; none of them can do more than the page
 * could do through {@code subscribe} anyway. Plugin-specific methods go in a custom bridge, a separate object with
 * an explicit JS name ({@code ReactivePanel.Builder.addBridge("myPlugin", obj)}, #10); subclassing still works.
 */
public class TakxBridge implements PanelBridge
{
    static final Logger log = LoggerFactory.getLogger("takx-reactive-bridge");

    private final Supplier<String> takxVersion; // read on the EDT
    private final Set<String> subscriptions = ConcurrentHashMap.newKeySet();
    private volatile ReactivePanel panel;
    private volatile String cachedTakxVersion;

    /** EDT or any thread. {@code env} supplies the running TAKX's version. */
    public TakxBridge(IProgramEnvironment env)
    {
        this(Objects.requireNonNull(env, "env")::getPlatformVersionString);
    }

    TakxBridge(Supplier<String> takxVersion)
    {
        this.takxVersion = takxVersion;
    }

    // --- JS-facing (JavaFX thread)

    /** This bridge's version, from version.txt; {@code "unknown"} in a build from source. Same as atak-reactive. */
    @Override
    public String getBridgeVersion()
    {
        return BridgeInfo.VERSION;
    }

    /**
     * The TAKX version this bridge was compiled against. The TAKX counterpart of atak-reactive's
     * {@code getBridgeAtakVersion}.
     */
    public String getBridgeTakxVersion()
    {
        return BridgeInfo.TAKX_VERSION;
    }

    /** The version of the shared runtime plugin this panel runs on. */
    public String getRuntimeVersion()
    {
        try
        {
            return ReactiveRuntime.version();
        } catch (LinkageError e)
        {
            return BridgeInfo.UNKNOWN; // no runtime on the class path (only possible outside TAKX)
        }
    }

    /**
     * The running TAKX's version ({@code IProgramEnvironment.getPlatformVersionString()}), read on the EDT.
     * {@code "unknown"} if TAKX doesn't say or the EDT doesn't answer in time.
     */
    public String getTakxVersion()
    {
        final String cached = cachedTakxVersion;
        if (cached != null) return cached;
        try
        {
            final String v = EdtCall.read(takxVersion::get);
            if (v == null || v.isBlank()) return BridgeInfo.UNKNOWN;
            cachedTakxVersion = v;
            return v;
        } catch (RuntimeException e)
        {
            log.warn("[takx-reactive] could not read the TAKX version: {}", e.toString());
            return BridgeInfo.UNKNOWN;
        }
    }

    /** The page wants {@code event}. Idempotent. */
    public void subscribe(String event)
    {
        if (event == null || event.isEmpty()) return;
        if (subscriptions.add(event)) log.debug("[takx-reactive] subscribe {}", event);
    }

    /** The page no longer wants {@code event}. Idempotent. */
    public void unsubscribe(String event)
    {
        if (event == null) return;
        if (subscriptions.remove(event)) log.debug("[takx-reactive] unsubscribe {}", event);
    }

    // --- Java-facing

    /** Whether the current page is subscribed to {@code event}. Event producers check this. Any thread. */
    public boolean isSubscribed(String event)
    {
        return subscriptions.contains(event);
    }

    /** A snapshot of the current page's subscriptions. Any thread. */
    public Set<String> subscriptions()
    {
        return Set.copyOf(subscriptions);
    }

    /**
     * Pushes {@code event} to the page: the SDK's listeners get {@code JSON.parse(json)}. Any thread; queued to the
     * JavaFX thread, returns at once. Sent whether or not the page subscribed (check {@link #isSubscribed} first to
     * skip work nobody wants). Dropped before the panel exists or while no page holds the bridge.
     *
     * @param json the event data as JSON text; null sends {@code null}
     */
    public void emit(String event, String json)
    {
        final ReactivePanel p = panel;
        if (p == null)
        {
            log.debug("[takx-reactive] emit {} before the panel exists; dropped", event);
            return;
        }
        p.emit(event, json);
    }

    // --- PanelBridge (called by the runtime)

    /** EDT, once. A bridge belongs to one panel. */
    @Override
    public void panelAttached(ReactivePanel panel)
    {
        Objects.requireNonNull(panel, "panel");
        synchronized (subscriptions)
        {
            if (this.panel != null) throw new IllegalStateException("this bridge already belongs to a panel");
            this.panel = panel;
        }
    }

    /** JavaFX thread: a new page replaces the old one, whose subscriptions die with it. */
    @Override
    public void pageLoading(String location)
    {
        subscriptions.clear();
    }
}
