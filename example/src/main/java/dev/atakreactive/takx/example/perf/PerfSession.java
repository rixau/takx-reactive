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
    /**
     * One "send -> painted" sample, ms after the send; {@code -1}: that stage wasn't seen. Its run and phase are the
     * ping's, from when it was sent, so a ping sent near a phase's end still counts for that phase. Stages: React 1 =
     * the batch reached the page, 2 = React committed (layout effect), 3 = the page's second animation frame after
     * that; native 1 = TAKX notified the listener, 2 = the batch flushed, 3 = -1. {@code paintMs}: {@link PaintClock}.
     */
    public record Latency(int run, String phase, String panel, long sentMs, long stage1Ms, long stage2Ms, long stage3Ms,
            long paintMs, long batches)
    {
    }

    /** A probe ping the load generator sent, and when it was due (later than due: the load thread was behind). */
    public record Ping(int run, String phase, long sentMs, long dueMs)
    {
    }

    /** A {@code mapItemsChanged} batch the page received while it was counting (#382): when, and how many items. */
    public record Batch(int run, String phase, long atMs, int items)
    {
    }

    public static final String NATIVE_TITLE = "takx-reactive Native (perf)";
    /** The phase that ends a run: the sampler stops (an interactive run doesn't leave it running). */
    public static final String DONE = "done";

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
        if (DONE.equals(name))
        {
            sampler.phase(run, name);
            sampler.stop();
            phases.add(new Phase(run, name, System.currentTimeMillis()));
            return;
        }
        sampler.start();
        sampler.phase(run, name);
        phases.add(new Phase(run, name, System.currentTimeMillis()));
    }

    public List<Phase> phases()
    {
        return List.copyOf(phases);
    }

    /** sent ms -> the ping, for attributing latency samples to the phase they were sent in. */
    private final Map<Long, Ping> pingBySent = new ConcurrentHashMap<>();

    public void pingSent(long sentMs)
    {
        pingSent(sentMs, sentMs);
    }

    public void pingSent(long sentMs, long dueMs)
    {
        final Ping p = new Ping(sampler.currentRun(), sampler.currentPhase(), sentMs, dueMs);
        pings.add(p);
        pingBySent.put(sentMs, p);
    }

    public void latency(String panelName, long sent, long stage1, long stage2, long stage3, long paint, long batches)
    {
        final Ping p = pingBySent.get(sent);
        latencies.add(new Latency(p != null ? p.run() : sampler.currentRun(), p != null ? p.phase() : sampler.currentPhase(),
                panelName, sent, stage1, stage2, stage3, paint, batches));
    }

    /**
     * The React panel reported a probe title at its second animation frame after the commit: the sample ends at the
     * JFXPanel's next paint on the EDT ({@link PaintClock}); without the clock, at the frame (the JSON's
     * {@code paintPoint} says which). Any thread; never waits.
     */
    public void reactFrame(long sent, long bridge, long commit, long frame, long batches)
    {
        if (!PaintClock.afterNextJfxPaint(at -> latency("react", sent, bridge, commit, frame, at - sent, batches)))
        {
            latency("react", sent, bridge, commit, frame, frame, batches);
        }
    }

    public List<Latency> latencies()
    {
        return List.copyOf(latencies);
    }

    public List<Ping> pings()
    {
        return List.copyOf(pings);
    }

    private final List<Batch> batches = new CopyOnWriteArrayList<>();

    /** Records batches the page counted in {@code run}/{@code phase}. */
    public void batches(int run, String phase, List<long[]> atAndItems)
    {
        for (long[] b : atAndItems) batches.add(new Batch(run, phase, b[0], (int) b[1]));
    }

    public List<Batch> batches()
    {
        return List.copyOf(batches);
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
                    seen < 0 ? -1 : seen - sent, flushed < 0 ? -1 : flushed - sent, -1, painted - sent, batches));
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

    /**
     * The panel is going away (plugin stop): stops the sampler and the load, closes the native panel, and deletes any
     * map item the harness or the page's stand-in load left ({@link PerfLoad#UID_PREFIX}), so an interrupted run
     * leaves nothing on the user's map.
     */
    public void shutdown()
    {
        sampler.stop();
        final PerfLoad l = load;
        if (l != null) l.shutdown();
        SwingUtilities.invokeLater(() -> {
            closeNative();
            removeItems(mapObjects.get(), PerfLoad.UID_PREFIX);
        });
    }

    /** Deletes every map item whose uid starts with {@code prefix}; returns how many. EDT. */
    public static int removeItems(IMapObjectManager m, String prefix)
    {
        if (m == null) return 0;
        int n = 0;
        for (gov.takx.api.mapobject.IMapObject o : new java.util.ArrayList<>(m.getMapObjects()))
        {
            if (o.getUid() != null && o.getUid().startsWith(prefix))
            {
                m.deleteMapObject(o);
                n++;
            }
        }
        return n;
    }
}
