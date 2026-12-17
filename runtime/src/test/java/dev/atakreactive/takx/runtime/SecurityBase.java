package dev.atakreactive.takx.runtime;

import java.util.concurrent.atomic.AtomicInteger;

/** {@link SecurityBridge}'s superclass (#187): an inherited marked method and an inherited unmarked one. */
public class SecurityBase
{
    public final AtomicInteger forbidden = new AtomicInteger();
    public String publicField = "field";

    @BridgeMethod
    public String fromSuper()
    {
        return "super";
    }

    public String inheritedUnmarked()
    {
        forbidden.incrementAndGet();
        return "inherited";
    }

    /** Overridden without a mark in SecurityBridge: still marked. */
    @BridgeMethod
    public String overridden()
    {
        return "base";
    }
}
