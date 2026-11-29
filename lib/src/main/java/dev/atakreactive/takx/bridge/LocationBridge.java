package dev.atakreactive.takx.bridge;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code LocationBridge} (Location and camera: the self position, the map centre, panning; spec/contract/location.yaml),
 * implemented by #45. Each method is a default method delegating to {@link LocationDomain}, for example
 * <pre>{@code
 * default String getSelfLocation(...) { return Domains.of(this).location.getSelfLocation(...); }
 * }</pre>
 * and the method's name leaves {@link LocationDomain#PENDING}. Until a method is added here the page doesn't see it,
 * so the SDK reports it missing (docs/decisions/25-missing-bridge-methods.md) and the Test page skips its checks.
 * <p>
 * Public only because WebKit calls methods declared in public types; only {@link TakxBridge} implements it
 * (docs/decisions/44-bridge-split.md).
 */
public interface LocationBridge
{
}
