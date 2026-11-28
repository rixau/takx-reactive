package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.runtime.PanelLifecycle.Cause;
import dev.atakreactive.takx.runtime.PanelLifecycle.State;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The pause/resume/destroy state machine on its own: no TAKX, Swing or JavaFX (spec BHV-HI-24 and BHV-HI-25). */
class PanelLifecycleTest
{
    private final List<String> log = new ArrayList<>();
    private final PanelLifecycle lc = new PanelLifecycle(new PanelLifecycle.Effects()
    {
        @Override
        public void paused(Cause cause)
        {
            log.add("pause:" + cause);
        }

        @Override
        public void resumed(Cause cause)
        {
            log.add("resume:" + cause);
        }

        @Override
        public void destroyed()
        {
            log.add("destroy");
        }
    });

    @Test
    void newPanelIsNeitherPausedNorActiveAndDeliversEvents()
    {
        assertEquals(State.NEW, lc.state());
        assertFalse(lc.eventsBlocked());
        assertEquals(List.of(), log);
    }

    @Test
    void firstShowResumesOnce()
    {
        lc.showing(true);
        lc.showing(true);
        assertEquals(State.ACTIVE, lc.state());
        assertEquals(List.of("resume:ATTACH"), log);
    }

    @Test
    void eachDetachAndReattachIsExactlyOnePauseAndOneResume()
    {
        lc.showing(true);
        log.clear();
        for (int i = 0; i < 3; i++)
        {
            // Swing can report the same showing state more than once while a panel is moved; repeats count once.
            lc.showing(false);
            lc.showing(false);
            assertEquals(State.PAUSED, lc.state());
            assertTrue(lc.eventsBlocked());
            lc.showing(true);
            lc.showing(true);
            assertEquals(State.ACTIVE, lc.state());
        }
        assertEquals(List.of("pause:DETACH", "resume:ATTACH", "pause:DETACH", "resume:ATTACH", "pause:DETACH",
                "resume:ATTACH"), log);
        assertEquals(3, lc.pauses());
        assertEquals(4, lc.resumes());
    }

    @Test
    void detachNeverDestroys()
    {
        lc.showing(true);
        lc.showing(false);
        assertEquals(State.PAUSED, lc.state());
        assertFalse(log.contains("destroy"));
    }

    /** BHV-HI-24: a pause forced by a detach is not recorded as the host's intent. */
    @Test
    void detachPauseIsNotTheHostsIntent()
    {
        lc.showing(true);
        lc.showing(false);
        assertTrue(lc.hostResumed(), "a detach changed the host's intent");
        lc.showing(true);
        assertEquals(State.ACTIVE, lc.state(), "re-attach did not resume");
    }

    /** BHV-HI-24: while the host wants the panel paused, a detach/re-attach leaves it paused and reports nothing. */
    @Test
    void hostPauseSurvivesDetachAndReattach()
    {
        lc.showing(true);
        lc.hostPause();
        assertEquals(List.of("resume:ATTACH", "pause:HOST"), log);
        lc.showing(false);
        lc.showing(true);
        assertEquals(State.PAUSED, lc.state());
        assertEquals(List.of("resume:ATTACH", "pause:HOST"), log);
        lc.hostResume();
        assertEquals(State.ACTIVE, lc.state());
        assertEquals(List.of("resume:ATTACH", "pause:HOST", "resume:HOST"), log);
    }

    @Test
    void hostResumeWhileOffScreenWaitsForTheNextShow()
    {
        lc.showing(true);
        lc.hostPause();
        lc.showing(false);
        lc.hostResume();
        assertEquals(State.PAUSED, lc.state());
        lc.showing(true);
        assertEquals(State.ACTIVE, lc.state());
        assertEquals(List.of("resume:ATTACH", "pause:HOST", "resume:ATTACH"), log);
    }

    /** BHV-HI-25's TAKX form: a host pause before the panel is ever shown holds; showing it doesn't resume it. */
    @Test
    void hostPauseBeforeFirstShowHolds()
    {
        lc.hostPause();
        assertEquals(State.PAUSED, lc.state());
        assertTrue(lc.eventsBlocked());
        lc.showing(true);
        assertEquals(State.PAUSED, lc.state());
        lc.hostResume();
        assertEquals(State.ACTIVE, lc.state());
        assertEquals(List.of("resume:HOST"), log);
    }

    @Test
    void repeatedHostCallsReportOnce()
    {
        lc.showing(true);
        lc.hostPause();
        lc.hostPause();
        lc.hostResume();
        lc.hostResume();
        assertEquals(List.of("resume:ATTACH", "pause:HOST", "resume:HOST"), log);
    }

    @Test
    void destroyIsIdempotentAndTerminal()
    {
        lc.showing(true);
        assertTrue(lc.destroy());
        assertFalse(lc.destroy());
        assertEquals(State.DESTROYED, lc.state());
        assertTrue(lc.eventsBlocked());
        lc.showing(false);
        lc.showing(true);
        lc.hostPause();
        lc.hostResume();
        assertEquals(State.DESTROYED, lc.state());
        assertEquals(List.of("resume:ATTACH", "destroy"), log);
    }

    @Test
    void destroyWhileNewOrPausedIsFine()
    {
        assertTrue(lc.destroy());
        assertEquals(List.of("destroy"), log);
        final List<String> other = new ArrayList<>();
        final PanelLifecycle p = new PanelLifecycle(new PanelLifecycle.Effects()
        {
            public void paused(Cause c)
            {
                other.add("pause");
            }

            public void resumed(Cause c)
            {
                other.add("resume");
            }

            public void destroyed()
            {
                other.add("destroy");
            }
        });
        p.showing(true);
        p.showing(false);
        p.destroy();
        assertEquals(List.of("resume", "pause", "destroy"), other);
    }
}
