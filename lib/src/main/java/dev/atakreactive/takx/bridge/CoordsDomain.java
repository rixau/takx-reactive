package dev.atakreactive.takx.bridge;

import java.util.List;

/**
 * TAKX's coordinate display format (conversions are pure TypeScript, docs/decisions/28-coordinates-in-typescript.md): the implementation behind {@link CoordsBridge} (spec/contract/coords.yaml), owned by #45.
 * WebKit calls it on the JavaFX thread through the interface's default methods. It reaches TAKX and the page only
 * through {@link BridgeContext}: {@code ctx.calls} for reads and writes, {@code ctx.services} for TAKX services,
 * {@code ctx.events} and {@code ctx.refcountedStream}/{@code subscribedStream} for events, {@link Ownership}
 * for the owner tag.
 */
final class CoordsDomain
{
    /**
     * {@code bridge.ts} methods and events of this domain not implemented yet. #45 empties it; ContractTest fails
     * on a method or event that is neither implemented nor listed, and on a listed one that is implemented.
     */
    static final Pending PENDING = new Pending(List.of("getCoordinateFormat"),
            List.of());
    /** Events this domain emits (a name moves here from {@link #PENDING}). */
    static final List<String> EVENTS = List.of();

    @SuppressWarnings({"unused", "FieldCanBeLocal"}) // #45 uses it
    private final BridgeContext ctx;

    CoordsDomain(BridgeContext ctx)
    {
        this.ctx = ctx;
    }
}
