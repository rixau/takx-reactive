package dev.atakreactive.takx.bridge;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code DropdownBridge}: closing the panel the page runs in
 * (spec/contract/dropdown.yaml, BHV-HO-21, docs/decisions/29-panel-hooks.md item 2), implemented by #52. Each is a
 * default method delegating to {@link DropdownDomain}.
 * <p>
 * Public only because WebKit calls methods declared in public types; only {@link TakxBridge} implements it
 * (docs/decisions/44-bridge-split.md).
 */
public interface DropdownBridge
{
    /**
     * Asks TAKX to hide this panel: posts one task to the EDT and returns at once. The task does nothing unless the
     * panel exists, isn't destroyed and is showing. Safe to repeat; never throws into the page
     * (docs/decisions/52-close-dropdown-and-theme.md has what TAKX does in each dock state).
     */
    default void closeDropdown()
    {
        Domains.of(this).dropdown.closeDropdown();
    }
}
