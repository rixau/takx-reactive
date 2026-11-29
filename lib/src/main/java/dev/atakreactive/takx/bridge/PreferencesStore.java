package dev.atakreactive.takx.bridge;

import gov.takx.api.preferences.IPreferenceEntry;
import gov.takx.api.preferences.IPreferenceEntryChangeListener;
import gov.takx.api.preferences.IPreferenceManager;
import gov.takx.platform.preferences.PreferencesNode;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.prefs.Preferences;

/**
 * Where a plugin's page preferences live (#50, docs/decisions/50-plugin-preference-store.md): a node of its own in
 * TAKX's <b>user</b> preferences ({@code IUserPreferenceManager}), at {@code takx-reactive/<plugin id>/preferences}
 * under TAKX's user root ({@code /rx/user}), so TAKX saves it with the rest of the user's preferences and it survives
 * a TAKX restart. The page's {@code getPreference}/{@code setPreference}/{@code removePreference} see only this node:
 * not TAKX's own preferences, not another plugin's node, and not the sibling {@code takx-reactive/<plugin id>/bridge}
 * node, which is kept free for the bridge's own bookkeeping (BHV-TX-11).
 * <p>
 * Plugin Java code reads and writes the same store with TAKX's own API, and the page gets {@code preferenceChanged}
 * for those writes too:
 * <pre>{@code
 * PreferencesNode prefs = PreferencesStore.node(userPreferenceManager, "my-plugin");
 * prefs.put("units", "metric");        // a string; put(key, true) and put(key, 42) store "true" and "42"
 * prefs.node("tags").putAsValues(set); // a string set: reads as a JSON array, e.g. '["a","b"]'
 * }</pre>
 * Use it on the EDT, like the rest of TAKX's API.
 */
public final class PreferencesStore
{
    /** The parent of every plugin's nodes, under TAKX's user preferences. */
    public static final String ROOT = "takx-reactive";
    /** The page store's node name under the plugin's node. */
    public static final String STORE = "preferences";
    /** Reserved for the bridge itself (BHV-TX-11's owned uids, if #48 needs them); never visible to the page. */
    public static final String RESERVED = "bridge";

    private PreferencesStore()
    {
    }

    /**
     * The store's path relative to TAKX's user preferences, for the plugin id {@code owner} (the id passed to
     * {@code ReactivePanel.builder}, {@code [a-z0-9._-]{1,64}}, so always one valid node name).
     */
    public static String path(String owner)
    {
        Objects.requireNonNull(owner, "owner");
        if (owner.isEmpty() || owner.indexOf('/') >= 0 || owner.length() > Preferences.MAX_NAME_LENGTH)
        {
            throw new IllegalArgumentException("not a plugin id: " + owner);
        }
        return ROOT + "/" + owner + "/" + STORE;
    }

    /** The plugin's store in TAKX's user preferences ({@code userPreferences} is TAKX's {@code IUserPreferenceManager}). EDT. */
    public static PreferencesNode node(IPreferenceManager userPreferences, String owner)
    {
        return userPreferences.node(new Entry(path(owner), userPreferences));
    }

    /** The java.util.prefs node behind {@link #node}, for its change listeners. EDT. */
    static Preferences preferences(IPreferenceManager userPreferences, String owner)
    {
        final Preferences p = new NodeAccess(node(userPreferences, owner)).preferences();
        if (p == null) throw new IllegalStateException("TAKX returned no preference node for " + owner);
        return p;
    }

    /**
     * The {@link IPreferenceEntry} that names a plugin's store, for {@code IPreferenceManager.node}. Only its key is
     * used. Values are never read or written through it: {@code IUserPreferenceManager.put} only accepts TAKX's own
     * user entries (it throws on others when it fires its change event), and its key would be split at {@code /}.
     * A named class (TAKX's Jandex).
     */
    static final class Entry implements IPreferenceEntry
    {
        private final String key;
        private final IPreferenceManager manager;
        private final List<IPreferenceEntryChangeListener> listeners = new CopyOnWriteArrayList<>();

        Entry(String key, IPreferenceManager manager)
        {
            this.key = key;
            this.manager = manager;
        }

        @Override
        public String getDefaultValue()
        {
            return null;
        }

        @Override
        public String getKey()
        {
            return key;
        }

        @Override
        public String name()
        {
            return key;
        }

        @Override
        public IPreferenceEntry getPreferenceEntry()
        {
            return this;
        }

        @Override
        public IPreferenceManager getPreferenceManager()
        {
            return manager;
        }

        @Override
        public List<IPreferenceEntryChangeListener> getChangeListeners()
        {
            return listeners;
        }

        @Override
        public boolean equals(Object o)
        {
            return o instanceof Entry e && e.key.equals(key) && e.manager == manager;
        }

        @Override
        public int hashCode()
        {
            return key.hashCode();
        }
    }

    /**
     * Reaches the {@link Preferences} node a {@link PreferencesNode} wraps ({@code rootNode} is protected), for its
     * change listeners: the only change notification that sees every writer of the node. A named class (Jandex).
     */
    static final class NodeAccess extends PreferencesNode
    {
        NodeAccess(PreferencesNode node)
        {
            super(node);
        }

        Preferences preferences()
        {
            return rootNode;
        }
    }
}
