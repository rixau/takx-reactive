package dev.atakreactive.takx.bridge;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * The uids this bridge has accepted in a create and not yet seen applied (spec BHV-TX-04, BHV-TX-11 "A refused
 * create releases its uid", BHV-MI-03). Kept on the JavaFX thread, where the page's calls run: an
 * {@code addMarker} followed by {@code updateMarker}/{@code removeMarker}/{@code setItemMeta} on the same uid in one
 * JS task answers {@code 'true'} without a read hop ({@link BridgeCalls#guardedWrite(String, PendingCreates, String,
 * BridgeCalls.VoidBody, BridgeCalls.EdtRead, java.util.function.Predicate, BridgeCalls.Act)}), and the queued change
 * still re-checks on the EDT behind the create.
 * <p>
 * The create's EDT task releases the uid when it has run, applied or refused ({@link BridgeCalls#create}), by
 * posting the removal to the JavaFX thread ({@code ReactivePanel.runOnFxLater}, never waited on). From then on calls
 * on the uid answer from the map. An entry older than {@link #TIMEOUT_MS} counts as released (an EDT that never ran
 * the create).
 */
final class PendingCreates
{
    /** How long an accepted create counts as pending if its EDT task never reports back. */
    static final long TIMEOUT_MS = 30_000;

    private final LongSupplier clockMs;
    private final Consumer<Runnable> toFx;
    private final Map<String, Long> accepted = new HashMap<>(); // JavaFX thread only

    /**
     * @param clockMs now, in ms
     * @param toFx    runs a task on the JavaFX thread later without waiting
     */
    PendingCreates(LongSupplier clockMs, Consumer<Runnable> toFx)
    {
        this.clockMs = clockMs;
        this.toFx = toFx;
    }

    /** JavaFX thread: records {@code uid} as accepted. False if it already is (a second create of it in flight). */
    boolean accept(String uid)
    {
        if (contains(uid)) return false;
        accepted.put(uid, clockMs.getAsLong());
        return true;
    }

    /** JavaFX thread: whether {@code uid} was accepted and isn't released or timed out. */
    boolean contains(String uid)
    {
        final Long at = uid == null ? null : accepted.get(uid);
        if (at == null) return false;
        if (clockMs.getAsLong() - at > TIMEOUT_MS)
        {
            accepted.remove(uid);
            return false;
        }
        return true;
    }

    /** Any thread (the create's EDT task): releases {@code uid} on the JavaFX thread. Returns at once. */
    void release(String uid)
    {
        toFx.accept(new Release(this, uid));
    }

    /** JavaFX thread. */
    int size()
    {
        return accepted.size();
    }

    /** The posted release. A named class (Jandex). */
    static final class Release implements Runnable
    {
        private final PendingCreates owner;
        private final String uid;

        Release(PendingCreates owner, String uid)
        {
            this.owner = owner;
            this.uid = uid;
        }

        @Override
        public void run()
        {
            owner.accepted.remove(uid);
        }
    }
}
