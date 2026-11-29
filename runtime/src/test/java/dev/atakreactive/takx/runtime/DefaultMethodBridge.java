package dev.atakreactive.takx.runtime;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * A bridge whose JS method {@code who()} exists only as a default method of a public interface, delegating to a
 * package-private class: the layout the bridge's domains use (#44, docs/decisions/44-bridge-split.md). WebKit must
 * expose it like a method declared on the class.
 */
public class DefaultMethodBridge implements DefaultMethodSurface
{
    /** The implementation, invisible to the page. */
    static final class Impl
    {
        private Impl()
        {
        }

        static String answer(DefaultMethodBridge b)
        {
            b.calls.incrementAndGet();
            return b.value;
        }
    }

    final String value;
    final AtomicInteger calls = new AtomicInteger();

    public DefaultMethodBridge(String value)
    {
        this.value = value;
    }
}
