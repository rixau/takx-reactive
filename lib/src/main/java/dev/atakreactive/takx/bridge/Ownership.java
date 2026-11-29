package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;
import gov.takx.api.mapobject.IMapObject;

import javax.swing.SwingUtilities;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Plugin ownership of map items (spec/behavior/takx.md BHV-TX-11, as tightened by #54 / PR #56): the owner is the plugin id
 * the panel was built with, stamped on the item as the string meta {@value #OWNER_KEY}. Ownership comes only from
 * that tag; nothing a page sends can set or change it.
 * <p>
 * The rules these helpers enforce, so domains follow them by construction:
 * <ul>
 * <li><b>Tag only the object our own call created, and only a new one.</b> For map objects, the stamp runs inside
 * TAKX's {@code MapObjectSpec.initializer} ({@link StampingInitializer}), which TAKX calls only for a freshly built
 * object; if it didn't run, the returned object already existed and the create is refused ({@link
 * StampingInitializer#createdNew}). For an object the bridge built itself and then added, {@link #stampCreated}
 * tags that object reference in the same EDT task. Never an item found by uid, never later, never by watching for a
 * uid to appear; a create never adopts an existing item; a tag is never overwritten.</li>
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

    /**
     * What {@link #ownerOf} reports for a tag that isn't a string (any plugin using TAKX's API directly can store, say,
     * a boolean under the key, and TAKX's {@code getMetaString} then throws). It never equals a plugin id
     * ({@code RuntimeData.validId}: {@code [a-z0-9._-]}), so such an item is foreign to everyone and is never re-tagged.
     */
    static final String MALFORMED = "<malformed owner tag>";

    /**
     * The item's owner tag, or null if it has none (an empty tag counts as none); {@link #MALFORMED} if the stored
     * value isn't a string or can't be read. Never throws for one bad item (#46 review round 1). EDT.
     */
    static String ownerOf(MapItem item)
    {
        requireEdt();
        return rawOwner(item);
    }

    /** {@link #ownerOf} without the thread check (the initializer runs inside TAKX's create call). */
    static String rawOwner(MapItem item)
    {
        final String v;
        try
        {
            v = item.getMetaString(OWNER_KEY, "");
        } catch (RuntimeException e)
        {
            return MALFORMED; // TAKX: "Wrong type for 'takx-reactive.owner'; wanted String, got Boolean"
        }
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

    /**
     * The owner stamp as a {@code MapObjectSpec.Builder.initializer} (BHV-TX-11 after #56): pass it to
     * {@code getOrCreateMapObject}; TAKX calls it only when it builds a new object, before registering it. It runs
     * {@code then} (the domain's own setup, may be null) and stamps the plugin's tag if the object has none. After
     * the call, {@link #createdNew} tells whether the returned object is the one it initialized; if not, the object
     * already existed and the create must be refused (nothing stamped, uid released). One instance per create call.
     * A named class (TAKX's Jandex refuses anonymous classes in lambdas).
     */
    static final class StampingInitializer implements Consumer<IMapObject>
    {
        private final String plugin;
        private final Consumer<IMapObject> then;
        private IMapObject initialized;
        private Stamp stamp;

        StampingInitializer(String plugin, Consumer<IMapObject> then)
        {
            if (plugin == null || plugin.isEmpty()) throw new IllegalArgumentException("no plugin id");
            this.plugin = plugin;
            this.then = then;
        }

        /** Called by TAKX inside the create call, for a new object only. */
        @Override
        public void accept(IMapObject created)
        {
            if (then != null) then.accept(created);
            final String current = rawOwner(created);
            if (current == null)
            {
                created.setMetaString(OWNER_KEY, plugin);
                stamp = Stamp.STAMPED;
            } else
            {
                stamp = current.equals(plugin) ? Stamp.ALREADY_OURS : Stamp.FOREIGN;
            }
            initialized = created;
        }

        /**
         * Whether {@code returned} (what the create call returned) is the new object this initializer stamped. False
         * if TAKX returned an existing object (the initializer never ran, or ran for another object) or the new
         * object already carried another owner's tag.
         */
        boolean createdNew(IMapObject returned)
        {
            return returned != null && returned == initialized && stamp == Stamp.STAMPED;
        }

        /** What the initializer found, or null if TAKX never called it. */
        Stamp stamp()
        {
            return stamp;
        }
    }

    private static void requireEdt()
    {
        if (!SwingUtilities.isEventDispatchThread())
        {
            throw new IllegalStateException("ownership is read and stamped on the EDT, in the task that acts on it");
        }
    }
}
