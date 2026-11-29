package dev.atakreactive.takx.bridge;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code CotBridge} (CoT send and receive; spec/contract/cot.yaml),
 * implemented by #49. Each method is a default method delegating to {@link CotDomain}, for example
 * <pre>{@code
 * default String startCotStream(...) { return Domains.of(this).cot.startCotStream(...); }
 * }</pre>
 * and the method's name leaves {@link CotDomain#PENDING}. Until a method is added here the page doesn't see it,
 * so the SDK reports it missing (docs/decisions/25-missing-bridge-methods.md) and the Test page skips its checks.
 * <p>
 * Public only because WebKit calls methods declared in public types; only {@link TakxBridge} implements it
 * (docs/decisions/44-bridge-split.md).
 */
public interface CotBridge
{
}
