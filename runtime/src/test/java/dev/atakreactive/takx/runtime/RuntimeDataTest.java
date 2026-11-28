package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RuntimeDataTest
{
    @Test
    void idsThatCanNameAFolder()
    {
        assertTrue(RuntimeData.validId("takx-reactive-example"));
        assertTrue(RuntimeData.validId("my.plugin_2"));
        for (String bad : new String[]{null, "", ".", "..", "a/b", "a\\b", "a b", "x".repeat(65), "ü"})
        {
            assertFalse(RuntimeData.validId(bad), String.valueOf(bad));
        }
        assertThrows(IllegalArgumentException.class, () -> RuntimeData.pluginDir("../escape"));
    }

    @Test
    void perPluginFoldersUnderTheRoot()
    {
        final Path root = RuntimeData.root();
        assertEquals(root.resolve("a").resolve("webview"), RuntimeData.webViewDir("a"));
        assertEquals(root.resolve("a").resolve("port"), RuntimeData.portFile("a"));
    }

    @Test
    void takxProjectDataWhenNoOverride()
    {
        final String override = System.clearProperty(RuntimeData.ROOT_PROPERTY);
        final String pd = System.setProperty(RuntimeData.TAKX_PROJECTDATA_PROPERTY, "/usr/local/TAKX");
        try
        {
            assertEquals(Path.of("/usr/local/TAKX/ProjectData/takx-reactive"), RuntimeData.root());
        } finally
        {
            if (override != null) System.setProperty(RuntimeData.ROOT_PROPERTY, override);
            if (pd == null) System.clearProperty(RuntimeData.TAKX_PROJECTDATA_PROPERTY);
            else System.setProperty(RuntimeData.TAKX_PROJECTDATA_PROPERTY, pd);
        }
    }
}
