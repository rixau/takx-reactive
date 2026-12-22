package dev.atakreactive.takx.example.perf;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Reads the map item stream's start count (its subscriber refcount, spec BHV-MI-18) and whether it is collecting, out
 * of a panel's bridge, for the reload check (#382 item 10). The bridge keeps both package-private; this reads them by
 * reflection, from the perf check sets only (a perf build). Never writes.
 */
public final class StreamProbe
{
    private StreamProbe()
    {
    }

    /** The {@code mapItemsChanged} stream's start count. */
    public static int count(Object bridge) throws ReflectiveOperationException
    {
        final Object stream = stream(bridge);
        final Method m = stream.getClass().getDeclaredMethod("count");
        m.setAccessible(true);
        return (Integer) m.invoke(stream);
    }

    /** Whether the {@code mapItemsChanged} stream is collecting (started and a page attached). */
    public static boolean active(Object bridge) throws ReflectiveOperationException
    {
        final Object stream = stream(bridge);
        final Method m = stream.getClass().getDeclaredMethod("active");
        m.setAccessible(true);
        return (Boolean) m.invoke(stream);
    }

    private static Object stream(Object bridge) throws ReflectiveOperationException
    {
        final Object domains = get(bridge, "domains");
        final Object mapItems = get(domains, "mapItems");
        return get(mapItems, "stream");
    }

    private static Object get(Object o, String name) throws ReflectiveOperationException
    {
        for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass())
        {
            try
            {
                final Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException e)
            {
                // the superclass's
            }
        }
        throw new NoSuchFieldException(name + " in " + o.getClass().getName());
    }
}
