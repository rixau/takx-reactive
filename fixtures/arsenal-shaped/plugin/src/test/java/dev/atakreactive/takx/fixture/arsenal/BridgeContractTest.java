package dev.atakreactive.takx.fixture.arsenal;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WORKAROUND(#151, removed by #187): every public method of a bridge object is callable from the page, so a public helper silently
 * becomes page API. Until bridges opt methods in, each bridge's public methods must be exactly the page's contract
 * (web/src/bridge-contract.json, which the page also checks against the injected objects), and everything else in a
 * bridge class (constructors, fields, helpers) is package-private or private.
 */
class BridgeContractTest
{
    /** The JS name each bridge is registered under, and its class. */
    private static final Map<String, Class<?>> BRIDGES = Map.of(
            ArsenalShapedPlugin.AUTH_BRIDGE, AuthBridge.class,
            ArsenalShapedPlugin.API_BRIDGE, ApiBridge.class,
            ArsenalShapedPlugin.DOCK_BRIDGE, DockBridge.class);

    private static final Set<String> OBJECT_METHODS = Arrays.stream(Object.class.getMethods()).map(Method::getName)
            .collect(Collectors.toSet());

    static Map<String, Set<String>> contract() throws Exception
    {
        final String text = Files.readString(Path.of(System.getProperty("fixture.contract")));
        final Map<String, Set<String>> out = new LinkedHashMap<>();
        final Matcher m = Pattern.compile("\"([A-Za-z_$][\\w$]*)\"\\s*:\\s*\\[([^\\]]*)\\]").matcher(text);
        while (m.find())
        {
            final Set<String> methods = new TreeSet<>();
            final Matcher s = Pattern.compile("\"([A-Za-z_$][\\w$]*)\"").matcher(m.group(2));
            while (s.find()) methods.add(s.group(1));
            out.put(m.group(1), methods);
        }
        return out;
    }

    @Test
    void theContractNamesEveryRegisteredBridge() throws Exception
    {
        assertEquals(new TreeSet<>(BRIDGES.keySet()), new TreeSet<>(contract().keySet()));
    }

    @Test
    void eachBridgesPublicMethodsAreExactlyItsContract() throws Exception
    {
        for (Map.Entry<String, Set<String>> e : contract().entrySet())
        {
            final Class<?> c = BRIDGES.get(e.getKey());
            assertTrue(Modifier.isPublic(c.getModifiers()) && Modifier.isFinal(c.getModifiers()),
                    c + " must be public (WebKit calls only public classes) and final (no subclass adds API)");
            // Everything callable from the page: public methods, inherited ones included, less Object's.
            final Set<String> callable = Arrays.stream(c.getMethods()).map(Method::getName)
                    .filter(n -> !OBJECT_METHODS.contains(n)).collect(Collectors.toCollection(TreeSet::new));
            assertEquals(e.getValue(), callable, e.getKey() + " (" + c.getSimpleName() + ") public methods");
            for (Method m : c.getMethods())
            {
                if (OBJECT_METHODS.contains(m.getName())) continue;
                assertEquals(String.class, m.getReturnType(), m + " returns a JSON or plain string to the page");
                assertFalse(Modifier.isStatic(m.getModifiers()), m + " is static");
            }
        }
    }

    @Test
    void nothingElseInABridgeIsPublic()
    {
        for (Class<?> c : BRIDGES.values())
        {
            for (Constructor<?> k : c.getDeclaredConstructors())
                assertFalse(Modifier.isPublic(k.getModifiers()), k + " is public");
            for (Field f : c.getDeclaredFields())
                assertFalse(Modifier.isPublic(f.getModifiers()), f + " is public");
            for (Class<?> inner : c.getDeclaredClasses())
                assertFalse(Modifier.isPublic(inner.getModifiers()), inner + " is public");
        }
    }

    /** A package-private helper really is out of the page's reach, and a public one would be caught. */
    @Test
    void theCheckSeesAPublicHelper()
    {
        final Set<String> callable = Arrays.stream(Leaky.class.getMethods()).map(Method::getName)
                .filter(n -> !OBJECT_METHODS.contains(n)).collect(Collectors.toSet());
        assertEquals(Set.of("contract", "helper"), callable);
    }

    public static final class Leaky
    {
        public String contract()
        {
            return "";
        }

        public String helper()
        {
            return "";
        }

        String hidden()
        {
            return "";
        }
    }
}
