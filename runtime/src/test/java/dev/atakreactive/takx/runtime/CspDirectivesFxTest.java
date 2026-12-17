package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The asset server's CSP (#7) is one the bundled WebKit fully understands (#180): loading a page logs no
 * "Unrecognized Content-Security-Policy directive" line, which TAKX would otherwise write to its log on every page
 * load of every plugin (#154). Needs a display (CI: xvfb-run).
 */
class CspDirectivesFxTest
{
    private static final Duration WAIT = Duration.ofSeconds(30);

    private static final List<String> console = new CopyOnWriteArrayList<>();
    private static ReactivePanel panel;

    @AfterAll
    static void stop() throws Exception
    {
        if (panel != null) onEdt(() -> {
            panel.destroy();
            return null;
        });
    }

    @Test
    void loadingAPageLogsNoUnrecognizedCspDirective() throws Exception
    {
        final TestBridge bridge = new TestBridge();
        panel = onEdt(() -> ReactivePanel.builder("csp-plugin", CspDirectivesFxTest.class).webRoot("testweb")
                .bridge(bridge).consoleSink((o, p_, m, s, l) -> console.add(o + "|" + m)).build());
        // WebKit parses the policy when the document's response arrives, before any of its scripts run, and console
        // messages reach the sink in order on the FX thread. So once the page's module script has logged and the
        // page has called ready, any warning about the policy has already been delivered.
        await("the page's module script to log", () -> console.contains("csp-plugin|test page module ran"));
        await("the page to call ready", () -> !bridge.ready.isEmpty());
        assertEquals(List.of(), console.stream().filter(l -> l.contains("Content-Security-Policy")).toList(),
                "WebKit logged a problem with the CSP; console: " + console);
    }

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(60, TimeUnit.SECONDS);
    }

    private interface Condition
    {
        boolean get() throws Exception;
    }

    private static void await(String what, Condition condition) throws Exception
    {
        final long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.get())
        {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(20);
        }
    }
}
