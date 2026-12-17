package dev.atakreactive.takx.runtime.inherited;

/** Inherits {@code put(T)}, erased to {@code put(Object)}, through javac's visibility bridge. */
public class GenericBridge extends HiddenGeneric<String>
{
}
