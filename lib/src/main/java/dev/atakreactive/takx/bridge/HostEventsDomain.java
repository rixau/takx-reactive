package dev.atakreactive.takx.bridge;

import java.util.List;

/**
 * The host event bus (docs/decisions/30-host-event-bus.md): the implementation behind {@link HostEventsBridge}
 * (spec/contract/hostevents.yaml), owned by #51. WebKit calls it on the JavaFX thread. The bus, its rules, limits and
 * delivery live in the runtime ({@code HostEventBus}), so every plugin's pages share one bus and the checks can't
 * differ between bridge versions; this class only hands the page's calls to its panel
 * ({@link BridgeContext#hostEvents()}), and never lets anything throw into the page.
 * <p>
 * Events reach the page as {@code __takxHostEvent} through the runtime's own delivery path, not through
 * {@link EventSink}: no bridge or plugin code can send on that name ({@code ReactivePanel.emit} refuses it).
 */
final class HostEventsDomain
{
    /** Everything of this domain is implemented (#51). */
    static final Pending PENDING = Pending.NONE;
    /** The runtime emits it for this domain, on the bus's internal path. */
    static final List<String> EVENTS = List.of("__takxHostEvent");
    /** What the page gets if the panel can't take the call (never in TAKX: a page exists only after the panel). */
    static final String UNAVAILABLE = "refused:unavailable";

    private final BridgeContext ctx;

    HostEventsDomain(BridgeContext ctx)
    {
        this.ctx = ctx;
    }

    String publishHostEvent(String topic, String payloadJson)
    {
        final BridgeContext.HostEventPort bus = ctx.hostEvents();
        if (bus == null) return UNAVAILABLE;
        try
        {
            return bus.publish(topic, payloadJson);
        } catch (RuntimeException e)
        {
            TakxBridge.log.warn("[takx-reactive] publishHostEvent failed; returning {}", UNAVAILABLE, e);
            return UNAVAILABLE;
        }
    }

    void subscribeHostEvent(String topic)
    {
        final BridgeContext.HostEventPort bus = ctx.hostEvents();
        if (bus != null) ctx.calls.run("subscribeHostEvent", () -> bus.subscribe(topic));
    }

    void unsubscribeHostEvent(String topic)
    {
        final BridgeContext.HostEventPort bus = ctx.hostEvents();
        if (bus != null) ctx.calls.run("unsubscribeHostEvent", () -> bus.unsubscribe(topic));
    }
}
