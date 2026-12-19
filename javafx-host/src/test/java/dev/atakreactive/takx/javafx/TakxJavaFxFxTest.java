package dev.atakreactive.takx.javafx;

import javafx.embed.swing.JFXPanel;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The once-per-process setup and newJfxPanel(), in a JVM where nothing else has started JavaFX (as in TAKX with only the
 * host installed). Each check that depends on order runs in its own child JVM; the rest in this test class's own JVM
 * (forkEvery = 1). Needs a display.
 */
class TakxJavaFxFxTest
{
    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(60, TimeUnit.SECONDS);
    }

    @Test
    void versionsAreMethodsWithTheBuildsValues()
    {
        assertEquals(2, TakxJavaFx.apiLevel());
        assertTrue(TakxJavaFx.hostVersion().matches("[1-9][0-9]*\\.[0-9]+\\.[0-9]+"), TakxJavaFx.hostVersion());
        assertEquals("21.0.5", TakxJavaFx.openJfxVersion());
    }

    @Test
    void setupRunsOnceAndPanelsComeUpWithTheSceneGraphInitialised() throws Exception
    {
        assertEquals(0, TakxJavaFx.diagnostics().initCount());
        assertNull(System.getProperty(TakxJavaFx.JAVAFX_VERSION_PROPERTY), "JavaFX must not be up yet in this JVM");
        final JFXPanel first = onEdt(TakxJavaFx::newJfxPanel);
        final JFXPanel second = onEdt(TakxJavaFx::newJfxPanel);
        assertNotNull(first);
        assertNotNull(second);
        TakxJavaFx.ensureInitialized(); // again, off the EDT: a no-op
        final TakxJavaFx.Diagnostics d = TakxJavaFx.diagnostics();
        assertEquals(1, d.initCount(), d.toString());
        assertFalse(d.implicitExit(), d.toString());
        assertEquals("false", d.http2LoaderFlag(), d.toString());
        assertEquals(2, d.jfxPanels(), d.toString());
        assertTrue(d.firstJfxPanelMillis() >= 0 && d.lastJfxPanelMillis() >= 0, d.toString());
        assertTrue(d.sceneGraphInitialized(), d.toString());
        assertEquals(1, d.jfxPanelsAtSceneGraphInit(), d.toString());
        assertNull(d.refusal(), d.toString());
        // The toolkit is this host's own: what the "already running" guard relies on (OpenJFX internals, #300).
        assertSame(Boolean.TRUE, TakxJavaFx.ownToolkitExists());
        assertEquals("21.0.5", System.getProperty(TakxJavaFx.JAVAFX_VERSION_PROPERTY));
    }

    @Test
    void newJfxPanelRefusesOffTheEdt()
    {
        final IllegalStateException e = assertThrows(IllegalStateException.class, TakxJavaFx::newJfxPanel);
        assertTrue(e.getMessage().contains("EDT"), e.getMessage());
    }

    /** Child JVM: the log lines a TAKX log shows, from a fresh process. */
    public static void main(String[] args) throws Exception
    {
        final StringBuilder b = new StringBuilder();
        SwingUtilities.invokeAndWait(() -> {
            TakxJavaFx.newJfxPanel();
            TakxJavaFx.newJfxPanel();
        });
        b.append("glassGtkUiScale=").append(TakxJavaFx.diagnostics().glassGtkUiScale()).append('\n');
        ChildJvm.exit(b);
    }

    @Test
    void theHostLogsSetupAndToolkitStartOncePerProcess() throws Exception
    {
        final String out = ChildJvm.run(TakxJavaFxFxTest.class, List.of());
        assertEquals(1, count(out, "[takx-reactive-javafx] host "), out);
        assertTrue(out.contains(") initialised (init #1, implicitExit=false, com.sun.webkit.useHTTP2Loader=false"), out);
        assertEquals(1, count(out, "(JavaFX toolkit started)"), out);
        assertTrue(out.matches("(?s).*JFXPanel #1 created in \\d+ ms \\(JavaFX toolkit started\\).*"), out);
        assertTrue(out.matches("(?s).*JFXPanel #2 created in \\d+ ms \\(JavaFX toolkit already running\\).*"), out);
        assertEquals(1, count(out, "scene graph classes initialised"), out);
    }

    /** #155 in the host: -Dsun.java2d.uiScale=2 and no GTK scale gives JavaFX glass.gtk.uiScale=2.0, once. */
    @Test
    void java2dScaleReachesJavaFxOnLinux() throws Exception
    {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("os.name", "").toLowerCase().startsWith("linux"),
                "glass.gtk.uiScale is GTK's, so Linux only");
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("GDK_SCALE") == null,
                "GDK_SCALE is set in this environment, so the host rightly leaves the scale alone");
        final String out = ChildJvm.run(TakxJavaFxFxTest.class, List.of("-Dsun.java2d.uiScale=2"));
        assertTrue(out.contains("glassGtkUiScale=2.0\n"), out);
        assertEquals(1, count(out, "set -Dglass.gtk.uiScale=2.0"), out);
    }

    static int count(String s, String part)
    {
        int n = 0;
        for (int i = s.indexOf(part); i >= 0; i = s.indexOf(part, i + 1)) n++;
        return n;
    }
}
