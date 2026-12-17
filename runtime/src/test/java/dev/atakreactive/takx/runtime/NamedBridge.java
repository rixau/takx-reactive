package dev.atakreactive.takx.runtime;

import java.util.concurrent.atomic.AtomicInteger;

/** A custom bridge for the tests (#10): answers who() with its own value. Public, as WebKit requires. */
public class NamedBridge
{
    private final String who;
    final AtomicInteger calls = new AtomicInteger();

    public NamedBridge(String who)
    {
        this.who = who;
    }

    @BridgeMethod
    public String who()
    {
        calls.incrementAndGet();
        return who;
    }
}
