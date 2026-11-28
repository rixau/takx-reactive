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
 * #41: the runtime initialises {@code javafx.scene.Node} and {@code NodeHelper} itself, before the first JFXPanel, so
 * the EDT (docking: {@code JFXPanel.addNotify} -> {@code SwingNodeHelper} -> {@code NodeHelper}) and the JavaFX
 * thread (the first {@code new WebView()} -> {@code Node}) can't each start one half of that class initialisation
 * cycle and wait for each other forever. Runs in a fresh JVM, since this one has long initialised both. Needs no
 * display: neither class needs the toolkit.
 */
class SceneGraphInitTest
{
    /** Child JVM: prints which scene graph classes still need initialising, before and after ensureInitialized. */
    public static void main(String[] args) throws Exception
    {
        final ClassLoader l = javafx.application.Platform.class.getClassLoader();
        final StringBuilder b = new StringBuilder();
        b.append("before:").append(pending(l)).append('\n');
        ReactiveRuntime.ensureInitialized();
        b.append("after:").append(pending(l)).append('\n');
        System.out.print(b);
        System.out.flush();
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
    void sceneGraphClassesAreInitialisedBeforeTheFirstPanel() throws IOException, InterruptedException
    {
        assumeTrue(canAsk(), "this JDK's sun.misc.Unsafe has no shouldBeInitialized");
        final Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        final Process p = new ProcessBuilder(List.of(java.toString(), "-cp", System.getProperty("java.class.path"),
                SceneGraphInitTest.class.getName())).redirectErrorStream(true).start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "child JVM did not finish");
        final String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.exitValue(), out);
        // The check means something only if the classes really were uninitialised before.
        assertTrue(out.contains("before: javafx.scene.Node com.sun.javafx.scene.NodeHelper\n"), out);
        assertTrue(out.contains("after:\n"), "still uninitialised after ensureInitialized: " + out);
    }
}
