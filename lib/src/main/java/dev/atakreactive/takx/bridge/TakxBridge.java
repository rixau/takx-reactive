package dev.atakreactive.takx.bridge;

import gov.takx.api.coordinatesystem.ILocation;
import gov.takx.api.mapobject.IMapObject;
import gov.takx.api.ui.IUISpaceManager;

/**
 * Placeholder for the bridge (#9). It uses TAKX API types so that the build
 * proves every TAKX jar is on the compile classpath: the platform jar, and the
 * kernel jars that hold the supertypes of {@link ILocation} (getLatitude) and
 * {@link IMapObject} (getName).
 */
public final class TakxBridge
{
    /** The TAKX service the bridge will dock panels through. */
    public static final Class<?> UI_SPACE_MANAGER = IUISpaceManager.class;

    private TakxBridge()
    {
    }

    /** Placeholder for the map item encoding Phase 3 adds. */
    static String describe(IMapObject item, ILocation location)
    {
        return item.getName() + " @ " + location.getLatitude() + "," + location.getLongitude();
    }
}
