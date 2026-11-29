package dev.atakreactive.takx.runtime;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * One panel's page on the host event bus (docs/decisions/30-host-event-bus.md, Phase 3 steps 1-2): its subscribed
 * topics, its flood buckets, its refusal log, and its delivery.
 * <ul>
 *   <li><b>Threads.</b> {@link #publish}, {@link #subscribe}, {@link #unsubscribe} and {@link #pageLoading} run on the
 *   JavaFX thread, where WebKit calls the bridge; the count and byte buckets and the refusal log are plain fields used
 *   only there. {@link #destroy} runs on the EDT. {@link #deliver} runs on whichever thread published.</li>
 *   <li><b>Topics.</b> At most {@link HostEventRules#MAX_TOPICS_PER_PANEL}; more are ignored and logged. The panel's
 *   own set makes removal O(topics). A page load and {@code destroy()} drop them all.</li>
 *   <li><b>Pages.</b> Each page load starts a new page generation. A delivery is queued with the generation read
 *   <i>before</i> its subscription check, and the JavaFX thread delivers it only if the generation is unchanged and
 *   the topic still subscribed, so an event meant for the old page never reaches the new one.</li>
 * </ul>
 */
final class PanelHostEvents implements HostEventBus.Subscriber
{
    /** How a panel queues an envelope to its page: pause-gated, FIFO, never re-entrant ({@link ReactivePanel}). */
    interface Delivery
    {
        /** Queues {@code envelope} to the page; {@code stillWanted} is asked on the JavaFX thread just before. */
        void deliver(String envelope, BooleanSupplier stillWanted);
    }

    private static final long SECOND = 1_000_000_000L;

    private final HostEventBus bus;
    final String owner;
    final String panelName;
    private final Delivery delivery;
    private final Set<String> topics = ConcurrentHashMap.newKeySet();
    private volatile long page;
    private volatile boolean destroyed;

    // JavaFX thread only: the flood buckets (one fixed one-second window, as the SDK's mock counts)
    private long windowStart;
    private boolean windowOpen;
    private int windowCount;
    private long windowBytes;

    // JavaFX thread only: the refusal log, at most one line a second
    private long lastLogAt;
    private boolean loggedOnce;
    private int unlogged;
    private String lastRefusal;
    private boolean summaryQueued;
    private final AtomicLong refusals = new AtomicLong();
    private final AtomicLong ignoredSubscriptions = new AtomicLong();
    /** Tests: refusal log lines written. */
    final AtomicLong logLines = new AtomicLong();
    private int subscribeWarnings; // JavaFX thread; per page

    PanelHostEvents(HostEventBus bus, String owner, String panelName, Delivery delivery)
    {
        this.bus = Objects.requireNonNull(bus, "bus");
        this.owner = Objects.requireNonNull(owner, "owner");
        this.panelName = Objects.requireNonNull(panelName, "panelName");
        this.delivery = Objects.requireNonNull(delivery, "delivery");
        bus.panelOpened(owner);
    }

    // --- the page's bridge methods (JavaFX thread)

    /**
     * Checks and publishes one event from the page. Returns {@code "true"} or {@code "refused:<reason>"}, checking in
     * the contract's order: topic, namespace/reserved, size, payload, rate, bytes. Size is checked on the page's text
     * before the parse, and again on the canonical text that would be delivered; the byte budget counts the canonical
     * text. Never throws, never delivers before it returns.
     */
    String publish(String topic, String payloadJson)
    {
        String reason = HostEventRules.topicRefusal(owner, topic);
        String canonical = null;
        long bytes = 0;
        if (reason == null)
        {
            if (payloadJson == null) reason = HostEventRules.PAYLOAD;
            else
            {
                bytes = HostEventRules.utf8Length(payloadJson, HostEventRules.MAX_PAYLOAD_BYTES);
                if (bytes > HostEventRules.MAX_PAYLOAD_BYTES) reason = HostEventRules.SIZE;
            }
        }
        if (reason == null)
        {
            canonical = HostEventBus.canonicalOrNull(payloadJson);
            if (canonical == null) reason = HostEventRules.PAYLOAD;
            else
            {
                // What is delivered is the canonical text, whose script-safe escapes (<, >, U+2028, controls) can be
                // up to 6x the page's text: the cap and the byte budget count that (review round 1 on PR #60).
                bytes = HostEventRules.deliveredBytes(canonical);
                if (bytes > HostEventRules.MAX_PAYLOAD_BYTES) reason = HostEventRules.SIZE;
            }
        }
        if (reason == null) reason = meter(bytes);
        if (reason != null)
        {
            refused(reason, topic);
            return "refused:" + reason;
        }
        bus.fanOut(new HostEventEnvelope(topic, canonical, owner, panelName, this));
        return "true";
    }

    /** The count and byte buckets: null if within both (and counted), else {@code rate} or {@code bytes}. */
    private String meter(long bytes)
    {
        final long now = bus.nanoClock.getAsLong();
        if (!windowOpen || now - windowStart >= SECOND)
        {
            windowOpen = true;
            windowStart = now;
            windowCount = 0;
            windowBytes = 0;
        }
        if (windowCount + 1 > HostEventRules.MAX_PUBLISHES_PER_SECOND) return HostEventRules.RATE;
        if (windowBytes + bytes > HostEventRules.MAX_PAYLOAD_BYTES_PER_SECOND) return HostEventRules.BYTES;
        windowCount++;
        windowBytes += bytes;
        return null;
    }

    /** The page wants {@code topic}. Idempotent; an invalid topic or a 257th is ignored and logged. */
    void subscribe(String topic)
    {
        if (destroyed) return;
        if (!HostEventRules.validTopic(topic))
        {
            warnSubscribe("an invalid topic " + HostEventRules.forLog(topic, 80));
            return;
        }
        if (topics.contains(topic)) return;
        if (topics.size() >= HostEventRules.MAX_TOPICS_PER_PANEL)
        {
            warnSubscribe(topic + ": a page may subscribe to at most " + HostEventRules.MAX_TOPICS_PER_PANEL + " topics");
            return;
        }
        topics.add(topic);
        bus.add(topic, this);
        if (destroyed)
        {
            // Raced destroy() on the EDT, whose sweep may have run between the two adds above: undo this one.
            topics.remove(topic);
            bus.remove(topic, this);
        }
    }

    /** Logs an ignored subscription: the first few of each page as warnings, the rest at debug (a page can't flood the log). */
    private void warnSubscribe(String what)
    {
        ignoredSubscriptions.incrementAndGet();
        if (subscribeWarnings++ < 5)
        {
            ReactiveRuntime.log.warn("[takx-reactive] {}/{}: subscribeHostEvent ignored {}", owner, panelName, what);
        } else
        {
            ReactiveRuntime.log.debug("[takx-reactive] {}/{}: subscribeHostEvent ignored {}", owner, panelName, what);
        }
    }

    /** The page no longer wants {@code topic}. Idempotent. */
    void unsubscribe(String topic)
    {
        if (topic != null && topics.remove(topic)) bus.remove(topic, this);
    }

    /** JavaFX thread, before every injection: a new page; the old page's topics and queued events die with it. */
    void pageLoading()
    {
        page++;
        dropAll();
        subscribeWarnings = 0;
    }

    /** EDT, from {@code destroy()}: drops every topic, for good. */
    void destroy()
    {
        if (destroyed) return;
        destroyed = true;
        dropAll();
        bus.panelClosed(owner);
    }

    private void dropAll()
    {
        for (String t : topics)
        {
            topics.remove(t);
            bus.remove(t, this);
        }
    }

    // --- delivery (publishing thread)

    @Override
    public void deliver(HostEventEnvelope envelope)
    {
        final long forPage = page; // before the subscription check (as EventSink.emitIfSubscribed)
        final String topic = envelope.topic;
        if (destroyed || !topics.contains(topic)) return;
        delivery.deliver(envelope.text(envelope.source == this),
                () -> page == forPage && !destroyed && topics.contains(topic));
    }

    // --- refusals (JavaFX thread)

    private void refused(String reason, String topic)
    {
        refusals.incrementAndGet();
        lastRefusal = reason + " on " + HostEventRules.forLog(topic, 80);
        unlogged++;
        final long now = bus.nanoClock.getAsLong();
        if (!loggedOnce || now - lastLogAt >= SECOND)
        {
            logRefusals();
        } else if (!summaryQueued)
        {
            summaryQueued = true;
            bus.fxLater.later(this::summary);
        }
    }

    private void summary()
    {
        summaryQueued = false;
        if (bus.nanoClock.getAsLong() - lastLogAt >= SECOND) logRefusals();
        else if (unlogged > 0)
        {
            summaryQueued = true;
            bus.fxLater.later(this::summary);
        }
    }

    private void logRefusals()
    {
        if (unlogged == 0) return;
        ReactiveRuntime.log.warn("[takx-reactive] {}/{}: {} host event publish(es) refused (latest: {}; {} in total)",
                owner, panelName, unlogged, lastRefusal, refusals.get());
        unlogged = 0;
        logLines.incrementAndGet();
        loggedOnce = true;
        lastLogAt = bus.nanoClock.getAsLong();
    }

    // --- diagnostics (any thread)

    /** Publishes this panel's pages had refused so far. */
    long refusals()
    {
        return refusals.get();
    }

    /** Subscriptions ignored so far (an invalid topic, or over the cap). */
    long ignoredSubscriptions()
    {
        return ignoredSubscriptions.get();
    }

    /** The current page's topics. */
    Set<String> topics()
    {
        return Set.copyOf(topics);
    }

    /** The current page generation. */
    long page()
    {
        return page;
    }
}
