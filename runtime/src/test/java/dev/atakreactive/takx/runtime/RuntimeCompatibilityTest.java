package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import static dev.atakreactive.takx.runtime.RuntimeCompatibility.Status.COMPATIBLE;
import static dev.atakreactive.takx.runtime.RuntimeCompatibility.Status.INCOMPATIBLE;
import static dev.atakreactive.takx.runtime.RuntimeCompatibility.Status.SKIPPED;
import static dev.atakreactive.takx.runtime.RuntimeCompatibility.check;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RuntimeCompatibilityTest
{
    @Test
    void sameMajorMinorIsCompatibleWhateverThePatch()
    {
        assertEquals(COMPATIBLE, check("0.1.0", "0.1.0").status());
        assertEquals(COMPATIBLE, check("0.1.3", "0.1.0").status()); // newer plugin, older runtime patch
        assertEquals(COMPATIBLE, check("0.1.0", "0.1.7").status()); // older plugin, newer runtime patch
        assertEquals(COMPATIBLE, check("1.2", "1.2.9").status());
        assertEquals(COMPATIBLE, check("0.1.0-rc.1", "0.1.0").status());
        assertNull(check("0.1.0", "0.1.0").problem());
    }

    @Test
    void differentMinorOrMajorIsIncompatibleWithAClearMessage()
    {
        final RuntimeCompatibility.Result r = check("0.2.0", "0.1.4");
        assertEquals(INCOMPATIBLE, r.status());
        assertTrue(r.problem().contains("0.2.0") && r.problem().contains("0.1.4"), r.problem());
        // Since 0.3 the runtime is bundled with the bridge (#304): the fix is a rebuild, not another shared runtime.
        assertTrue(r.problem().contains("Rebuild the plugin with the takx-reactive Gradle plugin"), r.problem());
        assertEquals(INCOMPATIBLE, check("0.1.0", "0.2.0").status());
        assertEquals(INCOMPATIBLE, check("1.1.0", "0.1.0").status());
        assertEquals(INCOMPATIBLE, check("0.10.0", "0.1.0").status());
    }

    @Test
    void unknownSkipsTheCheck()
    {
        assertEquals(SKIPPED, check("unknown", "0.1.0").status());
        assertEquals(SKIPPED, check("0.1.0", "unknown").status());
        assertEquals(SKIPPED, check(null, "0.1.0").status());
        assertTrue(check("unknown", "0.1.0").compatible());
    }

    @Test
    void unreadableVersionsAreIncompatible()
    {
        assertEquals(INCOMPATIBLE, check("mock", "0.1.0").status());
        assertEquals(INCOMPATIBLE, check("0.0.0.0.x", "0.1.0").status());
        assertEquals(INCOMPATIBLE, check("1", "0.1.0").status());
    }

    @Test
    void checksAgainstThisRuntimesStampedVersion() throws Exception
    {
        final String repo = java.nio.file.Files.readString(java.nio.file.Path.of("..", "version.txt")).trim();
        assertEquals(repo, ReactiveRuntime.version());
        assertEquals(COMPATIBLE, check(repo).status());
    }
}
