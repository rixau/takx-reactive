package dev.atakreactive.takx.gradle;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.gradle.api.GradleException;
import org.gradle.api.file.FileCollection;

/**
 * What TAKX itself ships, so that the jar task can refuse it inside the plugin jar: TAKX already loads it, and a second
 * copy in the plugin's module clashes (LinkageError, ClassCastException, natives loaded twice). Derived from TAKX, not a
 * list of package names (#88, #112):
 * <ul>
 * <li>the jars of the TAKX install found ({@code $TAKX_HOME}, {@code /opt/TAKX}: a folder with
 * {@code load/platform-<version>.jar}), under {@code load/} and {@code modules/}, and the jars compiled against, are
 * read entry by entry;</li>
 * <li>a TAKX jar list ({@code takxReactive.takxJarList}, or {@code TAKX_JAR_LIST}), generated from a real install and
 * kept private, names every jar TAKX ships, with the directories of its entries. Every jar it names that this machine
 * lacks is matched by its directories. So CI, and an install that is missing jars, still get the whole guard;</li>
 * <li>with no install and no list, only the jars compiled against are checked, and the jar task warns.</li>
 * </ul>
 * The list is private: errors give a line number, never a line, and nothing here logs or copies its content.
 */
final class TakxJarGuard
{
    static final String TAKX_VERSION = TakxJars.TAKX_VERSION;

    final String source;
    final String warning;
    /** Read entry by entry. */
    final Set<File> files;
    final Set<String> names;
    /** The directories of the listed jars this machine lacks. */
    private final Set<String> dirs;

    private TakxJarGuard(String source, String warning, Set<File> files, Set<String> names, Set<String> dirs)
    {
        this.source = source;
        this.warning = warning;
        this.files = files;
        this.names = names;
        this.dirs = dirs;
    }

    static boolean guardedEntry(String e)
    {
        return !e.startsWith("META-INF/") && !e.equals("module-info.class");
    }

    static List<String> zipEntries(File f)
    {
        try (ZipFile z = new ZipFile(f)) {
            return z.stream().filter(e -> !e.isDirectory()).map(ZipEntry::getName).collect(Collectors.toList());
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + f, e);
        }
    }

    /** jar name -> the directories of its entries. */
    static Map<String, Set<String>> parseList(File f)
    {
        Map<String, Set<String>> jars = new LinkedHashMap<>();
        String version = null;
        Set<String> current = null;
        List<String> lines;
        try {
            lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new GradleException("cannot read the TAKX jar list " + f + ": " + e.getMessage());
        }
        // Errors give the line number, never the line: the list is private, and a build log may not be.
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            int n = i + 1;
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.startsWith(" ")) {
                if (current == null || !line.endsWith("/")) throw new GradleException(f + ":" + n + ": not a directory of a jar");
                current.add(line.substring(1));
            } else if (line.startsWith("jar ")) {
                current = new LinkedHashSet<>();
                jars.put(line.substring(4), current);
            } else if (line.startsWith("takx-version ")) {
                version = line.substring("takx-version ".length()).trim();
            } else {
                throw new GradleException(f + ":" + n + ": not a TAKX jar list line");
            }
        }
        if (!TAKX_VERSION.equals(version)) {
            throw new GradleException(f + " is a TAKX jar list for TAKX " + version + ", not " + TAKX_VERSION + ".");
        }
        if (jars.size() < 2) throw new GradleException(f + " lists no TAKX jars.");
        return jars;
    }

    /** The TAKX installs to read: none with {@code no-install}. */
    static List<File> homes(String mode, String takxHome, String defaultHome)
    {
        if ("no-install".equals(mode)) return List.of();
        Set<File> homes = new LinkedHashSet<>();
        for (String h : TakxJars.homeCandidates(takxHome, defaultHome)) {
            File c;
            try {
                c = new File(h).getCanonicalFile();
            } catch (IOException e) {
                continue;
            }
            if (new File(c, "load/platform-" + TAKX_VERSION + ".jar").isFile()) homes.add(c);
        }
        return new ArrayList<>(homes);
    }

    private static File canonical(File f)
    {
        try {
            return f.getCanonicalFile();
        } catch (IOException e) {
            return f.getAbsoluteFile();
        }
    }

    static TakxJarGuard resolve(FileCollection takxJars, File listFile, String mode, String takxHome, String defaultHome)
    {
        Map<String, Set<String>> listJars = Map.of();
        if (listFile != null) {
            if (!listFile.isFile()) {
                throw new GradleException("The TAKX jar list " + listFile + " (takxReactive.takxJarList or TAKX_JAR_LIST) "
                    + "is not a file. Point it at the list, or unset it.");
            }
            listJars = parseList(listFile);
        }
        List<File> homes = homes(mode, takxHome, defaultHome);
        Set<File> files = new LinkedHashSet<>();
        for (File home : homes) {
            for (String sub : List.of("load", "modules")) {
                Path d = new File(home, sub).toPath();
                if (!Files.isDirectory(d)) continue;
                try (Stream<Path> walk = Files.walk(d)) {
                    walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar"))
                        .forEach(p -> files.add(canonical(p.toFile())));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
        Set<File> compileJars = takxJars.getFiles();
        for (File f : compileJars) files.add(canonical(f));
        Set<String> haveNames = files.stream().map(File::getName).collect(Collectors.toCollection(LinkedHashSet::new));
        // The jars of the list that no file here stands for: matched by their directories.
        Map<String, Set<String>> lacking = new LinkedHashMap<>();
        listJars.forEach((name, ds) -> {
            if (!haveNames.contains(name)) lacking.put(name, ds);
        });
        Set<String> dirs = new HashSet<>();
        lacking.values().forEach(dirs::addAll);
        String homeList = homes.stream().map(File::toString).collect(Collectors.joining(", "));
        String warning = null;
        String source;
        if (!homes.isEmpty() && !listJars.isEmpty()) {
            source = "the TAKX " + TAKX_VERSION + " install at " + homeList + ", and the TAKX jar list " + listFile + " for the "
                + lacking.size() + " of its " + listJars.size() + " jars the install lacks";
        } else if (!homes.isEmpty()) {
            source = "the TAKX " + TAKX_VERSION + " install at " + homeList;
        } else if (!listJars.isEmpty()) {
            source = "the TAKX " + TAKX_VERSION + " jar list " + listFile + " (" + listJars.size() + " jars; "
                + ("no-install".equals(mode) ? "the TAKX install not used" : "no TAKX " + TAKX_VERSION + " install found") + ")";
        } else {
            int n = compileJars.size();
            source = "only the " + n + " TAKX jars compiled against";
            warning = "TAKX jar guard: NOT CHECKED: the plugin jar was checked for the " + n + " TAKX jars it "
                + "compiles against, but not for the rest of what TAKX " + TAKX_VERSION + " ships (the other jars under its load/ and "
                + "modules/), because there is no TAKX " + TAKX_VERSION + " install "
                + ("no-install".equals(mode) ? "(not used: takxReactive.takxJarGuard=no-install)" : "($TAKX_HOME, /opt/TAKX)")
                + " and no TAKX jar list. To check it, install TAKX " + TAKX_VERSION + " (or set TAKX_HOME to its folder), or "
                + "point takxReactive.takxJarList (gradle.properties or -P) or the TAKX_JAR_LIST environment variable at a "
                + "TAKX jar list (#112).";
        }
        Set<String> names = new HashSet<>(haveNames);
        names.addAll(listJars.keySet());
        return new TakxJarGuard(source, warning, Collections.unmodifiableSet(files), names, dirs);
    }

    /** The entries among {@code candidates} that are TAKX's. */
    List<String> match(Set<String> candidates)
    {
        List<String> hits = new ArrayList<>();
        Set<String> pending = candidates.stream().filter(TakxJarGuard::guardedEntry)
            .collect(Collectors.toCollection(LinkedHashSet::new));
        // A jar this machine lacks: an entry in one of its directories.
        for (String e : new ArrayList<>(pending)) {
            int slash = e.lastIndexOf('/');
            if (slash > 0 && dirs.contains(e.substring(0, slash + 1))) {
                hits.add(e);
                pending.remove(e);
            }
        }
        for (File j : files) {
            if (pending.isEmpty()) break;
            List<String> hit = zipEntries(j).stream().filter(pending::contains).collect(Collectors.toList());
            hits.addAll(hit);
            hit.forEach(pending::remove);
        }
        return hits;
    }
}
