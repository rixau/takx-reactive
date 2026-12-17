package dev.atakreactive.takx.runtime;

/** {@link SecurityBridge}'s interface (#187): one marked default method, one unmarked, one marked abstract method. */
public interface SecuritySurface
{
    @BridgeMethod
    default String fromDefault()
    {
        return "default";
    }

    default String hiddenDefault()
    {
        ((SecurityBridge) this).forbidden.incrementAndGet();
        return "hidden default";
    }

    /** Marked here, implemented without a mark by SecurityBridge: the mark carries over. */
    @BridgeMethod
    String fromInterface();
}
