package dev.atakreactive.takx.runtime;

import javafx.application.Platform;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The panel test hook (#150), dev builds only (src/devTest). Real JavaFX: a panel loads src/test/resources/hookweb,
 * a page that knows nothing about the hook, and the test drives it only through the hook's Unix socket, as a client
 * outside TAKX would. Needs a display (CI runs it under xvfb-run).
 */
class PanelTestHookFxTest
{
    private static final String OWNER = "hook-test";
    private static PanelTestHook hook;
    private static String token;
    private static Path dir;
    private static Path parent;
    private static ReactivePanel panel;
    private static ReactivePanel second;

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(60, TimeUnit.SECONDS);
    }

    @BeforeAll
    static void openTheHookAndAPanel() throws Exception
    {
        if (!POSIX) return; // each test is skipped, with the reason (onlyOnPosix)
        // A short path: a Unix socket's path is limited to ~107 bytes. The hook creates the directory itself (0700).
        parent = Files.createTempDirectory("takx-hook-test-");
        dir = parent.resolve("hook");
        hook = PanelTestHook.open(dir, "test");
        token = (String) ((Map<?, ?>) Json.parse(Files.readString(dir.resolve(PanelTestHook.STATE)))).get("token");
        panel = onEdt(() -> ReactivePanel.builder(OWNER, PanelTestHookFxTest.class).webRoot("hookweb")
                .bridge(new TestBridge()).consoleSink((o, p_, m, s, l) -> { }).build());
    }

    /** Linux and other POSIX systems only: the hook refuses a file system without POSIX permissions (Windows). */
    private static final boolean POSIX = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

    @BeforeEach
    void onlyOnPosix()
    {
        assumeTrue(POSIX, "the panel test hook is POSIX-only (a Unix socket in a mode 700 directory); not on "
                + System.getProperty("os.name"));
    }

    @AfterAll
    static void cleanup() throws Exception
    {
        onEdt(() -> {
            if (panel != null) panel.destroy();
            if (second != null) second.destroy();
            return null;
        });
        if (hook != null) hook.close();
        if (parent != null) try (Stream<Path> s = Files.walk(parent))
        {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    /** One connection, one request, one answer. */
    private static Map<String, Object> ask(String json) throws IOException
    {
        try (SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX))
        {
            ch.connect(UnixDomainSocketAddress.of(dir.resolve(PanelTestHook.SOCKET)));
            final OutputStream out = Channels.newOutputStream(ch);
            out.write((json + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            final String line = PanelTestHook.readLine(Channels.newInputStream(ch));
            @SuppressWarnings("unchecked") final Map<String, Object> m = (Map<String, Object>) Json.parse(line);
            return m;
        }
    }

    private static Map<String, Object> op(String op, String... kv) throws IOException
    {
        final Json.Obj o = Json.obj().string("token", token).string("op", op);
        for (int i = 0; i < kv.length; i += 2)
        {
            if (kv[i].equals("timeoutMs")) o.number(kv[i], Double.parseDouble(kv[i + 1]), 0);
            else o.string(kv[i], kv[i + 1]);
        }
        return ask(o.text());
    }

    private static Object ok(Map<String, Object> r)
    {
        assertEquals(Boolean.TRUE, r.get("ok"), r.toString());
        return r.get("value");
    }

    private static void fails(String code, Map<String, Object> r)
    {
        assertEquals(Boolean.FALSE, r.get("ok"), r.toString());
        assertEquals(code, r.get("error"), r.toString());
    }

    private static void loaded() throws IOException
    {
        ok(op("wait", "plugin", OWNER, "timeoutMs", "60000"));
    }

    @Test
    void theDirectorySocketAndStateFileArePrivate() throws Exception
    {
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(PanelTestHook.SOCKET))));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(PanelTestHook.STATE))));
        final Map<?, ?> state = (Map<?, ?>) Json.parse(Files.readString(dir.resolve(PanelTestHook.STATE)));
        assertEquals(dir.resolve(PanelTestHook.SOCKET).toString(), state.get("socket"));
        assertEquals((double) ProcessHandle.current().pid(), state.get("pid"));
        assertEquals("dev", state.get("build"));
        assertEquals(SessionToken.LENGTH, token.length());
        assertThrows(IOException.class, () -> PanelTestHook.open(dir, "again"), "one hook per JVM");
    }

    @Test
    void aDirectoryOthersCanReachIsRefused() throws Exception
    {
        final Path open = Files.createDirectories(parent.resolve("open"));
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertTrue(assertThrows(IOException.class, () -> PanelTestHook.checkPrivateDir(open)).getMessage().contains("mode 700"));
        final Path link = parent.resolve("link");
        Files.deleteIfExists(link);
        Files.createSymbolicLink(link, dir);
        assertTrue(assertThrows(IOException.class, () -> PanelTestHook.checkPrivateDir(link)).getMessage().contains("symlink"));
        PanelTestHook.checkPrivateDir(dir);
    }

    @Test
    void aWrongOrMissingTokenIsRefusedAndTheConnectionClosed() throws Exception
    {
        fails("unauthorized", ask(Json.obj().string("token", "x".repeat(43)).string("op", "panels").text()));
        fails("unauthorized", ask(Json.obj().string("op", "panels").text()));
        fails("unauthorized", ask(Json.obj().number("token", 1, 0).string("op", "panels").text()));
        fails("bad-request", ask("not json"));
        // After a refusal the hook closes the connection: a second request on it gets nothing.
        try (SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX))
        {
            ch.connect(UnixDomainSocketAddress.of(dir.resolve(PanelTestHook.SOCKET)));
            final OutputStream out = Channels.newOutputStream(ch);
            final InputStream in = Channels.newInputStream(ch);
            out.write("{\"token\":\"nope\",\"op\":\"ping\"}\n".getBytes(StandardCharsets.UTF_8));
            assertTrue(PanelTestHook.readLine(in).contains("unauthorized"));
            try
            {
                out.write(("{\"token\":\"" + token + "\",\"op\":\"ping\"}\n").getBytes(StandardCharsets.UTF_8));
                assertNull(PanelTestHook.readLine(in));
            } catch (IOException closed)
            {
                // closed already: also fine
            }
        }
    }

    @Test
    void severalRequestsOnOneConnectionAreAnsweredInOrderWithTheirIds() throws Exception
    {
        try (SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX))
        {
            ch.connect(UnixDomainSocketAddress.of(dir.resolve(PanelTestHook.SOCKET)));
            final OutputStream out = Channels.newOutputStream(ch);
            final InputStream in = Channels.newInputStream(ch);
            out.write(("{\"token\":\"" + token + "\",\"op\":\"ping\",\"id\":\"a\"}\n{\"token\":\"" + token
                    + "\",\"op\":\"panels\",\"id\":2}\n").getBytes(StandardCharsets.UTF_8));
            final Map<?, ?> a = (Map<?, ?>) Json.parse(PanelTestHook.readLine(in));
            final Map<?, ?> b = (Map<?, ?>) Json.parse(PanelTestHook.readLine(in));
            assertEquals("a", a.get("id"));
            assertEquals(ReactiveRuntime.version(), ((Map<?, ?>) a.get("value")).get("runtime"));
            assertEquals(2.0, b.get("id"));
            assertTrue(b.get("value") instanceof List<?>);
        }
    }

    @Test
    void panelsListsTheTestPanelByPluginAndName() throws Exception
    {
        loaded();
        @SuppressWarnings("unchecked") final List<Map<String, Object>> list = (List<Map<String, Object>>) ok(op("panels"));
        final Map<String, Object> p = list.stream().filter(m -> OWNER.equals(m.get("plugin"))).findFirst().orElseThrow();
        assertEquals("hookweb", p.get("panel"));
        assertEquals(Boolean.TRUE, p.get("loaded"));
        assertEquals(panel.origin(), p.get("origin"));
        assertEquals(panel.uiZoom(), p.get("zoom"));
        assertFalse(String.valueOf(p.get("location")).contains(panel.pageUrl()), "the asset server's token is shortened");
    }

    /** #353: panels says whether ReactiveDocking's startup guard may still re-dock a panel over another one. */
    @Test
    void panelsSaysWhetherTheDockGuardIsStillWatching() throws Exception
    {
        loaded();
        assertEquals(Boolean.FALSE, listed(OWNER).get("dockGuarded"), "never docked: no guard");
        final AtomicBoolean gone = new AtomicBoolean();
        try
        {
            // Never placed in a window: the guard stays until its first placement.
            onEdt(() -> DockGuard.watch(panel, gone::get, () -> { }, new DockGuard.Log()
            {
                @Override
                public void redocking(int n)
                {
                }

                @Override
                public void gaveUp()
                {
                }
            }));
            assertEquals(Boolean.TRUE, listed(OWNER).get("dockGuarded"), "the guard may still re-dock it");
        } finally
        {
            gone.set(true); // the guard stops at its next look at a destroyed panel
            onEdt(() -> {
                final JPanel holder = new JPanel();
                holder.add(panel);
                holder.remove(panel);
                return null;
            });
        }
        assertEquals(Boolean.FALSE, listed(OWNER).get("dockGuarded"), "the guard is gone");
    }

    private static Map<String, Object> listed(String owner) throws IOException
    {
        @SuppressWarnings("unchecked") final List<Map<String, Object>> list = (List<Map<String, Object>>) ok(op("panels"));
        return list.stream().filter(m -> owner.equals(m.get("plugin"))).findFirst().orElseThrow();
    }

    @Test
    void evalReturnsJsonValuesUndefinedAndErrors() throws Exception
    {
        loaded();
        assertEquals("hook test page", ok(op("eval", "plugin", OWNER, "script", "return document.title")));
        assertEquals(Map.of("a", 1.0, "b", List.of(true, "x")), ok(op("eval", "plugin", OWNER, "panel", "hookweb",
                "script", "return {a: 1, b: [true, 'x']}")));
        final Map<String, Object> undef = op("eval", "plugin", OWNER, "script", "var x = 1;");
        assertEquals(Boolean.TRUE, undef.get("ok"));
        assertFalse(undef.containsKey("value"));
        final Map<String, Object> err = op("eval", "plugin", OWNER, "script", "throw new TypeError('boom')");
        fails("js-error", err);
        assertEquals("TypeError: boom", err.get("message"));
        fails("js-error", op("eval", "plugin", OWNER, "script", "return (("));
        fails("not-json", op("eval", "plugin", OWNER, "script", "var o = {}; o.o = o; return o;"));
        // A promise is awaited; one that never settles is a timeout, not a hang.
        assertEquals(42.0, ok(op("eval", "plugin", OWNER, "script", "return new Promise(r => setTimeout(() => r(42), 100))")));
        fails("js-error", op("eval", "plugin", OWNER, "script", "return Promise.reject(new Error('nope'))"));
        final long t0 = System.nanoTime();
        fails("timeout", op("eval", "plugin", OWNER, "script", "return new Promise(() => {})", "timeoutMs", "500"));
        assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5));
    }

    @Test
    void waitClickTextAndFillDriveThePageLikeAPerson() throws Exception
    {
        loaded();
        ok(op("wait", "plugin", OWNER, "selector", "#late", "timeoutMs", "10000"));
        assertEquals("arrived", ok(op("text", "plugin", OWNER, "selector", "#late")));
        final double before = Double.parseDouble((String) ok(op("text", "plugin", OWNER, "selector", "#count")));
        assertEquals(Boolean.TRUE, ok(op("click", "plugin", OWNER, "selector", "#inc")));
        ok(op("click", "plugin", OWNER, "selector", "#inc"));
        assertEquals(String.valueOf((int) before + 2), ok(op("text", "plugin", OWNER, "selector", "#count")));
        fails("element-disabled", op("click", "plugin", OWNER, "selector", "#off"));
        assertEquals("hook", ok(op("fill", "plugin", OWNER, "selector", "#name", "value", "hook")));
        assertEquals("hello hook", ok(op("text", "plugin", OWNER, "selector", "#echo")), "the page's input handler ran");
        fails("not-an-input", op("fill", "plugin", OWNER, "selector", "#echo", "value", "x"));
        assertEquals(7.0, ok(op("wait", "plugin", OWNER, "until", "return 3 + 4", "timeoutMs", "5000")));
        final long t0 = System.nanoTime();
        final Map<String, Object> r = op("click", "plugin", OWNER, "selector", "#never", "timeoutMs", "400");
        fails("no-element", r);
        assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5));
        fails("timeout", op("wait", "plugin", OWNER, "until", "return false", "timeoutMs", "300"));
    }

    @Test
    void screenshotIsAPngOfThePanel() throws Exception
    {
        loaded();
        @SuppressWarnings("unchecked") final Map<String, Object> s = (Map<String, Object>) ok(op("screenshot", "plugin", OWNER));
        final byte[] png = Base64.getDecoder().decode((String) s.get("png"));
        assertArrayEquals(new byte[]{(byte) 0x89, 'P', 'N', 'G'}, java.util.Arrays.copyOf(png, 4));
        assertTrue((Double) s.get("width") > 0 && (Double) s.get("height") > 0, s.keySet().toString());
    }

    @Test
    void unknownAndAmbiguousPanelsAndBadRequestsAreNamed() throws Exception
    {
        loaded();
        fails("no-panel", op("eval", "plugin", "nobody", "script", "return 1"));
        fails("timeout", op("wait", "plugin", "nobody", "timeoutMs", "200"));
        fails("bad-request", op("eval", "plugin", OWNER));
        fails("bad-request", op("frobnicate"));
        fails("bad-request", ask(Json.obj().string("token", token).string("op", "ping").number("timeoutMs", -5, 0).text()));
        second = onEdt(() -> ReactivePanel.builder(OWNER, PanelTestHookFxTest.class).webRoot("hookweb")
                .bridge(new TestBridge()).consoleSink((o, p_, m, s, l) -> { }).build());
        fails("ambiguous-panel", op("eval", "plugin", OWNER, "script", "return 1"));
        assertEquals("hookweb-2", second.panelName());
        ok(op("wait", "plugin", OWNER, "panel", "hookweb-2", "timeoutMs", "60000"));
        assertEquals("hook test page", ok(op("eval", "plugin", OWNER, "panel", "hookweb-2", "script", "return document.title")));
        onEdt(() -> {
            second.destroy();
            return null;
        });
        second = null;
        fails("no-panel", op("eval", "plugin", OWNER, "panel", "hookweb-2", "script", "return 1"));
    }

    @Test
    void aBlockedJavaFxThreadIsATimeoutNotAHang() throws Exception
    {
        loaded();
        final CountDownLatch blocked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        Platform.runLater(() -> {
            blocked.countDown();
            try
            {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException ignored)
            {
                // released
            }
        });
        try
        {
            assertTrue(blocked.await(10, TimeUnit.SECONDS));
            final long t0 = System.nanoTime();
            final Map<String, Object> r = op("eval", "plugin", OWNER, "script", "return 1", "timeoutMs", "700");
            final long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            fails("fx-thread-timeout", r);
            assertTrue(ms >= 600 && ms < 3_000, ms + " ms");
            // The EDT is never involved: it answers at once while the JavaFX thread is blocked.
            assertEquals(1, onEdt(() -> 1));
        } finally
        {
            release.countDown();
        }
        assertEquals(1.0, ok(op("eval", "plugin", OWNER, "script", "return 1")), "works again once the thread is free");
    }

    /**
     * A dock like TAKX's (#205): {@code show} first attaches the panel to a transient window and moves it to the main
     * one a moment later, as TAKX's {@code showComponent} does with a collapsed panel (#207); {@code hide} takes it off
     * screen. {@code inert} makes both do nothing, for the timeout.
     */
    private static final class FakeDock implements PanelDocks.Dock
    {
        final javax.swing.JFrame main = frame("hook dock main");
        final javax.swing.JFrame transientWindow = frame("hook dock transient");
        volatile boolean inert;
        int hides;
        int shows;

        private static javax.swing.JFrame frame(String title)
        {
            final javax.swing.JFrame f = new javax.swing.JFrame(title);
            f.getContentPane().setLayout(new java.awt.BorderLayout());
            f.setSize(400, 300);
            f.setVisible(true);
            return f;
        }

        @Override
        public void hide(ReactivePanel p)
        {
            hides++;
            if (inert) return;
            if (p.getParent() != null) p.getParent().remove(p);
        }

        @Override
        public void show(ReactivePanel p)
        {
            shows++;
            if (inert) return;
            transientWindow.getContentPane().add(p, java.awt.BorderLayout.CENTER);
            transientWindow.validate();
            // The main frame takes it later, after other EDT work, as TAKX's dock does.
            final javax.swing.Timer t = new javax.swing.Timer(120, e -> {
                main.getContentPane().add(p, java.awt.BorderLayout.CENTER); // reparents: off the transient window
                main.validate();
                transientWindow.validate();
            });
            t.setRepeats(false);
            t.start();
        }

        void dispose()
        {
            main.dispose();
            transientWindow.dispose();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> value(Map<String, Object> r)
    {
        return (Map<String, Object>) ok(r);
    }

    /** hide and show go through the panel's dock on the EDT and answer once it reports paused / resumed, settled. */
    @Test
    void hideAndShowUseThePanelsDockAndAnswerOncePausedOrResumed() throws Exception
    {
        final String owner = "hook-dock";
        final ReactivePanel d = onEdt(() -> ReactivePanel.builder(owner, PanelTestHookFxTest.class).webRoot("hookweb")
                .bridge(new TestBridge()).consoleSink((o, p_, m, s, l) -> { }).build());
        final FakeDock dock = onEdt(FakeDock::new);
        try
        {
            ok(op("wait", "plugin", owner, "timeoutMs", "60000"));
            // Not docked through ReactiveDocking: the hook doesn't know how its host collapses it.
            fails("not-docked", op("hide", "plugin", owner, "timeoutMs", "2000"));
            fails("no-panel", op("show", "plugin", "nobody", "timeoutMs", "2000"));
            PanelDocks.register(d, dock);

            // Never shown yet: already hidden; nothing is asked of the dock.
            Map<String, Object> v = value(op("hide", "plugin", owner, "timeoutMs", "5000"));
            assertEquals(Boolean.FALSE, v.get("changed"), v.toString());
            assertEquals(0, onEdt(() -> dock.hides));

            // Shown: answered only after the second attach (transient window, then the main one), not the first.
            v = value(op("show", "plugin", owner, "timeoutMs", "10000"));
            assertEquals(Boolean.TRUE, v.get("changed"), v.toString());
            assertEquals(Boolean.TRUE, v.get("showing"), v.toString());
            assertEquals(Boolean.FALSE, v.get("paused"), v.toString());
            assertEquals(2.0, v.get("resumes"), "transient attach, then the main frame: " + v);
            assertEquals(1.0, v.get("pauses"), v.toString());
            assertEquals(Boolean.TRUE, v.get("settled"), v.toString());
            assertEquals(dock.main, onEdt(() -> SwingUtilities.getWindowAncestor(d)), "answered in the main window");
            assertEquals(Boolean.TRUE, ok(op("wait", "plugin", owner, "until", "return window._takxPanel.isVisible()",
                    "timeoutMs", "5000")), "the page was told it is visible");
            // Already shown: nothing more.
            v = value(op("show", "plugin", owner, "timeoutMs", "5000"));
            assertEquals(Boolean.FALSE, v.get("changed"), v.toString());
            assertEquals(1, onEdt(() -> dock.shows));

            // Hidden: off screen and paused; the page was told; panels lists it paused.
            v = value(op("hide", "plugin", owner, "timeoutMs", "5000"));
            assertEquals(Boolean.TRUE, v.get("changed"), v.toString());
            assertEquals(Boolean.FALSE, v.get("showing"), v.toString());
            assertEquals(Boolean.TRUE, v.get("paused"), v.toString());
            assertEquals(2.0, v.get("pauses"), v.toString());
            assertTrue(d.isPaused());
            assertEquals(Boolean.FALSE, ok(op("eval", "plugin", owner, "script", "return window._takxPanel.isVisible()")));
            @SuppressWarnings("unchecked") final List<Map<String, Object>> list = (List<Map<String, Object>>) ok(op("panels"));
            final Map<String, Object> listed = list.stream().filter(m -> owner.equals(m.get("plugin"))).findFirst().orElseThrow();
            assertEquals(Boolean.TRUE, listed.get("paused"), listed.toString());
            assertEquals(2.0, listed.get("pauses"), listed.toString());
            assertEquals(2.0, listed.get("resumes"), listed.toString());

            // A host that paused its panel: shown, and still paused, is what it reports; not a timeout.
            onEdt(() -> {
                d.pause();
                return null;
            });
            v = value(op("show", "plugin", owner, "timeoutMs", "10000"));
            assertEquals(Boolean.TRUE, v.get("showing"), v.toString());
            assertEquals(Boolean.TRUE, v.get("paused"), v.toString());
            onEdt(() -> {
                d.resume();
                return null;
            });
            assertFalse(d.isPaused());

            // #213: a deadline shorter than the settle window. The panel reaches the wanted state but can't have held it
            // for settleMs, so the answer says settled false rather than looking like a settled one.
            v = value(op("hide", "plugin", owner, "timeoutMs", "450"));
            assertEquals(Boolean.FALSE, v.get("showing"), v.toString());
            assertEquals(Boolean.TRUE, v.get("paused"), v.toString());
            assertEquals(Boolean.FALSE, v.get("settled"), "hidden, but not for settleMs yet: " + v);
            v = value(op("show", "plugin", owner, "timeoutMs", "450"));
            assertEquals(Boolean.TRUE, v.get("showing"), v.toString());
            assertEquals(Boolean.FALSE, v.get("settled"), "shown after the double attach, but not for settleMs: " + v);
            // Given the time, the same state is answered settled.
            v = value(op("show", "plugin", owner, "timeoutMs", "5000"));
            assertEquals(Boolean.FALSE, v.get("changed"), v.toString());
            assertEquals(Boolean.TRUE, v.get("settled"), v.toString());

            // A dock that does nothing: a timeout at the request's deadline, naming the state, not a hang.
            dock.inert = true;
            final long t0 = System.nanoTime();
            final Map<String, Object> r = op("hide", "plugin", owner, "timeoutMs", "600");
            final long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            fails("timeout", r);
            assertTrue(String.valueOf(r.get("message")).contains("hidden and paused"), r.toString());
            assertTrue(ms >= 500 && ms < 3_000, ms + " ms");
        } finally
        {
            onEdt(() -> {
                d.destroy();
                dock.dispose();
                return null;
            });
        }
        fails("no-panel", op("hide", "plugin", owner, "timeoutMs", "2000"));
    }

    /**
     * #213: the panel reaches the wanted state, then the EDT is kept busy past the deadline, so the hook's next state
     * read doesn't run: the last state read is answered, ok, with settled false (not an edt-timeout, not settled).
     */
    @Test
    void aBusyEdtAfterThePanelIsShownIsAnUnsettledAnswer() throws Exception
    {
        loaded();
        final String owner = "hook-dock-busy";
        final ReactivePanel d = onEdt(() -> ReactivePanel.builder(owner, PanelTestHookFxTest.class).webRoot("hookweb")
                .bridge(new TestBridge()).consoleSink((o, p_, m, s, l) -> { }).build());
        final FakeDock dock = onEdt(FakeDock::new);
        PanelDocks.register(d, dock);
        final CountDownLatch release = new CountDownLatch(1);
        try
        {
            ok(op("wait", "plugin", owner, "timeoutMs", "60000"));
            final long t0 = System.nanoTime();
            final java.util.concurrent.CompletableFuture<Map<String, Object>> answer =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try
                        {
                            return op("show", "plugin", owner, "timeoutMs", "700");
                        } catch (IOException e)
                        {
                            throw new java.io.UncheckedIOException(e);
                        }
                    });
            // Shown in the main frame (the second attach), and the hook has had time to read it.
            while (onEdt(d::resumeCount) < 2)
            {
                assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 600, "not shown in time");
                Thread.sleep(5);
            }
            Thread.sleep(60);
            // Then the EDT is busy until well past the 700 ms deadline (and the 750 ms settle window).
            SwingUtilities.invokeLater(() -> {
                try
                {
                    release.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ignored)
                {
                    // released
                }
            });
            final Map<String, Object> r = answer.get(10, TimeUnit.SECONDS);
            final long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            final Map<String, Object> v = value(r);
            assertEquals(Boolean.TRUE, v.get("showing"), v.toString());
            assertEquals(Boolean.FALSE, v.get("paused"), v.toString());
            assertEquals(Boolean.TRUE, v.get("changed"), v.toString());
            assertEquals(Boolean.FALSE, v.get("settled"), "answered from the last read, not settled: " + v);
            assertTrue(ms >= 600 && ms < 3_000, "answered at the deadline, while the EDT was still busy: " + ms + " ms");
            assertEquals(1L, release.getCount(), "the EDT was still busy when the answer came");
        } finally
        {
            release.countDown();
            onEdt(() -> {
                d.destroy();
                dock.dispose();
                return null;
            });
        }
    }

    /** A blocked EDT is an edt-timeout at the deadline; the JavaFX thread is never involved, so pages still answer. */
    @Test
    void aBlockedEdtIsAnEdtTimeoutNotAHang() throws Exception
    {
        loaded();
        final String owner = "hook-dock-blocked";
        final ReactivePanel d = onEdt(() -> ReactivePanel.builder(owner, PanelTestHookFxTest.class).webRoot("hookweb")
                .bridge(new TestBridge()).consoleSink((o, p_, m, s, l) -> { }).build());
        PanelDocks.register(d, new PanelDocks.Dock()
        {
            @Override
            public void hide(ReactivePanel p)
            {
            }

            @Override
            public void show(ReactivePanel p)
            {
            }
        });
        final CountDownLatch blocked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        SwingUtilities.invokeLater(() -> {
            blocked.countDown();
            try
            {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException ignored)
            {
                // released
            }
        });
        try
        {
            assertTrue(blocked.await(10, TimeUnit.SECONDS));
            final long t0 = System.nanoTime();
            final Map<String, Object> r = op("show", "plugin", owner, "timeoutMs", "700");
            final long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            fails("edt-timeout", r);
            assertTrue(ms >= 600 && ms < 3_000, ms + " ms");
            assertEquals(1.0, ok(op("eval", "plugin", OWNER, "script", "return 1")), "the JavaFX thread is free");
        } finally
        {
            release.countDown();
            onEdt(() -> {
                d.destroy();
                return null;
            });
        }
    }

    @Test
    void timeoutsAreCapped() throws Exception
    {
        assertEquals(PanelTestHook.DEFAULT_TIMEOUT_MS, PanelTestHook.timeoutOf(null));
        assertEquals(PanelTestHook.MAX_TIMEOUT_MS, PanelTestHook.timeoutOf(1e9));
        assertEquals(5.0, (double) PanelTestHook.timeoutOf(5.0));
        assertThrows(PanelTestHook.HookError.class, () -> PanelTestHook.timeoutOf(0.5));
        assertThrows(PanelTestHook.HookError.class, () -> PanelTestHook.timeoutOf("10"));
    }

    @Test
    void closingRemovesTheSocketAndStateFileAndANewStartHasANewToken() throws Exception
    {
        final String old = token;
        hook.close();
        assertFalse(Files.exists(dir.resolve(PanelTestHook.SOCKET)));
        assertFalse(Files.exists(dir.resolve(PanelTestHook.STATE)));
        assertNull(PanelTestHook.running());
        hook = PanelTestHook.open(dir, "test"); // the directory exists now: reused, as by a session's second TAKX run
        token = (String) ((Map<?, ?>) Json.parse(Files.readString(dir.resolve(PanelTestHook.STATE)))).get("token");
        assertFalse(old.equals(token));
        fails("unauthorized", ask(Json.obj().string("token", old).string("op", "ping").text()));
        ok(op("ping"));
    }

    /** #168 review: the owner is checked by uid, so an overridden user.name neither lets a stranger's dir in nor ours out. */
    @Test
    void theDirectoryOwnerIsCheckedByUidNotByName() throws Exception
    {
        final String name = System.getProperty("user.name");
        try
        {
            System.setProperty("user.name", "somebody-else");
            PanelTestHook.checkPrivateDir(dir); // still ours by uid
        } finally
        {
            System.setProperty("user.name", name);
        }
        final int me = PanelTestHook.processUid(dir);
        assertEquals(me, (int) (Integer) Files.getAttribute(dir, "unix:uid"));
        assertTrue(assertThrows(IOException.class, () -> PanelTestHook.checkPrivateDir(dir, me + 1)).getMessage()
                .contains("belongs to uid " + me));
        try (Stream<Path> files = Files.list(dir))
        {
            assertTrue(files.noneMatch(f -> f.getFileName().toString().startsWith(".uid-probe")), "the probe is deleted");
        }
    }

    private static SocketChannel connectRaw() throws IOException
    {
        final SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX);
        ch.connect(UnixDomainSocketAddress.of(dir.resolve(PanelTestHook.SOCKET)));
        return ch;
    }

    /**
     * #168 review: a client that never authenticates, one that goes idle after a request, and one that never reads its
     * answer each hold a slot only until their deadline; with all 8 slots held a 9th client gets {@code busy}, and once
     * they are closed it is served.
     */
    @Test
    void silentIdleAndNonReadingConnectionsFreeTheirSlots() throws Exception
    {
        loaded();
        final long auth = PanelTestHook.authTimeoutMs, idle = PanelTestHook.idleTimeoutMs, write = PanelTestHook.writeTimeoutMs;
        PanelTestHook.authTimeoutMs = 1_500;
        PanelTestHook.idleTimeoutMs = 1_500;
        PanelTestHook.writeTimeoutMs = 1_500;
        final List<SocketChannel> held = new java.util.ArrayList<>();
        try
        {
            for (int i = 0; i < 6; i++) held.add(connectRaw()); // never send anything
            final SocketChannel idleOne = connectRaw(); // one good request, then silence
            held.add(idleOne);
            Channels.newOutputStream(idleOne).write(("{\"token\":\"" + token + "\",\"op\":\"ping\"}\n").getBytes(StandardCharsets.UTF_8));
            assertTrue(PanelTestHook.readLine(Channels.newInputStream(idleOne)).contains("\"ok\":true"));
            final SocketChannel deaf = connectRaw(); // asks for ~16 MB and never reads it
            held.add(deaf);
            Channels.newOutputStream(deaf).write(("{\"token\":\"" + token + "\",\"op\":\"eval\",\"plugin\":\"" + OWNER
                    + "\",\"script\":\"return 'x'.repeat(16000000)\"}\n").getBytes(StandardCharsets.UTF_8));
            Thread.sleep(300);
            fails("busy", ask(Json.obj().string("token", token).string("op", "ping").text()));
            final long t0 = System.nanoTime();
            Map<String, Object> r;
            do
            {
                Thread.sleep(100);
                r = ask(Json.obj().string("token", token).string("op", "ping").text());
            } while (!Boolean.TRUE.equals(r.get("ok")) && System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(20));
            ok(r);
            // The answer was being written to the deaf client: that took the write deadline after the eval.
            assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(15), "slots freed by the deadlines");
            for (SocketChannel c : held) assertEquals(-1, readOrEnd(c), "the hook closed it");
            awaitThreads("takx-reactive-test-hook-conn", 0);
            awaitThreads("takx-reactive-test-hook-busy", 0);
        } finally
        {
            PanelTestHook.authTimeoutMs = auth;
            PanelTestHook.idleTimeoutMs = idle;
            PanelTestHook.writeTimeoutMs = write;
            for (SocketChannel c : held) c.close();
        }
    }

    /** -1 once the peer has closed (after draining whatever it sent). */
    private static int readOrEnd(SocketChannel c) throws IOException
    {
        final java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(1 << 20);
        int n;
        try
        {
            while ((n = c.read(b)) > 0) b.clear();
        } catch (IOException reset)
        {
            return -1;
        }
        return n;
    }

    /** #168 review: a request over 4 MB is answered too-large (an operation that failed), not dropped (no hook). */
    @Test
    void anOversizedRequestIsAnsweredTooLarge() throws Exception
    {
        try (SocketChannel ch = connectRaw())
        {
            final OutputStream out = Channels.newOutputStream(ch);
            final String body = "x".repeat(PanelTestHook.MAX_LINE + 10);
            out.write(("{\"token\":\"" + token + "\",\"op\":\"eval\",\"plugin\":\"" + OWNER + "\",\"script\":\"" + body
                    + "\"}\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            final Map<?, ?> a = (Map<?, ?>) Json.parse(PanelTestHook.readLine(Channels.newInputStream(ch)));
            assertEquals(Boolean.FALSE, a.get("ok"));
            assertEquals("too-large", a.get("error"));
        }
        ok(op("ping")); // the hook is fine
    }

    /**
     * #220: a client that writes its request after the hook has answered {@code busy} gets that answer, not a broken
     * pipe (the hook used to close a busy connection at once, before the client's write). A busy client that never
     * sends anything is still closed, and no thread is left behind.
     */
    @Test
    void aBusyClientThatWritesAfterTheAnswerGetsItNotABrokenPipe() throws Exception
    {
        final long auth = PanelTestHook.authTimeoutMs;
        PanelTestHook.authTimeoutMs = 30_000; // the 8 held connections outlive the test's checks
        final List<SocketChannel> held = new java.util.ArrayList<>();
        try
        {
            for (int i = 0; i < PanelTestHook.MAX_CONNECTIONS; i++) held.add(connectRaw());
            Thread.sleep(200); // every slot taken
            try (SocketChannel late = connectRaw())
            {
                Thread.sleep(300); // the busy answer is written before this client writes, as by a slow or loaded client
                Channels.newOutputStream(late).write(("{\"token\":\"" + token + "\",\"op\":\"ping\"}\n")
                        .getBytes(StandardCharsets.UTF_8));
                fails("busy", answer(late));
                assertEquals(-1, readOrEnd(late), "then closed");
            }
            try (SocketChannel silent = connectRaw())
            {
                fails("busy", answer(silent));
                final long t0 = System.nanoTime();
                assertEquals(-1, readOrEnd(silent), "a busy client that sends nothing is closed at its deadline");
                assertTrue(System.nanoTime() - t0 < TimeUnit.MILLISECONDS.toNanos(PanelTestHook.busyDrainMs + 5_000));
            }
            awaitThreads("takx-reactive-test-hook-busy", 0);
        } finally
        {
            PanelTestHook.authTimeoutMs = auth;
            for (SocketChannel c : held) c.close();
        }
        final long t0 = System.nanoTime();
        Map<String, Object> r;
        do
        {
            Thread.sleep(50);
            r = op("ping");
        } while (!Boolean.TRUE.equals(r.get("ok")) && System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(10));
        ok(r); // the slots came back
    }

    /**
     * #222 review: the hook closed between accepting a connection it answers {@code busy} and registering it. The
     * reaper is gone by then, so the connection must be closed at once: no drain thread is left waiting on a silent
     * client.
     */
    @Test
    void closingTheHookWhileABusyClientIsAcceptedLeavesNoDrainBehind() throws Exception
    {
        final long auth = PanelTestHook.authTimeoutMs, drain = PanelTestHook.busyDrainMs;
        PanelTestHook.authTimeoutMs = 60_000;
        PanelTestHook.busyDrainMs = 60_000; // only close() can end the drain within the test
        final PanelTestHook h = hook;
        PanelTestHook.beforeBusyRegistered = h::close; // close() runs after accept, before the connection is registered
        final List<SocketChannel> held = new java.util.ArrayList<>();
        try
        {
            for (int i = 0; i < PanelTestHook.MAX_CONNECTIONS; i++) held.add(connectRaw());
            Thread.sleep(200); // every slot taken
            try (SocketChannel silent = connectRaw())
            {
                final long t0 = System.nanoTime();
                final Path sock = dir.resolve(PanelTestHook.SOCKET);
                while (Files.exists(sock) && System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5)) Thread.sleep(20);
                assertFalse(Files.exists(sock), "the hook was closed by the seam");
                Thread.sleep(300); // the old code started its drain thread just after close() returned
                awaitThreads("takx-reactive-test-hook-busy", 0); // before reading: a leaked drain would block the read
                final String line = PanelTestHook.readLine(Channels.newInputStream(silent));
                assertTrue(line == null || line.contains("\"busy\""), String.valueOf(line));
                assertEquals(-1, readOrEnd(silent), "closed by the closing hook, not left draining");
            }
            for (SocketChannel c : held) assertEquals(-1, readOrEnd(c), "close() closed the held connections");
            awaitThreads("takx-reactive-test-hook-conn", 0);
        } finally
        {
            PanelTestHook.beforeBusyRegistered = null;
            PanelTestHook.authTimeoutMs = auth;
            PanelTestHook.busyDrainMs = drain;
            for (SocketChannel c : held) c.close();
            h.close();
            hook = PanelTestHook.open(dir, "test"); // a fresh hook for the other tests
            token = (String) ((Map<?, ?>) Json.parse(Files.readString(dir.resolve(PanelTestHook.STATE)))).get("token");
        }
        ok(op("ping"));
    }

    /** The next answer on an open connection. */
    private static Map<String, Object> answer(SocketChannel c) throws IOException
    {
        @SuppressWarnings("unchecked") final Map<String, Object> m =
                (Map<String, Object>) Json.parse(PanelTestHook.readLine(Channels.newInputStream(c)));
        return m;
    }

    /** Waits up to 5 s until at most {@code max} live threads have this name. */
    private static void awaitThreads(String name, long max) throws InterruptedException
    {
        final long t0 = System.nanoTime();
        long n;
        while ((n = Thread.getAllStackTraces().keySet().stream().filter(t -> t.isAlive() && t.getName().equals(name))
                .count()) > max && System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5)) Thread.sleep(50);
        assertTrue(n <= max, n + " threads named " + name + " left");
    }
}
