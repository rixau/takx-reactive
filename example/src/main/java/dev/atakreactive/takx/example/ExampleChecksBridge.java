package dev.atakreactive.takx.example;

import dev.atakreactive.takx.runtime.BridgeMethod;

import dev.atakreactive.takx.bridge.PreferencesStore;
import dev.atakreactive.takx.example.truth.TakxTruth;
import gov.takx.api.preferences.IUserPreferenceManager;
import gov.takx.platform.preferences.PreferencesNode;
import jakarta.enterprise.inject.spi.CDI;

import javax.swing.SwingUtilities;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.DoubleSupplier;

/**
 * The page check channel (#11), a custom bridge (#10) the page sees as {@code window.exampleChecks}: the page's
 * check runner ({@code example/web/src/checks/runner.ts}) announces its plan, reports each result as it finishes,
 * then says it is done. WebKit calls these on the JavaFX thread, so they only record what arrived;
 * {@link HeadlessChecks#runPageChecks} reads it. A named public class (WebKit only calls public classes, and TAKX's
 * Jandex indexer refuses an anonymous class declared in a lambda).
 * <p>
 * It also plays atak-reactive's {@code PrefTestReceiver} for the Test page's typed-preference checks
 * ({@link #writeTypedPreferences}, #32 item 5).
 */
public final class ExampleChecksBridge
{
    /** The page's name for it. Not reserved (#10: {@code _takx*}, {@code __takx*}, {@code __atak*}, {@code _atak}). */
    static final String NAME = "exampleChecks";

    /** Checks the page ran and reported, in arrival order, for every run. */
    final List<PageCheckRun.Result> results = new CopyOnWriteArrayList<>();
    /** runId -> the page's plan for it ({@link PageCheckRun#parsePlan}). */
    final Map<String, String> plans = new ConcurrentHashMap<>();
    /** runId -> number of checks the page said it ran. */
    final Map<String, Integer> done = new ConcurrentHashMap<>();
    /** The plugin id whose preference store {@link #writeTypedPreferences} writes: its panel's owner. */
    private final String prefsOwner;

    ExampleChecksBridge()
    {
        this(ExamplePlugin.OWNER);
    }

    ExampleChecksBridge(String prefsOwner)
    {
        this.prefsOwner = prefsOwner;
    }

    /**
     * Moves TAKX's self position (TakxTruth.moveSelf, on the EDT), set by HeadlessChecks for a headless Test page run;
     * null otherwise (#45).
     */
    volatile BiConsumer<Double, Double> selfMover;
    /** TAKX's map scale in metres per pixel (TakxTruth.metresPerPixel, run on the EDT), set like {@link #selfMover}. */
    volatile DoubleSupplier scaleReader;
    /** TAKX's own view of shapes and a non-bridge shape maker (TakxTruth, #48), set like {@link #selfMover}. */
    volatile TakxTruth shapeTruth;

    /** Before a run: one "<id> <deadline ms>" line per check the page will run. */
    @BridgeMethod
    public void checksPlanned(String runId, String plan)
    {
        plans.put(runId, plan == null ? "" : plan);
    }

    /** One result (all strings: WebKit's JS -> Java conversion is then unambiguous). */
    @BridgeMethod
    public void reportCheck(String runId, String id, String status, String detail, String ms)
    {
        long millis;
        try
        {
            millis = Math.round(Double.parseDouble(ms));
        } catch (RuntimeException e)
        {
            millis = 0;
        }
        results.add(new PageCheckRun.Result(runId, id, status, detail, millis));
    }

    /** The page finished the run {@code runId} after reporting {@code count} checks. */
    @BridgeMethod
    public void checksDone(String runId, String count)
    {
        try
        {
            done.put(runId, Integer.parseInt(count));
        } catch (RuntimeException e)
        {
            done.put(runId, -1);
        }
    }

    /** The typed-preference keys and the prefix the Test page reads them under (testPage.ts {@code TYPED}). */
    static final String TYPED_PREFIX = "test.reactive.typed.";

    /**
     * The Test page's typed-preference fixture (testPage.ts {@code typedWriter}): {@code op = "write"} stores
     * {@code test.reactive.typed.{bool,int,long,float,set}} as {@code true}, {@code 42}, {@code 9000000000L},
     * {@code 1.5f} and the string set {@code {"a"}}, typed, through TAKX's own preference API (not the bridge) into
     * the plugin's store, the one {@code getPreference} reads ({@link PreferencesStore}); {@code "clear"} removes them.
     * Queued to the EDT (FIFO with the bridge's reads, so a read after it sees it); returns {@code "true"} for a known
     * op, {@code "false"} otherwise. JavaFX thread.
     */
    @BridgeMethod
    public String writeTypedPreferences(String op)
    {
        final boolean write = "write".equals(op);
        if (!write && !"clear".equals(op)) return "false";
        SwingUtilities.invokeLater(() -> {
            try
            {
                final PreferencesNode store = PreferencesStore.node(CDI.current().select(IUserPreferenceManager.class).get(),
                        prefsOwner);
                if (write)
                {
                    store.put(TYPED_PREFIX + "bool", true);
                    store.put(TYPED_PREFIX + "int", Integer.valueOf(42));
                    store.put(TYPED_PREFIX + "long", Long.valueOf(9_000_000_000L));
                    store.put(TYPED_PREFIX + "float", Float.valueOf(1.5f));
                    store.node(TYPED_PREFIX + "set").putAsValues(new LinkedHashSet<>(List.of("a")));
                } else
                {
                    for (String k : List.of("bool", "int", "long", "float")) store.remove(TYPED_PREFIX + k);
                    store.removeChildNode(TYPED_PREFIX + "set");
                }
            } catch (RuntimeException e)
            {
                ExamplePlugin.log.warn("[example] writeTypedPreferences({}) failed", op, e);
            }
        });
        return "true";
    }

    /**
     * The Test page's {@code selfLocationChanged} check (#45): asks TAKX, not the bridge under test, to move the self
     * position to (lat, lng). Queued to the EDT; returns {@code 'true'} if queued, {@code 'false'} outside a headless
     * run or for invalid input.
     */
    @BridgeMethod
    public String moveSelfLocation(String lat, String lng)
    {
        final BiConsumer<Double, Double> mover = selfMover;
        if (mover == null) return "false";
        final double a;
        final double b;
        try
        {
            a = Double.parseDouble(lat);
            b = Double.parseDouble(lng);
        } catch (RuntimeException e)
        {
            return "false";
        }
        if (!(Math.abs(a) <= 90 && Math.abs(b) <= 180)) return "false";
        SwingUtilities.invokeLater(new MoveSelf(mover, a, b));
        return "true";
    }

    /** {@link #moveSelfLocation}'s EDT task. A named class (Jandex). */
    static final class MoveSelf implements Runnable
    {
        private final BiConsumer<Double, Double> mover;
        private final double lat;
        private final double lng;

        MoveSelf(BiConsumer<Double, Double> mover, double lat, double lng)
        {
            this.mover = mover;
            this.lat = lat;
            this.lng = lng;
        }

        @Override
        public void run()
        {
            mover.accept(lat, lng);
        }
    }

    /**
     * The Test page's {@code pan-to-zoom} check (#45 review round 1): TAKX's own map scale, in metres per pixel, read
     * on the EDT (the JavaFX thread waits up to 2 s, like a bridge read; the EDT never waits on it). {@code 'null'}
     * outside a headless run, without a globe, or on a timeout.
     */
    @BridgeMethod
    public String metresPerPixel()
    {
        final DoubleSupplier reader = scaleReader;
        if (reader == null) return "null";
        final FutureTask<Double> task = new FutureTask<>(new ReadScale(reader));
        SwingUtilities.invokeLater(task);
        try
        {
            final double v = task.get(2, TimeUnit.SECONDS);
            return Double.isFinite(v) && v > 0 ? Double.toString(v) : "null";
        } catch (Exception e)
        {
            task.cancel(false);
            return "null";
        }
    }

    /** {@link #metresPerPixel}'s EDT read. A named class (Jandex). */
    static final class ReadScale implements java.util.concurrent.Callable<Double>
    {
        private final DoubleSupplier reader;

        ReadScale(DoubleSupplier reader)
        {
            this.reader = reader;
        }

        @Override
        public Double call()
        {
            return reader.getAsDouble();
        }
    }

    /** TAKX's map under a uid (TakxTruth.cotTrack, run on the EDT), set like {@link #selfMover} (#49). */
    volatile java.util.function.UnaryOperator<String> cotReader;
    /** TAKX's commo receive entry ({@link CotInjection}), set like {@link #selfMover} (#49). */
    volatile CotInjection cotInjector;

    /**
     * The Test page's {@code cot-resend-moves} check (#49): what TAKX's own map holds under {@code uid}
     * ({@code TakxTruth.cotTrack}), read on the EDT (the JavaFX thread waits up to 2 s, like a bridge read).
     * {@code 'null'} outside a headless run or on a timeout.
     */
    @BridgeMethod
    public String cotTrack(String uid)
    {
        final java.util.function.UnaryOperator<String> reader = cotReader;
        if (reader == null || uid == null) return "null";
        final FutureTask<String> task = new FutureTask<>(new ReadCotTrack(reader, uid));
        SwingUtilities.invokeLater(task);
        try
        {
            final String v = task.get(2, TimeUnit.SECONDS);
            return v == null ? "null" : v;
        } catch (Exception e)
        {
            task.cancel(false);
            return "null";
        }
    }

    /** {@link #cotTrack}'s EDT read. A named class (Jandex). */
    static final class ReadCotTrack implements java.util.concurrent.Callable<String>
    {
        private final java.util.function.UnaryOperator<String> reader;
        private final String uid;

        ReadCotTrack(java.util.function.UnaryOperator<String> reader, String uid)
        {
            this.reader = reader;
            this.uid = uid;
        }

        @Override
        public String call()
        {
            return reader.apply(uid);
        }
    }

    /**
     * The Test page's {@code cot-stream-receives} check (#49): CoT {@code uid} of {@code type} at (lat, lng) arrives as
     * if from the network, through TAKX's commo receive entry ({@link CotInjection}), not the bridge. Nothing is sent.
     * Queued to the EDT; {@code 'true'} if queued, {@code 'false'} outside a headless run or for invalid input.
     */
    @BridgeMethod
    public String receiveCot(String uid, String type, String lat, String lng)
    {
        final CotInjection injector = cotInjector;
        if (injector == null || uid == null || uid.isEmpty() || type == null || type.isEmpty()) return "false";
        final double a;
        final double b;
        try
        {
            a = Double.parseDouble(lat);
            b = Double.parseDouble(lng);
        } catch (RuntimeException e)
        {
            return "false";
        }
        if (!(Math.abs(a) <= 90 && Math.abs(b) <= 180)) return "false";
        SwingUtilities.invokeLater(new ReceiveCot(injector, uid, type, a, b));
        return "true";
    }

    /** {@link #receiveCot}'s EDT task. A named class (Jandex). */
    static final class ReceiveCot implements Runnable
    {
        private final CotInjection injector;
        private final String uid;
        private final String type;
        private final double lat;
        private final double lng;

        ReceiveCot(CotInjection injector, String uid, String type, double lat, double lng)
        {
            this.injector = injector;
            this.uid = uid;
            this.type = type;
            this.lat = lat;
            this.lng = lng;
        }

        @Override
        public void run()
        {
            injector.receive(uid, type, lat, lng);
        }
    }

    /**
     * The Test page's shape checks (#48): the shape map object {@code uid} as TAKX holds it ({@link TakxTruth#shape}),
     * read on the EDT (the JavaFX thread waits up to 2 s, like a bridge read; the EDT never waits on it).
     * {@code 'null'} outside a headless run, for no such shape, or on a timeout.
     */
    @BridgeMethod
    public String shapeTruth(String uid)
    {
        final TakxTruth t = shapeTruth;
        if (t == null || uid == null) return "null";
        final FutureTask<String> task = new FutureTask<>(new ReadShape(t, uid));
        SwingUtilities.invokeLater(task);
        try
        {
            return task.get(2, TimeUnit.SECONDS);
        } catch (Exception e)
        {
            task.cancel(false);
            return "null";
        }
    }

    /** {@link #shapeTruth}'s EDT read. A named class (Jandex). */
    static final class ReadShape implements java.util.concurrent.Callable<String>
    {
        private final TakxTruth truth;
        private final String uid;

        ReadShape(TakxTruth truth, String uid)
        {
            this.truth = truth;
            this.uid = uid;
        }

        @Override
        public String call()
        {
            return truth.shape(uid);
        }
    }

    /**
     * The Test page's foreign-shape check (#48): {@code op = "add"} puts a circle with {@code uid} on the map through
     * TAKX, not the bridge ({@link TakxTruth#addForeignShape}); {@code "add-other"} does the same with
     * {@link #OTHER_PLUGIN}'s owner tag, as another takx-reactive plugin would; {@code "delete"} removes it. Queued to the EDT;
     * {@code 'true'} if queued, {@code 'false'} outside a headless run or for another op.
     */
    @BridgeMethod
    public String foreignShape(String op, String uid)
    {
        final TakxTruth t = shapeTruth;
        if (t == null || uid == null || !("add".equals(op) || "add-other".equals(op) || "delete".equals(op))) return "false";
        SwingUtilities.invokeLater(new ForeignShape(t, op, uid));
        return "true";
    }

    /** The plugin id {@code foreignShape("add-other", ...)} tags its circle with: not this plugin's. */
    static final String OTHER_PLUGIN = "takx-reactive-other-plugin";

    /** {@link #foreignShape}'s EDT task. A named class (Jandex). */
    static final class ForeignShape implements Runnable
    {
        private final TakxTruth truth;
        private final String op;
        private final String uid;

        ForeignShape(TakxTruth truth, String op, String uid)
        {
            this.truth = truth;
            this.op = op;
            this.uid = uid;
        }

        @Override
        public void run()
        {
            try
            {
                if ("delete".equals(op)) truth.deleteForeignShape(uid);
                else truth.addForeignShape(uid, 38.8977, -77.0365, "add-other".equals(op) ? OTHER_PLUGIN : null);
            } catch (RuntimeException e)
            {
                ExamplePlugin.log.warn("[example] foreignShape {} {} failed", op, uid, e);
            }
        }
    }

    /**
     * Ground truth for the demo checks (#137, checks/demo.ts), set by HeadlessChecks for a headless demo run: what
     * {@code what} ({@code preference}, {@code visible}, {@code owned}, {@code group}, {@code inbox}) is in TAKX for
     * {@code arg}, from TakxTruth or the plugin's Java side, never from the bridge. Null otherwise.
     */
    volatile java.util.function.BinaryOperator<String> demoReader;

    /** {@link #demoReader}, run on the EDT (the JavaFX thread waits up to 2 s). {@code 'null'} outside a headless run. */
    @BridgeMethod
    public String demoTruth(String what, String arg)
    {
        final java.util.function.BinaryOperator<String> reader = demoReader;
        if (reader == null || what == null) return "null";
        final FutureTask<String> task = new FutureTask<>(new ReadDemo(reader, what, arg));
        SwingUtilities.invokeLater(task);
        try
        {
            final String v = task.get(2, TimeUnit.SECONDS);
            return v == null ? "null" : v;
        } catch (Exception e)
        {
            task.cancel(false);
            return "null";
        }
    }

    /** {@link #demoTruth}'s EDT read. A named class (Jandex). */
    static final class ReadDemo implements java.util.concurrent.Callable<String>
    {
        private final java.util.function.BinaryOperator<String> reader;
        private final String what;
        private final String arg;

        ReadDemo(java.util.function.BinaryOperator<String> reader, String what, String arg)
        {
            this.reader = reader;
            this.what = what;
            this.arg = arg;
        }

        @Override
        public String call()
        {
            return reader.apply(what, arg);
        }
    }

    /**
     * Test page helper (#46): selects the map item {@code uid} through TAKX itself ({@link MapItemActions}), as a click
     * in TAKX's UI would, so the page can check {@code itemSelected}. {@code ''} deselects. Queued; returns at once.
     */
    @BridgeMethod
    public void selectMapItem(String uid)
    {
        MapItemActions.select(uid);
    }
}
