package dev.atakreactive.takx.bridge;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code HostEventsBridge} (The host event bus (docs/decisions/30-host-event-bus.md); spec/contract/hostevents.yaml),
 * implemented by #51. Each method is a default method delegating to {@link HostEventsDomain}, for example
 * <pre>{@code
 * default String publishHostEvent(...) { return Domains.of(this).hostEvents.publishHostEvent(...); }
 * }</pre>
 * and the method's name leaves {@link HostEventsDomain#PENDING}. Until a method is added here the page doesn't see it,
 * so the SDK reports it missing (docs/decisions/25-missing-bridge-methods.md) and the Test page skips its checks.
 * <p>
 * Public only because WebKit calls methods declared in public types; only {@link TakxBridge} implements it
 * (docs/decisions/44-bridge-split.md).
 */
public interface HostEventsBridge
{
}
