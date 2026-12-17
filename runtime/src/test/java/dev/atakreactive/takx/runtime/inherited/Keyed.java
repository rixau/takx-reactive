package dev.atakreactive.takx.runtime.inherited;

import dev.atakreactive.takx.runtime.BridgeMethod;

/** A generic marked method (#187's generic-method rule) implemented in a package-private class (#235). */
public interface Keyed<T>
{
    @BridgeMethod
    String get(T key);
}
