package dev.atakreactive.takx.runtime;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;

/**
 * Whether the panel test hook (#150) starts. The hook lets a test outside the page list a TAKX's panels and run script
 * in, read and click them; it exists only in the dev runtime ({@code takx-runtime-dev}).
 * <p>
 * It is asked for with the system property {@code takx.reactive.testHook=<dir>} or the environment variable
 * {@code TAKX_REACTIVE_TEST_HOOK=<dir>} (the property wins): the session's hook directory. Each dev runtime copy (one
 * per plugin since #304) puts its own hook, a Unix socket and its {@code hook.json} (socket path and token), in
 * {@code <dir>/plugins/<pluginId>/}, named for the plugin of the copy's first panel (#306), so two dev-built plugins in
 * one TAKX never share a socket. {@code scripts/takx-session.sh} sets the variable for the TAKX it starts.
 * <p>
 * <b>A release build refuses it</b>: it logs one line naming the setting and opens nothing. The hook's classes
 * ({@code PanelTestHook}, from {@code src/devOnly/java}) aren't even in the release jar ({@code checkBuildStamps}
 * checks that), so a stray setting on a fielded TAKX can't open a socket. A dev build starts the hook once, on a
 * thread of its own (never the EDT that creates the first panel), with the copy's first panel whose plugin id was
 * claimed.
 */
final class TestHookGate
{
    static final String PROPERTY = "takx.reactive.testHook";
    static final String ENV = "TAKX_REACTIVE_TEST_HOOK";
    /**
     * The hook's implementation, compiled into dev builds only. Built from this class's own package at run time, so
     * it names the hook of this runtime copy wherever the Gradle plugin relocated it (#300, #304), even if a string
     * constant were missed.
     */
    static final String IMPL = TestHookGate.class.getPackageName() + ".PanelTestHook";

    enum Outcome
    {
        /** Neither the property nor the variable is set. */
        NOT_ASKED,
        /** Asked for in a release build: logged, nothing opened. */
        REFUSED,
        /** A dev build: the hook is starting (or failed to; its own thread logs why). */
        STARTING,
        /** A dev build that started the hook already. */
        ALREADY_STARTED,
        /** A dev build without the hook's classes (should not happen; logged). */
        UNAVAILABLE
    }

    private static final AtomicBoolean started = new AtomicBoolean();

    private TestHookGate()
    {
    }

    /**
     * Called by {@link ReactiveRuntime#startTestHook} with the owner of each panel, once that owner's id is claimed;
     * only the first call that finds the hook asked for starts it (once per runtime copy). Any thread; never waits.
     */
    static Outcome startIfAsked(String plugin)
    {
        return start(RuntimeBuildInfo.RELEASE, System::getProperty, System::getenv, plugin);
    }

    /**
     * @param release true in a release build: never starts the hook
     * @param props   system properties ({@code System::getProperty})
     * @param env     environment ({@code System::getenv})
     * @param plugin  the plugin the hook is named for: its directory is {@code <dir>/plugins/<plugin>/} (#306)
     */
    static Outcome start(boolean release, UnaryOperator<String> props, UnaryOperator<String> env, String plugin)
    {
        String dir = props.apply(PROPERTY);
        String from = "-D" + PROPERTY;
        if (dir == null || dir.isBlank())
        {
            dir = env.apply(ENV);
            from = ENV;
        }
        if (dir == null || dir.isBlank()) return Outcome.NOT_ASKED;
        if (release)
        {
            ReactiveRuntime.log.warn("[takx-reactive] {} is set but this runtime is a release build: the panel test "
                    + "hook exists only in takx-runtime-dev, so nothing is opened", from);
            return Outcome.REFUSED;
        }
        if (!started.compareAndSet(false, true)) return Outcome.ALREADY_STARTED;
        try
        {
            Class.forName(IMPL, true, TestHookGate.class.getClassLoader())
                    .getDeclaredMethod("startInBackground", String.class, String.class, String.class)
                    .invoke(null, dir, from, plugin);
            return Outcome.STARTING;
        } catch (ReflectiveOperationException | LinkageError e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] {} is set but this dev runtime has no panel test hook", from, e);
            return Outcome.UNAVAILABLE;
        }
    }
}
