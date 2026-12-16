package dev.atakreactive.takx.example;

import dev.atakreactive.takx.example.truth.TakxTruth;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TakxTruth} is the Test page's ground truth, read from TAKX itself, so it must never see the bridge under test
 * or what the page reported (PR #40 round 3, roadmap #1 Phase 3; #44 review round 1). Two layers:
 * <ul>
 * <li><b>Structural:</b> it is alone in its own package, and the example's state that holds the bridge, the panel and
 * the page's results ({@code ExamplePlugin.current*}) is not public, so the compiler refuses any reference to it.</li>
 * <li><b>Allowlist</b> over its code (comments and literals removed): imports only from {@code gov.tak*} and the
 * JDK packages in {@link #JDK_PACKAGES} (review round 2: {@code java.beans.Expression} reflects by string, so not all
 * of {@code java.*}); every type it names is imported that way, a
 * {@code java.lang} type, or its own; no reflection or class loading ({@code Class}, {@code forName},
 * {@code getDeclared*}, {@code .class}, {@code getClass}, ...); no fully qualified names; no unicode escapes
 * ({@code \\u...}, which javac decodes even inside comments and strings, PR #58 review round 3).</li>
 * </ul>
 */
class TakxTruthSourceGuardTest
{
    private static final String TRUTH = "example/src/main/java/dev/atakreactive/takx/example/truth/TakxTruth.java";
    /**
     * The JDK packages TakxTruth may import, exactly (not their subpackages). Add one only with a reason: no package
     * that reaches code by name (java.beans, java.lang.reflect/invoke, java.rmi, javax.*, java.util.ServiceLoader).
     */
    static final Set<String> JDK_PACKAGES = Set.of("java.util", "java.util.function", "java.util.stream", "java.time",
            "java.math");
    /** Types in those packages that load code by name anyway. */
    static final Set<String> FORBIDDEN_JDK_TYPES = Set.of("java.util.ServiceLoader", "java.util.ResourceBundle");
    /**
     * Single JDK types TakxTruth may import outside {@link #JDK_PACKAGES} (#52: the theme's ground truth is Swing's
     * {@code UIManager}, read on the EDT). None of them loads code by name in what TakxTruth may call: the look and
     * feel setters that do ({@code setLookAndFeel}, {@code createLookAndFeel}, {@code getUI}) are refused below.
     * {@code JScrollBar} (#155): the UI scale's ground truth is a scroll bar's width as TAKX's look and feel sizes it;
     * creating one installs the look and feel's own UI delegate for it, nothing from takx-reactive.
     */
    static final Set<String> JDK_TYPES = Set.of("javax.swing.UIManager", "javax.swing.SwingUtilities", "java.awt.Color",
            "java.awt.Font", "javax.swing.JScrollBar");
    /** java.lang types that reach other code by name or loader. */
    private static final Set<String> FORBIDDEN_JAVA_LANG = Set.of("Class", "ClassLoader", "Module", "ModuleLayer",
            "Runtime", "ProcessBuilder", "StackWalker", "Thread", "ThreadLocal", "InheritableThreadLocal", "System");
    private static final Pattern REFLECTION = Pattern.compile("\\b(forName|getDeclared\\w*|getField|getFields|getMethod"
            + "|getMethods|getConstructor\\w*|getClassLoader|setAccessible|MethodHandles|getClass|invoke|newInstance"
            + "|ServiceLoader|lookup|setLookAndFeel|createLookAndFeel|getUI|installLookAndFeel|setInstalledLookAndFeels)\\b|\\.\\s*class\\b|\\bdev\\s*\\.\\s*atakreactive\\b");

    static Path repoRoot()
    {
        final String p = System.getProperty("takxReactive.repoRoot");
        return p != null ? Path.of(p) : Path.of("").toAbsolutePath().getParent();
    }

    /** Java source with comments removed and string/char literals emptied, so only code is checked. */
    static String codeOnly(String src)
    {
        final Matcher m = Pattern.compile("//[^\\n]*|/\\*.*?\\*/|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'", Pattern.DOTALL)
                .matcher(src);
        final StringBuilder b = new StringBuilder();
        while (m.find()) m.appendReplacement(b, m.group().startsWith("\"") ? "\"\"" : m.group().startsWith("'") ? "' '" : " ");
        m.appendTail(b);
        return b.toString();
    }

    static boolean isJavaLang(String name)
    {
        try
        {
            Class.forName("java.lang." + name, false, TakxTruthSourceGuardTest.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e)
        {
            return false;
        }
    }

    /** What in {@code source} breaks the allowlist; empty if nothing. */
    static List<String> violations(String source)
    {
        final String code = codeOnly(source);
        final List<String> out = new ArrayList<>();
        // javac decodes unicode escapes before anything else, even in comments and strings, so code could hide there
        // (PR #58 review round 3): TakxTruth.java has no backslash-u at all.
        if (source.contains("\\u")) out.add("unicode escape");
        final Set<String> imported = new LinkedHashSet<>();
        final Matcher imp = Pattern.compile("^\\s*import\\s+(static\\s+)?([\\w.]+)(\\.\\*)?\\s*;", Pattern.MULTILINE).matcher(code);
        while (imp.find())
        {
            final String name = imp.group(2);
            final String pkg = name.contains(".") ? name.substring(0, name.lastIndexOf('.')) : "";
            final boolean allowed = name.startsWith("gov.tak.") || name.startsWith("gov.takx.")
                    || (JDK_PACKAGES.contains(pkg) && !FORBIDDEN_JDK_TYPES.contains(name)) || JDK_TYPES.contains(name);
            if (!allowed || imp.group(1) != null || imp.group(3) != null) out.add("import " + name + (imp.group(3) != null ? ".*" : ""));
            else imported.add(name.substring(name.lastIndexOf('.') + 1));
        }
        final String body = code.replaceAll("(?m)^\\s*(package|import)\\s+[^;]+;", "");
        final Set<String> own = new LinkedHashSet<>();
        final Matcher decl = Pattern.compile("\\b(?:class|interface|enum|record)\\s+(\\w+)").matcher(body);
        while (decl.find()) own.add(decl.group(1));
        final Matcher constant = Pattern.compile("\\b([A-Z][A-Z0-9_]*)\\s*=").matcher(body);
        while (constant.find()) own.add(constant.group(1));
        final Matcher typeParam = Pattern.compile("<\\s*([A-Z]\\w*)\\s*(?:extends\\b[^>]*)?>\\s*\\w").matcher(body);
        while (typeParam.find()) own.add(typeParam.group(1));

        final Matcher ref = Pattern.compile("(?<![\\w.$])([A-Z]\\w*)").matcher(body);
        while (ref.find())
        {
            final String n = ref.group(1);
            if (own.contains(n) || imported.contains(n)) continue;
            if (isJavaLang(n) && !FORBIDDEN_JAVA_LANG.contains(n)) continue;
            out.add(n);
        }
        final Matcher qualified = Pattern.compile("\\b[a-z]\\w*\\s*\\.\\s*[a-z]\\w*\\s*\\.\\s*[A-Za-z]\\w*").matcher(body);
        while (qualified.find())
        {
            // A package-qualified name (a.b.C) bypasses the imports; a call chain (x.y.z) is fine only if not a package.
            if (qualified.group().matches("(java|javax|dev|gov|com|org|sun|jdk)\\s*\\..*")) out.add(qualified.group());
        }
        final Matcher r = REFLECTION.matcher(body);
        while (r.find()) out.add(r.group().trim());
        return List.copyOf(new LinkedHashSet<>(out));
    }

    @Test
    void takxTruthUsesOnlyTakxAndJdkTypesAndNoReflection() throws IOException
    {
        assertEquals(List.of(), violations(Files.readString(repoRoot().resolve(TRUTH))));
    }

    @Test
    void takxTruthIsAloneInItsPackageAndTheExamplesStateIsNotPublic() throws IOException
    {
        try (Stream<Path> files = Files.list(repoRoot().resolve(TRUTH).getParent()))
        {
            assertEquals(List.of("TakxTruth.java"), files.map(p -> p.getFileName().toString()).sorted().toList());
        }
        assertEquals("dev.atakreactive.takx.example.truth", TakxTruth.class.getPackageName());
        // Read from the source: loading ExamplePlugin needs TAKX on the class path.
        final String plugin = codeOnly(Files.readString(repoRoot().resolve(
                "example/src/main/java/dev/atakreactive/takx/example/ExamplePlugin.java")));
        final Matcher m = Pattern.compile("(?m)^\\s*((?:\\w+\\s+)*)[\\w<>]+\\s+(current\\w*)\\s*[;=]").matcher(plugin);
        int n = 0;
        while (m.find())
        {
            n++;
            assertFalse(m.group(1).contains("public") || m.group(1).contains("protected"),
                    "ExamplePlugin." + m.group(2) + " must stay package-private");
        }
        assertEquals(4, n, "ExamplePlugin's current* fields (panel, bridge, checks, perf)");
    }

    @Test
    void theGuardCatchesWhatItShould()
    {
        // Review round 1 on PR #58: these passed the first, name-based version.
        assertFalse(violations("class T { Object r = ExamplePlugin.currentChecks.results; }").isEmpty());
        assertFalse(violations("class T { Object b() throws Exception { return ExamplePlugin.class.getDeclaredField(\"current\" + \"Bridge\").get(null); } }").isEmpty());
        assertFalse(violations("class T { Object c() throws Exception { return Class.forName(\"dev.atakreactive.takx.bridge.TakxBridge\"); } }").isEmpty());
        // And the obvious ones.
        assertFalse(violations("import dev.atakreactive.takx.bridge.TakxBridge; class T { TakxBridge b; }").isEmpty());
        assertFalse(violations("class T { dev.atakreactive.takx.runtime.ReactivePanel p; }").isEmpty());
        assertFalse(violations("class T { Object p = ExamplePlugin.currentPanel; }").isEmpty());
        assertFalse(violations("import java.lang.reflect.Field; class T { }").isEmpty());
        assertFalse(violations("class T { Object o = this.getClass(); }").isEmpty());
        assertFalse(violations("class T { Object o = String.class; }").isEmpty());
        assertFalse(violations("class T { Object o = Thread.currentThread().getContextClassLoader(); }").isEmpty());
        assertFalse(violations("import dev.atakreactive.takx.example.*; class T { }").isEmpty());
        // Review round 2: string-named reflection through java.beans, imported or fully qualified.
        assertFalse(violations("import java.beans.Expression; class T { Object b() throws Exception {"
                + " Object cls = new Expression(\"x\", \"getClass\", new Object[0]).getValue();"
                + " Object p = new Expression(cls, \"forName\", new Object[]{\"dev.atakreactive.takx.example.ExamplePlugin\"}).getValue();"
                + " Object f = new Expression(p, \"getDeclaredField\", new Object[]{\"currentBridge\"}).getValue();"
                + " new Expression(f, \"setAccessible\", new Object[]{true}).getValue();"
                + " return new Expression(f, \"get\", new Object[]{null}).getValue(); } }").isEmpty());
        assertFalse(violations("class T { Object e = new java.beans.Expression(null, null, null); }").isEmpty());
        // #52: UIManager is allowed for reading, not for loading a look and feel by class name.
        assertFalse(violations("import javax.swing.UIManager; class T { void x() throws Exception { UIManager.setLookAndFeel(\"a.B\"); } }").isEmpty());
        assertFalse(violations("import javax.swing.JPanel; class T { }").isEmpty());
        for (String pkg : new String[] {"java.beans.Statement", "java.lang.invoke.MethodHandles", "java.rmi.Naming",
                "javax.script.ScriptEngineManager", "java.util.ServiceLoader", "java.util.concurrent.Callable", "java.io.File"})
        {
            assertFalse(violations("import " + pkg + "; class T { }").isEmpty(), pkg);
        }
        // PR #58 review round 3: a unicode escape is decoded before comments end, so this comment hides real code.
        assertFalse(violations("class T { // \\u000a Object b = ExamplePlugin.currentBridge;\n }").isEmpty());
        assertFalse(violations("class T { String s = \"\\u0041\"; }").isEmpty());
        // What TakxTruth may do: TAKX and JDK types, its own members; comments and strings are not code.
        assertTrue(violations("import gov.takx.api.configuration.IProgramEnvironment;\nimport java.util.Map;\n"
                + "/** never ExamplePlugin.currentBridge */ final class T { private static final String KEY = \"TakxBridge\";\n"
                + " private final IProgramEnvironment env; T(IProgramEnvironment env) { this.env = env; }\n"
                + " Map<String, String> read() { return Map.of(KEY, String.valueOf(Math.abs(-1))); } }").isEmpty(),
                () -> String.valueOf(violations("import gov.takx.api.configuration.IProgramEnvironment;\nimport java.util.Map;\n"
                        + "final class T { private final IProgramEnvironment env; }")));
    }
}
