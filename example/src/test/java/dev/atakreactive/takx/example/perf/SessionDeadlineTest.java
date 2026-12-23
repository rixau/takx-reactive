package dev.atakreactive.takx.example.perf;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** #390: whatever the session's deadline override set is put back, even when its "did it take" check failed. */
class SessionDeadlineTest
{
    /** The stream's deadline as a field; {@code takes} false: a set doesn't show in the next read. */
    static final class Knob implements SessionDeadline.Knob
    {
        long debounce = 100;
        long deadline = 300;
        boolean takes = true;
        private long shown = -1;

        @Override
        public long[] read()
        {
            return new long[] {debounce, shown >= 0 ? shown : deadline};
        }

        @Override
        public long set(long ms)
        {
            final long was = deadline;
            deadline = ms;
            shown = takes ? -1 : was;
            return was;
        }
    }

    @Test
    void aFailedOverrideIsStillRestored() throws Exception
    {
        final Knob k = new Knob();
        k.takes = false;
        final SessionDeadline d = new SessionDeadline(k);
        final AssertionError e = assertThrows(AssertionError.class, () -> d.apply(150));
        assertTrue(e.getMessage().contains("did not take"), e.getMessage());
        assertEquals(150, k.deadline, "the set went through (the stand-in only hides it from the read)");
        assertEquals(300, d.restore());
        assertEquals(300, k.deadline, "the deadline wasn't restored after the failed check");
        assertEquals(-1, d.restore(), "restored twice");
    }

    @Test
    void aGoodOverrideIsRestoredAndNoOverrideTouchesNothing() throws Exception
    {
        final Knob k = new Knob();
        final SessionDeadline d = new SessionDeadline(k);
        assertEquals(Map.of("debounceMs", 100L, "libraryDeadlineMs", 300L, "deadlineMs", 150L, "overridden", true), d.apply(150));
        assertEquals(150, k.deadline);
        assertEquals(300, d.restore());
        assertEquals(300, k.deadline);

        final SessionDeadline none = new SessionDeadline(k);
        assertEquals(Map.of("debounceMs", 100L, "libraryDeadlineMs", 300L, "deadlineMs", 300L, "overridden", false), none.apply(0));
        assertEquals(-1, none.restore());
        assertEquals(300, k.deadline);
    }

    @Test
    void appliedTwiceRestoresTheOriginal() throws Exception
    {
        final Knob k = new Knob();
        final SessionDeadline d = new SessionDeadline(k);
        d.apply(150);
        d.apply(200);
        assertEquals(300, d.restore());
        assertEquals(300, k.deadline);
    }
}
