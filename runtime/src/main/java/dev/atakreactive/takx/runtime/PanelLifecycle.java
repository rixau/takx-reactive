package dev.atakreactive.takx.runtime;

import java.util.Objects;

/**
 * The pause/resume/destroy state machine of a {@link ReactivePanel} (spec BHV-HI-24, atak-reactive PR #59):
 * <b>detaching pauses, only the host destroys.</b>
 * <ul>
 *   <li>The panel is <i>active</i> while it is showing, the host wants it resumed, and it isn't destroyed.</li>
 *   <li>{@link #showing(boolean)} reports TAKX moving the panel (flap collapse, pop-out reparenting, dock
 *   rearranging). Losing the window pauses; getting it back resumes. It never changes the host's intent, so a
 *   pause forced by a detach is not remembered as a wish to stay paused.</li>
 *   <li>{@link #hostPause()} / {@link #hostResume()} record the host's intent (default: resumed). While the host
 *   wants the panel paused, detaching and re-attaching it reports nothing.</li>
 *   <li>{@link #destroy()} is terminal and idempotent. Nothing but the host calls it.</li>
 *   <li>Before the panel has been shown for the first time it is neither active nor paused: the page loads and
 *   receives events, but no pause or resume has happened yet (a first show is reported as a resume).</li>
 * </ul>
 * Transitions are reported to {@link Effects} exactly once each, so a detach and re-attach gives exactly one
 * pause and one resume, however many hierarchy events Swing fires on the way.
 * <p>
 * Not thread-safe: the owner calls it on one thread (the EDT for {@link ReactivePanel}). It knows nothing about
 * Swing or JavaFX, so it is unit-tested on its own.
 */
final class PanelLifecycle
{
    /** What caused a transition. */
    enum Cause
    {
        /** TAKX added the panel to a window, or showed its window (first show, flap opened, re-docked). */
        ATTACH,
        /** TAKX took the panel off screen (flap collapsed, reparented for pop-out, removed). */
        DETACH,
        /** The host called {@code pause()} / {@code resume()}. */
        HOST
    }

    /** The panel's state as seen from outside. */
    enum State
    {
        /** Created, never shown yet. Events are delivered. */
        NEW,
        ACTIVE,
        PAUSED,
        DESTROYED
    }

    /** Receives each transition once, in order. */
    interface Effects
    {
        void paused(Cause cause);

        void resumed(Cause cause);

        void destroyed();
    }

    private final Effects effects;
    private boolean showing;
    private boolean everShown;
    private boolean hostResumed = true;
    private boolean destroyed;
    private boolean active;
    private int pauses;
    private int resumes;

    PanelLifecycle(Effects effects)
    {
        this.effects = Objects.requireNonNull(effects, "effects");
    }

    /** TAKX showed or hid the panel. Repeats of the current value are ignored. */
    void showing(boolean nowShowing)
    {
        if (destroyed || nowShowing == showing) return;
        showing = nowShowing;
        if (nowShowing) everShown = true;
        update(nowShowing ? Cause.ATTACH : Cause.DETACH);
    }

    /** The host wants the panel paused (for example, it hides its own tab). Recorded as the host's intent. */
    void hostPause()
    {
        if (destroyed) return;
        hostResumed = false;
        update(Cause.HOST);
    }

    /** The host wants the panel running again. It resumes once it is also showing. */
    void hostResume()
    {
        if (destroyed) return;
        hostResumed = true;
        update(Cause.HOST);
    }

    /** Terminal. Returns false if the panel was already destroyed (the call did nothing). */
    boolean destroy()
    {
        if (destroyed) return false;
        destroyed = true;
        active = false;
        effects.destroyed();
        return true;
    }

    private void update(Cause cause)
    {
        final boolean shouldRun = showing && hostResumed;
        if (shouldRun == active) return;
        active = shouldRun;
        if (shouldRun)
        {
            resumes++;
            effects.resumed(cause);
        } else
        {
            pauses++;
            effects.paused(cause);
        }
    }

    State state()
    {
        if (destroyed) return State.DESTROYED;
        if (active) return State.ACTIVE;
        // Never shown and never paused by the host: still loading, not paused.
        if (!everShown && hostResumed) return State.NEW;
        return State.PAUSED;
    }

    /** True while events are held back: paused, or destroyed. */
    boolean eventsBlocked()
    {
        final State s = state();
        return s == State.PAUSED || s == State.DESTROYED;
    }

    boolean showing()
    {
        return showing;
    }

    /** The host's last intent; a detach never changes it. */
    boolean hostResumed()
    {
        return hostResumed;
    }

    int pauses()
    {
        return pauses;
    }

    int resumes()
    {
        return resumes;
    }
}
