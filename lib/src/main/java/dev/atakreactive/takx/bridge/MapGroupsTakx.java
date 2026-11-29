package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;
import gov.takx.api.explorer.IExplorable;
import gov.takx.api.explorer.IExplorerDelegate;
import gov.takx.api.explorer.IExplorerManagerDelegate;
import gov.takx.api.explorer.IManualExplorableGroup;
import gov.takx.api.explorer.IMapObjectExplorable;
import gov.takx.api.mapobject.IMapObject;
import gov.takx.api.preferences.IUserPreferenceManager;
import gov.takx.platform.preferences.PreferencesNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@link MapGroupsHost} on TAKX 5.8's Explorer (docs/decisions/47-map-groups-spike.md): the default explorer of
 * {@code IExplorerManagerDelegate}; the tree from its root ({@code Home}) down through {@code getChildren}; user groups
 * from {@code createManualGroup}, marked not to be saved with TAKX's Explorer state; removal with
 * {@code removeExplorable}; item visibility with {@code IMapObject.setVisible} (TAKX groups have none). Owned group
 * keys live in {@code takx-reactive/<plugin id>/bridge/mapGroups} in TAKX's user preferences. EDT only.
 */
final class MapGroupsTakx implements MapGroupsHost
{
    /** Deeper than any Explorer tree; guards a cycle TAKX's DAG-like model could form. */
    static final int MAX_DEPTH = 32;
    /** The owned-groups node under the plugin's reserved {@code bridge} node. */
    static final String OWNED_NODE = "mapGroups";

    private final TakxServices services;

    MapGroupsTakx(TakxServices services)
    {
        this.services = services;
    }

    private IExplorerDelegate explorer()
    {
        final IExplorerDelegate d = services.get(IExplorerManagerDelegate.class).getDefaultExplorerDelegate();
        if (d == null) throw new TakxServices.Unavailable("TAKX has no default explorer", null);
        return d;
    }

    /** The Explorer's root: the top ancestor of any explorable (TAKX doesn't list it), or null when it's empty. */
    private static IExplorable root(IExplorerDelegate x)
    {
        for (IExplorable e : x.getExplorables())
        {
            IExplorable top = e;
            for (int i = 0; i < MAX_DEPTH; i++)
            {
                final IExplorable p = x.getParent(top);
                if (p == null) return top;
                top = p;
            }
        }
        return null;
    }

    @Override
    public List<Node> roots()
    {
        final IExplorerDelegate x = explorer();
        final IExplorable root = root(x);
        if (root == null) return List.of();
        return childGroups(x, root, 0, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static List<Node> childGroups(IExplorerDelegate x, IExplorable parent, int depth, Set<IExplorable> path)
    {
        final List<Node> out = new ArrayList<>();
        if (depth >= MAX_DEPTH || !path.add(parent)) return out;
        for (IExplorable c : children(x, parent))
        {
            if (!c.isGroup() || path.contains(c)) continue;
            int items = 0;
            for (IExplorable i : children(x, c)) if (i instanceof IMapObjectExplorable) items++;
            out.add(new Node(c.getUniqueKey(), String.valueOf(c.getDisplayName()), items, childGroups(x, c, depth + 1, path)));
        }
        path.remove(parent);
        return out;
    }

    private static Collection<IExplorable> children(IExplorerDelegate x, IExplorable e)
    {
        final Set<IExplorable> c = x.getChildren(e);
        return c == null ? List.of() : new ArrayList<>(c);
    }

    /**
     * The group with this key, or null: {@code getExplorable(key)}, and if that isn't a group (only user groups were
     * seen to resolve that way in the spike), a walk of the tree from its root, as {@link #roots} sees it.
     */
    private static IExplorable group(IExplorerDelegate x, String key)
    {
        if (key == null) return null;
        final IExplorable e = x.getExplorable(key);
        if (e != null && e.isGroup()) return e;
        final IExplorable root = root(x);
        return root == null ? null : find(x, root, key, 0, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static IExplorable find(IExplorerDelegate x, IExplorable g, String key, int depth, Set<IExplorable> seen)
    {
        if (depth >= MAX_DEPTH || !seen.add(g)) return null;
        for (IExplorable c : children(x, g))
        {
            if (!c.isGroup()) continue;
            if (key.equals(c.getUniqueKey())) return c;
            final IExplorable f = find(x, c, key, depth + 1, seen);
            if (f != null) return f;
        }
        return null;
    }

    @Override
    public boolean exists(String key)
    {
        return group(explorer(), key) != null;
    }

    @Override
    public String name(String key)
    {
        final IExplorable g = group(explorer(), key);
        return g == null ? null : String.valueOf(g.getDisplayName());
    }

    @Override
    public String createUserGroup(String name)
    {
        final IManualExplorableGroup g = explorer().createManualGroup(name);
        if (g == null) return null;
        // TAKX saves its Explorer before plugins stop at exit, so a saved group would outlive the destroy() that
        // removes it (BHV-TX-10) and come back after a restart with no owner (seen in TAKX). Not saved, it can't.
        g.setPersist(false);
        return g.getUniqueKey();
    }

    @Override
    public boolean remove(String key)
    {
        final IExplorerDelegate x = explorer();
        final IExplorable g = group(x, key);
        return g != null && x.removeExplorable(g, false);
    }

    @Override
    public List<MapItem> items(String key)
    {
        final IExplorerDelegate x = explorer();
        final IExplorable g = group(x, key);
        final Map<IMapObject, Boolean> out = new IdentityHashMap<>();
        if (g != null) collect(x, g, 0, Collections.newSetFromMap(new IdentityHashMap<>()), out);
        return new ArrayList<>(out.keySet());
    }

    private static void collect(IExplorerDelegate x, IExplorable g, int depth, Set<IExplorable> seen, Map<IMapObject, Boolean> out)
    {
        if (depth >= MAX_DEPTH || !seen.add(g)) return;
        for (IExplorable c : children(x, g))
        {
            if (c instanceof IMapObjectExplorable m)
            {
                final IMapObject o = m.getMapObject();
                if (o != null) out.put(o, Boolean.TRUE);
            } else if (c.isGroup())
            {
                collect(x, c, depth + 1, seen, out);
            }
        }
    }

    @Override
    public void setVisible(MapItem item, boolean visible)
    {
        if (item instanceof IMapObject o) o.setVisible(visible); // every item items() returns is one
    }

    private PreferencesNode ownedNode(String owner)
    {
        // Validates the plugin id as the page store does; the node is the store's reserved sibling.
        final String store = PreferencesStore.path(owner);
        final String path = store.substring(0, store.length() - PreferencesStore.STORE.length()) + PreferencesStore.RESERVED
                + "/" + OWNED_NODE;
        final IUserPreferenceManager prefs = services.get(IUserPreferenceManager.class);
        return prefs.node(new PreferencesStore.Entry(path, prefs));
    }

    @Override
    public Map<String, String> owned(String owner)
    {
        final PreferencesNode n = ownedNode(owner);
        final Map<String, String> out = new LinkedHashMap<>();
        for (String k : n.keys()) out.put(k, n.get(k, ""));
        return out;
    }

    @Override
    public void own(String owner, String key, String name)
    {
        ownedNode(owner).put(key, name);
        save();
    }

    @Override
    public void disown(String owner, String key)
    {
        ownedNode(owner).remove(key);
        save();
    }

    /** Writes TAKX's user preferences now, so the record survives a TAKX that doesn't exit cleanly (rare: a group write). */
    private void save()
    {
        if (!services.get(IUserPreferenceManager.class).savePreferences())
        {
            TakxBridge.log.warn("[takx-reactive] map groups: TAKX didn't save its user preferences; the record is saved at exit");
        }
    }
}
