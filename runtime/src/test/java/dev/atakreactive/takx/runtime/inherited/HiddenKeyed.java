package dev.atakreactive.takx.runtime.inherited;

/** Implements the marked {@code get(T)} as {@code get(String)}, in a package-private class. */
class HiddenKeyed implements Keyed<String>
{
    @Override
    public String get(String key)
    {
        return "key:" + key;
    }
}
