package dev.atakreactive.takx.javafx.copy;

import dev.atakreactive.takx.javafx.CopyProbe;
import dev.atakreactive.takx.javafx.HostEventSubscriber;
import dev.atakreactive.takx.javafx.HostRegistration;
import dev.atakreactive.takx.javafx.PluginClaim;
import dev.atakreactive.takx.javafx.TakxJavaFx;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A stand-in for one bundled runtime copy, as #304 will use the host: it keeps its registrations in its own fields and
 * hands the host only callbacks of its own classes. {@code CopyLoaders} loads this package child-first, once per copy.
 */
public final class RuntimeCopy implements CopyProbe
{
    private PluginClaim claim;
    /** This copy's publisher identity (a page's or handle's object in the runtime). */
    private final Object publisher = new Object();
    private final Map<String, HostRegistration> subscriptions = new HashMap<>();
    private final Map<WebView, HostRegistration> consoleRoutes = new IdentityHashMap<>();
    private final List<String> received = new CopyOnWriteArrayList<>();
    private final List<String> consoleLines = new CopyOnWriteArrayList<>();
    private final List<String> decisions = new CopyOnWriteArrayList<>();
    private final HostEventSubscriber subscriber = (topic, payload, from, panel, source) ->
            received.add(topic + "|" + payload + "|" + from + "|" + panel + "|self=" + (source == publisher));

    @Override
    public String claim(String pluginId)
    {
        claim = TakxJavaFx.claimPlugin(pluginId, RuntimeCopy.class);
        return claim.pluginId();
    }

    @Override
    public void openPanel()
    {
        claim.panelOpened();
    }

    @Override
    public void closePanel()
    {
        claim.panelClosed();
    }

    @Override
    public void releaseClaim()
    {
        claim.close();
    }

    @Override
    public synchronized void subscribe(String topic)
    {
        subscriptions.put(topic, TakxJavaFx.subscribeHostEvent(topic, subscriber));
    }

    @Override
    public synchronized void unsubscribe(String topic)
    {
        final HostRegistration r = subscriptions.remove(topic);
        if (r != null) r.close();
    }

    @Override
    public int publish(String topic, String payload)
    {
        return TakxJavaFx.publishHostEvent(topic, payload, claim.pluginId(), "p", publisher);
    }

    @Override
    public List<String> received()
    {
        return List.copyOf(received);
    }

    @Override
    public synchronized void routeConsole(WebView view)
    {
        final String id = claim == null ? "?" : claim.pluginId();
        consoleRoutes.put(view, TakxJavaFx.routeConsole(view,
                (v, message, line, source) -> consoleLines.add(id + "|" + message + "|" + line)));
    }

    @Override
    public synchronized void unrouteConsole(WebView view)
    {
        final HostRegistration r = consoleRoutes.remove(view);
        if (r != null) r.close();
    }

    @Override
    public List<String> consoleLines()
    {
        return List.copyOf(consoleLines);
    }

    @Override
    public boolean installNavigation(WebEngine engine, String allowedPrefix)
    {
        return TakxJavaFx.installNavigationPolicy(engine, (action, url, mainFrame) -> {
            final boolean allowed = url != null && url.startsWith(allowedPrefix);
            decisions.add(action + "|" + url + "|mainFrame=" + mainFrame + "|allowed=" + allowed);
            return allowed;
        });
    }

    @Override
    public List<String> decisions()
    {
        return List.copyOf(decisions);
    }
}
