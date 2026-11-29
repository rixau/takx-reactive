package dev.atakreactive.takx.bridge;

/**
 * Debounce and deadline of each batched stream (spec BHV-TX-09; values and reasons in
 * docs/decisions/44-bridge-split.md). atak-reactive's map item values (100 ms, 300 ms) are the reference.
 */
enum BatchTiming
{
    /** {@code mapItemsChanged} (#46): atak-reactive's values. */
    MAP_ITEMS(100, 300),
    /** {@code cotReceived} (#49): as map items; CoT tracks update at similar rates. */
    COT(100, 300),
    /** {@code selfLocationChanged} (#45): a GPS fix is ~1 Hz; at most one event per second under a fast feed. */
    SELF_LOCATION(250, 1_000);

    /** Quiet time after the last event before a flush. */
    final long debounceMs;
    /** Longest an open batch waits, however steady the feed. */
    final long deadlineMs;

    BatchTiming(long debounceMs, long deadlineMs)
    {
        if (deadlineMs < debounceMs) throw new IllegalArgumentException("deadline before debounce");
        this.debounceMs = debounceMs;
        this.deadlineMs = deadlineMs;
    }
}
