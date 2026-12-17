package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** #187 without a WebView: which methods a bridge exposes, what it refuses, and the warning for an unmarked bridge. */
class BridgeSurfaceTest
{
    @Test
    void onlyMarkedMethodsAreExposedIncludingInheritedAndInterfaceMarks()
    {
        assertEquals(List.of("bigNumber", "boom", "fromDefault", "fromInterface", "fromSuper", "javaObject", "ok",
                "overridden", "twelve"), BridgeMethods.exposedBy(SecurityBridge.class));
        assertEquals(List.of("who"), BridgeMethods.exposedBy(DefaultMethodBridge.class));
        assertEquals(List.of("eventReceived", "ready"), BridgeMethods.exposedBy(TestBridge.class));
        assertEquals(List.of("isVisible"), BridgeMethods.exposedBy(PanelInfo.class));
        assertEquals(List.of(), BridgeMethods.exposedBy(Object.class));
        assertEquals(List.of(), BridgeMethods.exposedBy(Unmarked.class));
        assertEquals(List.of("value"), BridgeMethods.exposedBy(Covariant.class));
        assertEquals(String.class, BridgeSurface.of(Covariant.class).method("value").method().getReturnType());
        assertEquals(List.of("get"), BridgeMethods.exposedBy(StringGetter.class));
        assertEquals(List.of(String.class), List.of(BridgeSurface.of(StringGetter.class).method("get").types()));
    }

    public static class Unmarked
    {
        public String a()
        {
            return "a";
        }

        public String field = "f";
    }

    public interface ObjectValue
    {
        @BridgeMethod
        Object value();
    }

    /** A covariant override: javac adds a synthetic bridge method {@code Object value()}, which is not an overload. */
    public static class Covariant implements ObjectValue
    {
        @Override
        public String value()
        {
            return "v";
        }
    }

    public interface Getter<T>
    {
        @BridgeMethod
        String get(T key);
    }

    /** A generic interface's mark covers the concrete implementation (javac's bridge method get(Object) is synthetic). */
    public static class StringGetter implements Getter<String>
    {
        @Override
        public String get(String key)
        {
            return key;
        }
    }

    /** Two methods could implement the marked get(T): refused, not guessed. */
    public static class AmbiguousGetter implements Getter<String>
    {
        @Override
        public String get(String key)
        {
            return key;
        }

        public String get(Integer key)
        {
            return "" + key;
        }
    }

    public static class StaticMark
    {
        @BridgeMethod
        public static String s()
        {
            return "";
        }
    }

    public static class PackageMark
    {
        @BridgeMethod
        String p()
        {
            return "";
        }
    }

    public static class PrivateMark
    {
        @BridgeMethod
        private String p()
        {
            return "";
        }
    }

    public static class Overloaded
    {
        @BridgeMethod
        public String o(String a)
        {
            return a;
        }

        @BridgeMethod
        public String o(int a)
        {
            return "" + a;
        }
    }

    /** An unmarked overload next to a marked one is fine: only the marked one is the page's. */
    public static class OverloadedOneMarked
    {
        @BridgeMethod
        public String o(String a)
        {
            return a;
        }

        public String o(int a)
        {
            return "" + a;
        }
    }

    public static class ReturnsList
    {
        @BridgeMethod
        public List<String> l()
        {
            return List.of();
        }
    }

    public static class ReturnsBridge
    {
        @BridgeMethod
        public ReturnsBridge self()
        {
            return this;
        }
    }

    public static class TakesList
    {
        @BridgeMethod
        public String t(List<String> l)
        {
            return "";
        }
    }

    public static class MarkedPrivateSuper extends PrivateMark
    {
    }

    @Test
    void marksThatCantBeExposedAreRefusedWithTheReason()
    {
        assertRefused(StaticMark.class, "is static");
        assertRefused(PackageMark.class, "is not public");
        assertRefused(PrivateMark.class, "is not public");
        assertRefused(MarkedPrivateSuper.class, "is not public");
        assertRefused(Overloaded.class, "is overloaded");
        assertRefused(ReturnsList.class, "returns java.util.List");
        assertRefused(ReturnsBridge.class, "the page never gets a Java object");
        assertRefused(TakesList.class, "takes a java.util.List");
        assertRefused(AmbiguousGetter.class, "is marked on a generic method and 2 methods");
        assertEquals(List.of("o"), BridgeMethods.exposedBy(OverloadedOneMarked.class));
        // The builder refuses it at once, before any panel exists.
        final ReactivePanel.Builder b = ReactivePanel.builder("surface-test", BridgeSurfaceTest.class);
        assertThrows(IllegalArgumentException.class, () -> b.addBridge("bad", new ReturnsList()));
        assertThrows(IllegalArgumentException.class, () -> b.bridge(new Overloaded()));
    }

    private static void assertRefused(Class<?> c, String why)
    {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> BridgeMethods.exposedBy(c));
        assertTrue(e.getMessage().contains(why), e.getMessage());
        // Cached, and thrown again every time.
        assertThrows(IllegalArgumentException.class, () -> BridgeSurface.of(c));
    }

    @Test
    void theScriptHandsOnlyNamesToThePageAndChecksTheArgumentCount()
    {
        final String s = BridgeSurface.of(SecurityBridge.class).script();
        assertTrue(s.contains("o[\"ok\"]=function(a0){if(arguments.length!==1)return;"), s);
        // Undefined flags start with a delimiter, so each index is delimited on both sides (",11," never matches ",1,").
        assertTrue(s.contains("],','+(a0===undefined?'0,':'')"), s);
        assertFalse(s.contains("secret") || s.contains("inheritedUnmarked") || s.contains("hiddenDefault"), s);
        assertFalse(s.contains("window"), "the factory reads no page global but String, Number, Error, Object.freeze: " + s);
    }

    @Test
    void x86TruncationAsWebKitDoesIt()
    {
        assertEquals(Integer.MIN_VALUE, BridgeSurface.int32(Double.NaN));
        assertEquals(Integer.MIN_VALUE, BridgeSurface.int32(2147483648.0));
        assertEquals(Integer.MIN_VALUE, BridgeSurface.int32(Double.NEGATIVE_INFINITY));
        assertEquals(2147483647, BridgeSurface.int32(2147483647.9));
        assertEquals(-2147483648, BridgeSurface.int32(-2147483648.9));
        assertEquals(-1, BridgeSurface.int32(-1.9));
        assertEquals(Long.MIN_VALUE, BridgeSurface.int64(Double.NaN));
        assertEquals(Long.MIN_VALUE, BridgeSurface.int64(9.3e18));
        assertEquals(3000000000L, BridgeSurface.int64(3e9));
    }

    @Test
    void aBridgeWithoutMarksIsNamedInAWarningWhenThePanelIsBuilt()
    {
        final PrintStream err = System.err;
        final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        System.setErr(new PrintStream(buf, true, StandardCharsets.UTF_8));
        try
        {
            new BridgeInjector("warn-test", new TestBridge(), Map.of("legacy", new Unmarked()));
        } finally
        {
            System.setErr(err);
        }
        final String log = buf.toString(StandardCharsets.UTF_8);
        assertTrue(log.contains("warn-test: bridge window.legacy (" + Unmarked.class.getName()
                + ") has no @BridgeMethod methods"), log);
        assertFalse(log.contains("window._takx (" + TestBridge.class.getName()), "a marked bridge got the warning: " + log);
    }
}
