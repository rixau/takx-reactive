package dev.atakreactive.takx.javafx;

import javafx.embed.swing.JFXPanel;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * #41, ported from the runtime: {@link TakxJavaFx#newJfxPanel()} initialises {@code javafx.scene.Node} and
 * {@code NodeHelper} on the EDT right after its JFXPanel (toolkit up) and before it returns, so a caller can't queue
 * the WebView to the JavaFX thread or dock the panel first, and the EDT (docking: {@code JFXPanel.addNotify} ->
 * {@code SwingNodeHelper} -> {@code NodeHelper}) and the JavaFX thread (the first {@code new WebView()} -> {@code Node})
 * can't each start one half of that class initialisation cycle and wait for each other forever. Each case runs in a
 * fresh JVM. Needs a display.
 */
class SceneGraphInitTest
{
    /**
     * Child JVM. Default mode: starts the toolkit with a plain JFXPanel and stalls the JavaFX thread, so only the EDT
     * can initialise anything; prints which classes are still uninitialised then, and right after newJfxPanel() in
     * the same EDT task (the moment the panel could be docked). "first-panel": newJfxPanel() starts the toolkit itself,
     * as in TAKX.
     */
    public static void main(String[] args) throws Exception
    {
        final StringBuilder b = new StringBuilder();
        if (args.length > 0 && args[0].equals("first-panel"))
        {
            javax.swing.SwingUtilities.invokeAndWait(() -> {
                TakxJavaFx.newJfxPanel();
                final TakxJavaFx.Diagnostics d = TakxJavaFx.diagnostics();
                b.append("jfxPanelsAtInit=").append(d.jfxPanelsAtSceneGraphInit()).append(" initialised=")
                        .append(d.sceneGraphInitialized()).append('\n');
            });
            ChildJvm.exit(b);
            return;
        }
        final ClassLoader l = javafx.application.Platform.class.getClassLoader();
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch stalled = new CountDownLatch(1);
        javax.swing.SwingUtilities.invokeAndWait(() -> {
            try
            {
                new JFXPanel();
                javafx.application.Platform.runLater(() -> {
                    stalled.countDown();
                    try
                    {
                        release.await(60, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored)
                    {
                        // exiting
                    }
                });
                if (!stalled.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("FX thread never ran");
                b.append("toolkit up:").append(pending(l)).append('\n');
                TakxJavaFx.newJfxPanel();
                b.append("panel built:").append(pending(l)).append('\n');
            } catch (Exception e)
            {
                b.append("error: ").append(e).append('\n');
            }
        });
        release.countDown();
        ChildJvm.exit(b);
    }

    /** Pre-init after the first JFXPanel (so the EDT doesn't create the toolkit), before newJfxPanel returns. */
    @Test
    void preInitRunsRightAfterTheFirstPanel() throws Exception
    {
        final String out = ChildJvm.run(SceneGraphInitTest.class, List.of(), "first-panel");
        assertTrue(out.contains("jfxPanelsAtInit=1 initialised=true\n"), out);
    }

    @Test
    void sceneGraphClassesAreInitialisedBeforeThePanelCanBeDocked() throws Exception
    {
        assumeTrue(canAsk(), "this JDK's sun.misc.Unsafe has no shouldBeInitialized");
        final String out = ChildJvm.run(SceneGraphInitTest.class, List.of());
        // The check means something only if starting the toolkit left both classes uninitialised.
        assertTrue(out.contains("toolkit up: javafx.scene.Node com.sun.javafx.scene.NodeHelper\n"), out);
        assertTrue(out.contains("panel built:\n"), "still uninitialised when the panel could be docked: " + out);
    }

    /** The scene graph classes not yet initialised in this JVM, as reported by the VM. */
    private static String pending(ClassLoader l) throws Exception
    {
        final StringBuilder b = new StringBuilder();
        for (String name : SceneGraphInit.SCENE_GRAPH_CLASSES)
        {
            if ((Boolean) shouldBeInitialized().invoke(unsafe(), Class.forName(name, false, l))) b.append(' ').append(name);
        }
        return b.toString();
    }

    private static Object unsafe() throws Exception
    {
        final Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return f.get(null);
    }

    private static Method shouldBeInitialized() throws Exception
    {
        return Class.forName("sun.misc.Unsafe").getMethod("shouldBeInitialized", Class.class);
    }

    private static boolean canAsk()
    {
        try
        {
            shouldBeInitialized();
            return true;
        } catch (Exception e)
        {
            return false;
        }
    }
}
