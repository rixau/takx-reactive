package dev.atakreactive.takx.example;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TakxTruth} is the Test page's ground truth, read from TAKX itself, so it must never see the bridge under
 * test (PR #40 round 3, roadmap #1 Phase 3): its code may not name {@code TakxBridge} or any other class of the
 * bridge (lib/), the example's bridges, {@code ExamplePlugin.currentBridge}/{@code currentPanel},
 * {@code ReactivePanel}, or import the bridge or runtime packages. Comments don't count (its class comment explains
 * the rule by naming them).
 */
class TakxTruthSourceGuardTest
{
    static Path repoRoot()
    {
        final String p = System.getProperty("takxReactive.repoRoot");
        return p != null ? Path.of(p) : Path.of("").toAbsolutePath().getParent();
    }

    /** Java source with comments and string/char literals blanked out, so only code is checked. */
    static String codeOnly(String src)
    {
        final Matcher m = Pattern.compile("//[^\\n]*|/\\*.*?\\*/|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'", Pattern.DOTALL)
                .matcher(src);
        final StringBuilder b = new StringBuilder();
        while (m.find()) m.appendReplacement(b, m.group().startsWith("\"") ? "\"\"" : " ");
        m.appendTail(b);
        return b.toString();
    }

    /** Every class name of the bridge (lib/src/main/java), plus the example's bridge classes and the panel. */
    static List<String> forbiddenNames() throws IOException
    {
        final List<String> names = new ArrayList<>();
        try (Stream<Path> src = Files.walk(repoRoot().resolve("lib/src/main/java")))
        {
            src.filter(p -> p.toString().endsWith(".java"))
                    .forEach(p -> names.add(p.getFileName().toString().replace(".java", "")));
        }
        names.addAll(List.of("ExampleBridge", "StubFeatureBridge", "ExampleChecksBridge", "ExampleCustomBridge",
                "currentBridge", "currentPanel", "ReactivePanel", "PanelBridge", "BridgeChecks"));
        return names;
    }

    /** What in {@code source} breaks the rule; empty if nothing. */
    static List<String> violations(String source) throws IOException
    {
        final String code = codeOnly(source);
        final List<String> out = new ArrayList<>();
        for (String name : forbiddenNames())
        {
            if (Pattern.compile("\\b" + Pattern.quote(name) + "\\b").matcher(code).find()) out.add(name);
        }
        for (String pkg : List.of("dev.atakreactive.takx.bridge", "dev.atakreactive.takx.runtime"))
        {
            if (code.contains(pkg)) out.add(pkg);
        }
        return out;
    }

    @Test
    void takxTruthNeverReferencesTheBridge() throws IOException
    {
        final Path truth = repoRoot().resolve("example/src/main/java/dev/atakreactive/takx/example/TakxTruth.java");
        assertEquals(List.of(), violations(Files.readString(truth)));
    }

    @Test
    void theGuardCatchesWhatItShould() throws IOException
    {
        assertTrue(forbiddenNames().contains("TakxBridge"));
        assertTrue(forbiddenNames().contains("EdtCall"), "every lib/ class counts");
        assertEquals(List.of("currentBridge"), violations("class T { Object b = ExamplePlugin.currentBridge; }"));
        assertEquals(List.of("currentPanel"), violations("class T { Object p = ExamplePlugin.currentPanel; }"));
        assertEquals(List.of("TakxBridge", "dev.atakreactive.takx.bridge"),
                violations("import dev.atakreactive.takx.bridge.TakxBridge; class T { TakxBridge b; }"));
        assertEquals(List.of("ReactivePanel"), violations("class T { void f(ReactivePanel p) { } }"));
        assertTrue(violations("class T { String s = ExampleBridge.class.getName(); }").contains("ExampleBridge"));
        // Comments and strings are not code.
        assertEquals(List.of(), violations("/** never use ExamplePlugin.currentBridge */ class T { // TakxBridge\n String s = \"TakxBridge\"; }"));
        assertFalse(violations("class T { IProgramEnvironment env; }").contains("IProgramEnvironment"));
    }
}
