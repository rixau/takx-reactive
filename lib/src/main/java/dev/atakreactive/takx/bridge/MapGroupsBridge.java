package dev.atakreactive.takx.bridge;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code MapGroupsBridge} (Map groups (TAKX's explorer groups); spec/contract/mapgroups.yaml),
 * implemented by #47. Each method is a default method delegating to {@link MapGroupsDomain}, for example
 * <pre>{@code
 * default String getMapGroups(...) { return Domains.of(this).mapGroups.getMapGroups(...); }
 * }</pre>
 * and the method's name leaves {@link MapGroupsDomain#PENDING}. Until a method is added here the page doesn't see it,
 * so the SDK reports it missing (docs/decisions/25-missing-bridge-methods.md) and the Test page skips its checks.
 * <p>
 * Public only because WebKit calls methods declared in public types; only {@link TakxBridge} implements it
 * (docs/decisions/44-bridge-split.md).
 */
public interface MapGroupsBridge
{
}
