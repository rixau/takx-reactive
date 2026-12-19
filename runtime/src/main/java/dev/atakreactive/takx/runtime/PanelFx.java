package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.javafx.TakxJavaFx;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Scene;
import javafx.scene.web.WebView;

import javax.swing.JComponent;

/**
 * The calls of {@link ReactivePanel} whose bytecode makes the verifier load JavaFX classes (a {@code JFXPanel} used as
 * a Swing component, a {@code WebView} as a scene root), kept out of {@code ReactivePanel} itself (#304). In TAKX,
 * JavaFX comes from the JavaFX host's private module: without the host, {@code ReactivePanel} must still link, so its
 * builder can show a plain Swing message instead of failing with {@code NoClassDefFoundError}. This class is only
 * loaded once the host is known to be there. (The JavaFX-side code of a panel is in its inner class {@code Fx}.)
 */
final class PanelFx
{
    private PanelFx()
    {
    }

    /** EDT: the host's {@code newJfxPanel()}, as a Swing component. */
    static JComponent newJfxPanel()
    {
        return TakxJavaFx.newJfxPanel();
    }

    /** FX thread: shows {@code view} in {@code panel} (a JFXPanel from {@link #newJfxPanel()}). */
    static void show(JComponent panel, WebView view)
    {
        ((JFXPanel) panel).setScene(new Scene(view));
    }

    /** Tests and the panel test hook: {@code panel}'s WebView, or null before it is created and after destroy(). */
    static WebView webView(ReactivePanel panel)
    {
        return panel.view;
    }

    /** FX thread: empties {@code panel}. */
    static void clear(JComponent panel)
    {
        ((JFXPanel) panel).setScene(null);
    }
}
