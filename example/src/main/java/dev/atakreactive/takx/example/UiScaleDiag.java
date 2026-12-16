package dev.atakreactive.takx.example;

import dev.atakreactive.takx.runtime.ReactivePanel;

import javax.swing.Icon;
import javax.swing.UIManager;
import java.awt.Font;
import java.awt.GraphicsConfiguration;
import java.awt.Toolkit;

/**
 * Where TAKX's UI scale comes from, for the {@code ui-scale} check's detail and the decision log (#155,
 * docs/decisions/155-hidpi-zoom.md). Diagnostics only: the check compares against {@code TakxTruth}'s reading, never
 * against these values.
 */
final class UiScaleDiag
{
    private UiScaleDiag()
    {
    }

    /** One line: FlatLaf's user scale, Java2D's scale, the runtime's zoom, and what they come from. EDT. */
    static String describe(ReactivePanel panel)
    {
        final GraphicsConfiguration gc = panel.getGraphicsConfiguration();
        final Font f = UIManager.getFont("defaultFont");
        final Icon cb = UIManager.getIcon("CheckBox.icon");
        final Toolkit tk = Toolkit.getDefaultToolkit();
        final Object dpi = tk.getDesktopProperty("gnome.Xft/DPI");
        return "FlatLaf UIScale.getUserScaleFactor " + flatLafUserScale()
                + ", Java2D scale " + (gc == null ? "?" : gc.getDefaultTransform().getScaleX())
                + ", runtime zoom " + zoom(panel)
                + ", defaultFont " + (f == null ? "none" : f.getFamily() + " " + f.getSize2D())
                + ", CheckBox.icon " + (cb == null ? "none" : cb.getIconWidth())
                + ", ScrollBar.width " + UIManager.get("ScrollBar.width") + " -> JScrollBar "
                + new javax.swing.JScrollBar(javax.swing.JScrollBar.VERTICAL).getPreferredSize().width
                + ", Label.font " + (UIManager.getFont("Label.font") == null ? "none" : UIManager.getFont("Label.font").getSize2D())
                + ", gnome.Xft/DPI " + (dpi instanceof Integer i ? i / 1024.0 : dpi)
                + ", gnome.Gtk/FontName " + tk.getDesktopProperty("gnome.Gtk/FontName")
                + ", -Dflatlaf.uiScale=" + System.getProperty("flatlaf.uiScale")
                + ", -Dsun.java2d.uiScale=" + System.getProperty("sun.java2d.uiScale")
                + ", GDK_SCALE=" + System.getenv("GDK_SCALE")
                + ", GDK_DPI_SCALE=" + System.getenv("GDK_DPI_SCALE")
                + ", LaF " + UIManager.getLookAndFeel().getClass().getName();
    }

    /** The runtime's zoom; "none" on a runtime before #155 (the "before" numbers in the decision file). */
    private static String zoom(ReactivePanel panel)
    {
        try
        {
            return String.valueOf(panel.uiZoom());
        } catch (NoSuchMethodError e)
        {
            return "none (runtime before #155)";
        }
    }

    /**
     * FlatLaf's {@code UIScale.getUserScaleFactor()}, reflectively (found from the look and feel's {@code FlatLaf}
     * superclass, as the runtime does; no FlatLaf package name in public code), or a reason it can't be read.
     */
    private static String flatLafUserScale()
    {
        try
        {
            for (Class<?> l = UIManager.getLookAndFeel().getClass(); l != null; l = l.getSuperclass())
            {
                if (!l.getSimpleName().equals("FlatLaf")) continue;
                final Class<?> c = Class.forName(l.getPackageName() + ".util.UIScale", true, l.getClassLoader());
                return String.valueOf(c.getMethod("getUserScaleFactor").invoke(null));
            }
            return "none (not FlatLaf)";
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e)
        {
            return "unavailable (" + e + ")";
        }
    }
}
