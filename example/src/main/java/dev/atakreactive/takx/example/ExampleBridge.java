package dev.atakreactive.takx.example;

import dev.atakreactive.takx.runtime.BridgeMethod;

import dev.atakreactive.takx.bridge.TakxBridge;
import gov.takx.api.configuration.IProgramEnvironment;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The example's {@code window._takx}: the core bridge ({@link TakxBridge}: versions, subscribe/unsubscribe, emit)
 * plus the probe's methods ({@code example/web/src/runtimeProbe.ts}) the runtime checks of #6-#9 read. WebKit calls
 * them on the JavaFX thread, so they only record what arrived. The page check channel is a custom bridge of its own
 * ({@link ExampleChecksBridge}, #10).
 */
public class ExampleBridge extends TakxBridge
{
    /** JSON the page sent from its {@code takxready} handler, one per page load. */
    final List<String> ready = new CopyOnWriteArrayList<>();
    /** Events the page received through the SDK and reported back. */
    final List<String> events = new CopyOnWriteArrayList<>();
    /** System.nanoTime() when each entry of {@link #events} arrived, keyed by the entry (latest wins). */
    final Map<String, Long> eventArrivals = new ConcurrentHashMap<>();

    /** Null: the real version.txt. Otherwise the version this bridge claims (headless version-mismatch checks only). */
    private final String versionOverride;

    public ExampleBridge(IProgramEnvironment env)
    {
        this(env, null);
    }

    /**
     * Fake values for {@code bridgeTakx}, {@code runtime} and {@code takx} (headless checks only): they let the Home
     * page check tell every row apart, since in a real session runtime = SDK and bridge TAKX = TAKX.
     */
    final Map<String, String> fakes;

    ExampleBridge(IProgramEnvironment env, String versionOverride)
    {
        this(env, versionOverride, Map.of());
    }

    ExampleBridge(IProgramEnvironment env, String versionOverride, Map<String, String> fakes)
    {
        super(env);
        this.versionOverride = versionOverride;
        this.fakes = Map.copyOf(fakes);
    }

    @Override
    public String getBridgeVersion()
    {
        return versionOverride != null ? versionOverride : super.getBridgeVersion();
    }

    @Override
    public String getBridgeTakxVersion()
    {
        return fakes.getOrDefault("bridgeTakx", super.getBridgeTakxVersion());
    }

    @Override
    public String getRuntimeVersion()
    {
        return fakes.getOrDefault("runtime", super.getRuntimeVersion());
    }

    @Override
    public String getTakxVersion()
    {
        return fakes.getOrDefault("takx", super.getTakxVersion());
    }

    /** Called by the page when it receives {@code takxready}. */
    @BridgeMethod
    public void pageReady(String json)
    {
        ready.add(json);
        // The page's href holds the asset server's session token; keep it out of the log.
        ExamplePlugin.log.info("[example] page ready on {}: {}", Thread.currentThread().getName(),
                json.replaceAll("/[A-Za-z0-9_-]{43}/", "/<session token>/"));
    }

    /** Called by the page for each event it receives. */
    @BridgeMethod
    public void eventReceived(String event, String data)
    {
        final String entry = event + " " + data;
        eventArrivals.put(entry, System.nanoTime());
        events.add(entry);
    }
}
