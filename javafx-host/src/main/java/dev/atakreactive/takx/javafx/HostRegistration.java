package dev.atakreactive.takx.javafx;

/**
 * One registration with the host (#302): a WebView's console route ({@link TakxJavaFx#routeConsole}) or a host event
 * subscription ({@link TakxJavaFx#subscribeHostEvent}). The host holds registrations <b>weakly</b>, and a registration
 * holds its callback strongly: a runtime copy keeps the registration for as long as the route or subscription should
 * last and closes it when done. A registration that is no longer reachable ends by itself after a GC, so a runtime
 * copy whose class loader is dropped leaves nothing of itself behind in the host.
 * <p>
 * Any thread. No public constructor; methods are only ever added (each with an {@link TakxJavaFx#apiLevel()} bump).
 */
public final class HostRegistration implements AutoCloseable
{
    /** The callback: kept reachable by this registration only. */
    private final Object target;
    private final Runnable onClose;
    private volatile boolean open = true;

    HostRegistration(Object target, Runnable onClose)
    {
        this.target = target;
        this.onClose = onClose;
    }

    Object target()
    {
        return target;
    }

    /** Ends the route or subscription. Idempotent; any thread. Deliveries already under way may still arrive. */
    @Override
    public void close()
    {
        if (!open) return;
        synchronized (this)
        {
            if (!open) return;
            open = false;
        }
        onClose.run();
    }

    /** True until {@link #close()} (or a newer registration of the same WebView replaced this one). */
    public boolean isOpen()
    {
        return open;
    }

    /** Marks this registration closed without running its close action (the host already removed it). */
    void markClosed()
    {
        open = false;
    }
}
