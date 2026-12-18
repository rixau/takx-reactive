package dev.atakreactive.takx.runtime;

import javafx.application.Platform;
import javafx.beans.Observable;
import javafx.concurrent.Worker;
import javafx.scene.web.WebEngine;
import netscape.javascript.JSObject;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * Puts the bridge object into a WebView's page after every load, and pushes events into it.
 * <ul>
 *   <li>The core bridge is optional (#188): without one the page has no {@code window._takx} at all, and everything
 *   else ({@code _takxPanel}, the custom bridges, {@code takxready}, the event channel) is the same.</li>
 *   <li>Never gives the page a Java object (#187): each bridge ({@code _takx}, {@code _takxPanel}, every custom bridge)
 *   is set as a frozen plain JS object built in the page ({@link BridgeSurface#script()}) whose functions are the
 *   bridge's {@link BridgeMethod} methods, each calling the bridge's {@link BridgeDispatch} held in a closure.</li>
 *   <li>Holds a strong Java reference to the bridge: WebKit only keeps a weak one to objects given to
 *   {@code setMember} (FINDINGS gotcha 5).</li>
 *   <li>Injects after the page's load event, which is after React's first render, so it then dispatches a
 *   {@code takxready} DOM event that the page's bridge code waits for (gotcha 6). Re-injects on every load.</li>
 *   <li>The plugin's custom bridges ({@link ReactivePanel.Builder#addBridge}) get the same treatment: strong
 *   references, set as {@code window.<name>} on every load, only into a page on the panel's origin, after
 *   {@code _takx}/{@code _takxPanel} and before {@code takxready}, each on its own so one failing can't stop the
 *   rest. They belong to this injector, so to this panel's WebView only (#10).</li>
 *   <li>{@link #emit} hops to the JavaFX thread with {@code Platform.runLater} and never waits (gotcha 8, and the
 *   threading rule in BHV-TX-04). It delivers on the runtime's own event channel, a {@code takx:<name>}
 *   {@code CustomEvent} on {@code window} ({@link #EVENT_PREFIX}, #185), open for a page from its injection on; no
 *   page code is needed for it.</li>
 *   <li>While the panel is paused, plugin and host events are queued, not dropped (#186): bounded by count and by
 *   bytes ({@link #DEFAULT_PAUSED_QUEUE_CAPACITY}, {@link #DEFAULT_PAUSED_QUEUE_MAX_BYTES}; on overflow the oldest is
 *   dropped and counted), host events under a budget of their own so neither evicts the other (#226), with "latest
 *   only" event names keeping one value each, and delivered in order when the panel resumes, after {@code dropDownVisible true}.
 *   The queue belongs to the page that held the bridge when the events were queued: a new injection (a page load)
 *   or {@link #release()} discards it.</li>
 *   <li>Async bridge calls ({@link BridgeMethod#async()}, #189) belong to the injector's {@link AsyncCalls}: their
 *   results come back through {@link #deliverResult}, reach only the page that made the call, and while paused wait in
 *   the same queue, in order with the events, outside its budgets (they are bounded by
 *   {@link BridgeMethod#ASYNC_PENDING_PER_PAGE} instead: an evicted result would leave a promise unsettled). A new
 *   injection and {@link #release()} cancel the calls still pending.</li>
 * </ul>
 */
final class BridgeInjector
{
    /** The global the bridge object is exposed as (#1). */
    static final String BRIDGE_GLOBAL = "_takx";
    /** The global holding the runtime's own panel object ({@link PanelInfo}), injected next to the bridge. */
    static final String PANEL_GLOBAL = "_takxPanel";
    /** DOM event dispatched on {@code window} after each injection. */
    static final String READY_EVENT = "takxready";
    /**
     * The runtime's event channel (#185): every Java -> JS event is a DOM {@code CustomEvent} on {@code window} whose
     * type is this prefix plus the event name and whose {@code detail} is the data, so {@code emit("sign-in", ...)}
     * dispatches {@code takx:sign-in}. Nothing in the page has to define it: a page can listen from its first script,
     * before any injection, and the SDK listens on it too. The runtime opens the channel for a page on each injection
     * (before {@code takxready}) and delivers only to a page that holds the bridge.
     */
    static final String EVENT_PREFIX = "takx:";
    /**
     * The 0.1 event global (#9, #146): if the page defines {@code window.__atakBridge.emit} itself, it still gets each
     * event, once, after the channel's dispatch. Nothing requires it. Reserved for custom bridges all the same.
     */
    static final String EVENT_GLOBAL = "__atakBridge";
    /**
     * A {@code window.__atakBridge} carrying this property set to {@code true} is a shim that itself re-dispatches on
     * the channel (the SDK's): the runtime skips it, so a listener never gets an event twice.
     */
    static final String SHIM_MARKER = "_takxShim";
    /**
     * Set on {@code window} to the delivered event's name only while the runtime calls a page's own
     * {@code __atakBridge.emit}, so a channel shim reached through it (a page or library that wrapped the SDK's shim and
     * forwards to it) can tell a call for that same event is the runtime's and not dispatch it on the channel a second
     * time (#185). A call for any other event (a wrapper that maps {@code a} to {@code b}) still goes through (#221).
     */
    static final String DELIVERING_FLAG = "__takxDelivering";
    /**
     * How many events a paused panel queues by default (#186), not counting "latest only" events (one slot per name).
     * On overflow the oldest queued event is dropped and counted in {@link #droppedWhilePaused()}.
     */
    static final int DEFAULT_PAUSED_QUEUE_CAPACITY = 256;
    /** The largest capacity a panel may set ({@code ReactivePanel.Builder.pausedQueueCapacity}). */
    static final int MAX_PAUSED_QUEUE_CAPACITY = 10_000;
    /**
     * How many bytes of the plugin's own events a paused panel queues by default (#226): the UTF-8 size of each queued
     * event's delivery script (its name and JSON as escaped JS string literals, typically 1.2–1.5 times the raw JSON, and about 300 bytes of
     * wrapper). On overflow the oldest are dropped
     * and counted, as for the count. "Latest only" events don't count toward it.
     */
    static final long DEFAULT_PAUSED_QUEUE_MAX_BYTES = 8L << 20;
    /** The smallest and largest byte caps a panel may set ({@code ReactivePanel.Builder.pausedQueueMaxBytes}). */
    static final long MIN_PAUSED_QUEUE_MAX_BYTES = 1L << 10;
    static final long MAX_PAUSED_QUEUE_MAX_BYTES = 64L << 20;
    /**
     * Host events (the host event bus) queue under their own budget while paused, apart from the plugin's events
     * (#226): by default this many events ...
     */
    static final int DEFAULT_PAUSED_HOST_EVENT_CAPACITY = 128;
    /** ... and this many bytes (each envelope's script is at most about 128 KiB, {@link HostEventRules}). */
    static final long DEFAULT_PAUSED_HOST_EVENT_MAX_BYTES = 2L << 20;

    private final String owner;
    private volatile Object bridge; // strong reference on purpose (gotcha 5); dropped by release(); null: no core (#188)
    /** Whether the panel has a core bridge ({@code window._takx}); without one the page gets no {@code _takx} (#188). */
    private final boolean hasCore;
    private volatile Map<String, Object> custom; // name -> custom bridge; strong references (gotcha 5); release() empties
    // The dispatchers the page's objects call (#187); strong references, as the page holds them weakly (gotcha 5).
    private volatile BridgeDispatch coreDispatch;
    private volatile Map<String, BridgeDispatch> customDispatch;
    private volatile BridgeDispatch panelDispatch;
    /**
     * The anchor {@link #holdsBridge(WebEngine)} asks the page about: the object the last injection set as
     * {@link #anchorGlobal}, {@code window._takx}, or {@code window._takxPanel} for a panel without a core bridge
     * (#188). FX thread.
     */
    private volatile JSObject pageAnchor;
    /** The global {@link #pageAnchor} was set as, or null before an injection. FX thread. */
    private volatile String anchorGlobal;
    private final AtomicInteger injections = new AtomicInteger();
    /**
     * The page async calls belong to (#189): set to the coming injection's number at the start of each injection,
     * before any page object is installed, so a call the page makes during the injection (a setter on its bridge's
     * name, a takxready handler) belongs to the new page and its result is delivered. {@link #injections} counts only
     * finished injections. FX thread writes.
     */
    private final AtomicInteger asyncPage = new AtomicInteger();
    /** True while {@link #inject} runs, from {@link #asyncPage}'s update on. FX thread. */
    private boolean injecting;
    private final AtomicLong dropped = new AtomicLong(); // overflow drops of the paused queue only (#186)
    /** Set once an event was dropped because no page held the channel; that is logged once per panel (#185). */
    private final java.util.concurrent.atomic.AtomicBoolean noChannelLogged = new java.util.concurrent.atomic.AtomicBoolean();
    private boolean paused; // guarded by this: the last state setPaused was given (EDT)
    private boolean pausedOnFx; // FX thread: the gate gated sends see; set in order with them by setPaused's task
    private boolean overflowLogged; // FX thread: a plugin-event overflow was logged during the current pause
    private boolean hostOverflowLogged; // FX thread: a host-event overflow was logged during the current pause (#226)
    private final PausedQueue queue = new PausedQueue();
    /** The panel's async bridge calls (#189). */
    private final AsyncCalls asyncCalls;
    private volatile boolean visibleOnFx; // written only on the FX thread, by emitVisibility's task
    private volatile Object panelInfo; // runtime-owned, injected as window._takxPanel; strong reference (gotcha 5)
    private volatile WebEngine engine; // set and used on the FX thread
    private volatile String injectedLocation; // location of the page currently holding the bridge, or null
    private NavigationPolicy policy; // FX thread
    private volatile boolean detached;
    /** The panel's page zoom (#155): the theme's font size is sent in CSS px, its Swing px divided by this. */
    private volatile double zoom = 1;
    private volatile Runnable pageLoadingHook;

    BridgeInjector(String owner, Object bridge)
    {
        this(owner, bridge, Map.of());
    }

    /**
     * @param bridge the core bridge, set as {@code window._takx}, or null for none (#188)
     * @param custom the panel's custom bridges by JS name, already validated ({@link BridgeNames})
     */
    BridgeInjector(String owner, Object bridge, Map<String, Object> custom)
    {
        this.owner = owner;
        this.bridge = bridge;
        this.hasCore = bridge != null;
        this.asyncCalls = new AsyncCalls(owner, asyncPage::get, this::deliverResult);
        this.custom = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(Objects.requireNonNull(custom, "custom")));
        for (String name : this.custom.keySet())
        {
            // Checked again here: the injector is the last place before setMember.
            final String problem = BridgeNames.problem(name);
            if (problem != null) throw new IllegalArgumentException("invalid bridge name \"" + name + "\": " + problem);
        }
        // What the page can call (#187), checked now so a bad mark fails the build of the panel, not a page load.
        if (bridge != null)
        {
            this.coreDispatch = new BridgeDispatch(owner, BRIDGE_GLOBAL, bridge);
            coreDispatch.setAsync(asyncCalls);
            warnIfEmpty(coreDispatch);
        }
        final Map<String, BridgeDispatch> d = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Object> e : this.custom.entrySet())
        {
            final BridgeDispatch cd = new BridgeDispatch(owner, e.getKey(), e.getValue());
            cd.setAsync(asyncCalls);
            warnIfEmpty(cd);
            d.put(e.getKey(), cd);
        }
        this.customDispatch = java.util.Collections.unmodifiableMap(d);
    }

    /** The likely 0.1 plugin mistake (#187): a bridge without one {@link BridgeMethod}; its page object is empty. */
    private void warnIfEmpty(BridgeDispatch d)
    {
        if (!d.surface().isEmpty()) return;
        ReactiveRuntime.log.warn("[takx-reactive] {}: bridge window.{} ({}) has no @BridgeMethod methods, so its page "
                + "object is empty. Since 0.2 the page can call only methods marked @BridgeMethod "
                + "(dev.atakreactive.takx.runtime.BridgeMethod); mark each method the page calls (#187)", owner,
                d.name(), d.target().getClass().getName());
    }

    /**
     * FX thread. Injects after every successful load of {@code eng}, but only into a page on {@code policy}'s origin
     * (never into a foreign document, even if one got loaded).
     */
    void attach(WebEngine eng, NavigationPolicy policy)
    {
        requireFx();
        this.engine = eng;
        this.policy = Objects.requireNonNull(policy, "policy");
        // destroy() can run on the EDT while the WebView is being created: once released, never hold the engine
        // (WebEngine.view keeps the WebView reachable). release() sets detached before clearing engine, so either
        // order of the two threads ends with engine == null.
        if (detached)
        {
            this.engine = null;
            return;
        }
        // Whether the page still holds the bridge is asked of the page itself: is window._takx (window._takxPanel
        // without a core bridge, #188) still the object this injector set (JSObject.equals compares the JS object,
        // #187)? Not load state, not location,
        // not DOM wrapper identity:
        // - after SUCCEEDED, a large module bundle that finishes late makes the worker go SCHEDULED -> RUNNING ->
        //   CANCELLED -> READY for the same page (seen in TAKX), and JavaFX may publish the document only then;
        // - a hash or history.pushState route change moves the location but keeps the page (and the bridge);
        // - a new document has neither global until the next injection.
        // Never ask WebKit for the DOM (#181): no getDocument(), and on documentProperty an InvalidationListener, which
        // is told of a new document without computing it (a ChangeListener would call getDocument() on every load).
        // WebKit's DOM classes implement org.w3c.dom.xpath (the JDK module jdk.xml.dom), which TAKX's plugin modules
        // can't see: there getDocument() prints a NoClassDefFoundError and returns null (on the page blanked at TAKX's
        // exit, the "Exception in thread "JavaFX Application Thread"" on stderr), and in a plain JVM without that
        // module it can crash the JVM.
        eng.locationProperty().addListener((obs, old, location) -> recheck(eng, location));
        eng.documentProperty().addListener((Observable obs) -> recheck(eng, eng.getLocation()));
        // The theme tokens as a user style sheet before the first load, so the page's first paint already has them
        // (#52); the injection then also sets them on <html> with the dark/light class (applyThemeNow).
        final ThemeTokens.Snapshot theme = ThemeWatcher.current();
        if (theme != null) setUserStyleSheet(eng, theme.atZoom(zoom));
        eng.getLoadWorker().stateProperty().addListener((obs, old, state) -> {
            if (state == Worker.State.SUCCEEDED)
            {
                inject(eng);
            } else if (state == Worker.State.FAILED)
            {
                final Throwable ex = eng.getLoadWorker().getException();
                ReactiveRuntime.log.warn("[takx-reactive] {}: page load failed ({}): {}", owner,
                        NavigationLock.forLogWithoutQuery(eng.getLocation()), ex == null ? "no detail" : SessionToken.redact(ex.toString()));
            }
        });
    }

    /** FX thread: keeps {@link #injectedLocation} in step with the page that holds the bridge, if any. */
    private void recheck(WebEngine eng, String location)
    {
        if (injectedLocation == null && injections.get() == 0) return;
        injectedLocation = !detached && holdsBridge(eng) && location != null
                && policy.allows(NavigationPolicy.Action.NAVIGATE, location) ? location : null;
    }

    /**
     * FX thread: true if the engine's current page still has the anchor this injector set: its core bridge object as
     * window._takx, or, for a panel without a core bridge, its panel object as window._takxPanel (#188). False before
     * the first injection, after {@link #release()}, and for an injector with neither (never the case in a panel).
     */
    private boolean holdsBridge(WebEngine eng)
    {
        try
        {
            // Not eng.getDocument() != null first: see the constructor (#181). Without a page, the global is undefined.
            final JSObject p = pageAnchor;
            final String global = anchorGlobal;
            return !detached && p != null && global != null && p.equals(eng.executeScript("window." + global));
        } catch (RuntimeException e)
        {
            return false;
        }
    }

    private void inject(WebEngine eng)
    {
        try
        {
            injectPage(eng);
        } finally
        {
            injecting = false;
        }
    }

    private void injectPage(WebEngine eng)
    {
        final Object b = bridge;
        if (detached) return;
        final String location = eng.getLocation();
        if (location == null || location.isEmpty() || location.startsWith("about:")) return; // blanked by dispose
        final java.util.function.Predicate<String> route = routePage;
        if (route != null && route.test(location))
        {
            // A plugin route's response as the page (#227): whatever the plugin fetched never gets the bridges. The
            // navigation lock refuses this navigation; this holds even if it got through anyway.
            routePagesRefused.incrementAndGet();
            ReactiveRuntime.log.error("[takx-reactive] {}: not injecting the bridge into {}: a plugin route is never "
                    + "a bridged page", owner, NavigationLock.forLogWithoutQuery(location));
            return;
        }
        if (!policy.allows(NavigationPolicy.Action.NAVIGATE, location))
        {
            final java.util.function.Predicate<String> expected = runtimePage;
            if (expected != null && expected.test(location)) return; // the runtime's own page (dev waiting page, #77)
            ReactiveRuntime.log.error("[takx-reactive] {}: not injecting the bridge into {}: not the panel's origin {}",
                    owner, NavigationLock.forLogWithoutQuery(location), policy.origin());
            return;
        }
        asyncCalls.pageChanged(); // the previous page's async calls can only be dropped now (#189)
        asyncPage.set(injections.get() + 1); // calls from here on belong to the page being injected (#189)
        injecting = true;
        // Events queued for the previous page never reach this one (#186). Cleared before any page object exists, so an
        // async result of a call made during this injection, queued while paused, isn't lost with them (#189).
        queue.clear();
        final Runnable hook = pageLoadingHook;
        if (hook != null)
        {
            try
            {
                hook.run(); // the runtime's own per-page state (the host event bus's subscriptions), first
            } catch (RuntimeException e)
            {
                ReactiveRuntime.log.warn("[takx-reactive] {}: runtime pageLoading failed", owner, e);
            }
        }
        if (b instanceof PanelBridge pb)
        {
            try
            {
                pb.pageLoading(location); // the new page subscribes again; drop the old page's subscriptions
            } catch (RuntimeException e)
            {
                ReactiveRuntime.log.warn("[takx-reactive] {}: bridge pageLoading failed", owner, e);
            }
        }
        final JSObject window = (JSObject) eng.executeScript("window");
        final BridgeDispatch core = coreDispatch;
        if (detached || (hasCore && core == null)) return; // released meanwhile
        // The runtime's own globals first: nothing a custom bridge or the page does can keep them out.
        JSObject anchor = null;
        String anchorName = null;
        if (core != null)
        {
            anchor = pageObject(eng, core);
            anchorName = BRIDGE_GLOBAL;
            window.setMember(BRIDGE_GLOBAL, anchor);
        }
        // Without a core bridge the page has no window._takx at all (#188): not an empty object, nothing.
        final BridgeDispatch info = panelDispatch;
        if (info != null)
        {
            final JSObject panelObject = pageObject(eng, info);
            window.setMember(PANEL_GLOBAL, panelObject);
            if (anchor == null)
            {
                anchor = panelObject;
                anchorName = PANEL_GLOBAL;
            }
        }
        pageAnchor = anchor;
        anchorGlobal = anchorName;
        final Map<String, Object> extras = custom;
        final Map<String, BridgeDispatch> dispatchers = customDispatch;
        for (String name : extras.keySet())
        {
            injectCustom(eng, window, name, dispatchers.get(name));
        }
        injectedLocation = location; // opens the event channel to this page (#185), before takxready
        applyThemeNow(eng); // before takxready, so the page's ready handler sees the tokens
        if (injections.get() == 0) logExposed(core, dispatchers.values());
        final int n = injections.incrementAndGet();
        eng.executeScript("window.dispatchEvent(new Event('" + READY_EVENT + "'))");
        ReactiveRuntime.log.info("[takx-reactive] {}: bridge injected as window.{}{} and {} dispatched (load #{}, {})",
                owner, core != null ? BRIDGE_GLOBAL : PANEL_GLOBAL + " (no core bridge, no window." + BRIDGE_GLOBAL + ")",
                extras.isEmpty() ? "" : ", custom bridges " + extras.keySet(), READY_EVENT, n,
                NavigationLock.forLogWithoutQuery(location));
    }

    /**
     * FX thread. The page's object for {@code d} (#187): runs {@link BridgeSurface#script()} in the page and hands it
     * the dispatcher through {@code JSObject.call} on the holder's own {@code go}, so no page code sees the dispatcher.
     */
    private static JSObject pageObject(WebEngine eng, BridgeDispatch d)
    {
        final JSObject holder = (JSObject) eng.executeScript(d.surface().script());
        return (JSObject) holder.call("go", d, d.name()); // the bridge's name tags its async results (#189)
    }

    /** FX thread, once per panel at its first injection (#151, #187): every bridge and the methods its page can call. */
    private void logExposed(BridgeDispatch core, java.util.Collection<BridgeDispatch> customs)
    {
        final StringBuilder b = new StringBuilder();
        if (core != null) b.append("window.").append(core.name()).append(' ').append(core.surface().names());
        for (BridgeDispatch d : customs)
        {
            if (b.length() > 0) b.append("; ");
            b.append("window.").append(d.name()).append(' ').append(d.surface().names());
        }
        if (core == null)
        {
            if (b.length() == 0) b.append("no bridge");
            b.append(" (no window.").append(BRIDGE_GLOBAL).append(": the panel has no core bridge, #188)");
        }
        ReactiveRuntime.log.info("[takx-reactive] {}: the page can call {}", owner, b);
    }

    /**
     * FX thread. Sets one custom bridge, on its own: a failure (the page made {@code window.<name>} a throwing
     * setter, or a read-only property) is logged and skipped, and never stops the other bridges, {@code _takx} or
     * {@code takxready}.
     */
    private void injectCustom(WebEngine eng, JSObject window, String name, BridgeDispatch d)
    {
        try
        {
            final JSObject obj = pageObject(eng, d);
            window.setMember(name, obj);
            // A read-only property of the page (one BridgeNames doesn't know) ignores the set: say so, loudly.
            if (!obj.equals(window.getMember(name)))
            {
                ReactiveRuntime.log.error("[takx-reactive] {}: custom bridge window.{} could not be set: the page "
                        + "already has a read-only window.{}; rename the bridge", owner, name, name);
            }
        } catch (RuntimeException e)
        {
            ReactiveRuntime.log.error("[takx-reactive] {}: custom bridge window.{} could not be set ({}); the page "
                    + "has no window.{}, everything else was injected. Rename the bridge or fix the page's "
                    + "window.{}", owner, name, e.toString(), name, name);
        }
    }

    /**
     * Pushes an event to the page on the runtime's channel ({@link #emitScript}). Any thread; returns at once.
     * Dropped if no page currently holds the bridge (before the first injection, or between loads; the first such
     * drop is logged, once per panel). Queued if the panel is paused when the event reaches the JavaFX thread, and
     * delivered when it resumes (#186).
     *
     * @param event event name
     * @param json  the event's data as a JSON value; null sends {@code null}
     */
    void emit(String event, String json)
    {
        refuseReserved(event);
        send(event, json, true, null, null, true, false);
    }

    /**
     * {@link #emit(String, String)}, delivered only if {@code deliverIf} is still true when the event reaches the
     * JavaFX thread (checked there, just before the script runs; for an event queued while paused, when the queue is
     * delivered). The bridge uses it so a stream stopped or reset by the page drops events already on their way (spec
     * BHV-TX-06, BHV-CO-04).
     */
    void emit(String event, String json, BooleanSupplier deliverIf)
    {
        refuseReserved(event);
        send(event, json, true, null, deliverIf, true, false);
    }

    /**
     * The host event bus's delivery (#30, Phase 3 step 2): {@code envelope} on
     * {@link HostEventRules#CHANNEL}, pause-gated like every event (queued while paused, #186, under a budget of its
     * own, apart from the plugin's events, #226), queued with {@code runLater} (FIFO, never re-entrant), and
     * delivered only if {@code stillWanted} holds on the JavaFX thread when it is delivered. The only way to that name:
     * {@link #emit} refuses names starting with {@code __takx}.
     */
    void emitHostEvent(String envelope, BooleanSupplier stillWanted)
    {
        send(HostEventRules.CHANNEL, Objects.requireNonNull(envelope, "envelope"), true, null,
                Objects.requireNonNull(stillWanted, "stillWanted"), false, true);
    }

    /** Names starting with {@code __takx} are the runtime's own channels (#10, #30): no plugin may send on them. */
    static void refuseReserved(String event)
    {
        if (event != null && event.startsWith(HostEventRules.RESERVED_EVENT_PREFIX))
        {
            throw new IllegalArgumentException("event names starting with " + HostEventRules.RESERVED_EVENT_PREFIX
                    + " are reserved for the runtime: " + event);
        }
    }

    /**
     * Sends the panel's visibility ({@code event} with {@code true}/{@code false}), delivered while paused too. The
     * same FX task records the value {@link #visibleOnFx()} returns, so what the page reads from
     * {@code window._takxPanel} always matches the last visibility event delivered to it. Any thread.
     */
    void emitVisibility(String event, boolean visible)
    {
        // Not logged when no page holds the channel: a panel shown before its first load always sends one, and the
        // page reads the visibility from window._takxPanel when it starts.
        send(event, String.valueOf(visible), false, () -> visibleOnFx = visible, null, false, false);
    }

    /** The visibility of the last {@link #emitVisibility} the FX thread processed (false before any). FX thread. */
    boolean visibleOnFx()
    {
        return visibleOnFx;
    }

    /**
     * @param logNoChannel the plugin's own events: if no page holds the channel when this reaches the JavaFX thread,
     *                     say so in the log, once per panel (#146: a dropped event used to leave no trace). Not for the
     *                     same-origin navigation window (#195), where the outgoing page still holds the bridge and gets
     *                     the event.
     * @param host         a host event bus delivery: queued under the host events' budget while paused (#226)
     */
    private void send(String event, String json, boolean gated, Runnable onFxFirst, BooleanSupplier deliverIf,
                      boolean logNoChannel, boolean host)
    {
        final String script = emitScript(event, json); // every Java -> JS send, visibility included
        Platform.runLater(() -> {
            if (onFxFirst != null) onFxFirst.run();
            if (detached) return;
            final WebEngine eng = engine;
            if (eng == null || injectedLocation == null)
            {
                if (logNoChannel && noChannelLogged.compareAndSet(false, true))
                {
                    ReactiveRuntime.log.info("[takx-reactive] {}: event \"{}\" dropped: no page holds the event channel "
                            + "yet (emitted before the page's first injection, or between page loads; takxready marks "
                            + "the channel open). Logged once per panel.", owner, event);
                }
                return;
            }
            if (gated && pausedOnFx)
            {
                enqueue(event, script, deliverIf, host);
                return;
            }
            deliver(eng, event, script, deliverIf);
        });
    }

    /** FX thread: runs one event's script, if {@code deliverIf} (null: always) still holds. */
    private void deliver(WebEngine eng, String event, String script, BooleanSupplier deliverIf)
    {
        if (deliverIf != null && !deliverIf.getAsBoolean()) return;
        try
        {
            eng.executeScript(script);
        } catch (RuntimeException e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] {}: emit {} failed", owner, event, e);
        }
    }

    /**
     * An async call's outcome (#189; {@link AsyncCalls}). Any thread; returns at once. On the JavaFX thread, in order
     * with the events sent before it: {@code result} runs if the page of injection {@code page} still holds the bridge
     * and the panel isn't paused; is queued with the events if it is paused (outside the budgets, never evicted), and
     * runs on resume if that page is still there; otherwise it is discarded.
     */
    void deliverResult(int page, AsyncCalls.Result result)
    {
        Objects.requireNonNull(result, "result");
        Platform.runLater(() -> {
            // Only into the page that made the call, while it still holds the bridge (injectedLocation, re-checked on
            // every document change) or is being injected (a call made during the injection, review round 1). Once
            // the WebView shows another document (a same-origin page still loading, a failed load, the dev waiting
            // page) the result is discarded, never run there; the page that held the promise is gone.
            if (!resultDeliverable(page))
            {
                ReactiveRuntime.log.debug("[takx-reactive] {}: an async result for page {} is dropped: the page is gone "
                        + "(now page {}{}{})", owner, page, asyncPage.get(), detached ? ", panel destroyed" : "",
                        injectedLocation == null ? ", no page holds the bridge" : "");
                result.discard();
                return;
            }
            if (pausedOnFx)
            {
                queue.add(new Queued(null, null, null, page, false, 0, result));
                return;
            }
            settle(engine, result);
        });
    }

    /** FX thread: whether an async result for page {@code page} may run in the engine's document now (#189). */
    private boolean resultDeliverable(int page)
    {
        return !detached && engine != null && asyncPage.get() == page && (injecting || injectedLocation != null);
    }

    /** FX thread: runs an async result's script, unless the call was cancelled meanwhile. */
    private void settle(WebEngine eng, AsyncCalls.Result result)
    {
        if (!result.claim()) return;
        try
        {
            eng.executeScript(result.script());
        } catch (RuntimeException e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] {}: delivering an async bridge result failed", owner, e);
        }
    }

    /** FX thread: the panel is paused; keep the event for its resume (#186), under its budget (#226). */
    private void enqueue(String event, String script, BooleanSupplier deliverIf, boolean host)
    {
        final int overflow = queue.add(new Queued(event, script, deliverIf, injections.get(), host));
        if (overflow == 0) return;
        dropped.addAndGet(overflow);
        if (host ? !hostOverflowLogged : !overflowLogged)
        {
            if (host) hostOverflowLogged = true;
            else overflowLogged = true;
            ReactiveRuntime.log.info("[takx-reactive] {}: the paused panel's queue for {} is full ({}); the oldest "
                    + "are dropped until it resumes (eventsDroppedWhilePaused counts them). Logged once per pause.",
                    owner, host ? "host events" : "its own events", queue.limits(host));
        }
    }

    /**
     * FX thread, on resume: delivers the queued events in order, each only if the page they were queued for still
     * holds the bridge (same injection) and its {@code deliverIf} still holds. Runs after the {@code dropDownVisible
     * true} that {@code ReactivePanel} sends just before {@link #setPaused setPaused(false)}.
     */
    private void flush()
    {
        final java.util.List<Queued> items = queue.drain();
        if (items.isEmpty()) return;
        final WebEngine eng = engine;
        final int page = injections.get();
        int discarded = 0;
        for (Queued q : items)
        {
            if (q.result() != null) // an async result (#189): same rule as deliverResult
            {
                if (!resultDeliverable(q.page())) q.result().discard();
                else settle(eng, q.result());
                continue;
            }
            if (detached || eng == null || injectedLocation == null || q.page() != page)
            {
                discarded++;
                continue;
            }
            deliver(eng, q.event(), q.script(), q.deliverIf());
        }
        if (discarded > 0)
        {
            ReactiveRuntime.log.debug("[takx-reactive] {}: {} queued events discarded on resume: the page they were "
                    + "queued for is gone", owner, discarded);
        }
    }

    /**
     * Pushes {@code theme} to the page ({@link ThemeWatcher}, after a look and feel change). Any thread; returns at
     * once. Applied on the JavaFX thread if a page on the panel's origin holds the bridge then; not pause-gated, so a
     * hidden panel shows the right colours when it comes back.
     */
    void applyTheme(ThemeTokens.Snapshot theme)
    {
        final ThemeTokens.Snapshot t = Objects.requireNonNull(theme, "theme").atZoom(zoom);
        final String script = t.script();
        Platform.runLater(() -> {
            final WebEngine eng = engine;
            if (eng == null || detached) return;
            setUserStyleSheet(eng, t);
            if (injectedLocation != null) runThemeScript(eng, script);
        });
    }

    private void setUserStyleSheet(WebEngine eng, ThemeTokens.Snapshot theme)
    {
        try
        {
            eng.setUserStyleSheetLocation(theme.styleSheetUrl());
        } catch (RuntimeException e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] {}: setting the theme style sheet failed", owner, e);
        }
    }

    /** FX thread: applies the current theme to the engine's document, if it is on the panel's origin. */
    private void applyThemeNow(WebEngine eng)
    {
        final ThemeTokens.Snapshot theme = ThemeWatcher.current();
        if (theme == null || detached || policy == null) return;
        final String location = eng.getLocation();
        if (location == null || location.isEmpty() || location.startsWith("about:")
                || !policy.allows(NavigationPolicy.Action.NAVIGATE, location)) return;
        runThemeScript(eng, theme.atZoom(zoom).script());
    }

    /**
     * The panel's page zoom changed (#155; EDT, ReactivePanel): from now on the theme's font size is in CSS px at
     * {@code z}, and the current theme is re-sent to the page. Returns at once.
     */
    void setZoom(double z)
    {
        if (z == zoom) return;
        zoom = z;
        final ThemeTokens.Snapshot theme = ThemeWatcher.current();
        if (theme != null) applyTheme(theme);
    }

    private void runThemeScript(WebEngine eng, String script)
    {
        try
        {
            eng.executeScript(script);
        } catch (RuntimeException e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] {}: applying the theme failed", owner, e);
        }
    }

    /** Runs on the JavaFX thread before every injection, before the bridge's {@code pageLoading}. */
    /** Pages of the runtime itself that never get the bridge, without an error in the log (#77). */
    private volatile java.util.function.Predicate<String> runtimePage;

    /** URLs a plugin route answers (#227): never injected into. */
    private volatile java.util.function.Predicate<String> routePage;
    private final java.util.concurrent.atomic.AtomicLong routePagesRefused = new java.util.concurrent.atomic.AtomicLong();

    /** Plugin routes (#227): a document at a URL {@code isRoute} accepts never gets the bridges. */
    void setRoutePage(java.util.function.Predicate<String> isRoute)
    {
        this.routePage = isRoute;
    }

    /** Loads of a route document that the injector refused (tests). Any thread. */
    long routePagesRefused()
    {
        return routePagesRefused.get();
    }

    /** Dev builds (#77): the dev-server waiting page is expected to be bridge-less; don't log it as an error. */
    void setRuntimePage(java.util.function.Predicate<String> isRuntimePage)
    {
        this.runtimePage = isRuntimePage;
    }

    void setPageLoadingHook(Runnable hook)
    {
        this.pageLoadingHook = hook;
    }

    /** The runtime's panel object to inject as {@code window._takxPanel} with every bridge injection. */
    void setPanelInfo(Object info)
    {
        this.panelInfo = info;
        final BridgeDispatch d = info == null ? null : new BridgeDispatch(owner, PANEL_GLOBAL, info);
        if (d != null) d.setAsync(asyncCalls);
        this.panelDispatch = d;
    }

    /** The panel's async bridge calls (#189). */
    AsyncCalls asyncCalls()
    {
        return asyncCalls;
    }

    /**
     * Every page call to this panel's bridges goes through {@code i} (#187's single entry point; #189, #190 and tests).
     * Any thread.
     */
    void setInterceptor(BridgeDispatch.Interceptor i)
    {
        final BridgeDispatch core = coreDispatch;
        if (core != null) core.setInterceptor(i);
        final BridgeDispatch info = panelDispatch;
        if (info != null) info.setInterceptor(i);
        for (BridgeDispatch d : customDispatch.values()) d.setInterceptor(i);
    }

    /** Tests (#190): every bridge of this panel is timed by {@code w} instead of the runtime's watchdog. Any thread. */
    void setWatchdog(SlowCallWatchdog w)
    {
        final BridgeDispatch core = coreDispatch;
        if (core != null) core.setWatchdog(w);
        final BridgeDispatch info = panelDispatch;
        if (info != null) info.setWatchdog(w);
        for (BridgeDispatch d : customDispatch.values()) d.setWatchdog(w);
    }

    /** True while this injector references a WebEngine (and so its WebView). Any thread. */
    boolean holdsEngine()
    {
        return engine != null;
    }

    /**
     * Pauses or resumes event delivery. Any thread (the EDT in practice); returns at once. The change reaches the
     * JavaFX thread in order with the events sent before it: events that get there while paused are queued (#186), and
     * a resume delivers the queue there, in order, before any event sent after it. Repeats of the current state do
     * nothing.
     */
    void setPaused(boolean nowPaused)
    {
        synchronized (this)
        {
            if (paused == nowPaused) return;
            paused = nowPaused;
            Platform.runLater(() -> {
                pausedOnFx = nowPaused;
                if (nowPaused)
                {
                    overflowLogged = false;
                    hostOverflowLogged = false;
                }
                else flush();
            });
        }
    }

    /**
     * Sets the paused queue's capacity (events, not counting "latest only" ones) and the event names that keep only
     * their latest value while paused (#186). Before any event is sent (the panel's constructor). Any thread.
     */
    void setPausedQueue(int capacity, java.util.Set<String> latestOnly)
    {
        if (capacity < 0 || capacity > MAX_PAUSED_QUEUE_CAPACITY)
        {
            throw new IllegalArgumentException("paused queue capacity must be 0.." + MAX_PAUSED_QUEUE_CAPACITY + ": "
                    + capacity);
        }
        queue.configure(capacity, java.util.Set.copyOf(latestOnly));
    }

    /**
     * Sets the byte cap of the plugin's queued events, and the host events' own count and byte caps (#226). Before any
     * event is sent (the panel's constructor). Any thread.
     */
    void setPausedQueueBytes(long maxBytes, int hostCapacity, long hostMaxBytes)
    {
        requireBytes("paused queue max bytes", maxBytes);
        requireBytes("paused host event max bytes", hostMaxBytes);
        if (hostCapacity < 0 || hostCapacity > MAX_PAUSED_QUEUE_CAPACITY)
        {
            throw new IllegalArgumentException("paused host event capacity must be 0.." + MAX_PAUSED_QUEUE_CAPACITY
                    + ": " + hostCapacity);
        }
        queue.configureBytes(maxBytes, hostCapacity, hostMaxBytes);
    }

    static void requireBytes(String what, long bytes)
    {
        if (bytes < MIN_PAUSED_QUEUE_MAX_BYTES || bytes > MAX_PAUSED_QUEUE_MAX_BYTES)
        {
            throw new IllegalArgumentException(what + " must be " + MIN_PAUSED_QUEUE_MAX_BYTES + ".."
                    + MAX_PAUSED_QUEUE_MAX_BYTES + ": " + bytes);
        }
    }

    /** Events dropped because the paused queue overflowed (#186; before 0.2, every event sent while paused). Any thread. */
    long droppedWhilePaused()
    {
        return dropped.get();
    }

    /** Events queued for the panel's resume right now. Any thread. */
    int pausedQueueSize()
    {
        return queue.size();
    }

    /** Bytes queued right now for the plugin's events ({@code host} false) or host events. Any thread. */
    long pausedQueueBytes(boolean host)
    {
        return queue.bytes(host);
    }

    /**
     * True while this injector still references the core bridge, a custom bridge or the runtime's panel object
     * ({@code window._takxPanel}), so until {@link #release()} for a panel without a plugin bridge too (#188). Any
     * thread.
     */
    boolean holdsBridge()
    {
        return bridge != null || !custom.isEmpty() || panelDispatch != null;
    }

    /** The custom bridges' JS names, in registration order; empty after {@link #release()}. Any thread. */
    java.util.List<String> customNames()
    {
        return java.util.List.copyOf(custom.keySet());
    }

    /**
     * The script {@link #emit} runs (#185): dispatches {@code CustomEvent(EVENT_PREFIX + event, {detail: data})} on
     * {@code window}, then, if the page defined its own {@code window.__atakBridge.emit} (0.1 pages, #146's
     * workaround) and it isn't a channel shim ({@link #SHIM_MARKER}), calls it too, with {@link #DELIVERING_FLAG} set
     * to the event's name for the duration of that call (a shim the page's object forwards to ignores that event then,
     * and only that event). The script is self-contained: it
     * reads no runtime global, so nothing the page defines or replaces can stop the channel's dispatch. The event name
     * and the JSON both go in as JS string literals, and the page parses the JSON with {@code JSON.parse}: whatever the
     * caller passes, it can't run as script. JSON that doesn't parse throws in the page, and {@link #emit} logs it. A
     * channel listener that throws doesn't stop the others (DOM dispatch reports it to the console); a page's own
     * {@code __atakBridge.emit} that throws is logged by {@link #emit}.
     */
    static String emitScript(String event, String json)
    {
        Objects.requireNonNull(event, "event");
        if (event.isEmpty()) throw new IllegalArgumentException("event name is empty");
        final String data = json == null ? "null" : "JSON.parse(" + Js.string(json) + ")";
        return "(function(n,d){var w=window;w.dispatchEvent(new CustomEvent(" + Js.string(EVENT_PREFIX)
                + "+n,{detail:d}));var b=w." + EVENT_GLOBAL + ";if(b&&typeof b.emit==='function'&&b." + SHIM_MARKER
                + "!==true){w." + DELIVERING_FLAG + "=n;try{b.emit(n,d);}finally{delete w." + DELIVERING_FLAG
                + ";}}})(" + Js.string(event) + "," + data + ")";
    }

    /** Stops injecting and emitting (the bridge object stays referenced until this injector is dropped). */
    void detach()
    {
        detached = true;
        injectedLocation = null;
        queue.clear();
    }

    /**
     * {@link #detach()}, and drops the bridge object and the engine, so neither the plugin's bridge nor the WebView
     * (which {@code WebEngine.view} points back to) stays reachable through the panel.
     */
    void release()
    {
        detach();
        asyncCalls.close();
        bridge = null;
        custom = Map.of();
        coreDispatch = null;
        customDispatch = Map.of();
        panelDispatch = null;
        pageAnchor = null;
        anchorGlobal = null;
        panelInfo = null;
        engine = null;
    }

    /** Number of injections so far (one per page load). Any thread. */
    int injections()
    {
        return injections.get();
    }

    /** The page location that currently holds the bridge, or null. Any thread. */
    String injectedLocation()
    {
        return injectedLocation;
    }

    /**
     * An event kept for the panel's resume, for the page of injection {@code page}. {@code host}: a host event bus
     * delivery, counted against the host budget, not the plugin's (#226). {@code bytes}: the UTF-8 size of
     * {@code script}, what the queue holds for it.
     */
    record Queued(String event, String script, BooleanSupplier deliverIf, int page, boolean host, long bytes,
                  AsyncCalls.Result result)
    {
        Queued(String event, String script, BooleanSupplier deliverIf, int page, boolean host)
        {
            this(event, script, deliverIf, page, host, HostEventRules.utf8Length(script, Long.MAX_VALUE - 4), null);
        }
    }

    /**
     * The paused panel's event queue (#186). Added to and drained on the JavaFX thread; cleared from any thread
     * ({@link #release()}), hence the lock. FIFO; a "latest only" name keeps one entry, at the position of its latest
     * emit, and never counts toward a budget. Every other entry counts toward one of two budgets, each a count and a
     * byte cap (#226): the plugin's own events, and host events. Overflow of a budget drops the oldest entries of that
     * budget only, so host traffic never evicts the plugin's events, nor the reverse.
     */
    static final class PausedQueue
    {
        /** One budget's limits and what it holds now. */
        private static final class Budget
        {
            int capacity;
            long maxBytes;
            int count;
            long bytes;

            Budget(int capacity, long maxBytes)
            {
                this.capacity = capacity;
                this.maxBytes = maxBytes;
            }
        }

        private final java.util.ArrayDeque<Queued> items = new java.util.ArrayDeque<>();
        private final java.util.Map<String, Queued> latest = new java.util.HashMap<>();
        private final Budget plugin = new Budget(DEFAULT_PAUSED_QUEUE_CAPACITY, DEFAULT_PAUSED_QUEUE_MAX_BYTES);
        private final Budget host = new Budget(DEFAULT_PAUSED_HOST_EVENT_CAPACITY, DEFAULT_PAUSED_HOST_EVENT_MAX_BYTES);
        private java.util.Set<String> latestOnly = java.util.Set.of();

        synchronized void configure(int cap, java.util.Set<String> names)
        {
            plugin.capacity = cap;
            latestOnly = names;
        }

        /** The byte cap of the plugin's events, and the host events' count and byte caps (#226). */
        synchronized void configureBytes(long pluginMaxBytes, int hostCapacity, long hostMaxBytes)
        {
            plugin.maxBytes = pluginMaxBytes;
            host.capacity = hostCapacity;
            host.maxBytes = hostMaxBytes;
        }

        /** {@code host}: the host events' limits, as "N events, B bytes" for the overflow log line. */
        synchronized String limits(boolean hostBudget)
        {
            final Budget b = hostBudget ? host : plugin;
            return b.capacity + " events, " + b.maxBytes + " bytes";
        }

        /**
         * Adds {@code q}; returns how many events overflow dropped: the oldest entries of {@code q}'s budget until
         * {@code q} fits, or {@code q} itself (1) if it can never fit (a capacity of 0, or larger than the byte cap).
         */
        synchronized int add(Queued q)
        {
            if (q.result() != null) // an async call's result (#189): bounded by the pending-call limit, never evicted
            {
                items.addLast(q);
                return 0;
            }
            if (latestOnly.contains(q.event()))
            {
                final Queued previous = latest.put(q.event(), q);
                if (previous != null) items.removeFirstOccurrence(previous); // superseded, not counted as a drop
                items.addLast(q);
                return 0;
            }
            final Budget b = q.host() ? host : plugin;
            if (b.capacity == 0 || q.bytes() > b.maxBytes) return 1;
            int overflow = 0;
            for (java.util.Iterator<Queued> it = items.iterator();
                 it.hasNext() && (b.count >= b.capacity || b.bytes + q.bytes() > b.maxBytes); )
            {
                final Queued old = it.next();
                if (old.result() != null) continue; // an async result: never evicted (#189)
                if (old.host() != q.host()) continue; // the other budget's entry: never evicted for this one
                if (latest.get(old.event()) == old) continue; // a latest-only entry: never evicted
                it.remove();
                b.count--;
                b.bytes -= old.bytes();
                overflow++;
            }
            items.addLast(q);
            b.count++;
            b.bytes += q.bytes();
            return overflow;
        }

        synchronized java.util.List<Queued> drain()
        {
            final java.util.List<Queued> out = java.util.List.copyOf(items);
            clear();
            return out;
        }

        synchronized void clear()
        {
            items.clear();
            latest.clear();
            plugin.count = 0;
            plugin.bytes = 0;
            host.count = 0;
            host.bytes = 0;
        }

        synchronized int size()
        {
            return items.size();
        }

        /** Bytes the plugin's events ({@code host} false) or host events hold right now. */
        synchronized long bytes(boolean hostBudget)
        {
            return (hostBudget ? host : plugin).bytes;
        }
    }

    private static void requireFx()
    {
        if (!Platform.isFxApplicationThread()) throw new IllegalStateException("not on the JavaFX thread");
    }
}
