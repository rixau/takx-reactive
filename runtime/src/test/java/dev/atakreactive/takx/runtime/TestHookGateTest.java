package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The panel test hook (#150) exists in dev builds only: a release build refuses the setting and opens nothing, and its
 * jar doesn't contain the hook. Runs in both builds (CI runs the runtime's tests as a dev build, then as a release
 * build); the hook itself is tested in src/devTest (PanelTestHookFxTest), which only a dev build compiles.
 */
class TestHookGateTest
{
    private static final UnaryOperator<String> NONE = k -> null;

    private static UnaryOperator<String> of(String key, String value)
    {
        return Map.of(key, value)::get;
    }

    private static long entries(Path dir) throws Exception
    {
        if (!Files.exists(dir)) return 0;
        try (Stream<Path> s = Files.list(dir))
        {
            return s.count();
        }
    }

    @Test
    void notAskedWithoutThePropertyOrTheVariable()
    {
        assertEquals(TestHookGate.Outcome.NOT_ASKED, TestHookGate.start(true, NONE, NONE, "probe"));
        assertEquals(TestHookGate.Outcome.NOT_ASKED, TestHookGate.start(false, NONE, NONE, "probe"));
        assertEquals(TestHookGate.Outcome.NOT_ASKED, TestHookGate.start(false, of(TestHookGate.PROPERTY, " "),
                of(TestHookGate.ENV, ""), "probe"));
    }

    @Test
    void aReleaseBuildRefusesFromEverySourceAndOpensNothing(@TempDir Path tmp) throws Exception
    {
        final Path dir = tmp.resolve("hook");
        assertEquals(TestHookGate.Outcome.REFUSED, TestHookGate.start(true, of(TestHookGate.PROPERTY, dir.toString()), NONE, "probe"));
        assertEquals(TestHookGate.Outcome.REFUSED, TestHookGate.start(true, NONE, of(TestHookGate.ENV, dir.toString()), "probe"));
        Thread.sleep(300); // a hook would open on a thread of its own
        assertFalse(Files.exists(dir), "a release build must not even create the hook's directory");
        assertEquals(0, entries(tmp));
    }

    /** What ships: the release jar has no hook to start, whatever is set; the dev build has it. */
    @Test
    void theHookIsCompiledIntoDevBuildsOnly(@TempDir Path tmp) throws Exception
    {
        if (RuntimeBuildInfo.RELEASE)
        {
            assertThrows(ClassNotFoundException.class, () -> Class.forName(TestHookGate.IMPL));
            assertThrows(ClassNotFoundException.class, () -> Class.forName(TestHookGate.IMPL + "Dialogs")); // #228
            // The same call ReactiveRuntime.ensureInitialized makes, with the property and the variable set.
            final Path dir = tmp.resolve("hook");
            assertEquals(TestHookGate.Outcome.REFUSED, TestHookGate.start(RuntimeBuildInfo.RELEASE,
                    of(TestHookGate.PROPERTY, dir.toString()), of(TestHookGate.ENV, dir.toString()), "probe"));
            Thread.sleep(300);
            assertFalse(Files.exists(dir));
        } else
        {
            assertDoesNotThrow(() -> Class.forName(TestHookGate.IMPL));
            assertDoesNotThrow(() -> Class.forName(TestHookGate.IMPL + "Dialogs"));
        }
    }

    @Test
    void aReleaseBuildRegistersNoPanels()
    {
        if (RuntimeBuildInfo.RELEASE) assertTrue(PanelRegistry.snapshot().isEmpty());
    }
}
