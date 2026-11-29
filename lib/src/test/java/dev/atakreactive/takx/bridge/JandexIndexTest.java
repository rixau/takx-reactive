package dev.atakreactive.takx.bridge;

import org.jboss.jandex.IndexWriter;
import org.jboss.jandex.Indexer;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TAKX indexes every plugin jar with Jandex 2.4.3 and refuses the whole jar if writing the index fails (spike gotcha:
 * anonymous classes in lambdas; #44's first TAKX session: an enum whose constructor takes arguments). The bridge is
 * compiled into every app plugin, so each of its classes must index and write cleanly.
 */
class JandexIndexTest
{
    @Test
    void everyBridgeClassIndexesWithTakxsJandex() throws Exception
    {
        final Path classes = Path.of(TakxBridge.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        final List<String> bad = new ArrayList<>();
        int n = 0;
        try (Stream<Path> all = Files.walk(classes))
        {
            for (Path p : all.filter(p -> p.toString().endsWith(".class")).toList())
            {
                n++;
                final Indexer ix = new Indexer();
                try (InputStream in = Files.newInputStream(p))
                {
                    ix.index(in);
                    new IndexWriter(new ByteArrayOutputStream()).write(ix.complete());
                } catch (Exception e)
                {
                    bad.add(classes.relativize(p) + ": " + e);
                }
            }
        }
        assertTrue(n > 30, "found only " + n + " classes under " + classes);
        assertEquals(List.of(), bad);
    }
}
