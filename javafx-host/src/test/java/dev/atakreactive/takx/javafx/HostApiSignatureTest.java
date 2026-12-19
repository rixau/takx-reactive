package dev.atakreactive.takx.javafx;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The host's API only grows (#298 decision 2, #301). Two copies of the host can't share a JVM, so every runtime
 * bundled in every plugin calls the one installed host: a removed or changed signature breaks plugins built against
 * an older host, and an addition a runtime relies on must be detectable with {@link TakxJavaFx#apiLevel()}.
 * <p>
 * {@code javafx-host/api/host-api.txt} records every public signature (erased, as the JVM links them) under the level
 * that added it. Each level is sealed with the sha256 of its entries, and the seal of every level is also recorded
 * here, in {@link #PUBLISHED_SEALS}, independently of the file: an entry added to, changed in or removed from an
 * existing level fails even if the file's own seal line is edited to match (#301 review). The newest level must be
 * {@code apiLevel()}. To add API: add the new signatures under a new {@code level N+1} line, add its seal to
 * {@link #PUBLISHED_SEALS} (the test prints both for a new level, never for an existing one), and make
 * {@code apiLevel()} return N+1. A changed signature is a removal (never allowed) plus an addition.
 */
class HostApiSignatureTest
{
    private static final String PACKAGE = TakxJavaFx.class.getPackageName();

    /**
     * The seal of every API level, as published. An existing entry never changes and is never removed: runtimes in
     * plugins already built call exactly these signatures. Add one entry per new level, nothing else.
     */
    static final Map<Integer, String> PUBLISHED_SEALS = Map.of(
            1, "sha256:6c539a471984bb0df2d8fedcf29e7bf1535d41bf7bc1da464a572e97fa237415",
            2, "sha256:318a6e0bc25134475a059eef1d8c2da11dca63a49b8c152c1bb865b6ea4e1559");

    @Test
    void apiMatchesTheSignatureFile() throws Exception
    {
        final Path file = Path.of(System.getProperty("takxReactive.hostApiFile",
                "api/host-api.txt"));
        final List<String> problems = check(Files.readAllLines(file, StandardCharsets.UTF_8), actualSignatures(),
                TakxJavaFx.apiLevel(), PUBLISHED_SEALS);
        if (!problems.isEmpty()) fail(file + ":\n  " + String.join("\n  ", problems));
    }

    /** No public constant: javac would copy its value into every runtime compiled against the host. */
    @Test
    void noPublicCompileTimeConstants() throws Exception
    {
        final List<String> constants = new ArrayList<>();
        for (Class<?> c : publicTypes())
        {
            for (Field f : c.getDeclaredFields())
            {
                final int m = f.getModifiers();
                if ((Modifier.isPublic(m) || Modifier.isProtected(m)) && Modifier.isStatic(m) && Modifier.isFinal(m)
                        && (f.getType().isPrimitive() || f.getType() == String.class))
                {
                    constants.add(c.getName() + "." + f.getName());
                }
            }
        }
        assertEquals(List.of(), constants, "public constants are inlined into callers; expose a method instead");
    }

    /**
     * Runtime copies implement the host's interfaces (#302), so an abstract method added to one in a later level
     * would break every runtime built against the earlier one: later levels may add only default methods.
     */
    @Test
    void interfacesGainNoAbstractMethodsAfterTheirLevel() throws Exception
    {
        final Path file = Path.of(System.getProperty("takxReactive.hostApiFile", "api/host-api.txt"));
        assertEquals(List.of(), interfaceProblems(Files.readAllLines(file, StandardCharsets.UTF_8)));
    }

    @Test
    void interfaceCheckerFailsALaterAbstractMethod()
    {
        final List<String> lines = file(List.of("a.I: public interface", "a.I: public abstract void one()"),
                List.of("a.I: public abstract void two()", "a.I: public void three()"));
        final List<String> p = interfaceProblems(lines);
        assertEquals(1, p.size(), p.toString());
        assertTrue(p.get(0).contains("two()") && p.get(0).contains("level 2"), p.toString());
    }

    /** Abstract methods of an interface recorded in a later level than the interface itself. */
    static List<String> interfaceProblems(List<String> lines)
    {
        final Map<String, Integer> interfaceLevel = new TreeMap<>();
        final List<String[]> abstracts = new ArrayList<>(); // {owner, entry, level}
        int level = 0;
        for (String raw : lines)
        {
            final String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.startsWith("level "))
            {
                level = Integer.parseInt(line.split(" ")[1]);
                continue;
            }
            final int colon = line.indexOf(": ");
            if (colon < 0) continue;
            final String owner = line.substring(0, colon);
            final String rest = line.substring(colon + 2);
            if (rest.matches("public (static )?interface.*")) interfaceLevel.put(owner, level);
            else if (rest.startsWith("public abstract ")) abstracts.add(new String[]{owner, line, String.valueOf(level)});
        }
        final List<String> problems = new ArrayList<>();
        for (String[] a : abstracts)
        {
            final Integer added = interfaceLevel.get(a[0]);
            if (added != null && Integer.parseInt(a[2]) != added)
            {
                problems.add("level " + a[2] + " adds an abstract method to interface " + a[0] + " (level " + added
                        + "): runtimes implement it, so a later level may add only default methods: " + a[1]);
            }
        }
        return problems;
    }

    // The checker itself, on made-up files: each way of breaking the rule fails, and a proper addition passes.

    private static final List<String> V1 = List.of("a.B: public static int one()", "a.B: public static int two()");

    private static List<String> file(Object... levels)
    {
        final List<String> lines = new ArrayList<>(List.of("# comment", ""));
        for (int i = 0; i < levels.length; i++)
        {
            @SuppressWarnings("unchecked") final List<String> entries = (List<String>) levels[i];
            lines.add("level " + (i + 1) + " sha256:" + seal(entries));
            lines.addAll(entries);
        }
        return lines;
    }

    @SafeVarargs
    /** The published seals of these levels, as PUBLISHED_SEALS would hold them. */
    private static Map<Integer, String> sealsOf(List<?>... levels)
    {
        final Map<Integer, String> m = new TreeMap<>();
        for (int i = 0; i < levels.length; i++)
        {
            @SuppressWarnings("unchecked") final List<String> entries = (List<String>) levels[i];
            m.put(i + 1, "sha256:" + seal(entries));
        }
        return m;
    }

    private static Set<String> api(List<String>... parts)
    {
        return Stream.of(parts).flatMap(List::stream).collect(Collectors.toCollection(TreeSet::new));
    }

    @Test
    void checkerAcceptsTheRecordedApi()
    {
        assertEquals(List.of(), check(file(V1), api(V1), 1, sealsOf(V1)));
        final List<String> v2 = List.of("a.B: public static int three()");
        assertEquals(List.of(), check(file(V1, v2), api(V1, v2), 2, sealsOf(V1, v2)));
    }

    @Test
    void checkerFailsARemovedOrChangedSignature()
    {
        final List<String> p = check(file(V1), api(List.of("a.B: public static int one()")), 1, sealsOf(V1));
        assertTrue(p.stream().anyMatch(s -> s.contains("removed or changed") && s.contains("two()")), p.toString());
        final List<String> changed = check(file(V1), api(List.of("a.B: public static int one()",
                "a.B: public static long two()")), 1, sealsOf(V1));
        assertTrue(changed.stream().anyMatch(s -> s.contains("removed or changed") && s.contains("int two()")),
                changed.toString());
    }

    @Test
    void checkerFailsAnUnrecordedAddition()
    {
        final List<String> p = check(file(V1), api(V1, List.of("a.B: public static int three()")), 1, sealsOf(V1));
        assertTrue(p.stream().anyMatch(s -> s.contains("not in the file") && s.contains("three()")), p.toString());
    }

    @Test
    void checkerFailsAnAdditionToASealedLevel()
    {
        final List<String> lines = new ArrayList<>(file(V1));
        lines.add("a.B: public static int three()");
        final List<String> p = check(lines, api(V1, List.of("a.B: public static int three()")), 1, sealsOf(V1));
        assertTrue(p.stream().anyMatch(s -> s.contains("level 1") && s.contains("published")), p.toString());
    }

    /** The review's scenario: an entry removed from level 1 and the file's seal line updated to match. */
    @Test
    void checkerFailsARemovalEvenWhenTheFilesSealIsUpdated()
    {
        final List<String> shrunk = List.of("a.B: public static int one()");
        final List<String> p = check(file(shrunk), api(shrunk), 1, sealsOf(V1));
        assertTrue(p.stream().anyMatch(s -> s.contains("level 1") && s.contains("published")), p.toString());
        assertTrue(p.stream().noneMatch(s -> s.contains(seal(shrunk))), "no replacement seal offered: " + p);
    }

    @Test
    void checkerFailsANewLevelWithoutAPublishedSeal()
    {
        final List<String> v2 = List.of("a.B: public static int three()");
        final List<String> p = check(file(V1, v2), api(V1, v2), 2, sealsOf(V1));
        assertTrue(p.stream().anyMatch(s -> s.contains("level 2 is new") && s.contains("PUBLISHED_SEALS")),
                p.toString());
    }

    @Test
    void checkerFailsAPublishedLevelMissingFromTheFile()
    {
        final List<String> v2 = List.of("a.B: public static int three()");
        final List<String> p = check(file(V1), api(V1), 1, sealsOf(V1, v2));
        assertTrue(p.stream().anyMatch(s -> s.contains("level 2") && s.contains("missing")), p.toString());
    }

    @Test
    void checkerFailsANewLevelWithoutAnApiLevelBump()
    {
        final List<String> v2 = List.of("a.B: public static int three()");
        final List<String> p = check(file(V1, v2), api(V1, v2), 1, sealsOf(V1, v2));
        assertTrue(p.stream().anyMatch(s -> s.contains("apiLevel() returns 1")), p.toString());
    }

    @Test
    void checkerFailsABumpWithoutANewLevel()
    {
        final List<String> p = check(file(V1), api(V1), 2, sealsOf(V1));
        assertTrue(p.stream().anyMatch(s -> s.contains("apiLevel() returns 2")), p.toString());
    }

    /** Problems with {@code lines} (host-api.txt) against the {@code actual} signatures and {@code apiLevel}. */
    static List<String> check(List<String> lines, Set<String> actual, int apiLevel, Map<Integer, String> published)
    {
        final List<String> problems = new ArrayList<>();
        final Map<Integer, List<String>> levels = new TreeMap<>();
        final Map<Integer, String> seals = new TreeMap<>();
        Integer current = null;
        for (String raw : lines)
        {
            final String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.startsWith("level "))
            {
                final String[] parts = line.split(" ");
                current = Integer.parseInt(parts[1]);
                if (levels.containsKey(current)) problems.add("level " + current + " appears twice");
                levels.put(current, new ArrayList<>());
                seals.put(current, parts.length > 2 ? parts[2] : "");
                continue;
            }
            if (current == null)
            {
                problems.add("entry before any `level N` line: " + line);
                continue;
            }
            levels.get(current).add(line);
        }
        if (levels.isEmpty()) problems.add("no `level N` line");
        int expected = 1;
        for (Map.Entry<Integer, List<String>> e : levels.entrySet())
        {
            if (e.getKey() != expected) problems.add("levels must run 1, 2, 3, ... without gaps; found level " + e.getKey());
            expected = e.getKey() + 1;
            if (e.getValue().isEmpty()) problems.add("level " + e.getKey() + " has no entries");
            final String want = "sha256:" + seal(e.getValue());
            final String pub = published.get(e.getKey());
            if (pub != null)
            {
                // A published level: its entries must still seal to what was published, whatever the file's line says.
                // No replacement seal is printed: there is no right one.
                if (!pub.equals(want))
                {
                    problems.add("level " + e.getKey() + " is published (" + pub + ") and its entries changed: a "
                            + "published level is never edited, nothing is ever removed, and new API goes under a new "
                            + "level");
                } else if (!pub.equals(seals.get(e.getKey())))
                {
                    problems.add("level " + e.getKey() + "'s seal line says " + seals.get(e.getKey())
                            + ", but the published seal is " + pub);
                }
                continue;
            }
            problems.add("level " + e.getKey() + " is new: add `" + e.getKey() + ", \"" + want + "\"` to "
                    + "HostApiSignatureTest.PUBLISHED_SEALS");
            if (!want.equals(seals.get(e.getKey())))
            {
                problems.add("new level " + e.getKey() + "'s seal line must be `level " + e.getKey() + " " + want + "`");
            }
        }
        for (Integer level : published.keySet())
        {
            if (!levels.containsKey(level)) problems.add("published level " + level + " is missing from the file");
        }
        final int newest = levels.isEmpty() ? 0 : Math.max(0, levels.keySet().stream().mapToInt(i -> i).max().getAsInt());
        if (newest != apiLevel)
        {
            problems.add("the newest level is " + newest + " but TakxJavaFx.apiLevel() returns " + apiLevel
                    + ": every addition gets a new level and apiLevel() returns the newest");
        }
        final Set<String> recorded = new TreeSet<>();
        levels.values().forEach(recorded::addAll);
        for (String s : recorded)
        {
            if (!actual.contains(s)) problems.add("removed or changed (the API only grows): " + s);
        }
        final List<String> added = actual.stream().filter(s -> !recorded.contains(s)).toList();
        if (!added.isEmpty())
        {
            problems.add("not in the file: " + added + ". Record new API under a new level, e.g.\n"
                    + "level " + (newest + 1) + " sha256:" + seal(added) + "\n" + String.join("\n", added)
                    + "\n  add `" + (newest + 1) + ", \"sha256:" + seal(added) + "\"` to HostApiSignatureTest.PUBLISHED_SEALS,"
                    + " and make TakxJavaFx.apiLevel() return " + (newest + 1));
        }
        return problems;
    }

    static String seal(List<String> entries)
    {
        try
        {
            final String joined = entries.stream().sorted().collect(Collectors.joining("\n", "", "\n"));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(joined.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e)
        {
            throw new IllegalStateException(e);
        }
    }

    /** The public types of the host's package, from its compiled classes (a directory or a jar). */
    static List<Class<?>> publicTypes() throws IOException, URISyntaxException, ClassNotFoundException
    {
        final Path root = Path.of(TakxJavaFx.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        final List<String> names = new ArrayList<>();
        final String dir = PACKAGE.replace('.', '/');
        if (Files.isDirectory(root))
        {
            try (Stream<Path> s = Files.list(root.resolve(dir)))
            {
                s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".class"))
                        .forEach(n -> names.add(PACKAGE + "." + n.substring(0, n.length() - 6)));
            }
        } else
        {
            try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(root.toFile()))
            {
                z.stream().map(java.util.zip.ZipEntry::getName)
                        .filter(n -> n.startsWith(dir + "/") && n.endsWith(".class") && n.indexOf('/', dir.length() + 1) < 0)
                        .forEach(n -> names.add(n.substring(0, n.length() - 6).replace('/', '.')));
            }
        }
        final List<Class<?>> types = new ArrayList<>();
        for (String n : names)
        {
            // Binary names (nested classes are Outer$Inner); loaded without initialising anything.
            final Class<?> c = Class.forName(n, false, TakxJavaFx.class.getClassLoader());
            if (isApi(c)) types.add(c);
        }
        types.sort((a, b) -> a.getName().compareTo(b.getName()));
        return types;
    }

    /** Public, and nested only in public types. */
    private static boolean isApi(Class<?> c)
    {
        if (c.isSynthetic() || c.isAnonymousClass() || c.isLocalClass()) return false;
        for (Class<?> t = c; t != null; t = t.getDeclaringClass())
        {
            if (!Modifier.isPublic(t.getModifiers())) return false;
        }
        return true;
    }

    /** Every public and protected signature of the host's public types, one line each. */
    static Set<String> actualSignatures() throws Exception
    {
        final Set<String> out = new TreeSet<>();
        for (Class<?> c : publicTypes())
        {
            final String owner = c.getName() + ": ";
            // Interfaces are abstract by definition; leave that out so the line reads naturally.
            final int mods = c.isInterface() ? c.getModifiers() & ~Modifier.ABSTRACT : c.getModifiers();
            final StringBuilder type = new StringBuilder(modifiers(mods))
                    .append(c.isInterface() ? "interface" : c.isEnum() ? "enum" : c.isRecord() ? "record" : "class");
            if (c.getSuperclass() != null) type.append(" extends ").append(c.getSuperclass().getName());
            if (c.getInterfaces().length > 0)
            {
                type.append(" implements ").append(Arrays.stream(c.getInterfaces()).map(Class::getName)
                        .sorted().collect(Collectors.joining(", ")));
            }
            out.add(owner + type);
            for (Constructor<?> k : c.getDeclaredConstructors()) if (visible(k)) out.add(owner + executable(k, null));
            for (Method m : c.getDeclaredMethods())
            {
                if (visible(m) && !m.isSynthetic() && !m.isBridge()) out.add(owner + executable(m, m.getReturnType()));
            }
            for (Field f : c.getDeclaredFields())
            {
                if (visible(f) && !f.isSynthetic())
                {
                    out.add(owner + modifiers(f.getModifiers()) + typeName(f.getType()) + " " + f.getName());
                }
            }
        }
        return out;
    }

    private static boolean visible(Member m)
    {
        return Modifier.isPublic(m.getModifiers()) || Modifier.isProtected(m.getModifiers());
    }

    private static String executable(Executable e, Class<?> returns)
    {
        final String params = Arrays.stream(e.getParameterTypes()).map(HostApiSignatureTest::typeName)
                .collect(Collectors.joining(", "));
        final int mods = e.getModifiers() & ~Modifier.TRANSIENT & ~Modifier.VOLATILE; // varargs/bridge bits
        return modifiers(mods) + (returns == null ? "<init>" : typeName(returns) + " " + e.getName()) + "(" + params + ")"
                + (e.isVarArgs() ? " varargs" : "");
    }

    private static String typeName(Class<?> t)
    {
        return t.isArray() ? typeName(t.getComponentType()) + "[]" : t.getName();
    }

    /** The modifiers that matter for linking and for what a caller may do (no synchronized/native/strictfp). */
    private static String modifiers(int m)
    {
        final StringBuilder b = new StringBuilder();
        if (Modifier.isPublic(m)) b.append("public ");
        if (Modifier.isProtected(m)) b.append("protected ");
        if (Modifier.isAbstract(m)) b.append("abstract ");
        if (Modifier.isStatic(m)) b.append("static ");
        if (Modifier.isFinal(m)) b.append("final ");
        return b.toString();
    }
}
