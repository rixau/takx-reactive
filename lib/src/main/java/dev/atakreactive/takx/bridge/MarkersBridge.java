package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.BridgeMethod;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code MarkersBridge} (Markers: create, update, remove (the plugin's own, BHV-TX-11), icons; spec/contract/markers.yaml),
 * implemented by #46. Each method is a default method delegating to {@link MarkersDomain}, for example
 * <pre>{@code
 * default String addMarker(...) { return Domains.of(this).markers.addMarker(...); }
 * }</pre>
 * and the method's name leaves {@link MarkersDomain#PENDING}. Until a method is added here the page doesn't see it,
 * so the SDK reports it missing (#25) and the Test page skips its checks.
 * <p>
 * Public so the runtime can call its {@code @BridgeMethod} methods, the only ones the page sees (#187); only {@link TakxBridge} implements it
 * (#44).
 */
public interface MarkersBridge
{
    /** {@code addMarker(optionsJson)}: the uid (accepted, created on the EDT) or {@code 'null'}. */
    @BridgeMethod
    default String addMarker(String optionsJson)
    {
        return Domains.of(this).markers.addMarker(optionsJson);
    }

    /** {@code updateMarker(uid, optionsJson)}: {@code 'true'} (queued) or {@code 'false'}. */
    @BridgeMethod
    default String updateMarker(String uid, String optionsJson)
    {
        return Domains.of(this).markers.updateMarker(uid, optionsJson);
    }

    /** {@code removeMarker(uid)}: {@code 'true'} for this plugin's point marker (queued), else {@code 'false'}. */
    @BridgeMethod
    default String removeMarker(String uid)
    {
        return Domains.of(this).markers.removeMarker(uid);
    }

    /** {@code setMarkerIcon(uid, optionsJson)}: {@code 'true'} (queued) or {@code 'false'}. */
    @BridgeMethod
    default String setMarkerIcon(String uid, String optionsJson)
    {
        return Domains.of(this).markers.setMarkerIcon(uid, optionsJson);
    }
}
