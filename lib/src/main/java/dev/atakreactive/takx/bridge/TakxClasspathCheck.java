package dev.atakreactive.takx.bridge;

import gov.takx.api.coordinatesystem.ILocation;
import gov.takx.api.mapobject.IMapObject;
import gov.takx.api.ui.IUISpaceManager;

/**
 * Compile-time check kept from the #5 placeholder. It uses TAKX API types so that the build
 * proves every TAKX jar is on the compile classpath: the platform jar, and the
 * kernel jars that hold the supertypes of {@link ILocation} (getLatitude) and
 * {@link IMapObject} (getName).
 */
final class TakxClasspathCheck
{
    /** The TAKX service the bridge will dock panels through. */
    public static final Class<?> UI_SPACE_MANAGER = IUISpaceManager.class;

    private TakxClasspathCheck()
    {
    }

    /** Placeholder for the map item encoding Phase 3 adds. */
    static String describe(IMapObject item, ILocation location)
    {
        return item.getName() + " @ " + location.getLatitude() + "," + location.getLongitude();
    }
}
