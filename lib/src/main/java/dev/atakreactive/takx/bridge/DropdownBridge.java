package dev.atakreactive.takx.bridge;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code DropdownBridge} (The panel itself: closing it; spec/contract/dropdown.yaml),
 * implemented by #52. Each method is a default method delegating to {@link DropdownDomain}, for example
 * <pre>{@code
 * default String closeDropdown(...) { return Domains.of(this).dropdown.closeDropdown(...); }
 * }</pre>
 * and the method's name leaves {@link DropdownDomain#PENDING}. Until a method is added here the page doesn't see it,
 * so the SDK reports it missing (docs/decisions/25-missing-bridge-methods.md) and the Test page skips its checks.
 * <p>
 * Public only because WebKit calls methods declared in public types; only {@link TakxBridge} implements it
 * (docs/decisions/44-bridge-split.md).
 */
public interface DropdownBridge
{
}
