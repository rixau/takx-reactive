package dev.atakreactive.takx.example.perf;

import java.lang.reflect.Field;

/**
 * The batch deadline sweep's knob (#382 item 4): sets the map item stream's deadline ({@code BatchTiming.MAP_ITEMS},
 * 100 ms debounce, 300 ms deadline) for this TAKX process, as atak-reactive's sweep changed
 * {@code MAX_FLUSH_DELAY_MS} (rixau/atak-reactive#41).
 * <p>
 * The library has no setting for it, on purpose: this reaches into the bridge copy bundled in this plugin's jar by
 * reflection (the relocator rewrites the class name below with the jar's own package), and only the perf check sets
 * call it, which exist only in a perf build ({@code -PexamplePerf=true}). {@code Batcher} reads the deadline each time a
 * batch opens, so a change applies from the next batch. The field is an instance field (final, not static), which the
 * JVM lets reflection set and doesn't fold as a constant.
 */
public final class DeadlineOverride
{
    static final String BATCH_TIMING = "dev.atakreactive.takx.bridge.BatchTiming";

    private DeadlineOverride()
    {
    }

    /** The map item stream's debounce and deadline now, in ms. */
    public static long[] read() throws ReflectiveOperationException
    {
        final Object t = mapItems();
        return new long[] {field("debounceMs").getLong(t), field("deadlineMs").getLong(t)};
    }

    /** Sets the map item stream's deadline; returns the one it replaced. At least the debounce. */
    public static long set(long deadlineMs) throws ReflectiveOperationException
    {
        final Object t = mapItems();
        final long debounce = field("debounceMs").getLong(t);
        if (deadlineMs < debounce) throw new IllegalArgumentException("deadline " + deadlineMs + " ms before the debounce " + debounce + " ms");
        final Field f = field("deadlineMs");
        final long was = f.getLong(t);
        f.setLong(t, deadlineMs);
        return was;
    }

    private static Object mapItems() throws ReflectiveOperationException
    {
        final Field f = timing().getDeclaredField("MAP_ITEMS");
        f.setAccessible(true);
        return f.get(null);
    }

    private static Field field(String name) throws ReflectiveOperationException
    {
        final Field f = timing().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Class<?> timing() throws ClassNotFoundException
    {
        return Class.forName(BATCH_TIMING, true, DeadlineOverride.class.getClassLoader());
    }
}
