package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Custom bridge names (#10): validation, reserved names, duplicates and per-panel registries. No JavaFX. */
class BridgeNamesTest
{
    private final BridgeNames names = new BridgeNames();

    @Test
    void validIdentifiersAreAccepted()
    {
        for (String n : List.of("myPlugin", "_myPlugin", "$api", "a", "plugin_2", "A$b_C9", "atak", "_atakx", "takx",
                "Takx", "_Takx", "x".repeat(64)))
        {
            assertNull(BridgeNames.problem(n), n);
        }
    }

    @Test
    void namesThatAreNotJsIdentifiersAreRejected()
    {
        for (String n : List.of("", "2plugin", "my-plugin", "my.plugin", "my plugin", "plügin", "a b", "a;b",
                "window.x", "x".repeat(65), "\u0000"))
        {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> names.add(n, new NamedBridge("x")), n);
            assertTrue(e.getMessage().contains("JS identifier"), e.getMessage());
        }
    }

    @Test
    void runtimeGlobalsAreReserved()
    {
        for (String n : List.of("_takx", "_takxPanel", "__atakBridge", "_atak"))
        {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> names.add(n, new NamedBridge("x")), n);
            assertTrue(e.getMessage().contains("reserved"), e.getMessage());
        }
        // Kept in step with the injector's own globals.
        assertTrue(BridgeNames.RUNTIME_GLOBALS.containsAll(List.of(BridgeInjector.BRIDGE_GLOBAL,
                BridgeInjector.PANEL_GLOBAL, BridgeInjector.EVENT_GLOBAL)));
    }

    @Test
    void runtimeNamespacesAreReserved()
    {
        for (String n : List.of("_takxFoo", "_takxready", "__takx", "__takxBridge", "__atak", "__atakFoo"))
        {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> names.add(n, new NamedBridge("x")), n);
            assertTrue(e.getMessage().contains("reserved"), e.getMessage());
        }
    }

    @Test
    void jsReservedWordsAndBrowserGlobalsAreRejected()
    {
        for (String n : List.of("class", "this", "undefined", "eval", "window", "self", "top", "document", "location",
                "console", "fetch", "localStorage", "JSON", "Object", "Promise", "setTimeout", "addEventListener", "name"))
        {
            assertThrows(IllegalArgumentException.class, () -> names.add(n, new NamedBridge("x")), n);
        }
    }

    /** window's prototype is immutable: setMember("__proto__") throws on the FX thread. Refused up front. */
    @Test
    void objectPrototypeMembersAreRejected()
    {
        for (String n : List.of("__proto__", "constructor", "toString", "valueOf", "hasOwnProperty", "isPrototypeOf",
                "propertyIsEnumerable", "toLocaleString", "__defineGetter__", "__defineSetter__", "__lookupGetter__",
                "__lookupSetter__"))
        {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> names.add(n, new NamedBridge("x")), n);
            assertTrue(e.getMessage().contains("Object.prototype"), e.getMessage());
        }
        assertThrows(IllegalArgumentException.class,
                () -> new BridgeInjector("p", new TestBridge(), Map.of("__proto__", new NamedBridge("x"))));
    }

    @Test
    void aSecondBridgeWithTheSameNameThrowsAndTheFirstIsKept()
    {
        final NamedBridge first = new NamedBridge("first");
        names.add("myPlugin", first);
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> names.add("myPlugin", new NamedBridge("second")));
        assertTrue(e.getMessage().contains("already registered"), e.getMessage());
        assertSame(first, names.snapshot().get("myPlugin"));
        assertEquals(1, names.snapshot().size());
        // Same object twice, too: still a duplicate name.
        assertThrows(IllegalArgumentException.class, () -> names.add("myPlugin", first));
    }

    @Test
    void namesAreCaseSensitiveAndKeepRegistrationOrder()
    {
        names.add("zeta", new NamedBridge("z"));
        names.add("Zeta", new NamedBridge("Z"));
        names.add("alpha", new NamedBridge("a"));
        assertEquals(List.of("zeta", "Zeta", "alpha"), List.copyOf(names.snapshot().keySet()));
    }

    /** The name is the one given: the class name (which minification renames) plays no part. */
    @Test
    void theNameIsNeverDerivedFromTheClass()
    {
        names.add("custom", new NamedBridge("x"));
        assertEquals(List.of("custom"), List.copyOf(names.snapshot().keySet()));
    }

    @Test
    void bridgesMustBeNamedPublicClasses()
    {
        assertThrows(IllegalArgumentException.class, () -> names.add("anon", new Object()
        {
            @SuppressWarnings("unused")
            public String who()
            {
                return "anon";
            }
        }));
        final Runnable lambda = () -> { };
        assertThrows(IllegalArgumentException.class, () -> names.add("lambda", lambda));
        assertThrows(IllegalArgumentException.class, () -> names.add("hidden", new Hidden()));
        assertThrows(NullPointerException.class, () -> names.add("nothing", null));
        assertThrows(NullPointerException.class, () -> names.add(null, new NamedBridge("x")));
        assertTrue(names.snapshot().isEmpty());
    }

    private static final class Hidden
    {
    }

    /** Each panel has its own registry: the same name on two is two separate objects, and neither throws. */
    @Test
    void eachPanelHasItsOwnRegistry()
    {
        final BridgeNames panelA = new BridgeNames();
        final BridgeNames panelB = new BridgeNames();
        final NamedBridge a = new NamedBridge("a");
        final NamedBridge b = new NamedBridge("b");
        panelA.add("shared", a);
        panelB.add("shared", b);
        assertSame(a, panelA.snapshot().get("shared"));
        assertSame(b, panelB.snapshot().get("shared"));
        assertNotSame(panelA.snapshot().get("shared"), panelB.snapshot().get("shared"));
    }

    @Test
    void snapshotIsACopy()
    {
        names.add("one", new NamedBridge("1"));
        final Map<String, Object> s = names.snapshot();
        names.add("two", new NamedBridge("2"));
        assertEquals(1, s.size());
        assertThrows(UnsupportedOperationException.class, () -> s.put("x", new NamedBridge("x")));
    }

    /** The public entry point: ReactivePanel.Builder.addBridge validates at registration time, before build(). */
    @Test
    void builderRejectsBadNamesAtRegistration()
    {
        final ReactivePanel.Builder b = ReactivePanel.builder("names-plugin", BridgeNamesTest.class);
        assertThrows(IllegalArgumentException.class, () -> b.addBridge("_takx", new NamedBridge("x")));
        assertThrows(IllegalArgumentException.class, () -> b.addBridge("my-plugin", new NamedBridge("x")));
        b.addBridge("myPlugin", new NamedBridge("x"));
        assertThrows(IllegalArgumentException.class, () -> b.addBridge("myPlugin", new NamedBridge("y")));
        assertThrows(IllegalArgumentException.class, () -> b.panelName("Bad Name"));
    }

    /** The injector re-checks names it is given directly. */
    @Test
    void injectorRefusesReservedNames()
    {
        assertThrows(IllegalArgumentException.class,
                () -> new BridgeInjector("p", new TestBridge(), Map.of("_atak", new NamedBridge("x"))));
    }
}
