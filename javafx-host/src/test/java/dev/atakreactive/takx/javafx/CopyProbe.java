package dev.atakreactive.takx.javafx;

import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;

import java.util.List;

/**
 * What a test can ask of one runtime copy ({@code copy.RuntimeCopy}, loaded child-first by {@link CopyLoaders} into a
 * class loader of its own over the one host loader, the way TAKX gives each plugin its own loader over the host
 * plugin's). Only JDK and JavaFX types cross it, so nothing of a copy's loader leaks into the test.
 */
public interface CopyProbe
{
    /** Claims {@code pluginId} for this copy (key: the copy's class); returns the claim's id. */
    String claim(String pluginId);

    void openPanel();

    void closePanel();

    void releaseClaim();

    /** Subscribes to {@code topic}, keeping the registration (as a runtime copy's page or handle would). */
    void subscribe(String topic);

    void unsubscribe(String topic);

    /** Publishes as this copy's plugin id, from panel {@code "p"}, with this copy's own publisher as the source. */
    int publish(String topic, String payload);

    /** Received events, {@code topic|payload|from|panel|self=<bool>}. */
    List<String> received();

    /** JavaFX thread: routes {@code view}'s console to this copy. */
    void routeConsole(WebView view);

    /** Closes this copy's console route of {@code view}. */
    void unrouteConsole(WebView view);

    /** Console lines this copy got, {@code <plugin id>|<message>|<line>}. */
    List<String> consoleLines();

    /** JavaFX thread: installs a decider allowing only URLs starting with {@code allowedPrefix}; true if installed. */
    boolean installNavigation(WebEngine engine, String allowedPrefix);

    /** Decisions asked of this copy's decider, {@code ACTION|url|mainFrame=<bool>|allowed=<bool>}. */
    List<String> decisions();
}
