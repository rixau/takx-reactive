package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.javafx.HostRegistration;
import dev.atakreactive.takx.javafx.TakxJavaFx;
import javafx.application.Platform;

import javax.swing.SwingUtilities;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * The host event bus: named JSON events between pages, app plugins' Java code and the runtime, in this TAKX JVM
 * (#30, "Phase 3: the Java side"; spec/behavior/hostevents.md). One per runtime copy, like {@link ConsoleRouter}; plain
 * Java, no CDI.
 * <p>
 * <b>Routing through the JavaFX host</b> (#302, #304). Every plugin bundles its own runtime copy, so the routing table
 * that reaches every copy is the host's ({@link TakxJavaFx#subscribeHostEvent}): each subscriber of this copy is also
 * registered there, and a publish is handed to the host through the publisher's plugin claim
 * ({@code PluginClaim.publishHostEvent}), which stamps {@code from}. Validation, canonical JSON, rate limits and pause
 * queues stay in this copy. The host holds registrations weakly, so this copy keeps every open one in its own strong
 * map ({@code hostRegistrations}) until the subscriber is removed: a Java subscription whose handle the plugin forgot
 * keeps working, as it did in 0.2. Proof across copies: {@code RuntimeCopiesFxTest} (#305).
 * <p>
 * <b>Registry threading.</b> {@code topic -> copy-on-write set of subscribers}. Pages subscribe and unsubscribe on
 * the JavaFX thread, Java handles on any thread, a panel's {@code destroy()} runs on the EDT. Add and remove go
 * through {@code compute}/{@code computeIfPresent}, so a set that becomes empty leaves the map atomically and a
 * concurrent add can't be lost into a removed set. Fan-out iterates the set's snapshot, so it never throws
 * {@code ConcurrentModificationException}. No lock is held across {@code runLater}/{@code invokeLater}, and nothing
 * here ever waits: a page's delivery is queued to the JavaFX thread ({@link PanelHostEvents}), a Java listener's to
 * the EDT ({@link HostEvents}). A subscriber removed during a fan-out may still get that one event; the page's SDK has
 * already dropped its listener, and a closed Java subscription is skipped by its flag.
 */
final class HostEventBus
{
    /** A recipient of fan-out: a panel's page ({@link PanelHostEvents}) or a Java subscription. */
    interface Subscriber
    {
        /** Queues delivery of {@code envelope} and returns at once. On the publishing thread. */
        void deliver(HostEventEnvelope envelope);
    }

    /** Runs a task later without waiting: the EDT for Java listeners, a timer for the refusal log. */
    interface Queue
    {
        void later(Runnable task);
    }

    private static final HostEventBus INSTANCE = new HostEventBus(System::nanoTime, SwingUtilities::invokeLater,
            HostEventBus::fxInAboutASecond, true);

    private final Map<String, CopyOnWriteArraySet<Subscriber>> registry = new ConcurrentHashMap<>();
    /** True for the copy's bus ({@link #instance()}): routes through the JavaFX host. Unit tests' buses route locally. */
    private final boolean viaHost;
    /** This copy's strong hold on each open host registration, by topic and subscriber. Guarded by itself. */
    private final Map<HostKey, HostRegistration> hostRegistrations = new java.util.HashMap<>();
    /** Live panels per owner, for the leak check. */
    private final Map<String, Integer> livePanels = new ConcurrentHashMap<>();
    /** Open Java handles per plugin id. */
    private final Map<String, Set<HostEvents>> openHandles = new ConcurrentHashMap<>();
    final LongSupplier nanoClock;
    final Queue edt;
    /** Runs a task on the JavaFX thread about a second from now (the refusal log's summary). */
    final Queue fxLater;

    /** A bus that routes within itself, without the JavaFX host (unit tests of the per-copy rules). */
    HostEventBus(LongSupplier nanoClock, Queue edt, Queue fxLater)
    {
        this(nanoClock, edt, fxLater, false);
    }

    HostEventBus(LongSupplier nanoClock, Queue edt, Queue fxLater, boolean viaHost)
    {
        this.viaHost = viaHost;
        this.nanoClock = Objects.requireNonNull(nanoClock, "clock");
        this.edt = Objects.requireNonNull(edt, "edt");
        this.fxLater = Objects.requireNonNull(fxLater, "fxLater");
    }

    static HostEventBus instance()
    {
        return INSTANCE;
    }

    private static ScheduledThreadPoolExecutor timer; // created on the first refusal summary; its thread idles out

    private static synchronized void fxInAboutASecond(Runnable fxTask)
    {
        if (timer == null)
        {
            timer = new ScheduledThreadPoolExecutor(1, r -> {
                final Thread t = new Thread(r, "takx-reactive-host-events");
                t.setDaemon(true);
                return t;
            });
            timer.setKeepAliveTime(5, TimeUnit.SECONDS);
            timer.allowCoreThreadTimeOut(true);
        }
        timer.schedule(() -> Platform.runLater(fxTask), 1_100, TimeUnit.MILLISECONDS);
    }

    // --- registry (any thread)

    /** A subscriber's registration in the host's table: one per topic and subscriber. */
    private record HostKey(String topic, Subscriber subscriber)
    {
    }

    void add(String topic, Subscriber s)
    {
        if (!viaHost)
        {
            addLocal(topic, s);
            return;
        }
        // Under the lock, so a concurrent remove of the same subscriber can't leave an open host registration behind.
        // The host's table takes only its own lock and never calls back into this bus while holding it.
        synchronized (hostRegistrations)
        {
            addLocal(topic, s);
            final HostKey key = new HostKey(topic, s);
            if (!hostRegistrations.containsKey(key))
            {
                // What the host's table calls: rebuilds the envelope in this copy and queues it to the subscriber. A
                // lambda, not a class implementing the host's interface: this class must link (and show "JavaFX host
                // too old") on a host without that interface.
                hostRegistrations.put(key, TakxJavaFx.subscribeHostEvent(topic, (t, payload, from, panel, source) ->
                        s.deliver(new HostEventEnvelope(t, payload, from, panel, source))));
            }
        }
    }

    private void addLocal(String topic, Subscriber s)
    {
        registry.compute(topic, (k, set) -> {
            final CopyOnWriteArraySet<Subscriber> out = set != null ? set : new CopyOnWriteArraySet<>();
            out.add(s);
            return out;
        });
    }

    void remove(String topic, Subscriber s)
    {
        if (!viaHost)
        {
            removeLocal(topic, s);
            return;
        }
        final HostRegistration r;
        synchronized (hostRegistrations)
        {
            removeLocal(topic, s);
            r = hostRegistrations.remove(new HostKey(topic, s));
        }
        if (r != null) r.close();
    }

    private void removeLocal(String topic, Subscriber s)
    {
        registry.computeIfPresent(topic, (k, set) -> {
            set.remove(s);
            return set.isEmpty() ? null : set;
        });
    }

    /** Tests: the host registrations this copy holds open. */
    int hostRegistrations()
    {
        synchronized (hostRegistrations)
        {
            return hostRegistrations.size();
        }
    }

    /**
     * Queues delivery to every subscriber of the envelope's exact topic, in every runtime copy (through the JavaFX
     * host's table, as the publisher's plugin claim). Returns at once.
     */
    void fanOut(HostEventEnvelope envelope)
    {
        if (viaHost)
        {
            JavaFxHost.claim(envelope.from).publishHostEvent(envelope.topic, envelope.payload, envelope.panel,
                    envelope.source);
            return;
        }
        final Set<Subscriber> subs = registry.get(envelope.topic);
        if (subs == null) return;
        for (Subscriber s : subs) // the copy-on-write snapshot
        {
            try
            {
                s.deliver(envelope);
            } catch (RuntimeException e)
            {
                ReactiveRuntime.log.warn("[takx-reactive] host event {}: delivery to a subscriber failed", envelope.topic, e);
            }
        }
    }

    /** Tests and diagnostics: the topics with at least one subscriber. */
    Set<String> topics()
    {
        return Set.copyOf(registry.keySet());
    }

    /** Tests and diagnostics: how many subscribers {@code topic} has. */
    int subscribers(String topic)
    {
        final Set<Subscriber> s = registry.get(topic);
        return s == null ? 0 : s.size();
    }

    /**
     * {@link Json#canonical} of a publisher's payload text, or null if it isn't exactly one strict JSON value (or
     * has a number no double can hold).
     */
    static String canonicalOrNull(String text)
    {
        if (text == null) return null;
        try
        {
            return Json.canonical(text);
        } catch (IllegalArgumentException e) // ParseException, or a value encode refuses
        {
            return null;
        }
    }

    // --- Java handles

    /** A new handle bound to {@code pluginId} ({@link ReactiveRuntime#hostEvents}). */
    HostEvents handle(String pluginId)
    {
        if (!HostEventRules.usableId(pluginId))
        {
            throw new IllegalArgumentException("host events plugin id must match [a-z0-9._-]{1,64} and not be "
                    + HostEventRules.RESERVED_IDS + ": " + pluginId);
        }
        if (viaHost) JavaFxHost.claim(pluginId); // before the handle's first publish or subscription
        final HostEvents h = new HostEvents(this, pluginId);
        openHandles.computeIfAbsent(pluginId, k -> ConcurrentHashMap.newKeySet()).add(h);
        return h;
    }

    /** Java publish (any thread): the same topic, namespace, size and strict-parse rules as a page; unmetered. */
    void publish(HostEvents from, String topic, String json)
    {
        final String reason = HostEventRules.topicRefusal(from.pluginId(), topic);
        if (reason != null) throw new HostEventRefusedException(topic, reason);
        final String text = json == null ? "null" : json;
        if (HostEventRules.utf8Length(text, HostEventRules.MAX_PAYLOAD_BYTES) > HostEventRules.MAX_PAYLOAD_BYTES)
        {
            throw new HostEventRefusedException(topic, HostEventRules.SIZE);
        }
        final String canonical = canonicalOrNull(text);
        if (canonical == null) throw new HostEventRefusedException(topic, HostEventRules.PAYLOAD);
        if (HostEventRules.deliveredBytes(canonical) > HostEventRules.MAX_PAYLOAD_BYTES)
        {
            throw new HostEventRefusedException(topic, HostEventRules.SIZE);
        }
        fanOut(new HostEventEnvelope(topic, canonical, from.pluginId(), null, from));
    }

    /**
     * Removes and logs any registry entry of {@code pluginId}'s Java subscriptions whose subscription or handle is
     * closed: none should exist, so one means a race left it behind, holding the plugin's listener (and class loader)
     * across a stop/start. Returns how many. Any thread.
     */
    int sweepStale(String pluginId)
    {
        int n = 0;
        for (Map.Entry<String, CopyOnWriteArraySet<Subscriber>> e : registry.entrySet())
        {
            for (Subscriber s : e.getValue())
            {
                if (s instanceof HostEvents.Recipient r && r.pluginId().equals(pluginId) && r.stale())
                {
                    remove(e.getKey(), s);
                    n++;
                }
            }
        }
        if (n > 0)
        {
            ReactiveRuntime.log.warn("[takx-reactive] {}: {} closed host event subscription(s) were still registered "
                    + "after the plugin's last panel was destroyed (a leak); removed", pluginId, n);
        }
        return n;
    }

    void handleClosed(HostEvents h)
    {
        openHandles.computeIfPresent(h.pluginId(), (k, set) -> {
            set.remove(h);
            return set.isEmpty() ? null : set;
        });
    }

    /** Open handles for {@code pluginId} (tests and the leak check). */
    int openHandles(String pluginId)
    {
        final Set<HostEvents> s = openHandles.get(pluginId);
        return s == null ? 0 : s.size();
    }

    // --- panels

    void panelOpened(String owner)
    {
        livePanels.merge(owner, 1, Integer::sum);
    }

    /**
     * EDT, from {@code destroy()}. When that was the owner's last live panel, a {@link HostEvents} handle of the same
     * plugin id that is still open is logged as a leak (a plugin closes its handles in {@code stop()}). The handle
     * keeps working.
     */
    void panelClosed(String owner)
    {
        livePanels.computeIfPresent(owner, (k, n) -> n <= 1 ? null : n - 1);
        if (livePanels.containsKey(owner)) return;
        sweepStale(owner);
        final Set<HostEvents> open = openHandles.get(owner);
        if (open == null) return;
        for (HostEvents h : open)
        {
            if (h.markLeakReported())
            {
                ReactiveRuntime.log.warn("[takx-reactive] {}: a HostEvents handle is still open ({} subscription(s)) "
                        + "after the plugin's last panel was destroyed; close it in the plugin's stop()", owner,
                        h.subscriptionCount());
            }
        }
    }
}
