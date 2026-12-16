package dev.atakreactive.takx.runtime.testlaf.util;

import java.beans.PropertyChangeListener;
import java.beans.PropertyChangeSupport;

/**
 * Test stand-in for FlatLaf's {@code UIScale} (#155), with the members the runtime calls reflectively, by the same
 * names and signatures as FlatLaf 3.6: {@code getUserScaleFactor()} and the property change listeners, which get
 * {@code userScaleFactor} when the scale changes.
 */
public final class UIScale
{
    private static final PropertyChangeSupport changes = new PropertyChangeSupport(UIScale.class);
    private static volatile float scale = 1;

    private UIScale()
    {
    }

    public static float getUserScaleFactor()
    {
        return scale;
    }

    public static void addPropertyChangeListener(PropertyChangeListener l)
    {
        changes.addPropertyChangeListener(l);
    }

    public static void removePropertyChangeListener(PropertyChangeListener l)
    {
        changes.removePropertyChangeListener(l);
    }

    /** Tests: sets the scale and fires {@code userScaleFactor}, as FlatLaf does, on the calling thread. */
    public static void setUserScaleFactor(float f)
    {
        final float old = scale;
        scale = f;
        changes.firePropertyChange("userScaleFactor", old, f);
    }

    /** Tests: how many listeners are registered. */
    public static int listeners()
    {
        return changes.getPropertyChangeListeners().length;
    }
}
