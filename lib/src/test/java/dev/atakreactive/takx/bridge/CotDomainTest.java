package dev.atakreactive.takx.bridge;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The CoT domain's behaviour beyond the fixtures (#49): ownership of internally sent tracks and re-sends (BHV-TX-11,
 * JM-sendCot), the error order (BHV-CO-08), and the cotReceived stream (BHV-CO-02..05, -29, -30).
 */
class CotDomainTest
{
    private static final double P = 38.8977;
    private static final double L = -77.0365;

    // --- ownership and re-sends

    @Test
    void anInternalTrackIsOwnedRemovableAndMovedInPlaceByAReSend() throws Exception
    {
        final CotRig r = new CotRig();
        assertEquals("true", r.bridge.sendCot(CotRig.cot("t-1", "a-f-G", P, L), "internal"));
        r.settle();
        assertEquals(1, r.map.items.size());
        final FakeMapItemsHost.State s = r.map.state("t-1");
        assertEquals(CotRig.PLUGIN, s.meta.get(Ownership.OWNER_KEY));
        assertEquals(List.of("create t-1", "apply t-1"), r.cot.calls, "created, stamped and filled in one create call");

        // Re-send: the bridge moves the one track it owns, in its task; no second create, no duplicate.
        assertEquals("true", r.bridge.sendCot(CotRig.cot("t-1", "a-f-G", P + 0.01, L), "internal"));
        r.settle();
        assertEquals(1, r.map.items.size(), "no duplicate");
        assertEquals(P + 0.01, s.lat);
        assertEquals(1, r.cot.count("create"));
        assertEquals(2, r.cot.count("apply"));

        // Another panel of the plugin sees and removes it; another plugin can neither send for it nor remove it.
        final CotRig other = new CotRig(r.cot, CotRig.OTHER);
        assertEquals("uid not owned: t-1", other.bridge.sendCot(CotRig.cot("t-1", "a-f-G", 0, 0), "both"));
        assertEquals("false", other.bridge.removeMarker("t-1"));
        other.settle();
        assertEquals(P + 0.01, s.lat);
        final CotRig samePlugin = new CotRig(r.cot, CotRig.PLUGIN);
        assertEquals("true", samePlugin.bridge.removeMarker("t-1"));
        samePlugin.settle();
        assertEquals(0, r.map.items.size());
    }

    @Test
    void aReSendAppliesGroupAsTakxDoesAndBecomesTheLatestEvent() throws Exception
    {
        final CotRig r = new CotRig();
        r.cot.now = 1_000_000;
        assertEquals("true", r.bridge.sendCot("{\"uid\":\"g-1\",\"type\":\"a-f-G\",\"lat\":1,\"lng\":2,\"stale\":60,"
                + "\"detail\":{\"__group\":{\"name\":\"cyan\",\"role\":\"Team Lead\",\"exrole\":\"Medic\",\"abbr\":\"MD\",\"typeicon\":\"true\"}}}", "internal"));
        r.settle();
        final FakeMapItemsHost.State s = r.map.state("g-1");
        assertEquals("Cyan", s.meta.get("team"), "normalised by TAKX's GroupDetailHandler.ensureValidGroup");
        assertEquals("Team Lead", s.meta.get("atakRoleType"));
        assertEquals("Medic", s.meta.get("customRole"));
        assertEquals("MD", s.meta.get("customRoleAbbreviation"));
        assertEquals(Boolean.TRUE, s.meta.get("displayAsSymbologyGraphic"));
        assertEquals(CotJson.time(1_000_000), FakeCotHost.attr(r.cot.latest.get(s), "time"));

        // A re-send: an unknown colour is Pink, no role leaves the role, missing exrole/abbr/typeicon are removed.
        r.cot.now = 2_000_000;
        assertEquals("true", r.bridge.sendCot("{\"uid\":\"g-1\",\"type\":\"a-f-G\",\"lat\":3,\"lng\":2,\"stale\":60,"
                + "\"detail\":{\"__group\":{\"name\":\"octarine\"}}}", "internal"));
        r.settle();
        assertEquals("Pink", s.meta.get("team"));
        assertEquals("Team Lead", s.meta.get("atakRoleType"));
        assertTrue(!s.meta.containsKey("customRole") && !s.meta.containsKey("customRoleAbbreviation")
                && !s.meta.containsKey("displayAsSymbologyGraphic"));
        final String latest = r.cot.latest.get(s);
        assertEquals(CotJson.time(2_000_000), FakeCotHost.attr(latest, "time"), "the re-send is the latest event");
        assertEquals(CotJson.time(2_060_000), FakeCotHost.attr(latest, "stale"));
        assertEquals("3", FakeCotHost.attr(latest, "lat"));

        // Without __group: team, role, custom role and abbreviation are cleared, as TAKX's MarkerImporter does.
        assertEquals("true", r.bridge.sendCot(CotRig.cot("g-1", "a-f-G", 3, 2), "internal"));
        r.settle();
        assertTrue(!s.meta.containsKey("team") && !s.meta.containsKey("atakRoleType"), String.valueOf(s.meta));
    }

    @Test
    void aForeignItemAppearingBeforeTheTaskStopsTheWholeSend() throws Exception
    {
        final CotRig r = new CotRig();
        // The read hop sees no item; then another plugin's item lands under the uid before the dispatch task runs.
        r.map.afterItems = () -> MapItemsRig.owned(r.map.marker("t-2", 1, 2, "theirs"), CotRig.OTHER);
        assertEquals("true", r.bridge.sendCot(CotRig.cot("t-2", "a-f-G", P, L), "both"));
        r.settle();
        assertEquals(List.of(), r.cot.calls, "nothing sent, the network part included");
        assertEquals(CotRig.OTHER, r.map.state("t-2").meta.get(Ownership.OWNER_KEY), "never adopted");
    }

    @Test
    void aCreateThatReturnsAnExistingObjectSendsNothing() throws Exception
    {
        final CotRig r = new CotRig();
        final FakeMapItemsHost.State hidden = new FakeMapItemsHost().marker("elsewhere", 0, 0, "x");
        r.map.createReturnsExisting = hidden.proxy; // TAKX found one under the key (e.g. reloaded from its database)
        assertEquals("true", r.bridge.sendCot(CotRig.cot("t-3", "a-f-G", P, L), "both"));
        r.settle();
        assertEquals(List.of("create t-3"), r.cot.calls, "refused: not broadcast, not imported");
        assertTrue(!hidden.meta.containsKey(Ownership.OWNER_KEY), "nothing stamped");
    }

    @Test
    void internalCotMustBeAnAtomType() throws Exception
    {
        final CotRig r = new CotRig();
        // Only atoms are applied as tracks; anything else would need TAKX's asynchronous import (#67 review round 1).
        for (String type : new String[] {"b-m-p-s-m", "b-m-p-w", "u-d-c-c", "t-x-d-d", "a-u-X", "a-f-G-E-S-rad-x"})
        {
            for (String dispatch : new String[] {"internal", "both"})
            {
                assertEquals("invalid CoT event: only atom types (a-…) can be sent internally, not " + type,
                        r.bridge.sendCot(CotRig.cot("x-1", type, P, L), dispatch));
            }
        }
        assertEquals("true", r.bridge.sendCot(CotRig.cot("x-1", "b-m-p-s-m", P, L), "external"), "the network takes any type");
        r.settle();
        assertEquals(List.of("broadcast x-1"), r.cot.calls);
    }

    @Test
    void rally2AnotherPluginCreatesTheUidAfterTheSendWasAccepted() throws Exception
    {
        // BHV-TX-11's rally-2 Verify case: B's internal send for a new uid is accepted; before B's task runs, A's
        // addMarker creates the uid. B's task must not touch A's marker, then or later.
        final CotRig b = new CotRig();
        final CotRig a = new CotRig(b.cot, CotRig.OTHER);
        b.map.afterItems = () -> {
            // A's create lands between B's read hop and B's task.
            try
            {
                assertEquals("rally-2", a.bridge.addMarker("{\"uid\":\"rally-2\",\"lat\":1,\"lng\":2,\"title\":\"A\"}"));
            } catch (Exception e)
            {
                throw new AssertionError(e);
            }
        };
        assertEquals("true", b.bridge.sendCot(CotRig.cot("rally-2", "a-f-G", P, L), "both"));
        b.settle();
        a.settle();
        final FakeMapItemsHost.State m = b.map.state("rally-2");
        assertEquals(CotRig.OTHER, m.meta.get(Ownership.OWNER_KEY));
        assertEquals(1.0, m.lat, "A's marker never moved by B's event");
        assertEquals("A", m.title);
        assertEquals(1, b.map.items.size(), "no duplicate");
        assertEquals(List.of(), b.cot.calls, "nothing sent, the network part included, and nothing queued for later");
        assertEquals("false", b.bridge.removeMarker("rally-2"));
        assertEquals("uid not owned: rally-2", b.bridge.sendCot(CotRig.cot("rally-2", "a-f-G", P, L), "internal"));
        assertEquals("true", a.bridge.removeMarker("rally-2"));
    }

    @Test
    void removeMarkerRightAfterASendLeavesNothing() throws Exception
    {
        final CotRig r = new CotRig();
        assertEquals("true", r.bridge.sendCot(CotRig.cot("t-4", "a-f-G", P, L), "internal"));
        assertEquals("true", r.bridge.removeMarker("t-4"), "the create is applied in FIFO order before the removal");
        assertEquals("true", r.bridge.sendCot(CotRig.cot("t-4", "a-f-G", P + 0.01, L), "internal"));
        r.settle();
        assertEquals(1, r.map.items.size(), "the second send created a new owned track; no untagged copy");
        assertEquals(CotRig.PLUGIN, r.map.state("t-4").meta.get(Ownership.OWNER_KEY));
        assertEquals("true", r.bridge.sendCot(CotRig.cot("t-4", "a-f-G", P, L), "internal"));
        assertEquals("true", r.bridge.removeMarker("t-4"));
        r.settle();
        assertEquals(0, r.map.items.size(), "a removal right after a re-send leaves nothing behind");
    }

    @Test
    void externalNeverTouchesTheMapOrChecksOwnership() throws Exception
    {
        final CotRig r = new CotRig();
        MapItemsRig.owned(r.map.marker("theirs", 1, 2, "t"), CotRig.OTHER);
        assertEquals("true", r.bridge.sendCot(CotRig.cot("theirs", "a-f-G", P, L), "external"));
        r.settle();
        assertEquals(List.of("broadcast theirs"), r.cot.calls);
    }

    @Test
    void errorOrderAndAvailability() throws Exception
    {
        final CotRig r = new CotRig();
        MapItemsRig.owned(r.map.marker("theirs", 1, 2, "t"), CotRig.OTHER);
        // Event before stale before dispatch before ownership before availability.
        assertTrue(r.bridge.sendCot("{\"uid\":\"u\",\"stale\":0}", "bogus").startsWith("invalid CoT event: "));
        assertEquals("invalid stale: 0", r.bridge.sendCot("{\"uid\":\"u\",\"type\":\"a-f-G\",\"lat\":1,\"lng\":2,\"stale\":0}", "bogus"));
        assertEquals("invalid dispatch target: bogus", r.bridge.sendCot(CotRig.cot("theirs", "a-f-G", 1, 2), "bogus"));
        assertEquals("invalid dispatch target: null", r.bridge.sendCot(CotRig.cot("theirs", "a-f-G", 1, 2), null));
        r.cot.receiver = false;
        assertEquals("uid not owned: theirs", r.bridge.sendCot(CotRig.cot("theirs", "a-f-G", 1, 2), "internal"));
        assertEquals("CoT sending not available", r.bridge.sendCot(CotRig.cot("mine", "a-f-G", 1, 2), "internal"));
        assertEquals("true", r.bridge.sendCot(CotRig.cot("mine", "a-f-G", 1, 2), "external"));
        r.cot.sender = false;
        assertEquals("CoT sending not available", r.bridge.sendCot(CotRig.cot("mine", "a-f-G", 1, 2), "external"));
        assertEquals("CoT sending not available", r.bridge.sendCotToContacts(CotRig.cot("mine", "a-f-G", 1, 2), "[\"c\"]"));
        r.cot.sender = true;
        r.cot.receiver = true;
        r.cot.refuseEvents = true;
        assertEquals("invalid CoT event: TAKX refused it", r.bridge.sendCot(CotRig.cot("mine", "a-f-G", 1, 2), "external"));
        r.cot.refuseEvents = false;
        assertTrue(r.bridge.sendCot(CotRig.cot("a/b", "a-f-G", 1, 2), "internal").startsWith("invalid CoT event: uid a/b"));
        assertEquals("true", r.bridge.sendCot(CotRig.cot("a/b", "a-f-G", 1, 2), "external"), "the network keeps any uid");
        r.settle();
        assertEquals(List.of("broadcast mine", "broadcast a/b"), r.cot.calls);
    }

    @Test
    void contactUids() throws Exception
    {
        final CotRig r = new CotRig();
        for (String bad : new String[] {"[]", "\"a\"", "null", null, "[1]", "[\"\"]", "{}", "nope"})
        {
            assertEquals("invalid contact uids", r.bridge.sendCotToContacts(CotRig.cot("u", "a", 1, 2), bad), String.valueOf(bad));
        }
        assertEquals("invalid stale: 0", r.bridge.sendCotToContacts("{\"uid\":\"u\",\"type\":\"a\",\"lat\":1,\"lng\":2,\"stale\":0}", "[]"),
                "sendCot's checks come first");
        assertEquals("true", r.bridge.sendCotToContacts(CotRig.cot("u", "a", 1, 2), "[\"a\",\"b\"]"));
        r.settle();
        assertEquals(List.of("sendTo u [a, b]"), r.cot.calls);
    }

    // --- the stream

    @Test
    void batchesCoalesceByUidOnTheDeadline() throws Exception
    {
        final CotRig r = new CotRig();
        r.bridge.startCotStream();
        r.settle();
        r.cot.receive(CotRig.in("A", 1, 1));
        r.cot.receive(CotRig.in("A", 2, 2));
        r.cot.receive(CotRig.in("B", 3, 3));
        r.cot.receive(CotRig.in("A", 4, 4));
        r.cot.receive(CotRig.in("bad", Double.NaN, 4));
        final List<List<Map<String, Object>>> got = r.batches();
        assertEquals(1, got.size());
        assertEquals(2, got.get(0).size());
        assertEquals(4.0, got.get(0).stream().filter(e -> e.get("uid").equals("A")).findFirst().orElseThrow().get("lat"));
    }

    @Test
    void stoppingWithinTheDebounceSendsNothingAndCountsAreRefcounted() throws Exception
    {
        final CotRig r = new CotRig();
        r.bridge.startCotStream();
        r.bridge.startCotStream();
        r.settle();
        r.bridge.stopCotStream();
        r.settle();
        assertEquals(1, r.cot.listeners.size(), "still one start");
        r.cot.receive(CotRig.in("A", 1, 1));
        r.bridge.stopCotStream();
        r.settle();
        assertEquals(List.of(), r.batches(), "no cotReceived after the count reaches 0");
        assertEquals(0, r.cot.listeners.size());
        r.cot.receive(CotRig.in("A", 1, 1)); // a straggler from TAKX's thread
        assertEquals(List.of(), r.batches());
    }

    @Test
    void pageLoadingResetsTheStream() throws Exception
    {
        final CotRig r = new CotRig();
        r.bridge.startCotStream();
        r.settle();
        r.cot.receive(CotRig.in("A", 1, 1));
        r.ctx.pageLoading();
        r.settle();
        assertEquals(0, r.domain().stream().count());
        assertEquals(0, r.cot.listeners.size(), "detached");
        assertEquals(List.of(), r.batches(), "the old page's batch is dropped");
        r.bridge.startCotStream(); // the SDK starts again on takxready
        r.settle();
        r.cot.receive(CotRig.in("B", 1, 1));
        final List<List<Map<String, Object>>> got = r.batches();
        assertEquals(1, got.size());
        assertEquals("B", got.get(0).get(0).get("uid"));
        r.bridge.stopCotStream();
        r.settle();
        assertEquals(0, r.cot.listeners.size(), "one stop from the new page stops it");
    }

    @Test
    void pausedPanelDropsBatchesButKeepsTheStream() throws Exception
    {
        final CotRig r = new CotRig();
        r.bridge.startCotStream();
        r.settle();
        r.target.paused = true;
        r.ctx.pausedOrResumed();
        r.cot.receive(CotRig.in("A", 1, 1));
        assertEquals(List.of(), r.batches());
        assertEquals(1, r.cot.listeners.size(), "the stream survives pause");
        r.target.paused = false;
        r.ctx.pausedOrResumed();
        r.cot.receive(CotRig.in("B", 1, 1));
        final List<List<Map<String, Object>>> got = r.batches();
        assertEquals(1, got.size());
        assertEquals("B", got.get(0).get(0).get("uid"));
    }

    @Test
    void destroyTearsTheStreamDown() throws Exception
    {
        final CotRig r = new CotRig();
        r.bridge.startCotStream();
        r.settle();
        Edt.run(r.ctx::panelDestroyed);
        r.settle();
        assertEquals(0, r.cot.listeners.size());
        assertNotNull(r.domain());
    }
}
