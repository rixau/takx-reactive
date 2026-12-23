package dev.atakreactive.takx.example.perf;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** #389: stack frames are redacted by allow-list before they reach a results file. Class names here are made up. */
class FrameRedactionTest
{
    private static StackTraceElement f(String loader, String module, String version, String cls, String method)
    {
        return new StackTraceElement(loader, module, version, cls, method, cls.substring(cls.lastIndexOf('.') + 1) + ".java", 42);
    }

    @Test
    void framesOutsideTheAllowListAreRedacted()
    {
        for (StackTraceElement e : new StackTraceElement[] {
                f("app", null, null, "org.example.madeup.ui.FancyPanel", "paint"),
                f(null, null, null, "com.vendor.internal.Thing", "run"),
                f("some-plugin.vendor-thing-1.2-libs", null, null, "net.madeup.Widget", "draw"),
                // JDK-looking packages outside a JDK module: a class-path jar can use them
                f("app", null, null, "javax.madeup.vecstuff.Point3", "add"),
                f("app", null, null, "com.sun.madeup.Native", "call"),
                f("app", "madeup.automatic", "1.0", "sun.madeup.Shim", "x"),
                // a prefix that only looks like the repo's
                f("app", null, null, "dev.atakreactivex.Fake", "x")})
        {
            assertEquals(FrameRedaction.FRAME, FrameRedaction.frame(e), e.toString());
        }
    }

    @Test
    void jdkJavaFxAndRepoFramesAreKeptAsTheJdkWritesThem()
    {
        for (StackTraceElement e : new StackTraceElement[] {
                f(null, "java.base", "17.0.17", "java.util.concurrent.locks.LockSupport", "park"),
                f(null, "java.desktop", "17.0.17", "javax.swing.JComponent", "paint"),
                f(null, "jdk.internal.vm.ci", "17", "jdk.vm.ci.Foo", "bar"),
                f(null, "java.desktop", "17.0.17", "sun.awt.SunToolkit", "flush"),
                f(null, "javafx.graphics", "17", "com.sun.javafx.tk.quantum.QuantumToolkit", "runWithRenderLock"),
                f("app", null, null, "dev.atakreactive.takx.runtime.ReactivePanel", "paint")})
        {
            assertEquals(e.toString(), FrameRedaction.frame(e));
        }
        // JavaFX/WebKit from a plugin's own jars (no module), under this repo's plugin loader: kept whole.
        final StackTraceElement fx = f("private-plugin.takx-reactive-javafx-1.0.0-libs", null, null,
                "javafx.embed.swing.JFXPanel", "paintComponent");
        assertEquals("private-plugin.takx-reactive-javafx-1.0.0-libs//javafx.embed.swing.JFXPanel.paintComponent(JFXPanel.java:42)",
                FrameRedaction.frame(fx));
        final StackTraceElement webkit = f("app", null, null, "com.sun.webkit.WebPage", "paint");
        assertEquals(webkit.toString(), FrameRedaction.frame(webkit));
    }

    @Test
    void aKeptFramesLoaderAndModuleNamesAreRedactedWhenTheyCouldNameAJar()
    {
        final StackTraceElement loader = f("some-plugin.vendor-thing-1.2-libs", null, null, "javafx.scene.Node", "x");
        assertEquals(FrameRedaction.LOADER + "//javafx.scene.Node.x(Node.java:42)", FrameRedaction.frame(loader));
        final StackTraceElement module = f(null, "vendor.madeup.module", "3.1", "javafx.scene.Node", "x");
        assertEquals(FrameRedaction.MODULE + "/javafx.scene.Node.x(Node.java:42)", FrameRedaction.frame(module));
        final StackTraceElement both = f("vendor-loader", "vendor.madeup", "3.1", "dev.atakreactive.takx.X", "y");
        assertEquals(FrameRedaction.LOADER + "/" + FrameRedaction.MODULE + "/dev.atakreactive.takx.X.y(X.java:42)",
                FrameRedaction.frame(both));
        final StackTraceElement jdkModule = f("vendor-loader", "java.desktop", "17", "javax.swing.JPanel", "y");
        assertEquals(FrameRedaction.LOADER + "/java.desktop@17/javax.swing.JPanel.y(JPanel.java:42)",
                FrameRedaction.frame(jdkModule));
    }

    @Test
    void theSamplersStackLineHoldsNoRedactedName()
    {
        final StackTraceElement[] stack = {f(null, "java.base", "17.0.17", "jdk.internal.misc.Unsafe", "park"),
                f("app", null, null, "org.example.madeup.ui.FancyPanel", "paintChildren"),
                f("some-plugin.vendor-thing-1.2-libs", null, null, "javafx.embed.swing.JFXPanel", "paintComponent"),
                f(null, "java.desktop", "17.0.17", "javax.swing.JComponent", "paint")};
        final String top = PerfSampler.top(stack, 40);
        assertFalse(top.contains("madeup") || top.contains("FancyPanel") || top.contains("vendor-thing"), top);
        assertTrue(top.startsWith("java.base@17.0.17/jdk.internal.misc.Unsafe.park(Unsafe.java:42) < " + FrameRedaction.FRAME
                + " < " + FrameRedaction.LOADER + "//javafx.embed.swing.JFXPanel.paintComponent"), top);
        assertTrue(top.endsWith(" < java.desktop@17.0.17/javax.swing.JComponent.paint(JComponent.java:42)"), top);
        assertEquals(2, PerfSampler.top(stack, 2).split(" < ").length);
    }

    @Test
    void locksAreRedactedByClass()
    {
        assertEquals("java.lang.Object@1a2b", FrameRedaction.lock("java.lang.Object@1a2b"));
        assertEquals("[Ljava.lang.Object;@1a2b", FrameRedaction.lock("[Ljava.lang.Object;@1a2b"));
        assertEquals("[I@1a2b", FrameRedaction.lock("[I@1a2b"));
        assertEquals("dev.atakreactive.takx.X@1", FrameRedaction.lock("dev.atakreactive.takx.X@1"));
        assertEquals(FrameRedaction.LOCK, FrameRedaction.lock("org.example.madeup.Lock@1a2b"));
        assertEquals(FrameRedaction.LOCK, FrameRedaction.lock("[Lorg.example.madeup.Lock;@1a2b"));
    }

    /** A made-up interface; its method name must not survive in a proxy's frame. */
    public interface MadeUpService
    {
        StackTraceElement[] madeUpSecretMethod();
    }

    /** #389: a dynamic proxy's frame (module and package {@code jdk.proxyN}) names the interface's method: redacted. */
    @Test
    void aDynamicProxysMethodNameIsRedacted()
    {
        final MadeUpService p = (MadeUpService) Proxy.newProxyInstance(MadeUpService.class.getClassLoader(),
                new Class<?>[] {MadeUpService.class}, (proxy, m, args) -> Thread.currentThread().getStackTrace());
        StackTraceElement frame = null;
        for (StackTraceElement e : p.madeUpSecretMethod())
        {
            if (e.getClassName().contains("$Proxy") && e.getMethodName().equals("madeUpSecretMethod"))
            {
                frame = e;
                break;
            }
        }
        assertTrue(frame != null && frame.toString().contains("madeUpSecretMethod"), String.valueOf(frame));
        final String s = FrameRedaction.frame(frame);
        assertFalse(s.contains("madeUpSecretMethod"), s);
        assertTrue(s.contains(frame.getClassName() + "." + FrameRedaction.PROXY_METHOD + "("), s);
        assertFalse(PerfSampler.top(new StackTraceElement[] {frame}, 1).contains("madeUpSecretMethod"));
        // Synthetic: the shape an older JDK or a non-public interface gives.
        final StackTraceElement old = f(null, null, null, "com.sun.proxy.$Proxy4", "madeUpSecretMethod");
        assertFalse(FrameRedaction.frame(old).contains("madeUpSecretMethod"), FrameRedaction.frame(old));
        final StackTraceElement mod = f(null, "jdk.proxy2", null, "jdk.proxy2.$Proxy7", "madeUpSecretMethod");
        assertEquals("jdk.proxy2/jdk.proxy2.$Proxy7." + FrameRedaction.PROXY_METHOD + "($Proxy7.java:42)",
                FrameRedaction.frame(mod));
    }
}
