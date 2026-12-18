package dev.atakreactive.takx.fixture.arsenal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The store's side of {@code RESTART_REQUIRED} (#231 review): an update never leaves two versions in {@code plugins/}
 * silently. Either the old jar, which the store installed, leaves, or the new one it just wrote does, and the page is
 * told. No TAKX: a temp directory stands for TAKX's working directory.
 */
class StoreBridgeTest
{
    private static final StoreBridge.Item OLD = new StoreBridge.Item("alpha", "1.0.0", "plugin.arsenal-store-alpha-1.0.0.jar", "a", 1);
    private static final StoreBridge.Item NEW = new StoreBridge.Item("alpha", "1.1.0", "plugin.arsenal-store-alpha-1.1.0.jar", "b", 1);

    @TempDir
    Path takx;

    private StoreBridge store() throws IOException
    {
        Files.createDirectories(takx.resolve("plugins"));
        return new StoreBridge(List.of(OLD, NEW), takx);
    }

    private Path put(String name) throws IOException
    {
        return Files.writeString(takx.resolve("plugins").resolve(name), name);
    }

    @Test
    void theOldJarItInstalledIsMovedOutAndTheNewOneStays() throws IOException
    {
        final StoreBridge s = store();
        final Path old = put(OLD.file());
        final Path neu = put(NEW.file());
        s.recordInstalled(OLD);
        final StoreBridge.Swap w = s.restartRequired(NEW, neu, true);
        s.close();
        assertEquals(OLD.file(), w.replaced());
        assertNull(w.removed());
        assertFalse(Files.exists(old));
        assertTrue(Files.exists(neu));
        try (var replaced = Files.list(takx.resolve("arsenal-store").resolve("replaced")))
        {
            assertTrue(replaced.anyMatch(p -> p.getFileName().toString().endsWith("-" + OLD.file())));
        }
    }

    @Test
    void withoutARecordOfTheOldJarTheNewOneIsRemovedAgain() throws IOException
    {
        final StoreBridge s = store();
        final Path old = put(OLD.file());
        final Path neu = put(NEW.file());
        final StoreBridge.Swap w = s.restartRequired(NEW, neu, true);
        s.close();
        assertNull(w.replaced());
        assertEquals(NEW.file(), w.removed());
        assertTrue(w.note().contains("no record"), w.note());
        assertTrue(Files.exists(old), "a jar the store has no record of is never touched");
        assertFalse(Files.exists(neu));
    }

    @Test
    void whenTheOldJarCantBeMovedTheNewOneIsRemovedAgain() throws IOException
    {
        final StoreBridge s = store();
        // the move fails: the old jar isn't where the record says (on Windows: locked by TAKX)
        final Path neu = put(NEW.file());
        s.recordInstalled(OLD);
        final StoreBridge.Swap w = s.restartRequired(NEW, neu, true);
        s.close();
        assertNull(w.replaced());
        assertEquals(NEW.file(), w.removed());
        assertTrue(w.note().contains("could not move"), w.note());
        assertFalse(Files.exists(neu));
    }

    @Test
    void aNewJarItDidNotWriteIsLeftAndReported() throws IOException
    {
        final StoreBridge s = store();
        final Path neu = put(NEW.file());
        final StoreBridge.Swap w = s.restartRequired(NEW, neu, false);
        s.close();
        assertNull(w.removed());
        assertTrue(Files.exists(neu));
        assertTrue(w.note().contains("two versions"), w.note());
    }

    @Test
    void aCatalogNameMustBeAPlainJarFileName()
    {
        assertTrue(StoreBridge.safeJarName("plugin.arsenal-store-alpha-1.0.0.jar"));
        for (String bad : new String[]{"../x.jar", "/abs/x.jar", "sub/x.jar", "..\\x.jar", "x.jar.bin", ".hidden.jar", "..jar", "", "x.JAR"})
        {
            assertFalse(StoreBridge.safeJarName(bad), bad);
        }
    }
}
