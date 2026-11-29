package dev.atakreactive.takx.runtime;

/** {@link DefaultMethodBridge}'s JS surface. Public, as WebKit requires of the class declaring a method it calls. */
public interface DefaultMethodSurface
{
    default String who()
    {
        return DefaultMethodBridge.Impl.answer((DefaultMethodBridge) this);
    }
}
