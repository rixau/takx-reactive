package dev.atakreactive.takx.example.perf;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The stress sets' map item batch deadline for one session (#382 item 4, #390): {@link #apply} sets
 * {@code DEADLINE_MS} through a {@link Knob} ({@link DeadlineOverride} in a session) and {@link #restore} puts the old
 * one back. The deadline it replaced is kept the moment it is set, before anything checks the result, so a restore in
 * a {@code finally} undoes it even when {@link #apply} itself failed afterwards.
 */
public final class SessionDeadline
{
    /** The map item stream's deadline. */
    public interface Knob
    {
        /** The debounce and the deadline now, in ms. */
        long[] read() throws Exception;

        /** Sets the deadline; returns the one it replaced. */
        long set(long deadlineMs) throws Exception;
    }

    /** The real knob: {@link DeadlineOverride}. A named class (TAKX's Jandex indexer refuses some anonymous ones). */
    public static final class Reflective implements Knob
    {
        @Override
        public long[] read() throws Exception
        {
            return DeadlineOverride.read();
        }

        @Override
        public long set(long deadlineMs) throws Exception
        {
            return DeadlineOverride.set(deadlineMs);
        }
    }

    private final Knob knob;
    /** The deadline {@link #apply} replaced; -1: nothing set. */
    private long toRestore = -1;

    public SessionDeadline(Knob knob)
    {
        this.knob = knob;
    }

    /**
     * Sets the deadline to {@code deadlineMs} (0: leaves the library's) and returns the stream's timing for the JSON
     * ({@code debounceMs}, {@code libraryDeadlineMs}, {@code deadlineMs}, {@code overridden}). Throws
     * {@link AssertionError} if the deadline read back isn't the one set; {@link #restore} still undoes the set.
     */
    public Map<String, Object> apply(long deadlineMs) throws Exception
    {
        final long[] before = knob.read();
        final Map<String, Object> t = new LinkedHashMap<>();
        t.put("debounceMs", before[0]);
        t.put("libraryDeadlineMs", before[1]);
        if (deadlineMs > 0)
        {
            final long was = knob.set(deadlineMs);
            if (toRestore < 0) toRestore = was;
            final long now = knob.read()[1];
            if (now != deadlineMs) throw new AssertionError("the deadline override did not take: " + now + " ms");
        }
        t.put("deadlineMs", knob.read()[1]);
        t.put("overridden", deadlineMs > 0);
        return t;
    }

    /** Puts back the deadline {@link #apply} replaced, if it set one; returns it, or -1. Once. */
    public long restore() throws Exception
    {
        final long was = toRestore;
        if (was < 0) return -1;
        knob.set(was);
        toRestore = -1;
        return was;
    }
}
