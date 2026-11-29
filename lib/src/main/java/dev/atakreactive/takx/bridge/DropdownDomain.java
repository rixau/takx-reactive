package dev.atakreactive.takx.bridge;

import java.util.List;

/**
 * The panel itself: closing it: the implementation behind {@link DropdownBridge} (spec/contract/dropdown.yaml), owned by #52.
 * WebKit calls it on the JavaFX thread through the interface's default methods. It reaches TAKX and the page only
 * through {@link BridgeContext}: {@code ctx.calls} for reads and writes, {@code ctx.services} for TAKX services,
 * {@code ctx.events} and {@code ctx.refcountedStream}/{@code subscribedStream} for events, {@link Ownership}
 * for the owner tag.
 */
final class DropdownDomain
{
    /**
     * {@code bridge.ts} methods and events of this domain not implemented yet. #52 empties it; ContractTest fails
     * on a method or event that is neither implemented nor listed, and on a listed one that is implemented.
     */
    static final Pending PENDING = new Pending(List.of("closeDropdown"),
            List.of());
    /** Events this domain emits (a name moves here from {@link #PENDING}). */
    static final List<String> EVENTS = List.of();

    @SuppressWarnings({"unused", "FieldCanBeLocal"}) // #52 uses it
    private final BridgeContext ctx;

    DropdownDomain(BridgeContext ctx)
    {
        this.ctx = ctx;
    }
}
