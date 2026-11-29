package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import gov.tak.api.maps.MapItem;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Map groups on TAKX's Explorer: the implementation behind {@link MapGroupsBridge} (spec/contract/mapgroups.yaml),
 * owned by #47. The owner chose a partial mapping with recorded differences (docs/decisions/47-map-groups-spike.md):
 * <ul>
 * <li>{@code getMapGroups}: the Explorer's top-level groups and their subtrees, each level sorted by name
 * ({@link #ORDER}); {@code itemCount} = map items directly in the group (BHV-GE-33).</li>
 * <li>{@code createMapGroup}: a TAKX user group, which TAKX always puts under the Explorer's {@code Groups} (user
 * groups are flat). A non-empty {@code parentName} is refused with {@code 'false'}; nothing is nested. {@code 'false'}
 * also for an empty name, one over {@link #MAX_NAME_LENGTH} characters, or one this plugin already owns (or is
 * creating), BHV-GE-35.</li>
 * <li>Names are TAKX's current display names: a group the user renamed is matched by its new name only.</li>
 * <li>{@code removeMapGroup}: only a group this plugin created (BHV-GE-36). Groups carry no metadata, so the plugin's
 * created group keys are kept in its reserved {@code bridge} preference node, by plugin id, so any of its panels can
 * remove them; a recorded key no longer in TAKX is not ownership. The groups aren't saved with TAKX's Explorer
 * ({@link MapGroupsTakx#createUserGroup}). The removal task resolves and re-checks ownership itself (BHV-TX-11).</li>
 * <li>{@code setGroupVisible}: TAKX groups have no visibility, so it shows or hides the map items in the group and its
 * subgroups <b>that this plugin owns</b> (owner tag, BHV-TX-11), as they are when the task runs. Items added later
 * keep their own visibility; other plugins' and the user's items are never changed. The group is matched among this
 * plugin's groups first, then by name in {@code getMapGroups}' order (BHV-GE-37).</li>
 * <li>{@code destroy()} removes the groups created through this panel that the plugin still owns (BHV-TX-10).</li>
 * </ul>
 * Writes answer on the JavaFX thread and apply on the EDT ({@link BridgeCalls}); names being created are held in
 * {@link #pendingNames} so a second create of the same name answers {@code 'false'} and a remove or visibility change
 * right after a create queues behind it.
 */
final class MapGroupsDomain
{
    /** Every {@code bridge.ts} method of this domain is implemented. */
    static final Pending PENDING = Pending.NONE;
    /** Map groups emit no event (BHV-GE-34). */
    static final List<String> EVENTS = List.of();

    /** The stable order of {@code getMapGroups} at every level: name ignoring case, then name, then TAKX key. */
    static final Comparator<MapGroupsHost.Node> ORDER = Comparator
            .comparing(MapGroupsHost.Node::name, String.CASE_INSENSITIVE_ORDER)
            .thenComparing(MapGroupsHost.Node::name)
            .thenComparing(MapGroupsHost.Node::key, Comparator.nullsFirst(Comparator.naturalOrder()));

    /** The ownership record keeps the name as a preference value, whose limit this is. */
    static final int MAX_NAME_LENGTH = java.util.prefs.Preferences.MAX_VALUE_LENGTH;

    private final BridgeContext ctx;
    /** Group names whose create is accepted and not yet run (JavaFX thread). */
    private final PendingCreates pendingNames;
    /** Keys of groups created through this panel: what destroy() removes (BHV-TX-10). EDT only. */
    private final Set<String> createdHere = new LinkedHashSet<>();
    /** EDT only. */
    private MapGroupsHost host;

    MapGroupsDomain(BridgeContext ctx)
    {
        this.ctx = ctx;
        this.pendingNames = new PendingCreates(() -> System.nanoTime() / 1_000_000, ctx.events::postToFx);
        ctx.onDestroyed(new RemoveCreated(this));
    }

    private MapGroupsHost host()
    {
        if (host == null) host = MapGroupsHost.of(ctx);
        return host;
    }

    // --- getMapGroups

    String getMapGroups()
    {
        return ctx.calls.read("getMapGroups", () -> encode(host().roots()), "[]");
    }

    /** {@code MapGroupData[]} for {@code nodes}, each level in {@link #ORDER}. */
    static String encode(List<MapGroupsHost.Node> nodes)
    {
        return Json.encode(data(nodes, 0));
    }

    private static List<Object> data(List<MapGroupsHost.Node> nodes, int depth)
    {
        final List<Object> out = new ArrayList<>();
        if (depth >= MapGroupsTakx.MAX_DEPTH) return out;
        for (MapGroupsHost.Node n : sorted(nodes))
        {
            out.add(Json.obj()
                    .string("name", n.name())
                    .value("childGroups", data(n.children(), depth + 1))
                    .number("itemCount", n.itemCount(), 0)
                    .fields());
        }
        return out;
    }

    static List<MapGroupsHost.Node> sorted(List<MapGroupsHost.Node> nodes)
    {
        final List<MapGroupsHost.Node> s = new ArrayList<>(nodes);
        s.sort(ORDER);
        return s;
    }

    // --- createMapGroup

    String createMapGroup(String name, String parentName)
    {
        final String r = ctx.calls.create("createMapGroup", pendingNames, () -> {
            if (name == null || name.isEmpty()) throw new BridgeCalls.InvalidInput("empty name");
            if (name.length() > MAX_NAME_LENGTH) throw new BridgeCalls.InvalidInput("name longer than " + MAX_NAME_LENGTH);
            if (parentName != null && !parentName.isEmpty())
            {
                throw new BridgeCalls.InvalidInput("TAKX user groups are flat; parent '" + parentName + "' refused");
            }
            final String owner = ctx.owner();
            final boolean taken = ctx.calls.read("createMapGroup", () -> ownedGroup(owner, name) != null, Boolean.TRUE);
            if (taken) throw new BridgeCalls.InvalidInput("this plugin already has a group named " + name);
            return new BridgeCalls.Create(name, () -> createNow(owner, name));
        });
        return "null".equals(r) ? "false" : "true";
    }

    /** The create's EDT task: checks again, creates, records ownership, all in this task. */
    private boolean createNow(String owner, String name)
    {
        // A create accepted before destroy() but run after it would outlive the panel (BHV-TX-10): refuse it.
        if (owner == null || ctx.isDestroyed()) return false;
        final MapGroupsHost h = host();
        if (ownedGroup(owner, name) != null) return false;
        forgetGone(owner);
        final String key = h.createUserGroup(name);
        if (key == null) return false;
        h.own(owner, key, name);
        createdHere.add(key);
        return true;
    }

    /** Drops this plugin's records of groups that are no longer in TAKX (the user deleted them). */
    private void forgetGone(String owner)
    {
        final MapGroupsHost h = host();
        for (String k : h.owned(owner).keySet())
        {
            if (!h.exists(k)) h.disown(owner, k);
        }
    }

    /**
     * The key of this plugin's live group whose <b>current</b> name is {@code name}, or null. EDT. Ownership is the
     * group's TAKX key; its name is TAKX's display name now, so after the user renames the plugin's {@code Ops} to
     * {@code Mine}, {@code Mine} is the plugin's group and {@code Ops} names nothing of the plugin's.
     */
    private String ownedGroup(String owner, String name)
    {
        if (owner == null) return null;
        final MapGroupsHost h = host();
        for (String k : h.owned(owner).keySet())
        {
            if (name.equals(h.name(k))) return k;
        }
        return null;
    }

    // --- removeMapGroup

    String removeMapGroup(String name)
    {
        final String owner = ctx.owner();
        return ctx.calls.guardedWrite("removeMapGroup", pendingNames, name, () -> requireName(name),
                () -> ownedGroup(owner, name), k -> true, k -> {
                    host().remove(k);
                    host().disown(owner, k);
                    createdHere.remove(k);
                });
    }

    // --- setGroupVisible

    String setGroupVisible(String name, String visible)
    {
        final String owner = ctx.owner();
        final boolean show = "true".equalsIgnoreCase(visible);
        return ctx.calls.guardedWrite("setGroupVisible", pendingNames, name, () -> requireName(name),
                () -> anyGroup(owner, name), k -> true, k -> {
                    for (MapItem i : host().items(k))
                    {
                        if (Ownership.isOwnedBy(i, owner)) host().setVisible(i, show);
                    }
                });
    }

    /** This plugin's group named {@code name}, else the first group of that name in {@code getMapGroups}' order. EDT. */
    private String anyGroup(String owner, String name)
    {
        final String own = ownedGroup(owner, name);
        return own != null ? own : find(host().roots(), name, 0);
    }

    private static String find(List<MapGroupsHost.Node> nodes, String name, int depth)
    {
        if (depth >= MapGroupsTakx.MAX_DEPTH) return null;
        for (MapGroupsHost.Node n : sorted(nodes))
        {
            if (name.equals(n.name())) return n.key();
            final String c = find(n.children(), name, depth + 1);
            if (c != null) return c;
        }
        return null;
    }

    private static void requireName(String name)
    {
        if (name == null || name.isEmpty()) throw new BridgeCalls.InvalidInput("empty name");
    }

    // --- destroy

    /** BHV-TX-10: removes the groups created through this panel that the plugin still owns. EDT. */
    void removeCreated()
    {
        final String owner = ctx.owner();
        if (owner == null || createdHere.isEmpty()) return;
        final MapGroupsHost h = host();
        final Map<String, String> owned = h.owned(owner);
        for (String k : createdHere)
        {
            if (!owned.containsKey(k)) continue;
            try
            {
                h.remove(k);
                h.disown(owner, k);
            } catch (RuntimeException e)
            {
                TakxBridge.log.warn("[takx-reactive] destroy: removing map group {} failed", k, e);
            }
        }
        createdHere.clear();
    }

    /** The destroy hook. A named class (Jandex). */
    static final class RemoveCreated implements Runnable
    {
        private final MapGroupsDomain domain;

        RemoveCreated(MapGroupsDomain domain)
        {
            this.domain = domain;
        }

        @Override
        public void run()
        {
            domain.removeCreated();
        }
    }
}
