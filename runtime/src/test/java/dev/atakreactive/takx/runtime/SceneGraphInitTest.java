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
    /** The classes the JavaFX host initialises on the EDT after the first JFXPanel (its SceneGraphInit, #41). */
    private static final String[] SCENE_GRAPH_CLASSES = {"javafx.scene.Node", "com.sun.javafx.scene.NodeHelper"};

    /**
     * Child JVM. Starts the toolkit with a plain JFXPanel and stalls the JavaFX thread, so only the EDT can initialise
     * anything; prints which classes are still uninitialised then, and right after building a ReactivePanel in the
     * same EDT task (the moment it could be docked).
     */
    public static void main(String[] args) throws Exception
    {
        if (args.length > 0 && args[0].equals("first-panel"))
        {
            firstPanel();
            return;
        }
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

    /**
     * Child JVM, other mode: the first ReactivePanel of the JVM starts the toolkit itself, as in TAKX. Prints how many
     * JFXPanels existed when the classes were initialised (0 would mean the EDT created the toolkit and waited for
     * the render thread) and whether the panel queued its WebView only after that.
     */
    private static void firstPanel() throws Exception
    {
        final StringBuilder b = new StringBuilder();
        javax.swing.SwingUtilities.invokeAndWait(() -> {
            final ReactivePanel p = ReactivePanel.builder("scene-graph-first", SceneGraphInitTest.class)
                    .webRoot("testweb").bridge(new TestBridge()).build();
            b.append("jfxPanelsAtInit=").append(dev.atakreactive.takx.javafx.TakxJavaFx.diagnostics().jfxPanelsAtSceneGraphInit())
                    .append(" webViewQueuedAfterInit=").append(p.webViewQueuedAfterSceneGraphInit()).append('\n');
        });
        System.out.print(b);
        System.out.flush();
        Runtime.getRuntime().halt(0);
    }

    private static String child(String... args) throws IOException, InterruptedException
    {
        final Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        final List<String> cmd = new java.util.ArrayList<>(List.of(java.toString(), "-cp",
                System.getProperty("java.class.path"), "-Dprojectdata.dir=" + System.getProperty("projectdata.dir"),
                "-Duser.home=" + System.getProperty("user.home"),
                SceneGraphInitTest.class.getName()));
        cmd.addAll(List.of(args));
        final Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "child JVM did not finish");
        final String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.exitValue(), out);
        return out;
    }

    /**
     * The order inside the constructor: pre-init after the first JFXPanel (so the EDT doesn't create the toolkit)
     * and before the WebView is queued to the FX thread (so the FX thread can't start Node first).
     */
    @Test
    void preInitRunsAfterTheToolkitAndBeforeTheWebViewIsQueued() throws Exception
    {
        final String out = child("first-panel");
        assertTrue(out.contains("jfxPanelsAtInit=1 webViewQueuedAfterInit=true\n"), out);
    }

    /** The scene graph classes not yet initialised in this JVM, as reported by the VM. */
    private static String pending(ClassLoader l) throws Exception
    {
        final StringBuilder b = new StringBuilder();
        for (String name : SCENE_GRAPH_CLASSES)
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
        final String out = child();
        // The check means something only if starting the toolkit left both classes uninitialised.
        assertTrue(out.contains("toolkit up: javafx.scene.Node com.sun.javafx.scene.NodeHelper\n"), out);
        assertTrue(out.contains("panel built:\n"), "still uninitialised when the panel could be docked: " + out);
    }
}
