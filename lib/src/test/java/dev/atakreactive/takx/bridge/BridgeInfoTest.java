package dev.atakreactive.takx.bridge;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BridgeInfoTest
{
    /** version.txt at the repo root; Gradle runs tests in lib/. */
    private static String repoVersion() throws Exception
    {
        return Files.readString(Path.of("..", "version.txt")).trim();
    }

    @Test
    void versionIsStampedFromVersionTxt() throws Exception
    {
        assertEquals(repoVersion(), BridgeInfo.VERSION);
        assertEquals(repoVersion(), new TakxBridge(() -> "5.8.0").getBridgeVersion());
    }

    @Test
    void takxVersionIsTheOneCompiledAgainst()
    {
        assertEquals("5.8.0", BridgeInfo.TAKX_VERSION);
        assertEquals("5.8.0", new TakxBridge(() -> "x").getBridgeTakxVersion());
    }

    /** A build from source, without the generated class, reports "unknown" (which the checks skip). */
    @Test
    void sourceBuildWithoutStampedVersionReportsUnknown()
    {
        assertEquals("unknown", BridgeInfo.read("dev.atakreactive.takx.bridge.NoSuchBuildInfo", "VERSION"));
        assertEquals("unknown", BridgeInfo.read(BridgeInfo.BUILD_INFO_CLASS, "NO_SUCH_FIELD"));
    }
}
