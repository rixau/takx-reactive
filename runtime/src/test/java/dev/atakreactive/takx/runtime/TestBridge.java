package dev.atakreactive.takx.runtime;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** Exposed to the test page as window._takx. Public, as WebKit requires; called on the JavaFX thread. */
public class TestBridge
{
    final List<String> ready = new CopyOnWriteArrayList<>();
    final List<String> events = new CopyOnWriteArrayList<>();
    volatile String readyThread;
    /**
     * Runs on the JavaFX thread right after each event is recorded, inside the page's call; null for none. A test can
     * hold the page there to widen the window between two recordings of one delivery (#294).
     */
    volatile Consumer<String> afterRecord;

    @BridgeMethod
    public void ready(String json)
    {
        readyThread = Thread.currentThread().getName();
        ready.add(json);
    }

    @BridgeMethod
    public void eventReceived(String event, String data)
    {
        final String recorded = event + " " + data;
        events.add(recorded);
        final Consumer<String> hook = afterRecord;
        if (hook != null) hook.accept(recorded);
    }

    /**
     * The events from {@code index} on, as a snapshot. Never {@code events.subList(...)}: a sublist of a
     * CopyOnWriteArrayList throws ConcurrentModificationException once the JavaFX thread adds an event (#95).
     */
    List<String> eventsSince(int index)
    {
        return events.stream().skip(index).toList();
    }
}
