package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.PanelBridge;
import dev.atakreactive.takx.runtime.ReactivePanel;
import dev.atakreactive.takx.runtime.ReactiveRuntime;
import gov.takx.api.configuration.IProgramEnvironment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The core bridge, exposed to an app plugin's page as {@code window._takx} by the runtime the plugin bundles. The
 * JS-facing methods match {@code @atak-reactive/sdk}'s {@code NativeBridge} where one exists ({@code getBridgeVersion},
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
 * <b>Layout</b> (#44). WebKit sees this one object. The core methods are its own
 * ({@link CoreBridge}); every other {@code NativeBridge} domain's methods are default methods of a public per-domain
 * interface ({@link LocationBridge}, {@link MarkersBridge}, ...) that delegate to a package-private domain class
 * ({@code LocationDomain}, ...). The domains share one {@code BridgeContext}: TAKX's services, the read/write helpers
 * of the write contract, the event path and streams, and the owner tag. A domain with no methods yet exposes none.
 * <p>
 * <b>Threading.</b> WebKit calls the JS-facing methods on the JavaFX thread. Reads of TAKX state hop to the EDT
 * and wait with a timeout ({@link EdtCall}); writes are validated, then queued to the EDT; nothing here makes the
 * EDT wait on the JavaFX thread. {@link #emit} can be called from any thread and returns at once.
 * <p>
 * The page sees only the {@code @BridgeMethod} methods of the domain interfaces ({@link CoreBridge}, ...), exactly
 * the contract in {@code spec/contract/} (#187, checked by ContractTest); the Java-facing methods ({@link #emit},
 * {@link #isSubscribed}, ...) are not page API. Plugin-specific methods go in a custom bridge, a separate object with
 * an explicit JS name ({@code ReactivePanel.Builder.addBridge("myPlugin", obj)}, #10); subclassing still works, and a
 * subclass's own page methods need {@code @BridgeMethod} too.
 */
public class TakxBridge implements PanelBridge, CoreBridge, LocationBridge, CoordsBridge, MarkersBridge, MapItemsBridge,
        MapGroupsBridge, PreferencesBridge, ShapesBridge, CotBridge, DropdownBridge, HostEventsBridge
{
    static final Logger log = LoggerFactory.getLogger("takx-reactive-bridge");

    /** Core has nothing pending (ContractTest). */
    static final Pending PENDING = Pending.NONE;
    /** Core's event: the runtime sends it for the bridge (#8). */
    static final List<String> EVENTS = List.of("dropDownVisible");
    /** Event names the runtime reserves (#10, #30). */
    static final String RESERVED_EVENT_PREFIX = "__takx";

    private final Supplier<String> takxVersion; // read on the EDT
    private volatile String cachedTakxVersion;
    private final Object attachLock = new Object();
    private volatile ReactivePanel panel;
    final BridgeContext ctx;
    final Domains domains;

    /** EDT or any thread. {@code env} supplies the running TAKX's version; other services come from TAKX's CDI. */
    public TakxBridge(IProgramEnvironment env)
    {
        this(Objects.requireNonNull(env, "env")::getPlatformVersionString, TakxServices.of(env));
    }

    /** Tests: the TAKX version and no services. */
    TakxBridge(Supplier<String> takxVersion)
    {
        this(takxVersion, TakxServices.withFakes(null, java.util.Map.of()));
    }

    /** Tests and the public constructor: {@code services} is how every domain reaches TAKX. */
    TakxBridge(Supplier<String> takxVersion, TakxServices services)
    {
        this(takxVersion, new BridgeContext(services, new BridgeCalls(), Batcher.SwingScheduler.INSTANCE));
    }

    /** Tests: a context with fakes (a fake scheduler, a short read timeout). */
    TakxBridge(Supplier<String> takxVersion, BridgeContext ctx)
    {
        this.takxVersion = takxVersion;
        this.ctx = ctx;
        this.domains = new Domains(ctx);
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
    @Override
    public String getBridgeTakxVersion()
    {
        return BridgeInfo.TAKX_VERSION;
    }

    /**
     * The version of the runtime this panel runs on: the copy bundled in the plugin's own jar (#298, #304), the same
     * version as this bridge in a jar the Gradle plugin built. Not the JavaFX host's version.
     */
    @Override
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
     * The running TAKX's version ({@code IProgramEnvironment.getPlatformVersionString()}). Read on the EDT when the
     * panel is attached ({@link #primeTakxVersion}), so the page's call, on the JavaFX thread, normally returns it
     * without waiting on the EDT (#204: during TAKX's startup the EDT can be busy for longer than the read timeout,
     * and the page's {@code takxready} versions then said {@code "unknown"}). Otherwise read on the EDT here;
     * {@code "unknown"} if TAKX doesn't say or the EDT doesn't answer in time, and then the next call reads again.
     */
    @Override
    public String getTakxVersion()
    {
        final String cached = cachedTakxVersion;
        if (cached != null) return cached;
        return remember(ctx.calls.read("getTakxVersion", takxVersion::get, BridgeInfo.UNKNOWN));
    }

    /**
     * EDT: reads and caches the TAKX version, so {@link #getTakxVersion} never waits on the EDT for it. TAKX's
     * version is fixed for the process, so one successful read is enough. Never throws.
     */
    void primeTakxVersion()
    {
        if (cachedTakxVersion != null) return;
        try
        {
            remember(takxVersion.get());
        } catch (RuntimeException e)
        {
            log.warn("[takx-reactive] reading TAKX's version failed; the page will ask again", e);
        }
    }

    private String remember(String v)
    {
        if (v == null || v.isBlank() || BridgeInfo.UNKNOWN.equals(v)) return BridgeInfo.UNKNOWN;
        cachedTakxVersion = v;
        return v;
    }

    /** The page wants {@code event}. Idempotent. */
    @Override
    public void subscribe(String event)
    {
        ctx.calls.run("subscribe", () -> ctx.events.subscribe(event));
    }

    /** The page no longer wants {@code event}. Idempotent. */
    @Override
    public void unsubscribe(String event)
    {
        ctx.calls.run("unsubscribe", () -> ctx.events.unsubscribe(event));
    }

    // --- Java-facing

    /** Whether the current page is subscribed to {@code event}. Event producers check this. Any thread. */
    public boolean isSubscribed(String event)
    {
        return ctx.events.isSubscribed(event);
    }

    /** A snapshot of the current page's subscriptions. Any thread. */
    public Set<String> subscriptions()
    {
        return ctx.events.subscriptions();
    }

    /**
     * Pushes {@code event} to the page: the SDK's listeners get {@code JSON.parse(json)}. Any thread; queued to the
     * JavaFX thread, returns at once. Sent whether or not the page subscribed (check {@link #isSubscribed} first to
     * skip work nobody wants). Dropped before the panel exists or while no page holds the bridge. The JSON is passed
     * on in the codec's canonical form, with every string escaped for script (spec BHV-TX-03); text that isn't one
     * JSON value is logged and dropped.
     *
     * @param json the event data as JSON text; null sends {@code null}
     * @throws IllegalArgumentException {@code event} starts with {@code __takx}: the runtime's own channels (the host
     *                                  event bus's {@code __takxHostEvent}) can't be sent by a plugin
     */
    public void emit(String event, String json)
    {
        if (event != null && event.startsWith(RESERVED_EVENT_PREFIX))
        {
            throw new IllegalArgumentException("event names starting with " + RESERVED_EVENT_PREFIX
                    + " are reserved for the runtime: " + event);
        }
        ctx.events.emitText(event, json);
    }

    // --- PanelBridge (called by the runtime)

    /** EDT, once. A bridge belongs to one panel. */
    @Override
    public void panelAttached(ReactivePanel panel)
    {
        Objects.requireNonNull(panel, "panel");
        synchronized (attachLock)
        {
            if (this.panel != null) throw new IllegalStateException("this bridge already belongs to a panel");
            this.panel = panel;
        }
        ctx.attach(panel);
        primeTakxVersion();
        CdiProbe.once(ctx);
    }

    /**
     * JavaFX thread: a new page replaces the old one. Its subscriptions, stream counts and pending batches die with
     * it (spec BHV-TX-06); items the plugin created stay.
     */
    @Override
    public void pageLoading(String location)
    {
        ctx.pageLoading();
    }
}
