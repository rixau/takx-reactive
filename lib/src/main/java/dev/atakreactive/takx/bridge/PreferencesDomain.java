package dev.atakreactive.takx.bridge;

import gov.takx.api.preferences.IUserPreferenceManager;

import java.util.ArrayList;
import java.util.List;
import java.util.prefs.BackingStoreException;
import java.util.prefs.NodeChangeEvent;
import java.util.prefs.NodeChangeListener;
import java.util.prefs.PreferenceChangeEvent;
import java.util.prefs.PreferenceChangeListener;
import java.util.prefs.Preferences;

/**
 * The plugin's preference store: the implementation behind {@link PreferencesBridge} (spec/contract/preferences.yaml),
 * owned by #50. WebKit calls it on the JavaFX thread through the interface's default methods.
 * <p>
 * <b>Store</b> ({@link PreferencesStore}, docs/decisions/50-plugin-preference-store.md): the plugin's own node in
 * TAKX's user preferences, so the page reaches no other key, and the store is saved with TAKX's user preferences.
 * Values cross as strings ({@link PreferencesValues}, BHV-HO-37).
 * <p>
 * <b>Threading</b> (BHV-TX-04): {@code getPreference} is a read hop to the EDT; {@code setPreference} and
 * {@code removePreference} validate on the JavaFX thread, answer {@code 'true'} (accepted) and queue the change to the
 * EDT, FIFO with reads, so a read after a write sees it. Each applied write also re-arms one save of TAKX's user
 * preferences a second later (TAKX itself saves them only with the project and at exit).
 * <p>
 * <b>{@code preferenceChanged}</b> (BHV-HO-39): one java.util.prefs listener on the store node (and its string-set
 * child nodes), attached on the EDT when a page loads and removed when the panel is destroyed. It sees every writer of
 * the store: this page, another panel of the same plugin, the plugin's Java code and TAKX. A scalar change is sent
 * with its new value; a string-set change is re-read on the EDT first (a set is written as several entries), and a
 * new set node is found by {@link #CHILD_SCAN_MS}'s scan. Not subscription-gated; skipped while the panel is paused
 * (the page re-reads on {@code dropDownVisible true}).
 */
final class PreferencesDomain
{
    /** Nothing pending: every method and event of the domain is implemented. */
    static final Pending PENDING = Pending.NONE;
    /** Events this domain emits. */
    static final List<String> EVENTS = List.of("preferenceChanged");

    static final String EVENT = "preferenceChanged";
    /** How long after the last applied write TAKX's user preferences are saved. */
    static final long SAVE_DELAY_MS = 1000;
    /**
     * How often the store is checked for new string-set nodes. java.util.prefs announces a new child node only if
     * its backing store says so, and TAKX's in-memory preferences never do, so a set written into a new node by
     * anyone but this bridge is found by this check (a few node names compared on the EDT).
     */
    static final long CHILD_SCAN_MS = 500;

    private final BridgeContext ctx;
    /** Set once the store was found; a missing store is looked up again on the next call. */
    private volatile boolean available;
    /** EDT only: the listener and the node it is attached to. */
    private StoreListener listener;
    /** EDT only: the pending save, and the next child-node scan. */
    private Batcher.Cancellable save;
    private Batcher.Cancellable scan;

    PreferencesDomain(BridgeContext ctx)
    {
        this.ctx = ctx;
        ctx.onPageLoading(() -> ctx.calls.queue("preferenceChanged listener", this::listen));
        ctx.onDestroyed(this::stopListening);
    }

    // --- JS-facing (JavaFX thread)

    /** The value of {@code key} (BHV-HO-37), or {@code 'null'} when absent, on error or on timeout. */
    String getPreference(String key)
    {
        if (key == null) return "null";
        return ctx.calls.read("getPreference", () -> {
            final Preferences store = store();
            return store == null ? null : PreferencesValues.read(store, key);
        }, "null");
    }

    /** Stores {@code value} as a string: {@code 'true'} accepted, {@code 'false'} if the store is unavailable or it can't hold the text. */
    String setPreference(String key, String value)
    {
        return ctx.calls.write("setPreference", "false", () -> {
            final String keyProblem = PreferencesValues.keyProblem(key);
            if (keyProblem != null) throw new BridgeCalls.InvalidInput(keyProblem);
            final String valueProblem = PreferencesValues.valueProblem(value);
            if (valueProblem != null) throw new BridgeCalls.InvalidInput(valueProblem);
            if (!available("setPreference")) return BridgeCalls.Write.refused("false");
            return BridgeCalls.Write.accepted(() -> {
                final Preferences store = requireStore();
                store.put(key, value);
                saveSoon();
            });
        });
    }

    /** Removes {@code key} (and a string set of that name): {@code 'true'} accepted, also for a missing key. */
    String removePreference(String key)
    {
        return ctx.calls.write("removePreference", "false", () -> {
            if (key == null) throw new BridgeCalls.InvalidInput("no key");
            if (!available("removePreference")) return BridgeCalls.Write.refused("false");
            // A key the store can't hold can't be there: nothing to remove.
            if (PreferencesValues.keyProblem(key) != null) return BridgeCalls.Write.refused("true");
            return BridgeCalls.Write.accepted(() -> {
                final Preferences store = requireStore();
                boolean changed = false;
                if (java.util.Arrays.asList(store.keys()).contains(key))
                {
                    store.remove(key);
                    changed = true;
                }
                if (PreferencesValues.isChildName(key) && store.nodeExists(key))
                {
                    store.node(key).removeNode();
                    changed = true;
                }
                if (changed) saveSoon();
            });
        });
    }

    // --- the store (EDT)

    /** Whether TAKX's user preferences are there; one read hop until they have been found. JavaFX thread. */
    private boolean available(String method)
    {
        if (available) return true;
        return ctx.calls.read(method, () -> store() != null, Boolean.FALSE);
    }

    /** The store node, or null if TAKX has no user preferences (or no panel exists yet). EDT. */
    private Preferences store()
    {
        final String owner = ctx.owner();
        if (owner == null) return null;
        final IUserPreferenceManager prefs = ctx.services.find(IUserPreferenceManager.class).orElse(null);
        if (prefs == null) return null;
        final Preferences store = PreferencesStore.preferences(prefs, owner);
        available = true;
        follow(store);
        return store;
    }

    private Preferences requireStore()
    {
        final Preferences store = store();
        if (store == null) throw new IllegalStateException("TAKX's user preferences are unavailable");
        return store;
    }

    /** One save of TAKX's user preferences, {@link #SAVE_DELAY_MS} after the last write. EDT. */
    private void saveSoon()
    {
        if (save != null) save.cancel();
        save = ctx.scheduler.schedule(SAVE_DELAY_MS, this::save);
    }

    private void save()
    {
        save = null;
        try
        {
            final IUserPreferenceManager prefs = ctx.services.find(IUserPreferenceManager.class).orElse(null);
            if (prefs != null && !prefs.savePreferences())
            {
                TakxBridge.log.warn("[takx-reactive] TAKX could not save its user preferences");
            }
        } catch (RuntimeException e)
        {
            TakxBridge.log.warn("[takx-reactive] saving TAKX's user preferences failed", e);
        }
    }

    // --- preferenceChanged

    /** EDT, on every page load: listen to the store (once per bridge). */
    private void listen()
    {
        if (ctx.isDestroyed()) return;
        try
        {
            store();
        } catch (RuntimeException e)
        {
            TakxBridge.log.warn("[takx-reactive] preferenceChanged: the plugin's preference store is unavailable", e);
        }
    }

    /**
     * Keeps the one listener on {@code store}: TAKX can replace its user preference nodes (a reload from file), so
     * every access re-resolves the node and moves the listener if it changed. EDT.
     */
    private void follow(Preferences store)
    {
        if (ctx.isDestroyed() || !ctx.events.attached()) return;
        if (listener != null && listener.store == store) return;
        stopListening();
        final StoreListener l = new StoreListener(this, store);
        l.attach();
        listener = l;
        scan = ctx.scheduler.schedule(CHILD_SCAN_MS, this::scanChildren);
    }

    /** EDT: the panel was destroyed, or the store node was replaced. */
    private void stopListening()
    {
        final StoreListener l = listener;
        listener = null;
        if (scan != null) scan.cancel();
        scan = null;
        if (l != null) l.detach();
    }

    /** EDT, every {@link #CHILD_SCAN_MS} while listening: watches string-set nodes that appeared, and sends them. */
    private void scanChildren()
    {
        final StoreListener l = listener;
        if (l == null) return;
        try
        {
            for (String name : l.store.childrenNames())
            {
                if (l.watchChild(l.store.node(name))) changed(name, PreferencesValues.read(l.store, name));
            }
        } catch (BackingStoreException | IllegalStateException e)
        {
            // The node was removed (TAKX reloaded its preferences): the next access follows the new one.
            TakxBridge.log.debug("[takx-reactive] preferenceChanged: store scan failed: {}", e.toString());
        }
        if (listener == l) scan = ctx.scheduler.schedule(CHILD_SCAN_MS, this::scanChildren);
    }

    /** A scalar changed ({@code value} null when removed). Any thread (java.util.prefs' event thread). */
    void changed(String key, String value)
    {
        if (key == null || ctx.isDestroyed()) return;
        if (ctx.events.paused())
        {
            TakxBridge.log.debug("[takx-reactive] preferenceChanged {} while paused; dropped", key);
            return;
        }
        ctx.events.emitEncoded(EVENT, PreferencesValues.changedPayload(key, value), null);
    }

    /** A string-set node changed, appeared or went: re-read {@code name} on the EDT, then send it. Any thread. */
    void setChanged(StoreListener from, String name)
    {
        ctx.calls.queue(EVENT, () -> {
            if (listener != from) return; // replaced or destroyed meanwhile
            changed(name, PreferencesValues.read(from.store, name));
        });
    }

    /**
     * The java.util.prefs listener on the store node and on each of its child nodes (string sets). java.util.prefs
     * delivers on its own event thread. A named class (Jandex).
     */
    static final class StoreListener implements PreferenceChangeListener, NodeChangeListener
    {
        final PreferencesDomain domain;
        final Preferences store;
        private final List<Preferences> children = new ArrayList<>();
        private volatile boolean active = true;

        StoreListener(PreferencesDomain domain, Preferences store)
        {
            this.domain = domain;
            this.store = store;
        }

        /** EDT. */
        void attach()
        {
            store.addPreferenceChangeListener(this);
            store.addNodeChangeListener(this);
            try
            {
                for (String name : store.childrenNames()) watchChild(store.node(name));
            } catch (BackingStoreException | IllegalStateException e)
            {
                TakxBridge.log.warn("[takx-reactive] preferenceChanged: can't list the store's string sets", e);
            }
        }

        /** EDT. Nodes already removed are skipped. */
        void detach()
        {
            active = false;
            quietly(() -> store.removePreferenceChangeListener(this));
            quietly(() -> store.removeNodeChangeListener(this));
            final List<Preferences> was;
            synchronized (children)
            {
                was = List.copyOf(children);
                children.clear();
            }
            for (Preferences c : was) quietly(() -> c.removePreferenceChangeListener(this));
        }

        /** Listens to {@code child} (a string set); false if it already did. */
        boolean watchChild(Preferences child)
        {
            synchronized (children)
            {
                if (!active || children.contains(child)) return false;
                children.add(child);
            }
            child.addPreferenceChangeListener(this);
            return true;
        }

        @Override
        public void preferenceChange(PreferenceChangeEvent evt)
        {
            if (!active) return;
            final Preferences node = evt.getNode();
            if (node == store) domain.changed(evt.getKey(), evt.getNewValue());
            else domain.setChanged(this, node.name());
        }

        @Override
        public void childAdded(NodeChangeEvent evt)
        {
            if (!active) return;
            final Preferences child = evt.getChild();
            if (watchChild(child)) domain.setChanged(this, child.name());
        }

        @Override
        public void childRemoved(NodeChangeEvent evt)
        {
            if (!active) return;
            final Preferences child = evt.getChild();
            synchronized (children)
            {
                children.remove(child);
            }
            domain.setChanged(this, child.name());
        }

        private static void quietly(Runnable r)
        {
            try
            {
                r.run();
            } catch (IllegalStateException | IllegalArgumentException e)
            {
                // the node was removed, or the listener wasn't registered
            }
        }
    }
}
