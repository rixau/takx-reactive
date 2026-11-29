package dev.atakreactive.takx.bridge;

import java.util.List;

/**
 * CoT send and receive: the implementation behind {@link CotBridge} (spec/contract/cot.yaml), owned by #49.
 * WebKit calls it on the JavaFX thread through the interface's default methods. It reaches TAKX and the page only
 * through {@link BridgeContext}: {@code ctx.calls} for reads and writes, {@code ctx.services} for TAKX services,
 * {@code ctx.events} and {@code ctx.refcountedStream}/{@code subscribedStream} for events, {@link Ownership}
 * for the owner tag.
 */
final class CotDomain
{
    /**
     * {@code bridge.ts} methods and events of this domain not implemented yet. #49 empties it; ContractTest fails
     * on a method or event that is neither implemented nor listed, and on a listed one that is implemented.
     */
    static final Pending PENDING = new Pending(List.of("startCotStream", "stopCotStream", "sendCot", "sendCotToContacts"),
            List.of("cotReceived"));
    /** Events this domain emits (a name moves here from {@link #PENDING}). */
    static final List<String> EVENTS = List.of();

    @SuppressWarnings({"unused", "FieldCanBeLocal"}) // #49 uses it
    private final BridgeContext ctx;

    CotDomain(BridgeContext ctx)
    {
        this.ctx = ctx;
    }
}
