package dev.atakreactive.takx.runtime;

import javafx.application.Platform;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The runtime ships one OpenJFX for Linux and Windows: the six {@code linux} jars plus a Windows overlay of the
 * entries only the {@code win} jars have (#102, docs/decisions/102-one-runtime-jar-for-linux-and-windows.md). The
 * test classpath is that same set, so this checks, on whichever OS runs it, that JavaFX picks this OS's glass and
 * pipeline from the right jar and that WebKit's natives load (a WebView runs script). CI runs it on Linux (xvfb) and
 * on windows-latest.
 */
class OpenJfxPlatformFxTest
{
    private static ReactivePanel panel;

    private enum Os
    {
        LINUX("com.sun.glass.ui.gtk.GtkApplication", "-linux.jar"),
        WINDOWS("com.sun.glass.ui.win.WinApplication", "-win-overlay.jar");

        final String glass;
        final String jarSuffix;

        Os(String glass, String jarSuffix)
        {
            this.glass = glass;
            this.jarSuffix = jarSuffix;
        }

        static Os current()
        {
            final String n = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (n.startsWith("windows")) return WINDOWS;
            if (n.startsWith("linux")) return LINUX;
            return null;
        }
    }

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(60, TimeUnit.SECONDS);
    }

    private static <T> T fx(Callable<T> c) throws Exception
    {
        final FutureTask<T> t = new FutureTask<>(c);
        Platform.runLater(t);
        return t.get(30, TimeUnit.SECONDS);
    }

    @BeforeAll
    static void startTheToolkitTheWayTakxDoes() throws Exception
    {
        panel = onEdt(() -> ReactivePanel.builder("platform-plugin", OpenJfxPlatformFxTest.class)
                .webRoot("testweb").bridge(new TestBridge()).build());
    }

    @AfterAll
    static void cleanup() throws Exception
    {
        if (panel != null) onEdt(() -> {
            panel.dispose();
            return null;
        });
    }

    @Test
    void glassComesFromThisOsesJar() throws Exception
    {
        final Os os = Os.current();
        assumeTrue(os != null, "the runtime bundles OpenJFX for Linux and Windows only, not " + System.getProperty("os.name"));
        final Class<?> app = fx(() -> Class.forName("com.sun.glass.ui.Application").getMethod("GetApplication").invoke(null).getClass());
        assertEquals(os.glass, app.getName());
        final String from = app.getProtectionDomain().getCodeSource().getLocation().toString();
        assertTrue(from.endsWith(os.jarSuffix), app.getName() + " loaded from " + from);
    }

    @Test
    void pipelineIsOneThisOsHas() throws Exception
    {
        final Os os = Os.current();
        assumeTrue(os != null, "the runtime bundles OpenJFX for Linux and Windows only, not " + System.getProperty("os.name"));
        final String pipeline = fx(() -> {
            final Object p = Class.forName("com.sun.prism.GraphicsPipeline").getMethod("getPipeline").invoke(null);
            return p == null ? "none" : p.getClass().getName();
        });
        // es2 or the software pipeline on Linux (xvfb has no GPU), d3d or software on Windows.
        final String expected = os == Os.WINDOWS ? "com\\.sun\\.prism\\.(d3d\\.D3D|sw\\.SW)Pipeline"
                : "com\\.sun\\.prism\\.(es2\\.ES2|sw\\.SW)Pipeline";
        assertTrue(pipeline.matches(expected), pipeline);
    }

    @Test
    void webKitNativesLoadAndRunScript() throws Exception
    {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (fx(() -> panel.webView()) == null)
        {
            if (System.nanoTime() > deadline) throw new AssertionError("no WebView after 30 s");
            Thread.sleep(20);
        }
        assertEquals(2, ((Number) fx(() -> panel.webView().getEngine().executeScript("1 + 1"))).intValue());
        final String ua = fx(() -> panel.webView().getEngine().getUserAgent());
        assertTrue(ua.contains(Os.current() == Os.WINDOWS ? "Windows" : "Linux"), ua);
    }
}
