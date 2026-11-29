package dev.atakreactive.takx.bridge;

import java.util.List;

/**
 * Shapes: polylines and polygons, circles, ellipses, rectangles (the plugin's own, BHV-TX-11): the implementation behind {@link ShapesBridge} (spec/contract/shapes.yaml), owned by #48.
 * WebKit calls it on the JavaFX thread through the interface's default methods. It reaches TAKX and the page only
 * through {@link BridgeContext}: {@code ctx.calls} for reads and writes, {@code ctx.services} for TAKX services,
 * {@code ctx.events} and {@code ctx.refcountedStream}/{@code subscribedStream} for events, {@link Ownership}
 * for the owner tag.
 */
final class ShapesDomain
{
    /**
     * {@code bridge.ts} methods and events of this domain not implemented yet. #48 empties it; ContractTest fails
     * on a method or event that is neither implemented nor listed, and on a listed one that is implemented.
     */
    static final Pending PENDING = new Pending(List.of("addShape", "addCircle", "addEllipse", "addRectangle", "updateShape", "removeShape", "getPluginShapes"),
            List.of());
    /** Events this domain emits (a name moves here from {@link #PENDING}). */
    static final List<String> EVENTS = List.of();

    @SuppressWarnings({"unused", "FieldCanBeLocal"}) // #48 uses it
    private final BridgeContext ctx;

    ShapesDomain(BridgeContext ctx)
    {
        this.ctx = ctx;
    }
}
