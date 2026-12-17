package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.swing.JDialog;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import java.awt.Dialog;
import java.awt.Window;
import java.io.IOException;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The panel test hook's dialog operations (#228), dev builds only (src/devTest). Real Swing: the code under test shows
 * modal {@link JOptionPane}s on the EDT, as TAKX shows its "start these plugins?" dialog, and the test sees and answers
 * them only through the hook's Unix socket. Needs a display (CI runs the tests under xvfb-run).
 */
class PanelTestHookDialogsFxTest
{
    private static final boolean POSIX = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    private static PanelTestHook hook;
    private static String token;
    private static Path parent;
    private static Path dir;

    @BeforeAll
    static void openTheHook() throws Exception
    {
        if (!POSIX) return;
        parent = Files.createTempDirectory("takx-hookd-test-");
        dir = parent.resolve("hook");
        hook = PanelTestHook.open(dir, "test");
        token = (String) ((Map<?, ?>) Json.parse(Files.readString(dir.resolve(PanelTestHook.STATE)))).get("token");
    }

    @BeforeEach
    void onlyOnPosix()
    {
        assumeTrue(POSIX, "the panel test hook is POSIX-only; not on " + System.getProperty("os.name"));
    }

    @AfterEach
    void noDialogLeftOpen() throws Exception
    {
        PanelTestHookDialogs.beforePressQueued = null;
        PanelTestHookDialogs.duringLookup = null;
        onEdt(() -> {
            for (Window w : Window.getWindows()) if (w instanceof Dialog) w.dispose();
            return null;
        });
    }

    @AfterAll
    static void cleanup() throws Exception
    {
        if (hook != null) hook.close();
        if (parent != null) try (Stream<Path> s = Files.walk(parent))
        {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(60, TimeUnit.SECONDS);
    }

    private static Map<String, Object> ask(Json.Obj req) throws IOException
    {
        try (SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX))
        {
            ch.connect(UnixDomainSocketAddress.of(dir.resolve(PanelTestHook.SOCKET)));
            final OutputStream out = Channels.newOutputStream(ch);
            out.write((req.string("token", token).text() + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            @SuppressWarnings("unchecked") final Map<String, Object> m =
                    (Map<String, Object>) Json.parse(PanelTestHook.readLine(Channels.newInputStream(ch)));
            return m;
        }
    }

    private static Json.Obj req(String op, long timeoutMs)
    {
        return Json.obj().string("op", op).number("timeoutMs", timeoutMs, 0);
    }

    @SuppressWarnings("unchecked")
    private static <T> T ok(Map<String, Object> r)
    {
        assertEquals(Boolean.TRUE, r.get("ok"), r.toString());
        return (T) r.get("value");
    }

    private static void fails(String code, Map<String, Object> r)
    {
        assertEquals(Boolean.FALSE, r.get("ok"), r.toString());
        assertEquals(code, r.get("error"), r.toString());
    }

    /**
     * Shows a modal confirm dialog on the EDT, as TAKX does, and completes with what {@code showConfirmDialog} returned
     * to the code that showed it.
     */
    private static CompletableFuture<Integer> confirm(String message, String title)
    {
        final CompletableFuture<Integer> answer = new CompletableFuture<>();
        SwingUtilities.invokeLater(() -> answer.complete(JOptionPane.showConfirmDialog(null, message, title,
                JOptionPane.YES_NO_OPTION)));
        return answer;
    }

    private static final String TAKX_LIKE = "New App Plugin(s) added - Do you want to start these plugin(s):\n\nMy App";

    @Test
    void listsAModalOptionPaneAndAnswersItAndTheCodeThatShowedItGetsTheAnswer() throws Exception
    {
        assertEquals(List.of(), ok(ask(req("dialogs", 2_000))), "nothing open yet");
        final CompletableFuture<Integer> answer = confirm(TAKX_LIKE, "Select an Option");

        final List<Map<String, Object>> listed = ok(ask(req("dialogs", 10_000).bool("wait", true)));
        assertEquals(1, listed.size(), listed.toString());
        final Map<String, Object> d = listed.get(0);
        assertEquals("Select an Option", d.get("title"));
        assertEquals(TAKX_LIKE, d.get("text"), "a string message exactly, newlines included");
        assertEquals(Boolean.TRUE, d.get("optionPane"));
        assertEquals(List.of(Map.of("label", "Yes", "enabled", true), Map.of("label", "No", "enabled", true)),
                d.get("buttons"));
        final String id = (String) d.get("id");
        assertTrue(id.startsWith("dialog-"), id);
        // The id is stable while the dialog is open.
        assertEquals(id, ((List<Map<String, Object>>) ok(ask(req("dialogs", 2_000)))).get(0).get("id"));
        // Filters.
        assertEquals(1, ((List<?>) ok(ask(req("dialogs", 2_000).string("text", "start these plugin(s)")))).size());
        assertEquals(0, ((List<?>) ok(ask(req("dialogs", 2_000).string("title", "nope")))).size());

        final Map<String, Object> v = ok(ask(req("answer", 10_000).string("button", "Yes")
                .string("text", "Do you want to start these plugin(s)")));
        assertEquals(id, v.get("id"));
        assertEquals("Yes", v.get("button"));
        assertEquals(Boolean.TRUE, v.get("closed"), v.toString());
        assertEquals(JOptionPane.YES_OPTION, answer.get(10, TimeUnit.SECONDS), "the code that showed it got Yes");
        assertEquals(List.of(), ok(ask(req("dialogs", 2_000))), "closed");
    }

    @Test
    void answerWaitsForTheDialogToOpen() throws Exception
    {
        final CompletableFuture<Map<String, Object>> asked = CompletableFuture.supplyAsync(() -> {
            try
            {
                return ask(req("answer", 15_000).string("button", "No").string("title", "Later"));
            } catch (IOException e)
            {
                throw new RuntimeException(e);
            }
        });
        Thread.sleep(500); // the request is waiting
        assertFalse(asked.isDone());
        final CompletableFuture<Integer> answer = confirm("Start it?", "Later");
        final Map<String, Object> v = ok(asked.get(20, TimeUnit.SECONDS));
        assertEquals(Boolean.TRUE, v.get("closed"), v.toString());
        assertEquals(JOptionPane.NO_OPTION, answer.get(10, TimeUnit.SECONDS));
    }

    @Test
    void noDialogNoButtonAndAmbiguousAreNamedInBoundedTime() throws Exception
    {
        long t0 = System.nanoTime();
        Map<String, Object> r = ask(req("answer", 600).string("button", "Yes"));
        fails("no-dialog", r);
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertTrue(ms >= 500 && ms < 3_000, ms + " ms");
        fails("bad-request", ask(req("answer", 600)));
        fails("bad-request", ask(req("dialogs", 600).number("title", 1, 0)));
        fails("bad-request", ask(req("dialogs", 600).string("wait", "yes")));
        fails("timeout", ask(req("dialogs", 600).bool("wait", true)));

        // Two modal dialogs at once: the second one opened while the first was showing (a nested modal loop).
        final CompletableFuture<Integer> first = confirm("First?", "One");
        ok(ask(req("dialogs", 10_000).bool("wait", true).string("title", "One")));
        final CompletableFuture<Integer> second = confirm("Second?", "Two");
        final List<Map<String, Object>> both = ok(ask(req("dialogs", 10_000).bool("wait", true).string("title", "Two")));
        final String twoId = (String) both.get(0).get("id");
        assertEquals(2, ((List<?>) ok(ask(req("dialogs", 2_000)))).size());

        fails("ambiguous-dialog", ask(req("answer", 2_000).string("button", "Yes")));
        r = ask(req("answer", 600).string("button", "Maybe").string("title", "One"));
        fails("no-button", r);
        assertTrue(String.valueOf(r.get("message")).contains("Yes"), "names the buttons there are: " + r);
        // By id, a missing button fails at once, not at the deadline.
        t0 = System.nanoTime();
        fails("no-button", ask(req("answer", 5_000).string("button", "Maybe").string("dialog", twoId)));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 2_000);

        assertEquals(Boolean.TRUE, ((Map<?, ?>) ok(ask(req("answer", 10_000).string("button", "No")
                .string("dialog", twoId)))).get("closed"));
        assertEquals(JOptionPane.NO_OPTION, second.get(10, TimeUnit.SECONDS));
        assertFalse(first.isDone());
        assertEquals(Boolean.TRUE, ((Map<?, ?>) ok(ask(req("answer", 10_000).string("button", "Yes")))).get("closed"));
        assertEquals(JOptionPane.YES_OPTION, first.get(10, TimeUnit.SECONDS));
        // The id of a closed dialog: gone, at once.
        fails("no-dialog", ask(req("answer", 5_000).string("button", "No").string("dialog", twoId)));
    }

    @Test
    void aModelessOrHiddenDialogIsNotListed() throws Exception
    {
        onEdt(() -> {
            final JDialog modeless = new JDialog((java.awt.Frame) null, "Modeless", false);
            modeless.add(new javax.swing.JButton("OK"));
            modeless.pack();
            modeless.setVisible(true);
            new JDialog((java.awt.Frame) null, "Hidden", true).pack(); // modal, never shown
            return null;
        });
        assertEquals(List.of(), ok(ask(req("dialogs", 2_000))));
        fails("no-dialog", ask(req("answer", 300).string("button", "OK")));
    }

    @Test
    void aBlockedEdtIsAnEdtTimeoutAndAPressItDidNotRunInTimeNeverHappens() throws Exception
    {
        final CompletableFuture<Integer> answer = confirm("Blocked?", "Blocked");
        ok(ask(req("dialogs", 10_000).bool("wait", true)));

        // The EDT is blocked between finding the dialog and pressing its button: the press is cancelled at the deadline.
        final CountDownLatch release = new CountDownLatch(1);
        PanelTestHookDialogs.beforePressQueued = () -> SwingUtilities.invokeLater(() -> {
            try
            {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException ignored)
            {
                // released
            }
        });
        long t0 = System.nanoTime();
        Map<String, Object> r = ask(req("answer", 700).string("button", "Yes"));
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        PanelTestHookDialogs.beforePressQueued = null;
        fails("edt-timeout", r);
        assertTrue(String.valueOf(r.get("message")).contains("will not happen"), r.toString());
        assertTrue(ms >= 600 && ms < 3_000, ms + " ms");
        // A blocked EDT: listing is an edt-timeout too, never a hang.
        t0 = System.nanoTime();
        fails("edt-timeout", ask(req("dialogs", 500)));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 3_000);
        release.countDown();

        // The cancelled press never ran: the dialog is still open and unanswered.
        final List<?> still = ok(ask(req("dialogs", 10_000)));
        assertEquals(1, still.size(), still.toString());
        assertFalse(answer.isDone());
        ok(ask(req("answer", 10_000).string("button", "No")));
        assertEquals(JOptionPane.NO_OPTION, answer.get(10, TimeUnit.SECONDS));
    }

    /** The EDT gets busy while a request is already waiting: at the deadline, the wait's own outcome, not edt-timeout. */
    @Test
    void anEdtThatGetsBusyDuringTheWaitIsAnsweredAsTheWaitsOutcome() throws Exception
    {
        for (Json.Obj r : List.of(req("answer", 1_000).string("button", "Yes"), req("dialogs", 1_000).bool("wait", true)))
        {
            final CountDownLatch release = new CountDownLatch(1);
            final CompletableFuture<Map<String, Object>> asked = CompletableFuture.supplyAsync(() -> {
                try
                {
                    return ask(r);
                } catch (IOException e)
                {
                    throw new RuntimeException(e);
                }
            });
            Thread.sleep(400); // polled at least once
            SwingUtilities.invokeLater(() -> {
                try
                {
                    release.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ignored)
                {
                    // released
                }
            });
            try
            {
                final Map<String, Object> a = asked.get(10, TimeUnit.SECONDS);
                fails(r.fields().get("op").equals("answer") ? "no-dialog" : "timeout", a);
                assertTrue(String.valueOf(a.get("message")).contains("busy"), a.toString());
            } finally
            {
                release.countDown();
            }
        }
    }

    /**
     * #243 review: the deadline comes while the EDT is still in the lookup task (it found the dialog, then the EDT is
     * held). The answer is edt-timeout, and nothing is pressed later, when the EDT gets to run again.
     */
    @Test
    void aLookupThatOutlivesTheDeadlineNeverPresses() throws Exception
    {
        final CompletableFuture<Integer> answer = confirm("Late?", "Late");
        ok(ask(req("dialogs", 10_000).bool("wait", true)));
        final CountDownLatch release = new CountDownLatch(1);
        PanelTestHookDialogs.duringLookup = () -> {
            try
            {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException ignored)
            {
                // released
            }
        };
        final long t0 = System.nanoTime();
        final Map<String, Object> r = ask(req("answer", 700).string("button", "Yes"));
        final long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        PanelTestHookDialogs.duringLookup = null;
        fails("edt-timeout", r);
        assertTrue(ms >= 600 && ms < 3_000, ms + " ms");
        release.countDown(); // the lookup task finishes now, after the hook gave up on it
        Thread.sleep(1_000);  // time for any press it might (wrongly) have queued
        assertFalse(answer.isDone(), "pressed after the edt-timeout");
        assertEquals(1, ((List<?>) ok(ask(req("dialogs", 10_000)))).size(), "still open, unanswered");
        ok(ask(req("answer", 10_000).string("button", "No")));
        assertEquals(JOptionPane.NO_OPTION, answer.get(10, TimeUnit.SECONDS));
    }

    /** #243 review: a password field's contents are never read into a dialog's text. */
    @Test
    void aPasswordFieldIsMasked() throws Exception
    {
        final CompletableFuture<Integer> answer = new CompletableFuture<>();
        SwingUtilities.invokeLater(() -> answer.complete(JOptionPane.showConfirmDialog(null,
                new Object[] {"Sign in", new javax.swing.JPasswordField("hunter2")}, "Secret",
                JOptionPane.OK_CANCEL_OPTION)));
        final List<Map<String, Object>> listed = ok(ask(req("dialogs", 10_000).bool("wait", true)));
        final String text = (String) listed.get(0).get("text");
        assertFalse(text.contains("hunter2"), text);
        assertEquals("Sign in\n" + PanelTestHookDialogs.MASKED, text);
        fails("no-dialog", ask(req("answer", 300).string("button", "OK").string("text", "hunter2")));
        ok(ask(req("answer", 10_000).string("button", "Cancel")));
        assertEquals(JOptionPane.CANCEL_OPTION, answer.get(10, TimeUnit.SECONDS));
    }

    @Test
    void htmlLabelsAndComponentMessagesAreReadAsText()
    {
        assertEquals("Line one\nLine two & more", PanelTestHookDialogs.plain("<html><b>Line one</b><br>Line two &amp; more</html>"));
        assertEquals("plain <b>", PanelTestHookDialogs.plain("plain <b>"));
        assertEquals("a\nb", PanelTestHookDialogs.messageText(new Object[] {"a", null, "b"}));
    }
}
