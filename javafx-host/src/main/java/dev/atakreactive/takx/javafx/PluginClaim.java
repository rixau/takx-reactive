package dev.atakreactive.takx.javafx;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * A runtime copy's claim on its plugin id (#302, {@link TakxJavaFx#claimPlugin}). Each plugin bundles its own runtime,
 * and the plugin id is its host event namespace and its console tag, so one id belongs to one copy at a time; the
 * claim also carries the copy's open-panel count, which {@link TakxJavaFx#openPanels()} adds up across copies.
 * <p>
 * A claim lasts until {@link #close()} or until its copy's key object is garbage collected (the host holds the key
 * weakly), whichever comes first; then the id is free again and the copy's panels no longer count. A runtime copy
 * closes it when its plugin stops.
 * <p>
 * Any thread. No public constructor; methods are only ever added (each with an {@link TakxJavaFx#apiLevel()} bump).
 */
public final class PluginClaim implements AutoCloseable
{
    /** The runtime's plugin-id grammar (BHV-HE-01: {@code RuntimeData.validId}). */
    private static final Pattern ID = Pattern.compile("[a-z0-9._-]{1,64}");
    /** BHV-HE-02: the host's own namespace and the console's fallback owner; no plugin may have them. */
    static final List<String> RESERVED_IDS = List.of("takx", "unknown");

    private static final List<PluginClaim> claims = new ArrayList<>(); // guarded by itself

    private final String pluginId;
    private final WeakReference<Object> copy;
    private final AtomicInteger openPanels = new AtomicInteger();
    private volatile boolean closed;

    private PluginClaim(String pluginId, Object copy)
    {
        this.pluginId = pluginId;
        this.copy = new WeakReference<>(copy);
    }

    static PluginClaim claim(String pluginId, Object copy)
    {
        Objects.requireNonNull(pluginId, "pluginId");
        Objects.requireNonNull(copy, "copy");
        if (!usableId(pluginId))
        {
            throw new IllegalArgumentException("a plugin id must match [a-z0-9._-]{1,64}, not be . or .., and not be "
                    + "reserved (" + String.join(", ", RESERVED_IDS) + "): " + pluginId);
        }
        final PluginClaim claim;
        synchronized (claims)
        {
            expunge();
            for (PluginClaim c : claims)
            {
                final boolean sameCopy = c.copy.get() == copy;
                if (sameCopy && c.pluginId.equals(pluginId)) return c; // idempotent for the same copy
                if (sameCopy)
                {
                    throw new IllegalStateException("this runtime copy already claimed plugin id '" + c.pluginId
                            + "'; a copy has one plugin id, so it can't also claim '" + pluginId + "'");
                }
                if (c.pluginId.equals(pluginId))
                {
                    throw new IllegalStateException("plugin id '" + pluginId + "' is already claimed by another "
                            + "takx-reactive plugin in this TAKX (two plugins with the same id, or a stopped copy "
                            + "of this plugin that didn't release it); a second claim is refused");
                }
            }
            claim = new PluginClaim(pluginId, copy);
            claims.add(claim);
        }
        TakxJavaFx.log.info("[takx-reactive-javafx] plugin id '{}' claimed", pluginId);
        return claim;
    }

    /** True if {@code id} may be claimed: the plugin-id grammar, not {@code .}/{@code ..}, not reserved. */
    static boolean usableId(String id)
    {
        return id != null && ID.matcher(id).matches() && !id.equals(".") && !id.equals("..")
                && !RESERVED_IDS.contains(id);
    }

    /** Under {@link #claims}: drops closed claims and those whose copy is gone. */
    private static void expunge()
    {
        claims.removeIf(c -> !c.live());
    }

    private boolean live()
    {
        return !closed && copy.get() != null;
    }

    static int totalOpenPanels()
    {
        synchronized (claims)
        {
            expunge();
            int n = 0;
            for (PluginClaim c : claims) n += c.openPanels.get();
            return n;
        }
    }

    static List<String> claimedIds()
    {
        synchronized (claims)
        {
            expunge();
            final TreeSet<String> ids = new TreeSet<>();
            for (PluginClaim c : claims) ids.add(c.pluginId);
            return List.copyOf(ids);
        }
    }

    /** The claimed plugin id. */
    public String pluginId()
    {
        return pluginId;
    }

    /** Counts one more open panel of this plugin. */
    public void panelOpened()
    {
        openPanels.incrementAndGet();
    }

    /** Counts one panel of this plugin closed (destroyed). Never goes below 0. */
    public void panelClosed()
    {
        if (openPanels.getAndUpdate(n -> n > 0 ? n - 1 : 0) == 0)
        {
            TakxJavaFx.log.warn("[takx-reactive-javafx] {}: panelClosed() without an open panel; ignored", pluginId);
        }
    }

    /** This plugin's open panels, as counted with {@link #panelOpened()} and {@link #panelClosed()}. */
    public int openPanels()
    {
        return openPanels.get();
    }

    /**
     * Hands an already-validated host event, from this plugin, to every open subscriber of exactly {@code topic} in
     * every runtime copy (the fields of spec/behavior/hostevents.md BHV-HE-03). {@code from} is always this claim's
     * {@link #pluginId()}: no plugin can publish as another. Each subscriber queues its own delivery, so this returns
     * at once and never waits; a subscriber that throws is logged and skipped. The publishing copy validates first:
     * topic, namespace, size, strict parse, rate limits. Any thread.
     *
     * @param payload the canonical, script-safe JSON text of the payload
     * @param panel   the publishing panel's name, or null for the plugin's Java code
     * @param source  the publisher, compared by identity by subscribers ({@code self})
     * @return how many subscribers it was handed to
     * @throws IllegalStateException the claim is closed (or its copy is gone): it no longer speaks for the id
     */
    public int publishHostEvent(String topic, String payload, String panel, Object source)
    {
        if (!live()) throw new IllegalStateException("plugin id '" + pluginId + "': the claim is closed");
        return HostEventTable.INSTANCE.publish(topic, payload, pluginId, panel, source);
    }

    /** True until {@link #close()}, or until the copy's key object was garbage collected. */
    public boolean isOpen()
    {
        return live();
    }

    /** Releases the plugin id; this copy's panels no longer count. Idempotent. */
    @Override
    public void close()
    {
        synchronized (claims)
        {
            if (closed) return;
            closed = true;
            expunge();
        }
        TakxJavaFx.log.info("[takx-reactive-javafx] plugin id '{}' released", pluginId);
    }
}
