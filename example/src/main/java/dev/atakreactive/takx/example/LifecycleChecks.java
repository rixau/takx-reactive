package dev.atakreactive.takx.example;

import dev.atakreactive.takx.runtime.ReactiveDocking;
import dev.atakreactive.takx.runtime.ReactivePanel;
import dev.atakreactive.takx.runtime.ReactiveRuntime;
import gov.takx.api.plugin.app.IImmutableAppInstance;
import gov.takx.api.ui.IUISpaceManager;

import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.HierarchyEvent;
import java.awt.event.HierarchyListener;
import java.awt.event.InputEvent;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static dev.atakreactive.takx.example.HeadlessChecks.PAGE_DEADLINE_MS;
import static dev.atakreactive.takx.example.HeadlessChecks.expect;
import static dev.atakreactive.takx.example.HeadlessChecks.hierarchy;
import static dev.atakreactive.takx.example.HeadlessChecks.onEdt;
import static dev.atakreactive.takx.example.HeadlessChecks.waitFor;

/**
 * Panel lifecycle checks in TAKX (#8): each dock state change only pauses and resumes the panel, with exactly one
 * pause per time it leaves the screen and one resume per time it comes back, and the page is never reloaded; ten
 * plugin stop/start cycles leak no WebViews or threads. Dock states are changed through {@link IUISpaceManager}
 * and synthetic events on the panel's own components, never through screen coordinates.
 */
final class LifecycleChecks
{
    private static final int CYCLES = 10;
    private static final String FLAP_OWNER = ExamplePlugin.OWNER + "-flap";
    private static final String URL_LOADER = "URL-Loader-#";

    private final HeadlessChecks hc;
    private final ExamplePlugin plugin;

    LifecycleChecks(HeadlessChecks hc, ExamplePlugin plugin)
    {
        this.hc = hc;
        this.plugin = plugin;
    }

    void run()
    {
        dockStates(ExamplePlugin.currentPanel, ExamplePlugin.currentBridge);
        closeDropdownChecks();
        flap();
        loadWhilePaused();
        stopStartCycles();
    }

    // --- observing a panel

    /** Counts the panel's own showing transitions and records where it went, independently of the runtime. */
    private static final class Watch implements HierarchyListener
    {
        final ReactivePanel panel;
        final long t0 = System.nanoTime();
        final List<String> timeline = new CopyOnWriteArrayList<>();
        volatile boolean lastShowing;
        volatile int shows;
        volatile int hides;
        volatile long lastChange = System.nanoTime();

        Watch(ReactivePanel panel)
        {
            this.panel = panel;
            this.lastShowing = panel.isShowing();
        }

        /** EDT. */
        @Override
        public void hierarchyChanged(HierarchyEvent e)
        {
            if ((e.getChangeFlags() & (HierarchyEvent.SHOWING_CHANGED | HierarchyEvent.PARENT_CHANGED)) == 0) return;
            final boolean s = panel.isShowing();
            if (s != lastShowing)
            {
                lastShowing = s;
                if (s) shows++;
                else hides++;
            }
            lastChange = System.nanoTime();
            timeline.add("+" + (System.nanoTime() - t0) / 1_000_000 + "ms " + (s ? "showing" : "hidden") + " in "
                    + place(panel));
        }
    }

    /** Where a component is: its window and the docking-frames station holding it. EDT. */
    static String place(Component c)
    {
        final Window w = SwingUtilities.getWindowAncestor(c);
        String station = "-";
        for (Component p = c.getParent(); p != null; p = p.getParent())
        {
            final String n = p.getClass().getSimpleName();
            if (n.contains("Station") || n.contains("Flap") || n.contains("Screen"))
            {
                station = n;
                break;
            }
        }
        return (w == null ? "no window" : w.getClass().getSimpleName()) + "/" + station;
    }

    /** True if the component sits in TAKX's main window, false if in a pop-out (or nowhere). EDT. */
    static boolean inMainWindow(Component c)
    {
        final Window w = SwingUtilities.getWindowAncestor(c);
        return w != null && w == JFrame.getFrames()[0];
    }

    /** What one action did to the panel. */
    private record Step(int pauses, int resumes, int hides, int shows, List<String> timeline, boolean showing,
                        boolean paused, String place)
    {
        String summary()
        {
            return "pauses+" + pauses + " resumes+" + resumes + " (hidden " + hides + "x, shown " + shows + "x), "
                    + (showing ? "showing" : "hidden") + (paused ? ", paused" : "") + " in " + place + "; timeline "
                    + timeline;
        }
    }

    /** Runs {@code action} on the EDT and waits until the panel has been still for {@code quietMs}. */
    private static Step step(ReactivePanel p, Watch w, Runnable action, long quietMs) throws Exception
    {
        final int p0 = p.pauseCount();
        final int r0 = p.resumeCount();
        final int h0 = w.hides;
        final int s0 = w.shows;
        final int t0 = w.timeline.size();
        onEdt(() -> {
            action.run();
            return null;
        });
        final long started = System.nanoTime();
        w.lastChange = started;
        waitFor("the dock to settle", () -> System.nanoTime() - w.lastChange > quietMs * 1_000_000L ? true : null,
                10_000);
        final boolean showing = onEdt(p::isShowing);
        final String place = onEdt(() -> place(p));
        return new Step(p.pauseCount() - p0, p.resumeCount() - r0, w.hides - h0, w.shows - s0,
                new ArrayList<>(w.timeline.stream().skip(t0).toList()), showing, p.isPaused(), place);
    }

    /** Pause/resume must match the panel's own hide/show transitions one to one, and follow its showing state. */
    private static void expectConsistent(Step s)
    {
        expect(s.pauses() == s.hides(), "pauses " + s.pauses() + " != hides " + s.hides() + ": " + s.summary());
        expect(s.resumes() == s.shows(), "resumes " + s.resumes() + " != shows " + s.shows() + ": " + s.summary());
        expect(s.paused() == !s.showing(), "paused=" + s.paused() + " while showing=" + s.showing());
    }

    private static String memo(ReactivePanel p, ExampleBridge b, String op, String value) throws Exception
    {
        final int before = b.events.size();
        p.emit(op, value == null ? "{}" : "{\"value\":\"" + value + "\"}");
        return waitFor("the page's memo reply", () -> {
            for (int i = before; i < b.events.size(); i++)
            {
                final String e = b.events.get(i);
                if (e.startsWith("memo ")) return e.substring(5);
            }
            return null;
        }, 10_000);
    }

    /** The page still holds the value set before (so it was never reloaded) and got no new injection. */
    private static String expectSamePage(ReactivePanel p, ExampleBridge b, String value, int injections)
            throws Exception
    {
        final String got = memo(p, b, "memo-get", null);
        expect(got.equals("\"" + value + "\""), "page state lost (reloaded?): memo=" + got);
        expect(p.injections() == injections, "page reloaded: " + p.injections() + " injections, was " + injections);
        return "page state kept";
    }

    private static List<String> visibilityEvents(ExampleBridge b)
    {
        final List<String> v = new ArrayList<>();
        for (String e : b.events) if (e.startsWith(ReactivePanel.VISIBLE_EVENT + " ")) v.add(e.substring(e.indexOf(' ') + 1));
        return v;
    }

    // --- pinned, collapse to the flap button, pop-out

    private void dockStates(ReactivePanel p, ExampleBridge b)
    {
        if (p == null) return;
        final IUISpaceManager ui = plugin.ui();
        final Watch w = new Watch(p);
        final String value = "m-" + System.nanoTime();
        final int[] injections = new int[1];
        hc.check("lifecycle-pinned", () -> {
            onEdt(() -> {
                p.addHierarchyListener(w);
                return null;
            });
            waitFor("the panel showing", () -> onEdt(p::isShowing) ? true : null, PAGE_DEADLINE_MS);
            expect(!p.isPaused(), "pinned and showing, but paused");
            expect(memo(p, b, "memo-set", value).contains(value), "memo not set");
            injections[0] = p.injections();
            return "showing in " + onEdt(() -> place(p)) + ", not paused; startup: paused " + p.pauseCount()
                    + "x, resumed " + p.resumeCount() + "x; page memo set";
        });
        hc.check("lifecycle-collapse-and-show", () -> {
            // hideComponent minimises the pinned panel to its flap button: it leaves the screen.
            final Step hide = step(p, w, () -> ui.hideComponent(p), 700);
            expectConsistent(hide);
            expect(!hide.showing() && hide.paused() && hide.pauses() == 1, "collapse: " + hide.summary());
            // Emitted while paused: queued, and delivered once on show, after dropDownVisible true (#186).
            final long dropped0 = p.eventsDroppedWhilePaused();
            final int before = b.events.size();
            final String marker = "while-paused {\"n\":" + (System.nanoTime() % 1_000_000_000L) + "}";
            p.emit("while-paused", marker.substring("while-paused ".length()));
            Thread.sleep(700);
            expect(b.events.stream().skip(before).noneMatch(e -> e.startsWith("while-paused")),
                    "an event reached the paused page");
            final Step show = step(p, w, () -> ui.showComponent(p), 700);
            expectConsistent(show);
            expect(show.showing() && !show.paused(), "show: " + show.summary());
            waitFor("the queued event on show", () -> b.events.contains(marker) ? true : null, 5_000);
            final String same = expectSamePage(p, b, value, injections[0]); // also lets a second delivery arrive
            final List<String> since = b.events.stream().skip(before).toList();
            final long delivered = since.stream().filter(e -> e.startsWith("while-paused")).count();
            expect(delivered == 1, "the queued event arrived " + delivered + " times: " + since);
            final int visibleAt = since.indexOf(ReactivePanel.VISIBLE_EVENT + " true");
            expect(visibleAt >= 0 && visibleAt < since.indexOf(marker), "the queued event came before dropDownVisible "
                    + "true: " + since);
            expect(p.eventsDroppedWhilePaused() == dropped0, "counted as dropped: " + p.eventsDroppedWhilePaused());
            return "collapse: " + hide.summary() + " | show: " + show.summary() + " | event queued while paused and "
                    + "delivered once after dropDownVisible true, " + same + ", visibility events " + visibilityEvents(b);
        });
        hc.check("lifecycle-popout", () -> {
            final Step out = step(p, w, () -> ui.showExternalizedComponent(p, true), 1_000);
            expectConsistent(out);
            final boolean stayedOut = onEdt(() -> !inMainWindow(p));
            // Clicking into the panel: docking-frames focuses its dockable on a mouse press (no screen position).
            final Step click = step(p, w, () -> press(p), 1_000);
            expectConsistent(click);
            final boolean outAfterClick = onEdt(() -> !inMainWindow(p));
            final Step back = step(p, w, () -> {
                ui.reDockAllExternalizedComponents();
                ui.showComponent(p);
            }, 1_000);
            expectConsistent(back);
            expect(back.showing() && !back.paused(), "re-docked: " + back.summary());
            final String same = expectSamePage(p, b, value, injections[0]);
            return "pop-out: " + out.summary() + " -> " + (stayedOut ? "stayed out" : "snapped back") + " | press: "
                    + click.summary() + " -> " + (outAfterClick ? "still out" : "in main window") + " | re-dock: "
                    + back.summary() + " | " + same;
        });
        hc.check("lifecycle-pinned-again", () -> {
            final String h = onEdt(() -> hierarchy(p));
            expect(onEdt(p::isShowing) && !h.contains("Flap"), "not docked pinned: " + h);
            expect(!p.isDestroyed(), "destroyed by a dock change");
            return "total: paused " + p.pauseCount() + "x, resumed " + p.resumeCount() + "x, hidden " + w.hides
                    + "x, shown " + w.shows + "x; never destroyed; " + h;
        });
    }

    /** A mouse press on the panel's own component, posted to the event queue (as a click inside it would be). */
    private static void press(Component c)
    {
        Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new MouseEvent(c, MouseEvent.MOUSE_PRESSED,
                System.currentTimeMillis(), InputEvent.BUTTON1_DOWN_MASK, Math.max(1, c.getWidth() / 2),
                Math.max(1, c.getHeight() / 2), 1, false, MouseEvent.BUTTON1));
        Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new MouseEvent(c, MouseEvent.MOUSE_RELEASED,
                System.currentTimeMillis(), 0, Math.max(1, c.getWidth() / 2), Math.max(1, c.getHeight() / 2), 1,
                false, MouseEvent.BUTTON1));
    }

    // --- closeDropdown (#52, BHV-HO-21, #29 item 2)

    /** Waits until the JavaFX thread and then the EDT have run everything queued before this call, twice over. */
    private static void drain(ReactivePanel p) throws Exception
    {
        for (int i = 0; i < 2; i++)
        {
            final java.util.concurrent.CountDownLatch fx = new java.util.concurrent.CountDownLatch(1);
            p.runOnFxLater(fx::countDown);
            expect(fx.await(10, java.util.concurrent.TimeUnit.SECONDS), "the JavaFX thread didn't run a task in 10 s");
            onEdt(() -> null);
        }
    }

    /**
     * Calls {@code closeDropdown} as {@code fire} does, waits until the call's EDT task has run, then until the panel
     * has been still for {@code quietMs}, and reports what it did.
     */
    private static Step afterClose(ReactivePanel p, Watch w, java.util.concurrent.Callable<?> fire, long quietMs)
            throws Exception
    {
        final int p0 = p.pauseCount();
        final int r0 = p.resumeCount();
        final int h0 = w.hides;
        final int s0 = w.shows;
        final int t0 = w.timeline.size();
        fire.call();
        drain(p);
        w.lastChange = System.nanoTime();
        waitFor("the dock to settle", () -> System.nanoTime() - w.lastChange > quietMs * 1_000_000L ? true : null,
                10_000);
        final boolean showing = onEdt(p::isShowing);
        final String place = onEdt(() -> place(p));
        return new Step(p.pauseCount() - p0, p.resumeCount() - r0, w.hides - h0, w.shows - s0,
                new ArrayList<>(w.timeline.stream().skip(t0).toList()), showing, p.isPaused(), place);
    }

    /** {@code closeDropdown} the way WebKit calls it: on the JavaFX thread, {@code times} in a row. */
    private static java.util.concurrent.Callable<Object> fromFx(ReactivePanel p, ExampleBridge b, int times)
    {
        return () -> {
            p.runOnFxLater(() -> {
                for (int i = 0; i < times; i++) b.closeDropdown();
            });
            return null;
        };
    }

    /** Brings the panel back pinned and showing after a check. */
    private static void reshow(ReactivePanel p, Watch w, IUISpaceManager ui) throws Exception
    {
        final Step back = step(p, w, () -> {
            ui.reDockAllExternalizedComponents();
            ui.showComponent(p);
        }, 1_000);
        expect(back.showing() && !back.paused(), "could not show the panel again: " + back.summary());
    }

    void closeDropdownChecks()
    {
        final ReactivePanel p = ExamplePlugin.currentPanel;
        final ExampleBridge b = ExamplePlugin.currentBridge;
        if (p == null || b == null) return;
        final IUISpaceManager ui = plugin.ui();
        final Watch w = new Watch(p);
        try
        {
            onEdt(() -> {
                p.addHierarchyListener(w);
                return null;
            });
        } catch (Exception e)
        {
            throw new IllegalStateException(e);
        }
        hc.check("close-dropdown-pinned-twice", () -> {
            waitFor("the panel showing", () -> onEdt(p::isShowing) ? true : null, PAGE_DEADLINE_MS);
            final int acks = (int) b.events.stream().filter(e -> e.startsWith("close-dropdown ")).count();
            // The page calls the SDK's closeDropdown() twice in one task (runtimeProbe.ts), as a double click would.
            final Step close = afterClose(p, w, () -> {
                p.emit("close-dropdown", "{\"times\":2}");
                return waitFor("the page's closeDropdown() calls", () -> b.events.stream()
                        .filter(e -> e.startsWith("close-dropdown ")).count() > acks ? true : null, 10_000);
            }, 1_000);
            expectConsistent(close);
            expect(close.pauses() == 1 && !close.showing() && close.paused(), "twice: " + close.summary());
            expect(!p.isDestroyed(), "closeDropdown destroyed the panel");
            final List<String> vis = visibilityEvents(b);
            final String last = vis.isEmpty() ? "none" : vis.get(vis.size() - 1);
            reshow(p, w, ui);
            return "two calls from the page: " + close.summary() + "; the page's last dropDownVisible before re-show: "
                    + last;
        });
        hc.check("close-dropdown-collapsed", () -> {
            final Step hide = step(p, w, () -> ui.hideComponent(p), 700);
            expect(!hide.showing(), "could not collapse the panel: " + hide.summary());
            final Step close = afterClose(p, w, fromFx(p, b, 2), 1_000);
            expect(close.pauses() == 0 && close.resumes() == 0 && close.hides() == 0 && close.shows() == 0
                    && !close.showing(), "closeDropdown on a collapsed panel changed it: " + close.summary());
            reshow(p, w, ui);
            return "collapsed, then two calls: " + close.summary();
        });
        hc.check("close-dropdown-popped-out", () -> {
            final Step out = step(p, w, () -> ui.showExternalizedComponent(p, true), 1_000);
            expect(out.showing() && onEdt(() -> !inMainWindow(p)), "could not pop the panel out: " + out.summary());
            final Step close = afterClose(p, w, fromFx(p, b, 1), 1_500);
            expectConsistent(close);
            final boolean stillOut = onEdt(() -> !inMainWindow(p));
            // TAKX 5.8's hide/toggle leave an externalized dockable alone (#52):
            // the window stays, nothing churns, and nothing is re-docked.
            expect(close.showing() && stillOut && close.pauses() == 0 && close.resumes() == 0,
                    "popped out: " + close.summary() + (stillOut ? ", still out" : ", re-docked"));
            expect(!p.isDestroyed(), "closeDropdown destroyed the panel");
            reshow(p, w, ui);
            return "popped out, then a call: " + close.summary() + ", still out (TAKX's hide/toggle ignore an externalized panel)";
        });
        try
        {
            onEdt(() -> {
                p.removeHierarchyListener(w);
                return null;
            });
        } catch (Exception e)
        {
            ExamplePlugin.log.warn("[example] could not remove the closeDropdown watch", e);
        }
        closeDropdownFlap();
    }

    /** An auto-hide flap panel: open, closeDropdown; then removed from the UI space; then destroyed. */
    private void closeDropdownFlap()
    {
        final IUISpaceManager ui = plugin.ui();
        final ExampleBridge b = new ExampleBridge(plugin.programEnvironment());
        final ReactivePanel[] fp = new ReactivePanel[1];
        try
        {
            hc.check("close-dropdown-flap", () -> {
                fp[0] = onEdt(() -> ReactivePanel.builder(FLAP_OWNER, ExamplePlugin.class).bridge(b).build());
                final ReactivePanel p = fp[0];
                final Watch w = new Watch(p);
                onEdt(() -> {
                    p.addHierarchyListener(w);
                    return null;
                });
                waitFor("the flap panel's page", () -> b.ready.isEmpty() ? null : true, PAGE_DEADLINE_MS);
                final Step open = step(p, w, () -> ReactiveDocking.dock(ui,
                        ReactiveDocking.descriptor(p, "takx-reactive flap", null).setPinned(false).build(), p), 1_000);
                expect(open.showing() && !open.paused(), "flap open: " + open.summary());
                final Step close = afterClose(p, w, fromFx(p, b, 2), 1_000);
                expectConsistent(close);
                expect(close.pauses() == 1 && close.resumes() == 0 && !close.showing() && close.paused(),
                        "open flap, two calls: " + close.summary());
                // And it opens again as usual.
                final Step reopen = step(p, w, () -> ui.showComponent(p), 1_000);
                expect(reopen.showing() && !reopen.paused(), "flap reopen: " + reopen.summary());
                return "open flap, two calls: " + close.summary() + " | reopened: " + reopen.summary();
            });
            hc.check("close-dropdown-removed-and-destroyed", () -> {
                final ReactivePanel p = fp[0];
                expect(p != null, "no flap panel (close-dropdown-flap failed)");
                onEdt(() -> {
                    ui.removeComponent(p);
                    return null;
                });
                waitFor("the removed panel not showing", () -> onEdt(p::isShowing) ? null : true, 10_000);
                final Watch w = new Watch(p);
                final Step removed = afterClose(p, w, fromFx(p, b, 2), 700);
                expect(!removed.showing() && removed.pauses() == 0 && removed.resumes() == 0,
                        "removed: " + removed.summary());
                onEdt(() -> {
                    p.destroy();
                    return null;
                });
                // After destroy: called directly (a destroyed panel runs no page), it returns and does nothing.
                b.closeDropdown();
                onEdt(() -> null);
                expect(!onEdt(p::isShowing), "a destroyed panel is showing");
                expect(onEdt(() -> ExamplePlugin.currentPanel.isShowing()), "the docked panel was affected");
                return "removed from the UI space: " + removed.summary() + "; destroyed: call returned, nothing shown";
            });
        } finally
        {
            if (fp[0] != null)
            {
                try
                {
                    onEdt(() -> {
                        ui.removeComponent(fp[0]);
                        fp[0].destroy();
                        return null;
                    });
                } catch (Exception e)
                {
                    ExamplePlugin.log.warn("[example] could not remove the flap panel", e);
                }
            }
        }
    }

    // --- an unpinned (auto-hide flap) panel

    private void flap()
    {
        final IUISpaceManager ui = plugin.ui();
        final ExampleBridge b = new ExampleBridge(plugin.programEnvironment());
        final ReactivePanel[] fp = new ReactivePanel[1];
        try
        {
            hc.check("lifecycle-flap", () -> {
                fp[0] = onEdt(() -> ReactivePanel.builder(FLAP_OWNER, ExamplePlugin.class).bridge(b).build());
                final ReactivePanel p = fp[0];
                final Watch w = new Watch(p);
                onEdt(() -> {
                    p.addHierarchyListener(w);
                    return null;
                });
                waitFor("the flap panel's page", () -> b.ready.isEmpty() ? null : true, PAGE_DEADLINE_MS);
                // Docked unpinned: TAKX puts it on a collapsed flap button; showComponent opens the flap.
                final Step open = step(p, w, () -> ReactiveDocking.dock(ui,
                        ReactiveDocking.descriptor(p, "takx-reactive flap", null).setPinned(false).build(), p), 1_000);
                expectConsistent(open);
                expect(open.showing() && !open.paused(), "flap open: " + open.summary());
                final String value = "f-" + System.nanoTime();
                memo(p, b, "memo-set", value);
                final int inj = p.injections();
                // Focus moving to another panel collapses the flap (auto-hide): a press on the pinned panel.
                final Step collapse = step(p, w, () -> press(ExamplePlugin.currentPanel), 1_000);
                expectConsistent(collapse);
                expect(!collapse.showing() && collapse.paused(), "flap collapse: " + collapse.summary());
                final Step reopen = step(p, w, () -> ui.showComponent(p), 1_000);
                expectConsistent(reopen);
                expect(reopen.showing() && !reopen.paused(), "flap reopen: " + reopen.summary());
                final String same = expectSamePage(p, b, value, inj);
                // A click inside an open flap (the spike saw flaps collapse around clicks in the WebView).
                final Step click = step(p, w, () -> press(p), 1_000);
                expectConsistent(click);
                return "open: " + open.summary() + " | collapse: " + collapse.summary() + " | reopen: "
                        + reopen.summary() + " | " + same + " | press inside: " + click.summary()
                        + " | visibility events " + visibilityEvents(b);
            });
        } finally
        {
            if (fp[0] != null)
            {
                try
                {
                    onEdt(() -> {
                        ui.removeComponent(fp[0]);
                        fp[0].destroy();
                        return null;
                    });
                } catch (Exception e)
                {
                    ExamplePlugin.log.warn("[example] could not remove the flap panel", e);
                }
            }
        }
    }

    // --- a page that loads while the panel is paused

    /**
     * The example's real bundle runs after JavaFX reports the load in TAKX, so a state pushed at load time would be
     * lost. The page reads it from window._takxPanel at startup instead; it must say "not visible" for a panel the
     * host paused before it loaded, and get {@code dropDownVisible true} when the host resumes it.
     */
    private void loadWhilePaused()
    {
        final IUISpaceManager ui = plugin.ui();
        final ExampleBridge b = new ExampleBridge(plugin.programEnvironment());
        final ReactivePanel[] lp = new ReactivePanel[1];
        try
        {
            hc.check("lifecycle-load-while-paused", () -> {
                // The docked panel's page may start during TAKX's docking churn (flap, then pinned) and read false;
                // what must hold is that its startup read plus the events after it end at the panel's state.
                final ReactivePanel main = ExamplePlugin.currentPanel;
                final ExampleBridge mainBridge = ExamplePlugin.currentBridge;
                final String mainState = waitFor("the docked page's view to match the panel", () -> {
                    final Boolean page = pageVisible(mainBridge);
                    return page != null && page == !main.isPaused() ? describe(mainBridge) : null;
                }, 5_000);
                lp[0] = onEdt(() -> {
                    final ReactivePanel p = ReactivePanel.builder(FLAP_OWNER, ExamplePlugin.class).bridge(b).build();
                    p.pause();
                    ReactiveDocking.dock(ui, ReactiveDocking.descriptor(p, "takx-reactive paused", null)
                            .setPinned(false).build(), p);
                    return p;
                });
                final ReactivePanel p = lp[0];
                final String ready = waitFor("the paused panel's page", () -> b.ready.isEmpty() ? null : b.ready.get(0),
                        PAGE_DEADLINE_MS);
                expect(p.isPaused(), "not paused");
                expect(ready.contains("\"visible\":false"), "a page loaded while paused read " + ready);
                final boolean showing = onEdt(p::isShowing);
                onEdt(() -> {
                    p.resume();
                    ui.showComponent(p);
                    return null;
                });
                waitFor("the page's view to be visible after resume", () -> Boolean.TRUE.equals(pageVisible(b))
                        && !p.isPaused() ? true : null, 10_000);
                return "docked panel's page: " + mainState + ", panel paused=" + main.isPaused()
                        + " | panel paused by the host before loading (showing=" + showing + "): " + describe(b)
                        + ", after resume() paused=" + p.isPaused();
            });
        } finally
        {
            if (lp[0] != null)
            {
                try
                {
                    onEdt(() -> {
                        ui.removeComponent(lp[0]);
                        lp[0].destroy();
                        return null;
                    });
                } catch (Exception e)
                {
                    ExamplePlugin.log.warn("[example] could not remove the paused panel", e);
                }
            }
        }
    }

    /** The page's view of its visibility: its startup read, then every dropDownVisible after it. Null if unknown. */
    private static Boolean pageVisible(ExampleBridge b)
    {
        if (b.ready.isEmpty()) return null;
        final List<String> events = visibilityEvents(b);
        if (!events.isEmpty()) return Boolean.valueOf(events.get(events.size() - 1));
        final String r = b.ready.get(0);
        return r.contains("\"visible\":true") ? Boolean.TRUE : r.contains("\"visible\":false") ? Boolean.FALSE : null;
    }

    private static String describe(ExampleBridge b)
    {
        final String r = b.ready.get(0);
        return "read visible=" + (r.contains("\"visible\":true") ? "true" : r.contains("\"visible\":false") ? "false" : "?")
                + " at startup, then events " + visibilityEvents(b);
    }

    // --- ten stop/start cycles

    private record Sample(int cycle, int liveWebViews, int openPanels, int threads, String place)
    {
    }

    private void stopStartCycles()
    {
        hc.check("lifecycle-stop-start-x" + CYCLES, () -> {
            final IImmutableAppInstance app = plugin.appInstance();
            expect(app != null, "no app instance");
            final List<Sample> samples = new ArrayList<>();
            Map<String, Integer> secondThreads = null;
            Map<String, Integer> lastThreads = null;
            for (int i = 1; i <= CYCLES; i++)
            {
                final ReactivePanel before = ExamplePlugin.currentPanel;
                app.stop();
                waitFor("cycle " + i + ": panel removed", () -> ExamplePlugin.currentPanel == null ? true : null, 15_000);
                expect(before == null || before.isDestroyed(), "cycle " + i + ": stop() did not destroy the panel");
                app.start();
                final ReactivePanel p = waitFor("cycle " + i + ": new panel", () -> {
                    final ReactivePanel n = ExamplePlugin.currentPanel;
                    return n != null && n != before ? n : null;
                }, PAGE_DEADLINE_MS);
                final ExampleBridge b = ExamplePlugin.currentBridge;
                waitFor("cycle " + i + ": page ready", () -> b.ready.isEmpty() ? null : true, PAGE_DEADLINE_MS);
                waitFor("cycle " + i + ": docked and showing", () -> onEdt(p::isShowing) ? true : null, PAGE_DEADLINE_MS);
                final String h = onEdt(() -> hierarchy(p));
                expect(!h.contains("Flap"), "cycle " + i + ": came back as a flap: " + h);
                // Destroyed panels' WebViews must be collectable: wait for a GC to clear them.
                waitFor("cycle " + i + ": live WebViews == open panels", () -> {
                    System.gc();
                    return ReactiveRuntime.liveWebViews() <= ReactiveRuntime.openPanels() ? true : null;
                }, 15_000);
                // Destroyed panels must drop their custom bridges too (#10): only the new panel's is reachable.
                waitFor("cycle " + i + ": one reachable custom bridge", () -> {
                    System.gc();
                    return ExampleCustomBridge.reachable(ExamplePlugin.MAIN_CUSTOM_BRIDGE) == 1 ? true : null;
                }, 15_000);
                final Map<String, Integer> threads = threadGroups();
                if (i == 2) secondThreads = threads;
                lastThreads = threads;
                samples.add(new Sample(i, ReactiveRuntime.liveWebViews(), ReactiveRuntime.openPanels(),
                        total(threads) - threads.getOrDefault(URL_LOADER, 0), onEdt(() -> place(p))));
                ExamplePlugin.log.info("[example] cycle {}: liveWebViews={} openPanels={} threads={} ({})", i,
                        samples.get(i - 1).liveWebViews(), samples.get(i - 1).openPanels(), total(threads),
                        samples.get(i - 1).place());
            }
            final Sample first = samples.get(0);
            final Sample last = samples.get(samples.size() - 1);
            expect(last.openPanels() == first.openPanels(), "open panels grew: " + samples);
            expect(last.liveWebViews() <= first.liveWebViews(), "live WebViews grew: " + samples);
            // Cycle 1 still has startup threads that end soon after; compare from cycle 2. WebKit's URL-Loader pool
            // (javafx.web NetworkContext: at most 20 threads, 10 s keep-alive, idle core threads time out) grows to
            // its cap under load, so it is left out here and shown to drain afterwards.
            final List<String> grew = new ArrayList<>();
            for (Map.Entry<String, Integer> e : lastThreads.entrySet())
            {
                final int was = secondThreads.getOrDefault(e.getKey(), 0);
                if (e.getValue() > was && !e.getKey().equals(URL_LOADER)) grew.add(e.getKey() + " " + was + "->" + e.getValue());
            }
            final int steady2 = total(secondThreads) - secondThreads.getOrDefault(URL_LOADER, 0);
            final int steady10 = total(lastThreads) - lastThreads.getOrDefault(URL_LOADER, 0);
            expect(steady10 <= steady2 + 2, "threads grew from " + steady2 + " to " + steady10 + ": " + grew);
            expect(grew.stream().noneMatch(g -> g.contains("takx-reactive") || g.contains("JavaFX")
                    || g.contains("WebKit") || g.contains("Disposer")), "runtime threads grew: " + grew);
            final int loadersPeak = lastThreads.getOrDefault(URL_LOADER, 0);
            expect(loadersPeak <= 20, loadersPeak + " URL-Loader threads");
            final int loadersBefore = secondThreads.getOrDefault(URL_LOADER, 0);
            final int loadersAfter = waitFor("URL-Loader threads to idle out to " + loadersBefore, () -> {
                final int n = threadGroups().getOrDefault(URL_LOADER, 0);
                return n <= loadersBefore ? n : null;
            }, 20_000);
            final StringBuilder sb = new StringBuilder();
            for (Sample s : samples)
            {
                sb.append(" #").append(s.cycle()).append(" webviews=").append(s.liveWebViews()).append(" panels=")
                        .append(s.openPanels()).append(" threads=").append(s.threads());
            }
            return CYCLES + " stop/start cycles, pinned every time, 1 reachable custom bridge after each;" + sb + "; threads without URL-Loader: cycle 2 "
                    + steady2 + " -> cycle " + CYCLES + " " + steady10 + (grew.isEmpty() ? "" : " (grew: " + grew + ")")
                    + "; URL-Loader pool " + loadersBefore + " at cycle 2, " + loadersPeak + " at cycle " + CYCLES
                    + " (cap 20), " + loadersAfter + " after idling";
        });
    }

    /** Live threads by name with digits collapsed, e.g. {@code pool-#-thread-#}. */
    private static Map<String, Integer> threadGroups()
    {
        final Map<String, Integer> m = new TreeMap<>();
        for (Thread t : Thread.getAllStackTraces().keySet())
        {
            if (t.isAlive()) m.merge(t.getName().replaceAll("\\d+", "#"), 1, Integer::sum);
        }
        return m;
    }

    private static int total(Map<String, Integer> m)
    {
        return m.values().stream().mapToInt(Integer::intValue).sum();
    }

    // --- pop-out diagnosis (check set "popout"): #8

    /**
     * Why a popped-out panel re-docks: the same pop-out for a pinned and an unpinned ReactivePanel, and for a plain
     * Swing panel (no JavaFX) pinned and unpinned. Each is popped out, then gets a mouse press like a click inside it.
     */
    void popoutDiagnosis()
    {
        final IUISpaceManager ui = plugin.ui();
        diagnose(ui, "popout-plain-swing-pinned", plainPanel("pinned"), true);
        diagnose(ui, "popout-plain-swing-unpinned", plainPanel("unpinned"), false);
        final ReactivePanel unpinned;
        try
        {
            unpinned = onEdt(() -> ReactivePanel.builder(FLAP_OWNER, ExamplePlugin.class).bridge(new ExampleBridge(plugin.programEnvironment()))
                    .build());
        } catch (Exception e)
        {
            hc.check("popout-reactive-unpinned", () -> {
                throw new AssertionError("could not build the panel: " + e);
            });
            return;
        }
        diagnose(ui, "popout-reactive-unpinned", unpinned, false);
        // The example's own panel, docked pinned at startup.
        hc.check("popout-reactive-pinned", () -> {
            final ReactivePanel p = ExamplePlugin.currentPanel;
            return observe(ui, p, null, false);
        });
    }

    private static JPanel plainPanel(String what)
    {
        try
        {
            return onEdt(() -> {
                final JPanel p = new JPanel(new BorderLayout());
                p.add(new JLabel("plain Swing panel (" + what + ")"), BorderLayout.CENTER);
                p.setPreferredSize(new Dimension(300, 400));
                return p;
            });
        } catch (Exception e)
        {
            throw new IllegalStateException(e);
        }
    }

    private void diagnose(IUISpaceManager ui, String id, JPanel panel, boolean pinned)
    {
        hc.check(id, () -> {
            try
            {
                return observe(ui, panel, id, pinned);
            } finally
            {
                onEdt(() -> {
                    ui.removeComponent(panel);
                    if (panel instanceof ReactivePanel rp) rp.destroy();
                    return null;
                });
            }
        });
    }

    /** Docks (unless {@code title} is null: already docked), pops out, presses, and reports where it ended up. */
    private static String observe(IUISpaceManager ui, JPanel panel, String title, boolean pinned) throws Exception
    {
        final List<String> timeline = new CopyOnWriteArrayList<>();
        final long t0 = System.nanoTime();
        final HierarchyListener l = e -> {
            if ((e.getChangeFlags() & (HierarchyEvent.SHOWING_CHANGED | HierarchyEvent.PARENT_CHANGED)) != 0)
            {
                timeline.add("+" + (System.nanoTime() - t0) / 1_000_000 + "ms " + (panel.isShowing() ? "showing" : "hidden")
                        + " in " + place(panel));
            }
        };
        if (title != null)
        {
            onEdt(() -> {
                ui.addComponent(new gov.takx.platform.ui.ComponentDescriptorBuilder(panel, title).setPinned(pinned)
                        .setComponentPosition(gov.takx.api.ui.ComponentPosition.RIGHT)
                        .setExternalizedRect(new Rectangle(160, 160, 360, 480)).build(), panel);
                ui.showComponent(panel);
                return null;
            });
            waitFor(title + " showing", () -> onEdt(panel::isShowing) ? true : null, 15_000);
            Thread.sleep(800); // let the pinned dock settle (TAKX pins a panel on its first focus)
        }
        final String docked = onEdt(() -> place(panel));
        onEdt(() -> {
            panel.addHierarchyListener(l);
            ui.showExternalizedComponent(panel, true);
            return null;
        });
        Thread.sleep(1_000);
        final String afterPopout = onEdt(() -> place(panel));
        final boolean outAfterPopout = onEdt(() -> !inMainWindow(panel));
        onEdt(() -> {
            press(panel);
            return null;
        });
        Thread.sleep(1_000);
        final String afterPress = onEdt(() -> place(panel));
        final boolean outAfterPress = onEdt(() -> !inMainWindow(panel));
        final String tl = String.valueOf(timeline);
        final String counts = panel instanceof ReactivePanel rp
                ? "; ReactivePanel paused " + rp.pauseCount() + "x, resumed " + rp.resumeCount() + "x in total" : "";
        onEdt(() -> {
            panel.removeHierarchyListener(l);
            ui.reDockAllExternalizedComponents();
            ui.showComponent(panel);
            return null;
        });
        Thread.sleep(500);
        return "docked in " + docked + "; after pop-out " + (outAfterPopout ? "OUT" : "BACK") + " (" + afterPopout
                + "); after a press inside " + (outAfterPress ? "OUT" : "BACK") + " (" + afterPress + ")" + counts + "; timeline "
                + tl;
    }
}
