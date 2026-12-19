package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.runtimecopies.CopyControl;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * #306 with real panels: two dev runtime copies in one JVM (each in a class loader of its own over the one JavaFX
 * host, as two dev-built plugins in TAKX), with the test hook asked for. Each copy opens its own hook in
 * {@code <dir>/plugins/<owner of its first panel>/} when its first panel is created; both sockets stay; each hook lists
 * and drives only its own copy's panels. Needs a display (CI: xvfb; agents: {@code takx-session.sh --isolated
 * --hand-over}).
 */
class PanelTestHookCopiesFxTest
{
    private static final long WAIT_MS = 30_000;

    private static Path hookDir(Path base, String plugin)
    {
        return base.resolve(PanelTestHook.PLUGINS).resolve(plugin);
    }

    private static void awaitHook(Path dir) throws Exception
    {
        final long deadline = System.currentTimeMillis() + WAIT_MS;
        while (!(Files.exists(dir.resolve(PanelTestHook.STATE))
                && PanelTestHook.answers(Path.of((String) PanelTestHookPerPluginTest.state(dir).get("socket")))))
        {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("no hook opened in " + dir);
            Thread.sleep(25);
        }
    }

    private static Map<?, ?> ask(Path dir, Json.Obj req) throws Exception
    {
        return PanelTestHookPerPluginTest.ask(dir, req.number("timeoutMs", 20_000, 0));
    }

    /** Closes the copy's own hook (its {@code PanelTestHook} class, in its loader). */
    private static void closeHook(CopyControl copy) throws Exception
    {
        final Class<?> c = copy.getClass().getClassLoader().loadClass(RuntimeCopiesFxTest.RUNTIME_PACKAGE + "PanelTestHook");
        final Method running = c.getDeclaredMethod("running");
        running.setAccessible(true);
        final Object h = running.invoke(null);
        if (h != null) ((AutoCloseable) h).close();
    }

    @Test
    void twoDevCopiesEachOpenTheirOwnHookAndSeeOnlyTheirOwnPanels() throws Exception
    {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "POSIX only");
        final Path base = Files.createTempDirectory("takx-hook-copies-", PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------")));
        final String before = System.getProperty(TestHookGate.PROPERTY);
        CopyControl a = null;
        CopyControl b = null;
        try
        {
            System.setProperty(TestHookGate.PROPERTY, base.toString());
            a = RuntimeCopiesFxTest.newCopy("hook-copy-a", null);
            b = RuntimeCopiesFxTest.newCopy("hook-copy-b", null);
            assertNull(a.openPanel("hookcopies-a"));
            final Path ha = hookDir(base, "hookcopies-a");
            awaitHook(ha);
            assertNull(b.openPanel("hookcopies-b"));
            final Path hb = hookDir(base, "hookcopies-b");
            awaitHook(hb);

            // Both sockets are there and answer: the later copy did not take the earlier one's (#300).
            assertTrue(PanelTestHook.answers(ha.resolve(PanelTestHook.SOCKET)));
            assertTrue(PanelTestHook.answers(hb.resolve(PanelTestHook.SOCKET)));
            assertEquals("hookcopies-a", PanelTestHookPerPluginTest.state(ha).get("plugin"));
            assertEquals("hookcopies-b", PanelTestHookPerPluginTest.state(hb).get("plugin"));
            assertEquals(List.of("hookcopies-a"), PanelTestHookPerPluginTest.ping(ha).get("plugins"));
            assertEquals(List.of("hookcopies-b"), PanelTestHookPerPluginTest.ping(hb).get("plugins"));

            // Each hook lists only its own copy's panel...
            for (Path h : List.of(ha, hb))
            {
                final Map<?, ?> p = ask(h, Json.obj().string("op", "panels"));
                assertEquals(Boolean.TRUE, p.get("ok"), p.toString());
                final List<?> list = (List<?>) p.get("value");
                assertEquals(1, list.size(), list.toString());
                assertEquals(h.getFileName().toString(), ((Map<?, ?>) list.get(0)).get("plugin"));
            }
            // ... drives it ...
            for (Path h : List.of(ha, hb))
            {
                final String plugin = h.getFileName().toString();
                final Map<?, ?> w = ask(h, Json.obj().string("op", "wait").string("plugin", plugin));
                assertEquals(Boolean.TRUE, w.get("ok"), w.toString());
                final Map<?, ?> e = ask(h, Json.obj().string("op", "eval").string("plugin", plugin)
                        .string("script", "return 40 + 2"));
                assertEquals(Boolean.TRUE, e.get("ok"), e.toString());
                assertEquals(42.0, ((Number) e.get("value")).doubleValue());
            }
            // ... and not the other copy's.
            final Map<?, ?> cross = ask(ha, Json.obj().string("op", "eval").string("plugin", "hookcopies-b")
                    .string("script", "return 1"));
            assertEquals("no-panel", cross.get("error"), cross.toString());

            // A third copy whose first panel claims an id another plugin has (#306 review): the host refuses the
            // claim, and the copy never starts a hook, so a's hook.json and socket stay a's.
            final String aState = Files.readString(ha.resolve(PanelTestHook.STATE));
            final CopyControl c = RuntimeCopiesFxTest.newCopy("hook-copy-c", null);
            assertThrows(Exception.class, () -> c.openPanel("hookcopies-a"));
            Thread.sleep(500); // a hook would start on a thread of its own
            assertEquals(aState, Files.readString(ha.resolve(PanelTestHook.STATE)));
            assertTrue(PanelTestHook.answers(ha.resolve(PanelTestHook.SOCKET)));
            final Class<?> ch = c.getClass().getClassLoader().loadClass(RuntimeCopiesFxTest.RUNTIME_PACKAGE + "PanelTestHook");
            final Method running = ch.getDeclaredMethod("running");
            running.setAccessible(true);
            assertNull(running.invoke(null), "the refused copy opened a hook");

            // One copy's hook closing leaves the other's.
            closeHook(a);
            assertTrue(Files.notExists(ha.resolve(PanelTestHook.SOCKET)));
            assertTrue(PanelTestHook.answers(hb.resolve(PanelTestHook.SOCKET)));
            assertEquals(Boolean.TRUE, ask(hb, Json.obj().string("op", "panels")).get("ok"));
        } finally
        {
            if (before == null) System.clearProperty(TestHookGate.PROPERTY);
            else System.setProperty(TestHookGate.PROPERTY, before);
            for (CopyControl c : new CopyControl[] {a, b})
            {
                if (c == null) continue;
                try
                {
                    c.destroyPanel();
                } catch (Exception | AssertionError ignored)
                {
                    // best effort
                }
                closeHook(c);
            }
            try (Stream<Path> s = Files.walk(base))
            {
                for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }
}
