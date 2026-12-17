package dev.atakreactive.takx.runtime.inherited;

import dev.atakreactive.takx.runtime.BridgeMethod;

/** A package-private generic class marking a method on its type variable. */
class HiddenGeneric<T>
{
    @BridgeMethod
    public String put(T value)
    {
        return "put:" + value;
    }
}
