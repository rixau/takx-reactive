package dev.atakreactive.takx.example.perf;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** #103: what the threading watch counts as the EDT waiting on JavaFX. */
class PerfSamplerTest
{
    private static StackTraceElement f(String cls, String method)
    {
        return new StackTraceElement(cls, method, null, -1);
    }

    @Test
    void aHandOffToJavaFxIsAViolation()
    {
        assertTrue(PerfSampler.waitsOnFx(new StackTraceElement[] {f("jdk.internal.misc.Unsafe", "park"),
                f("java.util.concurrent.FutureTask", "get"), f("com.sun.javafx.application.PlatformImpl", "runLater"),
                f("java.awt.EventDispatchThread", "run")}));
        assertTrue(PerfSampler.waitsOnFx(new StackTraceElement[] {f("java.lang.Object", "wait"),
                f("dev.atakreactive.takx.runtime.ReactivePanel", "x"), f("javafx.embed.swing.JFXPanel", "paintComponent")}));
    }

    @Test
    void javaFxsOwnPaintLockAndAnIdleEdtAreNot()
    {
        final StackTraceElement[] paint = {f("java.lang.Object", "wait"), f("javafx.embed.swing.JFXPanel", "paintComponent"),
                f("javax.swing.JComponent", "paint")};
        assertFalse(PerfSampler.waitsOnFx(paint));
        assertTrue(PerfSampler.inFx(paint));
        // The same lock under PaintClock's wrapper of the paint pass (a perf session): still JavaFX's own.
        final StackTraceElement[] wrapped = {f("java.util.concurrent.locks.ReentrantLock", "lock"),
                f("com.sun.javafx.tk.quantum.QuantumToolkit", "runWithRenderLock"), f("javafx.embed.swing.JFXPanel", "paintComponent"),
                f("javax.swing.RepaintManager", "paintDirtyRegions"), f(PaintClock.Manager.class.getName(), "paintDirtyRegions")};
        assertFalse(PerfSampler.waitsOnFx(wrapped));
        final StackTraceElement[] idle = {f("jdk.internal.misc.Unsafe", "park"), f("java.awt.EventQueue", "getNextEvent")};
        assertFalse(PerfSampler.waitsOnFx(idle));
        assertFalse(PerfSampler.inFx(idle));
    }

    @Test
    void findsTheHeapReservationInSmaps()
    {
        // A file mapping, then a 1 GiB reservation split in two (committed part, reserved part), then a small anon map
        // that isn't contiguous.
        final java.util.List<String> smaps = java.util.List.of(
                "00400000-00401000 r-xp 00000000 08:01 123  /usr/bin/java", "Size: 4 kB", "Rss: 4 kB",
                "100000000-110000000 rw-p 00000000 00:00 0", "Size: 262144 kB", "Rss: 200000 kB",
                "110000000-140000000 ---p 00000000 00:00 0", "Size: 786432 kB", "Rss: 0 kB",
                "150000000-150100000 rw-p 00000000 00:00 0", "Size: 1024 kB", "Rss: 1024 kB");
        org.junit.jupiter.api.Assertions.assertEquals(200000L, PerfSampler.heapResidentKb(smaps, 1L << 30));
        org.junit.jupiter.api.Assertions.assertNull(PerfSampler.heapResidentKb(smaps, 8L << 30));
    }
}
