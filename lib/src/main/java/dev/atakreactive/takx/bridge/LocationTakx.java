package dev.atakreactive.takx.bridge;

import java.beans.PropertyChangeListener;

/**
 * What {@link LocationDomain} needs from TAKX, all on the EDT. {@link LocationTakxServices} is TAKX; JUnit uses a fake,
 * since TAKX's {@code GeoPoint} and globe types need native and WorldWind classes unit tests don't have.
 */
interface LocationTakx
{
    /**
     * A position: degrees, metres HAE ({@code alt}), degrees true and metres per second; NaN for what TAKX doesn't
     * know. Only valid coordinates make a Fix.
     */
    record Fix(double lat, double lng, double alt, double bearing, double speed)
    {
        static Fix at(double lat, double lng)
        {
            return new Fix(lat, lng, Double.NaN, Double.NaN, Double.NaN);
        }
    }

    /** The primary globe's view: its camera's vertical field of view in degrees, and its height in pixels. */
    record View(double fovDegrees, int heightPx)
    {
        boolean usable()
        {
            return Double.isFinite(fovDegrees) && fovDegrees > 0 && fovDegrees < 180 && heightPx > 0;
        }
    }

    /** The primary globe's current view, or null without a globe. */
    View view();

    /** TAKX's self marker, or null; used as a listener target and compared by identity. */
    Object selfMarker();

    /** {@code marker}'s position, or null when it has no valid point (or {@code marker} is null). */
    Fix markerFix(Object marker);

    /** The active location provider's fix, or null without one. */
    Fix providerFix();

    /** Adds {@code l} for {@code marker}'s {@code Location} property, which TAKX fires when it moves the marker. */
    void listen(Object marker, PropertyChangeListener l);

    /** Removes what {@link #listen} added. */
    void unlisten(Object marker, PropertyChangeListener l);

    /** The primary globe's centre ({@code alt} NaN), or null without a globe or a valid centre. */
    Fix mapCenter();

    /** Flies the primary globe's camera to (lat, lng): {@code range} 0 keeps its distance, else that many metres. */
    void flyTo(double lat, double lng, double range);
}
