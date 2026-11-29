package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** atak-reactive's PendingMapItemBatchTest cases (BHV-MI-23), plus the removal race it had (BHV-MI-41). */
class MapItemsBatchTest
{
    private static Json.Obj item(String uid, String title)
    {
        return Json.obj().string("uid", uid).string("title", title);
    }

    private static MapItemsBatch.Change add(String uid, String title)
    {
        return MapItemsBatch.Change.added(uid, item(uid, title));
    }

    private static MapItemsBatch.Change upd(String uid, String title)
    {
        return MapItemsBatch.Change.updated(uid, item(uid, title));
    }

    private static MapItemsBatch.Change rem(String uid)
    {
        return MapItemsBatch.Change.removed(uid);
    }

    private static String json(MapItemsBatch.Change... cs)
    {
        return MapItemsBatch.serialize(List.of(cs));
    }

    @Test
    void startsEmpty()
    {
        assertTrue(MapItemsBatch.of(List.of()).isEmpty());
        assertEquals(null, json());
    }

    @Test
    void updateOfItemAddedInSameBatchReplacesTheAddedEntry()
    {
        assertEquals("{\"added\":[{\"uid\":\"m1\",\"title\":\"UPDATED\"}],\"removed\":[],\"updated\":[]}",
                json(add("m1", "Marker"), upd("m1", "UPDATED")));
    }

    @Test
    void removalDropsPendingUpdateAndAddition()
    {
        assertEquals("{\"added\":[],\"removed\":[\"m1\"],\"updated\":[]}", json(upd("m1", "x"), rem("m1")));
        assertEquals("{\"added\":[],\"removed\":[\"m1\"],\"updated\":[]}", json(add("m1", "x"), rem("m1")));
    }

    @Test
    void reAddAfterRemovalKeepsBoth()
    {
        assertEquals("{\"added\":[{\"uid\":\"m1\",\"title\":\"Again\"}],\"removed\":[\"m1\"],\"updated\":[]}",
                json(rem("m1"), add("m1", "Again")));
    }

    @Test
    void additionSupersedesEarlierUpdate()
    {
        assertEquals("{\"added\":[{\"uid\":\"m1\",\"title\":\"new\"}],\"removed\":[],\"updated\":[]}",
                json(upd("m1", "old"), add("m1", "new")));
    }

    @Test
    void repeatedUpdatesKeepOnlyTheLatestInFirstInsertionOrder()
    {
        assertEquals("{\"added\":[],\"removed\":[],\"updated\":[{\"uid\":\"m1\",\"title\":\"b\"},{\"uid\":\"m2\",\"title\":\"x\"}]}",
                json(upd("m1", "a"), upd("m2", "x"), upd("m1", "b")));
    }

    @Test
    void duplicateRemovalsAreReportedOnce()
    {
        assertEquals("{\"added\":[],\"removed\":[\"m1\"],\"updated\":[]}", json(rem("m1"), rem("m1")));
    }

    @Test
    void anUpdateAppendedAfterARemovalIsDiscarded()
    {
        // BHV-MI-41: serialized before the removal, appended after it (atak-reactive put it in `updated`).
        assertEquals("{\"added\":[],\"removed\":[\"m1\"],\"updated\":[]}", json(rem("m1"), upd("m1", "stale")));
        // ...unless the uid was re-added in the batch: then it replaces the added entry.
        assertEquals("{\"added\":[{\"uid\":\"m1\",\"title\":\"later\"}],\"removed\":[\"m1\"],\"updated\":[]}",
                json(rem("m1"), add("m1", "again"), upd("m1", "later")));
    }
}
