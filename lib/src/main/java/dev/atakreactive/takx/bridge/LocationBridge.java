package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.BridgeMethod;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code LocationBridge} (Location and camera: the self position, the
 * map centre, panning; spec/contract/location.yaml), implemented by #45 in {@link LocationDomain}. Event
 * {@code selfLocationChanged} runs while the page is subscribed to it (BHV-HO-06).
 * <p>
 * Public so the runtime can call its {@code @BridgeMethod} methods, the only ones the page sees (#187); only {@link TakxBridge} implements it
 * (#44).
 */
public interface LocationBridge
{
    /** JSON {@code SelfLocation}, or {@code 'null'} when TAKX has no self position (BHV-HO-43). */
    @BridgeMethod
    default String getSelfLocation()
    {
        return Domains.of(this).location.getSelfLocation();
    }

    /** JSON {@code GeoPoint} {@code {lat, lng}} of the primary globe's centre, or {@code 'null'} (BHV-HO-44). */
    @BridgeMethod
    default String getMapCenter()
    {
        return Domains.of(this).location.getMapCenter();
    }

    /**
     * Moves the camera to (lat, lng) on the EDT after the call returned. {@code zoom > 0} is a web map zoom level
     * (#45); {@code zoom <= 0} keeps the current zoom (BHV-HO-45).
     */
    @BridgeMethod
    default void panTo(double lat, double lng, double zoom)
    {
        Domains.of(this).location.panTo(lat, lng, zoom);
    }
}
