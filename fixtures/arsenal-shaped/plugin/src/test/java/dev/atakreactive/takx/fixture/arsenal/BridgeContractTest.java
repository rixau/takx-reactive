package dev.atakreactive.takx.fixture.arsenal;

import dev.atakreactive.takx.runtime.BridgeMethod;
import dev.atakreactive.takx.runtime.BridgeMethods;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The page's contract (web/src/bridge-contract.json, which the page also checks against the injected objects) is
 * exactly each bridge's {@code @BridgeMethod} methods (#187). This replaced 0.1's workaround (#151): every public
 * method was page API, so a bridge had to keep everything else package-private and this test reflected over
 * {@code getMethods()}. Now a public Java-facing method is fine: the page can't reach it ({@code AuthBridge.sessionToken},
 * and the e2e check {@code unmarked-method-unreachable} proves it in TAKX).
 */
class BridgeContractTest
{
    /** The JS name each bridge is registered under, and its class. */
    private static final Map<String, Class<?>> BRIDGES = Map.of(
            ArsenalShapedPlugin.AUTH_BRIDGE, AuthBridge.class,
            ArsenalShapedPlugin.API_BRIDGE, ApiBridge.class,
            ArsenalShapedPlugin.STORE_BRIDGE, StoreBridge.class);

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
    void eachBridgesPageMethodsAreExactlyItsContract() throws Exception
    {
        for (Map.Entry<String, Set<String>> e : contract().entrySet())
        {
            final Class<?> c = BRIDGES.get(e.getKey());
            assertEquals(e.getValue(), new TreeSet<>(BridgeMethods.exposedBy(c)), e.getKey() + " (" + c.getSimpleName()
                    + ") @BridgeMethod methods");
        }
    }

    /**
     * The long calls are async (#189): the page gets a Promise, and they run on the plugin's bridge threads. 0.1's
     * workaround was a worker pool plus an event (#147).
     */
    @Test
    void theLongCallsAreAsyncAndTheShortOnesAreNot()
    {
        assertEquals(java.util.List.of("fetchImage", "request"), BridgeMethods.asyncBy(ApiBridge.class));
        assertEquals(java.util.List.of("signIn"), BridgeMethods.asyncBy(AuthBridge.class));
        // TakxPlugins refuses the JavaFX thread, and load waits for TAKX's dialog (#231)
        assertEquals(java.util.List.of("install", "installed"), BridgeMethods.asyncBy(StoreBridge.class));
    }

    /** The store's wait for TAKX stays below its install method's own timeout, so the page gets PENDING, not a timeout. */
    @Test
    void theStoresWaitIsBelowItsInstallTimeout()
    {
        assertTrue(StoreBridge.MAX_WAIT_MS + StoreBridge.MARGIN_MS <= StoreBridge.INSTALL_TIMEOUT_MS);
    }

    /** A public method without the mark is not page API: AuthBridge has one on purpose. */
    @Test
    void aPublicUnmarkedMethodIsNotPageApi() throws Exception
    {
        final Method token = AuthBridge.class.getMethod("sessionToken");
        assertTrue(Modifier.isPublic(token.getModifiers()));
        assertFalse(BridgeMethods.exposedBy(AuthBridge.class).contains("sessionToken"));
        assertEquals(java.util.List.of("contract"), BridgeMethods.exposedBy(Mixed.class));
    }

    public static final class Mixed
    {
        @BridgeMethod
        public String contract()
        {
            return "";
        }

        public String helper()
        {
            return "";
        }

        public String field = "";
    }
}
