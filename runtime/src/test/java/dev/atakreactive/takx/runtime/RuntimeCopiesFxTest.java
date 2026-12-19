package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.javafx.TakxJavaFx;
import dev.atakreactive.takx.runtimecopies.CopyControl;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The runtime as a library on the JavaFX host (#304): several copies of it, each in a class loader of its own over the
 * one host and JavaFX, the shape TAKX gives two plugins that each bundle a runtime and depend on
 * {@code plugin.takx-reactive-javafx}; and the host event bus across such copies (#305, BHV-HE-02/04). Every runtime class (and {@link CopyProbe}) is defined again per copy, child
 * first; the host, JavaFX and the JDK come from the test's loader. Needs a display: CI runs it under xvfb, agents
 * through {@code scripts/takx-session.sh --isolated --hand-over}.
 */
class RuntimeCopiesFxTest
{
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final String RUNTIME_PACKAGE = "dev.atakreactive.takx.runtime.";
    private static final String HOST_PACKAGE = "dev.atakreactive.takx.javafx.";

    /**
     * A runtime copy: defines the runtime package itself from the test's class path, and (for an old or a missing host)
     * the host package from {@code hostDir} only, hiding the real host.
     */
    private static final class CopyLoader extends ClassLoader
    {
        /** Null: the real host, from the parent. Else the only host classes this copy sees. */
        private final Path hostDir;
        /** True: JavaFX is hidden too, as it is in TAKX without the host (JavaFX lives in the host's private module). */
        private final boolean hideJavaFx;

        CopyLoader(String name, Path hostDir, boolean hideJavaFx)
        {
            super(name, RuntimeCopiesFxTest.class.getClassLoader());
            this.hostDir = hostDir;
            this.hideJavaFx = hideJavaFx;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException
        {
            if (hideJavaFx && (name.startsWith("javafx.") || name.startsWith("com.sun.javafx.")
                    || name.startsWith("com.sun.webkit.") || name.startsWith("com.sun.glass.")
                    || name.startsWith("com.sun.prism.") || name.startsWith("netscape.javascript.")))
            {
                throw new ClassNotFoundException(name + " (JavaFX hidden: no host)");
            }
            final boolean runtime = name.startsWith(RUNTIME_PACKAGE);
            final boolean host = hostDir != null && name.startsWith(HOST_PACKAGE);
            if (!runtime && !host) return super.loadClass(name, resolve);
            synchronized (getClassLoadingLock(name))
            {
                Class<?> c = findLoadedClass(name);
                if (c == null)
                {
                    final byte[] b = runtime ? fromParent(name) : fromHostDir(name);
                    if (b == null) throw new ClassNotFoundException(name + " (not in this copy's " + (runtime
                            ? "runtime" : "host") + ")");
                    c = defineClass(name, b, 0, b.length);
                }
                if (resolve) resolveClass(c);
                return c;
            }
        }

        private byte[] fromParent(String name)
        {
            try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class"))
            {
                return in == null ? null : in.readAllBytes();
            } catch (IOException e)
            {
                throw new UncheckedIOException(e);
            }
        }

        private byte[] fromHostDir(String name)
        {
            final Path f = hostDir.resolve(name.replace('.', '/') + ".class");
            try
            {
                return Files.isRegularFile(f) ? Files.readAllBytes(f) : null;
            } catch (IOException e)
            {
                throw new UncheckedIOException(e);
            }
        }
    }

    private static CopyControl newCopy(String name, Path hostDir) throws Exception
    {
        return newCopy(name, hostDir, false);
    }

    private static CopyControl newCopy(String name, Path hostDir, boolean hideJavaFx) throws Exception
    {
        final CopyLoader loader = new CopyLoader(name, hostDir, hideJavaFx);
        final Class<?> c = loader.loadClass(RUNTIME_PACKAGE + "CopyProbe");
        assertEquals(loader, c.getClassLoader(), "the probe must be the copy's own");
        return (CopyControl) c.getDeclaredConstructor().newInstance();
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException
    {
        final long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean())
        {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(20);
        }
    }

    private static boolean has(List<String> lines, String text)
    {
        return lines.stream().anyMatch(l -> l.contains(text));
    }

    /**
     * Two copies over one host: the host's setup runs once whichever copy comes first, each copy initialises itself
     * once, each plugin id is claimed, each copy's console gets exactly its own WebView's lines, and destroying one
     * copy's panel leaves the other's page, console and bridge working. The destroyed plugin's id stays claimed, and
     * opening its panel again (TAKX's stop/start keeps the loader) gets the same claim back.
     */
    @Test
    void twoCopiesShareOneHostAndKeepTheirOwnConsoles() throws Exception
    {
        final CopyControl a = newCopy("copy-a", null);
        final CopyControl b = newCopy("copy-b", null);
        assertNotEquals(a.describe(), b.describe());
        assertEquals(0, a.copyInits());
        assertEquals(0, b.copyInits());
        final int panelsBefore = TakxJavaFx.openPanels();

        assertNull(a.openPanel("copies-a"));
        assertNull(b.openPanel("copies-b"));
        // Init once: the host's setup once per JVM (whichever plugin, or this JVM's other tests, came first), and each
        // copy's own once.
        assertEquals(1, TakxJavaFx.diagnostics().initCount(), TakxJavaFx.diagnostics().toString());
        assertEquals(1, a.copyInits());
        assertEquals(1, b.copyInits());
        assertTrue(TakxJavaFx.claimedPlugins().containsAll(List.of("copies-a", "copies-b")),
                TakxJavaFx.claimedPlugins().toString());
        assertEquals(panelsBefore + 2, TakxJavaFx.openPanels());
        assertEquals(TakxJavaFx.openPanels(), a.openPanelsEverywhere(), "a copy reports the host's sum");
        assertNotEquals(a.origin(), b.origin(), "each copy runs its own asset server");

        // Console attribution: each copy gets its own page's lines, tagged with its own plugin, and none of the other's.
        await("both pages ran", () -> has(a.consoleLines(), "copies-a/copiesweb|copies page ran")
                && has(b.consoleLines(), "copies-b/copiesweb|copies page ran"));
        a.runScript("console.log('only-in-a')");
        b.runScript("console.log('only-in-b')");
        await("each copy's own line", () -> has(a.consoleLines(), "copies-a/copiesweb|only-in-a")
                && has(b.consoleLines(), "copies-b/copiesweb|only-in-b"));
        assertFalse(has(a.consoleLines(), "only-in-b"), a.consoleLines().toString());
        assertFalse(has(b.consoleLines(), "only-in-a"), b.consoleLines().toString());
        assertFalse(has(a.consoleLines(), "copies-b"), a.consoleLines().toString());
        assertFalse(has(b.consoleLines(), "copies-a"), b.consoleLines().toString());

        // Closing one leaves the other working.
        a.destroyPanel();
        assertEquals(panelsBefore + 1, TakxJavaFx.openPanels());
        assertEquals("2", b.runScript("1 + 1"));
        b.runScript("console.log('b-after-a-closed')");
        await("b's console after a closed", () -> has(b.consoleLines(), "copies-b/copiesweb|b-after-a-closed"));
        assertFalse(has(a.consoleLines(), "b-after-a-closed"), a.consoleLines().toString());

        // a's plugin starts again in the same loader: same claim, a working panel.
        assertNull(a.openPanel("copies-a"));
        assertEquals(1, a.copyInits());
        assertEquals(panelsBefore + 2, TakxJavaFx.openPanels());
        a.runScript("console.log('a-again')");
        await("a's console after its restart", () -> has(a.consoleLines(), "copies-a/copiesweb|a-again"));
        assertFalse(has(b.consoleLines(), "a-again"), b.consoleLines().toString());

        a.destroyPanel();
        b.destroyPanel();
        assertEquals(panelsBefore, TakxJavaFx.openPanels());
    }

    /** The host event envelopes {@code copy}'s page has received on {@code topic}, parsed. */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> pageEvents(CopyControl copy, String topic)
    {
        final String json;
        try
        {
            json = copy.pageHostEvents();
        } catch (Exception e)
        {
            throw new AssertionError("reading the page's host events", e);
        }
        return ((List<Object>) Json.parse(json)).stream().map(o -> (Map<String, Object>) o)
                .filter(e -> topic.equals(e.get("topic"))).toList();
    }

    /**
     * Host events across runtime copies (#305, BHV-HE-02/04): plugin A's page, in one copy, publishes into plugin B's
     * inbox; B's page and B's Java code, in another copy, get it stamped {@code from: A}, through the JavaFX host's
     * table. The publishing copy's rules still apply (namespace, reserved), {@code self} holds across copies, a paused B
     * queues the event in its own copy and gets it first on resume, and destroying the panels leaves nothing in the
     * host's table.
     */
    @Test
    void hostEventsReachAnotherCopysInboxThroughTheHost() throws Exception
    {
        final String idA = "copies-he-a";
        final String idB = "copies-he-b";
        final String inbox = idB + "/inbox/x";
        final String news = idA + "/news";
        final CopyControl a = newCopy("copy-he-a", null);
        final CopyControl b = newCopy("copy-he-b", null);
        try
        {
            assertNull(a.openPanel(idA));
            assertNull(b.openPanel(idB));
            a.showPanel();
            b.showPanel();

            b.subscribeHostEvent(inbox);
            b.javaSubscribe(idB, inbox);
            a.subscribeHostEvent(news);
            b.subscribeHostEvent(news);
            // Every subscriber is in the host's one table, and each copy holds its own registrations strongly.
            assertEquals(2, TakxJavaFx.hostEventSubscribers(inbox));
            assertEquals(2, TakxJavaFx.hostEventSubscribers(news));
            assertEquals(1, a.hostRegistrations());
            assertEquals(3, b.hostRegistrations());

            // A -> B's inbox, across copies: B's page and B's Java code get it from A.
            assertEquals("true", a.publishHostEvent(inbox, "{\"n\":1,\"from\":\"forged\"}"));
            await("B's page gets A's event", () -> pageEvents(b, inbox).size() == 1);
            final Map<String, Object> atB = pageEvents(b, inbox).get(0);
            assertEquals(idA, atB.get("from"));
            assertEquals("copiesweb", atB.get("panel"));
            assertEquals(false, atB.get("self"));
            assertEquals(Map.of("n", 1.0, "from", "forged"), atB.get("payload"));
            await("B's Java listener", () -> b.javaHostEvents().size() == 1);
            assertEquals(inbox + "|{\"n\":1,\"from\":\"forged\"}|" + idA + "|copiesweb|false|edt",
                    b.javaHostEvents().get(0));
            assertTrue(pageEvents(a, inbox).isEmpty(), "A never subscribed to B's inbox");

            // self holds across copies: A's own page gets self: true, B's page self: false.
            assertEquals("true", a.publishHostEvent(news, "\"hi\""));
            await("A's echo and B's copy", () -> pageEvents(a, news).size() == 1 && pageEvents(b, news).size() == 1);
            assertEquals(true, pageEvents(a, news).get(0).get("self"));
            assertEquals(false, pageEvents(b, news).get(0).get("self"));
            assertEquals(idA, pageEvents(b, news).get(0).get("from"));

            // The publishing copy still validates: only B's inbox, never B's namespace, never takx/.
            assertEquals("refused:namespace", a.publishHostEvent(idB + "/other", "1"));
            assertEquals("refused:reserved", a.publishHostEvent("takx/x", "1"));
            assertEquals("refused:namespace", b.publishHostEvent(news, "1"));

            // B paused, in its own copy: A's event is queued there, not delivered, and comes first on resume.
            b.setPaused(true);
            assertEquals("true", a.publishHostEvent(inbox, "2"));
            await("B queues it", () -> b.pausedQueueSize() == 1);
            await("B's Java listener is not pause-gated", () -> b.javaHostEvents().size() == 2);
            Thread.sleep(200);
            assertEquals(1, pageEvents(b, inbox).size(), "a host event reached the paused page");
            b.setPaused(false);
            assertEquals("true", a.publishHostEvent(inbox, "3"));
            await("B after resume", () -> pageEvents(b, inbox).size() == 3);
            assertEquals(2.0, pageEvents(b, inbox).get(1).get("payload"), "the queued event, first");
            assertEquals(3.0, pageEvents(b, inbox).get(2).get("payload"));
            assertEquals(idA, pageEvents(b, inbox).get(1).get("from"));
            assertEquals(0, b.pausedQueueSize());
        } finally
        {
            a.destroyPanel();
            b.destroyPanel();
        }
        // Destroy drops the pages' topics and closing B's handle its subscription: nothing left in the host's table.
        assertEquals(0, TakxJavaFx.hostEventSubscribers(inbox));
        assertEquals(0, TakxJavaFx.hostEventSubscribers(news));
        assertEquals(0, a.hostRegistrations());
        assertEquals(0, b.hostRegistrations());
    }

    /**
     * A copy on a host of API level 1 (older than {@link JavaFxHost#REQUIRED_API}) shows "JavaFX host too old" in a
     * WebView, through the level-1 API only, and claims nothing, starts no asset server and loads no page.
     */
    @Test
    void aHostTooOldShowsTheErrorPage() throws Exception
    {
        final String dir = System.getProperty("takxReactive.oldHostClasses");
        assertNotNull(dir, "run by the runtime's test task, which passes the level-1 host stub's classes");
        final CopyControl old = newCopy("copy-old-host", Path.of(dir));
        final String problem = old.openPanel("copies-old-host");
        assertEquals("JavaFX host too old: needs API " + JavaFxHost.REQUIRED_API + ", installed 1, run "
                + "`takx-reactive install-runtime`.", problem);
        assertTrue(JavaFxHost.REQUIRED_API > 1);
        final String[] shown = new String[1];
        await("the error page", () -> {
            try
            {
                shown[0] = old.documentText(VersionErrorPage.HOST_PROBLEM_ID);
                return shown[0] != null;
            } catch (Exception e)
            {
                return false;
            }
        });
        assertEquals("JavaFX host too old: needs API " + JavaFxHost.REQUIRED_API + ", installed 1, run "
                + "`takx-reactive install-runtime`", shown[0]);
        assertNull(old.origin(), "no asset server, no page");
        assertFalse(TakxJavaFx.claimedPlugins().contains("copies-old-host"), TakxJavaFx.claimedPlugins().toString());
        assertEquals(0, old.copyInits(), "the copy never initialised on a host it can't use");
        old.destroyPanel();
    }

    /**
     * A copy that sees neither the host nor JavaFX (in TAKX, JavaFX is in the host's private module, so without the
     * host there is none) shows a plain Swing message: nothing on that path may need a JavaFX class to link.
     */
    @Test
    void noHostClassesShowAPlainSwingMessage() throws Exception
    {
        // An empty host directory: the copy sees no host class at all. Under the test task's own ProjectData.
        final Path empty = Files.createDirectories(Path.of(System.getProperty("projectdata.dir"), "no-host-classes"));
        final CopyControl none = newCopy("copy-no-host", empty, true);
        final String problem = none.openPanel("copies-no-host");
        assertNotNull(problem);
        assertTrue(problem.startsWith("JavaFX host not found: this plugin needs plugin.takx-reactive-javafx (API "
                + JavaFxHost.REQUIRED_API + ")"), problem);
        assertTrue(problem.contains("takx-reactive install-runtime"), problem);
        final String text = none.swingText(VersionErrorPage.HOST_PROBLEM_ID);
        assertNotNull(text, "no Swing message");
        assertTrue(text.contains("copies-no-host") && text.contains(problem), text);
        assertNull(none.origin());
        assertFalse(TakxJavaFx.claimedPlugins().contains("copies-no-host"));
        assertEquals(0, none.copyInits());
        none.destroyPanel();
    }
}
