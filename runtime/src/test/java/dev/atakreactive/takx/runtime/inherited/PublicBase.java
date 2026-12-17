package dev.atakreactive.takx.runtime.inherited;

import dev.atakreactive.takx.runtime.BridgeMethod;

/** #235's control: the same shape with a public superclass, where javac adds no copies. */
public class PublicBase
{
    @BridgeMethod
    public String hi()
    {
        return "hi from public base";
    }

    public String unmarked()
    {
        return "unmarked";
    }
}
