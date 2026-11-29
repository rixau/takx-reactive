package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;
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
