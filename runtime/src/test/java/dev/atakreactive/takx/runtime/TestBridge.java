package dev.atakreactive.takx.runtime;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Exposed to the test page as window._takx. Public, as WebKit requires; called on the JavaFX thread. */
public class TestBridge
{
    final List<String> ready = new CopyOnWriteArrayList<>();
    final List<String> events = new CopyOnWriteArrayList<>();
    volatile String readyThread;

    @BridgeMethod
    public void ready(String json)
    {
        readyThread = Thread.currentThread().getName();
        ready.add(json);
    }

    @BridgeMethod
    public void eventReceived(String event, String data)
    {
        events.add(event + " " + data);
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
