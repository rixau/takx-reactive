package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.BridgeMethod;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code ShapesBridge} (Shapes: polylines and polygons, circles, ellipses, rectangles (the plugin's own, BHV-TX-11); spec/contract/shapes.yaml),
 * implemented by #48. Each method is a default method delegating to {@link ShapesDomain}, for example
 * <pre>{@code
 * default String addShape(...) { return Domains.of(this).shapes.addShape(...); }
 * }</pre>
 * and the method's name leaves {@link ShapesDomain#PENDING}. Until a method is added here the page doesn't see it,
 * so the SDK reports it missing (#25) and the Test page skips its checks.
 * <p>
 * Public so the runtime can call its {@code @BridgeMethod} methods, the only ones the page sees (#187); only {@link TakxBridge} implements it
 * (#44).
 */
public interface ShapesBridge
{
    /** {@code addShape(optionsJson)}: the uid (accepted, created on the EDT) or {@code 'null'}. */
    @BridgeMethod
    default String addShape(String optionsJson)
    {
        return Domains.of(this).shapes.addShape(optionsJson);
    }

    /** {@code addCircle(optionsJson)}: the uid or {@code 'null'}. */
    @BridgeMethod
    default String addCircle(String optionsJson)
    {
        return Domains.of(this).shapes.addCircle(optionsJson);
    }

    /** {@code addEllipse(optionsJson)}: the uid or {@code 'null'}. */
    @BridgeMethod
    default String addEllipse(String optionsJson)
    {
        return Domains.of(this).shapes.addEllipse(optionsJson);
    }

    /** {@code addRectangle(optionsJson)}: the uid or {@code 'null'}. */
    @BridgeMethod
    default String addRectangle(String optionsJson)
    {
        return Domains.of(this).shapes.addRectangle(optionsJson);
    }

    /** {@code updateShape(uid, optionsJson)}: {@code 'true'} for this plugin's shape and a valid patch (queued), else {@code 'false'}. */
    @BridgeMethod
    default String updateShape(String uid, String optionsJson)
    {
        return Domains.of(this).shapes.updateShape(uid, optionsJson);
    }

    /** {@code removeShape(uid)}: {@code 'true'} for this plugin's shape (queued), else {@code 'false'}. */
    @BridgeMethod
    default String removeShape(String uid)
    {
        return Domains.of(this).shapes.removeShape(uid);
    }

    /** {@code getPluginShapes()}: JSON {@code MapItemData[]} of this plugin's shapes. */
    @BridgeMethod
    default String getPluginShapes()
    {
        return Domains.of(this).shapes.getPluginShapes();
    }
}
