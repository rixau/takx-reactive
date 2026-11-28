package dev.atakreactive.takx.example;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * A custom bridge (#10), registered with {@code ReactivePanel.Builder.addBridge(name, this)} and exposed to the
 * page as {@code window.<name>}. A named public class: WebKit only calls public classes, and TAKX's Jandex indexer
 * refuses a plugin with an anonymous class declared in a lambda (#9).
 */
public final class ExampleCustomBridge
{
    private final String label;
    final AtomicInteger calls = new AtomicInteger();

    public ExampleCustomBridge(String label)
    {
        this.label = label;
    }

    /** Java side: the label, without counting a call. */
    String label()
    {
        return label;
    }

    /** Which bridge object answered. JavaFX thread. */
    public String who()
    {
        calls.incrementAndGet();
        return label;
    }
}
