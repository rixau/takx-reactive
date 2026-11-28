package dev.atakreactive.takx.runtime;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** A {@link TestBridge} that is also a {@link PanelBridge}, reporting {@code version}. */
public class TestPanelBridge extends TestBridge implements PanelBridge
{
    private final String version;
    final List<String> calls = new CopyOnWriteArrayList<>();
    volatile ReactivePanel attached;

    TestPanelBridge(String version)
    {
        this.version = version;
    }

    @Override
    public String getBridgeVersion()
    {
        return version;
    }

    @Override
    public void panelAttached(ReactivePanel panel)
    {
        attached = panel;
        calls.add("attached");
    }

    @Override
    public void pageLoading(String location)
    {
        // Recorded with what the page sees, to show it runs before window._takx is set and takxready fires.
        calls.add("pageLoading " + location + " readyCalls=" + ready.size());
    }
}
