package dev.atakreactive.takx.runtime;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * An app plugin's Java handle on the host event bus, bound to its plugin id (docs/decisions/30-host-event-bus.md,
 * Phase 3 step 3). Get one with {@link ReactiveRuntime#hostEvents(String)}, close it in the plugin's {@code stop()}.
 *
 * <pre>{@code
 * // start()
 * events = ReactiveRuntime.hostEvents("my-plugin");
 * events.subscribe("my-plugin/inbox/do-thing", e -> { if (trusted(e.from())) act(e.payload()); });
 * events.publish("my-plugin/route-changed", "{\"points\":3}");
 * // stop()
 * events.close();
 * }</pre>
 *
 * <ul>
 *   <li><b>Publish</b> follows a page's rules: the plugin's own namespace ({@code my-plugin/...}) or another plugin's
 *   inbox ({@code other/inbox/...}), never {@code takx/...}; exactly one strict JSON value of at most 64 KiB, passed
 *   on as canonical text. Subscribers see {@code from} = this plugin id and {@code panel} = null. Java publishes are
 *   trusted and not rate limited. Any thread; returns before any delivery.</li>
 *   <li><b>Subscribe</b> to any exact topic, any plugin's included. Listeners run on the EDT, each event in its own
 *   {@code SwingUtilities.invokeLater}; nothing waits. A listener that throws is logged with the plugin id.</li>
 *   <li><b>Close</b> removes every listener of the handle. A handle still open when the last panel of its plugin id is
 *   destroyed is logged as a leak.</li>
 * </ul>
 * Java isn't a security boundary in TAKX: these rules keep pages, the untrusted part, from posing as another
 * plugin, and keep Java consistent with them. Any thread.
 */
public final class HostEvents implements AutoCloseable
{
    private final HostEventBus bus;
    private final String pluginId;
    private final Set<Subscription> subscriptions = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean leakReported = new AtomicBoolean();
    private volatile boolean closed;

    HostEvents(HostEventBus bus, String pluginId)
    {
        this.bus = bus;
        this.pluginId = pluginId;
    }

    /** The plugin id this handle publishes as. */
    public String pluginId()
    {
        return pluginId;
    }

    /** False after {@link #close()}. */
    public boolean isOpen()
    {
        return !closed;
    }

    /**
     * Publishes {@code json} (one JSON value; null sends {@code null}) on {@code topic}. Returns before any listener
     * or page gets it.
     *
     * @throws HostEventRefusedException the topic, namespace, size or payload rules refuse it ({@code reason()})
     * @throws IllegalStateException     the handle is closed
     */
    public void publish(String topic, String json)
    {
        requireOpen();
        bus.publish(this, topic, json);
    }

    /**
     * Calls {@code listener} on the EDT with every event published on exactly {@code topic}, from now until the
     * returned subscription or this handle is closed.
     *
     * @throws IllegalArgumentException the topic isn't a valid host event topic
     * @throws IllegalStateException    the handle is closed
     */
    public Subscription subscribe(String topic, HostEventListener listener)
    {
        Objects.requireNonNull(listener, "listener");
        if (!HostEventRules.validTopic(topic))
        {
            throw new IllegalArgumentException("invalid host event topic " + HostEventRules.forLog(topic, 200)
                    + ": expected '<plugin id>/<name>'");
        }
        requireOpen();
        final Subscription s = new Subscription(this, topic, listener);
        subscriptions.add(s);
        bus.add(topic, s.recipient);
        if (closed)
        {
            // Raced close() on another thread, which may have closed s before the add above (so s.close() would now
            // be a no-op): undo the registration unguarded (review round 1 on PR #60).
            s.closed = true;
            bus.remove(topic, s.recipient);
            subscriptions.remove(s);
        }
        return s;
    }

    /** Closes every subscription of this handle. Idempotent. */
    @Override
    public void close()
    {
        if (closed) return;
        closed = true;
        for (Subscription s : subscriptions) s.close();
        bus.handleClosed(this);
    }

    int subscriptionCount()
    {
        return subscriptions.size();
    }

    /** Tests: whether this handle was logged as a leak. */
    boolean leakReported()
    {
        return leakReported.get();
    }

    boolean markLeakReported()
    {
        return !closed && leakReported.compareAndSet(false, true);
    }

    private void requireOpen()
    {
        if (closed) throw new IllegalStateException("this HostEvents handle (" + pluginId + ") is closed");
    }

    /** One listener on one topic. {@link #close()} stops it; an event already queued to the EDT is then skipped. */
    public static final class Subscription implements AutoCloseable
    {
        private final HostEvents owner;
        private final String topic;
        private final HostEventListener listener;
        final Recipient recipient = new Recipient(this);
        volatile boolean closed;

        Subscription(HostEvents owner, String topic, HostEventListener listener)
        {
            this.owner = owner;
            this.topic = topic;
            this.listener = listener;
        }

        /** The topic. */
        public String topic()
        {
            return topic;
        }

        /** False after {@link #close()}. */
        public boolean isOpen()
        {
            return !closed;
        }

        /** Stops the listener. Idempotent; any thread. */
        @Override
        public void close()
        {
            if (closed) return;
            closed = true;
            owner.bus.remove(topic, recipient);
            owner.subscriptions.remove(this);
        }

        void deliver(HostEventEnvelope envelope)
        {
            if (closed) return;
            final HostEvent event = envelope.event(envelope.source == owner);
            owner.bus.edt.later(new Call(this, event));
        }

        void call(HostEvent event)
        {
            if (closed) return;
            try
            {
                listener.onHostEvent(event);
            } catch (RuntimeException | LinkageError | AssertionError e)
            {
                ReactiveRuntime.log.warn("[takx-reactive] {}: host event listener for {} threw", owner.pluginId, topic, e);
            }
        }
    }

    /** A subscription as the bus's registry holds it (keeps the bus's types out of the public API). */
    static final class Recipient implements HostEventBus.Subscriber
    {
        private final Subscription subscription;

        Recipient(Subscription subscription)
        {
            this.subscription = subscription;
        }

        @Override
        public void deliver(HostEventEnvelope envelope)
        {
            subscription.deliver(envelope);
        }

        /** The plugin id of the handle this subscription belongs to. */
        String pluginId()
        {
            return subscription.owner.pluginId;
        }

        /** True if the subscription or its handle is closed: it should no longer be in the registry. */
        boolean stale()
        {
            return subscription.closed || subscription.owner.closed;
        }
    }

    /** One queued listener call on the EDT. A named class (Jandex). */
    static final class Call implements Runnable
    {
        private final Subscription subscription;
        private final HostEvent event;

        Call(Subscription subscription, HostEvent event)
        {
            this.subscription = subscription;
            this.event = event;
        }

        @Override
        public void run()
        {
            subscription.call(event);
        }
    }
}
