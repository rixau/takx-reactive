package dev.atakreactive.takx.gradle;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

/**
 * Moves the takx-reactive runtime and bridge into a plugin's own packages (#303, #298; the approach settled by the
 * relocation spike, #300): {@code dev.atakreactive.takx.runtime} becomes {@code takxr.<id>.runtime} and
 * {@code dev.atakreactive.takx.bridge} becomes {@code takxr.<id>.bridge}, where {@code <id>} is the plugin id with
 * {@code .} and {@code -} turned into {@code _}. Each plugin then carries its own copy, and two plugins on different
 * takx-reactive versions never share a class name.
 *
 * <p>In every class of the jar (the plugin's own, its dependencies', the runtime's and the bridge's) it rewrites:
 * <ul>
 * <li>class references: descriptors, signatures, annotations, the constant pool, inner and nest attributes (ASM's
 * {@link ClassRemapper});</li>
 * <li>string constants, wherever the package appears <em>inside</em> the string, dotted or slashed, at a package
 * boundary ({@link #mapString}): javac inlines {@code static final String}s naming runtime or bridge classes into other
 * classes, and a missed one fails silently (#300: the dev test hook drops out, the bridge version reads
 * {@code unknown});</li>
 * <li>resource paths under the packages ({@code devwait/...} loaded class-relative moves with its class), and
 * {@code META-INF/services} files (their names and their lines).</li>
 * </ul>
 * Entries under {@code web/} are copied byte for byte and never renamed. Nested jars are copied byte for byte too: they
 * are not relocated. Then {@link #leftovers} scans the whole jar, nested jars (any zip) included, and the build fails on any
 * reference to the old packages left outside {@link #ALLOWLIST}.
 */
final class Relocator
{
    /** The packages that move, internal form. */
    static final List<String> PACKAGES = List.of("dev/atakreactive/takx/runtime", "dev/atakreactive/takx/bridge");
    /** Where the plugin's own copies go: {@code takxr.<plugin id, [.-] to _>}. */
    static final String ROOT = "takxr";
    /**
     * Entries the leftover scan skips: the web bundle (the page, never touched) and Maven metadata (coordinates, not
     * packages).
     */
    static final List<String> ALLOWLIST = List.of("web/", "META-INF/maven/");

    /**
     * A character that continues a Java name. Not {@code \p{javaJavaIdentifierPart}}: that also counts the
     * "ignorable" control characters, such as the tag byte after a string in a class's constant pool.
     */
    private static final String ID_PART = "\\p{L}\\p{N}_$";
    /** Any mention of the old packages, dotted, slashed or mixed, that ends at a package boundary. */
    private static final Pattern LEFTOVER = Pattern.compile(
        "dev[./]atakreactive[./]takx[./](?:runtime|bridge)(?![" + ID_PART + "])");
    /** Any mention at all, boundary or not: which classes go through ASM. */
    private static final Pattern MENTION = Pattern.compile("dev[./]atakreactive[./]takx[./](?:runtime|bridge)");
    private static final String SERVICES = "META-INF/services/";
    private static final Pattern VERSIONED = Pattern.compile("(META-INF/versions/[0-9]+/)(.*)");

    private final List<String[]> slashed = new ArrayList<>();
    private final List<Pattern[]> patterns = new ArrayList<>();
    private final List<String[]> replacements = new ArrayList<>();
    final String targetPackage;

    /** @param pluginId a plugin id matching {@link TakxReactivePlugin#PLUGIN_ID_PATTERN} */
    Relocator(String pluginId)
    {
        targetPackage = targetPackage(pluginId);
        String target = targetPackage.replace('.', '/');
        for (String from : PACKAGES) {
            String to = target + from.substring(from.lastIndexOf('/'));
            slashed.add(new String[] {from, to});
            String fromDot = from.replace('/', '.');
            patterns.add(new Pattern[] {
                // Dotted: not inside a longer name (no identifier character or '.' before it).
                Pattern.compile("(?<![" + ID_PART + ".])" + Pattern.quote(fromDot) + "(?![" + ID_PART + "])"),
                // Slashed: as above, or after a '/' that starts a path ("/dev/atakreactive/...", "!/dev/..."), or
                // after the 'L' of a descriptor ("Ldev/atakreactive/...;").
                Pattern.compile("(?:(?<![" + ID_PART + "./])|(?<=(?:^|[^" + ID_PART + "./])/)|(?<=(?:^|[\\[(;)<>:*+\\-])L))"
                    + Pattern.quote(from) + "(?![" + ID_PART + "])"),
            });
            replacements.add(new String[] {to.replace('/', '.'), to});
        }
    }

    /** {@code takxr.<plugin id, [.-] to _>}: one package segment per plugin. */
    static String targetPackage(String pluginId)
    {
        return ROOT + "." + pluginId.replaceAll("[.-]", "_");
    }

    /** The relocated internal name of a class, or {@code name} itself. */
    String mapInternal(String name)
    {
        for (String[] m : slashed) {
            if (name.equals(m[0]) || name.startsWith(m[0] + "/")) return m[1] + name.substring(m[0].length());
        }
        return name;
    }

    /** The relocated path of a jar entry (a class or a resource), or {@code entry} itself. Never moves {@code web/}. */
    String mapPath(String entry)
    {
        if (entry.startsWith("web/")) return entry;
        Matcher v = VERSIONED.matcher(entry);
        if (v.matches()) return v.group(1) + mapPath(v.group(2));
        if (entry.startsWith(SERVICES)) return SERVICES + mapString(entry.substring(SERVICES.length()));
        for (String[] m : slashed) {
            if (entry.startsWith(m[0] + "/")) return m[1] + entry.substring(m[0].length());
        }
        return entry;
    }

    /** Every mention of an old package in {@code s}, dotted or slashed, at a package boundary, relocated. */
    String mapString(String s)
    {
        if (s.indexOf("atakreactive") < 0) return s;
        String r = s;
        for (int i = 0; i < patterns.size(); i++) {
            r = patterns.get(i)[0].matcher(r).replaceAll(Matcher.quoteReplacement(replacements.get(i)[0]));
            r = patterns.get(i)[1].matcher(r).replaceAll(Matcher.quoteReplacement(replacements.get(i)[1]));
        }
        return r;
    }

    /** Whether the bytes mention an old package at all: other classes are copied byte for byte. */
    static boolean mentions(byte[] b)
    {
        return MENTION.matcher(new String(b, StandardCharsets.ISO_8859_1)).find();
    }

    /** One class, relocated. {@code entry} names it in errors. */
    byte[] mapClass(String entry, byte[] b)
    {
        if (!mentions(b)) return b;
        ClassReader reader;
        try {
            reader = new ClassReader(b);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(entry + " is not a class file ASM can read (" + e + "), so it cannot "
                + "be relocated", e);
        }
        // No ClassReader in the writer: copying the reader's constant pool would keep the old names in it.
        ClassWriter writer = new ClassWriter(0);
        reader.accept(new ClassRemapper(writer, new Remapper()
        {
            @Override
            public String map(String internalName)
            {
                return mapInternal(internalName);
            }

            @Override
            public Object mapValue(Object value)
            {
                return value instanceof String ? mapString((String) value) : super.mapValue(value);
            }
        }), 0);
        return writer.toByteArray();
    }

    /** A {@code META-INF/services} file: each provider line, relocated (comments and blanks kept). */
    byte[] mapServices(byte[] b)
    {
        return mapString(new String(b, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
    }

    /** What {@link #relocate} did. */
    static final class Result
    {
        int classesRewritten;
        int entriesMoved;
    }

    /**
     * Rewrites {@code jar} in place: every entry relocated, in the same order, with the same times; directory entries
     * are written for every parent of a file. Fails, leaving {@code jar} as it was, when two entries end up with one
     * name.
     */
    Result relocate(File jar)
    {
        Result result = new Result();
        Path tmp = jar.toPath().resolveSibling(jar.getName() + ".relocating");
        Map<String, String> sources = new LinkedHashMap<>();
        List<String> duplicates = new ArrayList<>();
        try (ZipFile in = new ZipFile(jar); OutputStream os = Files.newOutputStream(tmp); ZipOutputStream out = new ZipOutputStream(os)) {
            Set<String> dirs = new LinkedHashSet<>();
            Enumeration<? extends ZipEntry> entries = in.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (e.isDirectory()) {
                    String mapped = mapPath(name);
                    // A directory of an old package goes; one that stays is kept where it is (empty ones included).
                    if (mapped.equals(name) && !underOldPackage(name)) writeDir(out, name, e.getTime(), dirs);
                    continue;
                }
                byte[] b = read(in, e);
                String mapped = mapPath(name);
                if (!mapped.equals(name)) result.entriesMoved++;
                if (name.startsWith("web/")) {
                    // Never touched.
                } else if (name.endsWith(".class") && !name.endsWith("module-info.class")) {
                    byte[] c = mapClass(name, b);
                    if (c != b) result.classesRewritten++;
                    b = c;
                } else if (name.startsWith(SERVICES) && name.indexOf('/', SERVICES.length()) < 0) {
                    b = mapServices(b);
                }
                String prev = sources.putIfAbsent(mapped, name);
                if (prev != null) {
                    duplicates.add(mapped + " (from " + prev + " and " + name + ")");
                    continue;
                }
                int slash = mapped.lastIndexOf('/');
                if (slash > 0) writeParents(out, mapped.substring(0, slash + 1), e.getTime(), dirs);
                ZipEntry o = new ZipEntry(mapped);
                o.setTime(e.getTime());
                out.putNextEntry(o);
                out.write(b);
                out.closeEntry();
            }
        } catch (IOException e) {
            deleteQuietly(tmp);
            throw new UncheckedIOException("cannot relocate " + jar, e);
        } catch (RuntimeException e) {
            deleteQuietly(tmp);
            throw e;
        }
        if (!duplicates.isEmpty()) {
            deleteQuietly(tmp);
            throw new IllegalStateException("relocating the runtime and bridge into " + targetPackage + " gives "
                + duplicates.size() + " entries twice, e.g. " + duplicates.subList(0, Math.min(5, duplicates.size()))
                + ": is the runtime or the bridge in the jar twice (a dependency of its own, or in the plugin's classes)?");
        }
        try {
            Files.move(tmp, jar.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            deleteQuietly(tmp);
            throw new UncheckedIOException("cannot replace " + jar, e);
        }
        return result;
    }

    private static boolean underOldPackage(String dir)
    {
        for (String p : PACKAGES) {
            if ((p + "/").startsWith(dir) || dir.startsWith(p + "/")) return true;
        }
        return false;
    }

    private static void writeParents(ZipOutputStream out, String dir, long time, Set<String> dirs) throws IOException
    {
        for (int i = dir.indexOf('/'); i >= 0; i = dir.indexOf('/', i + 1)) {
            writeDir(out, dir.substring(0, i + 1), time, dirs);
        }
    }

    private static void writeDir(ZipOutputStream out, String dir, long time, Set<String> dirs) throws IOException
    {
        if (!dirs.add(dir)) return;
        ZipEntry d = new ZipEntry(dir);
        d.setTime(time);
        out.putNextEntry(d);
        out.closeEntry();
    }

    private static byte[] read(ZipFile z, ZipEntry e) throws IOException
    {
        try (InputStream in = z.getInputStream(e)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            in.transferTo(buf);
            return buf.toByteArray();
        }
    }

    private static void deleteQuietly(Path p)
    {
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
            // best effort: the next build overwrites it
        }
    }

    /**
     * Every entry of {@code jar} outside {@link #ALLOWLIST} that still mentions an old package, with what it says:
     * class files' constant pools and every other entry's bytes, read as Latin-1.
     *
     * <p>An entry that is itself a zip, whatever its name ({@code lib/helper.jar}, {@code .zip}, {@code .war}, none;
     * class loaders load jars under any name), is opened and its entries scanned the same way, down to
     * {@link #MAX_NESTING} levels, because its compressed bytes hide what it says (#331). It counts as a zip by its
     * signature: a local file header at its start, or an end-of-central-directory record at its end (so a jar with a
     * launcher script prepended counts too), and it is read through its central directory, as Java's class loaders
     * read it. The relocator never rewrites a nested jar, so a reference there is always reported, as
     * {@code <jar>!/<entry>}; inside a nested jar only its own {@code META-INF/maven/} is skipped. What the scan can't
     * check is reported too, never trusted: a zip nested deeper than {@link #MAX_NESTING}, a zip that can't be opened,
     * and a nested entry that can't be read. The other entries of that nested jar are still scanned.
     */
    static List<String> leftovers(File jar)
    {
        List<String> found = new ArrayList<>();
        Scan scan = new Scan(jar.toPath());
        try (ZipFile z = new ZipFile(jar)) {
            scan.zip(z, "", 0, found);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + jar, e);
        } finally {
            scan.close();
        }
        return found;
    }

    /** How deep {@link #leftovers} opens zips inside zips. */
    static final int MAX_NESTING = 4;
    private static final String NESTED_NOTE = "; nested jars are not relocated";

    /**
     * Whether {@code b} is a zip: a local file header at the start, or an end-of-central-directory record whose
     * comment ends exactly at the end (a prefixed jar, an empty zip).
     */
    static boolean looksLikeZip(byte[] b)
    {
        if (b.length >= 4 && b[0] == 'P' && b[1] == 'K' && b[2] == 3 && b[3] == 4) return true;
        for (int p = b.length - 22; p >= 0 && p >= b.length - 22 - 0xFFFF; p--) {
            if (b[p] == 'P' && b[p + 1] == 'K' && b[p + 2] == 5 && b[p + 3] == 6
                && p + 22 + ((b[p + 20] & 0xFF) | (b[p + 21] & 0xFF) << 8) == b.length) {
                return true;
            }
        }
        return false;
    }

    /** One {@link #leftovers} run: nested zips go through temp files beside the scanned jar, removed at the end. */
    private static final class Scan
    {
        private final Path jar;
        private Path dir;
        private int count;

        Scan(Path jar)
        {
            this.jar = jar;
        }

        /** The entries of {@code z}, at {@code prefix} ("" for the jar itself, else "{@code a.jar!/}"), into {@code found}. */
        void zip(ZipFile z, String prefix, int depth, List<String> found) throws IOException
        {
            boolean nested = !prefix.isEmpty();
            String note = nested ? NESTED_NOTE : "";
            Enumeration<? extends ZipEntry> entries = z.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (nested ? name.startsWith("META-INF/maven/") : allowlisted(name)) continue;
                String where = prefix + name;
                if (LEFTOVER.matcher(name).find()) {
                    found.add(where + " (its path" + note + ")");
                    continue;
                }
                if (e.isDirectory()) continue;
                byte[] b;
                try {
                    b = read(z, e);
                } catch (IOException | RuntimeException x) {
                    if (!nested) throw x;
                    found.add(where + " (cannot be read, so it was not checked: " + x + ")");
                    continue;
                }
                if (looksLikeZip(b)) {
                    nested(where, b, depth, found);
                    continue;
                }
                Matcher m = LEFTOVER.matcher(new String(b, StandardCharsets.ISO_8859_1));
                if (m.find()) found.add(where + " (names " + m.group().replace('/', '.') + note + ")");
            }
        }

        private void nested(String where, byte[] b, int depth, List<String> found) throws IOException
        {
            if (depth >= MAX_NESTING) {
                found.add(where + " (a jar nested more than " + MAX_NESTING + " deep, which the scan does not open)");
                return;
            }
            if (dir == null) dir = Files.createTempDirectory(jar.toAbsolutePath().getParent(), jar.getFileName() + ".scan-");
            Path tmp = dir.resolve(count++ + ".zip");
            Files.write(tmp, b);
            try (ZipFile inner = new ZipFile(tmp.toFile())) {
                zip(inner, where + "!/", depth + 1, found);
            } catch (IOException | RuntimeException x) {
                found.add(where + " (looks like a zip but cannot be read, so it was not checked: " + x + ")");
            } finally {
                Files.deleteIfExists(tmp);
            }
        }

        void close()
        {
            if (dir == null) return;
            try (Stream<Path> files = Files.list(dir)) {
                files.forEach(Relocator::deleteQuietly);
            } catch (IOException ignored) {
                // best effort, as below
            }
            deleteQuietly(dir);
        }
    }

    static boolean allowlisted(String entry)
    {
        for (String a : ALLOWLIST) {
            if (entry.startsWith(a)) return true;
        }
        return false;
    }
}
