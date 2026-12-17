package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.runtime.inherited.AmbiguousKeyedBridge;
import dev.atakreactive.takx.runtime.inherited.GenericBridge;
import dev.atakreactive.takx.runtime.inherited.InheritedBridge;
import dev.atakreactive.takx.runtime.inherited.KeyedBridge;
import dev.atakreactive.takx.runtime.inherited.PublicBaseBridge;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    /**
     * #235: javac gives a public class extending a package-private one a public synthetic copy of each public method
     * it inherits from it, and getMethods() lists only the copy. A marked one is exposed as the real method, an
     * unmarked one isn't, and no synthetic method is ever an exposed method.
     */
    @Test
    void aMarkedMethodInheritedFromAPackagePrivateClassIsExposedAsTheRealMethod() throws Exception
    {
        // The shape the ticket names: the listed hi() is javac's copy, declared on the public class.
        final Method copy = InheritedBridge.class.getMethod("hi");
        assertTrue(copy.isBridge() && copy.isSynthetic() && copy.getDeclaringClass() == InheritedBridge.class,
                "javac no longer adds a visibility bridge: " + copy);
        assertEquals(List.of("echo", "hi", "overridden", "own"), BridgeMethods.exposedBy(InheritedBridge.class));
        final BridgeSurface s = BridgeSurface.of(InheritedBridge.class);
        final InheritedBridge bridge = new InheritedBridge();
        for (String name : s.names())
        {
            final Method m = s.method(name).method();
            assertFalse(m.isSynthetic() || m.isBridge(), "a synthetic method is exposed: " + m);
            assertTrue(m.isAnnotationPresent(BridgeMethod.class) || name.equals("overridden"), m.toString());
        }
        final Method hi = s.method("hi").method();
        assertEquals("HiddenBase", hi.getDeclaringClass().getSimpleName());
        assertFalse(Modifier.isPublic(hi.getDeclaringClass().getModifiers()));
        // What BridgeDispatch does with it: the real method runs, virtually.
        assertEquals("hi from InheritedBridge", hi.invoke(bridge));
        assertEquals("echo:x", s.method("echo").method().invoke(bridge, "x"));
        assertEquals(List.of(String.class), List.of(s.method("echo").types()));
        assertEquals("sub", s.method("overridden").method().invoke(bridge));
        assertEquals(2, bridge.calls.get());
        assertNull(s.method("hiddenUnmarked"));
        assertNull(s.method("ownUnmarked"));
        assertEquals(0, bridge.forbidden.get());
        assertTrue(s.script().contains("o[\"hi\"]=function(){") && !s.script().contains("hiddenUnmarked"), s.script());

        // The generic-method rule through a copy: get(T) implemented as get(String) in the hidden class...
        assertEquals(List.of("get"), BridgeMethods.exposedBy(KeyedBridge.class));
        final Method get = BridgeSurface.of(KeyedBridge.class).method("get").method();
        assertEquals(List.of(String.class), List.of(get.getParameterTypes()));
        assertFalse(get.isSynthetic());
        assertEquals("key:k", get.invoke(new KeyedBridge(), "k"));
        // ...a generic method of the hidden class itself, erased...
        assertEquals(List.of("put"), BridgeMethods.exposedBy(GenericBridge.class));
        assertEquals("put:v", BridgeSurface.of(GenericBridge.class).method("put").method().invoke(new GenericBridge(), "v"));
        // ...and its ambiguity refusal still holds.
        assertRefused(AmbiguousKeyedBridge.class, "is marked on a generic method and 2 methods");
    }

    @Test
    void aMarkedMethodInheritedFromAPublicClassIsExposedToo() throws Exception
    {
        assertFalse(PublicBaseBridge.class.getMethod("hi").isSynthetic(), "a public base gets no copies");
        assertEquals(List.of("hi"), BridgeMethods.exposedBy(PublicBaseBridge.class));
        final Method hi = BridgeSurface.of(PublicBaseBridge.class).method("hi").method();
        assertEquals("PublicBase", hi.getDeclaringClass().getSimpleName());
        assertEquals("hi from public base", hi.invoke(new PublicBaseBridge()));
    }

    @Test
    void onlyAVisibilityBridgeResolvesToAnotherMethod() throws Exception
    {
        // Covariant and generic bridges stay unresolved: their real method is listed beside them.
        for (Method m : Covariant.class.getMethods()) if (m.isBridge()) assertNull(BridgeSurface.hiddenDeclaration(m), m.toString());
        for (Method m : StringGetter.class.getMethods()) if (m.isBridge()) assertNull(BridgeSurface.hiddenDeclaration(m), m.toString());
        assertNull(BridgeSurface.hiddenDeclaration(InheritedBridge.class.getMethod("own")));
        assertEquals("HiddenBase", BridgeSurface.hiddenDeclaration(InheritedBridge.class.getMethod("hiddenUnmarked"))
                .getDeclaringClass().getSimpleName());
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
