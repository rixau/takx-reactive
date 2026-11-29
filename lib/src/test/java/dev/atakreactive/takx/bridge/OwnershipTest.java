package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;
import gov.takx.api.mapobject.IMapObject;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BHV-TX-11 helpers: tag only what our call created, never overwrite, EDT only, reserved keys. */
class OwnershipTest
{
    @Test
    void aCreatedItemIsTaggedOnceAndAForeignTagIsNeverOverwritten() throws Exception
    {
        final Map<String, String> meta = new HashMap<>();
        final MapItem ours = FakeItems.item("m1", meta);
        assertEquals(Ownership.Stamp.STAMPED, Edt.call(() -> Ownership.stampCreated(ours, "plugin-a")));
        assertEquals("plugin-a", meta.get(Ownership.OWNER_KEY));
        assertEquals(Ownership.Stamp.ALREADY_OURS, Edt.call(() -> Ownership.stampCreated(ours, "plugin-a")));

        final MapItem theirs = FakeItems.item("m2", new HashMap<>(Map.of(Ownership.OWNER_KEY, "plugin-b")));
        assertEquals(Ownership.Stamp.FOREIGN, Edt.call(() -> Ownership.stampCreated(theirs, "plugin-a")));
        assertEquals("plugin-b", Edt.call(() -> Ownership.ownerOf(theirs)));
    }

    @Test
    void ownershipComesOnlyFromTheTag() throws Exception
    {
        final MapItem untagged = FakeItems.item("u");
        final MapItem empty = FakeItems.item("e", new HashMap<>(Map.of(Ownership.OWNER_KEY, "")));
        final MapItem a = FakeItems.item("a", new HashMap<>(Map.of(Ownership.OWNER_KEY, "plugin-a")));
        assertTrue(Edt.call(() -> {
            assertNull(Ownership.ownerOf(untagged));
            assertNull(Ownership.ownerOf(empty));
            assertFalse(Ownership.isOwnedBy(untagged, "plugin-a"));
            assertFalse(Ownership.isOwnedBy(a, null));
            assertFalse(Ownership.ownedBy("plugin-b").test(a));
            assertFalse(Ownership.ownedBy("plugin-a").test(null));
            return Ownership.ownedBy("plugin-a").test(a);
        }));
    }

    @Test
    void theInitializerStampsOnlyANewObjectAndTellsAnExistingOneApart()
    {
        final Map<String, String> meta = new HashMap<>();
        final IMapObject fresh = mapObject("m1", meta);
        final java.util.List<String> setup = new java.util.ArrayList<>();
        // TAKX built a new object and called the initializer: stamped, and the returned object is that one.
        final Ownership.StampingInitializer init = new Ownership.StampingInitializer("plugin-a", o -> setup.add(o.getUid()));
        init.accept(fresh);
        assertTrue(init.createdNew(fresh));
        assertEquals("plugin-a", meta.get(Ownership.OWNER_KEY));
        assertEquals(java.util.List.of("m1"), setup);

        // getOrCreate found an existing object: the initializer never ran, the create is refused, nothing stamped.
        final Map<String, String> existingMeta = new HashMap<>();
        final IMapObject existing = mapObject("m2", existingMeta);
        final Ownership.StampingInitializer none = new Ownership.StampingInitializer("plugin-a", null);
        assertFalse(none.createdNew(existing));
        assertNull(none.stamp());
        assertNull(existingMeta.get(Ownership.OWNER_KEY));

        // The initializer ran for one object but TAKX returned another.
        final Ownership.StampingInitializer other = new Ownership.StampingInitializer("plugin-a", null);
        other.accept(mapObject("m3", new HashMap<>()));
        assertFalse(other.createdNew(existing));

        // A new object somehow already tagged by someone else: never overwritten, not ours.
        final Map<String, String> tagged = new HashMap<>(Map.of(Ownership.OWNER_KEY, "plugin-b"));
        final IMapObject foreign = mapObject("m4", tagged);
        final Ownership.StampingInitializer f = new Ownership.StampingInitializer("plugin-a", null);
        f.accept(foreign);
        assertFalse(f.createdNew(foreign));
        assertEquals("plugin-b", tagged.get(Ownership.OWNER_KEY));
    }

    private static IMapObject mapObject(String uid, Map<String, String> meta)
    {
        final MapItem item = FakeItems.item(uid, meta);
        return (IMapObject) java.lang.reflect.Proxy.newProxyInstance(IMapObject.class.getClassLoader(),
                new Class<?>[] {IMapObject.class}, (p, m, a) -> m.invoke(item, a));
    }

    @Test
    void onlyOnTheEdt()
    {
        final MapItem item = FakeItems.item("x");
        assertThrows(IllegalStateException.class, () -> Ownership.ownerOf(item));
        assertThrows(IllegalStateException.class, () -> Ownership.stampCreated(item, "plugin-a"));
    }

    @Test
    void reservedKeys()
    {
        assertTrue(Ownership.isReservedKey("takx-reactive.owner"));
        assertTrue(Ownership.isReservedKey("takx-reactive.anything"));
        assertFalse(Ownership.isReservedKey("takx-reactive"));
        assertFalse(Ownership.isReservedKey("owner"));
        assertFalse(Ownership.isReservedKey(null));
    }
}
