package dev.atakreactive.takx.example.perf;

import dev.atakreactive.takx.runtime.Json;
import dev.atakreactive.takx.runtime.ReactivePanel;
import gov.takx.api.mapobject.IMapObjectManager;
import gov.takx.api.ui.ComponentPosition;
import gov.takx.api.ui.IUISpaceManager;
import gov.takx.platform.ui.ComponentDescriptorBuilder;

import javax.swing.SwingUtilities;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Everything one TAKX process's Perf harness holds (#103): the sampler, the load generator, the native panel, and
 * what was measured (latency samples, pings sent, the page's own results). The page reaches it through
 * {@link PerfBridge} ({@code window.examplePerf}); the headless {@code perf} sets drive it from
 * {@code PerfChecks}. Created by the example plugin with its main panel.
 */
public final class PerfSession
{
    /** One "send -> painted" sample, ms after the send. {@code -1}: that stage wasn't seen. */
    public record Latency(int run, String phase, String panel, long sentMs, long stage1Ms, long stage2Ms, long paintMs,
            long batches)
    {
    }

    /** A probe ping the load generator sent. */
    public record Ping(int run, String phase, long sentMs)
    {
    }

    public static final String NATIVE_TITLE = "takx-reactive Native (perf)";

    private final PerfConfig config;
    private final IUISpaceManager ui;
    private final java.util.function.Supplier<IMapObjectManager> mapObjects;
    private final PerfSampler sampler;
    private final List<Latency> latencies = new CopyOnWriteArrayList<>();
    private final List<Ping> pings = new CopyOnWriteArrayList<>();
    /** runId -> the page's result JSON (canonical). */
    private final Map<String, String> results = new ConcurrentHashMap<>();
    /** A phase change: from {@code atMs} on, samples and pings belong to {@code run}/{@code name}. */
    public record Phase(int run, String name, long atMs)
    {
    }

    /** Phase changes, in order (the page's and Java's). */
    private final List<Phase> phases = new CopyOnWriteArrayList<>();
    private volatile PerfLoad load;
    private volatile ReactivePanel panel;
    private NativePerfPanel nativePanel; // EDT
    private boolean nativeDocked; // EDT

    public PerfSession(PerfConfig config, IUISpaceManager ui, java.util.function.Supplier<IMapObjectManager> mapObjects)
    {
        this.config = config;
        this.ui = ui;
        this.mapObjects = mapObjects;
        this.sampler = new PerfSampler(config.sampleMs());
    }

    public PerfConfig config()
    {
        return config;
    }

    public PerfSampler sampler()
    {
        return sampler;
    }

    /** The React panel the page runs in; its events go there. */
    public void attach(ReactivePanel p)
    {
        panel = p;
    }

    /** The load generator; null until set (headless: CoT through TAKX's commo receive entry). */
    public void load(PerfLoad l)
    {
        load = l;
    }

    public PerfLoad load()
    {
        return load;
    }

    /** Tags samples, and pings, with the page's or Java's current phase. Starts the sampler on first use. */
    public void phase(int run, String name)
    {
        sampler.start();
        sampler.phase(run, name);
        phases.add(new Phase(run, name, System.currentTimeMillis()));
    }

    public List<Phase> phases()
    {
        return List.copyOf(phases);
    }

    public void pingSent(long sentMs)
    {
        pings.add(new Ping(sampler.currentRun(), sampler.currentPhase(), sentMs));
    }

    public void latency(String panelName, long sent, long stage1, long stage2, long paint, long batches)
    {
        latencies.add(new Latency(sampler.currentRun(), sampler.currentPhase(), panelName, sent, stage1, stage2, paint,
                batches));
    }

    public List<Latency> latencies()
    {
        return List.copyOf(latencies);
    }

    public List<Ping> pings()
    {
        return List.copyOf(pings);
    }

    /** Stores the page's result for {@code runId}; false (nothing stored) if it isn't valid JSON. */
    public boolean result(String runId, String json)
    {
        if (runId == null || json == null) return false;
        try
        {
            results.put(runId, Json.canonical(json));
            return true;
        } catch (RuntimeException e)
        {
            return false;
        }
    }

    public String result(String runId)
    {
        return results.get(runId);
    }

    /** Emits {@code event} to the React panel; false without one. Any thread (the runtime posts it). */
    public boolean emit(String event, String json)
    {
        final ReactivePanel p = panel;
        if (p == null || p.isDestroyed()) return false;
        p.emit(event, json);
        return true;
    }

    // --- the native panel (EDT)

    /** Docks the native panel the way the React panel is docked (pinned, right) and starts it. EDT. */
    public NativePerfPanel showNative()
    {
        if (nativePanel == null)
        {
            nativePanel = new NativePerfPanel(mapObjects.get(), (sent, seen, flushed, painted, batches) -> latency("native", sent,
                    seen < 0 ? -1 : seen - sent, flushed < 0 ? -1 : flushed - sent, painted - sent, batches));
        }
        if (!nativeDocked && ui != null)
        {
            ui.addComponent(new ComponentDescriptorBuilder(nativePanel, NATIVE_TITLE).setTooltipText(NATIVE_TITLE)
                    .setComponentPosition(ComponentPosition.RIGHT).setPinned(true).build(), nativePanel);
            nativeDocked = true;
        }
        nativePanel.start();
        if (ui != null) ui.showComponent(nativePanel);
        return nativePanel;
    }

    /** Stops the native panel's listeners and collapses it to its button. EDT. */
    public void hideNative()
    {
        if (nativePanel == null) return;
        nativePanel.stop();
        if (ui != null && nativeDocked) ui.hideComponent(nativePanel);
    }

    /** Removes the native panel from TAKX. EDT. */
    public void closeNative()
    {
        if (nativePanel == null) return;
        nativePanel.stop();
        if (ui != null && nativeDocked) ui.removeComponent(nativePanel);
        nativeDocked = false;
        nativePanel = null;
    }

    public NativePerfPanel nativePanel()
    {
        return nativePanel;
    }

    /** The page's toggle: shows or closes the native panel. Posted to the EDT; never waits. */
    public void toggleNativeLater(boolean open)
    {
        SwingUtilities.invokeLater(() -> {
            if (open) showNative();
            else closeNative();
        });
    }

    public void shutdown()
    {
        sampler.stop();
        final PerfLoad l = load;
        if (l != null) l.shutdown();
        SwingUtilities.invokeLater(this::closeNative);
    }
}
