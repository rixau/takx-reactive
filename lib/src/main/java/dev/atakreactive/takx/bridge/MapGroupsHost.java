package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;

import java.util.List;
import java.util.Map;

/**
 * What the map groups domain (#47) needs from TAKX, so its rules run in JUnit on a fake: TAKX's Explorer tree, its
 * user groups, the items under a group, and the plugin's record of the groups it created (BHV-TX-11). The real one is
 * {@link MapGroupsTakx}. Every method runs on the EDT.
 */
interface MapGroupsHost
{
    /** A group in the Explorer tree: its TAKX key, display name, direct map items and child groups (any order). */
    record Node(String key, String name, int itemCount, List<Node> children)
    {
        public Node
        {
            children = List.copyOf(children);
        }
    }

    /** The Explorer's top-level groups ({@code Home}'s children), each with its subtree. */
    List<Node> roots();

    /** Whether a group with this key is in the Explorer now. */
    boolean exists(String key);

    /** The current display name of the group with this key (the user may have renamed it), or null if it's gone. */
    String name(String key);

    /** Creates a TAKX user group (flat, under the Explorer's {@code Groups}) and returns its key, or null. */
    String createUserGroup(String name);

    /** Removes the group with this key from the Explorer; false if there was none. */
    boolean remove(String key);

    /** The map items in the group and its subgroups, each once. */
    List<MapItem> items(String key);

    /** Shows or hides a map item. */
    void setVisible(MapItem item, boolean visible);

    /**
     * The groups {@code owner} created through the bridge, key to the name it was created with, from the plugin's own {@code bridge}
     * preference node (docs/decisions/50-plugin-preference-store.md), so it survives a TAKX restart.
     */
    Map<String, String> owned(String owner);

    /** Records {@code key} as {@code owner}'s group named {@code name}. */
    void own(String owner, String key, String name);

    /** Forgets {@code key} as {@code owner}'s group. */
    void disown(String owner, String key);

    /** This bridge's host: a fake registered with its services (tests), else TAKX's own. EDT. */
    static MapGroupsHost of(BridgeContext ctx)
    {
        MapGroupsHost h;
        try
        {
            h = ctx.services.find(MapGroupsHost.class).orElse(null);
        } catch (TakxServices.Unavailable e)
        {
            h = null; // CDI has no such bean: TAKX's own
        }
        return h != null ? h : new MapGroupsTakx(ctx.services);
    }
}
