package dev.atakreactive.takx.runtime;

import gov.takx.api.ui.IUISpaceManager;
import javafx.application.Platform;

/**
 * Placeholder for the shared JavaFX runtime (#6). It references both a JavaFX
 * and a TAKX API type so that the build proves both are on the classpath.
 */
public final class ReactiveRuntime
{
    /** JavaFX entry point the runtime will own. */
    public static final Class<?> FX_PLATFORM = Platform.class;

    /** The TAKX service panels are docked through. */
    public static final Class<?> UI_SPACE_MANAGER = IUISpaceManager.class;

    private ReactiveRuntime()
    {
    }
}
