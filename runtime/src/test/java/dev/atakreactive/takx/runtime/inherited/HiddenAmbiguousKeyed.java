package dev.atakreactive.takx.runtime.inherited;

/** Two methods could implement the marked {@code get(T)}, in a package-private class. */
class HiddenAmbiguousKeyed implements Keyed<String>
{
    @Override
    public String get(String key)
    {
        return key;
    }

    public String get(Integer key)
    {
        return "" + key;
    }
}
