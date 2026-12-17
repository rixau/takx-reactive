package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * #172: a hook directory whose {@code hook.sock} would be over a Unix socket's path limit. The socket then goes in a
 * short private directory that {@code hook.json} names, and if none can be made the hook fails with the reason in
 * {@code hook.json}, not only in the log. Everything is made under one temporary directory (the "short bases" too).
 */
class PanelTestHookSocketPathTest
{
    private Path tmp;
    private PanelTestHook hook;

    @BeforeEach
    void setUp() throws IOException
    {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "POSIX only");
        tmp = Files.createTempDirectory("takx-hook-path-");
    }

    @AfterEach
    void tearDown() throws IOException
    {
        if (hook != null) hook.close();
        if (tmp != null) try (Stream<Path> s = Files.walk(tmp))
        {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    /** A directory deep enough that {@code <dir>/hook.sock} is well over the limit. */
    private Path longDir(Path under) throws IOException
    {
        final Path d = under.resolve("x".repeat(60)).resolve("y".repeat(60)).resolve("hook");
        Files.createDirectories(d.getParent());
        Files.setPosixFilePermissions(d.getParent(), PosixFilePermissions.fromString("rwx------")); // whatever the umask
        assertFalse(PanelTestHook.fits(d.resolve(PanelTestHook.SOCKET)), "the test needs a path over the limit");
        return d;
    }

    private static Map<?, ?> state(Path dir) throws IOException
    {
        return (Map<?, ?>) Json.parse(Files.readString(dir.resolve(PanelTestHook.STATE)));
    }

    private static int mode(Path p) throws IOException
    {
        return (Integer) Files.getAttribute(p, "unix:mode", LinkOption.NOFOLLOW_LINKS) & 0777;
    }

    @Test
    void aLongDirectoryGetsItsSocketInAShortPrivateDirectoryThatHookJsonNames() throws Exception
    {
        final Path base = Files.createDirectory(tmp.resolve("base"), PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------")));
        final Path dir = longDir(tmp);
        hook = PanelTestHook.open(dir, "test", List.of(base));

        final Path sd = hook.socketDir();
        assertNotNull(sd, "the socket is not in the long directory");
        assertEquals(base, sd.getParent());
        assertTrue(sd.getFileName().toString().startsWith(PanelTestHook.SHORT_DIR_PREFIX), sd.toString());
        assertEquals(sd.resolve(PanelTestHook.SOCKET), hook.socket());
        assertTrue(PanelTestHook.fits(hook.socket()));
        assertEquals(0700, mode(sd));
        assertEquals(0600, mode(hook.socket()));
        PanelTestHook.checkPrivateDir(sd); // this process's uid, not a symlink, closed to others
        assertFalse(Files.exists(dir.resolve(PanelTestHook.SOCKET), LinkOption.NOFOLLOW_LINKS));

        // hook.json stays in the hook's directory (0600) and names the socket; a client that follows it is answered.
        assertEquals(0600, mode(dir.resolve(PanelTestHook.STATE)));
        final Map<?, ?> s = state(dir);
        assertEquals(hook.socket().toString(), s.get("socket"));
        assertNull(s.get("error"));
        try (SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX))
        {
            ch.connect(UnixDomainSocketAddress.of(Path.of((String) s.get("socket"))));
            final OutputStream out = Channels.newOutputStream(ch);
            out.write((Json.obj().string("token", (String) s.get("token")).string("op", "ping").text() + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            final Map<?, ?> a = (Map<?, ?>) Json.parse(PanelTestHook.readLine(Channels.newInputStream(ch)));
            assertEquals(Boolean.TRUE, a.get("ok"), a.toString());
        }

        hook.close();
        hook = null;
        assertFalse(Files.exists(sd, LinkOption.NOFOLLOW_LINKS), "closing removes the short directory");
        assertFalse(Files.exists(dir.resolve(PanelTestHook.STATE)));
    }

    @Test
    void aShortDirectoryKeepsItsSocket() throws Exception
    {
        final Path dir = tmp.resolve("hook");
        hook = PanelTestHook.open(dir, "test", List.of());
        assertNull(hook.socketDir());
        assertEquals(dir.resolve(PanelTestHook.SOCKET), hook.socket());
    }

    @Test
    void withNoUsableShortBaseTheHookFailsAndHookJsonSaysWhy() throws Exception
    {
        final Path dir = longDir(tmp);
        // Too long itself; a symlink to a good directory; a directory others can write to that isn't sticky.
        final Path tooLong = longDir(tmp.resolve("long-base")).getParent();
        final Path good = Files.createDirectory(tmp.resolve("good"));
        final Path link = Files.createSymbolicLink(tmp.resolve("link"), good);
        final Path open = Files.createDirectory(tmp.resolve("open"));
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwxrwxrwx"));

        final IOException e = assertThrows(IOException.class,
                () -> PanelTestHook.open(dir, "test", List.of(tooLong, link, open)));
        assertTrue(e.getMessage().contains("#172") && e.getMessage().contains("symlinks are refused")
                && e.getMessage().contains("not sticky") && e.getMessage().contains("too long"), e.getMessage());
        assertNull(PanelTestHook.running());

        final Map<?, ?> s = state(dir);
        assertEquals(e.getMessage(), s.get("error"));
        assertNull(s.get("socket"));
        assertNull(s.get("token"));
        assertEquals((double) ProcessHandle.current().pid(), ((Number) s.get("pid")).doubleValue());
        assertEquals(0600, mode(dir.resolve(PanelTestHook.STATE)));
        for (Path b : List.of(tooLong, good, open)) try (Stream<Path> l = Files.list(b))
        {
            assertTrue(l.noneMatch(p -> p.getFileName().toString().startsWith(PanelTestHook.SHORT_DIR_PREFIX)),
                    "nothing left in " + b);
        }
    }

    @Test
    void aBaseMustBeOursAndClosedOrSticky() throws Exception
    {
        final Path d = Files.createDirectory(tmp.resolve("b"));
        final int me = PanelTestHook.processUid(tmp);
        Files.setPosixFilePermissions(d, PosixFilePermissions.fromString("rwxr-xr-x"));
        PanelTestHook.checkBase(d, me);
        assertThrows(IOException.class, () -> PanelTestHook.checkBase(d, me + 1), "another user's, not sticky");
        Files.setPosixFilePermissions(d, PosixFilePermissions.fromString("rwxrwx---"));
        assertThrows(IOException.class, () -> PanelTestHook.checkBase(d, me), "group-writable, not sticky");
        // A sticky base (as /tmp is) is fine whoever owns it: no one else can rename or remove what we make in it.
        final Path sticky = Path.of("/tmp");
        if (((Integer) Files.getAttribute(sticky, "unix:mode") & 01000) != 0) PanelTestHook.checkBase(sticky, me + 1);
    }
}
