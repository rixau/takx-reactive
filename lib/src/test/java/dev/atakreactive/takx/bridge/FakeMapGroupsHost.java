package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A fake Explorer for the map groups domain (#47): groups with keys, names, map items and child groups, a
 * {@code Groups} node TAKX puts user groups under, item visibility, and the per-plugin owned-group records (shared by
 * every bridge on this host, as TAKX's preferences are across panels and restarts). Touched on the EDT by the domain
 * and on the test thread between {@code settle()} calls.
 */
final class FakeMapGroupsHost implements MapGroupsHost
{
    static final class Group
    {
        final String key;
        String name; // the user can rename it in TAKX
        final List<Group> children = new ArrayList<>();
        final List<MapItem> items = new ArrayList<>();

        Group(String key, String name)
        {
            this.key = key;
            this.name = name;
        }

        Group child(Group g)
        {
            children.add(g);
            return g;
        }
    }

    final List<Group> roots = new ArrayList<>();
    final Map<String, Map<String, String>> owned = new LinkedHashMap<>();
    final Map<MapItem, Boolean> visible = new IdentityHashMap<>();
    final List<String> calls = new ArrayList<>();
    private int next;
    /** Runs once, inside the second {@link #owned} call (the queued task's re-check, after the answer's read hop). */
    private Runnable atOwnedRead;
    private int ownedReadsLeft;

    /** Runs {@code r} inside the second {@link #owned} call from now (a write's task, after its answer's read hop). */
    void atSecondOwnedRead(Runnable r)
    {
        atOwnedRead(2, r);
    }

    /** Runs {@code r} inside the {@code n}-th {@link #owned} call from now. */
    void atOwnedRead(int n, Runnable r)
    {
        ownedReadsLeft = n;
        atOwnedRead = r;
    }

    /** A top-level group. */
    Group root(String name)
    {
        final Group g = new Group("path-" + (next++), name);
        roots.add(g);
        return g;
    }

    /** A user group made in TAKX (by the user or another plugin), under {@code Groups}. */
    Group userGroup(String name)
    {
        return groups().child(new Group("gov.takx.explorer.GROUP/Standard/" + (next++), name));
    }

    Group groups()
    {
        for (Group g : roots) if (g.name.equals("Groups")) return g;
        return root("Groups");
    }

    /** The group with this name anywhere, or null. */
    Group byKey(String key)
    {
        return byKey(roots, key);
    }

    Group named(String name)
    {
        return find(roots, name);
    }

    private static Group find(List<Group> gs, String name)
    {
        for (Group g : gs)
        {
            if (g.name.equals(name)) return g;
            final Group c = find(g.children, name);
            if (c != null) return c;
        }
        return null;
    }

    private Group byKey(List<Group> gs, String key)
    {
        for (Group g : gs)
        {
            if (g.key.equals(key)) return g;
            final Group c = byKey(g.children, key);
            if (c != null) return c;
        }
        return null;
    }

    private boolean unlink(List<Group> gs, String key)
    {
        for (Group g : gs)
        {
            if (g.key.equals(key))
            {
                gs.remove(g);
                return true;
            }
            if (unlink(g.children, key)) return true;
        }
        return false;
    }

    /** Deletes a group as a user would in TAKX's Explorer. */
    void deleteInTakx(String key)
    {
        unlink(roots, key);
    }

    @Override
    public List<Node> roots()
    {
        return nodes(roots);
    }

    private static List<Node> nodes(List<Group> gs)
    {
        final List<Node> out = new ArrayList<>();
        for (Group g : gs) out.add(new Node(g.key, g.name, g.items.size(), nodes(g.children)));
        return out;
    }

    @Override
    public boolean exists(String key)
    {
        return byKey(roots, key) != null;
    }

    @Override
    public String name(String key)
    {
        final Group g = byKey(roots, key);
        return g == null ? null : g.name;
    }

    @Override
    public String createUserGroup(String name)
    {
        calls.add("create " + name);
        return userGroup(name).key;
    }

    @Override
    public boolean remove(String key)
    {
        calls.add("remove " + key);
        return unlink(roots, key);
    }

    @Override
    public List<MapItem> items(String key)
    {
        final List<MapItem> out = new ArrayList<>();
        final Group g = byKey(roots, key);
        if (g != null) collect(g, out);
        return out;
    }

    private static void collect(Group g, List<MapItem> out)
    {
        for (MapItem i : g.items) if (!out.contains(i)) out.add(i);
        for (Group c : g.children) collect(c, out);
    }

    @Override
    public void setVisible(MapItem item, boolean v)
    {
        visible.put(item, v);
    }

    boolean isVisible(MapItem item)
    {
        return visible.getOrDefault(item, Boolean.TRUE);
    }

    @Override
    public Map<String, String> owned(String owner)
    {
        if (atOwnedRead != null && --ownedReadsLeft == 0) atOwnedRead.run();
        return new LinkedHashMap<>(owned.getOrDefault(owner, Map.of()));
    }

    @Override
    public void own(String owner, String key, String name)
    {
        owned.computeIfAbsent(owner, k -> new LinkedHashMap<>()).put(key, name);
    }

    @Override
    public void disown(String owner, String key)
    {
        final Map<String, String> m = owned.get(owner);
        if (m != null) m.remove(key);
    }
}
