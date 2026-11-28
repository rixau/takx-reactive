package dev.atakreactive.takx.runtime;

import javafx.application.Platform;
import javafx.concurrent.Worker;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Scene;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;

import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * A Swing panel showing an app plugin's bundled React page in a JavaFX WebView. App plugins create it on the EDT
 * and dock it with {@link ReactiveDocking} (pinned by default). It needs no JavaFX in the app plugin: the runtime
 * owns the toolkit, the asset server, the bridge injection and console routing.
 *
 * <pre>{@code
 * // in the app plugin, on the EDT
 * panel = ReactivePanel.builder("my-plugin", MyPlugin.class).bridge(myBridge).build();
 * ReactiveDocking.dock(uiSpaceManager, panel, "My Plugin", iconUrl);
 * // in stop(), on the EDT
 * uiSpaceManager.removeComponent(panel);
 * panel.dispose();
 * }</pre>
 *
 * <b>Threading.</b> Construction and {@link #dispose()} run on the EDT; {@link #emit} runs on any thread. None of
 * them ever waits on the JavaFX thread: everything JavaFX-side is queued with {@code Platform.runLater}
 * (docs/decisions/0000-write-contract-sync.md). Bridge methods are called by WebKit on the JavaFX thread.
 */
public final class ReactivePanel extends JPanel
{
    private final String owner;
    private final JFXPanel fxPanel;
    private final BridgeInjector injector;
    private final AssetServers.Lease assets;
    private final String pageUrl;
    private final ConsoleRouter.Sink consoleSink;
    private final Path webViewDir;
    private final long createdAt = System.nanoTime();
    private volatile WebView view; // created on the FX thread
    private boolean disposed; // EDT only
    private volatile boolean disposedForFx; // read on the FX thread

    private ReactivePanel(Builder b)
    {
        super(new BorderLayout());
        if (!SwingUtilities.isEventDispatchThread())
        {
            throw new IllegalStateException("ReactivePanel must be created on the EDT");
        }
        this.owner = b.owner;
        this.consoleSink = b.consoleSink;
        ReactiveRuntime.ensureInitialized(); // implicit exit off and the HTTP/2 flag, before the first JFXPanel

        final long t0 = System.nanoTime();
        // The first JFXPanel starts the FX toolkit. JavaFX does that on a helper thread and keeps the EDT pumping
        // events meanwhile (a secondary loop), so the EDT isn't blocked on the FX thread here.
        fxPanel = new JFXPanel();
        ReactiveRuntime.jfxPanelCreated((System.nanoTime() - t0) / 1_000_000);

        webViewDir = RuntimeData.webViewDir(owner);
        try
        {
            Files.createDirectories(webViewDir);
            assets = AssetServers.acquire(owner, b.loader, b.webRoot, RuntimeData.portFile(owner, b.webRoot));
        } catch (IOException e)
        {
            throw new UncheckedIOException("could not start the asset server for " + owner, e);
        }
        pageUrl = assets.server().indexUrl();
        injector = new BridgeInjector(owner, b.bridge);

        add(fxPanel, BorderLayout.CENTER);
        setPreferredSize(new Dimension(b.width, b.height));

        Platform.runLater(this::createWebView);
    }

    /** FX thread. */
    private void createWebView()
    {
        if (disposedForFx) return;
        final long t0 = System.nanoTime();
        ConsoleRouter.installOnce(); // before any WebView can log
        final WebView v = new WebView();
        final WebEngine eng = v.getEngine();
        // The plugin's own WebKit storage (localStorage, IndexedDB, cookies) under ProjectData, instead of the
        // user's shared ~/.java/webview where every plugin and port would mix. Must be set before the first load.
        eng.setUserDataDirectory(webViewDir.toFile());
        ConsoleRouter.instance().register(v, owner, consoleSink);
        eng.setOnError(ev -> ReactiveRuntime.log.warn("[takx-reactive] {}: WebEngine error: {}", owner,
                ev.getMessage()));
        injector.attach(eng);
        eng.getLoadWorker().stateProperty().addListener((obs, old, state) -> {
            if (state == Worker.State.SUCCEEDED && eng.getLocation() != null
                    && !eng.getLocation().isEmpty())
            {
                ReactiveRuntime.log.info("[takx-reactive] {}: page loaded {} ({} ms after panel creation)", owner,
                        eng.getLocation(), (System.nanoTime() - createdAt) / 1_000_000);
            }
        });
        fxPanel.setScene(new Scene(v));
        view = v;
        ReactiveRuntime.log.info("[takx-reactive] {}: WebView created in {} ms; loading {}", owner,
                (System.nanoTime() - t0) / 1_000_000, pageUrl);
        eng.load(pageUrl);
    }

    /** The plugin this panel belongs to (its log and console tag). */
    public String owner()
    {
        return owner;
    }

    /** The plugin's WebView user data directory ({@code <ProjectData>/takx-reactive/<owner>/webview}). */
    public Path webViewDataDirectory()
    {
        return webViewDir;
    }

    /** The page this panel loads: {@code http://127.0.0.1:<port>/}. */
    public String pageUrl()
    {
        return pageUrl;
    }

    /** The location of the page currently holding the bridge, or null before injection. Any thread. */
    public String bridgeLocation()
    {
        return injector.injectedLocation();
    }

    /** How many times the bridge has been injected (once per page load). Any thread. */
    public int injections()
    {
        return injector.injections();
    }

    /** Console lines routed to this panel's owner so far (all of its panels). Any thread. */
    public long consoleLines()
    {
        return ConsoleRouter.instance().count(owner);
    }

    /**
     * Pushes an event to the page ({@code window.__atakBridge.emit(event, data)}). Any thread; queues to the
     * JavaFX thread and returns at once. Dropped while no page holds the bridge.
     *
     * @param json the event data as a JSON value
     */
    public void emit(String event, String json)
    {
        injector.emit(event, json);
    }

    /**
     * Releases the page, the bridge and this panel's hold on the asset server (which keeps running, so the plugin's
     * next panel gets the same origin). EDT; idempotent. Call it after
     * removing the panel from TAKX. Never calls {@code Platform.exit()}: the FX runtime is shared by every plugin
     * and can't be restarted in this JVM.
     */
    public void dispose()
    {
        if (!SwingUtilities.isEventDispatchThread()) throw new IllegalStateException("dispose() must run on the EDT");
        if (disposed) return;
        disposed = true;
        disposedForFx = true;
        injector.detach();
        Platform.runLater(() -> {
            final WebView v = view;
            if (v != null)
            {
                v.getEngine().load(null);
                ConsoleRouter.instance().unregister(v);
            }
        });
        assets.close();
        ReactiveRuntime.log.info("[takx-reactive] {}: panel disposed", owner);
    }

    /**
     * Starts a panel for an app plugin.
     *
     * @param owner  the plugin's id ({@code [a-z0-9._-]}, at most 64; unique per plugin): tags its log and console lines, and keys
     *               its asset server, origin and WebView storage. Keep it the same across versions of the plugin,
     *               or the page's localStorage starts empty.
     * @param anchor a class of the app plugin; its class loader supplies the bundled {@code web/} files
     */
    public static Builder builder(String owner, Class<?> anchor)
    {
        return new Builder(owner, anchor.getClassLoader());
    }

    /** Builds a {@link ReactivePanel}. */
    public static final class Builder
    {
        private final String owner;
        private final ClassLoader loader;
        private String webRoot = "web";
        private Object bridge;
        private int width = 460;
        private int height = 900;
        private ConsoleRouter.Sink consoleSink = ConsoleRouter.LOG;

        private Builder(String owner, ClassLoader loader)
        {
            if (!RuntimeData.validId(owner))
            {
                throw new IllegalArgumentException("owner must match [a-z0-9._-]{1,64}: " + owner);
            }
            this.owner = owner;
            this.loader = Objects.requireNonNull(loader, "class loader");
        }

        /**
         * Folder of the bundle in the plugin jar (default {@code web}); its {@code index.html} is loaded. Each root
         * gets its own server and origin (so its own localStorage) under the plugin's data folder.
         */
        public Builder webRoot(String root)
        {
            if (!RuntimeData.validRoot(root)) throw new IllegalArgumentException("invalid web root: " + root);
            this.webRoot = root;
            return this;
        }

        /**
         * The object exposed to the page as {@code window._takx}. It must be a public class; WebKit calls its
         * public methods on the JavaFX thread. The panel keeps a strong reference to it.
         */
        public Builder bridge(Object bridge)
        {
            this.bridge = Objects.requireNonNull(bridge, "bridge");
            return this;
        }

        /** Preferred size in pixels (default 460 x 900). */
        public Builder preferredSize(int width, int height)
        {
            this.width = width;
            this.height = height;
            return this;
        }

        /** Tests: where console lines go instead of the TAKX log. */
        Builder consoleSink(ConsoleRouter.Sink sink)
        {
            this.consoleSink = Objects.requireNonNull(sink, "sink");
            return this;
        }

        /** Creates the panel. EDT only; starts loading the page. */
        public ReactivePanel build()
        {
            if (bridge == null) throw new IllegalStateException("bridge(...) is required");
            return new ReactivePanel(this);
        }
    }
}
