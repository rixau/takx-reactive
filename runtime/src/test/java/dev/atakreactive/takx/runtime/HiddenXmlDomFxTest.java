package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The runtime in a class loader that, like TAKX's plugin modules, can't see {@code org.w3c.dom.xpath} (#181).
 *
 * <p>TAKX's module loader doesn't expose the JDK module {@code jdk.xml.dom} to the runtime, and WebKit's
 * {@code DocumentImpl} implements {@code org.w3c.dom.xpath.XPathEvaluator}, so in TAKX {@code WebEngine.getDocument()}
 * can never build the DOM: WebKit's native code prints a {@code NoClassDefFoundError} with {@code printStackTrace()}
 * (TAKX's error.log, on every page load) and returns null. At TAKX's exit the plugin's {@code stop()} destroys the panel,
 * the blanked page fires the same error after TAKX's logging has shut down, and only the JVM's
 * {@code Exception in thread "JavaFX Application Thread"} reaches stderr. So the runtime must never ask for the
 * document, and must not need it to tell whether the page holds the bridge.
 *
 * <p>The whole runtime, JavaFX and this test's classes are loaded again by a child-first loader over the test classpath
 * whose parent hides {@code org.w3c.dom.xpath}, the way the JBoss Modules loader does. It needs a JVM in which JavaFX
 * was never loaded (its native libraries belong to one class loader), so it runs in its own task,
 * {@code hiddenXmlDomTest}; {@code test} excludes it.
 */
class HiddenXmlDomFxTest
{
    /** A class loader that can see the JDK except {@code org.w3c.dom.xpath}, like TAKX's plugin modules. */
    private static final class HideXpath extends ClassLoader
    {
        HideXpath()
        {
            super("hide-org.w3c.dom.xpath", ClassLoader.getPlatformClassLoader());
        }

        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException
        {
            if (name.startsWith("org.w3c.dom.xpath.")) throw new ClassNotFoundException(name + " (hidden, as in TAKX)");
            return super.loadClass(name, resolve);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void loadAndDestroyNeverBuildTheDomAndTheBridgeIsStillSeen() throws Exception
    {
        final String cp = System.getProperty("takxReactive.hiddenXmlDomClasspath");
        assertNotEquals(null, cp, "run in the hiddenXmlDomTest task, which passes the classpath");
        final List<URL> urls = new ArrayList<>();
        for (String e : cp.split(File.pathSeparator)) if (!e.isEmpty()) urls.add(new File(e).toURI().toURL());
        final Map<String, String> r;
        try (URLClassLoader takxLike = new URLClassLoader("takx-like", urls.toArray(new URL[0]), new HideXpath()))
        {
            final Class<?> scenario = Class.forName(HiddenXmlDomScenario.class.getName(), true, takxLike);
            r = (Map<String, String>) scenario.getMethod("run").invoke(null);
        }
        final String err = r.get("stderr");
        // The loader is set up like TAKX, or this test proves nothing.
        assertEquals("false", r.get("xpathVisible"), "org.w3c.dom.xpath is visible to the runtime's loader");
        final Map<String, String> summary = new java.util.LinkedHashMap<>(r);
        summary.remove("stderr");
        assertFalse(err.contains("XPathEvaluator") || err.contains("NoClassDefFoundError"),
                "the runtime made WebKit build the DOM, which can't link without org.w3c.dom.xpath (" + summary + "):\n" + err);
        assertNotEquals("null", r.get("bridgeLocationAfterLoad"), "no bridge location after the load: " + summary);
        // pushState then a hash change: the page still holds the bridge, so the location follows the route.
        assertTrue(r.get("bridgeLocationAfterRoute").endsWith("route-push#/h"),
                "bridgeLocation() didn't follow the SPA route (stuck or dropped): " + summary);
        assertEquals("true", r.get("emitAfterRoute"), "an emit after the route change didn't reach the page: " + summary);
        assertEquals("false", r.get("holdsBridgeAfterDestroy"), "a destroyed panel still holds the bridge: " + summary);
    }
}
