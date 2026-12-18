package dev.atakreactive.takx.javafx;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The host refuses to start JavaFX when another copy of OpenJFX already runs in the JVM (#301, from the #300 spike: an
 * old shared runtime that started JavaFX first left the new path failing with "No toolkit found"). The signal is the
 * JVM-wide {@code javafx.version} property, which any copy sets when it creates its toolkit; the host's own toolkit is
 * told apart by its {@code Toolkit} instance. Each case runs in a fresh JVM.
 */
class TakxJavaFxGuardTest
{
    public static void main(String[] args) throws Exception
    {
        final StringBuilder b = new StringBuilder();
        if (args[0].equals("late-other-copy"))
        {
            lateOtherCopy(b);
            return;
        }
        if (args[0].equals("own-toolkit-starting")) ownToolkitStarting(b);
        if (args[0].equals("other-copy")) startAnotherCopy(b);
        for (int i = 1; i <= 2; i++)
        {
            try
            {
                TakxJavaFx.ensureInitialized();
                b.append("call ").append(i).append(": started\n");
            } catch (IllegalStateException e)
            {
                b.append("call ").append(i).append(": refused: ").append(e.getMessage()).append('\n');
            }
        }
        final String[] edt = new String[1];
        javax.swing.SwingUtilities.invokeAndWait(() -> {
            try
            {
                TakxJavaFx.newJfxPanel();
                edt[0] = "panel created";
            } catch (IllegalStateException e)
            {
                edt[0] = "panel refused";
            }
        });
        b.append("newJfxPanel: ").append(edt[0]).append('\n');
        final TakxJavaFx.Diagnostics d = TakxJavaFx.diagnostics();
        b.append("initCount=").append(d.initCount()).append(" jfxPanels=").append(d.jfxPanels())
                .append(" refusal=").append(d.refusal() != null).append('\n');
        b.append("hostToolkit=").append(TakxJavaFx.ownToolkitExists()).append('\n');
        ChildJvm.exit(b);
    }

    /**
     * The review's scenario: a runtime calls ensureInitialized() early (no JavaFX yet, so the setup runs), then an old
     * shared runtime starts its own JavaFX, then the first newJfxPanel(). Without a second check that panel fails
     * inside OpenJFX ("No toolkit found") and nothing explains why.
     */
    private static void lateOtherCopy(StringBuilder b) throws Exception
    {
        TakxJavaFx.ensureInitialized();
        b.append("early setup: done\n");
        startAnotherCopy(b);
        final String[] edt = new String[1];
        javax.swing.SwingUtilities.invokeAndWait(() -> {
            try
            {
                TakxJavaFx.newJfxPanel();
                edt[0] = "panel created";
            } catch (IllegalStateException e)
            {
                edt[0] = "panel refused: " + e.getMessage();
            } catch (Throwable t)
            {
                edt[0] = "panel failed inside JavaFX: " + t;
            }
        });
        b.append("newJfxPanel: ").append(edt[0]).append('\n');
        try
        {
            TakxJavaFx.ensureInitialized();
            b.append("later ensureInitialized: started\n");
        } catch (IllegalStateException e)
        {
            b.append("later ensureInitialized: refused\n");
        }
        final TakxJavaFx.Diagnostics d = TakxJavaFx.diagnostics();
        b.append("initCount=").append(d.initCount()).append(" jfxPanels=").append(d.jfxPanels())
                .append(" refusal=").append(d.refusal() != null).append('\n');
        b.append("hostToolkit=").append(TakxJavaFx.ownToolkitExists()).append('\n');
        ChildJvm.exit(b);
    }

    /**
     * The host's own toolkit is being created right now on another thread: Toolkit.getToolkit() (static synchronized)
     * has set javafx.version but not yet assigned TOOLKIT. The host must wait for it, not take it for another copy.
     */
    private static void ownToolkitStarting(StringBuilder b) throws Exception
    {
        final ClassLoader l = javafx.application.Platform.class.getClassLoader();
        final Class<?> toolkit = Class.forName("com.sun.javafx.tk.Toolkit", true, l);
        final java.util.concurrent.CountDownLatch inside = new java.util.concurrent.CountDownLatch(1);
        final Thread t = new Thread(() -> {
            synchronized (toolkit)
            {
                System.setProperty("javafx.version", "21.0.5");
                inside.countDown();
                try
                {
                    Thread.sleep(500);
                    toolkit.getMethod("getToolkit").invoke(null);
                } catch (Exception e)
                {
                    e.printStackTrace();
                }
            }
        }, "own-toolkit-starter");
        t.start();
        b.append("own toolkit starting: ").append(inside.await(10, TimeUnit.SECONDS)).append('\n');
    }

    /** Another copy of OpenJFX, in a loader of its own (as another TAKX plugin module would have), starts JavaFX. */
    private static void startAnotherCopy(StringBuilder b) throws Exception
    {
        final List<URL> jars = new ArrayList<>();
        for (String p : System.getProperty("java.class.path").split(File.pathSeparator))
        {
            if (new File(p).getName().startsWith("javafx-")) jars.add(new File(p).toURI().toURL());
        }
        final ClassLoader other = new URLClassLoader("other-openjfx", jars.toArray(URL[]::new),
                ClassLoader.getPlatformClassLoader());
        final Class<?> platform = Class.forName("javafx.application.Platform", true, other);
        final CountDownLatch up = new CountDownLatch(1);
        platform.getMethod("startup", Runnable.class).invoke(null, (Runnable) up::countDown);
        b.append("other copy started: ").append(up.await(30, TimeUnit.SECONDS)).append(", javafx.version=")
                .append(System.getProperty("javafx.version")).append(", loader=")
                .append(platform.getClassLoader().getName()).append('\n');
    }

    private static void assertRefused(String out)
    {
        assertTrue(out.contains("call 1: refused: JavaFX is already running in this JVM from another copy of OpenJFX"), out);
        assertTrue(out.contains("plugin.takx-reactive-runtime-*.jar"), "the message names the likely cause: " + out);
        assertTrue(out.contains("call 2: refused: JavaFX is already running"), "the refusal sticks: " + out);
        assertTrue(out.contains("newJfxPanel: panel refused\n"), out);
        assertTrue(out.contains("initCount=0 jfxPanels=0 refusal=true\n"), out);
        // The host never touched its own toolkit.
        assertTrue(out.contains("hostToolkit=false\n"), out);
        // Logged once, as an error, however often it is asked.
        assertEquals(1, TakxJavaFxFxTest.count(out, "ERROR takx-reactive-javafx - [takx-reactive-javafx] JavaFX is already running"), out);
    }

    @Test
    void refusesWhenAnotherCopyOfOpenJfxStartedJavaFx() throws Exception
    {
        final String out = ChildJvm.run(TakxJavaFxGuardTest.class, List.of(), "other-copy");
        assertTrue(out.contains("other copy started: true, javafx.version=21.0.5, loader=other-openjfx\n"), out);
        assertRefused(out);
    }

    /** The marker alone (no display work at all): what a copy sets before its JavaFX thread even exists (#300). */
    @Test
    void refusesOnTheJavaFxVersionMarker() throws Exception
    {
        final String out = ChildJvm.run(TakxJavaFxGuardTest.class, List.of("-Djavafx.version=99.0.1"), "marker");
        assertRefused(out);
        assertTrue(out.contains("javafx.version=99.0.1 was set before this host started JavaFX"), out);
    }

    @Test
    void refusesWhenAnotherCopyStartsAfterTheSetupButBeforeTheFirstPanel() throws Exception
    {
        final String out = ChildJvm.run(TakxJavaFxGuardTest.class, List.of(), "late-other-copy");
        assertTrue(out.contains("early setup: done\n"), out);
        assertTrue(out.contains("other copy started: true, javafx.version=21.0.5, loader=other-openjfx\n"), out);
        assertTrue(out.contains("newJfxPanel: panel refused: JavaFX is already running in this JVM from another copy"),
                out);
        assertTrue(out.contains("later ensureInitialized: refused\n"), "the refusal sticks: " + out);
        assertTrue(out.contains("initCount=1 jfxPanels=0 refusal=true\n"), out);
        assertTrue(out.contains("hostToolkit=false\n"), out);
        assertEquals(1, TakxJavaFxFxTest.count(out, "ERROR takx-reactive-javafx - [takx-reactive-javafx] JavaFX is already running"), out);
    }

    @Test
    void waitsForItsOwnToolkitThatIsStartingInsteadOfRefusing() throws Exception
    {
        final String out = ChildJvm.run(TakxJavaFxGuardTest.class, List.of(), "own-toolkit-starting");
        assertTrue(out.contains("own toolkit starting: true\n"), out);
        assertTrue(out.contains("call 1: started\ncall 2: started\n"), out);
        assertTrue(out.contains("hostToolkit=true\n"), out);
        assertTrue(out.contains("refusal=false\n"), out);
    }

    /** Control: with nothing else running, the same steps start JavaFX through the host. */
    @Test
    void startsWhenNoOtherCopyRuns() throws Exception
    {
        final String out = ChildJvm.run(TakxJavaFxGuardTest.class, List.of(), "none");
        assertTrue(out.contains("call 1: started\ncall 2: started\nnewJfxPanel: panel created\n"), out);
        assertTrue(out.contains("initCount=1 jfxPanels=1 refusal=false\n"), out);
        assertTrue(out.contains("hostToolkit=true\n"), out);
    }
}
