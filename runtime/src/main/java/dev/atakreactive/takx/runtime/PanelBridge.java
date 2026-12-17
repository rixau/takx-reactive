package dev.atakreactive.takx.runtime;

/**
 * Implemented by the takx-reactive bridge ({@code lib/}'s {@code TakxBridge}) so the runtime can check its version
 * and tell it about the panel and its pages. A plain object passed to {@link ReactivePanel.Builder#bridge} still
 * works, but gets no callbacks; the version check then reads the takx-reactive bridge jar the plugin carries, as for a
 * panel without a core bridge (#188).
 */
public interface PanelBridge
{
    /**
     * The bridge's version, stamped from version.txt, or {@code "unknown"} in a build from source. The panel checks
     * it against the runtime's version ({@link RuntimeCompatibility}) before loading the page. Called on the EDT
     * while the panel is built, so it must not wait on anything.
     */
    String getBridgeVersion();

    /** EDT, once, when the panel has been built: the panel events go to ({@link ReactivePanel#emit}). */
    default void panelAttached(ReactivePanel panel)
    {
    }

    /**
     * JavaFX thread, on every page load, just before the bridge is set as {@code window._takx} and {@code takxready}
     * is dispatched. The previous page and its event subscriptions are gone; the new page subscribes again.
     */
    default void pageLoading(String location)
    {
    }
}
