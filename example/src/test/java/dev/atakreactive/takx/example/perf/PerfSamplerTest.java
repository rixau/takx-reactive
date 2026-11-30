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
}
