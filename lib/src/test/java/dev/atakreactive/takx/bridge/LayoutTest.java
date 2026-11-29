package dev.atakreactive.takx.bridge;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The per-domain layout (#44): JS methods as default methods of public interfaces reach their domain object, are
 * seen by reflection the way the example's Test page verdict sees them (HeadlessChecks.methodsOf), and the bridge
 * source keeps the threading rule's structural half: nothing in lib/ can touch JavaFX, so nothing in it can make
 * the EDT wait on the JavaFX thread. Its only routes there are the runtime's non-waiting ReactivePanel.emit and
 * runOnFxLater (ReactivePanelFxTest covers both).
 */
class LayoutTest
{
    /** A domain interface as a Phase 3 ticket writes one (test-only; WebKit calls it, runtime's CustomBridgeFxTest). */
    public interface ProbeBridge
    {
        default String probeDomain()
        {
            return Domains.of(this).location == null ? "no domain" : "location domain of " + Domains.of(this).hashCode();
        }
    }

    /** A bridge with one extra domain interface. Public, as WebKit requires. */
    public static final class ProbeTakxBridge extends TakxBridge implements ProbeBridge
    {
        ProbeTakxBridge()
        {
            super(() -> "5.8.0");
        }
    }

    @Test
    void defaultMethodsDelegateToTheBridgesOwnDomains()
    {
        final ProbeTakxBridge a = new ProbeTakxBridge();
        final ProbeTakxBridge b = new ProbeTakxBridge();
        assertEquals("location domain of " + a.domains.hashCode(), a.probeDomain());
        assertSame(a.domains, Domains.of(a));
        assertFalse(a.probeDomain().equals(b.probeDomain()), "each bridge has its own domains");
    }

    @Test
    void reflectionSeesDefaultMethodsLikeTheTestPageVerdictDoes()
    {
        final Set<String> names = new HashSet<>();
        for (Method m : new ProbeTakxBridge().getClass().getMethods()) names.add(m.getName()); // HeadlessChecks.methodsOf
        assertTrue(names.contains("probeDomain"));
        assertTrue(names.contains("subscribe"));
        // No domain has methods yet, so the page sees none of them ("bridge has no X" skips stay as they are).
        for (Domains.Entry e : Domains.ALL)
        {
            for (String pending : ContractTest.pendingMethods(e)) assertFalse(names.contains(pending), pending);
        }
    }

    @Test
    void libHasNoJavaFxSoTheEdtCanNeverWaitOnIt() throws IOException
    {
        final Pattern fx = Pattern.compile("\\bjavafx\\.|\\bnetscape\\.javascript|Platform\\.runLater|\\.get\\(\\)\\s*;\\s*//\\s*FX");
        final List<String> bad = new ArrayList<>();
        try (Stream<Path> src = Files.walk(Fixtures.repoRoot().resolve("lib/src/main/java")))
        {
            for (Path p : src.filter(p -> p.toString().endsWith(".java")).toList())
            {
                if (fx.matcher(Files.readString(p)).find()) bad.add(p.getFileName().toString());
            }
        }
        assertEquals(List.of(), bad, "lib/ reaches the JavaFX thread only through ReactivePanel.emit and runOnFxLater");
    }

    @Test
    void namedClassesOnlyNoAnonymousClasses() throws IOException
    {
        // TAKX's Jandex indexer crashes on anonymous classes declared inside lambdas; the bridge uses none at all.
        final Pattern anon = Pattern.compile("new\\s+[\\w.<>]+\\s*\\([^;{)]*\\)\\s*\\{");
        final List<String> bad = new ArrayList<>();
        try (Stream<Path> src = Files.walk(Fixtures.repoRoot().resolve("lib/src/main/java")))
        {
            for (Path p : src.filter(p -> p.toString().endsWith(".java")).toList())
            {
                if (anon.matcher(Files.readString(p)).find()) bad.add(p.getFileName().toString());
            }
        }
        assertEquals(List.of(), bad);
    }
}
