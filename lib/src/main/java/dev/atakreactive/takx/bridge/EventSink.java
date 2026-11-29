package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The page's event subscriptions and every Java → JS event the bridge sends (#9, #44). All events go out through the
 * panel's emit (the runtime's script-safe path, docs/decisions/9-event-global-name.md), and their JSON is always
 * the codec's canonical text ({@link Json}), so U+2028/U+2029, {@code <} and {@code >} are escaped in every payload
 * (spec BHV-TX-03; atak-reactive defect BHV-HI-14, assigned to #44).
 * <p>
 * Events before a panel exists are dropped, never buffered (BHV-TX-08). A page load ({@link #pageLoading}) clears the
 * subscriptions and starts a new page generation: events queued for the old page are dropped on the JavaFX thread
 * instead of reaching the new one.
 */
final class EventSink
{
    /** Where events go: the panel in TAKX, a fake in tests. */
    interface Target
    {
        /** Queues {@code event} to the page; {@code deliverIf} (if not null) is asked on the JavaFX thread first. */
        void emit(String event, String json, BooleanSupplier deliverIf);

        /** Whether the panel is paused (its events are being dropped). Any thread. */
        boolean isPaused();

        /** Runs {@code task} on the JavaFX thread later; never waits ({@code ReactivePanel.runOnFxLater}). */
        void postToFx(Runnable task);
    }

    private final Set<String> subscriptions = ConcurrentHashMap.newKeySet();
    private final Map<String, List<Consumer<Boolean>>> subscriptionListeners = new ConcurrentHashMap<>();
    private final Map<String, Long> subscriptionEpochs = new ConcurrentHashMap<>();
    private volatile Target target;
    private volatile long page;
    /** Tests only: runs inside {@link #emitIfSubscribed}'s subscription check, where a racing reload would land. */
    volatile Runnable duringSubscriptionCheckForTest;

    void attach(Target target)
    {
        this.target = target;
    }

    /** True once a panel exists. */
    boolean attached()
    {
        return target != null;
    }

    /** Whether the panel is paused; false before it exists. Any thread. */
    boolean paused()
    {
        final Target t = target;
        return t != null && t.isPaused();
    }

    /** The current page generation: changes on every {@link #pageLoading}. Any thread. */
    long page()
    {
        return page;
    }

    // --- subscriptions (JavaFX thread; reads from any thread)

    /** The page wants {@code event}. Idempotent. Tells {@link #onSubscription} listeners on a change. */
    void subscribe(String event)
    {
        if (event == null || event.isEmpty()) return;
        if (subscriptions.add(event))
        {
            subscriptionEpochs.merge(event, 1L, Long::sum);
            TakxBridge.log.debug("[takx-reactive] subscribe {}", event);
            notifySubscription(event, true);
        }
    }

    /** The page no longer wants {@code event}. Idempotent. */
    void unsubscribe(String event)
    {
        if (event == null) return;
        if (subscriptions.remove(event))
        {
            subscriptionEpochs.merge(event, 1L, Long::sum);
            TakxBridge.log.debug("[takx-reactive] unsubscribe {}", event);
            notifySubscription(event, false);
        }
    }

    boolean isSubscribed(String event)
    {
        return event != null && subscriptions.contains(event);
    }

    Set<String> subscriptions()
    {
        return Set.copyOf(subscriptions);
    }

    /**
     * Calls {@code listener} with true/false whenever the page subscribes to or unsubscribes from {@code event}
     * (including the implicit unsubscribe of a page load). On the thread that changed it (JavaFX). For producers that
     * run only while someone listens ({@link EventStream.Mode#SUBSCRIPTION}).
     */
    void onSubscription(String event, Consumer<Boolean> listener)
    {
        subscriptionListeners.computeIfAbsent(event, k -> new CopyOnWriteArrayList<>()).add(listener);
    }

    private void notifySubscription(String event, boolean subscribed)
    {
        final List<Consumer<Boolean>> ls = subscriptionListeners.get(event);
        if (ls == null) return;
        for (Consumer<Boolean> l : ls)
        {
            try
            {
                l.accept(subscribed);
            } catch (RuntimeException e)
            {
                TakxBridge.log.warn("[takx-reactive] subscription listener for {} failed", event, e);
            }
        }
    }

    /** A new page replaces the old one (JavaFX thread): new generation, subscriptions cleared. */
    void pageLoading()
    {
        page++;
        final Set<String> was = Set.copyOf(subscriptions);
        subscriptions.clear();
        for (String e : was)
        {
            subscriptionEpochs.merge(e, 1L, Long::sum);
            notifySubscription(e, false);
        }
    }

    // --- emitting (any thread; never waits)

    /**
     * {@code TakxBridge.emit}: JSON text from the plugin, passed on in canonical form ({@link Json#canonical}), so it
     * is strict JSON with the script-safe escapes whatever the caller wrote. Text that isn't one JSON value is logged
     * and dropped. {@code null} sends {@code null}.
     */
    void emitText(String event, String json)
    {
        final String text;
        if (json == null) text = null;
        else
        {
            try
            {
                text = Json.canonical(json);
            } catch (Json.ParseException e)
            {
                TakxBridge.log.warn("[takx-reactive] emit {}: not one JSON value ({}); dropped", event, e.getMessage());
                return;
            }
        }
        send(event, text, null);
    }

    /**
     * Sends JSON the bridge built with the codec ({@link Json#encode}, {@link Json.Obj}), so already canonical.
     * {@code deliverIf} (may be null) is asked on the JavaFX thread just before delivery.
     */
    void emitEncoded(String event, String json, BooleanSupplier deliverIf)
    {
        send(event, json, deliverIf);
    }

    /**
     * A discrete event ({@code mapClick}, {@code preferenceChanged}, ...): built and sent only while the page is
     * subscribed to it, and delivered only if, when it reaches the JavaFX thread, it is still the same page and the
     * same subscription (no page load, no unsubscribe or re-subscribe in between). The page generation and the
     * event's subscription epoch are read <b>before</b> the subscription check (review round 2 on PR #58), so a reload
     * racing the check can't hand the old page's event the new page's generation. {@code json} is built here, on the
     * calling thread, with the codec. Returns whether it was sent.
     */
    boolean emitIfSubscribed(String event, Supplier<String> json)
    {
        if (target == null || event == null) return false;
        final long forPage = page;
        final long forSubscription = subscriptionEpoch(event);
        final Runnable hook = duringSubscriptionCheckForTest;
        if (hook != null) hook.run();
        if (!isSubscribed(event)) return false;
        send(event, json.get(),
                () -> page == forPage && subscriptionEpoch(event) == forSubscription && isSubscribed(event));
        return true;
    }

    private long subscriptionEpoch(String event)
    {
        return subscriptionEpochs.getOrDefault(event, 0L);
    }

    /**
     * Runs {@code task} on the JavaFX thread later, without waiting. Before the panel exists there is no JavaFX-side
     * state to protect, so it runs at once. Any thread.
     */
    void postToFx(Runnable task)
    {
        final Target t = target;
        if (t == null) task.run();
        else t.postToFx(task);
    }

    private void send(String event, String json, BooleanSupplier deliverIf)
    {
        final Target t = target;
        if (t == null)
        {
            TakxBridge.log.debug("[takx-reactive] emit {} before the panel exists; dropped", event);
            return;
        }
        t.emit(event, json, deliverIf);
    }
}
