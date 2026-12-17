package dev.atakreactive.takx.fixture.arsenal;

import dev.atakreactive.takx.runtime.BridgeMethod;
import dev.atakreactive.takx.runtime.ReactivePanel;
import dev.atakreactive.takx.runtime.TakxPlugins;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * {@code window._storeBridge}: the store (#231, #153). It installs plugins from its catalog into TAKX's {@code plugins/}
 * folder and hot-loads them through {@link TakxPlugins}, as a store plugin does with what it downloaded; here the
 * "download" is a jar the fixture carries ({@code store/} in its jar, built by its Gradle build), checked against the
 * catalog's sha256 before it is written to {@code plugins/}.
 *
 * <ul>
 *   <li>The page names a catalog entry, never a path or a URL; the store decides where the jar goes and what is
 *   loaded.</li>
 *   <li>{@link #install} is async (#189): {@code TakxPlugins.load} must not run on the JavaFX thread, and it holds this
 *   bridge thread until TAKX's "start these plugins?" dialog is answered or the wait passes. The wait is kept below the
 *   method's own timeout, so the page gets {@code PENDING} rather than a timed-out promise. A {@code PENDING} result's
 *   final outcome ({@code later()}, which completes on the EDT) is handed to this store's own thread and pushed to the
 *   page as a {@value #EVENT} event.</li>
 *   <li>The store keeps its own record of what it installed (in memory here; a real store persists it). On
 *   {@code RESTART_REQUIRED} for a new version of an item it installed, it moves the old jar out of {@code plugins/}
 *   so that TAKX finds only the new one at its next start. It never deletes a jar it has no record of.</li>
 * </ul>
 * Not test code: nothing here answers TAKX's dialog or knows about the e2e checks.
 */
public final class StoreBridge
{
    /** The event that carries a {@code PENDING} install's final result. */
    static final String EVENT = "fixture-store";
    /** {@link #install}'s own timeout (the page's promise). */
    static final long INSTALL_TIMEOUT_MS = 90_000;
    /** The most {@link #install} waits for TAKX: below {@link #INSTALL_TIMEOUT_MS}, leaving time to answer. */
    static final long MAX_WAIT_MS = 60_000;
    static final long MIN_WAIT_MS = 500;
    /** {@link #installed}'s timeout: TakxPlugins waits at most 5 s for each of its EDT lookups. */
    static final long LIST_TIMEOUT_MS = 15_000;

    /** A catalog entry: {@code store/catalog.tsv} in the fixture's jar, the jar itself under {@code store/<file>.bin}. */
    record Item(String id, String version, String file, String sha256, long size)
    {
        String key()
        {
            return id + "-" + version;
        }
    }

    private final List<Item> catalog;
    private final Path pluginsDir;
    private final Path replacedDir;
    /** What this store installed, by item id: its own record, the only thing it ever removes a jar on. */
    private final Map<String, Item> installed = new ConcurrentHashMap<>();
    /** {@code later()} completes on the EDT: its follow-up work runs here. */
    private final ExecutorService followUp = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "arsenal-shaped-store");
        t.setDaemon(true);
        return t;
    });
    private volatile ReactivePanel panel;

    StoreBridge(List<Item> catalog, Path takxDir)
    {
        this.catalog = List.copyOf(catalog);
        this.pluginsDir = takxDir.resolve("plugins");
        this.replacedDir = takxDir.resolve("arsenal-store").resolve("replaced");
    }

    /** TAKX's working directory ({@code user.dir}): its {@code plugins/} is where TAKX looks for plugins. */
    static StoreBridge forTakx() throws IOException
    {
        return new StoreBridge(readCatalog(), Path.of(System.getProperty("user.dir")));
    }

    void attach(ReactivePanel panel)
    {
        this.panel = panel;
    }

    void close()
    {
        followUp.shutdownNow();
    }

    /** The catalog, {@code [{"key","id","version","file"}]}. JavaFX thread, no I/O (read at start). */
    @BridgeMethod
    public String catalog()
    {
        final StringBuilder b = new StringBuilder("[");
        for (Item i : catalog)
        {
            if (b.length() > 1) b.append(',');
            b.append("{\"key\":").append(Json.str(i.key())).append(",\"id\":").append(Json.str(i.id()))
                    .append(",\"version\":").append(Json.str(i.version())).append(",\"file\":")
                    .append(Json.str(i.file())).append('}');
        }
        return b.append(']').toString();
    }

    /**
     * {@code {"ownJar","deployed":[...],"storeFiles":[...]}}: this plugin's own jar ({@link TakxPlugins#ownJar}), the
     * jars TAKX has deployed ({@link TakxPlugins#deployedJars}) and the catalog's jars now in {@code plugins/}, by file
     * name. Async: TakxPlugins refuses the JavaFX thread.
     */
    @BridgeMethod(async = true, timeoutMillis = LIST_TIMEOUT_MS)
    public String installed() throws IOException
    {
        final Optional<Path> own = TakxPlugins.ownJar(ArsenalShapedPlugin.class);
        final List<String> deployed = new ArrayList<>();
        for (Path p : TakxPlugins.deployedJars()) deployed.add(p.getFileName().toString());
        final List<String> present = new ArrayList<>();
        for (Item i : catalog)
        {
            if (Files.isRegularFile(pluginsDir.resolve(i.file()), LinkOption.NOFOLLOW_LINKS)) present.add(i.file());
        }
        return "{\"ownJar\":" + Json.str(own.map(p -> p.getFileName().toString()).orElse(null)) + ",\"deployed\":"
                + strings(deployed) + ",\"storeFiles\":" + strings(present) + "}";
    }

    /**
     * Installs the catalog entry {@code key}: writes its jar to {@code plugins/} (checked against the catalog's sha256
     * first), then {@link TakxPlugins#load} it, waiting for TAKX at most {@code waitMillis} (clamped to
     * {@value #MIN_WAIT_MS} to {@value #MAX_WAIT_MS}). Resolves {@code {"key","file","status","reason","jars","apps",
     * "replaced"}}; a {@code PENDING} one's final result arrives as a {@value #EVENT} event of the same shape.
     */
    @BridgeMethod(async = true, timeoutMillis = INSTALL_TIMEOUT_MS)
    public String install(String key, String waitMillis) throws IOException
    {
        final Item item = catalog.stream().filter(i -> i.key().equals(key)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("not in the catalog: " + key));
        final Duration wait = Duration.ofMillis(clamp(waitMillis));
        final Path target = pluginsDir.resolve(item.file());
        final boolean wrote = place(item, target);
        final TakxPlugins.LoadResult r = TakxPlugins.load(target, wait);
        if (r.status() == TakxPlugins.Status.PENDING)
        {
            // later() completes on the EDT: hand the follow-up (file moves, the event) to this store's own thread.
            r.later().thenAcceptAsync(fin -> {
                final String json = settle(item, target, wrote, fin);
                final ReactivePanel p = panel;
                if (p != null && !p.isDestroyed()) p.emit(EVENT, json);
            }, followUp);
            return result(item, r, null);
        }
        return settle(item, target, wrote, r);
    }

    /** What a final result means for the store's record and for {@code plugins/}; returns the result's JSON. */
    private String settle(Item item, Path target, boolean wrote, TakxPlugins.LoadResult r)
    {
        String replaced = null;
        switch (r.status())
        {
            case LOADED_STARTED, LOADED_NOT_STARTED, LOADED -> installed.put(item.id(), item);
            case RESTART_REQUIRED -> {
                // A new version of a loaded module: it takes effect at TAKX's next start. Only if this store installed
                // the old one (its own record, never a guess from family or file name) does it move that jar out of
                // plugins/, so TAKX then finds only the new one.
                final Item previous = installed.get(item.id());
                if (previous != null && !previous.file().equals(item.file()))
                {
                    try
                    {
                        Files.createDirectories(replacedDir);
                        Files.move(pluginsDir.resolve(previous.file()),
                                replacedDir.resolve(Instant.now().toEpochMilli() + "-" + previous.file()));
                        replaced = previous.file();
                        installed.put(item.id(), item);
                    } catch (IOException e)
                    {
                        ArsenalShapedPlugin.log.warn("[arsenal-shaped] store: could not move {} out of plugins/",
                                previous.file(), e);
                    }
                }
            }
            case REFUSED, FAILED -> {
                // Not loaded: don't leave a jar behind that TAKX would pick up at its next start.
                if (wrote) deleteQuietly(target);
            }
            default -> {
            }
        }
        ArsenalShapedPlugin.log.info("[arsenal-shaped] store: {} -> {}{}", item.file(), r.status(),
                replaced == null ? "" : " (moved " + replaced + " out of plugins/)");
        return result(item, r, replaced);
    }

    /**
     * Puts the item's jar at {@code target}: written next to it under a name TAKX doesn't load, checked against the
     * catalog, then moved into place. True if it wrote it; false if the same bytes were already there.
     */
    private synchronized boolean place(Item item, Path target) throws IOException
    {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
        {
            if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && item.sha256().equals(sha256(target))) return false;
            throw new IOException(target.getFileName() + " is already in plugins/ with other content: not replaced");
        }
        final Path part = pluginsDir.resolve("." + item.file() + ".part");
        try (InputStream in = StoreBridge.class.getClassLoader().getResourceAsStream("store/" + item.file() + ".bin"))
        {
            if (in == null) throw new IOException("store/" + item.file() + ".bin is not in the fixture's jar");
            try (OutputStream out = Files.newOutputStream(part, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))
            {
                in.transferTo(out);
            }
            if (Files.size(part) != item.size() || !item.sha256().equals(sha256(part)))
            {
                throw new IOException(item.file() + " doesn't match the catalog's size and sha256: not installed");
            }
            Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } finally
        {
            deleteQuietly(part);
        }
    }

    private static String result(Item item, TakxPlugins.LoadResult r, String replaced)
    {
        final StringBuilder jars = new StringBuilder("[");
        for (TakxPlugins.Jar j : r.jars())
        {
            if (jars.length() > 1) jars.append(',');
            jars.append("{\"name\":").append(Json.str(j.path().getFileName().toString())).append(",\"sha256\":")
                    .append(Json.str(j.sha256())).append(",\"loaded\":").append(j.loaded()).append('}');
        }
        final StringBuilder apps = new StringBuilder("[");
        for (TakxPlugins.App a : r.apps())
        {
            if (apps.length() > 1) apps.append(',');
            apps.append("{\"name\":").append(Json.str(a.name())).append(",\"version\":").append(Json.str(a.version()))
                    .append(",\"running\":").append(a.running()).append('}');
        }
        return "{\"key\":" + Json.str(item.key()) + ",\"file\":" + Json.str(item.file()) + ",\"status\":"
                + Json.str(r.status().name()) + ",\"reason\":" + Json.str(r.reason()) + ",\"jars\":" + jars + "],\"apps\":"
                + apps + "],\"replaced\":" + Json.str(replaced) + "}";
    }

    static List<Item> readCatalog() throws IOException
    {
        try (InputStream in = StoreBridge.class.getClassLoader().getResourceAsStream("store/catalog.tsv"))
        {
            if (in == null) throw new IOException("store/catalog.tsv is not in the fixture's jar");
            final List<Item> out = new ArrayList<>();
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n"))
            {
                if (line.isBlank()) continue;
                final String[] f = line.split("\t");
                if (f.length != 5) throw new IOException("store/catalog.tsv: bad line " + line);
                out.add(new Item(f[0], f[1], f[2], f[3], Long.parseLong(f[4])));
            }
            return out;
        }
    }

    private static long clamp(String waitMillis)
    {
        long ms;
        try
        {
            ms = Long.parseLong(waitMillis == null ? "" : waitMillis.trim());
        } catch (NumberFormatException e)
        {
            ms = MAX_WAIT_MS;
        }
        return Math.max(MIN_WAIT_MS, Math.min(MAX_WAIT_MS, ms));
    }

    private static String sha256(Path p) throws IOException
    {
        try (InputStream in = Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS))
        {
            final MessageDigest md = MessageDigest.getInstance("SHA-256");
            final byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
            return HexFormat.of().formatHex(md.digest());
        } catch (java.security.NoSuchAlgorithmException e)
        {
            throw new IllegalStateException(e);
        }
    }

    private static String strings(List<String> list)
    {
        final StringBuilder b = new StringBuilder("[");
        for (String s : list)
        {
            if (b.length() > 1) b.append(',');
            b.append(Json.str(s));
        }
        return b.append(']').toString();
    }

    private static void deleteQuietly(Path p)
    {
        try
        {
            Files.deleteIfExists(p);
        } catch (IOException e)
        {
            ArsenalShapedPlugin.log.warn("[arsenal-shaped] store: could not delete {}", p, e);
        }
    }
}
