package dev.atakreactive.takx.bridge;

import gov.takx.api.ui.IUISpaceManager;

/**
 * Placeholder for the bridge (#9). It references a TAKX API type so that the
 * build proves the TAKX platform jar is on the compile classpath.
 */
public final class TakxBridge
{
    /** The TAKX service the bridge will dock panels through. */
    public static final Class<?> UI_SPACE_MANAGER = IUISpaceManager.class;

    private TakxBridge()
    {
    }
}
