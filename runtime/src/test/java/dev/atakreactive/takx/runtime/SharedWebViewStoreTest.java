package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** #80: an old store for the same port in the shared folder must not count as a write by this run. */
class SharedWebViewStoreTest
{
    @TempDir
    Path dir;

    private Path plant(String name) throws Exception
    {
        final Path f = Files.writeString(dir.resolve(name), "old");
        Files.setLastModifiedTime(f, FileTime.from(Instant.now().minus(1, ChronoUnit.DAYS)));
        return f;
    }

    @Test
    void anOldStoreForThePortIsNotAWrite() throws Exception
    {
        plant("http_127.0.0.1_39843.localstorage");
        plant("http_127.0.0.1_39843.localstorage-wal");
        final Map<String, String> before = SharedWebViewStore.snapshot(dir);
        assertFalse(SharedWebViewStore.writtenSince(dir, "39843", before));
    }

    @Test
    void aNewStoreForThePortIsAWrite() throws Exception
    {
        plant("http_127.0.0.1_12345.localstorage");
        final Map<String, String> before = SharedWebViewStore.snapshot(dir);
        Files.writeString(dir.resolve("http_127.0.0.1_39843.localstorage"), "new");
        assertTrue(SharedWebViewStore.writtenSince(dir, "39843", before));
        assertFalse(SharedWebViewStore.writtenSince(dir, "12345", before));
    }

    @Test
    void aChangedOldStoreForThePortIsAWrite() throws Exception
    {
        final Path f = plant("http_127.0.0.1_39843.localstorage");
        final Map<String, String> before = SharedWebViewStore.snapshot(dir);
        Files.writeString(f, "written again");
        Files.setLastModifiedTime(f, FileTime.from(Instant.now()));
        assertTrue(SharedWebViewStore.writtenSince(dir, "39843", before));
    }

    @Test
    void aMissingFolderIsNoWrite()
    {
        final Path none = dir.resolve("absent");
        assertFalse(SharedWebViewStore.writtenSince(none, "39843", SharedWebViewStore.snapshot(none)));
    }
}
