package dev.atakreactive.takx.runtime;

import javafx.application.Platform;

import javax.swing.SwingUtilities;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TAKX's plugin jars, for a plugin that installs or updates plugins (a store) (#229, #153): the calling plugin's own
 * jar, the jars TAKX has deployed, and hot-loading jars the plugin put in TAKX's {@code plugins/} folder, through
 * TAKX's own load call. One maintained copy of the reflection into TAKX's internals, in the runtime, so that a store
 * doesn't carry its own and a takx-reactive release can fix it when TAKX's internals move (a plugin gets the fix when
 * it is rebuilt on that release: since 0.3 each plugin bundles its own runtime, #298).
 *
 * <h2>Threads</h2>
 * Every method throws {@link IllegalStateException} when called on the EDT or the JavaFX thread. Call it from a
 * thread of your own (an executor of your plugin's):
 * <ul>
 * <li>Never from a synchronous bridge method: those run on the JavaFX thread. From an async bridge method (#189) it is
 * allowed, but {@link #load} ties up one of the plugin's bridge executor threads until it returns (see below).</li>
 * <li>TAKX's lookups run on the EDT, and the calling thread waits for them for at most {@link #LOOKUP_TIMEOUT}
 * ({@link EdtTimeoutException} after that).</li>
 * </ul>
 *
 * <h2>TAKX's consent dialog</h2>
 * {@link #load} only ever calls TAKX's own hot-load ({@code loadPluginJars}), on the EDT, the way TAKX's drag-and-drop
 * import does. For a new app plugin without an auto-start preference, TAKX then shows its modal "start these
 * plugins?" dialog, and its call returns only once a person answers it. What that means for a caller:
 * <ul>
 * <li>The calling thread is held until the dialog is answered or the caller's timeout passes; on timeout
 * {@code load} returns {@link Status#PENDING} and the dialog stays open (nothing cancels it). The final result
 * arrives through {@link LoadResult#later()}.</li>
 * <li>While the dialog is open the EDT runs the dialog's nested event loop. Don't hold a lock the EDT needs (anything
 * your Swing code or TAKX's listeners take) while calling {@code load}, and don't wait on the EDT for its result.</li>
 * <li>Only one load runs at a time. A second one waits for the first for at most its own timeout, then is
 * {@link Status#REFUSED}.</li>
 * <li>This API never answers, suppresses or skips the dialog, never writes TAKX's auto-start preferences and never
 * starts a plugin itself: TAKX's consent stays TAKX's. A "no" leaves the plugin deployed but not started
 * ({@link Status#LOADED_NOT_STARTED}).</li>
 * <li>TAKX doesn't remember a plugin started from that dialog across a restart; only its auto-start preferences do
 * (#76). After a restart the person starts it again from TAKX's Plugins panel.</li>
 * </ul>
 *
 * <h2>What {@code load} refuses</h2>
 * Without calling TAKX, and with the reason in {@link LoadResult#reason()}:
 * <ul>
 * <li>a path that isn't a regular {@code .jar} file directly in TAKX's {@code plugins/} folder
 * ({@code user.dir/plugins}, compared by real path), or is a symbolic link;</li>
 * <li>a takx-reactive runtime that no plugin build relocated, by name ({@code plugin.takx-reactive-runtime*},
 * {@code takx-runtime*}) or by content (a class under {@code dev/atakreactive/takx/runtime/}, whatever the jar is
 * called): a 0.1/0.2 shared runtime, which would bring a second OpenJFX beside the JavaFX host, or the 0.3 runtime
 * library, which isn't a TAKX plugin. Since 0.3 each plugin bundles its own runtime, relocated; plugins that need a
 * shared runtime are rebuilt on 0.3 (#298, #371);</li>
 * <li>the JavaFX host, by name ({@code plugin.takx-reactive-javafx*}, {@code takx-javafx-<v>.jar}) or by content (a
 * class under {@code dev/atakreactive/takx/javafx/}): it is installed with {@code takx-reactive install-runtime} and a
 * restart (#301, #307);</li>
 * <li>more than {@link #MAX_JARS} jars, or more than {@link #MAX_LOAD_BYTES} (256 MiB) in all: each jar is hashed
 * again on the EDT, and TAKX's window doesn't respond while it is;</li>
 * <li>a jar whose bytes changed between the checks and TAKX's load (it is hashed again on the EDT just before);</li>
 * <li>a jar whose TAKX module name (its file name up to the first {@code -<digit>}) is a prefix of, or has as a
 * prefix, the module name of a jar TAKX has already deployed, or of another jar in the same call:
 * {@code @PluginDependency} matches modules by prefix, so the jar could be taken for another plugin
 * ({@link Status#REFUSED});</li>
 * <li>a new version of a module that is already loaded, including the caller's own: TAKX can't unload a module, so a
 * new version only takes effect after TAKX restarts ({@link Status#RESTART_REQUIRED}). Remove the old jar from
 * {@code plugins/} before that restart, or TAKX finds both.</li>
 * </ul>
 * Every load is logged: the calling class and its jar, each jar's name and sha256, and the outcome.
 *
 * <h2>Not page API, not a sandbox</h2>
 * This class has no bridge methods. Never let a page choose a jar path, a URL to download from, or whether to load:
 * the plugin decides, from its own record of what it installed. Java plugins share one JVM, so this is no sandbox
 * against a hostile plugin; it only adds no capability TAKX doesn't already gate.
 *
 * <h2>When TAKX changes</h2>
 * TAKX's plugin module manager isn't public API. If its interface, a method or its CDI bean is missing, the methods
 * fail closed with {@link InternalsMissingException} naming what is missing; {@link #ownJar} still answers from the
 * class's code source.
 */
public final class TakxPlugins
{
    /** The longest the calling thread waits for one of TAKX's lookups on the EDT. */
    public static final Duration LOOKUP_TIMEOUT = Duration.ofSeconds(5);
    /** The most jars one {@link #load} takes. */
    public static final int MAX_JARS = 32;
    /**
     * The most bytes, all jars together, one {@link #load} takes: 256 MiB. Each jar is hashed again on the EDT right
     * before TAKX's load (so the sha256 is that of the bytes TAKX gets), and TAKX's window doesn't respond meanwhile; this
     * bounds that time. A larger load is {@link Status#REFUSED} before anything is hashed; split it, or place the jars
     * and let TAKX pick them up at its next start.
     */
    public static final long MAX_LOAD_BYTES = 256L << 20;

    private static final String FX_THREAD = "JavaFX Application Thread";

    /** What a {@link #load} came to. */
    public enum Status
    {
        /** Deployed, and every app plugin it added runs (the person said yes to TAKX's dialog). */
        LOADED_STARTED,
        /** Deployed, but an app plugin it added doesn't run: the person said no, or it failed to start. */
        LOADED_NOT_STARTED,
        /** Deployed, and it added no app plugin (a library), or TAKX's app list couldn't be read. */
        LOADED,
        /** The caller's timeout passed first; TAKX's dialog may still be open. See {@link LoadResult#later()}. */
        PENDING,
        /** Refused before TAKX was called; see {@link LoadResult#reason()}. */
        REFUSED,
        /** A version of the module is already loaded: the jar takes effect after TAKX restarts. TAKX wasn't called. */
        RESTART_REQUIRED,
        /** TAKX was called (or its internals were missing) and didn't deploy every jar; see the reason and TAKX's log. */
        FAILED
    }

    /**
     * One jar of a load: where it is, its sha256 (read on the caller's thread and read again on the EDT right before
     * TAKX's load, which is refused if they differ), and whether TAKX deployed it.
     */
    public record Jar(Path path, String sha256, boolean loaded)
    {
    }

    /** An app plugin a load added: TAKX's name, family, type and version for it, and whether it runs. */
    public record App(String name, String family, String type, String version, boolean running)
    {
    }

    /** The outcome of {@link #load}. */
    public static final class LoadResult
    {
        private final Status status;
        private final String reason;
        private final List<Jar> jars;
        private final List<App> apps;
        private final CompletionStage<LoadResult> later;

        LoadResult(Status status, String reason, List<Jar> jars, List<App> apps, CompletionStage<LoadResult> later)
        {
            this.status = status;
            this.reason = reason;
            this.jars = List.copyOf(jars);
            this.apps = List.copyOf(apps);
            this.later = later != null ? later : CompletableFuture.completedFuture(this);
        }

        public Status status()
        {
            return status;
        }

        /** Why, for every status but the {@code LOADED*} ones (for those it may be null). */
        public String reason()
        {
            return reason;
        }

        public List<Jar> jars()
        {
            return jars;
        }

        /** The app plugins the load added (empty unless a {@code LOADED*} status). */
        public List<App> apps()
        {
            return apps;
        }

        /**
         * The final result: this one, unless {@link Status#PENDING}, when it completes once TAKX's call returns (the
         * dialog answered). It completes on the EDT: hand any slow work to your own thread.
         */
        public CompletionStage<LoadResult> later()
        {
            return later;
        }

        @Override
        public String toString()
        {
            return status + (reason == null ? "" : " (" + reason + ")") + " " + jars + (apps.isEmpty() ? "" : " " + apps);
        }
    }

    /** TAKX's plugin internals this class needs (an interface, a method or a CDI bean) aren't there. */
    public static final class InternalsMissingException extends RuntimeException
    {
        private final String missing;

        public InternalsMissingException(String missing)
        {
            this(missing, null);
        }

        public InternalsMissingException(String missing, Throwable cause)
        {
            super("TAKX's plugin internals moved: missing " + missing + "; a newer takx-reactive runtime may support "
                    + "this TAKX", cause);
            this.missing = missing;
        }

        /** What is missing. */
        public String missing()
        {
            return missing;
        }
    }

    /** One of TAKX's lookups got no answer from the EDT in time (it was busy, or a modal dialog held it). */
    public static final class EdtTimeoutException extends RuntimeException
    {
        EdtTimeoutException(String message)
        {
            super(message);
        }
    }

    /**
     * The jar {@code pluginClass} runs from: the jar of TAKX's deployment for its class loader, else the last
     * {@code *.jar} of its code source ({@code file:}, {@code jar:} or {@code vfs:}; a {@code vfs:} one is looked up
     * by name in TAKX's {@code plugins/} folder). Empty if neither says. Never on the EDT or JavaFX thread.
     */
    public static Optional<Path> ownJar(Class<?> pluginClass)
    {
        return instance().ownJarOf(pluginClass);
    }

    /**
     * The jars TAKX has deployed (its known deployments), including the runtime's and the caller's. Never on the EDT or
     * JavaFX thread.
     *
     * @throws InternalsMissingException if TAKX's module manager can't be reached
     * @throws EdtTimeoutException if the EDT didn't answer within {@link #LOOKUP_TIMEOUT}
     */
    public static List<Path> deployedJars()
    {
        return instance().deployed();
    }

    /** {@link #load(List, Duration)} of one jar. */
    public static LoadResult load(Path jar, Duration timeout)
    {
        return load(Collections.singletonList(jar), timeout);
    }

    /**
     * Hot-loads {@code jars}, which the caller put in TAKX's {@code plugins/} folder, through TAKX's own load call (see
     * the class comment for what it refuses and what TAKX's consent dialog means for the calling thread). Waits for
     * TAKX for at most {@code timeout}, then returns {@link Status#PENDING}. Never on the EDT or JavaFX thread, and
     * never from a synchronous bridge method. A loaded version can't be replaced without a TAKX restart.
     */
    public static LoadResult load(List<Path> jars, Duration timeout)
    {
        return instance().loadJars(jars, timeout);
    }

    // ------------------------------------------------------------------------------------------------ the engine

    /** How {@link TakxPlugins} reaches TAKX and the UI threads; replaced by fakes in tests. */
    record Seams(BooleanSupplier onEdt, BooleanSupplier onFx, Executor edt, Function<ClassLoader, TakxPluginsHost> host,
                 Supplier<Path> pluginsDir, Duration lookupTimeout)
    {
    }

    private static volatile TakxPlugins instance;

    private static TakxPlugins instance()
    {
        TakxPlugins i = instance;
        if (i != null) return i;
        synchronized (TakxPlugins.class)
        {
            if (instance == null) instance = new TakxPlugins(realSeams());
            return instance;
        }
    }

    static Seams realSeams()
    {
        return new Seams(SwingUtilities::isEventDispatchThread, TakxPlugins::onFxThread, SwingUtilities::invokeLater,
                TakxPlugins::realHost, () -> Path.of(System.getProperty("user.dir"), "plugins"), LOOKUP_TIMEOUT);
    }

    /**
     * The JavaFX thread, without starting JavaFX: its fixed thread name, or JavaFX's own answer once the runtime has
     * started JavaFX (asking JavaFX before that would create its toolkit).
     */
    static boolean onFxThread()
    {
        if (FX_THREAD.equals(Thread.currentThread().getName())) return true;
        if (!ReactiveRuntime.initialized()) return false;
        try
        {
            return Platform.isFxApplicationThread();
        } catch (RuntimeException | LinkageError e)
        {
            return false;
        }
    }

    private static TakxPluginsHost realHost(ClassLoader callerLoader)
    {
        try
        {
            return TakxPluginsCdi.create(callerLoader);
        } catch (LinkageError e)
        {
            throw new InternalsMissingException("TAKX's CDI or plugin API classes", e);
        }
    }

    private final Seams seams;
    private final Semaphore oneLoad = new Semaphore(1);
    /** Tests only: runs on the caller's thread after the first size count of a load, before the jars are hashed. */
    volatile Runnable afterFirstCount;
    private volatile TakxPluginsHost host; // set on the EDT

    TakxPlugins(Seams seams)
    {
        this.seams = seams;
    }

    private void refuseUiThreads(String what)
    {
        if (seams.onEdt().getAsBoolean())
        {
            throw new IllegalStateException("TakxPlugins." + what + " can't run on the EDT: TAKX's lookups and dialog "
                    + "need it. Call it from a thread of your own.");
        }
        if (seams.onFx().getAsBoolean())
        {
            throw new IllegalStateException("TakxPlugins." + what + " can't run on the JavaFX thread (a synchronous "
                    + "bridge method): it waits on the EDT. Call it from a thread of your own.");
        }
    }

    /** EDT only. */
    private TakxPluginsHost host(ClassLoader callerLoader)
    {
        TakxPluginsHost h = host;
        if (h == null)
        {
            h = seams.host().apply(callerLoader);
            host = h;
        }
        return h;
    }

    /** Runs {@code call} on the EDT and waits for it at most the lookup timeout. */
    private <T> T onEdt(String what, Callable<T> call)
    {
        final FutureTask<T> task = new FutureTask<>(call);
        seams.edt().execute(task);
        final long ms = seams.lookupTimeout().toMillis();
        try
        {
            return task.get(ms, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e)
        {
            task.cancel(false);
            throw new EdtTimeoutException("TakxPlugins." + what + ": the EDT didn't answer within " + ms + " ms (it is "
                    + "busy, or a modal dialog holds it)");
        } catch (InterruptedException e)
        {
            task.cancel(false);
            Thread.currentThread().interrupt();
            throw new EdtTimeoutException("TakxPlugins." + what + ": interrupted while waiting for the EDT");
        } catch (ExecutionException e)
        {
            final Throwable c = e.getCause();
            if (c instanceof RuntimeException re) throw re;
            if (c instanceof Error err) throw err;
            throw new IllegalStateException(c);
        }
    }

    Optional<Path> ownJarOf(Class<?> pluginClass)
    {
        refuseUiThreads("ownJar");
        Objects.requireNonNull(pluginClass, "pluginClass");
        try
        {
            final Optional<File> f = onEdt("ownJar",
                    () -> host(pluginClass.getClassLoader()).deploymentJarFor(pluginClass.getClassLoader()));
            if (f.isPresent()) return Optional.of(f.get().toPath().toAbsolutePath().normalize());
        } catch (InternalsMissingException | EdtTimeoutException e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] TakxPlugins.ownJar({}): {}; answering from its code source",
                    pluginClass.getName(), e.getMessage());
        } catch (RuntimeException e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] TakxPlugins.ownJar({}): TAKX's lookup failed; answering from its "
                    + "code source", pluginClass.getName(), e);
        }
        return codeSourceJar(pluginClass, seams.pluginsDir().get());
    }

    List<Path> deployed()
    {
        refuseUiThreads("deployedJars");
        final ClassLoader caller = callerLoader();
        final List<File> files = onEdt("deployedJars", () -> host(caller).deployedJars());
        final List<Path> out = new ArrayList<>(files.size());
        for (File f : files) out.add(f.toPath().toAbsolutePath().normalize());
        return Collections.unmodifiableList(out);
    }

    /** The last {@code *.jar} path segment of a URL ({@code file:}, {@code jar:file:...!/}, {@code vfs:}), or null. */
    static String jarNameIn(String url)
    {
        final Matcher m = JAR_SEGMENT.matcher(url);
        String last = null;
        while (m.find()) last = m.group(1);
        return last;
    }

    private static final Pattern JAR_SEGMENT = Pattern.compile("([^/!\\\\]+\\.jar)(?=$|[!/])");

    /** {@code c}'s jar from its code source: a {@code file:} jar itself, else the named jar in {@code pluginsDir}. */
    static Optional<Path> codeSourceJar(Class<?> c, Path pluginsDir)
    {
        try
        {
            final CodeSource cs = c.getProtectionDomain().getCodeSource();
            final URL location = cs == null ? null : cs.getLocation();
            return location == null ? Optional.empty() : jarAt(location.toString(), pluginsDir);
        } catch (RuntimeException e)
        {
            return Optional.empty();
        }
    }

    /** The jar a code source location names: a {@code file:} (or {@code jar:file:}) jar that exists, else the last
     * {@code *.jar} segment's name in {@code pluginsDir} if it is there ({@code vfs:} locations). */
    static Optional<Path> jarAt(String location, Path pluginsDir)
    {
        try
        {
            String s = location;
            if (s.startsWith("jar:")) s = s.substring(4);
            final int bang = s.indexOf("!/");
            if (bang >= 0) s = s.substring(0, bang);
            if (s.startsWith("file:") && s.endsWith(".jar"))
            {
                final Path p = Path.of(URI.create(s));
                if (Files.isRegularFile(p)) return Optional.of(p.toAbsolutePath().normalize());
            }
            final String name = jarNameIn(location);
            if (name == null) return Optional.empty();
            final Path inPlugins = pluginsDir.resolve(name);
            return Files.isRegularFile(inPlugins) ? Optional.of(inPlugins.toAbsolutePath().normalize()) : Optional.empty();
        } catch (RuntimeException e)
        {
            return Optional.empty();
        }
    }

    private static final StackWalker WALKER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    /** The first class on the stack outside this one: the plugin calling. */
    static Class<?> callerClass()
    {
        return WALKER.walk(s -> s.map(StackWalker.StackFrame::getDeclaringClass)
                .filter(c -> c != TakxPlugins.class && c.getEnclosingClass() != TakxPlugins.class)
                .findFirst().orElse(null));
    }

    private static ClassLoader callerLoader()
    {
        final Class<?> c = callerClass();
        return c == null ? null : c.getClassLoader();
    }

    /** A jar that passed the rules, with what was read from it, to check on the EDT that it didn't change since. */
    private record Checked(Path path, String name, String module, String sha256, Object fileKey, long size,
                           long modified)
    {
        Jar jar(boolean loaded)
        {
            return new Jar(path, sha256, loaded);
        }
    }

    LoadResult loadJars(List<Path> jars, Duration timeout)
    {
        refuseUiThreads("load");
        Objects.requireNonNull(jars, "jars");
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative() || timeout.isZero()) throw new IllegalArgumentException("timeout must be positive");
        final Class<?> callerClass = callerClass();
        final String caller = callerClass == null ? "(unknown caller)" : callerClass.getName();
        final ClassLoader callerLoader = callerClass == null ? null : callerClass.getClassLoader();
        final long deadline = System.nanoTime() + timeout.toNanos();

        final List<Jar> asked = new ArrayList<>();
        for (Path p : jars) asked.add(new Jar(p, null, false));
        if (jars.isEmpty()) return refused(caller, asked, "no jars given");
        if (jars.size() > MAX_JARS) return refused(caller, asked, "more than " + MAX_JARS + " jars in one load");

        final Path dir;
        try
        {
            dir = seams.pluginsDir().get().toRealPath();
        } catch (IOException | RuntimeException e)
        {
            return refused(caller, asked, "TAKX's plugins folder (" + seams.pluginsDir().get() + ") can't be resolved: "
                    + e.getMessage());
        }
        long total = 0;
        for (Path p : jars)
        {
            final String why = PluginJars.refusal(p, dir);
            if (why != null) return refused(caller, asked, why);
            try
            {
                total += Files.size(p);
            } catch (IOException e)
            {
                return refused(caller, asked, p + " can't be read: " + e.getMessage());
            }
        }
        if (total > MAX_LOAD_BYTES) return refused(caller, asked, tooLarge(total));
        final Runnable hook = afterFirstCount;
        if (hook != null) hook.run();
        final List<Checked> checked = new ArrayList<>();
        total = 0;
        for (Path p : jars)
        {
            final String content = PluginJars.contentRefusal(p);
            if (content != null) return refused(caller, asked, content);
            try
            {
                checked.add(check(p));
            } catch (IOException e)
            {
                return refused(caller, asked, p + " can't be read: " + e.getMessage());
            }
            // the sizes the EDT holds the jars to (a jar that grew since the first count is counted as it is now)
            total += checked.get(checked.size() - 1).size();
            if (total > MAX_LOAD_BYTES) return refused(caller, jarsOf(checked), tooLarge(total));
        }
        for (int i = 0; i < checked.size(); i++)
        {
            for (int j = i + 1; j < checked.size(); j++)
            {
                final Checked a = checked.get(i), b = checked.get(j);
                if (PluginJars.ambiguous(a.module(), b.module()))
                {
                    return refused(caller, jarsOf(checked), a.name() + " and " + b.name() + " have the same or "
                            + "prefix-ambiguous TAKX module names (" + a.module() + ", " + b.module() + ")");
                }
            }
        }
        final StringBuilder what = new StringBuilder();
        for (Checked c : checked) what.append(what.length() == 0 ? "" : ", ").append(c.name()).append(" sha256=")
                .append(c.sha256());
        ReactiveRuntime.log.info("[takx-reactive] TakxPlugins.load by {}: {}", caller, what);

        try
        {
            if (!oneLoad.tryAcquire(remaining(deadline), TimeUnit.NANOSECONDS))
            {
                return refused(caller, jarsOf(checked), "another load is still waiting for TAKX (its dialog may be "
                        + "open)");
            }
        } catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            return refused(caller, jarsOf(checked), "interrupted while waiting for another load");
        }
        final CompletableFuture<LoadResult> done = new CompletableFuture<>();
        try
        {
            seams.edt().execute(() -> runOnEdt(caller, callerLoader, checked, done));
        } catch (RuntimeException e)
        {
            oneLoad.release();
            return log(caller, new LoadResult(Status.FAILED, "the EDT refused the task: " + e, jarsOf(checked),
                    List.of(), null));
        }
        try
        {
            return done.get(remaining(deadline), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e)
        {
            return pending(caller, checked, done, "TAKX hasn't returned within " + timeout.toMillis() + " ms: its "
                    + "dialog may be waiting for an answer");
        } catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            return pending(caller, checked, done, "interrupted while waiting for TAKX");
        } catch (ExecutionException e)
        {
            return log(caller, new LoadResult(Status.FAILED, String.valueOf(e.getCause()), jarsOf(checked), List.of(),
                    null));
        }
    }

    private LoadResult pending(String caller, List<Checked> checked, CompletableFuture<LoadResult> done, String why)
    {
        ReactiveRuntime.log.info("[takx-reactive] TakxPlugins.load by {}: PENDING ({})", caller, why);
        return new LoadResult(Status.PENDING, why, jarsOf(checked), List.of(), done);
    }

    private static long remaining(long deadline)
    {
        return Math.max(0, deadline - System.nanoTime());
    }

    private static List<Jar> jarsOf(List<Checked> checked)
    {
        final List<Jar> out = new ArrayList<>();
        for (Checked c : checked) out.add(c.jar(false));
        return out;
    }

    private static LoadResult refused(String caller, List<Jar> jars, String why)
    {
        return log(caller, new LoadResult(Status.REFUSED, why, jars, List.of(), null));
    }

    private static LoadResult log(String caller, LoadResult r)
    {
        if (r.status() == Status.FAILED) ReactiveRuntime.log.warn("[takx-reactive] TakxPlugins.load by {}: {}", caller, r);
        else ReactiveRuntime.log.info("[takx-reactive] TakxPlugins.load by {}: {}", caller, r);
        return r;
    }

    private static String tooLarge(long total)
    {
        return "the jars are " + total + " bytes together, more than one load takes (" + (MAX_LOAD_BYTES >> 20)
                + " MiB, TakxPlugins.MAX_LOAD_BYTES): each is hashed again on the EDT, where TAKX's window waits";
    }

    private static Checked check(Path p) throws IOException
    {
        final Path real = p.toRealPath();
        final BasicFileAttributes a = Files.readAttributes(real, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        final String name = real.getFileName().toString();
        return new Checked(real, name, PluginJars.moduleName(name), sha256(real), a.fileKey(), a.size(),
                a.lastModifiedTime().toMillis());
    }

    static String sha256(Path p) throws IOException
    {
        return sha256(p, Long.MAX_VALUE);
    }

    /**
     * The sha256 of {@code p} if it is exactly {@code size} bytes, else null; reads at most {@code size + 1} bytes, so a
     * file that grows while it is read can't make the EDT hash more than it was promised (#248).
     */
    static String sha256(Path p, long size) throws IOException
    {
        try (InputStream in = Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS))
        {
            return sha256(in, size);
        }
    }

    /** {@link #sha256(Path, long)} of a stream: reads at most {@code size + 1} bytes of it. */
    static String sha256(InputStream in, long size) throws IOException
    {
        final MessageDigest md;
        try
        {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e)
        {
            throw new IllegalStateException(e);
        }
        long read = 0;
        final byte[] buf = new byte[64 * 1024];
        final long limit = size == Long.MAX_VALUE ? Long.MAX_VALUE : size + 1;
        for (int n; read < limit && (n = in.read(buf, 0, (int) Math.min(buf.length, limit - read))) > 0; )
        {
            md.update(buf, 0, n);
            read += n;
        }
        if (size != Long.MAX_VALUE && read != size) return null;
        return HexFormat.of().formatHex(md.digest());
    }

    /** True if the file is still the one {@link #check} read: a regular file, not a link, same key, size and time. */
    private static boolean unchanged(Checked c)
    {
        try
        {
            if (Files.isSymbolicLink(c.path())) return false;
            final BasicFileAttributes a = Files.readAttributes(c.path(), BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            return a.isRegularFile() && Objects.equals(a.fileKey(), c.fileKey()) && a.size() == c.size()
                    && a.lastModifiedTime().toMillis() == c.modified();
        } catch (IOException e)
        {
            return false;
        }
    }

    /** On the EDT: the module checks against what TAKX deployed, TAKX's load, and what it came to. */
    private void runOnEdt(String caller, ClassLoader callerLoader, List<Checked> checked,
                          CompletableFuture<LoadResult> done)
    {
        LoadResult r;
        try
        {
            r = loadOnEdt(caller, callerLoader, checked);
        } catch (InternalsMissingException e)
        {
            r = new LoadResult(Status.FAILED, e.getMessage(), jarsOf(checked), List.of(), null);
        } catch (RuntimeException | Error e)
        {
            r = new LoadResult(Status.FAILED, "TAKX's load threw " + e, jarsOf(checked), List.of(), null);
            ReactiveRuntime.log.warn("[takx-reactive] TakxPlugins.load by {}: TAKX's load threw", caller, e);
        } finally
        {
            oneLoad.release();
        }
        done.complete(log(caller, r));
    }

    private LoadResult loadOnEdt(String caller, ClassLoader callerLoader, List<Checked> checked)
    {
        for (Checked c : checked)
        {
            // The bytes TAKX is about to read must be the ones hashed (and logged) on the caller's thread: a rewrite in
            // place with the same size and mtime passes the attribute check, not this one. Then the content rule again,
            // on those bytes.
            String now;
            try
            {
                now = unchanged(c) ? sha256(c.path(), c.size()) : null;
            } catch (IOException e)
            {
                now = null;
            }
            if (!c.sha256().equals(now))
            {
                return new LoadResult(Status.REFUSED, c.name() + " changed after it was checked", jarsOf(checked),
                        List.of(), null);
            }
            final String content = PluginJars.contentRefusal(c.path());
            if (content != null) return new LoadResult(Status.REFUSED, content, jarsOf(checked), List.of(), null);
        }
        final TakxPluginsHost h = host(callerLoader);
        final String callerJar = callerLoader == null ? null
                : h.deploymentJarFor(callerLoader).map(File::getName).orElse(null);
        if (callerJar != null) ReactiveRuntime.log.info("[takx-reactive] TakxPlugins.load by {} runs from {}", caller,
                callerJar);
        final List<File> before = h.deployedJars();
        final Map<String, String> deployedModules = new LinkedHashMap<>();
        for (File f : before) deployedModules.putIfAbsent(PluginJars.moduleName(f.getName()), f.getName());
        for (Checked c : checked)
        {
            for (Map.Entry<String, String> d : deployedModules.entrySet())
            {
                if (d.getValue().equals(c.name()))
                {
                    return new LoadResult(Status.REFUSED, c.name() + " is already loaded", jarsOf(checked), List.of(),
                            null);
                }
                if (d.getKey().equalsIgnoreCase(c.module()))
                {
                    final boolean own = d.getValue().equals(callerJar);
                    return new LoadResult(Status.RESTART_REQUIRED, c.name() + ": TAKX module " + c.module()
                            + " is already loaded from " + d.getValue() + (own ? " (the calling plugin's own jar)" : "")
                            + "; TAKX can't replace a loaded module, so a new version takes effect after TAKX restarts",
                            jarsOf(checked), List.of(), null);
                }
                if (PluginJars.ambiguous(d.getKey(), c.module()))
                {
                    return new LoadResult(Status.REFUSED, c.name() + ": its TAKX module name " + c.module()
                            + " is prefix-ambiguous with the loaded module " + d.getKey() + " (" + d.getValue()
                            + "), so it could be taken for that plugin", jarsOf(checked), List.of(), null);
                }
            }
        }
        final List<TakxPluginsHost.App> appsBefore = h.apps();
        final List<File> files = new ArrayList<>();
        for (Checked c : checked) files.add(c.path().toFile());
        h.loadPluginJars(files);

        final List<Path> after = new ArrayList<>();
        for (File f : h.deployedJars()) after.add(canonical(f.toPath()));
        final List<Jar> result = new ArrayList<>();
        final List<String> missing = new ArrayList<>();
        for (Checked c : checked)
        {
            final boolean loaded = after.contains(canonical(c.path()));
            result.add(c.jar(loaded));
            if (!loaded) missing.add(c.name());
        }
        if (!missing.isEmpty())
        {
            return new LoadResult(Status.FAILED, "TAKX didn't deploy " + String.join(", ", missing) + " (see TAKX's "
                    + "notifications and log)", result, List.of(), null);
        }
        final List<TakxPluginsHost.App> appsAfter = h.apps();
        if (appsBefore == null || appsAfter == null)
        {
            return new LoadResult(Status.LOADED, "TAKX's app list is unreadable: whether an app plugin was started "
                    + "is unknown", result, List.of(), null);
        }
        final List<App> added = added(appsBefore, appsAfter);
        if (added.isEmpty()) return new LoadResult(Status.LOADED, null, result, List.of(), null);
        boolean allRunning = true;
        for (App a : added) allRunning &= a.running();
        return new LoadResult(allRunning ? Status.LOADED_STARTED : Status.LOADED_NOT_STARTED,
                allRunning ? null : "an app plugin it added isn't running: the person said no to TAKX's dialog, or it "
                        + "failed to start (see TAKX's notifications)", result, added, null);
    }

    /** The apps in {@code after} that weren't in {@code before}, by name, family, type and version. */
    static List<App> added(List<TakxPluginsHost.App> before, List<TakxPluginsHost.App> after)
    {
        final Map<List<String>, Integer> seen = new HashMap<>();
        for (TakxPluginsHost.App a : before) seen.merge(key(a), 1, Integer::sum);
        final List<App> out = new ArrayList<>();
        for (TakxPluginsHost.App a : after)
        {
            final Integer n = seen.get(key(a));
            if (n != null && n > 0)
            {
                seen.put(key(a), n - 1);
                continue;
            }
            out.add(new App(a.name(), a.family(), a.type(), a.version(), a.running()));
        }
        return out;
    }

    private static List<String> key(TakxPluginsHost.App a)
    {
        return java.util.Arrays.asList(a.name(), a.family(), a.type(), a.version());
    }

    private static Path canonical(Path p)
    {
        try
        {
            return p.toRealPath();
        } catch (IOException e)
        {
            return p.toAbsolutePath().normalize();
        }
    }
}
