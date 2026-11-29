package dev.atakreactive.takx.bridge;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code PreferencesBridge} (The plugin's preference store; spec/contract/preferences.yaml),
 * implemented by #50. Each method is a default method delegating to {@link PreferencesDomain}, for example
 * <pre>{@code
 * default String getPreference(...) { return Domains.of(this).preferences.getPreference(...); }
 * }</pre>
 * and the method's name leaves {@link PreferencesDomain#PENDING}. Until a method is added here the page doesn't see it,
 * so the SDK reports it missing (docs/decisions/25-missing-bridge-methods.md) and the Test page skips its checks.
 * <p>
 * Public only because WebKit calls methods declared in public types; only {@link TakxBridge} implements it
 * (docs/decisions/44-bridge-split.md).
 */
public interface PreferencesBridge
{
}
