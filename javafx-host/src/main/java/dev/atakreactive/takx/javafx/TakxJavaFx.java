package dev.atakreactive.takx.javafx;

import gov.takx.api.plugin.annotations.LibraryDependency;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.SwingUtilities;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The takx-reactive JavaFX host: the one copy of OpenJFX in a TAKX process and the process-wide JavaFX setup that
 * must happen exactly once (#298, #301). It is the library plugin {@code plugin.takx-reactive-javafx}; every
 * takx-reactive plugin bundles its own runtime and reaches this class through
 * {@code @PluginDependency("plugin.takx-reactive-javafx")}. The package is never relocated.
 * <p>
 * <b>The API only grows.</b> Every public signature is recorded in {@code javafx-host/api/host-api.txt}; none is ever
 * removed or changed, and each addition raises {@link #apiLevel()}. A runtime that needs a later addition checks
 * {@code apiLevel()} first. Versions are methods, never constants: a constant would be copied into every runtime
 * compiled against this jar and report the version it was built with, not the one installed.
 * <p>
 * Threads: everything here may be called from any thread unless it says otherwise, and nothing here waits on the
 * JavaFX thread.
 * <p>
 * {@code jdk.jsobject} ({@code netscape.javascript.JSObject}) isn't in the {@code jdk} boot module TAKX gives plugins,
 * so it is declared here; TAKX's dependency generator adds it to this plugin's module and to the private module that
 * holds the bundled OpenJFX jars.
 */
@LibraryDependency("jdk.jsobject")
public final class TakxJavaFx
{
    /** Private, so it is never inlined outside this class. Bump it with every addition to host-api.txt. */
    private static final int API_LEVEL = 1;

    static final Logger log = LoggerFactory.getLogger("takx-reactive-javafx");

    /** JavaFX's WebKit HTTP loader switch. JVM-wide, read once by NetworkContext. */
    static final String HTTP2_LOADER_PROPERTY = "com.sun.webkit.useHTTP2Loader";
    /** JavaFX's GTK scale (#155): the scale WebViews render at on Linux. */
    static final String GLASS_GTK_SCALE_PROPERTY = "glass.gtk.uiScale";
    /**
     * Set JVM-wide by OpenJFX ({@code VersionInfo.setupSystemProperties}, called only from
     * {@code Toolkit.getToolkit}) when any copy of JavaFX creates its toolkit, before the JavaFX thread exists (#300).
     */
    static final String JAVAFX_VERSION_PROPERTY = "javafx.version";

    private static final Object lock = new Object();
    private static volatile boolean initialized;
    private static volatile String refusal; // set once, under lock; never cleared
    private static volatile boolean toolkitStartedBeforeSetup;
    /** True once this host's own toolkit is known to be up (its first JFXPanel, or found running at setup). */
    private static volatile boolean ownToolkitUp;
    private static final AtomicInteger initCount = new AtomicInteger();
    private static final AtomicInteger jfxPanelCount = new AtomicInteger();
    private static final AtomicLong firstJfxPanelMillis = new AtomicLong(-1);
    private static final AtomicLong lastJfxPanelMillis = new AtomicLong(-1);

    private TakxJavaFx()
    {
    }

    /**
     * The host's API level: 1 for the first API, raised by one with every addition. A runtime compiled against level
     * N may call everything recorded up to level N in {@code host-api.txt} once this returns at least N.
     */
    public static int apiLevel()
    {
        return API_LEVEL;
    }

    /** This host's version ({@code javafx-host/version.txt}), e.g. {@code 1.0.0}. Not the OpenJFX version. */
    public static String hostVersion()
    {
        return HostBuildInfo.VERSION;
    }

    /** The OpenJFX version this host bundles, e.g. {@code 21.0.5}. */
    public static String openJfxVersion()
    {
        return HostBuildInfo.OPENJFX_VERSION;
    }

    /**
     * Applies the process-wide JavaFX setup, once per JVM, before the first {@code JFXPanel}: implicit exit off (so
     * closing the last panel doesn't end JavaFX for the rest of the process), WebKit's HTTP/2 loader off (it hangs on
     * dev servers that listen for upgrades, such as Vite's HMR), and on Linux JavaFX's GTK scale set to Java2D's when
     * nothing else sets it (#155). Later calls return at once. {@link #newJfxPanel()} calls it; a runtime only needs
     * it to apply the settings without creating a panel.
     * <p>
     * Refuses when JavaFX is already running in this JVM from another copy of OpenJFX (an old shared takx-reactive
     * runtime, or another plugin that bundles JavaFX): two copies of JavaFX can't share a process. The refusal is
     * logged once and every later call throws the same way. Any thread; never waits on the JavaFX thread.
     *
     * @throws IllegalStateException JavaFX is already running from another copy; the message says what to do
     */
    public static void ensureInitialized()
    {
        if (initialized && refusal == null) return;
        synchronized (lock)
        {
            if (refusal != null) throw new IllegalStateException(refusal);
            if (initialized) return;
            // Before this class first touches JavaFX: is some copy's toolkit already up, and is it ours?
            if (checkNoOtherJavaFx())
            {
                // Our own copy, started directly (not through newJfxPanel). The settings below may come too late.
                toolkitStartedBeforeSetup = true;
                log.warn("[takx-reactive-javafx] this host's JavaFX toolkit was started before its setup ran: "
                        + "create JFXPanels with TakxJavaFx.newJfxPanel(); {} may no longer take effect",
                        HTTP2_LOADER_PROPERTY);
            }
            // Without this, removing the last JFXPanel ends JavaFX for the rest of the JVM, and it can't be started
            // again. Nothing in takx-reactive ever calls Platform.exit().
            Platform.setImplicitExit(false);
            // JavaFX 18+ loads http through java.net.http.HttpClient, which sends an h2c Upgrade on plain http; a
            // server with an 'upgrade' listener (Vite's HMR) never answers it and the page hangs. A static final read
            // once per JVM, so it is set here, once, before any WebView exists. It affects every WebView in TAKX.
            final String previous = System.setProperty(HTTP2_LOADER_PROPERTY, "false");
            if (previous != null && !"false".equals(previous))
            {
                log.warn("[takx-reactive-javafx] {}={} was set; the JavaFX host overrides it to false",
                        HTTP2_LOADER_PROPERTY, previous);
            }
            syncJavaFxScale();
            initialized = true;
            final int n = initCount.incrementAndGet();
            log.info("[takx-reactive-javafx] host {} (OpenJFX {}, API level {}) initialised (init #{}, "
                    + "implicitExit={}, {}={}, java {}, thread {})", hostVersion(), openJfxVersion(), apiLevel(), n,
                    Platform.isImplicitExit(), HTTP2_LOADER_PROPERTY, System.getProperty(HTTP2_LOADER_PROPERTY),
                    System.getProperty("java.version"), Thread.currentThread().getName());
        }
    }

    /**
     * Creates a {@code JFXPanel} the way every takx-reactive panel must: {@link #ensureInitialized()} first, then the
     * panel (the first one in the JVM starts the JavaFX toolkit; JavaFX does that on a helper thread and keeps the
     * EDT pumping meanwhile), then the scene-graph class initialisation that keeps docking and the first WebView from
     * deadlocking (#41). Logs each panel's creation time; the first one logs "JavaFX toolkit started", once per
     * process, whichever plugin opens first. Queue the panel's WebView to the JavaFX thread only after this returns.
     * <p>
     * Before the host's first panel it checks again that no other copy of JavaFX has started since the setup ran, and
     * refuses (sticky, as {@link #ensureInitialized()} does) if one has.
     * <p>
     * EDT only.
     *
     * @throws IllegalStateException not on the EDT, or {@link #ensureInitialized()} refused
     */
    public static JFXPanel newJfxPanel()
    {
        if (!SwingUtilities.isEventDispatchThread())
        {
            throw new IllegalStateException("TakxJavaFx.newJfxPanel() must be called on the EDT");
        }
        ensureInitialized();
        if (!ownToolkitUp)
        {
            // Setup may have run long before this first panel (a runtime calls ensureInitialized() early), and another
            // copy of JavaFX may have started since: check again right before this host starts its own toolkit (#301
            // review). Same sticky refusal as in ensureInitialized().
            synchronized (lock)
            {
                if (refusal != null) throw new IllegalStateException(refusal);
                if (!ownToolkitUp) checkNoOtherJavaFx();
            }
        }
        final long t0 = System.nanoTime();
        final JFXPanel panel = new JFXPanel();
        ownToolkitUp = true;
        jfxPanelCreated((System.nanoTime() - t0) / 1_000_000);
        SceneGraphInit.run(jfxPanelCount.get());
        return panel;
    }

    /** A snapshot of the host's state, for checks and diagnostics. Any thread. */
    public static Diagnostics diagnostics()
    {
        return new Diagnostics();
    }

    private static void jfxPanelCreated(long millis)
    {
        final int n = jfxPanelCount.incrementAndGet();
        firstJfxPanelMillis.compareAndSet(-1, millis);
        lastJfxPanelMillis.set(millis);
        log.info("[takx-reactive-javafx] JFXPanel #{} created in {} ms{}", n, millis,
                n == 1 && !toolkitStartedBeforeSetup ? " (JavaFX toolkit started)" : " (JavaFX toolkit already running)");
    }

    /**
     * Under {@link #lock}. Throws (recording the refusal, logged once) if another copy of JavaFX runs in this JVM.
     * Returns true if a toolkit runs and it is this host's own, false if none runs yet.
     */
    private static boolean checkNoOtherJavaFx()
    {
        final String javafxVersion = System.getProperty(JAVAFX_VERSION_PROPERTY);
        if (javafxVersion == null) return false;
        final Boolean ours = ownToolkitExists();
        if (!Boolean.TRUE.equals(ours))
        {
            refusal = refusalMessage(javafxVersion, ours == null);
            log.error("[takx-reactive-javafx] {}", refusal);
            throw new IllegalStateException(refusal);
        }
        ownToolkitUp = true;
        return true;
    }

    /**
     * Whether the toolkit that set {@code javafx.version} is this host's own copy of JavaFX: true if this copy's
     * {@code com.sun.javafx.tk.Toolkit} has its instance, false if not (another copy set it), null if that can't be
     * read (an OpenJFX whose internals changed; {@code TakxJavaFxGuardTest} catches that on an upgrade).
     */
    static Boolean ownToolkitExists()
    {
        try
        {
            final Class<?> toolkit = Class.forName("com.sun.javafx.tk.Toolkit", false, Platform.class.getClassLoader());
            final java.lang.reflect.Field f = toolkit.getDeclaredField("TOOLKIT");
            f.setAccessible(true);
            // Toolkit.getToolkit() is static synchronized and sets javafx.version before it assigns TOOLKIT: read the
            // field under the same lock, so a toolkit of our own that is starting right now isn't taken for another.
            synchronized (toolkit)
            {
                return f.get(null) != null;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e)
        {
            log.warn("[takx-reactive-javafx] can't tell whose JavaFX toolkit is running: {}", e.toString());
            return null;
        }
    }

    static String refusalMessage(String javafxVersion, boolean unknown)
    {
        return "JavaFX is already running in this JVM from another copy of OpenJFX (" + JAVAFX_VERSION_PROPERTY + "="
                + javafxVersion + " was set before this host started JavaFX" + (unknown ? "; this host couldn't "
                + "confirm whose toolkit it is" : "") + "), so plugin.takx-reactive-javafx " + hostVersion()
                + " won't start JavaFX a second time and takx-reactive panels can't open. The other copy is most "
                + "likely an old shared runtime (plugin.takx-reactive-runtime-*.jar, takx-reactive 0.1/0.2) or "
                + "another plugin that bundles JavaFX: remove it from TAKX's plugins folder and restart TAKX "
                + "(`takx-reactive preflight` names it). A -D" + JAVAFX_VERSION_PROPERTY + " on TAKX's command line "
                + "causes this too.";
    }

    /**
     * Linux, #155: a Java2D scale set only for Java (-Dsun.java2d.uiScale, or J2D_UISCALE) doesn't reach JavaFX,
     * which takes its scale from GTK (GDK_SCALE or the desktop's XSETTINGS). The JFXPanel is then the right size but
     * the page is rendered at 1x and stretched: blurry. Before the toolkit starts, JavaFX is given Java2D's scale,
     * unless -Dglass.gtk.uiScale or GDK_SCALE already says what it is.
     */
    private static void syncJavaFxScale()
    {
        try
        {
            if (java.awt.GraphicsEnvironment.isHeadless()) return;
            final double java2d = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice()
                    .getDefaultConfiguration().getDefaultTransform().getScaleX();
            final String v = glassScaleFor(System.getProperty("os.name"), System.getProperty(GLASS_GTK_SCALE_PROPERTY),
                    System.getenv("GDK_SCALE"), java2d);
            if (v == null) return;
            System.setProperty(GLASS_GTK_SCALE_PROPERTY, v);
            log.info("[takx-reactive-javafx] Java2D scale {} and no GTK scale for JavaFX: set -D{}={} so pages "
                    + "render at it", java2d, GLASS_GTK_SCALE_PROPERTY, v);
        } catch (RuntimeException | LinkageError e)
        {
            log.warn("[takx-reactive-javafx] could not read Java2D's scale: {}", e.toString());
        }
    }

    /** The {@code glass.gtk.uiScale} to set, or null to leave JavaFX's scale alone. */
    static String glassScaleFor(String osName, String glassProperty, String gdkScale, double java2dScale)
    {
        if (osName == null || !osName.toLowerCase(Locale.ROOT).startsWith("linux")) return null;
        if (glassProperty != null || (gdkScale != null && !gdkScale.isBlank())) return null;
        if (!(java2dScale > 1) || java2dScale > 8) return null;
        return String.valueOf(java2dScale);
    }

    /**
     * The host's state when {@link #diagnostics()} was called. Accessors are only ever added (each with an
     * {@link #apiLevel()} bump), never removed; there is no public constructor.
     */
    public static final class Diagnostics
    {
        private final int initCount = TakxJavaFx.initCount.get();
        private final boolean implicitExit = Platform.isImplicitExit();
        private final String http2LoaderFlag = System.getProperty(HTTP2_LOADER_PROPERTY);
        private final String glassGtkUiScale = System.getProperty(GLASS_GTK_SCALE_PROPERTY);
        private final int jfxPanels = jfxPanelCount.get();
        private final long firstJfxPanelMillis = TakxJavaFx.firstJfxPanelMillis.get();
        private final long lastJfxPanelMillis = TakxJavaFx.lastJfxPanelMillis.get();
        private final boolean sceneGraphInitialized = SceneGraphInit.done();
        private final int jfxPanelsAtSceneGraphInit = SceneGraphInit.jfxPanelsAtInit();
        private final String refusal = TakxJavaFx.refusal;

        private Diagnostics()
        {
        }

        /** How often the setup ran: 0 before the first panel, then 1 for the life of the JVM. */
        public int initCount()
        {
            return initCount;
        }

        /** JavaFX's implicit-exit flag (false once initialised). */
        public boolean implicitExit()
        {
            return implicitExit;
        }

        /** The value of {@code com.sun.webkit.useHTTP2Loader} ({@code "false"} once initialised). */
        public String http2LoaderFlag()
        {
            return http2LoaderFlag;
        }

        /** The value of {@code glass.gtk.uiScale}, or null if unset (#155). */
        public String glassGtkUiScale()
        {
            return glassGtkUiScale;
        }

        /** JFXPanels created through {@link TakxJavaFx#newJfxPanel()} in this JVM, by every plugin. */
        public int jfxPanels()
        {
            return jfxPanels;
        }

        /** Milliseconds the first JFXPanel took (it starts the JavaFX toolkit), -1 if none yet. */
        public long firstJfxPanelMillis()
        {
            return firstJfxPanelMillis;
        }

        /** Milliseconds the latest JFXPanel took, -1 if none yet. */
        public long lastJfxPanelMillis()
        {
            return lastJfxPanelMillis;
        }

        /** True once the scene-graph classes were initialised (#41). */
        public boolean sceneGraphInitialized()
        {
            return sceneGraphInitialized;
        }

        /** JFXPanels that existed when the scene-graph classes were initialised (1: right after the first), -1 if not yet. */
        public int jfxPanelsAtSceneGraphInit()
        {
            return jfxPanelsAtSceneGraphInit;
        }

        /** Why the host refused to start JavaFX in this JVM, or null if it didn't. */
        public String refusal()
        {
            return refusal;
        }

        @Override
        public String toString()
        {
            return "TakxJavaFx.Diagnostics[initCount=" + initCount + ", implicitExit=" + implicitExit
                    + ", http2LoaderFlag=" + http2LoaderFlag + ", glassGtkUiScale=" + glassGtkUiScale + ", jfxPanels="
                    + jfxPanels + ", firstJfxPanelMillis=" + firstJfxPanelMillis + ", lastJfxPanelMillis="
                    + lastJfxPanelMillis + ", sceneGraphInitialized=" + sceneGraphInitialized
                    + ", jfxPanelsAtSceneGraphInit=" + jfxPanelsAtSceneGraphInit + ", refusal=" + refusal + "]";
        }
    }
}
