package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.runtime.testlaf.FlatLaf;
import dev.atakreactive.takx.runtime.testlaf.util.UIScale;
import javafx.application.Platform;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.swing.LookAndFeel;
import javax.swing.SwingUtilities;
import javax.swing.UIDefaults;
import javax.swing.UIManager;
import javax.swing.plaf.FontUIResource;
import javax.swing.plaf.metal.MetalLookAndFeel;
import java.awt.Dimension;
import java.awt.Font;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TAKX's UI scale as the WebView's zoom (#155, docs/decisions/155-hidpi-zoom.md), in a real WebView, against a
 * stand-in FlatLaf (test sources {@code testlaf}): the zoom at creation, a scale change reaching an open
 * page, the per-plugin override, a look and feel without FlatLaf, the theme's font size in CSS px, the preferred size,
 * and the threading rule.
 */
class UiZoomFxTest
{
    private static final Duration LOAD = Duration.ofSeconds(30);
    private static LookAndFeel original;

    /** A FlatLaf (by class hierarchy) with a 30 px default font, as FlatLaf has at 2x. */
    public static final class TestFlatLaf extends FlatLaf
    {
        @Override
        public UIDefaults getDefaults()
        {
            final UIDefaults d = super.getDefaults();
            d.put("defaultFont", new FontUIResource(Font.SANS_SERIF, Font.PLAIN, 30));
            return d;
        }
    }

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(60, TimeUnit.SECONDS);
    }

    private static Object fx(Callable<Object> c) throws Exception
    {
        final FutureTask<Object> t = new FutureTask<>(c);
        Platform.runLater(t);
        return t.get(10, TimeUnit.SECONDS);
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException
    {
        final long deadline = System.nanoTime() + LOAD.toNanos();
        while (!condition.getAsBoolean())
        {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(20);
        }
    }

    private static double webViewZoom(ReactivePanel p) throws Exception
    {
        return (Double) fx(() -> p.webView() == null ? Double.NaN : p.webView().getZoom());
    }

    private static String fontSizeToken(ReactivePanel p) throws Exception
    {
        return String.valueOf(fx(() -> p.webView().getEngine()
                .executeScript("getComputedStyle(document.documentElement).getPropertyValue('--takx-font-size').trim()")));
    }

    private static boolean is(Callable<Object> c, Object want)
    {
        try
        {
            return want.equals(c.call());
        } catch (Exception e)
        {
            return false;
        }
    }

    private static ReactivePanel open(String owner, TestBridge b) throws Exception
    {
        final ReactivePanel p = onEdt(() -> ReactivePanel.builder(owner, UiZoomFxTest.class).webRoot("themeweb").bridge(b).build());
        await(owner + " takxready", () -> !b.ready.isEmpty());
        return p;
    }

    private static void destroy(ReactivePanel p) throws Exception
    {
        onEdt(() -> {
            p.destroy();
            return null;
        });
    }

    @BeforeAll
    static void flatLafAt2x() throws Exception
    {
        original = onEdt(UIManager::getLookAndFeel);
        UIScale.setUserScaleFactor(2f);
        onEdt(() -> {
            UIManager.setLookAndFeel(new TestFlatLaf());
            ThemeWatcher.refresh();
            return null;
        });
    }

    @AfterEach
    void backTo2x()
    {
        UIScale.setUserScaleFactor(2f);
        System.clearProperty(UiZoom.OVERRIDE_PREFIX + "zoom-override");
    }

    @AfterAll
    static void restore() throws Exception
    {
        UIScale.setUserScaleFactor(1f);
        onEdt(() -> {
            UIManager.setLookAndFeel(original);
            return null;
        });
    }

    @Test
    void thePageIsZoomedToFlatLafsScaleFromTheStart() throws Exception
    {
        final ReactivePanel p = open("zoom-start", new TestBridge());
        try
        {
            assertEquals(2.0, p.uiZoom());
            assertEquals("FlatLaf user scale", p.uiZoomSource());
            assertEquals(2.0, webViewZoom(p));
            // The theme's font size is in CSS px: 30 Swing px at zoom 2.
            assertEquals("15px", fontSizeToken(p));
            // Builder.preferredSize is in CSS px.
            assertEquals(new Dimension(920, 1800), onEdt(p::getPreferredSize));
        } finally
        {
            destroy(p);
        }
    }

    @Test
    void aScaleChangeReachesTheOpenPageAndDestroyStopsListening() throws Exception
    {
        final int before = UIScale.listeners();
        final ReactivePanel p = open("zoom-change", new TestBridge());
        assertEquals(before + 1, UIScale.listeners());
        UIScale.setUserScaleFactor(1.5f);
        await("zoom 1.5 in the WebView", () -> is(() -> webViewZoom(p), 1.5));
        assertEquals(1.5, p.uiZoom());
        await("the font size at 1.5", () -> is(() -> fontSizeToken(p), "20px"));
        assertEquals(new Dimension(690, 1350), onEdt(p::getPreferredSize));
        destroy(p);
        assertEquals(before, UIScale.listeners());
    }

    @Test
    void thePluginsOverrideWins() throws Exception
    {
        System.setProperty(UiZoom.OVERRIDE_PREFIX + "zoom-override", "125%");
        final ReactivePanel p = open("zoom-override", new TestBridge());
        try
        {
            assertEquals(1.25, p.uiZoom());
            assertEquals(1.25, webViewZoom(p));
            assertEquals("24px", fontSizeToken(p));
        } finally
        {
            destroy(p);
        }
    }

    @Test
    void anotherLookAndFeelGivesZoom1() throws Exception
    {
        onEdt(() -> {
            UIManager.setLookAndFeel(new MetalLookAndFeel());
            ThemeWatcher.refresh();
            return null;
        });
        try
        {
            final ReactivePanel p = open("zoom-metal", new TestBridge());
            try
            {
                assertEquals(1.0, p.uiZoom());
                assertEquals(1.0, webViewZoom(p));
                assertTrue(p.uiZoomSource().startsWith("no FlatLaf user scale"), p.uiZoomSource());
            } finally
            {
                destroy(p);
            }
        } finally
        {
            onEdt(() -> {
                UIManager.setLookAndFeel(new TestFlatLaf());
                ThemeWatcher.refresh();
                return null;
            });
        }
    }

    /** The threading rule: with the JavaFX thread stalled, a scale change is read on the EDT, which moves on. */
    @Test
    void theEdtNeverWaitsOnTheFxThread() throws Exception
    {
        final ReactivePanel p = open("zoom-threads", new TestBridge());
        final CountDownLatch stalled = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        Platform.runLater(() -> {
            stalled.countDown();
            try
            {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(stalled.await(10, TimeUnit.SECONDS));
        try
        {
            final long ms = onEdt(() -> {
                final long t0 = System.nanoTime();
                UIScale.setUserScaleFactor(3f); // the listener queues the re-read on the EDT
                return (System.nanoTime() - t0) / 1_000_000;
            });
            // The re-read the listener queued has run once this EDT task is done.
            assertEquals(3.0, (double) onEdt(p::uiZoom));
            assertTrue(ms < 5_000, "the EDT spent " + ms + " ms");
        } finally
        {
            release.countDown();
        }
        await("zoom 3 after the FX thread resumed", () -> is(() -> webViewZoom(p), 3.0));
        destroy(p);
    }
}
