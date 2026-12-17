package dev.atakreactive.takx.example;

import dev.atakreactive.takx.runtime.BridgeMethod;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A custom bridge (#10), registered with {@code ReactivePanel.Builder.addBridge(name, this)} and exposed to the
 * page as {@code window.<name>}. A named public class: WebKit only calls public classes, and TAKX's Jandex indexer
 * refuses a plugin with an anonymous class declared in a lambda (#9).
 */
public final class ExampleCustomBridge
{
    /** Every instance, weakly: the stop/start check counts how many a label still has reachable (leaks). */
    private static final List<WeakReference<ExampleCustomBridge>> instances = new CopyOnWriteArrayList<>();

    private final String label;
    final AtomicInteger calls = new AtomicInteger();

    public ExampleCustomBridge(String label)
    {
        this.label = label;
        instances.removeIf(r -> r.get() == null);
        instances.add(new WeakReference<>(this));
    }

    /** Instances with {@code label} that are still reachable. Any thread. */
    static int reachable(String label)
    {
        int n = 0;
        for (WeakReference<ExampleCustomBridge> r : instances)
        {
            final ExampleCustomBridge b = r.get();
            if (b != null && b.label.equals(label)) n++;
        }
        return n;
    }

    /** Java side: the label, without counting a call. */
    String label()
    {
        return label;
    }

    /** Which bridge object answered. JavaFX thread. */
    @BridgeMethod
    public String who()
    {
        calls.incrementAndGet();
        return label;
    }
}
