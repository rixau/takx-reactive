package dev.atakreactive.takx.runtime.inherited;

import dev.atakreactive.takx.runtime.BridgeMethod;

/** #235: a public bridge whose marked methods are mostly inherited from a package-private class. */
public class InheritedBridge extends HiddenBase
{
    @BridgeMethod
    public String own()
    {
        return "own";
    }

    @Override
    public String overridden()
    {
        return "sub";
    }

    public String ownUnmarked()
    {
        forbidden.incrementAndGet();
        return "own unmarked";
    }
}
