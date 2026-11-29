package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;

import javax.swing.SwingUtilities;
import java.util.function.Predicate;

/**
 * Plugin ownership of map items (spec/behavior/takx.md BHV-TX-11, as tightened by #54 / PR #56): the owner is the plugin id
 * the panel was built with, stamped on the item as the string meta {@value #OWNER_KEY}. Ownership comes only from
 * that tag; nothing a page sends can set or change it.
 * <p>
 * The rules these helpers enforce, so domains follow them by construction:
 * <ul>
 * <li><b>Tag only the object our own call created.</b> {@link #stampCreated} takes the item object the bridge's own
 * TAKX create call just returned, in that same EDT task. Never an item found by uid, and never later: a create never
 * adopts an item that already exists (it fails instead), and nothing is tagged by watching for a uid to appear. It
 * never overwrites a tag either.</li>
 * <li><b>Check and act in one EDT task.</b> Every helper is EDT-only. A write on an existing item resolves it, checks
 * the tag and changes it inside one EDT task ({@link BridgeCalls#guardedWrite} with {@link #ownedBy}). A check made
 * at call time on the JavaFX thread only decides the answer; it never licenses the change, since another plugin's
 * write or a delete-and-recreate can happen in between.</li>
 * <li><b>Reserved keys.</b> Every key starting {@value #RESERVED_PREFIX} is refused by the three metadata setters
 * ({@link #isReservedKey}).</li>
 * </ul>
 */
final class Ownership
{
    /** The meta key holding the owning plugin's id. */
    static final String OWNER_KEY = "takx-reactive.owner";
    /** Keys starting with this are the bridge's own; pages can't set them. */
    static final String RESERVED_PREFIX = "takx-reactive.";

    /** What {@link #stampCreated} found. */
    enum Stamp
    {
        /** The item had no owner tag; it now carries this plugin's. */
        STAMPED,
        /** The item already carried this plugin's tag (left as is). */
        ALREADY_OURS,
        /** The item carries another owner's tag, which was left alone: it wasn't ours to tag. */
        FOREIGN
    }

    private Ownership()
    {
    }

    /** Whether {@code key} is reserved for the bridge (null counts as not reserved; validate it separately). */
    static boolean isReservedKey(String key)
    {
        return key != null && key.startsWith(RESERVED_PREFIX);
    }

    /** The item's owner tag, or null if it has none (an empty tag counts as none). EDT. */
    static String ownerOf(MapItem item)
    {
        requireEdt();
        final String v = item.getMetaString(OWNER_KEY, null);
        return v == null || v.isEmpty() ? null : v;
    }

    /** Whether {@code item} carries {@code plugin}'s owner tag. EDT. */
    static boolean isOwnedBy(MapItem item, String plugin)
    {
        return plugin != null && plugin.equals(ownerOf(item));
    }

    /** {@link #isOwnedBy} as a predicate, for {@link BridgeCalls#guardedWrite}. */
    static Predicate<MapItem> ownedBy(String plugin)
    {
        return item -> item != null && isOwnedBy(item, plugin);
    }

    /**
     * Tags {@code created} as {@code plugin}'s. {@code created} must be the object the bridge's own TAKX create call
     * returned, in the same EDT task as that call (BHV-TX-11); never an item looked up by uid. A tag already on it is
     * never overwritten ({@link Stamp#FOREIGN}: the caller treats the create as failed and releases its uid).
     */
    static Stamp stampCreated(MapItem created, String plugin)
    {
        if (plugin == null || plugin.isEmpty()) throw new IllegalArgumentException("no plugin id");
        final String current = ownerOf(created);
        if (current == null)
        {
            created.setMetaString(OWNER_KEY, plugin);
            return Stamp.STAMPED;
        }
        return current.equals(plugin) ? Stamp.ALREADY_OURS : Stamp.FOREIGN;
    }

    private static void requireEdt()
    {
        if (!SwingUtilities.isEventDispatchThread())
        {
            throw new IllegalStateException("ownership is read and stamped on the EDT, in the task that acts on it");
        }
    }
}
