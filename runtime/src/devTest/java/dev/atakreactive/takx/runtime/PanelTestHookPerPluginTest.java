package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.StandardProtocolFamily;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * #306: one panel test hook per runtime copy, in {@code <base>/plugins/<pluginId>/}. Two dev copies in one JVM (the
 * second one loaded by a class loader of its own, as a second plugin's bundled runtime is) each open their own hook
 * under the same session directory; neither removes the other's socket, and a copy whose directory already holds a
 * live hook's socket leaves it alone (#300 found the later copy deleting the earlier one's).
 */
class PanelTestHookPerPluginTest
{
    private static final String PKG = PanelTestHook.class.getPackageName() + ".";

    private Path tmp;
    private PanelTestHook hook;
    /** Hooks of the second copy, closed reflectively after each test. */
    private final List<Object> otherHooks = new ArrayList<>();
    private URLClassLoader otherCopy;

    @BeforeEach
    void setUp() throws IOException
    {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "POSIX only");
        tmp = Files.createTempDirectory("takx-hook-plugins-");
    }

    @AfterEach
    void tearDown() throws Exception
    {
        if (hook != null) hook.close();
        for (Object h : otherHooks) ((AutoCloseable) h).close();
        if (otherCopy != null) otherCopy.close();
        if (tmp != null) try (Stream<Path> s = Files.walk(tmp))
        {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    /**
     * A second copy of the runtime's classes in this JVM: the runtime package is loaded child-first from the same
     * classes, everything else (JavaFX, the host, slf4j) from the parent, as a second plugin's module would.
     */
    private Class<?> otherCopyOfTheHook() throws Exception
    {
        final URL classes = PanelTestHook.class.getProtectionDomain().getCodeSource().getLocation();
        otherCopy = new URLClassLoader("other-runtime-copy", new URL[] {classes}, PanelTestHook.class.getClassLoader())
        {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException
            {
                if (!name.startsWith(PKG)) return super.loadClass(name, resolve);
                synchronized (getClassLoadingLock(name))
                {
                    Class<?> c = findLoadedClass(name);
                    if (c == null) c = findClass(name);
                    if (resolve) resolveClass(c);
                    return c;
                }
            }
        };
        final Class<?> other = Class.forName(PanelTestHook.class.getName(), true, otherCopy);
        assertNotEquals(PanelTestHook.class, other, "the test needs a second copy of the class");
        return other;
    }

    /** {@code openForPlugin} of the other copy; its own exception is rethrown. */
    private Object openInOtherCopy(Class<?> other, Path base, String plugin) throws Exception
    {
        final Method m = other.getDeclaredMethod("openForPlugin", Path.class, String.class, String.class, List.class);
        m.setAccessible(true);
        try
        {
            final Object h = m.invoke(null, base, "test", plugin, List.of());
            otherHooks.add(h);
            return h;
        } catch (InvocationTargetException e)
        {
            if (e.getCause() instanceof Exception x) throw x;
            throw e;
        }
    }

    static Map<?, ?> state(Path dir) throws IOException
    {
        return (Map<?, ?>) Json.parse(Files.readString(dir.resolve(PanelTestHook.STATE)));
    }

    private static int mode(Path p) throws IOException
    {
        return (Integer) Files.getAttribute(p, "unix:mode", LinkOption.NOFOLLOW_LINKS) & 0777;
    }

    /** {@code ping} on the hook {@code hook.json} in {@code dir} names, with its token: its value. */
    static Map<?, ?> ping(Path dir) throws IOException
    {
        final Map<?, ?> a = ask(dir, Json.obj().string("op", "ping"));
        assertEquals(Boolean.TRUE, a.get("ok"), a.toString());
        return (Map<?, ?>) a.get("value");
    }

    /** One request ({@code req} plus the token) to the hook {@code hook.json} in {@code dir} names: the answer. */
    static Map<?, ?> ask(Path dir, Json.Obj req) throws IOException
    {
        final Map<?, ?> s = state(dir);
        try (SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX))
        {
            ch.connect(UnixDomainSocketAddress.of(Path.of((String) s.get("socket"))));
            final OutputStream out = Channels.newOutputStream(ch);
            out.write((req.string("token", (String) s.get("token")).text() + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            return (Map<?, ?>) Json.parse(PanelTestHook.readLine(Channels.newInputStream(ch)));
        }
    }

    @Test
    void theHookOpensInItsPluginsDirectoryUnderTheSessionsDirectory() throws Exception
    {
        final Path base = tmp.resolve("hook"); // not there yet: made private, as the plugins/ and plugin directories
        hook = PanelTestHook.openForPlugin(base, "test", "alpha", List.of());

        final Path dir = base.resolve(PanelTestHook.PLUGINS).resolve("alpha");
        assertEquals(dir.resolve(PanelTestHook.SOCKET), hook.socket());
        assertEquals(dir.resolve(PanelTestHook.STATE), hook.stateFile());
        for (Path d : List.of(base, base.resolve(PanelTestHook.PLUGINS), dir)) assertEquals(0700, mode(d), d.toString());
        assertEquals(0600, mode(hook.socket()));
        assertEquals("alpha", state(dir).get("plugin"));
        assertFalse(Files.exists(base.resolve(PanelTestHook.STATE)), "nothing at the top: every hook has its directory");
        final Map<?, ?> p = ping(dir);
        assertEquals("alpha", p.get("plugin"));
        assertInstanceOf(List.class, p.get("plugins"));
    }

    @Test
    void twoRuntimeCopiesInOneJvmEachHaveTheirOwnHookAndNeitherRemovesTheOthersSocket() throws Exception
    {
        final Path base = Files.createDirectory(tmp.resolve("hook"), PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------")));
        hook = PanelTestHook.openForPlugin(base, "test", "alpha", List.of());
        final Class<?> other = otherCopyOfTheHook();
        final AutoCloseable beta = (AutoCloseable) openInOtherCopy(other, base, "beta");

        final Path a = base.resolve(PanelTestHook.PLUGINS).resolve("alpha");
        final Path b = base.resolve(PanelTestHook.PLUGINS).resolve("beta");
        assertTrue(PanelTestHook.answers(a.resolve(PanelTestHook.SOCKET)), "the first copy's socket is still there");
        assertTrue(PanelTestHook.answers(b.resolve(PanelTestHook.SOCKET)));
        assertEquals("alpha", ping(a).get("plugin"));
        assertEquals("beta", ping(b).get("plugin"));
        assertNotEquals(state(a).get("token"), state(b).get("token"));

        // One copy at a time per JVM was the old rule (a second hook was refused): it is per copy now.
        assertThrows(IOException.class, () -> PanelTestHook.openForPlugin(base, "again", "gamma", List.of()),
                "one hook per runtime copy");

        // Closing one copy's hook leaves the other's working.
        beta.close();
        assertFalse(Files.exists(b.resolve(PanelTestHook.SOCKET), LinkOption.NOFOLLOW_LINKS));
        assertTrue(PanelTestHook.answers(a.resolve(PanelTestHook.SOCKET)));
        assertEquals("alpha", ping(a).get("plugin"));
    }

    @Test
    void aCopyLeavesALiveHooksSocketAloneEvenInItsOwnDirectory() throws Exception
    {
        final Path base = tmp.resolve("hook");
        hook = PanelTestHook.openForPlugin(base, "test", "alpha", List.of());
        final Path a = base.resolve(PanelTestHook.PLUGINS).resolve("alpha");
        final String json = Files.readString(a.resolve(PanelTestHook.STATE));

        // Another copy for the same id (the host refuses a second claim, so this is only a guard): refused, nothing
        // of the live hook's touched, hook.json not overwritten with an error.
        final Exception e = assertThrows(IOException.class, () -> openInOtherCopy(otherCopyOfTheHook(), base, "alpha"));
        assertTrue(e.getMessage().contains("holds") && e.getMessage().contains("left alone"), e.getMessage());
        assertEquals(json, Files.readString(a.resolve(PanelTestHook.STATE)));
        assertTrue(PanelTestHook.answers(a.resolve(PanelTestHook.SOCKET)));
        assertEquals("alpha", ping(a).get("plugin"));
    }

    /**
     * #346: a copy refused because another copy in this JVM holds {@code hook.lock} must not close its channel to it.
     * The lock is a POSIX record lock owned by the process, so that close released the live hook's lock and another
     * process could take it. A child JVM tries the lock after the refusal: still held; once the hook closes: free.
     */
    @Test
    void aRefusedCopyLeavesTheLiveHooksLockHeldAgainstOtherProcesses() throws Exception
    {
        final Path base = tmp.resolve("hook");
        hook = PanelTestHook.openForPlugin(base, "test", "alpha", List.of());
        final Path lock = base.resolve(PanelTestHook.PLUGINS).resolve("alpha").resolve(PanelTestHook.LOCK);
        assertEquals("held", LockProbe.inChildJvm(lock), "before the refusal");

        final Exception e = assertThrows(IOException.class, () -> openInOtherCopy(otherCopyOfTheHook(), base, "alpha"));
        assertTrue(e.getMessage().contains("holds"), e.getMessage());
        assertEquals("held", LockProbe.inChildJvm(lock), "a refused copy released the live hook's lock");
        assertTrue(PanelTestHook.answers(hook.socket()));

        hook.close();
        hook = null;
        assertEquals("free", LockProbe.inChildJvm(lock), "the probe can take the lock once the hook is closed");
    }

    /** Run in a child JVM: tries {@code args[0]}'s lock and prints {@code held} or {@code free}. */
    static final class LockProbe
    {
        public static void main(String[] args) throws IOException
        {
            try (FileChannel ch = FileChannel.open(Path.of(args[0]), StandardOpenOption.WRITE))
            {
                final FileLock l = ch.tryLock();
                System.out.println(l == null ? "held" : "free");
            }
        }

        /** {@link #main} in a child JVM on this test's class path: what it printed. */
        static String inChildJvm(Path lock) throws Exception
        {
            final Path java = Path.of(System.getProperty("java.home"), "bin", "java");
            final Process p = new ProcessBuilder(java.toString(), "-Xmx32m",
                    "-Duser.home=" + System.getProperty("user.home"), "-cp", System.getProperty("java.class.path"),
                    LockProbe.class.getName(), lock.toString()).redirectErrorStream(true).start();
            try
            {
                assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the probe JVM did not finish");
                final String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
                assertEquals(0, p.exitValue(), out);
                return out;
            } finally
            {
                p.destroyForcibly();
            }
        }
    }

    /**
     * #306 review: two copies for the same plugin id reaching their first panel together. Exactly one opens a hook, and
     * the other touches neither its socket nor its hook.json (it used to delete the live socket when its own bind
     * failed, and to overwrite hook.json with its error). Many rounds, both copies released by one barrier.
     */
    @Test
    void twoCopiesRacingForOneIdNeverTakeTheWinnersSocketOrHookJson() throws Exception
    {
        final Path base = tmp.resolve("hook");
        final Path a = base.resolve(PanelTestHook.PLUGINS).resolve("alpha");
        final Class<?> other = otherCopyOfTheHook();
        final Method open = other.getDeclaredMethod("openForPlugin", Path.class, String.class, String.class, List.class);
        open.setAccessible(true);
        final ExecutorService ex = Executors.newFixedThreadPool(2);
        try
        {
            for (int round = 0; round < 200; round++)
            {
                final CyclicBarrier go = new CyclicBarrier(2);
                final Future<Object> mine = ex.submit(() -> {
                    go.await(10, TimeUnit.SECONDS);
                    return PanelTestHook.openForPlugin(base, "race", "alpha", List.of());
                });
                final Future<Object> theirs = ex.submit(() -> {
                    go.await(10, TimeUnit.SECONDS);
                    try
                    {
                        return open.invoke(null, base, "race", "alpha", List.of());
                    } catch (InvocationTargetException e)
                    {
                        throw (Exception) e.getCause();
                    }
                });
                final Object h1 = openedOrNull(mine);
                final Object h2 = openedOrNull(theirs);
                try
                {
                    assertTrue((h1 == null) != (h2 == null), "round " + round + ": exactly one copy opens a hook ("
                            + h1 + ", " + h2 + ")");
                    final Map<?, ?> st = state(a);
                    assertNull(st.get("error"), "round " + round + ": hook.json overwritten: " + st);
                    assertEquals(a.resolve(PanelTestHook.SOCKET).toString(), st.get("socket"));
                    assertTrue(PanelTestHook.answers(a.resolve(PanelTestHook.SOCKET)),
                            "round " + round + ": the winner's socket was removed");
                    assertEquals("alpha", ping(a).get("plugin"), "round " + round);
                } finally
                {
                    for (Object h : new Object[] {h1, h2}) if (h != null) ((AutoCloseable) h).close();
                }
                assertFalse(Files.exists(a.resolve(PanelTestHook.SOCKET), LinkOption.NOFOLLOW_LINKS));
            }
        } finally
        {
            ex.shutdownNow();
        }
    }

    /** The hook a racing open returned, or null if it was refused with an IOException. */
    private static Object openedOrNull(Future<Object> f) throws Exception
    {
        try
        {
            return f.get(30, TimeUnit.SECONDS);
        } catch (ExecutionException e)
        {
            if (e.getCause() instanceof IOException) return null;
            throw e;
        }
    }

    /** A socket something listens on without holding the lock (not a hook of ours): left alone, nothing written. */
    @Test
    void aListeningSocketThatIsNoHooksIsLeftAloneToo() throws Exception
    {
        final Path base = tmp.resolve("hook");
        final Path a = base.resolve(PanelTestHook.PLUGINS).resolve("alpha");
        Files.createDirectories(a);
        for (Path d : List.of(base, base.resolve(PanelTestHook.PLUGINS), a))
        {
            Files.setPosixFilePermissions(d, PosixFilePermissions.fromString("rwx------"));
        }
        try (ServerSocketChannel s = ServerSocketChannel.open(StandardProtocolFamily.UNIX))
        {
            s.bind(UnixDomainSocketAddress.of(a.resolve(PanelTestHook.SOCKET)));
            final IOException e = assertThrows(IOException.class,
                    () -> PanelTestHook.openForPlugin(base, "test", "alpha", List.of()));
            assertTrue(e.getMessage().contains("already listens"), e.getMessage());
            assertTrue(PanelTestHook.answers(a.resolve(PanelTestHook.SOCKET)));
            assertFalse(Files.exists(a.resolve(PanelTestHook.STATE)), "no hook.json written");
        }
        assertNull(PanelTestHook.running());
    }

    @Test
    void aStaleSocketNothingListensOnIsReplaced() throws Exception
    {
        final Path base = tmp.resolve("hook");
        final Path a = base.resolve(PanelTestHook.PLUGINS).resolve("alpha");
        Files.createDirectories(a);
        for (Path d : List.of(base, base.resolve(PanelTestHook.PLUGINS), a))
        {
            Files.setPosixFilePermissions(d, PosixFilePermissions.fromString("rwx------"));
        }
        // A socket file a killed TAKX left: bound, then closed (the file stays).
        try (ServerSocketChannel s = ServerSocketChannel.open(StandardProtocolFamily.UNIX))
        {
            s.bind(UnixDomainSocketAddress.of(a.resolve(PanelTestHook.SOCKET)));
        }
        assertFalse(PanelTestHook.answers(a.resolve(PanelTestHook.SOCKET)));
        hook = PanelTestHook.openForPlugin(base, "test", "alpha", List.of());
        assertEquals("alpha", ping(a).get("plugin"));
    }

    @Test
    void theSessionsDirectoryAndPluginsMustBePrivateAndThePluginIdValid() throws Exception
    {
        final Path open = Files.createDirectory(tmp.resolve("open"));
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThrows(IOException.class, () -> PanelTestHook.openForPlugin(open, "test", "alpha", List.of()));
        assertFalse(Files.exists(open.resolve(PanelTestHook.PLUGINS)), "nothing made in a directory open to others");

        final Path base = Files.createDirectory(tmp.resolve("base"), PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------")));
        final Path plugins = Files.createDirectory(base.resolve(PanelTestHook.PLUGINS));
        Files.setPosixFilePermissions(plugins, PosixFilePermissions.fromString("rwxrwx---"));
        assertThrows(IOException.class, () -> PanelTestHook.openForPlugin(base, "test", "alpha", List.of()));
        assertFalse(Files.exists(plugins.resolve("alpha")));

        Files.setPosixFilePermissions(plugins, PosixFilePermissions.fromString("rwx------"));
        for (String bad : new String[] {"..", ".", "Alpha", "a/b", "", "x".repeat(65)})
        {
            assertThrows(IOException.class, () -> PanelTestHook.openForPlugin(base, "test", bad, List.of()), bad);
        }
        assertThrows(IOException.class, () -> PanelTestHook.openForPlugin(base, "test", null, List.of()));
        assertNull(PanelTestHook.running());
        try (Stream<Path> l = Files.list(plugins))
        {
            assertEquals(0, l.count());
        }
    }
}
