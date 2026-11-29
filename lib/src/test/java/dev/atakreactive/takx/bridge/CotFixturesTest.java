package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The CoT domain (#49) against its golden fixtures (methods/sendCot, sendCotToContacts, startCotStream,
 * stopCotStream; events/cotReceived; types/CotEventData), each case's {@code given} set up on a {@link FakeCotHost},
 * run through {@link Fixtures#run} so ContractTest sees them.
 */
class CotFixturesTest
{
    private static Object arg(Map<String, Object> c, int i)
    {
        return Fixtures.wire(((List<?>) c.get("args")).get(i));
    }

    private static String name(Map<String, Object> c)
    {
        return (String) c.get("name");
    }

    @Test
    void sendCot() throws Exception
    {
        Fixtures.run("methods/sendCot.json", c -> {
            final CotRig r = new CotRig();
            switch (name(c))
            {
                case "internal CoT with another plugin's uid (takeover attempt)" ->
                        MapItemsRig.owned(r.map.marker("rally-1", 1, 2, "theirs"), CotRig.OTHER);
                case "internal CoT again after another plugin created the uid first" ->
                        MapItemsRig.owned(r.map.marker("rally-2", 1, 2, "theirs"), CotRig.OTHER);
                case "both, with a TAKX user marker uid" -> r.map.marker("user-marker-1", 1, 2, "user's");
                case "internal update of a track this plugin owns" ->
                        MapItemsRig.owned(r.map.marker("takx-test-1", 1, 2, "ours"), CotRig.PLUGIN);
                default -> {
                }
            }
            final int before = r.map.items.size();
            final String got = r.bridge.sendCot((String) arg(c, 0), (String) arg(c, 1));
            if ("prefix".equals(c.get("match"))) assertTrue(got.startsWith((String) c.get("returns")), got);
            else Fixtures.assertWire(c.get("returns"), got);
            r.settle();
            if (!got.equals("true"))
            {
                assertEquals(List.of(), r.cot.calls, "nothing sent, not even externally");
                assertEquals(before, r.map.items.size());
                return;
            }
            final String dispatch = (String) arg(c, 1);
            assertEquals(dispatch.equals("internal") ? 0 : 1, r.cot.count("broadcast"));
            assertEquals(dispatch.equals("external") ? 0 : 1, r.cot.count("apply"), "applied by the bridge, in its task");
            switch (name(c))
            {
                case "internal", "stale defaults to 300 when absent" -> {
                    final String uid = name(c).equals("internal") ? "takx-test-1" : "u";
                    assertEquals(1, r.cot.count("create"), "a new uid: the bridge creates the track");
                    final FakeMapItemsHost.State s = r.map.state(uid);
                    assertNotNull(s);
                    assertEquals(CotRig.PLUGIN, s.meta.get(Ownership.OWNER_KEY), "stamped in the initializer");
                    assertEquals("CoT", s.meta.get("entry"));
                    assertEquals(List.of("create " + uid, "apply " + uid), r.cot.calls, "filled inside the create");
                    if (name(c).equals("stale defaults to 300 when absent"))
                    {
                        assertEquals(450_000L, s.meta.get("autoStaleDuration"), "300 s, as TAKX's 1.5 x (stale - start)");
                    } else
                    {
                        assertEquals("TEST-1", s.title);
                        assertEquals("Cyan", s.meta.get("team"));
                    }
                }
                case "external" -> {
                    assertEquals(0, r.cot.count("create"));
                    assertEquals(before, r.map.items.size(), "external is network only");
                }
                case "internal update of a track this plugin owns" -> {
                    assertEquals(0, r.cot.count("create"), "an owned uid is updated, never created again");
                    assertEquals(1, r.map.items.size(), "no duplicate");
                    assertEquals(List.of("broadcast takx-test-1", "apply takx-test-1"), r.cot.calls, "external, then internal");
                    assertEquals(38.8977, r.map.state("takx-test-1").lat, "moved in place");
                }
                case "internal, __group as TAKX imports it" -> {
                    final FakeMapItemsHost.State s = r.map.state("takx-test-2");
                    assertEquals(CotRig.PLUGIN, s.meta.get(Ownership.OWNER_KEY));
                    assertEquals("Cyan", s.meta.get("team"));
                    assertEquals("Team Lead", s.meta.get("atakRoleType"));
                    assertEquals("Medic", s.meta.get("customRole"));
                    assertEquals("MD", s.meta.get("customRoleAbbreviation"));
                    assertEquals(Boolean.TRUE, s.meta.get("displayAsSymbologyGraphic"));
                }
                default -> fail("no check for " + name(c));
            }
        });
    }

    @Test
    void sendCotToContacts() throws Exception
    {
        Fixtures.run("methods/sendCotToContacts.json", c -> {
            final CotRig r = new CotRig();
            final String got = r.bridge.sendCotToContacts((String) arg(c, 0), (String) arg(c, 1));
            Fixtures.assertWire(c.get("returns"), got);
            r.settle();
            if (got.equals("true"))
            {
                assertEquals(List.of("sendTo takx-test-1 [ANDROID-358240051111110]"), r.cot.calls, "addressed, never local");
            } else
            {
                assertEquals(List.of(), r.cot.calls);
            }
        });
    }

    @Test
    void startAndStop() throws Exception
    {
        final CotRig r = new CotRig();
        final CotDomain d = r.domain();
        Fixtures.run("methods/startCotStream.json", c -> {
            r.bridge.startCotStream();
            r.settle();
            assertEquals(1, d.stream().count());
            assertEquals(1, r.cot.listeners.size(), "TAKX's CoT listener attached on 0 -> 1");
        });
        Fixtures.run("methods/stopCotStream.json", c -> {
            r.bridge.stopCotStream();
            r.settle();
            assertEquals(0, d.stream().count());
            assertEquals(0, r.cot.listeners.size(), "detached at 0");
            r.bridge.stopCotStream(); // extra stops are harmless
            assertEquals(0, d.stream().count());
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void cotReceived() throws Exception
    {
        Fixtures.run("events/cotReceived.json", c -> {
            final CotRig r = new CotRig();
            r.bridge.startCotStream();
            r.settle();
            final List<Object> payload = (List<Object>) c.get("payload");
            for (Object v : payload) r.cot.receive(CotRig.in((Map<String, Object>) v));
            final List<List<Map<String, Object>>> got = r.batches();
            assertEquals(1, got.size(), "one batch");
            assertEquals(payload, got.get(0));
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void cotEventData() throws Exception
    {
        Fixtures.run("types/CotEventData.json", c -> {
            final Map<String, Object> v = (Map<String, Object>) c.get("value");
            if (name(c).startsWith("received"))
            {
                assertEquals(v, Json.parse(CotJson.event(CotRig.in(v)).text()));
                return;
            }
            // Outbound: stale is seconds from now; time, callsign and team are ignored; contact and __group are sent.
            final CotJson.Out out = CotJson.outbound(v);
            assertEquals(300, CotJson.staleSeconds(v));
            assertEquals("takx-test-1", out.uid);
            assertEquals(0.0, out.alt, "alt null -> 0");
            assertEquals(Map.of("callsign", "TEST-1"), out.contact);
            assertEquals(Map.of("name", "Cyan", "role", "Team Member"), out.group);
            final String xml = CotJson.xml(out, 0);
            assertFalse(xml.contains(" callsign=\"\""), xml);
            assertTrue(xml.contains("<contact callsign=\"TEST-1\"/><__group name=\"Cyan\" role=\"Team Member\"/>"), xml);
        });
    }
}
