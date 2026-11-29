package dev.atakreactive.takx.runtime;

import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Keeps every open panel's theme tokens ({@link ThemeTokens}) in step with TAKX's look and feel (#52). One per
 * runtime. {@code UIManager} is read on the EDT only; each panel gets the result through its {@link BridgeInjector},
 * which hands it to the JavaFX thread with {@code Platform.runLater}, so the EDT never waits on the JavaFX thread.
 * <ul>
 * <li>The first panel (built on the EDT) reads the tokens and starts watching {@code UIManager}'s
 * {@code lookAndFeel} property.</li>
 * <li>Each page gets the current tokens when its document becomes available and again with the bridge injection
 * ({@link BridgeInjector}).</li>
 * <li>A look and feel change re-reads them on the EDT (in a later EDT task, after the look and feel installed its
 * defaults, whichever thread changed it) and, if anything changed, pushes them to every open page.</li>
 * </ul>
 */
final class ThemeWatcher
{
    private static final Set<BridgeInjector> injectors = new CopyOnWriteArraySet<>();
    private static final AtomicInteger changes = new AtomicInteger();
    private static volatile ThemeTokens.Snapshot current;
    private static volatile boolean watching; // EDT

    private ThemeWatcher()
    {
    }

    /** EDT: {@code injector}'s page gets the tokens from now on. Starts watching on the first call. */
    static void register(BridgeInjector injector)
    {
        requireEdt();
        if (!watching)
        {
            watching = true;
            UIManager.addPropertyChangeListener(new LookAndFeelListener());
            refresh();
        }
        injectors.add(injector);
    }

    /** Any thread: the injector's panel was destroyed. */
    static void unregister(BridgeInjector injector)
    {
        injectors.remove(injector);
    }

    /** The tokens as last read on the EDT; null before the first panel. Any thread. */
    static ThemeTokens.Snapshot current()
    {
        return current;
    }

    /** How many times the tokens changed after the first read (tests, diagnostics). Any thread. */
    static int changes()
    {
        return changes.get();
    }

    /** Panels currently receiving the tokens (tests). */
    static int registered()
    {
        return injectors.size();
    }

    /** EDT: reads the tokens; if they changed, pushes them to every registered page without waiting. */
    static void refresh()
    {
        requireEdt();
        final ThemeTokens.Snapshot s;
        try
        {
            s = ThemeTokens.read(UIManager::get);
        } catch (RuntimeException e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] could not read the theme from UIManager", e);
            return;
        }
        final ThemeTokens.Snapshot was = current;
        if (s.equals(was)) return;
        current = s;
        if (was == null)
        {
            ReactiveRuntime.log.info("[takx-reactive] theme: {} tokens, {}", s.tokens().size(), s.dark() ? "dark" : "light");
            return;
        }
        changes.incrementAndGet();
        ReactiveRuntime.log.info("[takx-reactive] theme changed ({}): pushing {} tokens to {} panel(s)",
                s.dark() ? "dark" : "light", s.tokens().size(), injectors.size());
        for (BridgeInjector i : injectors) i.applyTheme(s);
    }

    private static void requireEdt()
    {
        if (!SwingUtilities.isEventDispatchThread()) throw new IllegalStateException("the theme is read on the EDT");
    }

    /** {@code UIManager}'s {@code lookAndFeel} changes. A named class (Jandex). */
    static final class LookAndFeelListener implements PropertyChangeListener
    {
        @Override
        public void propertyChange(PropertyChangeEvent e)
        {
            if ("lookAndFeel".equals(e.getPropertyName())) SwingUtilities.invokeLater(ThemeWatcher::refresh);
        }
    }
}
