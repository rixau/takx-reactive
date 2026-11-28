package dev.atakreactive.takx.example;

import dev.atakreactive.takx.bridge.TakxBridge;
import gov.takx.api.configuration.IProgramEnvironment;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The example's {@code window._takx}: the core bridge ({@link TakxBridge}: versions, subscribe/unsubscribe, emit)
 * plus two methods the page uses to report back to the headless checks. WebKit calls them on the JavaFX thread, so
 * they only record what arrived. #10 will let these move to a custom bridge.
 */
public final class ExampleBridge extends TakxBridge
{
    /** JSON the page sent from its {@code takxready} handler, one per page load. */
    final List<String> ready = new CopyOnWriteArrayList<>();
    /** Events the page received through the SDK and reported back. */
    final List<String> events = new CopyOnWriteArrayList<>();

    public ExampleBridge(IProgramEnvironment env)
    {
        super(env);
    }

    /** Called by the page when it receives {@code takxready}. */
    public void pageReady(String json)
    {
        ready.add(json);
        // The page's href holds the asset server's session token; keep it out of the log.
        ExamplePlugin.log.info("[example] page ready on {}: {}", Thread.currentThread().getName(),
                json.replaceAll("/[A-Za-z0-9_-]{43}/", "/<session token>/"));
    }

    /** Called by the page for each event it receives. */
    public void eventReceived(String event, String data)
    {
        events.add(event + " " + data);
    }
}
