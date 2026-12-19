package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.runtimecopies.CopyControl;
import javafx.application.Platform;
import org.w3c.dom.Element;

import javax.swing.SwingUtilities;
import javax.swing.text.JTextComponent;
import java.awt.Component;
import java.awt.Container;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * One runtime copy's side of {@code RuntimeCopiesFxTest} (#304). {@code RuntimeCopiesFxTest} defines this class and the
 * whole runtime again in a class loader per copy, so everything here (ReactivePanel, ReactiveRuntime, the console
 * router, the host link) is that copy's own.
 */
public final class CopyProbe implements CopyControl
{
    private final List<String> console = new CopyOnWriteArrayList<>();
    private volatile ReactivePanel panel;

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
        onEdt(() -> {
            p.destroy();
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
}
