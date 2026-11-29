package dev.atakreactive.takx.bridge;

import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * A batched Java → JS event stream: {@code mapItemsChanged}, {@code cotReceived}, {@code selfLocationChanged} (#44;
 * spec/behavior/takx.md BHV-TX-06..09). Owns its {@link Batcher} and its TAKX listeners' life:
 * <ul>
 * <li><b>Active</b> while the page's start count is above 0 ({@link Mode#REFCOUNT}: {@code start…Stream} /
 * {@code stop…Stream}) or while the page is subscribed to the event ({@link Mode#SUBSCRIPTION}). The domain's
 * {@link Hooks} attach its TAKX listeners when it becomes active and detach them when it stops, on the EDT.</li>
 * <li><b>{@link #add}</b> drops events while inactive: before the panel or any page exists (BHV-TX-08: dropped, not
 * buffered; the page's first read seeds it), and after the last stop.</li>
 * <li><b>Page loads</b> ({@link BridgeContext#pageLoading}) and destroy reset it: count 0, pending batch dropped,
 * listeners detached. The SDK starts it again on each {@code takxready} (BHV-TX-06, BHV-CO-30a, BHV-MI-18).</li>
 * <li><b>No event after the last stop</b> (BHV-CO-04): every start, stop and reset drops the pending batch and starts
 * a new generation inside the {@link Batcher}'s lock. An event is appended only in the generation it was checked in,
 * and each batch carries the generation it was collected in (captured with the swap), so a flush emits only if that
 * generation is still current and the stream still active: when it is serialized, and again on the JavaFX thread
 * just before delivery. A batch from an old page or from before a stop can't reach a new page or a restart.</li>
 * <li><b>Paused panel</b> (BHV-TX-07): the stream and its listeners keep running; batches that flush while the panel
 * is paused are dropped without being serialized, and pending batches are dropped when the panel pauses and when it
 * resumes. The page re-reads on {@code dropDownVisible true}.</li>
 * </ul>
 */
final class EventStream<T>
{
    /** What keeps the stream running. */
    enum Mode
    {
        /** {@code start…Stream}/{@code stop…Stream} counts. */
        REFCOUNT,
        /** The page's subscription to the event. */
        SUBSCRIPTION
    }

    /** The domain's TAKX listeners. Both run on the EDT; each is called only on a change. */
    interface Hooks
    {
        void attach() throws Exception;

        void detach() throws Exception;
    }

    /** Turns a batch into the event's JSON (with the codec), on the EDT. Null sends nothing. */
    @FunctionalInterface
    interface Serializer<T>
    {
        String toJson(List<T> batch) throws Exception;
    }

    static final Hooks NO_HOOKS = new NoHooks();

    private final String event;
    private final Mode mode;
    private final BridgeContext ctx;
    private final Serializer<T> serializer;
    private final Hooks hooks;
    private final Batcher<T> batcher;

    // Written under "this" (JavaFX thread, or the EDT for destroy and lifecycle); read anywhere.
    private volatile int count;
    private volatile boolean subscribed;
    /** Tests only: runs in {@link #add} between the activity check and the append. */
    volatile Runnable beforeAppendForTest;
    // EDT only.
    private boolean attached;

    EventStream(String event, Mode mode, BatchTiming timing, BridgeContext ctx, Serializer<T> serializer, Hooks hooks)
    {
        this.event = event;
        this.mode = mode;
        this.ctx = ctx;
        this.serializer = serializer;
        this.hooks = hooks == null ? NO_HOOKS : hooks;
        this.batcher = new Batcher<>(timing, ctx.scheduler, this::flush);
        if (mode == Mode.SUBSCRIPTION) ctx.events.onSubscription(event, this::subscriptionChanged);
    }

    String event()
    {
        return event;
    }

    /** {@code start…Stream} (JavaFX thread). REFCOUNT only. */
    synchronized void start()
    {
        requireMode(Mode.REFCOUNT);
        if (count++ == 0) becameActive(true);
    }

    /** {@code stop…Stream} (JavaFX thread). REFCOUNT only. A stop with nothing started is ignored. */
    synchronized void stop()
    {
        requireMode(Mode.REFCOUNT);
        if (count == 0) return;
        if (--count == 0) becameActive(false);
    }

    private synchronized void subscriptionChanged(boolean now)
    {
        if (subscribed == now) return;
        subscribed = now;
        becameActive(now);
    }

    /** Page load or destroy: count 0, pending batch dropped, listeners detached. */
    synchronized void reset()
    {
        final boolean was = active();
        count = 0;
        subscribed = false;
        if (was) becameActive(false);
        else batcher.reset();
    }

    /**
     * The panel paused or resumed (EDT): drop the pending batch and anything already swapped out; the page re-syncs
     * on resume.
     */
    void dropPending()
    {
        batcher.reset();
    }

    /** Whether events are being collected. Any thread. */
    boolean active()
    {
        return ctx.events.attached() && (mode == Mode.REFCOUNT ? count > 0 : subscribed);
    }

    /** The start count (REFCOUNT). Any thread. */
    int count()
    {
        return count;
    }

    /** Tests only. */
    Batcher<T> batcher()
    {
        return batcher;
    }

    /** Events in the open batch. Any thread. */
    int pending()
    {
        return batcher.pending();
    }

    /** A producer's event (any thread, usually a TAKX listener on the EDT). Dropped while the stream is inactive. */
    void add(T item)
    {
        final long gen = batcher.generation(); // read before the check: a reset after it makes the append refuse
        if (!active()) return;
        final Runnable hook = beforeAppendForTest;
        if (hook != null) hook.run();
        batcher.add(item, gen);
    }

    private void becameActive(boolean active)
    {
        batcher.reset();
        ctx.calls.queue(event + " listeners", this::syncListeners);
    }

    /** EDT: attach or detach to match the current state (idempotent, so queued syncs can't double up). */
    private void syncListeners() throws Exception
    {
        final boolean want = active();
        if (want == attached) return;
        attached = want;
        if (want) hooks.attach();
        else hooks.detach();
    }

    private void flush(List<T> batch, long gen)
    {
        if (batcher.generation() != gen || !active()) return;
        if (ctx.events.paused())
        {
            TakxBridge.log.debug("[takx-reactive] {}: batch of {} dropped while the panel is paused", event, batch.size());
            return;
        }
        final String json;
        try
        {
            json = serializer.toJson(batch);
        } catch (Exception e)
        {
            TakxBridge.log.warn("[takx-reactive] {}: a batch of {} failed to serialize; dropped", event, batch.size(), e);
            return;
        }
        if (json == null) return;
        final BooleanSupplier stillWanted = () -> batcher.generation() == gen && active();
        if (!stillWanted.getAsBoolean()) return;
        ctx.events.emitEncoded(event, json, stillWanted);
    }

    private void requireMode(Mode m)
    {
        if (mode != m) throw new IllegalStateException(event + " is a " + mode + " stream");
    }

    /** Hooks that do nothing. A named class (Jandex). */
    static final class NoHooks implements Hooks
    {
        @Override
        public void attach()
        {
        }

        @Override
        public void detach()
        {
        }
    }
}
