package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * #41: a new panel initialises {@code javafx.scene.Node} and {@code NodeHelper} on the EDT right after its JFXPanel
 * (toolkit up) and before it queues the WebView to the JavaFX thread or can be docked, so the EDT (docking:
 * {@code JFXPanel.addNotify} -> {@code SwingNodeHelper} -> {@code NodeHelper}) and the JavaFX thread (the first
 * {@code new WebView()} -> {@code Node}) can't each start one half of that class initialisation cycle and wait for
 * each other forever. Runs in a fresh JVM, since this one has long initialised both; like the other Fx tests it
 * needs a display (xvfb in CI).
 */
class SceneGraphInitTest
{
    /**
     * Child JVM. Starts the toolkit with a plain JFXPanel and stalls the JavaFX thread, so only the EDT can initialise
     * anything; prints which classes are still uninitialised then, and right after building a ReactivePanel in the
     * same EDT task (the moment it could be docked).
     */
    public static void main(String[] args) throws Exception
    {
        final ClassLoader l = javafx.application.Platform.class.getClassLoader();
        final StringBuilder b = new StringBuilder();
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch stalled = new java.util.concurrent.CountDownLatch(1);
        javax.swing.SwingUtilities.invokeAndWait(() -> {
            try
            {
                new javafx.embed.swing.JFXPanel();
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
                ReactivePanel.builder("scene-graph-init", SceneGraphInitTest.class).webRoot("testweb")
                        .bridge(new TestBridge()).build();
                b.append("panel built:").append(pending(l)).append('\n');
            } catch (Exception e)
            {
                b.append("error: ").append(e).append('\n');
            }
        });
        release.countDown();
        System.out.print(b);
        System.out.flush();
        Runtime.getRuntime().halt(0);
    }

    /** The scene graph classes not yet initialised in this JVM, as reported by the VM. */
    private static String pending(ClassLoader l) throws Exception
    {
        final StringBuilder b = new StringBuilder();
        for (String name : ReactiveRuntime.SCENE_GRAPH_CLASSES)
        {
            if (shouldBeInitialized(Class.forName(name, false, l))) b.append(' ').append(name);
        }
        return b.toString();
    }

    private static boolean shouldBeInitialized(Class<?> c) throws Exception
    {
        return (Boolean) shouldBeInitialized().invoke(unsafe(), c);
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

    @Test
    void sceneGraphClassesAreInitialisedBeforeThePanelCanBeDocked() throws IOException, InterruptedException
    {
        assumeTrue(canAsk(), "this JDK's sun.misc.Unsafe has no shouldBeInitialized");
        final Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        final ProcessBuilder pb = new ProcessBuilder(List.of(java.toString(), "-cp", System.getProperty("java.class.path"),
                "-Dprojectdata.dir=" + System.getProperty("projectdata.dir"), SceneGraphInitTest.class.getName()));
        final Process p = pb.redirectErrorStream(true).start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "child JVM did not finish");
        final String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.exitValue(), out);
        // The check means something only if starting the toolkit left both classes uninitialised.
        assertTrue(out.contains("toolkit up: javafx.scene.Node com.sun.javafx.scene.NodeHelper\n"), out);
        assertTrue(out.contains("panel built:\n"), "still uninitialised when the panel could be docked: " + out);
    }
}
