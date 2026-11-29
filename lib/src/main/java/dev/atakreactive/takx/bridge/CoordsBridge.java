package dev.atakreactive.takx.bridge;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code CoordsBridge} (TAKX's coordinate display format (conversions are pure TypeScript, docs/decisions/28-coordinates-in-typescript.md); spec/contract/coords.yaml),
 * implemented by #45. Each method is a default method delegating to {@link CoordsDomain}, for example
 * <pre>{@code
 * default String getCoordinateFormat(...) { return Domains.of(this).coords.getCoordinateFormat(...); }
 * }</pre>
 * and the method's name leaves {@link CoordsDomain#PENDING}. Until a method is added here the page doesn't see it,
 * so the SDK reports it missing (docs/decisions/25-missing-bridge-methods.md) and the Test page skips its checks.
 * <p>
 * Public only because WebKit calls methods declared in public types; only {@link TakxBridge} implements it
 * (docs/decisions/44-bridge-split.md).
 */
public interface CoordsBridge
{
}
