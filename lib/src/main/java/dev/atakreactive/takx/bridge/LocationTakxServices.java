package dev.atakreactive.takx.bridge;

import gov.tak.api.engine.map.IMapRendererEnums;
import gov.tak.api.engine.map.MapRenderer;
import gov.tak.api.engine.map.MapSceneModel;
import gov.tak.api.engine.map.coords.IGeoPoint;
import gov.tak.api.location.ILocationProviderManager;
import gov.tak.api.maps.PointMapItem;
import gov.tak.api.maps.coords.GeoPoint;
import gov.tak.api.maps.coords.GeoPointMetaData;
import gov.tak.api.util.AttributeSet;
import gov.takx.api.globe.IGlobeDelegate;
import gov.takx.api.globe.IGlobeManager;
import gov.takx.api.globe.IGlobeViewController;
import gov.takx.api.mapobject.IMapObjectManager;

import java.beans.PropertyChangeListener;

/**
 * {@link LocationTakx} on TAKX 5.8's APIs (javap on platform-5.8.0.jar; docs/decisions/45-location-camera-coords.md):
 * <ul>
 * <li>self marker: {@code IMapObjectManager.getSelfMarker()}, a {@code PointMapItem} that TAKX's location tracker
 * moves with {@code setGeoPointMetaData} on every {@code LocationChanged}, firing property {@code "Location"}
 * ({@code IMapObject.LOCATION}); its heading and speed from {@code hasHeading/getHeading},
 * {@code hasSpeed/getSpeedInMps};</li>
 * <li>provider fix: {@code ILocationProviderManager.getCurrentLocation()}, whose metadata carries {@code "bearing"}
 * and {@code "speed"} (TAKX's network provider sets them from a CoT track);</li>
 * <li>camera: {@code IGlobeManager.getPrimaryGlobeDelegate()}: {@code getCenterLocation()};
 * {@code getGlobeViewController().goTo(lat, lng, zoom)} with zoom the camera's distance to the centre in metres, or
 * {@code goTo(lat, lng, false)}, which keeps the distance ({@code true} would cap it at a hundredth of the globe's
 * radius). Both fly (animated) and reset heading and tilt.</li>
 * </ul>
 * An altitude counts only if valid and HAE. Services are resolved through {@link TakxServices} (EDT).
 */
final class LocationTakxServices implements LocationTakx
{
    /** TAKX's self marker property for its position ({@code IMapObject.LOCATION}). */
    static final String LOCATION_PROPERTY = "Location";

    private final TakxServices services;

    LocationTakxServices(TakxServices services)
    {
        this.services = services;
    }

    @Override
    public Object selfMarker()
    {
        return services.find(IMapObjectManager.class).map(IMapObjectManager::getSelfMarker).orElse(null);
    }

    @Override
    public Fix markerFix(Object marker)
    {
        if (!(marker instanceof PointMapItem m)) return null;
        final GeoPoint p = m.getPoint();
        if (p == null || !p.isValid()) return null;
        return new Fix(p.getLatitude(), p.getLongitude(), hae(p), m.hasHeading() ? m.getHeading() : Double.NaN,
                m.hasSpeed() ? m.getSpeedInMps() : Double.NaN);
    }

    @Override
    public Fix providerFix()
    {
        final GeoPointMetaData fix = services.find(ILocationProviderManager.class)
                .map(ILocationProviderManager::getCurrentLocation).orElse(null);
        final GeoPoint p = fix == null ? null : fix.get();
        if (p == null || !p.isValid()) return null;
        final AttributeSet meta = fix.getMetaData();
        return new Fix(p.getLatitude(), p.getLongitude(), hae(p), attribute(meta, "bearing"), attribute(meta, "speed"));
    }

    @Override
    public void listen(Object marker, PropertyChangeListener l)
    {
        ((PointMapItem) marker).addPropertyChangeListener(LOCATION_PROPERTY, l);
    }

    @Override
    public void unlisten(Object marker, PropertyChangeListener l)
    {
        ((PointMapItem) marker).removePropertyChangeListener(LOCATION_PROPERTY, l);
    }

    @Override
    public Fix mapCenter()
    {
        final IGlobeDelegate globe = services.get(IGlobeManager.class).getPrimaryGlobeDelegate();
        final GeoPoint c = globe == null ? null : globe.getCenterLocation();
        return c == null || !c.isValid() ? null : Fix.at(c.getLatitude(), c.getLongitude());
    }

    /**
     * The scene model {@code GlobeViewController.goTo(lat, lng, zoom)} itself uses
     * ({@code getMapSceneModel(false, UpperLeft)}): its camera's {@code fov} (degrees) and its {@code height}.
     */
    @Override
    public View view()
    {
        final IGlobeDelegate globe = services.get(IGlobeManager.class).getPrimaryGlobeDelegate();
        final MapRenderer<?> renderer = globe == null ? null : globe.getPortableMapRenderer();
        final MapSceneModel scene = renderer == null ? null
                : renderer.getMapSceneModel(false, IMapRendererEnums.DisplayOrigin.UpperLeft);
        if (scene == null || scene.camera == null) return null;
        return new View(scene.camera.fov, scene.height);
    }

    @Override
    public void flyTo(double lat, double lng, double range)
    {
        final IGlobeDelegate globe = services.get(IGlobeManager.class).getPrimaryGlobeDelegate();
        if (globe == null)
        {
            TakxBridge.log.info("[takx-reactive] panTo: TAKX has no primary globe; nothing done");
            return;
        }
        final IGlobeViewController view = range > 0 ? globe.getGlobeViewController() : null;
        if (view != null) view.goTo(lat, lng, range);
        else globe.goTo(lat, lng, false);
    }

    private static double hae(GeoPoint p)
    {
        return p.isAltitudeValid() && p.getAltitudeReference() == IGeoPoint.AltitudeReference.HAE ? p.getAltitude() : Double.NaN;
    }

    private static double attribute(AttributeSet meta, String key)
    {
        if (meta == null || !meta.containsAttribute(key)) return Double.NaN;
        try
        {
            return meta.getDoubleAttribute(key, Double.NaN);
        } catch (RuntimeException e)
        {
            return Double.NaN; // not a double: unknown, not a failed read of the whole fix
        }
    }
}
