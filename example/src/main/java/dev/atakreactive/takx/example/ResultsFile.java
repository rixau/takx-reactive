package dev.atakreactive.takx.example;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Writes a results file (scripts/README.md, "Headless results channel") through a temp file in the same directory and
 * a rename, so a session script never reads it half-written. Kept free of TAKX and JavaFX so {@code ResultsFileTest}
 * proves it on Windows paths too (#107: {@code scripts/windows-smoke.ps1} reads the same file).
 */
final class ResultsFile
{
    private ResultsFile()
    {
    }

    /** Writes {@code content} to {@code dir/name}, replacing it if it exists; {@code tempPrefix} names the temp file. */
    static void write(Path dir, String tempPrefix, String name, String content) throws IOException
    {
        Files.createDirectories(dir);
        final Path tmp = Files.createTempFile(dir, tempPrefix, ".tmp");
        try
        {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            Files.move(tmp, dir.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally
        {
            Files.deleteIfExists(tmp);
        }
    }
}
