package dev.atakreactive.takx.runtime;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

/**
 * The version of the takx-reactive bridge jar ({@code dev.atakreactive:takx-bridge}) an app plugin carries, read
 * through the plugin's own class loader (#188). The version handshake for a panel without a
 * {@link PanelBridge} core bridge: every plugin built with the scaffold or the Gradle setup merges the bridge jar into
 * its own jar, and compiles against the runtime of that same version, whether or not it registers {@code TakxBridge}.
 * <p>
 * It reads {@code dev.atakreactive.takx.bridge.BridgeInfo.VERSION}, the value {@code TakxBridge.getBridgeVersion()}
 * returns, so a panel is checked against the same version with or without its core bridge.
 */
final class BridgeJarVersion
{
    /**
     * The bridge jar's build-identity class ({@code lib/}); public, with a public {@code VERSION}. The Gradle plugin
     * relocates the runtime to {@code <p>.runtime} and the bridge to {@code <p>.bridge} (#303), so the name is built
     * from this class's own package at run time: it survives relocation even if a string constant were missed (#300).
     */
    static final String BRIDGE_INFO_CLASS = bridgeInfoClass(BridgeJarVersion.class.getPackageName());

    private BridgeJarVersion()
    {
    }

    /** The bridge's {@code BridgeInfo} next to a runtime in {@code runtimePackage} ({@code <p>.runtime}). */
    static String bridgeInfoClass(String runtimePackage)
    {
        final String suffix = ".runtime";
        final String base = runtimePackage.endsWith(suffix)
                ? runtimePackage.substring(0, runtimePackage.length() - suffix.length()) : runtimePackage;
        return base + ".bridge.BridgeInfo";
    }

    /**
     * The bridge jar's version as {@code loader} sees it, or null if {@code loader} has no bridge jar. A jar that has
     * the class but no readable {@code VERSION} returns {@code "unreadable (...)"}, which the check refuses, as it does
     * an unreadable {@link PanelBridge#getBridgeVersion()}.
     */
    static String of(ClassLoader loader)
    {
        return of(loader, BRIDGE_INFO_CLASS);
    }

    /** {@link #of(ClassLoader)} for another class name (tests). */
    static String of(ClassLoader loader, String className)
    {
        if (loader == null) return null;
        final Class<?> c;
        try
        {
            c = Class.forName(className, true, loader);
        } catch (ClassNotFoundException | NoClassDefFoundError e)
        {
            return null;
        } catch (LinkageError | RuntimeException e)
        {
            return "unreadable (" + e + ")";
        }
        try
        {
            final Field f = c.getField("VERSION");
            if (!Modifier.isStatic(f.getModifiers()) || f.getType() != String.class)
            {
                return "unreadable (" + className + ".VERSION is not a static String)";
            }
            final Object v = f.get(null);
            return v == null ? RuntimeCompatibility.UNKNOWN : (String) v;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e)
        {
            return "unreadable (" + e + ")";
        }
    }
}
