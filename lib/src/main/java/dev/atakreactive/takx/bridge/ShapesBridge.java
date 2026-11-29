package dev.atakreactive.takx.bridge;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code ShapesBridge} (Shapes: polylines and polygons, circles, ellipses, rectangles (the plugin's own, BHV-TX-11); spec/contract/shapes.yaml),
 * implemented by #48. Each method is a default method delegating to {@link ShapesDomain}, for example
 * <pre>{@code
 * default String addShape(...) { return Domains.of(this).shapes.addShape(...); }
 * }</pre>
 * and the method's name leaves {@link ShapesDomain#PENDING}. Until a method is added here the page doesn't see it,
 * so the SDK reports it missing (docs/decisions/25-missing-bridge-methods.md) and the Test page skips its checks.
 * <p>
 * Public only because WebKit calls methods declared in public types; only {@link TakxBridge} implements it
 * (docs/decisions/44-bridge-split.md).
 */
public interface ShapesBridge
{
}
