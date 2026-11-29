package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * One {@code mapItemsChanged} batch, coalesced per uid (BHV-MI-23, BHV-MI-41): atak-reactive's
 * {@code PendingMapItemBatch} with its removal race fixed.
 * <p>
 * The stream ({@link EventStream} + {@link Batcher}) appends {@link Change}s in the order its lock admitted them; this
 * folds that ordered list into the net result when the batch flushes. Folding the admitted order is the same as
 * applying the rules under the lock at append time, so an update serialized before a removal but appended after it
 * is discarded: <b>an update never follows a removal of the same uid</b> unless the uid was re-added in the batch
 * (then it replaces the {@code added} entry). atak-reactive checked the update outside the lock and a removed item
 * came back in JS.
 * <p>
 * Rules: an update of a uid in {@code added} replaces that entry; an add drops a pending update; a remove drops a
 * pending add and update and records the uid once; remove then add keeps the uid in both {@code removed} and
 * {@code added}; repeated updates keep the latest; each array keeps first-insertion order per uid. The SDK applies
 * removed, then updated, then added (BHV-MI-24).
 */
final class MapItemsBatch
{
    /** What happened to an item. */
    enum Kind
    {
        ADDED, UPDATED, REMOVED
    }

    /** One observed change: the item's MapItemData serialized when the change was seen (BHV-MI-27). */
    static final class Change
    {
        final Kind kind;
        final String uid;
        /** The item's state; null for a removal. */
        final Json.Obj data;

        private Change(Kind kind, String uid, Json.Obj data)
        {
            this.kind = Objects.requireNonNull(kind, "kind");
            this.uid = Objects.requireNonNull(uid, "uid");
            this.data = data;
        }

        static Change added(String uid, Json.Obj data)
        {
            return new Change(Kind.ADDED, uid, Objects.requireNonNull(data, "data"));
        }

        static Change updated(String uid, Json.Obj data)
        {
            return new Change(Kind.UPDATED, uid, Objects.requireNonNull(data, "data"));
        }

        static Change removed(String uid)
        {
            return new Change(Kind.REMOVED, uid, null);
        }

        @Override
        public String toString()
        {
            return kind + " " + uid;
        }
    }

    private final Map<String, Json.Obj> added = new LinkedHashMap<>();
    private final Set<String> removed = new LinkedHashSet<>();
    private final Map<String, Json.Obj> updated = new LinkedHashMap<>();

    /** Folds {@code changes}, in order. */
    static MapItemsBatch of(List<Change> changes)
    {
        final MapItemsBatch b = new MapItemsBatch();
        for (Change c : changes) b.apply(c);
        return b;
    }

    void apply(Change c)
    {
        switch (c.kind)
        {
            case ADDED -> {
                // A pending update predates this state: stale.
                updated.remove(c.uid);
                added.put(c.uid, c.data);
            }
            case UPDATED -> {
                if (added.containsKey(c.uid)) added.put(c.uid, c.data);
                else if (!removed.contains(c.uid)) updated.put(c.uid, c.data); // BHV-MI-41: never after a removal
            }
            case REMOVED -> {
                added.remove(c.uid);
                updated.remove(c.uid);
                removed.add(c.uid);
            }
        }
    }

    boolean isEmpty()
    {
        return added.isEmpty() && removed.isEmpty() && updated.isEmpty();
    }

    List<String> addedUids()
    {
        return List.copyOf(added.keySet());
    }

    List<String> removedUids()
    {
        return List.copyOf(removed);
    }

    List<String> updatedUids()
    {
        return List.copyOf(updated.keySet());
    }

    /** The event's JSON ({@code MapItemsChangedEvent}), or null when the batch nets to nothing. */
    String toJson()
    {
        if (isEmpty()) return null;
        return Json.obj()
                .value("added", new ArrayList<Object>(added.values()))
                .value("removed", new ArrayList<Object>(removed))
                .value("updated", new ArrayList<Object>(updated.values()))
                .text();
    }

    /** The stream's {@link EventStream.Serializer}: fold, then encode. */
    static String serialize(List<Change> changes)
    {
        return of(changes).toJson();
    }
}
