package dev.atakreactive.takx.javafx;

import javafx.application.Platform;

/**
 * #41: the JavaFX classes whose static initialisers need each other and that the EDT and the JavaFX thread would
 * otherwise initialise at the same time. {@code javafx.scene.Node}'s initialiser registers itself with
 * {@code com.sun.javafx.scene.NodeHelper}, whose initialiser in turn forces {@code Node}'s. The first WebView
 * initialises them from {@code Node} on the JavaFX thread, while docking the first panel initialises them from
 * {@code NodeHelper} on the EDT ({@code JFXPanel.addNotify} uses {@code SwingNodeHelper}, a {@code NodeHelper}). If
 * both start together, each thread waits for the other's class initialisation lock and TAKX's EDT hangs for good.
 * <p>
 * {@link TakxJavaFx#newJfxPanel()} initialises them on the EDT right after creating the panel and before the caller can
 * queue anything to the JavaFX thread or dock it: then neither thread can enter the cycle through the other class. It
 * has to come after the first {@code JFXPanel}: {@code Node.<clinit>} calls {@code Toolkit.getToolkit()}, which before
 * the toolkit exists would create it here, on the EDT, and wait for the Quantum render thread, work {@code JFXPanel}
 * otherwise does on a helper thread while the EDT keeps pumping. Once the toolkit exists both initialisers only set
 * static fields and read it, so this doesn't wait on any JavaFX thread. Once per JVM, since the host is.
 */
final class SceneGraphInit
{
    static final String[] SCENE_GRAPH_CLASSES = {"javafx.scene.Node", "com.sun.javafx.scene.NodeHelper"};

    private static volatile boolean done;
    /** JFXPanels that existed when {@link #run} first ran (-1: not yet); 1 when it ran right after the first. */
    private static volatile int jfxPanelsAtInit = -1;

    private SceneGraphInit()
    {
    }

    /** EDT, after a JFXPanel exists. Idempotent; logs how long the EDT spent. */
    static void run(int jfxPanelsNow)
    {
        if (done) return;
        jfxPanelsAtInit = jfxPanelsNow;
        final long t0 = System.nanoTime();
        final ClassLoader loader = Platform.class.getClassLoader();
        for (String name : SCENE_GRAPH_CLASSES)
        {
            try
            {
                Class.forName(name, true, loader);
            } catch (ClassNotFoundException | LinkageError e)
            {
                TakxJavaFx.log.warn("[takx-reactive-javafx] could not initialise {} up front; the first panel may race "
                        + "the JavaFX thread for it", name, e);
            }
        }
        done = true;
        TakxJavaFx.log.info("[takx-reactive-javafx] scene graph classes initialised on {} in {} us (#41)",
                Thread.currentThread().getName(), (System.nanoTime() - t0) / 1000);
    }

    static boolean done()
    {
        return done;
    }

    static int jfxPanelsAtInit()
    {
        return jfxPanelsAtInit;
    }
}
