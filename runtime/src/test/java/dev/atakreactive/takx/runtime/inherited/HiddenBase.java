package dev.atakreactive.takx.runtime.inherited;

import dev.atakreactive.takx.runtime.BridgeMethod;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * #235: a package-private superclass of a public bridge. javac gives {@link InheritedBridge} a public synthetic copy
 * (a visibility bridge) of each of its public methods; the marked ones must be exposed, the others not.
 */
class HiddenBase
{
    public final AtomicInteger forbidden = new AtomicInteger();
    public final AtomicInteger calls = new AtomicInteger();

    @BridgeMethod
    public String hi()
    {
        calls.incrementAndGet();
        return "hi from " + getClass().getSimpleName();
    }

    @BridgeMethod
    public String echo(String s)
    {
        calls.incrementAndGet();
        return "echo:" + s;
    }

    /** Overridden without a mark in the bridge: still marked, and the override runs. */
    @BridgeMethod
    public String overridden()
    {
        return "base";
    }

    public String hiddenUnmarked()
    {
        forbidden.incrementAndGet();
        return "unmarked";
    }
}
