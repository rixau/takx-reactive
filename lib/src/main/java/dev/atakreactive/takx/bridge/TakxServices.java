package dev.atakreactive.takx.bridge;

import gov.takx.api.configuration.IProgramEnvironment;

import javax.swing.SwingUtilities;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The one way bridge domains reach TAKX's services (#44): the program environment the plugin passed to
 * {@code new TakxBridge(env)}, and any other service by type through a {@link Lookup} (in TAKX, CDI:
 * {@link CdiLookup}). Resolved on the EDT, on first use, and cached for the bridge's life; a domain never looks a
 * service up itself. Tests build it with fakes ({@link #withFakes}).
 */
final class TakxServices
{
    /** Finds a service by type, or returns null if there is none. Called on the EDT. */
    interface Lookup
    {
        Object find(Class<?> type);
    }

    /** A service TAKX doesn't provide (or a lookup that failed). */
    static final class Unavailable extends RuntimeException
    {
        Unavailable(String message, Throwable cause)
        {
            super(message, cause);
        }
    }

    private final IProgramEnvironment env;
    private final Lookup lookup;
    private final Map<Class<?>, Object> cache = new ConcurrentHashMap<>();

    TakxServices(IProgramEnvironment env, Lookup lookup)
    {
        this.env = env;
        this.lookup = Objects.requireNonNull(lookup, "lookup");
    }

    /** TAKX's services through CDI ({@link CdiLookup}). */
    static TakxServices of(IProgramEnvironment env)
    {
        return new TakxServices(env, new CdiLookup());
    }

    /** Only the given services (tests). {@code env} may be null. */
    static TakxServices withFakes(IProgramEnvironment env, Map<Class<?>, Object> services)
    {
        final Map<Class<?>, Object> copy = Map.copyOf(services);
        return new TakxServices(env, copy::get);
    }

    /** The program environment the bridge was built with; null only in tests. Any thread. */
    IProgramEnvironment env()
    {
        return env;
    }

    /** The service of {@code type}. EDT only. Throws {@link Unavailable} if TAKX has none. */
    <T> T get(Class<T> type)
    {
        return find(type).orElseThrow(() -> new Unavailable("no TAKX service " + type.getName(), null));
    }

    /** The service of {@code type}, if TAKX has one. EDT only; the first successful lookup is cached. */
    <T> Optional<T> find(Class<T> type)
    {
        if (!SwingUtilities.isEventDispatchThread())
        {
            throw new IllegalStateException("TAKX services are resolved on the EDT (" + type.getName() + ")");
        }
        if (type.isInstance(env)) return Optional.of(type.cast(env));
        final Object cached = cache.get(type);
        if (cached != null) return Optional.of(type.cast(cached));
        final Object found;
        try
        {
            found = lookup.find(type);
        } catch (RuntimeException | LinkageError e)
        {
            throw new Unavailable("lookup of " + type.getName() + " failed: " + e, e);
        }
        if (found == null) return Optional.empty();
        cache.put(type, found);
        return Optional.of(type.cast(found));
    }
}
