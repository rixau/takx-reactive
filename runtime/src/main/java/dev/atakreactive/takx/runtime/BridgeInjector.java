package dev.atakreactive.takx.runtime;

import javafx.application.Platform;
import javafx.concurrent.Worker;
import javafx.scene.web.WebEngine;
import netscape.javascript.JSObject;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Puts the bridge object into a WebView's page after every load, and pushes events into it.
 * <ul>
 *   <li>Holds a strong Java reference to the bridge: WebKit only keeps a weak one to objects given to
 *   {@code setMember} (FINDINGS gotcha 5).</li>
 *   <li>Injects after the page's load event, which is after React's first render, so it then dispatches a
 *   {@code takxready} DOM event that the page's bridge code waits for (gotcha 6). Re-injects on every load.</li>
 *   <li>{@link #emit} hops to the JavaFX thread with {@code Platform.runLater} and never waits (gotcha 8, and the
 *   threading rule in docs/decisions/0000-write-contract-sync.md).</li>
 * </ul>
 */
final class BridgeInjector
{
    /** The global the bridge object is exposed as (docs/decisions/0000-sdk-lives-in-takx-reactive.md). */
    static final String BRIDGE_GLOBAL = "_takx";
    /** DOM event dispatched on {@code window} after each injection. */
    static final String READY_EVENT = "takxready";
    /**
     * The global whose {@code emit(event, data)} receives Java -> JS events. The spike and
     * {@code @atak-reactive/sdk} use {@code __atakBridge}; #9 settles the final name.
     */
    static final String EVENT_GLOBAL = "__atakBridge";

    private final String owner;
    private final Object bridge; // strong reference on purpose (gotcha 5)
    private final AtomicInteger injections = new AtomicInteger();
    private volatile WebEngine engine; // set and used on the FX thread
    private volatile String injectedLocation; // location of the page currently holding the bridge, or null
    private volatile boolean detached;

    BridgeInjector(String owner, Object bridge)
    {
        this.owner = owner;
        this.bridge = Objects.requireNonNull(bridge, "bridge");
    }

    /** FX thread. Injects after every successful load of {@code eng}. */
    void attach(WebEngine eng)
    {
        requireFx();
        this.engine = eng;
        // A new page means the old bridge is gone until the next injection. Track that by location, not by load
        // state: after SUCCEEDED, a large module bundle that finishes late makes the worker go SCHEDULED -> RUNNING
        // -> CANCELLED -> READY for the same page (seen in TAKX), and that page still holds the bridge.
        eng.locationProperty().addListener((obs, old, location) -> injectedLocation = null);
        eng.getLoadWorker().stateProperty().addListener((obs, old, state) -> {
            if (state == Worker.State.SUCCEEDED)
            {
                inject(eng);
            } else if (state == Worker.State.FAILED)
            {
                ReactiveRuntime.log.warn("[takx-reactive] {}: page load failed ({})", owner, eng.getLocation(),
                        eng.getLoadWorker().getException());
            }
        });
    }

    private void inject(WebEngine eng)
    {
        if (detached) return;
        final String location = eng.getLocation();
        if (location == null || location.isEmpty() || location.startsWith("about:")) return; // blanked by dispose
        final JSObject window = (JSObject) eng.executeScript("window");
        window.setMember(BRIDGE_GLOBAL, bridge);
        injectedLocation = location;
        final int n = injections.incrementAndGet();
        eng.executeScript("window.dispatchEvent(new Event('" + READY_EVENT + "'))");
        ReactiveRuntime.log.info("[takx-reactive] {}: bridge injected as window.{} and {} dispatched (load #{}, {})",
                owner, BRIDGE_GLOBAL, READY_EVENT, n, location);
    }

    /**
     * Pushes an event to the page: {@code window.__atakBridge.emit(event, data)}. Any thread; returns at once.
     * Dropped if no page currently holds the bridge (before the first injection, or between loads).
     *
     * @param event event name
     * @param json  the event's data as a JSON value; null sends {@code null}
     */
    void emit(String event, String json)
    {
        Objects.requireNonNull(event, "event");
        final String script = "window." + EVENT_GLOBAL + " && window." + EVENT_GLOBAL + ".emit("
                + Js.string(event) + "," + (json == null ? "null" : json) + ")";
        Platform.runLater(() -> {
            final WebEngine eng = engine;
            if (eng == null || injectedLocation == null || detached) return;
            try
            {
                eng.executeScript(script);
            } catch (RuntimeException e)
            {
                ReactiveRuntime.log.warn("[takx-reactive] {}: emit {} failed", owner, event, e);
            }
        });
    }

    /** Stops injecting and emitting (the bridge object stays referenced until this injector is dropped). */
    void detach()
    {
        detached = true;
        injectedLocation = null;
    }

    /** Number of injections so far (one per page load). Any thread. */
    int injections()
    {
        return injections.get();
    }

    /** The page location that currently holds the bridge, or null. Any thread. */
    String injectedLocation()
    {
        return injectedLocation;
    }

    private static void requireFx()
    {
        if (!Platform.isFxApplicationThread()) throw new IllegalStateException("not on the JavaFX thread");
    }
}
