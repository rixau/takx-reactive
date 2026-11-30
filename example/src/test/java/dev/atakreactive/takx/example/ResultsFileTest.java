package dev.atakreactive.takx.example;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The results file the session scripts read (#107): written in place of an older one, never left half-written or with
 * a temp file next to it, in a folder whose path has spaces and non-ASCII characters, as a Windows user profile can.
 * Runs on Linux and on windows-latest (test.yml, windows-smoke-kit).
 */
class ResultsFileTest
{
    @TempDir
    Path tmp;

    @Test
    void writesAndReplacesInAFolderWithSpacesAndNonAscii() throws Exception
    {
        final Path dir = tmp.resolve("Jürgen Müller").resolve("takx smoke 1").resolve("results");
        final Map<String, String> env = Map.of(HeadlessGate.RESULTS_DIR, dir.toString(), HeadlessGate.CHECKS, "test-page");
        assertEquals(dir.toString(), HeadlessGate.resultsDir(env));
        assertEquals("test-page", HeadlessGate.checkSet(env));

        final Path results = Path.of(HeadlessGate.resultsDir(env));
        ResultsFile.write(results, ".takx-reactive-example", "takx-reactive-example.json.partial", "{\"checks\":[]}\n");
        ResultsFile.write(results, ".takx-reactive-example", "takx-reactive-example.json.partial", "{\"checks\":[1]}\n");
        ResultsFile.write(results, ".takx-reactive-example", "takx-reactive-example.json", "{\"plugin\":\"é\"}\n");

        assertEquals("{\"checks\":[1]}\n", Files.readString(results.resolve("takx-reactive-example.json.partial"), StandardCharsets.UTF_8));
        assertEquals("{\"plugin\":\"é\"}\n", Files.readString(results.resolve("takx-reactive-example.json"), StandardCharsets.UTF_8));
        try (Stream<Path> files = Files.list(results))
        {
            assertEquals(List.of("takx-reactive-example.json", "takx-reactive-example.json.partial"),
                    files.map(p -> p.getFileName().toString()).sorted().toList(), "no temp file left behind");
        }
    }

    @Test
    void windowsResultsDirIsAbsoluteThere()
    {
        // What windows-smoke.ps1 passes: an absolute drive path. Only meaningful where Path parses drive letters.
        final String dir = "C:\\takx-reactive-smoke\\20261130T120000Z\\results";
        assertEquals(dir, HeadlessGate.resultsDir(Map.of(HeadlessGate.RESULTS_DIR, dir)));
        if (System.getProperty("os.name").toLowerCase().contains("windows"))
        {
            assertTrue(Path.of(dir).isAbsolute());
            assertEquals("results", Path.of(dir).getFileName().toString());
        }
    }
}
