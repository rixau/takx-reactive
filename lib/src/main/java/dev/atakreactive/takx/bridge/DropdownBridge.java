package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.BridgeMethod;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code DropdownBridge}: closing the panel the page runs in
 * (spec/contract/dropdown.yaml, BHV-HO-21, #29 item 2), implemented by #52. Each is a
 * default method delegating to {@link DropdownDomain}.
 * <p>
 * Public so the runtime can call its {@code @BridgeMethod} methods, the only ones the page sees (#187); only {@link TakxBridge} implements it
 * (#44).
 */
public interface DropdownBridge
{
    /**
     * Asks TAKX to hide this panel: posts one task to the EDT and returns at once. The task does nothing unless the
     * panel exists, isn't destroyed and is showing. Safe to repeat; never throws into the page
     * (#52 has what TAKX does in each dock state).
     */
    @BridgeMethod
    default void closeDropdown()
    {
        Domains.of(this).dropdown.closeDropdown();
    }
}
