package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URLClassLoader;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The version handshake without a {@link PanelBridge} core bridge (#188): the runtime reads the version of the
 * takx-reactive bridge jar the plugin carries through the plugin's class loader. No WebView.
 */
class BridgeJarVersionTest
{
    /** Shaped like lib/'s BridgeInfo. */
    public static final class Info
    {
        public static final String VERSION = "0.2.7";
    }

    public static final class NullVersion
    {
        public static final String VERSION = null;
    }

    public static final class InstanceField
    {
        public final String VERSION = "0.2.0";
    }

    public static final class NoField
    {
    }

    private static final ClassLoader TEST = BridgeJarVersionTest.class.getClassLoader();

    private static String of(Class<?> c)
    {
        return BridgeJarVersion.of(TEST, c.getName());
    }

    @Test
    void readsVersionThroughThePluginsClassLoader()
    {
        assertEquals("0.2.7", of(Info.class));
        assertEquals(RuntimeCompatibility.UNKNOWN, of(NullVersion.class));
    }

    @Test
    void aLoaderWithoutTheBridgeJarHasNoVersion()
    {
        assertNull(BridgeJarVersion.of(TEST, "dev.atakreactive.takx.bridge.NoSuchClass"));
        assertNull(BridgeJarVersion.of(null));
        // The runtime's own test class path has no bridge jar: every other runtime test panel skips the check.
        assertNull(BridgeJarVersion.of(TEST));
    }

    @Test
    void aBridgeInfoWithoutAReadableVersionIsUnreadable()
    {
        assertTrue(of(InstanceField.class).startsWith("unreadable ("), of(InstanceField.class));
        assertTrue(of(NoField.class).startsWith("unreadable ("), of(NoField.class));
        assertEquals(RuntimeCompatibility.Status.INCOMPATIBLE, RuntimeCompatibility.check(of(NoField.class)).status());
    }

    /** The real class name, in a loader of its own, as an app plugin's jar carries it. */
    @Test
    void checkCompatibilityUsesTheBridgeJarWithoutACoreBridge(@TempDir Path dir) throws Exception
    {
        try (URLClassLoader other = BridgeJarFixture.loaderWithBridgeJar(dir.resolve("other"), "9.9.0");
             URLClassLoader same = BridgeJarFixture.loaderWithBridgeJar(dir.resolve("same"), ReactiveRuntime.version()))
        {
            assertEquals("9.9.0", BridgeJarVersion.of(other));
            // No core bridge, and a core bridge that isn't a PanelBridge: both read the jar.
            for (Object core : new Object[]{null, new NamedBridge("plain")})
            {
                final RuntimeCompatibility.Result bad = ReactivePanel.checkCompatibility("jar-check", core, other);
                assertEquals(RuntimeCompatibility.Status.INCOMPATIBLE, bad.status());
                assertEquals("9.9.0", bad.bridgeVersion());
                final RuntimeCompatibility.Result good = ReactivePanel.checkCompatibility("jar-check", core, same);
                assertTrue(good.compatible(), good.toString());
                assertEquals(ReactiveRuntime.version(), good.bridgeVersion());
            }
            // A PanelBridge core bridge still decides by its own version, whatever the jar says.
            assertEquals(RuntimeCompatibility.Status.INCOMPATIBLE,
                    ReactivePanel.checkCompatibility("jar-check", new TestPanelBridge("9.9.0"), same).status());
            // Neither: skipped, as before.
            assertEquals(RuntimeCompatibility.Status.SKIPPED,
                    ReactivePanel.checkCompatibility("jar-check", null, TEST).status());
        }
    }

    /**
     * #304 (relocation spike #300): the bridge's BridgeInfo is found next to the runtime's own package at run time,
     * {@code <p>.bridge} beside {@code <p>.runtime}, so a relocated copy reads its own relocated bridge even if a string
     * constant naming the class were missed; likewise the panel test hook.
     */
    @Test
    void classNamesComeFromTheRuntimesOwnPackage()
    {
        assertEquals("takxr.my_plugin.bridge.BridgeInfo", BridgeJarVersion.bridgeInfoClass("takxr.my_plugin.runtime"));
        assertEquals("dev.atakreactive.takx.bridge.BridgeInfo",
                BridgeJarVersion.bridgeInfoClass(BridgeJarVersion.class.getPackageName()));
        assertEquals(BridgeJarVersion.bridgeInfoClass(BridgeJarVersion.class.getPackageName()),
                BridgeJarVersion.BRIDGE_INFO_CLASS);
        assertEquals(TestHookGate.class.getPackageName() + ".PanelTestHook", TestHookGate.IMPL);
    }
}
