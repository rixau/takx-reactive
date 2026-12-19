package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.runtimecopies.CopyControl;
import javafx.application.Platform;
import org.w3c.dom.Element;

import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import javax.swing.text.JTextComponent;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Container;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * One runtime copy's side of {@code RuntimeCopiesFxTest} (#304). {@code RuntimeCopiesFxTest} defines this class and the
 * whole runtime again in a class loader per copy, so everything here (ReactivePanel, ReactiveRuntime, the console
 * router, the host link, the host event bus) is that copy's own.
 */
public final class CopyProbe implements CopyControl
{
    private final List<String> console = new CopyOnWriteArrayList<>();
    private volatile ReactivePanel panel;
    private volatile JFrame frame;
    private final List<HostEvents> handles = new CopyOnWriteArrayList<>();
    private final List<String> javaEvents = new CopyOnWriteArrayList<>();
    /** The page's recorder of host events (installed by {@link #subscribeHostEvent}). */
    private static final String RECORDER = "if(!window.copiesHostEvents){window.copiesHostEvents=[];"
            + "window.addEventListener('takx:" + HostEventRules.CHANNEL + "',function(e){"
            + "window.copiesHostEvents.push(e.detail);});}";

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(30, TimeUnit.SECONDS);
    }

    private static <T> T onFx(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        Platform.runLater(task);
        return task.get(10, TimeUnit.SECONDS);
    }

    @Override
    public String describe()
    {
        return ReactivePanel.class.getPackageName() + " in " + ReactivePanel.class.getClassLoader().getName();
    }

    @Override
    public String openPanel(String owner) throws Exception
    {
        panel = onEdt(() -> ReactivePanel.builder(owner, CopyProbe.class).webRoot("copiesweb")
                .consoleSink((o, p, m, s, l) -> console.add(o + "/" + p + "|" + m)).build());
        return panel.hostProblem();
    }

    @Override
    public String origin()
    {
        return panel.origin();
    }

    @Override
    public List<String> consoleLines()
    {
        return List.copyOf(console);
    }

    @Override
    public String runScript(String script) throws Exception
    {
        return onFx(() -> String.valueOf(PanelFx.webView(panel).getEngine().executeScript(script)));
    }

    @Override
    public void destroyPanel() throws Exception
    {
        final ReactivePanel p = panel;
        for (HostEvents h : handles) h.close();
        handles.clear();
        onEdt(() -> {
            p.destroy();
            if (frame != null) frame.dispose();
            frame = null;
            return null;
        });
    }

    @Override
    public int copyInits()
    {
        return ReactiveRuntime.copyInits();
    }

    @Override
    public int openPanelsEverywhere()
    {
        return ReactiveRuntime.openPanels();
    }

    @Override
    public String documentText(String id) throws Exception
    {
        return onFx(() -> {
            final var v = PanelFx.webView(panel);
            if (v == null || v.getEngine().getDocument() == null) return null;
            final Element e = v.getEngine().getDocument().getElementById(id);
            return e == null ? null : e.getTextContent();
        });
    }

    @Override
    public String swingText(String name) throws Exception
    {
        return onEdt(() -> find(panel, name));
    }

    private static String find(Container c, String name)
    {
        for (Component child : c.getComponents())
        {
            if (name.equals(child.getName()) && child instanceof JTextComponent t) return t.getText();
            if (child instanceof Container cc)
            {
                final String s = find(cc, name);
                if (s != null) return s;
            }
        }
        return null;
    }

    // --- host events across copies (#305)

    @Override
    public void showPanel() throws Exception
    {
        final ReactivePanel p = panel;
        final int before = p.resumeCount();
        onEdt(() -> {
            final JFrame f = new JFrame("runtime copies " + p.owner());
            f.getContentPane().setLayout(new BorderLayout());
            f.getContentPane().add(p, BorderLayout.CENTER);
            f.setSize(300, 200);
            f.setVisible(true);
            frame = f;
            return null;
        });
        final long deadline = System.nanoTime() + 30_000_000_000L;
        // Resumed, and the page loaded and injected: a page load drops the page's host event topics (BHV-HE-05), so a
        // subscription made before it would be lost.
        while (p.resumeCount() == before || p.isPaused() || p.injections() < 1)
        {
            if (System.nanoTime() > deadline) throw new AssertionError("the shown panel never resumed with its page");
            Thread.sleep(20);
        }
    }

    @Override
    public void setPaused(boolean paused) throws Exception
    {
        final ReactivePanel p = panel;
        onEdt(() -> {
            if (paused) p.pause();
            else p.resume();
            return null;
        });
    }

    @Override
    public int pausedQueueSize()
    {
        return panel.pausedQueueSize();
    }

    @Override
    public void subscribeHostEvent(String topic) throws Exception
    {
        final ReactivePanel p = panel;
        onFx(() -> {
            PanelFx.webView(p).getEngine().executeScript(RECORDER);
            p.subscribeHostEvent(topic);
            return null;
        });
    }

    @Override
    public String publishHostEvent(String topic, String payloadJson) throws Exception
    {
        final ReactivePanel p = panel;
        return onFx(() -> p.publishHostEvent(topic, payloadJson));
    }

    @Override
    public String pageHostEvents() throws Exception
    {
        return runScript("JSON.stringify(window.copiesHostEvents || [])");
    }

    @Override
    public void javaSubscribe(String pluginId, String topic)
    {
        final HostEvents h = ReactiveRuntime.hostEvents(pluginId);
        handles.add(h);
        h.subscribe(topic, e -> javaEvents.add(e.topic() + "|" + e.payloadJson() + "|" + e.from() + "|" + e.panel()
                + "|" + e.self() + "|" + (SwingUtilities.isEventDispatchThread() ? "edt" : "not-edt")));
    }

    @Override
    public List<String> javaHostEvents()
    {
        return new ArrayList<>(javaEvents);
    }

    @Override
    public int hostRegistrations()
    {
        return HostEventBus.instance().hostRegistrations();
    }
}
