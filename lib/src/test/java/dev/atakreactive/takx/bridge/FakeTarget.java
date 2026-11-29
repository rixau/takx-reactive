package dev.atakreactive.takx.bridge;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * A fake panel for {@link EventSink}: records each emit with its gate. {@link #deliver} plays the JavaFX thread:
 * it asks each gate, as the runtime does just before running the script, and returns what the page would get.
 */
final class FakeTarget implements EventSink.Target
{
    record Sent(String event, String json, BooleanSupplier gate)
    {
    }

    final List<Sent> queued = new ArrayList<>();
    volatile boolean paused;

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
