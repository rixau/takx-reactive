package dev.atakreactive.takx.runtime;

import javax.swing.LookAndFeel;
import javax.swing.UIManager;
import java.beans.PropertyChangeListener;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The WebView zoom that makes one CSS px of a panel's page as many Swing px as TAKX's UI scale (#155,
 * docs/decisions/155-hidpi-zoom.md).
 * <p>
 * TAKX's look and feel, FlatLaf, scales fonts and components itself by its <i>user scale factor</i> (from the
 * desktop's font DPI, {@code Xft/DPI} 192 on GNOME at 200%, or {@code -Dflatlaf.uiScale}), while Java2D, and so the
 * {@code JFXPanel}, stays at 1x. The WebView only follows Java2D's scale, so without a zoom the page lays out one CSS
 * px per Swing px and comes out at half size. A Java2D scale ({@code GDK_SCALE}, {@code -Dsun.java2d.uiScale}) is
 * already in every Swing px, and the {@code JFXPanel} renders at it by itself; FlatLaf's user scale is then 1.
 * <p>
 * FlatLaf's factor is read reflectively, so the runtime has no FlatLaf dependency: FlatLaf's base look and feel class
 * (simple name {@code FlatLaf}) is found in the current look and feel's class hierarchy, and {@code UIScale} in its
 * package's {@code util} subpackage, through its class loader, {@code UIScale.getUserScaleFactor()} is called. No
 * FlatLaf package name is written here (TAKX's jar list is private, docs/decisions/112-takx-jar-list-private.md).
 * Another look and feel gives 1.
 * {@code -Dtakx.reactive.zoom.<plugin id>=<factor>} overrides it for one plugin. Read on the EDT.
 */
final class UiZoom
{
    /** {@code -Dtakx.reactive.zoom.<plugin id>}: a zoom factor for that plugin's panels, instead of TAKX's scale. */
    static final String OVERRIDE_PREFIX = "takx.reactive.zoom.";
    static final double MIN = 0.25;
    static final double MAX = 8;
    /** FlatLaf's base look and feel class, by simple name. */
    static final String FLATLAF_LAF = "FlatLaf";
    /** FlatLaf's scale class, relative to the base class's package. */
    static final String FLATLAF_UISCALE = ".util.UIScale";

    private UiZoom()
    {
    }

    /** A zoom and where it came from (for the log). */
    record Reading(double zoom, String source)
    {
    }

    /**
     * The zoom for {@code owner}'s panels: the override if it is set and valid, else FlatLaf's user scale, else 1.
     *
     * @param properties system properties ({@code System::getProperty} in the runtime)
     * @param flatLaf    FlatLaf's user scale, or null without FlatLaf ({@link #flatLafUserScale()} in the runtime)
     */
    static Reading read(String owner, Function<String, String> properties, Supplier<Double> flatLaf)
    {
        final String key = OVERRIDE_PREFIX + owner;
        final String raw = properties.apply(key);
        if (raw != null && !raw.isBlank())
        {
            final Double v = parse(raw);
            if (v != null) return new Reading(v, "-D" + key + "=" + raw.trim());
            ReactiveRuntime.log.warn("[takx-reactive] {}: ignoring -D{}={}: not a factor between {} and {} (like 1.5 or 150%)",
                    owner, key, raw, MIN, MAX);
        }
        final Double s = flatLaf.get();
        if (s == null) return new Reading(1, "no FlatLaf user scale (look and feel " + lafName() + ")");
        if (!(s >= MIN && s <= MAX)) return new Reading(1, "FlatLaf user scale " + s + " out of range");
        return new Reading(s, "FlatLaf user scale");
    }

    /** {@code 1.5}, {@code 1.5x} or {@code 150%}, between {@link #MIN} and {@link #MAX}; else null. */
    static Double parse(String raw)
    {
        String s = raw.trim().toLowerCase(Locale.ROOT);
        double div = 1;
        if (s.endsWith("%"))
        {
            s = s.substring(0, s.length() - 1);
            div = 100;
        } else if (s.endsWith("x"))
        {
            s = s.substring(0, s.length() - 1);
        }
        try
        {
            final double v = Double.parseDouble(s.trim()) / div;
            return v >= MIN && v <= MAX ? v : null;
        } catch (NumberFormatException e)
        {
            return null;
        }
    }

    /** FlatLaf's {@code UIScale} class, if the current look and feel is FlatLaf; else null. EDT. */
    static Class<?> flatLafUiScaleClass()
    {
        final LookAndFeel laf = UIManager.getLookAndFeel();
        if (laf == null) return null;
        for (Class<?> c = laf.getClass(); c != null; c = c.getSuperclass())
        {
            if (!FLATLAF_LAF.equals(c.getSimpleName())) continue;
            try
            {
                return Class.forName(c.getPackageName() + FLATLAF_UISCALE, true, c.getClassLoader());
            } catch (ClassNotFoundException | LinkageError e)
            {
                return null;
            }
        }
        return null;
    }

    /** FlatLaf's user scale factor, or null if the look and feel isn't FlatLaf or it can't be read. EDT. */
    static Double flatLafUserScale()
    {
        final Class<?> c = flatLafUiScaleClass();
        if (c == null) return null;
        try
        {
            final Object v = c.getMethod("getUserScaleFactor").invoke(null);
            return v instanceof Number n ? n.doubleValue() : null;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] could not read FlatLaf's UI scale: {}", e.toString());
            return null;
        }
    }

    /**
     * Calls {@code UIScale.addPropertyChangeListener} or {@code removePropertyChangeListener} on {@code uiScale}
     * (FlatLaf fires {@code userScaleFactor} when its scale changes). False if it can't.
     */
    static boolean listen(Class<?> uiScale, PropertyChangeListener l, boolean add)
    {
        if (uiScale == null) return false;
        try
        {
            final Method m = uiScale.getMethod(add ? "addPropertyChangeListener" : "removePropertyChangeListener",
                    PropertyChangeListener.class);
            m.invoke(null, l);
            return true;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] could not {} FlatLaf's UI scale: {}", add ? "watch" : "stop watching",
                    e.toString());
            return false;
        }
    }

    private static String lafName()
    {
        final LookAndFeel laf = UIManager.getLookAndFeel();
        return laf == null ? "none" : laf.getClass().getName();
    }
}
