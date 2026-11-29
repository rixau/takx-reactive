package dev.atakreactive.takx.bridge;

import java.util.List;

/**
 * Debounce and deadline of each batched stream (spec BHV-TX-09; values and reasons in
 * docs/decisions/44-bridge-split.md). atak-reactive's map item values (100 ms, 300 ms) are the reference.
 * <p>
 * A class with constants, not an enum: TAKX's Jandex (2.4.3) fails to write the index of an enum whose constructor
 * takes arguments, and then refuses the whole plugin jar (found in #44's first TAKX session).
 */
final class BatchTiming
{
    /** {@code mapItemsChanged} (#46): atak-reactive's values. */
    static final BatchTiming MAP_ITEMS = new BatchTiming("MAP_ITEMS", 100, 300);
    /** {@code cotReceived} (#49): as map items; CoT tracks update at similar rates. */
    static final BatchTiming COT = new BatchTiming("COT", 100, 300);
    /** {@code selfLocationChanged} (#45): a GPS fix is ~1 Hz; at most one event per second under a fast feed. */
    static final BatchTiming SELF_LOCATION = new BatchTiming("SELF_LOCATION", 250, 1_000);

    static List<BatchTiming> values()
    {
        return List.of(MAP_ITEMS, COT, SELF_LOCATION);
    }

    final String name;
    /** Quiet time after the last event before a flush. */
    final long debounceMs;
    /** Longest an open batch waits, however steady the feed. */
    final long deadlineMs;

    private BatchTiming(String name, long debounceMs, long deadlineMs)
    {
        if (deadlineMs < debounceMs) throw new IllegalArgumentException("deadline before debounce");
        this.name = name;
        this.debounceMs = debounceMs;
        this.deadlineMs = deadlineMs;
    }

    @Override
    public String toString()
    {
        return name;
    }
}
