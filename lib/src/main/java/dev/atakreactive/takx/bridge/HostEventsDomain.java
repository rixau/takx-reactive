package dev.atakreactive.takx.bridge;

import java.util.List;

/**
 * The host event bus (docs/decisions/30-host-event-bus.md): the implementation behind {@link HostEventsBridge} (spec/contract/hostevents.yaml), owned by #51.
 * WebKit calls it on the JavaFX thread through the interface's default methods. It reaches TAKX and the page only
 * through {@link BridgeContext}: {@code ctx.calls} for reads and writes, {@code ctx.services} for TAKX services,
 * {@code ctx.events} and {@code ctx.refcountedStream}/{@code subscribedStream} for events, {@link Ownership}
 * for the owner tag.
 */
final class HostEventsDomain
{
    /**
     * {@code bridge.ts} methods and events of this domain not implemented yet. #51 empties it; ContractTest fails
     * on a method or event that is neither implemented nor listed, and on a listed one that is implemented.
     */
    static final Pending PENDING = new Pending(List.of("publishHostEvent", "subscribeHostEvent", "unsubscribeHostEvent"),
            List.of("__takxHostEvent"));
    /** Events this domain emits (a name moves here from {@link #PENDING}). */
    static final List<String> EVENTS = List.of();

    @SuppressWarnings({"unused", "FieldCanBeLocal"}) // #51 uses it
    private final BridgeContext ctx;

    HostEventsDomain(BridgeContext ctx)
    {
        this.ctx = ctx;
    }
}
