package dev.atakreactive.takx.runtime;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Exposed to the test page as window._takx. Public, as WebKit requires; called on the JavaFX thread. */
public final class TestBridge
{
    final List<String> ready = new CopyOnWriteArrayList<>();
    final List<String> events = new CopyOnWriteArrayList<>();
    volatile String readyThread;

    public void ready(String json)
    {
        readyThread = Thread.currentThread().getName();
        ready.add(json);
    }

    public void eventReceived(String event, String data)
    {
        events.add(event + " " + data);
    }
}
