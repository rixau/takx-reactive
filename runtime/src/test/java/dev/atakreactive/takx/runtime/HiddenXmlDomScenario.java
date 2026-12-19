package dev.atakreactive.takx.runtime;

import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * What {@link HiddenXmlDomFxTest} runs inside its TAKX-like class loader (#181): a panel loads its page and is destroyed
 * the way a plugin's {@code stop()} destroys it at TAKX's exit, with System.err captured. Uses only JDK types across the
 * loader boundary: it returns what it saw as strings.
 */
public final class HiddenXmlDomScenario
{
    private HiddenXmlDomScenario()
    {
    }

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(10, TimeUnit.SECONDS);
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException
    {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean())
        {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(20);
        }
    }

    /** Runs {@code script} in the panel's page on the FX thread and waits for it. */
    private static void fxScript(ReactivePanel p, String script) throws Exception
    {
        final FutureTask<Object> task = new FutureTask<>(() -> PanelFx.webView(p).getEngine().executeScript(script));
        javafx.application.Platform.runLater(task);
        task.get(10, TimeUnit.SECONDS);
    }

    /**
     * Keys: xpathVisible, bridgeLocationAfterLoad, bridgeLocationAfterRoute, emitAfterRoute, holdsBridgeAfterDestroy
     * (the panel's Java reference), stderr.
     */
    public static Map<String, String> run() throws Exception
    {
        final Map<String, String> out = new LinkedHashMap<>();
        boolean visible;
        try
        {
            Class.forName("org.w3c.dom.xpath.XPathEvaluator", false, HiddenXmlDomScenario.class.getClassLoader());
            visible = true;
        } catch (ClassNotFoundException e)
        {
            visible = false;
        }
        out.put("xpathVisible", String.valueOf(visible));

        // WebKit's native code prints what it catches with printStackTrace() to System.err (TAKX's error.log).
        final ByteArrayOutputStream captured = new ByteArrayOutputStream();
        final PrintStream originalErr = System.err;
        System.setErr(new PrintStream(new OutputStream()
        {
            @Override public void write(int b)
            {
                synchronized (captured) { captured.write(b); }
                originalErr.write(b);
            }

            @Override public void write(byte[] b, int off, int len)
            {
                synchronized (captured) { captured.write(b, off, len); }
                originalErr.write(b, off, len);
            }
        }, true));
        final JFrame[] frame = new JFrame[1];
        ReactivePanel panel = null;
        try
        {
            final TestBridge b = new TestBridge();
            panel = onEdt(() -> {
                final ReactivePanel p = ReactivePanel.builder("hidden-xml-dom", HiddenXmlDomScenario.class)
                        .webRoot("testweb").bridge(b).consoleSink((o, p_, m, s, l) -> { }).build();
                frame[0] = new JFrame("hidden xml dom test");
                frame[0].getContentPane().setLayout(new BorderLayout());
                frame[0].getContentPane().add(p, BorderLayout.CENTER);
                frame[0].setSize(400, 300);
                frame[0].setVisible(true);
                return p;
            });
            final ReactivePanel p = panel;
            await("page ready", () -> !b.ready.isEmpty());
            await("bridge location", () -> p.bridgeLocation() != null);
            Thread.sleep(500); // late load events (a document published after SUCCEEDED) re-check the bridge
            out.put("bridgeLocationAfterLoad", String.valueOf(p.bridgeLocation()));

            // SPA route changes after the load: each one makes the runtime re-check, on the page, that it still holds
            // the bridge (BridgeInjector.recheck). With the old getDocument() check that threw NoClassDefFoundError
            // into WebKit's load dispatch and left bridgeLocation() on the pre-route URL.
            fxScript(p, "history.pushState(null, '', 'route-push')");
            fxScript(p, "location.hash = '/h'");
            final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < until && !String.valueOf(p.bridgeLocation()).endsWith("route-push#/h")) Thread.sleep(20);
            out.put("bridgeLocationAfterRoute", String.valueOf(p.bridgeLocation()));
            final String ping = "route-ping {\"n\":1}";
            p.emit("route-ping", "{\"n\":1}");
            final long until2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < until2 && !b.events.contains(ping)) Thread.sleep(20);
            out.put("emitAfterRoute", String.valueOf(b.events.contains(ping)));

            // TAKX's exit: the plugin's stop() destroys the panel, which blanks the page (a load of about:blank).
            onEdt(() -> {
                p.destroy();
                return null;
            });
            Thread.sleep(1_000); // about:blank's load events, queued on the FX thread by destroy()
            final CountDownLatch fx = new CountDownLatch(1);
            javafx.application.Platform.runLater(fx::countDown);
            if (!fx.await(10, TimeUnit.SECONDS)) throw new AssertionError("the FX thread is stuck");
            out.put("holdsBridgeAfterDestroy", String.valueOf(p.holdsBridge()));
        } finally
        {
            System.setErr(originalErr);
            final ReactivePanel p = panel;
            onEdt(() -> {
                if (p != null) p.destroy();
                if (frame[0] != null) frame[0].dispose();
                return null;
            });
        }
        synchronized (captured) { out.put("stderr", captured.toString(StandardCharsets.UTF_8)); }
        return out;
    }
}
