package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.javafx.PluginClaim;
import dev.atakreactive.takx.javafx.TakxJavaFx;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * This runtime copy's link to the JavaFX host, {@code plugin.takx-reactive-javafx} (#298, #304). Every plugin bundles
 * its own copy of the runtime; JavaFX and the state that must be one per JVM (the WebKit console listener, the
 * navigation hook, host-event routing, plugin ids and panel counts) live in the host, which this copy reaches through
 * {@link TakxJavaFx}'s additive API ({@code javafx-host/api/host-api.txt}).
 * <p>
 * <b>API level.</b> The copy needs {@link #REQUIRED_API} ({@code RuntimeBuildInfo.HOST_API}, also in the jar manifest
 * as {@code TAKX-Reactive-JavaFX-Api}). Before it calls anything of a level above 1 it checks
 * {@link TakxJavaFx#apiLevel()}: a host that is too old gets "JavaFX host too old" ({@link VersionErrorPage}) instead
 * of a {@code NoSuchMethodError} in the middle of a panel. A host whose classes can't be linked at all reads as
 * {@link #NO_HOST}.
 * <p>
 * <b>Plugin ids.</b> Each id this copy speaks as (a panel's owner, a {@link HostEvents} handle's plugin id) is claimed
 * from the host before its first panel or handle, with a key only this copy holds: a private object made here, never
 * handed out, that lives as long as the copy's class loader (#302 review). Another plugin can't get the claim back,
 * even through a class of this copy, and the claim ends by itself when the copy's loader is collected. TAKX's
 * stop/start of a plugin keeps its loader, so a restarted plugin gets its own open claim back (the host's claim is
 * idempotent for the same key); the copy never closes a claim itself. One key per id rather than one per copy: a
 * plugin may run panels under more than one id (the example's check panels do), and in 0.2 every plugin could.
 * <p>
 * Any thread.
 */
final class JavaFxHost
{
    /** The lowest host API level this runtime calls. */
    static final int REQUIRED_API = RuntimeBuildInfo.HOST_API;
    /** {@link #installedApi()} when the host's classes can't be linked (no host, or not visible to this plugin). */
    static final int NO_HOST = -1;
    static final String INSTALL_HINT = "run `takx-reactive install-runtime`";

    private static volatile int installed = Integer.MIN_VALUE; // not read yet
    private static volatile String linkError;

    /** Private claim keys, one per plugin id; never leave this class. Guarded by {@link #claimKeys}. */
    private static final Map<String, Object> claimKeys = new HashMap<>();
    private static final Map<String, PluginClaim> claims = new ConcurrentHashMap<>();

    private JavaFxHost()
    {
    }

    /** The host's API level, or {@link #NO_HOST} if its classes can't be linked. Read once per copy. */
    static int installedApi()
    {
        int v = installed;
        if (v != Integer.MIN_VALUE) return v;
        try
        {
            v = TakxJavaFx.apiLevel();
        } catch (LinkageError e)
        {
            linkError = e.toString();
            v = NO_HOST;
        }
        installed = v;
        return v;
    }

    /** True if the host is there and provides at least {@link #REQUIRED_API}. */
    static boolean usable()
    {
        return installedApi() >= REQUIRED_API;
    }

    /** Why this copy can't run on the installed host, or null if it can. */
    static String problem()
    {
        return problem(REQUIRED_API, installedApi());
    }

    /** The message for a runtime needing {@code required} on a host that provides {@code installed}; null if fine. */
    static String problem(int required, int installed)
    {
        if (installed >= required) return null;
        if (installed == NO_HOST)
        {
            return "JavaFX host not found: this plugin needs plugin.takx-reactive-javafx (API " + required + ") in "
                    + "TAKX, and its classes can't be loaded" + (linkError == null ? "" : " (" + linkError + ")")
                    + ". " + capitalized(INSTALL_HINT) + " and restart TAKX.";
        }
        return "JavaFX host too old: needs API " + required + ", installed " + installed + ", " + INSTALL_HINT + ".";
    }

    private static String capitalized(String s)
    {
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** The installed host's version, or null if it can't be read. */
    static String hostVersion()
    {
        if (installedApi() < 1) return null;
        try
        {
            return TakxJavaFx.hostVersion();
        } catch (LinkageError | RuntimeException e)
        {
            return null;
        }
    }

    /** @throws IllegalStateException the host is missing or too old; the message says what to do */
    static void requireUsable()
    {
        final String p = problem();
        if (p != null) throw new IllegalStateException(p);
    }

    /**
     * This copy's claim on {@code pluginId}, claimed now if it isn't yet (or no longer is). Call it before the id's
     * first panel or handle.
     *
     * @throws IllegalStateException    the host is missing or too old, or another plugin holds the id
     * @throws IllegalArgumentException the id breaks the plugin-id rule
     */
    static PluginClaim claim(String pluginId)
    {
        final PluginClaim c = claims.get(pluginId);
        if (c != null && c.isOpen()) return c;
        requireUsable();
        synchronized (claimKeys)
        {
            final PluginClaim again = claims.get(pluginId);
            if (again != null && again.isOpen()) return again;
            final Object key = claimKeys.computeIfAbsent(pluginId, k -> new Object());
            final PluginClaim claim = TakxJavaFx.claimPlugin(pluginId, key);
            claims.put(pluginId, claim);
            return claim;
        }
    }
}
