package dev.atakreactive.takx.example;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Placeholder bridge exposed to the page as {@code window._takx} until #9 adds the real bridge core. WebKit calls
 * its public methods on the JavaFX thread, so they only record what arrived.
 */
public final class ExampleBridge
{
    /** JSON the page sent from its {@code takxready} handler, one per page load. */
    final List<String> ready = new CopyOnWriteArrayList<>();
    /** Events the page received through {@code window.__atakBridge.emit} and reported back. */
    final List<String> events = new CopyOnWriteArrayList<>();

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
