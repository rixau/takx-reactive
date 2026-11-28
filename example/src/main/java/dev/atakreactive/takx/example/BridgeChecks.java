package dev.atakreactive.takx.example;

import dev.atakreactive.takx.runtime.ReactivePanel;

import java.util.ArrayList;
import java.util.List;

import static dev.atakreactive.takx.example.HeadlessChecks.PAGE_DEADLINE_MS;
import static dev.atakreactive.takx.example.HeadlessChecks.expect;
import static dev.atakreactive.takx.example.HeadlessChecks.onEdt;
import static dev.atakreactive.takx.example.HeadlessChecks.waitFor;

/**
 * Custom bridge checks in TAKX (#10): two panels (two plugin ids) and a second panel of this plugin each register a
 * bridge under the same name with different behaviour; each page calls its own, and console lines are tagged with
 * the plugin and the panel. Reserved and duplicate names are refused at registration.
 */
final class BridgeChecks
{
    static final String NAME = "exampleEcho";

    private final HeadlessChecks hc;
    private final ExamplePlugin plugin;

    BridgeChecks(HeadlessChecks hc, ExamplePlugin plugin)
    {
        this.hc = hc;
        this.plugin = plugin;
    }

    /**
     * A panel with its core bridge and one custom bridge named {@link #NAME}. A plain class rather than a record, to
     * stay within what TAKX's Jandex 2.4.3 indexer is known to handle.
     */
    private static final class Panel
    {
        final ReactivePanel panel;
        final ExampleBridge core;
        final ExampleCustomBridge custom;

        Panel(ReactivePanel panel, ExampleBridge core, ExampleCustomBridge custom)
        {
            this.panel = panel;
            this.core = core;
            this.custom = custom;
        }
    }

    void run()
    {
        hc.check("custom-bridges-isolated", () -> {
            final List<Panel> panels = new ArrayList<>();
            try
            {
                // Two plugins (two ids), and two panels of the second plugin.
                panels.add(open(ExamplePlugin.OWNER + "-bridge-a", null, "a"));
                panels.add(open(ExamplePlugin.OWNER + "-bridge-b", null, "b"));
                panels.add(open(ExamplePlugin.OWNER + "-bridge-b", "second", "b2"));
                final StringBuilder out = new StringBuilder();
                for (Panel p : panels)
                {
                    waitFor(p.panel.owner() + "'s page", () -> p.core.ready.isEmpty() ? null : true, PAGE_DEADLINE_MS);
                    final String who = call(p);
                    expect(who.equals(p.custom.label()), p.panel.owner() + "/" + p.panel.panelName() + " page called "
                            + who + ", expected " + p.custom.label());
                    expect(p.panel.bridgeNames().equals(List.of(NAME)), "bridge names " + p.panel.bridgeNames());
                    waitFor("console lines tagged " + p.panel.owner() + "/" + p.panel.panelName(),
                            () -> p.panel.panelConsoleLines() > 0 ? true : null, 10_000);
                    out.append(p.panel.owner()).append('/').append(p.panel.panelName()).append(": window.").append(NAME)
                            .append(".who() = ").append(who).append(", ").append(p.panel.panelConsoleLines())
                            .append(" console line(s); ");
                }
                // Each object's who() was called once, by its own page's call-bridge, never by another page.
                for (Panel p : panels) expect(p.custom.calls.get() == 1, p.custom.label() + " called " + p.custom.calls + "x");
                return out.append("each object called only by its own page").toString();
            } finally
            {
                for (Panel p : panels)
                {
                    onEdt(() -> {
                        p.panel.destroy();
                        return null;
                    });
                }
            }
        });
        hc.check("bridge-names-refused", () -> {
            final ReactivePanel.Builder b = ReactivePanel.builder(ExamplePlugin.OWNER + "-names", ExamplePlugin.class);
            final List<String> refused = new ArrayList<>();
            for (String name : List.of("_takx", "_takxPanel", "__atakBridge", "_atak", "my-plugin", "location"))
            {
                try
                {
                    b.addBridge(name, new ExampleCustomBridge(name));
                    throw new AssertionError("accepted " + name);
                } catch (IllegalArgumentException e)
                {
                    refused.add(name);
                }
            }
            b.addBridge(NAME, new ExampleCustomBridge("first"));
            try
            {
                b.addBridge(NAME, new ExampleCustomBridge("second"));
                throw new AssertionError("a second " + NAME + " was accepted");
            } catch (IllegalArgumentException e)
            {
                refused.add(NAME + " (duplicate)");
            }
            return "refused " + refused;
        });
    }

    private Panel open(String owner, String panelName, String label) throws Exception
    {
        final ExampleBridge core = new ExampleBridge(plugin.programEnvironment());
        final ExampleCustomBridge custom = new ExampleCustomBridge(label);
        final ReactivePanel p = onEdt(() -> {
            final ReactivePanel.Builder b = ReactivePanel.builder(owner, ExamplePlugin.class).bridge(core)
                    .addBridge(NAME, custom);
            if (panelName != null) b.panelName(panelName);
            return b.build();
        });
        return new Panel(p, core, custom);
    }

    /** Asks the page to call window.exampleEcho.who() and returns its answer. */
    private static String call(Panel p) throws Exception
    {
        final int before = p.core.events.size();
        p.panel.emit("call-bridge", "{\"name\":\"" + NAME + "\"}");
        final String e = waitFor("the page's call-bridge reply", () -> {
            for (int i = before; i < p.core.events.size(); i++)
            {
                if (p.core.events.get(i).startsWith("bridge ")) return p.core.events.get(i);
            }
            return null;
        }, 10_000);
        return e.substring("bridge ".length()).replace("\"", "");
    }
}
