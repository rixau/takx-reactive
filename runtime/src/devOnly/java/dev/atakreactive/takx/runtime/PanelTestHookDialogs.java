package dev.atakreactive.takx.runtime;

import javax.swing.AbstractButton;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPasswordField;
import javax.swing.SwingUtilities;
import javax.swing.text.JTextComponent;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dialog;
import java.awt.Window;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.atakreactive.takx.runtime.PanelTestHook.HookError;

/**
 * The panel test hook's dialog operations (#228), <b>dev builds only</b> like {@link PanelTestHook} (compiled from
 * {@code src/devOnly/java}; {@code checkBuildStamps} fails a release jar that contains it). A test sees and answers the
 * modal dialogs TAKX (or a plugin) shows, such as TAKX's "start these plugins?" dialog when a plugin installs another,
 * with no test code in TAKX or the plugin.
 * <ul>
 * <li>{@code dialogs} ({@code dialog}?, {@code title}?, {@code text}?, {@code wait}?): every open modal Swing/AWT
 * dialog ({@link Dialog} that is showing and not modeless), in the order they were first seen: {@code [{id, title,
 * text, buttons: [{label, enabled}], optionPane}]}. With {@code wait: true}, waits until at least one matches.</li>
 * <li>{@code answer} ({@code button}, and {@code dialog}?, {@code title}?, {@code text}?): waits until exactly one open
 * modal dialog matches and has an enabled button labelled exactly {@code button}, presses it (as a person's click
 * does: {@link AbstractButton#doClick(int)}, so its action listeners run), then waits until the dialog closes. The
 * value: the dialog as {@code dialogs} lists it, plus {@code button} and {@code closed} (false: the dialog was still
 * open at the deadline, e.g. it validated the answer and stayed).</li>
 * </ul>
 * <b>Matching.</b> {@code dialog} is an id from {@code dialogs} ({@code dialog-<n>}: stable while that dialog exists,
 * never reused); {@code title} and {@code text} are substrings of the dialog's title and text. {@code text} is a
 * {@link JOptionPane}'s message as given (a string message exactly, newlines included), or else the text of the
 * dialog's labels and text components, one per line, with HTML tags removed. A password field is never read: it reads
 * as {@value #MASKED}.
 * <p>
 * <b>Threads.</b> Everything that touches Swing runs on the EDT in short tasks queued with {@code invokeLater}
 * ({@link PanelTestHook#onEdt}): one only reads the dialogs; once it has returned in time, the hook's thread queues
 * the press as a task of its own (so a read the hook gave up on never presses anything), and never waits on whatever
 * the button's listeners do (a listener may show the next modal dialog). No EDT task waits
 * on anything, the JavaFX thread included; the hook's thread polls every {@value #POLL_MS} ms until the request's
 * deadline. A press the EDT hasn't run by the deadline is cancelled (it will not happen later) and answered
 * {@code edt-timeout}. The hook never answers a dialog by itself: only an {@code answer} request presses a button,
 * and only of a dialog that is already open.
 * <p>
 * Only Swing/AWT dialogs are seen: a JavaFX {@code Stage} or {@code Alert} is not.
 */
final class PanelTestHookDialogs
{
    static final long POLL_MS = 50;
    static final String ID_PREFIX = "dialog-";
    /** What a password field reads as in a dialog's {@code text}: never its contents. */
    static final String MASKED = "[password field: masked]";

    /** Tests only: runs on the hook's thread just before a press is queued (to block the EDT before the press runs). */
    static volatile Runnable beforePressQueued;
    /** Tests only: runs on the EDT at the end of a lookup that found the dialog (to hold the lookup past the deadline). */
    static volatile Runnable duringLookup;
    /** EDT only: the id given to each dialog the hook has seen. Weak, so a disposed dialog is not kept. */
    private static final Map<Window, String> ids = new WeakHashMap<>();
    /** EDT only. */
    private static int lastId;

    private PanelTestHookDialogs()
    {
    }

    /** Which dialogs a request means: an id from {@code dialogs}, and substrings of the title and the text. */
    record Filter(String id, String title, String text)
    {
        static Filter of(Map<String, Object> req) throws HookError
        {
            return new Filter(optional(req, "dialog"), optional(req, "title"), optional(req, "text"));
        }

        boolean matches(Seen s)
        {
            return (id == null || id.equals(s.id)) && (title == null || s.title.contains(title))
                    && (text == null || s.text.contains(text));
        }

        @Override
        public String toString()
        {
            final List<String> parts = new ArrayList<>();
            if (id != null) parts.add("id " + id);
            if (title != null) parts.add("title containing \"" + title + "\"");
            if (text != null) parts.add("text containing \"" + text + "\"");
            return parts.isEmpty() ? "" : " with " + String.join(" and ", parts);
        }
    }

    private static String optional(Map<String, Object> req, String key) throws HookError
    {
        final Object v = req.get(key);
        if (v == null) return null;
        if (v instanceof String s) return s;
        throw new HookError("bad-request", key + " must be a string");
    }

    /** One open modal dialog, as read on the EDT. */
    record Seen(Dialog window, String id, String title, String text, boolean optionPane, List<AbstractButton> buttons)
    {
        Map<String, Object> describe()
        {
            final List<Object> bs = new ArrayList<>();
            for (AbstractButton b : buttons)
            {
                bs.add(Json.obj().string("label", label(b)).bool("enabled", b.isEnabled()).fields());
            }
            return Json.obj().string("id", id).string("title", title).string("text", text).value("buttons", bs)
                    .bool("optionPane", optionPane).fields();
        }

        /** The first button labelled exactly {@code label}, or null. */
        AbstractButton button(String label)
        {
            for (AbstractButton b : buttons) if (label.equals(label(b))) return b;
            return null;
        }
    }

    /** EDT. Every open modal dialog, in the order the hook first saw it. */
    static List<Seen> open()
    {
        if (!SwingUtilities.isEventDispatchThread()) throw new IllegalStateException("EDT only");
        final List<Seen> out = new ArrayList<>();
        for (Window w : Window.getWindows())
        {
            if (!(w instanceof Dialog d) || !d.isShowing() || d.getModalityType() == Dialog.ModalityType.MODELESS) continue;
            String id = ids.get(d);
            if (id == null) ids.put(d, id = ID_PREFIX + (++lastId));
            final JOptionPane pane = find(d, JOptionPane.class);
            final List<AbstractButton> buttons = new ArrayList<>();
            collectButtons(d, buttons);
            out.add(new Seen(d, id, d.getTitle() == null ? "" : d.getTitle(),
                    pane != null ? messageText(pane.getMessage()) : textOf(d), pane != null, buttons));
        }
        out.sort((a, b) -> Integer.compare(number(a.id), number(b.id)));
        return out;
    }

    private static int number(String id)
    {
        return Integer.parseInt(id.substring(ID_PREFIX.length()));
    }

    private static <T> T find(Component c, Class<T> type)
    {
        if (type.isInstance(c)) return type.cast(c);
        if (c instanceof Container k) for (Component child : k.getComponents())
        {
            final T t = find(child, type);
            if (t != null) return t;
        }
        return null;
    }

    /** The buttons a person can see and click (not toggles, check boxes or menu items), in layout order. */
    private static void collectButtons(Component c, List<AbstractButton> out)
    {
        if (c instanceof JButton b && b.isShowing()) out.add(b);
        if (c instanceof Container k) for (Component child : k.getComponents()) collectButtons(child, out);
    }

    static String label(AbstractButton b)
    {
        final String t = b.getText();
        if (t != null && !t.isBlank()) return plain(t);
        final String a = b.getAccessibleContext() == null ? null : b.getAccessibleContext().getAccessibleName();
        if (a != null && !a.isBlank()) return a;
        final String tip = b.getToolTipText();
        return tip == null ? "" : plain(tip);
    }

    /** A {@link JOptionPane} message as text: a string as is, components by their text, arrays one item per line. */
    static String messageText(Object message)
    {
        if (message == null) return "";
        if (message instanceof Object[] items)
        {
            final List<String> parts = new ArrayList<>();
            for (Object o : items)
            {
                final String t = messageText(o);
                if (!t.isEmpty()) parts.add(t);
            }
            return String.join("\n", parts);
        }
        if (message instanceof Component c) return textOf(c);
        return String.valueOf(message);
    }

    /** The text of the labels and text components in {@code c}, one per line (buttons excluded). */
    static String textOf(Component c)
    {
        final List<String> parts = new ArrayList<>();
        collectText(c, parts);
        return String.join("\n", parts);
    }

    private static void collectText(Component c, List<String> out)
    {
        if (!c.isVisible()) return;
        String t = null;
        if (c instanceof JLabel l) t = l.getText();
        else if (c instanceof JPasswordField) t = MASKED; // never its contents (#243 review)
        else if (c instanceof JTextComponent tc) t = tc.getText();
        if (t != null && !t.isBlank()) out.add(plain(t));
        if (c instanceof Container k && !(c instanceof AbstractButton) && !(c instanceof JTextComponent))
        {
            for (Component child : k.getComponents()) collectText(child, out);
        }
    }

    /** Swing's {@code <html>} text without its tags ({@code <br>} and {@code <p>} as line breaks). */
    static String plain(String s)
    {
        if (!s.regionMatches(true, 0, "<html>", 0, 6)) return s;
        return s.replaceAll("(?i)<br\\s*/?>|<p\\b[^>]*>", "\n").replaceAll("<[^>]*>", "").replace("&nbsp;", " ")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&").strip();
    }

    // --- operations

    /** {@code dialogs}: the open modal dialogs that match; with {@code wait}, waits until at least one does. */
    static Object list(Map<String, Object> req, long timeout, long deadline) throws HookError
    {
        final Filter f = Filter.of(req);
        final Object w = req.get("wait");
        if (w != null && !(w instanceof Boolean)) throw new HookError("bad-request", "wait must be true or false");
        final boolean wait = Boolean.TRUE.equals(w);
        boolean polled = false;
        while (true)
        {
            final List<Object> found;
            try
            {
                found = PanelTestHook.onEdt(() -> {
                    final List<Object> out = new ArrayList<>();
                    for (Seen s : open()) if (f.matches(s)) out.add(s.describe());
                    return out;
                }, timeout, deadline);
            } catch (HookError e)
            {
                // A poll that runs out of time after the EDT has answered at least once: no dialog came in time.
                if (!polled || !"edt-timeout".equals(e.code) || remainingMs(deadline) > 0) throw e;
                throw new HookError("timeout", "no modal dialog" + f + " opened within " + timeout
                        + " ms (the EDT was busy at the end)");
            }
            polled = true;
            if (!wait || !found.isEmpty()) return found;
            if (remainingMs(deadline) <= POLL_MS)
            {
                throw new HookError("timeout", "no modal dialog" + f + " opened within " + timeout + " ms");
            }
            sleep(POLL_MS);
        }
    }

    /** What the EDT found for an {@code answer}: the dialog being pressed, or why none yet. */
    private record Found(Seen seen, AbstractButton button, AtomicInteger press, String why, String code)
    {
    }

    private static final int QUEUED = 0, PRESSED = 1, CANCELLED = 2, GONE = 3;

    /**
     * {@code answer}: presses {@code button} in the one open modal dialog that matches, waiting for it to open, then
     * waits until it closes.
     */
    static Object answer(Map<String, Object> req, long timeout, long deadline) throws HookError
    {
        final Object b = req.get("button");
        if (!(b instanceof String button) || button.isEmpty()) throw new HookError("bad-request", "button (a label) is required");
        final Filter f = Filter.of(req);
        Found found = null;
        while (true)
        {
            final Found last = found;
            try
            {
                found = PanelTestHook.onEdt(() -> findOpen(f, button), timeout, deadline);
            } catch (HookError e)
            {
                // A poll that runs out of time after the EDT has answered at least once: answered as what it last saw.
                if (last == null || !"edt-timeout".equals(e.code) || remainingMs(deadline) > 0) throw e;
                throw new HookError(last.code, last.why + " within " + timeout + " ms (the EDT was busy at the end)");
            }
            if (found.seen != null) break;
            // A dialog named by id that is gone, or that has no such button, will not change: fail at once.
            if (f.id != null && !"button-disabled".equals(found.code)) throw new HookError(found.code, found.why);
            if (remainingMs(deadline) <= POLL_MS) throw new HookError(found.code, found.why + " within " + timeout + " ms");
            sleep(POLL_MS);
        }
        final Found pressing = new Found(found.seen, found.button, queuePress(found), null, null);
        // Wait for the press to run, then for the dialog to close. The EDT tasks only read state.
        boolean closed = false;
        while (true)
        {
            final int state = pressing.press.get();
            if (state == GONE) throw new HookError("no-dialog", pressing.seen.id + " closed before its button was pressed");
            if (state == PRESSED)
            {
                try
                {
                    closed = PanelTestHook.onEdt(() -> !pressing.seen.window.isShowing(), timeout, deadline);
                } catch (HookError e)
                {
                    if (!"edt-timeout".equals(e.code)) throw e;
                    break; // pressed; the EDT was busy (the button's listeners) at the deadline: answered as not closed
                }
                if (closed) break;
            }
            if (remainingMs(deadline) <= 0)
            {
                if (state == QUEUED && pressing.press.compareAndSet(QUEUED, CANCELLED))
                {
                    throw new HookError("edt-timeout", "the EDT did not run the press of \"" + button + "\" within "
                            + timeout + " ms (blocked or busy); it was cancelled and will not happen");
                }
                if (pressing.press.get() == GONE) continue;
                break;
            }
            sleep(Math.min(POLL_MS / 2, Math.max(1, remainingMs(deadline))));
        }
        final Map<String, Object> out = new LinkedHashMap<>(pressing.seen.describe());
        out.put("button", button);
        out.put("closed", closed);
        return out;
    }

    /**
     * EDT. Finds the one matching dialog with an enabled {@code button}, or says why there is none. Only reads: the
     * press is queued by the hook's thread once this has returned in time ({@link #queuePress}).
     */
    private static Found findOpen(Filter f, String button) throws HookError
    {
        final List<Seen> all = open();
        final List<Seen> matching = new ArrayList<>();
        for (Seen s : all) if (f.matches(s)) matching.add(s);
        final List<Seen> with = new ArrayList<>();
        for (Seen s : matching)
        {
            final AbstractButton x = s.button(button);
            if (x != null && x.isEnabled()) with.add(s);
        }
        if (with.size() > 1)
        {
            final List<String> which = new ArrayList<>();
            for (Seen s : with) which.add(s.id + " \"" + s.title + "\"");
            throw new HookError("ambiguous-dialog", with.size() + " open dialogs" + f + " have a button \"" + button
                    + "\": " + which + "; name one with its id (dialog) or narrow title or text");
        }
        if (with.isEmpty())
        {
            if (matching.isEmpty())
            {
                final List<String> open = new ArrayList<>();
                for (Seen s : all) open.add(s.id + " \"" + s.title + "\"");
                return new Found(null, null, null, "no open modal dialog" + f + " (open: " + open + ")", "no-dialog");
            }
            final List<String> labels = new ArrayList<>();
            boolean disabled = false;
            for (Seen s : matching)
            {
                final AbstractButton x = s.button(button);
                disabled |= x != null;
                for (AbstractButton y : s.buttons) labels.add(s.id + ": " + label(y) + (y.isEnabled() ? "" : " (disabled)"));
            }
            return new Found(null, null, null, (disabled ? "the button \"" + button + "\" is disabled" : "no button \""
                    + button + "\"") + " in the open dialog" + (matching.size() == 1 ? "" : "s") + f + " (buttons: "
                    + labels + ")", disabled ? "button-disabled" : "no-button");
        }
        final Seen s = with.get(0);
        final Runnable seam = duringLookup;
        if (seam != null) seam.run();
        return new Found(s, s.button(button), null, null, null);
    }

    /**
     * The hook's thread: queues the press of {@code found}'s button as an EDT task of its own, once the lookup task has
     * returned in time (#243 review: the lookup only reads, so a lookup the hook gave up on never presses anything). The
     * press runs only if it is still {@code QUEUED}: the hook cancels it with a compare-and-set at the deadline.
     */
    private static AtomicInteger queuePress(Found found)
    {
        final Seen s = found.seen;
        final AbstractButton x = found.button;
        final AtomicInteger press = new AtomicInteger(QUEUED);
        final Runnable seam = beforePressQueued;
        if (seam != null) seam.run();
        SwingUtilities.invokeLater(() -> {
            if (!s.window.isShowing() || !x.isShowing() || !x.isEnabled())
            {
                press.compareAndSet(QUEUED, GONE);
                return;
            }
            if (!press.compareAndSet(QUEUED, PRESSED)) return; // cancelled at the deadline: never pressed late
            x.doClick(0);
        });
        return press;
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
