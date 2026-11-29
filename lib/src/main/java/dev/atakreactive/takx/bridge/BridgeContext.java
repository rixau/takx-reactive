package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.ReactivePanel;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

/**
 * What every bridge domain shares (#44): TAKX's services ({@link TakxServices}), the read/write helpers
 * ({@link BridgeCalls}), the page's subscriptions and the event path ({@link EventSink}), the batched streams
 * ({@link EventStream}), the plugin id that owns the bridge's items ({@link #owner}, BHV-TX-11) and the panel's
 * lifecycle. One per {@link TakxBridge}; each domain gets it in its constructor and keeps no other route to TAKX or
 * the page.
 * <p>
 * Lifecycle, all called by {@link TakxBridge}: {@link #attach} once, on the EDT, when the panel is built;
 * {@link #pageLoading} on the JavaFX thread before every injection (resets subscriptions and every stream, then runs
 * the domains' {@link #onPageLoading} hooks); the panel's pause and resume drop pending batches; destroy (EDT)
 * resets every stream, then runs the domains' {@link #onDestroyed} hooks (BHV-TX-10).
 */
final class BridgeContext
{
    final TakxServices services;
    final BridgeCalls calls;
    final EventSink events = new EventSink();
    final Batcher.Scheduler scheduler;

    private final List<EventStream<?>> streams = new CopyOnWriteArrayList<>();
    private final List<Runnable> pageLoadingHooks = new CopyOnWriteArrayList<>();
    private final List<Runnable> destroyedHooks = new CopyOnWriteArrayList<>();
    private volatile String owner;
    private volatile boolean destroyed;

    BridgeContext(TakxServices services, BridgeCalls calls, Batcher.Scheduler scheduler)
    {
        this.services = Objects.requireNonNull(services, "services");
        this.calls = Objects.requireNonNull(calls, "calls");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    /**
     * The plugin id that owns what this bridge creates ({@code ReactivePanel.builder(owner, …)}): the value of the
     * owner tag (BHV-TX-11). Null before the panel exists, which is before any page can call the bridge. Any thread.
     */
    String owner()
    {
        return owner;
    }

    /** True after the panel was destroyed. Any thread. */
    boolean isDestroyed()
    {
        return destroyed;
    }

    // --- for domains

    /** A stream kept running by {@code start…Stream}/{@code stop…Stream} counts. Create in the domain's constructor. */
    <T> EventStream<T> refcountedStream(String event, BatchTiming timing, EventStream.Serializer<T> serializer,
            EventStream.Hooks hooks)
    {
        return register(new EventStream<>(event, EventStream.Mode.REFCOUNT, timing, this, serializer, hooks));
    }

    /** A stream that runs while the page is subscribed to {@code event}. Create in the domain's constructor. */
    <T> EventStream<T> subscribedStream(String event, BatchTiming timing, EventStream.Serializer<T> serializer,
            EventStream.Hooks hooks)
    {
        return register(new EventStream<>(event, EventStream.Mode.SUBSCRIPTION, timing, this, serializer, hooks));
    }

    /** Every stream the domains created. */
    List<EventStream<?>> streams()
    {
        return List.copyOf(streams);
    }

    private <T> EventStream<T> register(EventStream<T> s)
    {
        streams.add(s);
        return s;
    }

    /** Runs {@code hook} on every page load (JavaFX thread), after subscriptions and streams were reset. */
    void onPageLoading(Runnable hook)
    {
        pageLoadingHooks.add(hook);
    }

    /** Runs {@code hook} when the panel is destroyed (EDT, once), after every stream was reset. */
    void onDestroyed(Runnable hook)
    {
        destroyedHooks.add(hook);
    }

    // --- called by TakxBridge

    /** EDT, once: the panel exists. */
    void attach(ReactivePanel panel)
    {
        attach(panel.owner(), new PanelTarget(panel));
        panel.addLifecycleListener(new PanelEvents(this));
    }

    /** {@link #attach(ReactivePanel)} without a real panel (tests). */
    void attach(String owner, EventSink.Target target)
    {
        this.owner = Objects.requireNonNull(owner, "owner");
        events.attach(target);
    }

    /** JavaFX thread: a new page replaces the old one (BHV-TX-06). */
    void pageLoading()
    {
        events.pageLoading();
        for (EventStream<?> s : streams) s.reset();
        run(pageLoadingHooks, "pageLoading");
    }

    /** EDT: the panel paused or resumed. Pending batches are dropped; the page re-syncs on resume (BHV-TX-07). */
    void pausedOrResumed()
    {
        for (EventStream<?> s : streams) s.dropPending();
    }

    /** EDT, once: the panel was destroyed (BHV-TX-10). */
    void panelDestroyed()
    {
        if (destroyed) return;
        destroyed = true;
        for (EventStream<?> s : streams) s.reset();
        run(destroyedHooks, "destroy");
    }

    private static void run(List<Runnable> hooks, String what)
    {
        for (Runnable h : hooks)
        {
            try
            {
                h.run();
            } catch (RuntimeException e)
            {
                TakxBridge.log.warn("[takx-reactive] a {} hook failed", what, e);
            }
        }
    }

    /** The real event target: the panel's gated emit. A named class (Jandex). */
    static final class PanelTarget implements EventSink.Target
    {
        private final ReactivePanel panel;

        PanelTarget(ReactivePanel panel)
        {
            this.panel = panel;
        }

        @Override
        public void emit(String event, String json, BooleanSupplier deliverIf)
        {
            if (deliverIf == null) panel.emit(event, json);
            else panel.emit(event, json, deliverIf);
        }

        @Override
        public boolean isPaused()
        {
            return panel.isPaused();
        }
    }

    /** The panel's pause, resume and destroy (EDT). A named class (Jandex). */
    static final class PanelEvents implements ReactivePanel.LifecycleListener
    {
        private final BridgeContext ctx;

        PanelEvents(BridgeContext ctx)
        {
            this.ctx = ctx;
        }

        @Override
        public void paused()
        {
            ctx.pausedOrResumed();
        }

        @Override
        public void resumed()
        {
            ctx.pausedOrResumed();
        }

        @Override
        public void destroyed()
        {
            ctx.panelDestroyed();
        }
    }
}
