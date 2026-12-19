package dev.atakreactive.takx.runtime;

import javafx.application.Platform;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import javax.swing.LookAndFeel;
import javax.swing.SwingUtilities;
import javax.swing.UIDefaults;
import javax.swing.UIManager;
import javax.swing.plaf.ColorUIResource;
import javax.swing.plaf.FontUIResource;
import javax.swing.plaf.metal.MetalLookAndFeel;
import java.awt.Font;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Theme tokens in a real WebView (#52): the page's computed CSS custom properties equal what {@code UIManager} holds,
 * a look and feel change reaches an open page, and the EDT never waits on the JavaFX thread to deliver it.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ThemeFxTest
{
    private static final Duration LOAD = Duration.ofSeconds(30);

    /** A look and feel with values no default one has. */
    public static final class DarkTestLaf extends MetalLookAndFeel
    {
        static final String BACKGROUND = "#123456";

        @Override
        public UIDefaults getDefaults()
        {
            final UIDefaults d = super.getDefaults();
            d.put("Panel.background", new ColorUIResource(0x12, 0x34, 0x56));
            d.put("Label.foreground", new ColorUIResource(0xfe, 0xdc, 0xba));
            d.put("Component.accentColor", new ColorUIResource(0xda, 0xd4, 0xbc));
            d.put("defaultFont", new FontUIResource(Font.MONOSPACED, Font.PLAIN, 15));
            d.put("laf.dark", Boolean.TRUE);
            return d;
        }
    }

    private static TestBridge bridge;
    private static ReactivePanel panel;
    private static LookAndFeel original;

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

    private static Object page(String script) throws Exception
    {
        return fx(() -> PanelFx.webView(panel).getEngine().executeScript(script));
    }

    private static String token(String name) throws Exception
    {
        return String.valueOf(page("getComputedStyle(document.documentElement).getPropertyValue('" + name + "').trim()"));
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

    private static boolean pageHas(String name, String value)
    {
        try
        {
            return value.equals(token(name));
        } catch (Exception e)
        {
            return false;
        }
    }

    @BeforeAll
    static void open() throws Exception
    {
        original = onEdt(UIManager::getLookAndFeel);
        bridge = new TestBridge();
        panel = onEdt(() -> ReactivePanel.builder("theme-test", ThemeFxTest.class).webRoot("themeweb").bridge(bridge).build());
        await("takxready", () -> !bridge.ready.isEmpty());
    }

    @AfterAll
    static void close() throws Exception
    {
        onEdt(() -> {
            if (panel != null) panel.destroy();
            UIManager.setLookAndFeel(original);
            return null;
        });
    }

    @Test
    @Order(1)
    void thePageHasEveryTokenUIManagerDefines() throws Exception
    {
        final ThemeTokens.Snapshot expected = onEdt(() -> ThemeTokens.read(UIManager::get));
        assertFalse(expected.tokens().isEmpty());
        for (Map.Entry<String, String> e : expected.tokens().entrySet())
        {
            assertEquals(e.getValue(), token(e.getKey()), e.getKey());
        }
        final String ready = bridge.ready.get(0);
        // Set before takxready, and the page's own CSS uses it instead of its fallback (magenta).
        assertTrue(ready.contains("\"background\":\"" + expected.tokens().get("--takx-color-background") + "\""), ready);
        assertFalse(ready.contains("rgb(255, 0, 255)"), ready);
        assertEquals(expected.dark(), page("document.documentElement.classList.contains('takx-dark')"));
        assertEquals(!expected.dark(), page("document.documentElement.classList.contains('takx-light')"));
        // Before the first paint: a classic <head> script already sees it (the document-available hook).
        assertEquals(expected.tokens().get("--takx-color-background"), page("window.__earlyTheme"));
    }

    @Test
    @Order(2)
    void aLookAndFeelChangeReachesTheOpenPage() throws Exception
    {
        final int changes = ((Number) page("window.__themeChanges")).intValue();
        onEdt(() -> {
            UIManager.setLookAndFeel(new DarkTestLaf());
            return null;
        });
        await("the new background in the page", () -> pageHas("--takx-color-background", DarkTestLaf.BACKGROUND));
        assertEquals("#fedcba", token("--takx-color-foreground"));
        // The user style sheet (what a reload paints first with) follows too.
        final String sheet = String.valueOf(fx(() -> PanelFx.webView(panel).getEngine().getUserStyleSheetLocation()));
        assertEquals(ThemeWatcher.current().styleSheetUrl(), sheet);
        assertEquals("\"Monospaced\", sans-serif", token("--takx-font-family"));
        assertEquals("15px", token("--takx-font-size"));
        assertEquals(Boolean.TRUE, page("document.documentElement.classList.contains('takx-dark')"));
        assertEquals(Boolean.FALSE, page("document.documentElement.classList.contains('takx-light')"));
        assertTrue(((Number) page("window.__themeChanges")).intValue() > changes, "no takxthemechange");
        // A token the new look and feel doesn't define is removed, not left stale.
        final ThemeTokens.Snapshot now = onEdt(() -> ThemeTokens.read(UIManager::get));
        for (ThemeTokens.Token t : ThemeTokens.TOKENS)
        {
            if (!now.tokens().containsKey(t.name())) assertEquals("", token(t.name()), t.name());
        }
        onEdt(() -> {
            UIManager.setLookAndFeel(original);
            return null;
        });
        final String back = onEdt(() -> ThemeTokens.read(UIManager::get)).tokens().get("--takx-color-background");
        await("the original background back", () -> pageHas("--takx-color-background", back));
    }

    /** The threading rule: with the JavaFX thread stalled, the EDT reads and pushes the theme and moves on. */
    @Test
    @Order(3)
    void theEdtNeverWaitsOnTheFxThread() throws Exception
    {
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
                UIManager.setLookAndFeel(new DarkTestLaf());
                ThemeWatcher.refresh(); // what the listener queues, run here so it is timed
                return (System.nanoTime() - t0) / 1_000_000;
            });
            assertTrue(ms < 5_000, "the EDT spent " + ms + " ms");
            assertEquals(DarkTestLaf.BACKGROUND, ThemeWatcher.current().tokens().get("--takx-color-background"));
        } finally
        {
            release.countDown();
        }
        await("the page updated after the FX thread resumed", () -> pageHas("--takx-color-background", DarkTestLaf.BACKGROUND));
        onEdt(() -> {
            UIManager.setLookAndFeel(original);
            return null;
        });
    }

    @Test
    @Order(4)
    void aDestroyedPanelNoLongerGetsTheTheme() throws Exception
    {
        final TestBridge b = new TestBridge();
        final ReactivePanel p = onEdt(() -> ReactivePanel.builder("theme-test-2", ThemeFxTest.class).webRoot("themeweb").bridge(b).build());
        final int with = ThemeWatcher.registered();
        onEdt(() -> {
            p.destroy();
            return null;
        });
        assertEquals(with - 1, ThemeWatcher.registered());
    }
}
