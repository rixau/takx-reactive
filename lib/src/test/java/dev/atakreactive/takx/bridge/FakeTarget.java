package dev.atakreactive.takx.bridge;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * A fake panel for {@link EventSink}: records each emit with its gate. {@link #deliver} plays the JavaFX thread:
 * it asks each gate, as the runtime does just before running the script, and returns what the page would get.
 */
final class FakeTarget implements EventSink.Target, BridgeContext.PanelAccess
{
    record Sent(String event, String json, BooleanSupplier gate)
    {
    }

    final List<Sent> queued = new ArrayList<>();
    final List<Runnable> fx = new ArrayList<>();
    final java.awt.Component component = new java.awt.Canvas();
    volatile boolean paused;
    volatile boolean destroyed;

    @Override
    public synchronized void emit(String event, String json, BooleanSupplier deliverIf)
    {
        queued.add(new Sent(event, json, deliverIf));
    }

    @Override
    public boolean isPaused()
    {
        return paused;
    }

    @Override
    public synchronized void postToFx(Runnable task)
    {
        fx.add(task);
    }

    /** Plays the JavaFX thread for posted tasks: runs them on the calling thread. */
    void runFx()
    {
        final List<Runnable> now;
        synchronized (this)
        {
            now = new ArrayList<>(fx);
            fx.clear();
        }
        now.forEach(Runnable::run);
    }

    @Override
    public boolean isDestroyed()
    {
        return destroyed;
    }

    @Override
    public java.awt.Component component()
    {
        return component;
    }

    /** Delivers everything queued so far: "event json" for each event whose gate (if any) still holds. */
    synchronized List<String> deliver()
    {
        final List<String> out = new ArrayList<>();
        for (Sent s : queued)
        {
            if (paused) continue;
            if (s.gate() != null && !s.gate().getAsBoolean()) continue;
            out.add(s.event() + " " + s.json());
        }
        queued.clear();
        return out;
    }
}
