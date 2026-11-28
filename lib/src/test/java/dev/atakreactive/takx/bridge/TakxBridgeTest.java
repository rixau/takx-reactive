package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.ReactiveRuntime;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TakxBridgeTest
{
    @Test
    void reportsRuntimeAndTakxVersions()
    {
        final AtomicReference<Boolean> onEdt = new AtomicReference<>();
        final TakxBridge b = new TakxBridge(() -> {
            onEdt.set(SwingUtilities.isEventDispatchThread());
            return "5.8.0.12";
        });
        assertEquals(ReactiveRuntime.version(), b.getRuntimeVersion());
        assertEquals("5.8.0.12", b.getTakxVersion());
        assertTrue(onEdt.get(), "TAKX state must be read on the EDT");
    }

    @Test
    void takxVersionFallsBackToUnknown()
    {
        assertEquals("unknown", new TakxBridge(() -> null).getTakxVersion());
        assertEquals("unknown", new TakxBridge(() -> {
            throw new IllegalStateException("no TAKX");
        }).getTakxVersion());
    }

    @Test
    void subscriptionsAreTrackedAndClearedOnANewPage()
    {
        final TakxBridge b = new TakxBridge(() -> "x");
        b.subscribe("mapClick");
        b.subscribe("mapClick");
        b.subscribe("");
        b.subscribe(null);
        assertEquals(Set.of("mapClick"), b.subscriptions());
        assertTrue(b.isSubscribed("mapClick"));
        b.unsubscribe("mapClick");
        assertFalse(b.isSubscribed("mapClick"));
        b.subscribe("a");
        b.pageLoading("http://127.0.0.1:1/");
        assertEquals(Set.of(), b.subscriptions());
    }

    @Test
    void emitBeforeThePanelExistsIsDropped()
    {
        new TakxBridge(() -> "x").emit("e", "{}"); // no panel: no exception, nothing sent
    }
}
