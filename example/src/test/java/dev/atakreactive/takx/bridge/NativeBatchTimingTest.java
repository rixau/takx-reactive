package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.example.perf.NativeBatcher;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * #103: the native control panel batches with the bridge's own item stream timing, or the comparison would measure the
 * timers instead of the WebView (rixau/atak-reactive#40). In the bridge's package to read its package-private values.
 */
class NativeBatchTimingTest
{
    @Test
    void nativePanelUsesTheMapItemStreamsDebounceAndDeadline()
    {
        assertEquals(BatchTiming.MAP_ITEMS.debounceMs, NativeBatcher.DEBOUNCE_MS);
        assertEquals(BatchTiming.MAP_ITEMS.deadlineMs, NativeBatcher.DEADLINE_MS);
    }
}
