package dev.atakreactive.takx.runtime;

import javafx.application.Platform;
import javafx.embed.swing.SwingFXUtils;
import javafx.scene.image.WritableImage;
import javafx.scene.web.WebView;

import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The panel test hook (#150): lets a test outside the page list a TAKX's takx-reactive panels and run script in, read
 * and click them, with no test code in the plugin under test. <b>Dev builds only</b>: this class is compiled from
 * {@code src/devOnly/java} into {@code takx-runtime-dev} and never into the release jar, and {@link TestHookGate}
 * refuses to start it in a release build.
 * <p>
 * <b>One hook per runtime copy (#306).</b> Each plugin bundles its own copy of the runtime (#298, #304), and each dev
 * copy opens its own hook, in {@code <base>/plugins/<pluginId>/}, where {@code <base>} is the directory the session
 * names ({@code TAKX_REACTIVE_TEST_HOOK}) and {@code pluginId} the owner of the copy's first panel. A copy's hook sees
 * only its own copy's panels ({@link PanelRegistry} is per copy); {@code takx-reactive hook} finds every hook under
 * {@code <base>} and routes a request by plugin. {@code <base>} and {@code <base>/plugins} must be private as the
 * hook's own directory must (created so if missing). A copy never removes a socket another hook still listens on: the
 * hook holds an exclusive lock on {@code hook.lock} in its directory for its whole life, and a copy that can't get it
 * opens nothing; with the lock, a socket left in the directory is removed only once nothing answers on it, and a
 * socket that fails to bind is never removed (it isn't this hook's).
 * <p>
 * <b>Transport and authentication.</b> A Unix domain socket, {@code <dir>/hook.sock}, in a directory that must be the
 * current user's and closed to everyone else (mode {@code 0700}; the hook creates it so if it doesn't exist and refuses
 * one with any group or other permission, a symlink, or another owner). The socket is {@code 0600}. Next to it,
 * {@code hook.json} ({@code 0600}, written to a temporary file and renamed) holds {@code {version, pid, runtime,
 * build, plugin, socket, token, startedAt}}: a random 32-byte token generated at each start, which every request must carry. No TCP
 * port, so nothing a web page can reach and nothing another user can connect to; the token also keeps out a process
 * that is handed the socket path without {@code hook.json}. Linux and other POSIX systems only: on a file system
 * without POSIX permissions the hook is not opened.
 * <p>
 * <b>A long directory (#172).</b> A Unix socket's path is limited to {@value #MAX_SOCKET_PATH} bytes. When
 * {@code <dir>/hook.sock} is longer, the socket goes in a new directory {@code takx-hook-<random>} (mode {@code 0700},
 * this process's uid by number, not a symlink, checked as {@code <dir>} is) under {@code $XDG_RUNTIME_DIR} or
 * {@code /tmp} (a base must be a real directory that is this user's and closed to others' writes, or sticky), and
 * {@code hook.json}, still in {@code <dir>}, names it; {@link #close} removes it. If no base gives a short enough path
 * the hook is not opened and {@code hook.json} says why ({@code {version, pid, runtime, build, error, startedAt}}, no
 * socket or token), so a client reports it at once instead of waiting for a hook that never comes.
 * <p>
 * <b>Protocol.</b> One JSON object per line each way, any number of requests per connection, answered in order.
 * Request: {@code {"token", "op", "id"?, "plugin"?, "panel"?, "timeoutMs"?, ...}}. Answer: {@code {"id"?, "ok": true,
 * "value"?}} or {@code {"id"?, "ok": false, "error": <code>, "message"}}. A wrong or missing token is answered
 * {@code unauthorized}, logged, and the connection closed. Operations:
 * <ul>
 * <li>{@code ping}: the runtime version, the pid, the hook's plugin, the number of panels and the plugins they belong
 * to ({@code plugins}).</li>
 * <li>{@code panels}: every live panel: {@code {plugin, panel, loaded, location, origin, paused, pauses, resumes,
 * injections, bridges, compatible, zoom}} ({@code location} with the asset server's session token shortened).</li>
 * <li>{@code wait} ({@code selector}? or {@code until}?): waits until the panel exists and its page has loaded with its
 * bridges injected ({@code takxready} sent), then, if given, until {@code document.querySelector(selector)} finds an
 * element or the script {@code until} returns a truthy value (the value is the answer).</li>
 * <li>{@code eval} ({@code script}): runs {@code script} as the body of a function in the page ({@code return} gives
 * the value), so {@code "return document.title"}; a promise is awaited. The value comes back as JSON (what
 * {@code JSON.stringify} makes of it; {@code undefined} is no {@code value}). A JavaScript exception is
 * {@code js-error} with its message.</li>
 * <li>{@code click} ({@code selector}): {@code element.click()}, the same handlers a person's click reaches; refused
 * ({@code element-disabled}) for a disabled element.</li>
 * <li>{@code text} ({@code selector}): the element's {@code innerText}.</li>
 * <li>{@code fill} ({@code selector}, {@code value}): sets an input's, textarea's or select's value the way typing
 * does (through the native setter, then {@code input} and {@code change}), so React's controlled inputs see it.</li>
 * <li>{@code screenshot}: the panel's WebView as a PNG, {@code {width, height, png: <base64>}}.</li>
 * <li>{@code hide} / {@code show} (#205): collapse the panel to its dock button and show it again, as a person's
 * click on TAKX's dock does ({@code IUISpaceManager.hideComponent} / {@code showComponent}, on the EDT, as recorded by
 * {@link ReactiveDocking#dock}; a panel docked some other way is {@code not-docked}). The answer comes once the panel
 * reports it: hidden and paused (or never shown yet), or shown and resumed (still paused if its host paused it), and
 * has stayed so, with no further pause or resume, for {@link #settleMs}, since TAKX's {@code showComponent} attaches
 * a collapsed panel twice (a transient window, then the main frame). The value is the panel as {@code panels} lists
 * it, plus {@code showing}, {@code changed} (false when it was already so, and nothing was asked of the dock) and
 * {@code settled} (#213): false when the deadline came, or the EDT was busy at it, before the state had held for
 * {@link #settleMs}; the panel was in the wanted state but may still be in TAKX's transient first attach.
 * Out of time, not in that state: {@code timeout}.</li>
 * <li>{@code dialogs} / {@code answer} (#228): list the open modal Swing dialogs (TAKX's "start these plugins?" dialog,
 * for one) and press a button of one, on the EDT; see {@link PanelTestHookDialogs}.</li>
 * </ul>
 * {@code click}, {@code text} and {@code fill} wait for the element to exist ({@code no-element} at the deadline).
 * <b>Panels</b> are named as {@link ReactivePanel} knows them: {@code plugin} is its owner and {@code panel} its
 * {@link ReactivePanel#panelName()}; {@code panel} may be left out when the plugin has exactly one.
 * <p>
 * <b>Threads and timeouts.</b> The hook has its own threads (an acceptor, one per connection, at most
 * {@link #MAX_CONNECTIONS}, a reaper, and a short-lived one per connection answered {@code busy}, at most as many
 * again); the EDT gets only {@code hide}'s and {@code show}'s short tasks (the dock call, then
 * reading the panel's state) and the dialog operations' (reading the open dialogs, pressing a button), queued with {@code invokeLater}, which never wait on anything. Page work runs on the JavaFX thread through
 * {@link Platform#runLater}, one short task at a time (a promise or a condition is polled, never waited for on the
 * JavaFX thread). Every request has a deadline, {@code timeoutMs} (default {@value #DEFAULT_TIMEOUT_MS}, at most
 * {@value #MAX_TIMEOUT_MS}): a JavaFX thread that doesn't run the task by then is answered {@code fx-thread-timeout},
 * an EDT that doesn't run a {@code hide} or {@code show} task {@code edt-timeout}, a condition or promise that
 * isn't met by then {@code timeout}, so a hung page fails a test instead of hanging it.
 * A connection is closed, freeing its slot, if it doesn't send an authenticated request within
 * {@link #authTimeoutMs} (10 s), sits idle longer than {@link #idleTimeoutMs} (60 s) between requests, or doesn't read
 * an answer within {@link #writeTimeoutMs} (30 s). A request line over {@link #MAX_LINE} is answered {@code too-large}.
 */
final class PanelTestHook implements AutoCloseable
{
    static final int VERSION = 1;
    static final String SOCKET = "hook.sock";
    static final String STATE = "hook.json";
    /**
     * A lock file next to the socket (#306 review): the hook holds an exclusive lock on it for its whole life, so a
     * second hook for the same directory (another runtime copy for the same plugin id, in this JVM or another) is
     * refused before it looks at, removes or binds anything. The OS releases it if the process dies.
     */
    static final String LOCK = "hook.lock";
    /** The subdirectory of the session's hook directory that holds one directory per plugin's hook (#306). */
    static final String PLUGINS = "plugins";
    /** The longest Unix socket path: Linux's {@code sun_path} is 108 bytes with its terminating NUL. */
    static final int MAX_SOCKET_PATH = 107;
    /** The name prefix of a short directory made for the socket when {@code <dir>/hook.sock} is too long (#172). */
    static final String SHORT_DIR_PREFIX = "takx-hook-";
    static final long DEFAULT_TIMEOUT_MS = 30_000;
    static final long MAX_TIMEOUT_MS = 120_000;
    static final int MAX_CONNECTIONS = 8;
    /** Longest request line accepted (a long script fits). */
    static final int MAX_LINE = 4 * 1024 * 1024;
    private static final long POLL_MS = 25;
    /**
     * How long a panel must stay hidden or shown, with no further pause or resume, before {@code hide} or {@code show}
     * answers. TAKX's {@code showComponent} attaches a collapsed panel twice, a transient window and then the main
     * frame (#207), and the first resume alone would answer between the two. In TAKX the transient attach lasted 12 ms
     * on a {@code show} and 400 ms at a loaded TAKX's startup, hence the margin. Not final: tests change it.
     */
    static volatile long settleMs = 750;
    /**
     * How long a connection may take to send its first (authenticated) request, how long it may then sit idle between
     * requests, and how long writing one answer may take (a client that stops reading). Past it the connection is
     * closed and its slot freed, so a hung or leaking client can't hold the {@link #MAX_CONNECTIONS} slots. Running a
     * request is bounded by its own {@code timeoutMs}. Not final: tests shorten them.
     */
    static volatile long authTimeoutMs = 10_000;
    static volatile long idleTimeoutMs = 60_000;
    static volatile long writeTimeoutMs = 30_000;
    /**
     * How long a connection answered {@code busy} has to send its request before it is closed (#220): its request is
     * read and dropped, so a client that writes before it reads gets the answer, not a broken pipe. Not final: tests
     * shorten it.
     */
    static volatile long busyDrainMs = 2_000;
    /** Tests only: runs on the acceptor just before a busy connection is registered (to race {@link #close()}). */
    static volatile Runnable beforeBusyRegistered;
    /** How much of a request over {@link #MAX_LINE} is read and dropped so its answer can be delivered. */
    static final long MAX_DISCARD = 64L * 1024 * 1024;
    private static final Set<PosixFilePermission> DIR_MODE = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> FILE_MODE = PosixFilePermissions.fromString("rw-------");

    private static volatile PanelTestHook running;

    private final Path dir;
    private final Path socket;
    /** The short directory made for the socket (#172), removed on close; null when the socket is in {@link #dir}. */
    private final Path socketDir;
    private final Path state;
    /** The plugin this copy's hook is named for (#306); null for a hook opened directly in a directory (tests). */
    private final String plugin;
    private final SessionToken token;
    private final byte[] tokenBytes;
    private final ServerSocketChannel server;
    /** The hook's lock on {@link #LOCK}, released by {@link #close}. */
    private final FileLock lock;
    private final Semaphore slots = new Semaphore(MAX_CONNECTIONS);
    /** Connections being answered {@code busy} while their request is read and dropped (#220); past it: closed at once. */
    private final Semaphore busyAnswers = new Semaphore(MAX_CONNECTIONS);
    /** Open connections, for the reaper. */
    private final Set<Conn> conns = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong ids = new AtomicLong();
    /** Where a pending promise's outcome is kept in the page: a random, non-enumerable property of window. */
    private final String pendingKey;

    private PanelTestHook(Path dir, Path socket, Path socketDir, Path state, String plugin, SessionToken token,
            ServerSocketChannel server, FileLock lock)
    {
        this.lock = lock;
        this.dir = dir;
        this.plugin = plugin;
        this.socket = socket;
        this.socketDir = socketDir;
        this.state = state;
        this.token = token;
        this.tokenBytes = token.value().getBytes(StandardCharsets.US_ASCII);
        this.server = server;
        this.pendingKey = "__takxTestHook_" + SessionToken.random().value().substring(0, 12).replace('-', '_');
    }

    /**
     * {@link TestHookGate}: opens this copy's hook for {@code plugin} under {@code base} ({@link #openForPlugin}) on a
     * thread of its own; logs why if it can't. Returns at once.
     */
    static void startInBackground(String base, String from, String plugin)
    {
        final Thread t = new Thread(() -> {
            try
            {
                openForPlugin(Path.of(base), from, plugin);
            } catch (IOException | RuntimeException e)
            {
                ReactiveRuntime.log.warn("[takx-reactive] panel test hook of {} not opened ({}={}): {}", plugin, from,
                        base, e.getMessage());
            }
        }, "takx-reactive-test-hook-start");
        t.setDaemon(true);
        t.start();
    }

    /** The hook of this runtime copy, or null. */
    static PanelTestHook running()
    {
        return running;
    }

    /**
     * Opens this copy's hook for {@code plugin} in {@code <base>/plugins/<plugin>/} (#306): checks or creates
     * {@code base}, {@code base/plugins} and the plugin's directory (each private, as {@link #checkPrivateDir} says),
     * then opens the hook there as {@link #open(Path, String)} does. One per runtime copy.
     */
    static synchronized PanelTestHook openForPlugin(Path base, String from, String plugin) throws IOException
    {
        return openForPlugin(base, from, plugin, shortBases());
    }

    /** @param bases where a short directory for the socket may go if {@code hook.sock} is too long (tests) */
    static synchronized PanelTestHook openForPlugin(Path base, String from, String plugin, List<Path> bases)
            throws IOException
    {
        if (running != null) throw new IOException("the panel test hook is already open in " + running.dir);
        if (plugin == null || !RuntimeData.validId(plugin))
        {
            throw new IOException("not a plugin id for the panel test hook's directory: " + plugin);
        }
        requirePosix();
        final Path b = base.toAbsolutePath().normalize();
        privateDir(b, -1);
        final int me = processUid(b);
        checkPrivateDir(b, me);
        final Path plugins = b.resolve(PLUGINS);
        privateDir(plugins, me);
        return open(plugins.resolve(plugin), from, plugin, bases);
    }

    /**
     * Opens the hook in {@code dir} itself: checks or creates the directory, binds the socket, writes {@code hook.json}
     * and starts accepting. One per runtime copy. ({@link #openForPlugin} is how the runtime opens it; tests use this.)
     */
    static synchronized PanelTestHook open(Path dir, String from) throws IOException
    {
        return open(dir, from, null, shortBases());
    }

    /** @param bases where a short directory for the socket may go if {@code <dir>/hook.sock} is too long (tests) */
    static synchronized PanelTestHook open(Path dir, String from, List<Path> bases) throws IOException
    {
        return open(dir, from, null, bases);
    }

    private static void requirePosix() throws IOException
    {
        if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix"))
        {
            throw new IOException("the panel test hook needs a file system with POSIX permissions (Linux)");
        }
    }

    /**
     * Creates {@code d} (mode 700) if it doesn't exist, then checks it is private ({@link #checkPrivateDir}). Another
     * runtime copy may create it at the same moment (#306): that is fine, it is checked all the same.
     *
     * @param me the uid it must have, or -1 for this process's
     */
    private static void privateDir(Path d, int me) throws IOException
    {
        if (Files.notExists(d, LinkOption.NOFOLLOW_LINKS))
        {
            try
            {
                Files.createDirectory(d, PosixFilePermissions.asFileAttribute(DIR_MODE));
                Files.setPosixFilePermissions(d, DIR_MODE); // the umask may have taken bits away; never adds any
            } catch (FileAlreadyExistsException raced)
            {
                // another copy made it first; checked below like any existing directory
            }
        }
        if (me >= 0) checkPrivateDir(d, me);
    }

    /** A live hook already listens on the socket in the directory (#306): refused, and its files are left alone. */
    static final class SocketInUse extends IOException
    {
        SocketInUse(String message)
        {
            super(message);
        }
    }

    /** True if something accepts a connection on the Unix socket {@code sock} now. */
    static boolean answers(Path sock)
    {
        try (SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX))
        {
            ch.connect(UnixDomainSocketAddress.of(sock));
            return true;
        } catch (IOException | RuntimeException e)
        {
            return false;
        }
    }

    private static PanelTestHook open(Path dir, String from, String plugin, List<Path> bases) throws IOException
    {
        if (running != null) throw new IOException("the panel test hook is already open in " + running.dir);
        requirePosix();
        final Path d = dir.toAbsolutePath().normalize();
        privateDir(d, -1);
        final int me = processUid(d);
        checkPrivateDir(d, me);
        // One hook per directory, decided by the lock before anything in it is looked at (#306 review): a copy that
        // doesn't get it never removes, binds or writes anything, so it can't take a live hook's socket or hook.json.
        final FileLock lock = lockDir(d);
        boolean done = false;
        try
        {
            final PanelTestHook hook = openLocked(d, me, from, plugin, bases, lock);
            done = true;
            return hook;
        } finally
        {
            if (!done) release(lock);
        }
    }

    /**
     * Channels to {@link #LOCK} files that another runtime copy in this JVM had locked when this copy asked (#346):
     * never closed, since closing one would release that copy's lock. One per refused copy at most, as
     * {@link TestHookGate} starts a copy's hook once; they live as long as this copy's classes.
     */
    private static final List<FileChannel> REFUSED = Collections.synchronizedList(new ArrayList<>());

    /**
     * The exclusive lock on {@code <d>/hook.lock}, or {@link SocketInUse} if another hook (in this JVM or another)
     * holds it.
     */
    static FileLock lockDir(Path d) throws IOException
    {
        final Path lf = d.resolve(LOCK);
        final FileChannel ch = FileChannel.open(lf, Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS), PosixFilePermissions.asFileAttribute(FILE_MODE));
        FileLock l = null;
        boolean inThisJvm = false;
        try
        {
            l = ch.tryLock();
        } catch (OverlappingFileLockException held)
        {
            // Another runtime copy in this JVM holds it. Its lock is a POSIX record lock, which belongs to the
            // process: closing any of the process's descriptors for the file releases it (#346), and a second
            // process could then take the lock and the live hook's socket. So this channel stays open.
            inThisJvm = true;
            REFUSED.add(ch);
        } finally
        {
            // Not locked and not held in this JVM (another process holds it, or tryLock failed): this process holds
            // no lock on the file, so closing releases nothing.
            if (l == null && !inThisJvm) ch.close();
        }
        if (l == null)
        {
            throw new SocketInUse("another panel test hook holds " + lf + " (another runtime copy for the same "
                    + "plugin id?); its socket and hook.json are left alone");
        }
        return l;
    }

    private static void release(FileLock lock)
    {
        try
        {
            lock.channel().close(); // releases the lock
        } catch (IOException ignored)
        {
            // closed anyway
        }
    }

    /** {@link #open(Path, String, String, List)} once the directory's lock is held. */
    private static PanelTestHook openLocked(Path d, int me, String from, String plugin, List<Path> bases, FileLock lock)
            throws IOException
    {
        // From here on the directory is known to be private: a failure is recorded in hook.json for the client (#172).
        final Path inDir = d.resolve(SOCKET);
        Path sockDir = null;
        final Path sock;
        try
        {
            if (Files.exists(inDir, LinkOption.NOFOLLOW_LINKS))
            {
                // A TAKX that ran earlier in the same session (--runs 2) left it. Only ever a socket is removed, and
                // only one nothing listens on any more: never another live hook's (#306, #300).
                final PosixFileAttributes a = Files.readAttributes(inDir, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!a.isOther()) throw new IOException(inDir + " exists and is not a socket");
                if (answers(inDir))
                {
                    throw new SocketInUse("a panel test hook already listens on " + inDir + " (another runtime copy "
                            + "for the same plugin id?); it is left alone");
                }
                Files.delete(inDir);
            }
            if (fits(inDir)) sock = inDir;
            else
            {
                sockDir = shortSocketDir(bases, me, inDir);
                sock = sockDir.resolve(SOCKET);
            }
        } catch (SocketInUse e)
        {
            throw e; // hook.json is the live hook's: not overwritten
        } catch (IOException | RuntimeException e)
        {
            writeFailure(d, e.getMessage());
            throw e;
        }
        final ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        final PanelTestHook hook;
        boolean bound = false;
        try
        {
            server.bind(UnixDomainSocketAddress.of(sock));
            bound = true;
            Files.setPosixFilePermissions(sock, FILE_MODE);
            hook = new PanelTestHook(d, sock, sockDir, d.resolve(STATE), plugin, SessionToken.random(), server, lock);
            hook.writeState();
        } catch (IOException | RuntimeException e)
        {
            server.close();
            if (!bound)
            {
                // Not this hook's socket (#306 review): something else bound it after the check. Neither it nor
                // hook.json is touched.
                if (sockDir != null) Files.deleteIfExists(sockDir); // ours, and still empty
                throw new SocketInUse("could not bind " + sock + ": " + e.getMessage() + "; left alone");
            }
            Files.deleteIfExists(sock); // the socket this hook bound
            if (sockDir != null) Files.deleteIfExists(sockDir);
            writeFailure(d, e.getMessage());
            throw e;
        }
        running = hook;
        final Thread acceptor = new Thread(hook::acceptLoop, "takx-reactive-test-hook");
        acceptor.setDaemon(true);
        acceptor.start();
        final Thread reaper = new Thread(hook::reapLoop, "takx-reactive-test-hook-reaper");
        reaper.setDaemon(true);
        reaper.start();
        Runtime.getRuntime().addShutdownHook(new Thread(hook::close, "takx-reactive-test-hook-close"));
        ReactiveRuntime.log.warn("[takx-reactive] DEV BUILD: panel test hook{} listening on {} ({}; #150); token in {}",
                plugin == null ? "" : " of " + plugin, sock, from, hook.state);
        return hook;
    }

    /**
     * {@code dir} is a real directory (not a symlink) of the current user, with no group or other permissions. The
     * owner is compared by numeric uid, not by name ({@code user.name} can be overridden with {@code -Duser.name}).
     */
    static void checkPrivateDir(Path d) throws IOException
    {
        checkPrivateDir(d, -1);
    }

    /** @param myUid the uid the directory must have, or -1 for this process's (tests pass another one) */
    static void checkPrivateDir(Path d, int myUid) throws IOException
    {
        final PosixFileAttributes a = Files.readAttributes(d, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!a.isDirectory()) throw new IOException(d + " is not a directory (symlinks are refused)");
        final int owner = (Integer) Files.getAttribute(d, "unix:uid", LinkOption.NOFOLLOW_LINKS);
        final int me = myUid >= 0 ? myUid : processUid(d);
        if (owner != me) throw new IOException(d + " belongs to uid " + owner + ", not to this process's uid " + me);
        final Set<PosixFilePermission> open = EnumSet.noneOf(PosixFilePermission.class);
        for (PosixFilePermission p : a.permissions())
        {
            if (!p.name().startsWith("OWNER_")) open.add(p);
        }
        if (!open.isEmpty())
        {
            throw new IOException(d + " is open to others (" + PosixFilePermissions.toString(a.permissions())
                    + "); it must be mode 700");
        }
    }

    /** {@code sock} fits in a Unix socket address ({@value #MAX_SOCKET_PATH} bytes, as the kernel counts them). */
    static boolean fits(Path sock)
    {
        return sock.toString().getBytes(StandardCharsets.UTF_8).length <= MAX_SOCKET_PATH;
    }

    /** Where a short directory for the socket may go: {@code $XDG_RUNTIME_DIR} (if set and absolute), then /tmp. */
    static List<Path> shortBases()
    {
        final List<Path> bases = new ArrayList<>();
        final String xdg = System.getenv("XDG_RUNTIME_DIR");
        if (xdg != null && !xdg.isEmpty() && Path.of(xdg).isAbsolute()) bases.add(Path.of(xdg));
        bases.add(Path.of("/tmp"));
        return bases;
    }

    /**
     * #172: a new private directory (mode 700, uid {@code me}, not a symlink, checked as the hook's directory is) for
     * the socket, under the first of {@code bases} that is safe and gives a path that fits. A base is safe if it is a
     * real directory that is {@code me}'s and no one else can write to, or a sticky one (/tmp), where no one else can
     * rename or remove what this process makes. Throws, naming each base and why, if none will do.
     */
    static Path shortSocketDir(List<Path> bases, int me, Path tooLong) throws IOException
    {
        final List<String> why = new ArrayList<>();
        for (Path b : bases)
        {
            try
            {
                final Path base = b.toAbsolutePath().normalize();
                checkBase(base, me);
                // createTempDirectory's name is the prefix and at most 20 digits.
                if (!fits(base.resolve(SHORT_DIR_PREFIX + "0".repeat(20)).resolve(SOCKET)))
                {
                    throw new IOException("too long a path");
                }
                final Path sd = Files.createTempDirectory(base, SHORT_DIR_PREFIX, PosixFilePermissions.asFileAttribute(DIR_MODE));
                try
                {
                    Files.setPosixFilePermissions(sd, DIR_MODE);
                    checkPrivateDir(sd, me);
                    if (!fits(sd.resolve(SOCKET))) throw new IOException("too long a path");
                } catch (IOException | RuntimeException e)
                {
                    Files.deleteIfExists(sd);
                    throw e;
                }
                return sd;
            } catch (IOException | RuntimeException e)
            {
                why.add(b + ": " + e.getMessage());
            }
        }
        throw new IOException(tooLong + " is " + tooLong.toString().getBytes(StandardCharsets.UTF_8).length
                + " bytes, over a Unix socket's " + MAX_SOCKET_PATH + ", and no short directory could be made for it ("
                + String.join("; ", why) + "); use a shorter hook directory (#172)");
    }

    /** A base for {@link #shortSocketDir}: a real directory, {@code me}'s and closed to others' writes, or sticky. */
    static void checkBase(Path base, int me) throws IOException
    {
        final PosixFileAttributes a = Files.readAttributes(base, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!a.isDirectory()) throw new IOException("not a directory (symlinks are refused)");
        final int mode = (Integer) Files.getAttribute(base, "unix:mode", LinkOption.NOFOLLOW_LINKS);
        final int owner = (Integer) Files.getAttribute(base, "unix:uid", LinkOption.NOFOLLOW_LINKS);
        final boolean sticky = (mode & 01000) != 0;
        final boolean othersWrite = (mode & 0022) != 0;
        if (!sticky && (owner != me || othersWrite))
        {
            throw new IOException("others can write to it and it is not sticky (uid " + owner + ", mode "
                    + Integer.toOctalString(mode & 07777) + ")");
        }
    }

    /**
     * Records in {@code hook.json} why the hook did not open (#172), so a client says so at once. Only called once
     * {@code dir} is known to be private; best effort (the log has the reason too).
     */
    private static void writeFailure(Path dir, String error)
    {
        try
        {
            writeStateFile(dir, Json.obj().number("version", VERSION, 0)
                    .number("pid", ProcessHandle.current().pid(), 0)
                    .string("runtime", ReactiveRuntime.version())
                    .string("build", ReactiveRuntime.isReleaseBuild() ? "release" : "dev")
                    .string("error", String.valueOf(error))
                    .string("startedAt", Instant.now().toString())
                    .text() + "\n");
        } catch (IOException | RuntimeException ignored)
        {
            // the log has it
        }
    }

    /**
     * This process's effective uid, as the file system sees it: the owner of a file it creates. Java has no API for the
     * uid; a probe file in {@code d} (deleted at once) gives it on any POSIX system. A directory the process can't
     * create a file in can't hold its socket either, so failing here refuses it.
     */
    static int processUid(Path d) throws IOException
    {
        final Path probe = Files.createTempFile(d, ".uid-probe-", "", PosixFilePermissions.asFileAttribute(FILE_MODE));
        try
        {
            return (Integer) Files.getAttribute(probe, "unix:uid", LinkOption.NOFOLLOW_LINKS);
        } finally
        {
            Files.deleteIfExists(probe);
        }
    }

    private void writeState() throws IOException
    {
        final String json = Json.obj().number("version", VERSION, 0)
                .number("pid", ProcessHandle.current().pid(), 0)
                .string("runtime", ReactiveRuntime.version())
                .string("build", ReactiveRuntime.isReleaseBuild() ? "release" : "dev")
                .optionalString("plugin", plugin)
                .string("socket", socket.toString())
                .string("token", token.value())
                .string("startedAt", Instant.now().toString())
                .text() + "\n";
        writeStateFile(dir, json);
    }

    /** {@code hook.json} in {@code dir}, 0600, written to a temporary file and renamed. */
    private static void writeStateFile(Path dir, String json) throws IOException
    {
        final Path tmp = dir.resolve(STATE + ".tmp");
        Files.deleteIfExists(tmp);
        Files.write(Files.createFile(tmp, PosixFilePermissions.asFileAttribute(FILE_MODE)),
                json.getBytes(StandardCharsets.UTF_8), StandardOpenOption.WRITE);
        Files.move(tmp, dir.resolve(STATE), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    Path socket()
    {
        return socket;
    }

    /** The short directory made for the socket (#172), or null when the socket is in the hook's directory. */
    Path socketDir()
    {
        return socketDir;
    }

    Path stateFile()
    {
        return state;
    }

    /**
     * Stops accepting, closes the connections still open, and removes the socket, its short directory if it has one
     * (#172), and {@code hook.json} (if they are still this hook's). Idempotent.
     */
    @Override
    public void close()
    {
        if (!closed.compareAndSet(false, true)) return;
        try
        {
            server.close();
        } catch (IOException ignored)
        {
            // closing
        }
        // The reaper stops with the hook: close what is still open, so no connection thread waits on a silent client.
        for (Conn c : conns)
        {
            try
            {
                c.ch.close();
            } catch (IOException ignored)
            {
                // closed anyway
            }
        }
        try
        {
            Files.deleteIfExists(socket);
            if (socketDir != null) Files.deleteIfExists(socketDir); // only ever empty: just the socket was in it
            if (Files.exists(state) && Files.readString(state).contains("\"" + token.value() + "\"")) Files.delete(state);
        } catch (IOException ignored)
        {
            // best effort; the session removes the directory anyway
        }
        release(lock); // last: until here no other hook may open in this directory
        synchronized (PanelTestHook.class)
        {
            if (running == this) running = null;
        }
    }

    private void acceptLoop()
    {
        while (!closed.get())
        {
            final SocketChannel ch;
            try
            {
                ch = server.accept();
            } catch (IOException e)
            {
                if (!closed.get()) ReactiveRuntime.log.warn("[takx-reactive] panel test hook: accept failed", e);
                return;
            }
            if (!slots.tryAcquire())
            {
                answerBusy(ch);
                continue;
            }
            final Thread t = new Thread(() -> {
                try
                {
                    serve(ch);
                } finally
                {
                    slots.release();
                }
            }, "takx-reactive-test-hook-conn");
            t.setDaemon(true);
            t.start();
        }
    }

    /**
     * Answers {@code busy} when every slot is taken. The answer is written at once; then the client's request line is
     * read and dropped before the connection is closed (#220). Closing straight after the answer made a client that
     * writes its request before reading it (the CLI, a test) fail its write with a broken pipe instead of reading
     * {@code busy}. The drain has its own short thread, bounded by {@link #busyDrainMs} through the reaper; at most
     * {@link #MAX_CONNECTIONS} run at once, and past that the answer is written and the connection closed at once.
     */
    private void answerBusy(SocketChannel ch)
    {
        final byte[] answer = (error(null, "busy", "more than " + MAX_CONNECTIONS + " connections").text() + "\n")
                .getBytes(StandardCharsets.UTF_8);
        if (!busyAnswers.tryAcquire())
        {
            try (ch; OutputStream out = Channels.newOutputStream(ch))
            {
                out.write(answer);
            } catch (IOException ignored)
            {
                // the client went away
            }
            return;
        }
        final Conn conn = new Conn(ch);
        conn.expect("to send its request after a busy answer", busyDrainMs);
        final Runnable seam = beforeBusyRegistered;
        if (seam != null) seam.run();
        conns.add(conn);
        // Like serve(): registered first, then closed checked, so either close() closes it or it is closed here; after
        // close() the reaper is gone and nothing else would end a silent client's drain (#222 review).
        if (closed.get())
        {
            conns.remove(conn);
            busyAnswers.release();
            try
            {
                ch.close();
            } catch (IOException ignored)
            {
                // closed anyway
            }
            return;
        }
        final Thread t = new Thread(() -> {
            try (ch; InputStream in = new java.io.BufferedInputStream(Channels.newInputStream(ch), 64 * 1024);
                 OutputStream out = Channels.newOutputStream(ch))
            {
                out.write(answer);
                out.flush();
                discardLine(in);
            } catch (IOException ignored)
            {
                // the client went away, or the reaper closed it at its deadline
            } finally
            {
                conns.remove(conn);
                busyAnswers.release();
            }
        }, "takx-reactive-test-hook-busy");
        t.setDaemon(true);
        t.start();
    }

    /** One connection and the time by which its current read or write must finish ({@code Long.MAX_VALUE}: none). */
    private static final class Conn
    {
        final SocketChannel ch;
        volatile long deadline = Long.MAX_VALUE;
        volatile String waitingFor = "";

        Conn(SocketChannel ch)
        {
            this.ch = ch;
        }

        void expect(String what, long ms)
        {
            waitingFor = what;
            deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
        }

        void busy()
        {
            deadline = Long.MAX_VALUE;
        }
    }

    /** Closes connections past their deadline; their thread then fails its read or write and frees the slot. */
    private void reapLoop()
    {
        while (!closed.get())
        {
            final long now = System.nanoTime();
            for (Conn c : conns)
            {
                if (c.deadline != Long.MAX_VALUE && now - c.deadline > 0)
                {
                    ReactiveRuntime.log.info("[takx-reactive] panel test hook: closing a connection that took too long "
                            + "{}", c.waitingFor);
                    c.busy();
                    try
                    {
                        c.ch.close();
                    } catch (IOException ignored)
                    {
                        // closed anyway
                    }
                }
            }
            try
            {
                Thread.sleep(50);
            } catch (InterruptedException e)
            {
                return;
            }
        }
    }

    private void serve(SocketChannel ch)
    {
        final Conn conn = new Conn(ch);
        conns.add(conn);
        try (ch; InputStream in = new java.io.BufferedInputStream(Channels.newInputStream(ch), 64 * 1024);
             OutputStream out = Channels.newOutputStream(ch))
        {
            boolean authenticated = false;
            while (!closed.get())
            {
                if (authenticated) conn.expect("to send its next request", idleTimeoutMs);
                else conn.expect("to send an authenticated request", authTimeoutMs);
                Reply r;
                try
                {
                    final String line = readLine(in);
                    if (line == null) return;
                    if (line.isBlank()) continue;
                    conn.busy();
                    r = handle(line);
                } catch (LineTooLong e)
                {
                    // Read and drop the rest of the line (still under the read deadline), so the client, which writes
                    // the whole request before it reads, gets the answer instead of a broken pipe.
                    discardLine(in);
                    r = new Reply(error(null, "too-large", e.getMessage()).text(), true);
                }
                conn.expect("to read an answer", writeTimeoutMs);
                out.write((r.json + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                if (r.close) return;
                authenticated = true; // every answer that keeps the connection open answered an authorized request
            }
        } catch (IOException e)
        {
            // the client went away, or the reaper closed a connection past its deadline
        } finally
        {
            conns.remove(conn);
        }
    }

    /** A request line longer than {@link #MAX_LINE}. */
    static final class LineTooLong extends IOException
    {
        LineTooLong()
        {
            super("a request line is at most " + MAX_LINE + " bytes");
        }
    }

    /** One line without its newline, or null at the end of the stream. Throws {@link LineTooLong} past MAX_LINE. */
    static String readLine(InputStream in) throws IOException
    {
        final ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0)
        {
            if (c == '\n') return b.toString(StandardCharsets.UTF_8);
            if (b.size() >= MAX_LINE) throw new LineTooLong();
            b.write(c);
        }
        return b.size() == 0 ? null : b.toString(StandardCharsets.UTF_8);
    }

    /** Reads up to the end of the line (or of the stream), at most {@link #MAX_DISCARD} bytes. */
    static void discardLine(InputStream in) throws IOException
    {
        int c;
        for (long n = 0; n < MAX_DISCARD && (c = in.read()) >= 0; n++)
        {
            if (c == '\n') return;
        }
    }

    record Reply(String json, boolean close)
    {
    }

    /** One request line in, one answer out. Any thread but the JavaFX thread and the EDT (it may wait for both). */
    Reply handle(String line)
    {
        final Map<String, Object> req;
        try
        {
            final Object o = Json.parse(line);
            if (!(o instanceof Map<?, ?> m)) return new Reply(error(null, "bad-request", "a request is a JSON object").text(), true);
            @SuppressWarnings("unchecked") final Map<String, Object> mm = (Map<String, Object>) m;
            req = mm;
        } catch (Json.ParseException e)
        {
            return new Reply(error(null, "bad-request", "not JSON: " + e.getMessage()).text(), true);
        }
        final Object id = req.get("id");
        final Object id1 = id instanceof String || id instanceof Double ? id : null;
        if (!authorized(req.get("token")))
        {
            ReactiveRuntime.log.warn("[takx-reactive] panel test hook: refused a request with a {} token",
                    req.get("token") == null ? "missing" : "wrong");
            return new Reply(error(id1, "unauthorized", "missing or wrong token").text(), true);
        }
        final long t0 = System.nanoTime();
        final String op = req.get("op") instanceof String s ? s : "";
        Json.Obj answer;
        try
        {
            final long timeout = timeoutOf(req.get("timeoutMs"));
            final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
            final Object value = run(op, req, timeout, deadline);
            answer = Json.obj();
            if (id1 != null) answer.value("id", id1);
            answer.bool("ok", true);
            if (value != Undefined.VALUE) answer.value("value", value);
        } catch (HookError e)
        {
            answer = error(id1, e.code, e.getMessage());
        } catch (RuntimeException e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] panel test hook: {} failed", op, e);
            answer = error(id1, "internal", String.valueOf(e));
        }
        if (!"ping".equals(op))
        {
            ReactiveRuntime.log.info("[takx-reactive] panel test hook: {} {}{} -> {} ({} ms)", op,
                    req.get("plugin") instanceof String p ? p : "",
                    req.get("panel") instanceof String n ? "/" + n : "",
                    Boolean.TRUE.equals(answer.fields().get("ok")) ? "ok" : answer.fields().get("error"),
                    (System.nanoTime() - t0) / 1_000_000);
        }
        return new Reply(answer.text(), false);
    }

    private boolean authorized(Object given)
    {
        if (!(given instanceof String s)) return false;
        return MessageDigest.isEqual(s.getBytes(StandardCharsets.UTF_8), tokenBytes);
    }

    static long timeoutOf(Object v) throws HookError
    {
        if (v == null) return DEFAULT_TIMEOUT_MS;
        if (!(v instanceof Double d) || d.isNaN() || d < 1 || d != Math.floor(d))
        {
            throw new HookError("bad-request", "timeoutMs must be a whole number of milliseconds, at least 1");
        }
        return (long) Math.min(d, MAX_TIMEOUT_MS);
    }

    static Json.Obj error(Object id, String code, String message)
    {
        final Json.Obj o = Json.obj();
        if (id != null) o.value("id", id);
        return o.bool("ok", false).string("error", code).string("message", SessionToken.redact(message));
    }

    /** An operation's expected failure: answered as {@code {ok: false, error: code, message}}. */
    static final class HookError extends Exception
    {
        final String code;

        HookError(String code, String message)
        {
            super(message, null, false, false);
            this.code = code;
        }
    }

    /** No {@code value} in the answer (JavaScript's {@code undefined}, or an operation with nothing to return). */
    enum Undefined
    {
        VALUE
    }

    // --- operations

    private Object run(String op, Map<String, Object> req, long timeout, long deadline) throws HookError
    {
        return switch (op)
        {
            case "ping" -> Json.obj().number("version", VERSION, 0).string("runtime", ReactiveRuntime.version())
                    .string("build", "dev").number("pid", ProcessHandle.current().pid(), 0)
                    .optionalString("plugin", plugin)
                    .number("panels", PanelRegistry.snapshot().size(), 0).value("plugins", plugins()).fields();
            case "panels" -> panels();
            case "wait" -> waitFor(req, timeout, deadline);
            case "eval" -> eval(ready(req), string(req, "script"), timeout, deadline);
            case "click" -> element(req, "click", null, timeout, deadline);
            case "text" -> element(req, "text", null, timeout, deadline);
            case "fill" -> element(req, "fill", string(req, "value"), timeout, deadline);
            case "screenshot" -> screenshot(ready(req), timeout, deadline);
            case "hide" -> dock(req, false, timeout, deadline);
            case "show" -> dock(req, true, timeout, deadline);
            case "dialogs" -> PanelTestHookDialogs.list(req, timeout, deadline);
            case "answer" -> PanelTestHookDialogs.answer(req, timeout, deadline);
            default -> throw new HookError("bad-request", "unknown op '" + op + "' (ping, panels, wait, eval, click, "
                    + "text, fill, screenshot, hide, show, dialogs, answer)");
        };
    }

    private static String string(Map<String, Object> req, String key) throws HookError
    {
        if (req.get(key) instanceof String s) return s;
        throw new HookError("bad-request", key + " (a string) is required");
    }

    static List<Object> panels()
    {
        final List<Object> out = new ArrayList<>();
        for (ReactivePanel p : PanelRegistry.snapshot()) out.add(describe(p));
        return out;
    }

    private static Map<String, Object> describe(ReactivePanel p)
    {
        final String loc = p.bridgeLocation();
        return Json.obj().string("plugin", p.owner()).string("panel", p.panelName()).bool("loaded", loc != null)
                .nullableString("location", SessionToken.redact(loc)).string("origin", p.origin())
                .bool("paused", p.isPaused()).number("pauses", p.pauseCount(), 0)
                .number("resumes", p.resumeCount(), 0).number("injections", p.injections(), 0)
                .value("bridges", new ArrayList<Object>(p.bridgeNames()))
                .bool("compatible", p.compatibility().compatible())
                .number("zoom", p.uiZoom(), 1) // #155: screenshot px = CSS px x zoom
                // #353: ReactiveDocking's startup guard may still re-dock it, which brings it to the front of its side.
                .bool("dockGuarded", DockGuard.guarding(p)).fields();
    }

    /** The panel a request names, or null if it doesn't exist (yet). Throws for an ambiguous or invalid name. */
    /** The plugins this copy's live panels belong to, sorted (#306: the CLI routes by them). */
    static List<Object> plugins()
    {
        return new ArrayList<>(new java.util.TreeSet<>(PanelRegistry.snapshot().stream().map(ReactivePanel::owner).toList()));
    }

    static ReactivePanel find(Map<String, Object> req) throws HookError
    {
        final String plugin = string(req, "plugin");
        final Object panelName = req.get("panel");
        if (panelName != null && !(panelName instanceof String)) throw new HookError("bad-request", "panel must be a string");
        final List<ReactivePanel> matches = new ArrayList<>();
        for (ReactivePanel p : PanelRegistry.snapshot())
        {
            if (p.owner().equals(plugin) && (panelName == null || p.panelName().equals(panelName))) matches.add(p);
        }
        if (matches.size() > 1)
        {
            final List<String> names = new ArrayList<>();
            for (ReactivePanel p : matches) names.add(p.panelName());
            throw new HookError("ambiguous-panel", plugin + " has " + matches.size() + " panels " + names
                    + "; name one with \"panel\"");
        }
        return matches.isEmpty() ? null : matches.get(0);
    }

    private static String label(Map<String, Object> req)
    {
        return req.get("plugin") + (req.get("panel") instanceof String n ? "/" + n : "");
    }

    /** The named panel, which must exist. */
    private static ReactivePanel existing(Map<String, Object> req) throws HookError
    {
        final ReactivePanel p = find(req);
        if (p == null)
        {
            final List<String> known = new ArrayList<>();
            for (ReactivePanel q : PanelRegistry.snapshot()) known.add(q.owner() + "/" + q.panelName());
            throw new HookError("no-panel", "no live panel " + label(req) + "; panels: " + known);
        }
        return p;
    }

    /** The named panel, which must exist and have a WebView. */
    private static ReactivePanel ready(Map<String, Object> req) throws HookError
    {
        final ReactivePanel p = existing(req);
        if (PanelFx.webView(p) == null) throw new HookError("not-loaded", label(req) + " has no WebView yet; use wait first");
        return p;
    }

    private Object waitFor(Map<String, Object> req, long timeout, long deadline) throws HookError
    {
        final Object selector = req.get("selector");
        final Object until = req.get("until");
        if (selector != null && !(selector instanceof String)) throw new HookError("bad-request", "selector must be a string");
        if (until != null && !(until instanceof String)) throw new HookError("bad-request", "until must be a string");
        if (selector != null && until != null) throw new HookError("bad-request", "give selector or until, not both");
        final String condition = selector != null
                ? "return document.querySelector(" + Js.string((String) selector) + ") !== null;"
                : (String) until;
        String waitingFor = "the panel " + label(req);
        String last = null;
        int polled = 0;
        while (true)
        {
            final ReactivePanel p = find(req);
            if (p != null && !p.isDestroyed() && PanelFx.webView(p) != null && p.bridgeLocation() != null)
            {
                if (condition == null) return describe(p);
                waitingFor = selector != null ? "an element matching " + selector : "the condition to be truthy";
                try
                {
                    final Object v = eval(p, condition, timeout, deadline);
                    if (truthy(v)) return selector != null ? Undefined.VALUE : v;
                    last = null;
                } catch (HookError e)
                {
                    // Out of time in a poll: a timeout if the condition was already being polled, else the thread's.
                    if ("fx-thread-timeout".equals(e.code) && (polled == 0 || remainingMs(deadline) > 0)) throw e;
                    if (!"fx-thread-timeout".equals(e.code)) last = e.code + ": " + e.getMessage(); // reloading?
                }
                polled++;
            } else if (p != null)
            {
                waitingFor = "the page of " + label(req) + " to load";
            }
            if (remainingMs(deadline) <= 0)
            {
                throw new HookError("timeout", "waited " + timeout + " ms for " + waitingFor
                        + (last != null ? " (last: " + last + ")" : ""));
            }
            sleep(Math.min(50, Math.max(1, remainingMs(deadline))));
        }
    }

    static boolean truthy(Object v)
    {
        if (v == null || v == Undefined.VALUE) return false;
        if (v instanceof Boolean b) return b;
        if (v instanceof Double d) return d != 0 && !d.isNaN();
        if (v instanceof String s) return !s.isEmpty();
        return true;
    }

    /** The script for {@code click}, {@code text} and {@code fill}: a function body that throws a tagged error. */
    static String elementScript(String what, String selector, String value)
    {
        final String find = "var el = document.querySelector(" + Js.string(selector) + ");\n"
                + "if (!el) throw {hook: 'no-element', message: 'no element matches ' + " + Js.string(selector) + "};\n";
        return switch (what)
        {
            case "click" -> find
                    + "if (el.disabled) throw {hook: 'element-disabled', message: " + Js.string(selector + " is disabled") + "};\n"
                    + "if (el.scrollIntoView) el.scrollIntoView({block: 'center', inline: 'center'});\n"
                    + "el.click();\nreturn true;";
            case "text" -> find + "return el.innerText !== undefined ? el.innerText : el.textContent;";
            case "fill" -> find
                    + "var proto = el instanceof HTMLTextAreaElement ? HTMLTextAreaElement.prototype\n"
                    + "  : el instanceof HTMLSelectElement ? HTMLSelectElement.prototype\n"
                    + "  : el instanceof HTMLInputElement ? HTMLInputElement.prototype : null;\n"
                    + "if (!proto) throw {hook: 'not-an-input', message: " + Js.string(selector + " is not an input, textarea or select") + "};\n"
                    + "if (el.disabled || el.readOnly) throw {hook: 'element-disabled', message: " + Js.string(selector + " is disabled or read-only") + "};\n"
                    + "if (el.focus) el.focus();\n"
                    + "Object.getOwnPropertyDescriptor(proto, 'value').set.call(el, " + Js.string(value) + ");\n"
                    + "el.dispatchEvent(new Event('input', {bubbles: true}));\n"
                    + "el.dispatchEvent(new Event('change', {bubbles: true}));\n"
                    + "return el.value;";
            default -> throw new IllegalArgumentException(what);
        };
    }

    private Object element(Map<String, Object> req, String what, String value, long timeout, long deadline)
            throws HookError
    {
        final String script = elementScript(what, string(req, "selector"), value);
        HookError missing = null;
        while (true)
        {
            try
            {
                return eval(ready(req), script, timeout, deadline);
            } catch (HookError e)
            {
                // A poll that runs out of time after the element was seen missing: the element is what's missing.
                if ("fx-thread-timeout".equals(e.code) && missing != null) throw missing;
                // Waits for the element, as a person waits for it to appear; anything else fails at once.
                if (!"no-element".equals(e.code) || remainingMs(deadline) <= POLL_MS) throw e;
                missing = e;
            }
            sleep(50);
        }
    }

    /** {@code body} wrapped so that it runs as a function and its outcome comes back as one JSON string. */
    String wrap(String body, long id)
    {
        final String key = Js.string(pendingKey);
        return "(function () {\n"
                + "var enc = function (v) {\n"
                + "  if (v === undefined) return '{\"ok\":true}';\n"
                + "  try { var s = JSON.stringify(v); } catch (e) {\n"
                + "    return JSON.stringify({ok: false, error: 'not-json', message: String(e && e.message || e)}); }\n"
                + "  return s === undefined ? '{\"ok\":true}' : '{\"ok\":true,\"value\":' + s + '}';\n"
                + "};\n"
                + "var fail = function (e) {\n"
                + "  if (e && typeof e === 'object' && typeof e.hook === 'string')\n"
                + "    return JSON.stringify({ok: false, error: e.hook, message: String(e.message)});\n"
                + "  var m = e && e.message !== undefined ? e.message : e;\n"
                + "  return JSON.stringify({ok: false, error: 'js-error', message: (e && e.name ? e.name + ': ' : '') + String(m)});\n"
                + "};\n"
                + "try {\n"
                + "  var v = (function () {\n" + body + "\n  })();\n"
                + "  if (v && typeof v.then === 'function') {\n"
                + "    if (!Object.prototype.hasOwnProperty.call(window, " + key + "))\n"
                + "      Object.defineProperty(window, " + key + ", {value: {}, enumerable: false});\n"
                + "    var store = window[" + key + "];\n"
                + "    store['" + id + "'] = null;\n"
                + "    v.then(function (r) { store['" + id + "'] = enc(r); }, function (e) { store['" + id + "'] = fail(e); });\n"
                + "    return '{\"pending\":true}';\n"
                + "  }\n"
                + "  return enc(v);\n"
                + "} catch (e) { return fail(e); }\n"
                + "})()";
    }

    private String pollScript(long id)
    {
        final String key = Js.string(pendingKey);
        return "(function () { var s = window[" + key + "];\n"
                + "if (!s || !Object.prototype.hasOwnProperty.call(s, '" + id + "'))\n"
                + "  return '{\"ok\":false,\"error\":\"page-changed\",\"message\":\"the page was reloaded or left before the promise settled\"}';\n"
                + "var r = s['" + id + "']; if (r === null) return null; delete s['" + id + "']; return r; })()";
    }

    /** Runs {@code body} in the panel's page and returns its value (JSON-decoded), awaiting a promise. */
    Object eval(ReactivePanel p, String body, long timeout, long deadline) throws HookError
    {
        final long id = ids.incrementAndGet();
        final String script = wrap(body, id);
        String raw = onFx(() -> execute(p, script), timeout, deadline);
        Map<String, Object> r = decode(raw);
        if (Boolean.TRUE.equals(r.get("pending")))
        {
            final String poll = pollScript(id);
            while (true)
            {
                if (remainingMs(deadline) <= 0)
                {
                    Platform.runLater(() -> {
                        final WebView v = PanelFx.webView(p);
                        if (v != null) try
                        {
                            v.getEngine().executeScript("(function () { var s = window[" + Js.string(pendingKey)
                                    + "]; if (s) delete s['" + id + "']; })()");
                        } catch (RuntimeException ignored)
                        {
                            // the page is gone
                        }
                    });
                    throw new HookError("timeout", "the script's promise did not settle within " + timeout + " ms");
                }
                sleep(POLL_MS);
                try
                {
                    raw = onFx(() -> execute(p, poll), timeout, deadline);
                } catch (HookError e)
                {
                    if (!"fx-thread-timeout".equals(e.code) || remainingMs(deadline) > 0) throw e;
                    raw = null; // out of time while polling: answered as the promise's timeout above
                }
                if (raw != null)
                {
                    r = decode(raw);
                    break;
                }
            }
        }
        if (!Boolean.TRUE.equals(r.get("ok")))
        {
            throw new HookError(r.get("error") instanceof String c ? c : "js-error", String.valueOf(r.get("message")));
        }
        return r.containsKey("value") ? r.get("value") : Undefined.VALUE;
    }

    /** JavaFX thread. */
    private static String execute(ReactivePanel p, String script) throws HookError
    {
        final WebView v = PanelFx.webView(p);
        if (v == null || p.isDestroyed()) throw new HookError("no-panel", p.owner() + "/" + p.panelName() + " was destroyed");
        final Object o;
        try
        {
            o = v.getEngine().executeScript(script);
        } catch (RuntimeException e) // netscape.javascript.JSException: a syntax error in the script
        {
            throw new HookError("js-error", String.valueOf(e.getMessage()));
        }
        return o instanceof String s ? s : null;
    }

    private static Map<String, Object> decode(String raw) throws HookError
    {
        if (raw == null) throw new HookError("internal", "the page returned nothing (no document loaded?)");
        try
        {
            if (Json.parse(raw) instanceof Map<?, ?> m)
            {
                @SuppressWarnings("unchecked") final Map<String, Object> mm = (Map<String, Object>) m;
                return mm;
            }
        } catch (Json.ParseException e)
        {
            // below
        }
        throw new HookError("internal", "the page returned something that isn't the hook's JSON");
    }

    private Object screenshot(ReactivePanel p, long timeout, long deadline) throws HookError
    {
        final WritableImage img = onFx(() -> {
            final WebView v = PanelFx.webView(p);
            if (v == null) throw new HookError("no-panel", "the panel was destroyed");
            return v.snapshot(null, null);
        }, timeout, deadline);
        final ByteArrayOutputStream png = new ByteArrayOutputStream();
        try
        {
            ImageIO.write(SwingFXUtils.fromFXImage(img, null), "png", png);
        } catch (IOException e)
        {
            throw new HookError("internal", "could not encode the screenshot: " + e.getMessage());
        }
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("width", img.getWidth());
        out.put("height", img.getHeight());
        out.put("png", Base64.getEncoder().encodeToString(png.toByteArray()));
        return out;
    }

    // --- hide and show (#205)

    /** A panel's dock state, read on the EDT. */
    record DockState(boolean showing, boolean paused, boolean hostPaused, int pauses, int resumes)
    {
        /** EDT. Throws if the panel was destroyed. */
        static DockState of(ReactivePanel p) throws HookError
        {
            if (p.isDestroyed()) throw new HookError("no-panel", p.owner() + "/" + p.panelName() + " was destroyed");
            return new DockState(p.isShowing(), p.isPaused(), p.hostWantsPaused(), p.pauseCount(), p.resumeCount());
        }

        /**
         * Shown: on screen and resumed, or still paused because its host wants it so. Hidden: off screen and paused, or
         * never shown yet (a panel that has never been shown is neither paused nor resumed).
         */
        boolean is(boolean shown)
        {
            return shown ? showing && paused == hostPaused : !showing && (paused || resumes == 0);
        }

        boolean sameCounts(DockState o)
        {
            return o != null && pauses == o.pauses && resumes == o.resumes;
        }
    }

    /**
     * {@code hide} / {@code show}: asks the panel's dock on the EDT, then reads its state on the EDT every
     * {@value #POLL_MS} ms until it {@link DockState#is is} so and has stayed so for {@link #settleMs}. The hook's
     * thread waits; the EDT never does.
     */
    private Object dock(Map<String, Object> req, boolean show, long timeout, long deadline) throws HookError
    {
        final ReactivePanel p = existing(req);
        final PanelDocks.Dock d = PanelDocks.of(p);
        if (d == null)
        {
            throw new HookError("not-docked", label(req) + " was not docked with ReactiveDocking.dock, so the hook "
                    + "doesn't know how its host collapses and shows it");
        }
        final DockState before = onEdt(() -> {
            final DockState s = DockState.of(p);
            if (!s.is(show))
            {
                if (show) d.show(p);
                else d.hide(p);
            }
            return s;
        }, timeout, deadline);
        final boolean changed = !before.is(show);
        DockState last = null;
        long since = 0;
        while (true)
        {
            final DockState s;
            try
            {
                s = onEdt(() -> DockState.of(p), timeout, deadline);
            } catch (HookError e)
            {
                // The EDT was busy at the deadline: the last state read is answered, marked unsettled (#213).
                if ("edt-timeout".equals(e.code) && last != null && last.is(show)) return docked(p, last, changed, false);
                throw e;
            }
            final long now = System.nanoTime();
            if (!s.is(show) || !s.sameCounts(last)) since = now;
            final boolean settled = s.is(show) && TimeUnit.NANOSECONDS.toMillis(now - since) >= settleMs;
            if (settled) return docked(p, s, changed, true);
            // At the deadline a panel that is already so is answered as so, with settled false (#213): it may still be
            // in TAKX's transient first attach, so a caller that needs the final state can tell.
            if (s.is(show) && remainingMs(deadline) <= POLL_MS) return docked(p, s, changed, false);
            if (remainingMs(deadline) <= 0)
            {
                throw new HookError("timeout", label(req) + " did not report " + (show ? "shown and resumed"
                        : "hidden and paused") + " within " + timeout + " ms (showing " + s.showing + ", paused "
                        + s.paused + ", pauses " + s.pauses + ", resumes " + s.resumes + ")");
            }
            last = s;
            sleep(POLL_MS);
        }
    }

    private static Map<String, Object> docked(ReactivePanel p, DockState s, boolean changed, boolean settled)
    {
        final Map<String, Object> out = new LinkedHashMap<>(describe(p));
        out.put("paused", s.paused);
        out.put("pauses", (double) s.pauses);
        out.put("resumes", (double) s.resumes);
        out.put("showing", s.showing);
        out.put("changed", changed);
        out.put("settled", settled);
        return out;
    }

    /**
     * Runs {@code task} on the EDT and waits for it until {@code deadline}: {@code edt-timeout} if it hasn't run by
     * then (and it is skipped if it runs later). Never called on the EDT or the JavaFX thread.
     */
    static <T> T onEdt(FxTask<T> task, long timeout, long deadline) throws HookError
    {
        if (SwingUtilities.isEventDispatchThread() || Platform.isFxApplicationThread())
        {
            throw new IllegalStateException("the hook never waits on the EDT from the EDT or the JavaFX thread");
        }
        final CompletableFuture<T> f = new CompletableFuture<>();
        final AtomicBoolean abandoned = new AtomicBoolean();
        SwingUtilities.invokeLater(() -> {
            if (abandoned.get()) return;
            try
            {
                f.complete(task.call());
            } catch (Throwable t)
            {
                f.completeExceptionally(t);
            }
        });
        try
        {
            return f.get(Math.max(1, remainingMs(deadline)), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e)
        {
            abandoned.set(true);
            throw new HookError("edt-timeout", "the EDT did not run the request within " + timeout
                    + " ms (blocked or busy)");
        } catch (ExecutionException e)
        {
            if (e.getCause() instanceof HookError h) throw h;
            throw new HookError("internal", String.valueOf(e.getCause()));
        } catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            throw new HookError("internal", "interrupted");
        }
    }

    // --- the JavaFX thread

    /** A task that may throw a {@link HookError}. */
    interface FxTask<T>
    {
        T call() throws HookError;
    }

    /**
     * Runs {@code task} on the JavaFX thread and waits for it until {@code deadline}. If it hasn't run by then, it is
     * answered {@code fx-thread-timeout}, and skipped if it runs later. Never called on the JavaFX thread or the EDT.
     */
    static <T> T onFx(FxTask<T> task, long timeout, long deadline) throws HookError
    {
        if (Platform.isFxApplicationThread()) throw new IllegalStateException("the hook never waits on the JavaFX thread");
        final CompletableFuture<T> f = new CompletableFuture<>();
        final AtomicBoolean abandoned = new AtomicBoolean();
        Platform.runLater(() -> {
            if (abandoned.get()) return;
            try
            {
                f.complete(task.call());
            } catch (Throwable t)
            {
                f.completeExceptionally(t);
            }
        });
        try
        {
            return f.get(Math.max(1, remainingMs(deadline)), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e)
        {
            abandoned.set(true);
            throw new HookError("fx-thread-timeout", "the JavaFX thread did not run the request within " + timeout
                    + " ms (blocked or busy)");
        } catch (ExecutionException e)
        {
            if (e.getCause() instanceof HookError h) throw h;
            throw new HookError("internal", String.valueOf(e.getCause()));
        } catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            throw new HookError("internal", "interrupted");
        }
    }

    /** {@link #onFx} for a {@link Callable}, for tests. */
    static <T> T onFx(Callable<T> c, long timeoutMs) throws HookError
    {
        return onFx(() -> {
            try
            {
                return c.call();
            } catch (HookError e)
            {
                throw e;
            } catch (Exception e)
            {
                throw new HookError("internal", String.valueOf(e));
            }
        }, timeoutMs, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs));
    }

    private static long remainingMs(long deadline)
    {
        return TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
    }

    private static void sleep(long ms) throws HookError
    {
        try
        {
            Thread.sleep(ms);
        } catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            throw new HookError("internal", "interrupted");
        }
    }
}
