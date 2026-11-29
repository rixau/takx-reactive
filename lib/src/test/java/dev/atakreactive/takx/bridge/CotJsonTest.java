package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The CoT JSON ↔ CoT conversion (#49): outbound reading, the stale rule, the XML, and received events. */
class CotJsonTest
{
    private static final String HOSTILE = "a\"b\\c\nd e f</script><!--'); alert(1);// & \t \r ' 東京 🛰";

    private static String refusal(Runnable r)
    {
        return assertThrows(CotJson.Refused.class, r::run).result;
    }

    private static CotJson.Out out(String json)
    {
        return CotJson.outbound(CotJson.parse(json));
    }

    private static long stale(String json)
    {
        return CotJson.staleSeconds(CotJson.parse(json));
    }

    @Test
    void outboundRequiresUidTypeAndAPoint()
    {
        for (String bad : List.of("[]", "null", "nope", "{}", "{\"type\":\"a\",\"lat\":1,\"lng\":2}", "{\"uid\":\"\",\"type\":\"a\",\"lat\":1,\"lng\":2}",
                "{\"uid\":\"u\",\"lat\":1,\"lng\":2}", "{\"uid\":\"u\",\"type\":\"a\",\"lng\":2}", "{\"uid\":\"u\",\"type\":\"a\",\"lat\":91,\"lng\":2}",
                "{\"uid\":\"u\",\"type\":\"a\",\"lat\":1,\"lng\":\"2\"}", "{\"uid\":1,\"type\":\"a\",\"lat\":1,\"lng\":2}",
                "{\"uid\":\"u\",\"type\":\"a\",\"lat\":1,\"lng\":2,\"alt\":\"x\"}", "{\"uid\":\"u\",\"type\":\"a\",\"lat\":1,\"lng\":2,\"detail\":[]}",
                "{\"uid\":\"u\",\"type\":\"a\",\"lat\":1,\"lng\":2,\"detail\":{\"contact\":\"x\"}}",
                "{\"uid\":\"u\",\"type\":\"a\",\"lat\":1,\"lng\":2,\"detail\":{\"contact\":{\"a b\":\"x\"}}}",
                "{\"uid\":\"u\\u0001\",\"type\":\"a\",\"lat\":1,\"lng\":2}"))
        {
            assertTrue(refusal(() -> out(bad)).startsWith("invalid CoT event: "), bad);
        }
        assertTrue(refusal(() -> CotJson.parse(null)).startsWith("invalid CoT event: "));
    }

    @Test
    void outboundDefaultsAndIgnoredFields()
    {
        final CotJson.Out o = out("{\"uid\":\"u\",\"type\":\"a-f-G\",\"lat\":1,\"lng\":2,\"alt\":null,\"how\":\"\",\"time\":\"ignored\","
                + "\"callsign\":5,\"team\":[],\"detail\":{\"contact\":{\"callsign\":\"C\",\"n\":1.5,\"b\":true,\"x\":null,\"o\":{\"k\":1}},"
                + "\"remarks\":{\"_text\":\"not sent\"}}}");
        assertEquals("h-g-i-g-o", o.how);
        assertEquals(0.0, o.alt);
        assertEquals(Map.of("callsign", "C", "n", "1.5", "b", "true", "o", "{\"k\":1}"), o.contact);
        assertNull(o.group);
        final String xml = CotJson.xml(o, 0);
        assertTrue(!xml.contains("remarks") && !xml.contains("ignored"), xml);
    }

    @Test
    void staleIsWholeSecondsUpTo1e9()
    {
        assertEquals(300, stale("{}"));
        assertEquals(300, stale("{\"stale\":null}"));
        assertEquals(1, stale("{\"stale\":1}"));
        assertEquals(1_000_000_000, stale("{\"stale\":1e9}"));
        assertEquals("invalid stale: 1000000001", refusal(() -> stale("{\"stale\":1000000001}")));
        assertEquals("invalid stale: 1764288300000", refusal(() -> stale("{\"stale\":1764288300000}")));
        assertEquals("invalid stale: 0", refusal(() -> stale("{\"stale\":0}")));
        assertEquals("invalid stale: -5", refusal(() -> stale("{\"stale\":-5}")));
        assertEquals("invalid stale: 1.5", refusal(() -> stale("{\"stale\":1.5}")));
        assertEquals("invalid stale: \"60\"", refusal(() -> stale("{\"stale\":\"60\"}")));
    }

    @Test
    void xmlIsWellFormedAndCarriesEveryStringIntact() throws Exception
    {
        final CotJson.Out o = out("{\"uid\":" + Json.quote(HOSTILE) + ",\"type\":\"a-f-G\",\"lat\":38.8977,\"lng\":-77.0365,\"alt\":12.5,"
                + "\"how\":\"m-g\",\"stale\":60,\"detail\":{\"contact\":{\"callsign\":" + Json.quote(HOSTILE) + "},\"__group\":{\"name\":\"Cyan\"}}}");
        o.staleSeconds = 60;
        final long now = 1_764_288_000_123L;
        final Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new ByteArrayInputStream(CotJson.xml(o, now).getBytes(StandardCharsets.UTF_8)));
        final Element e = doc.getDocumentElement();
        assertEquals("event", e.getTagName());
        assertEquals("2.0", e.getAttribute("version"));
        assertEquals(HOSTILE, e.getAttribute("uid"));
        assertEquals("2025-11-28T00:00:00.123Z", e.getAttribute("time"));
        assertEquals(e.getAttribute("time"), e.getAttribute("start"));
        assertEquals("2025-11-28T00:01:00.123Z", e.getAttribute("stale"));
        final Element p = (Element) e.getElementsByTagName("point").item(0);
        assertEquals("38.8977", p.getAttribute("lat"));
        assertEquals("-77.0365", p.getAttribute("lon"));
        assertEquals("12.5", p.getAttribute("hae"));
        assertEquals("9999999", p.getAttribute("ce"));
        assertEquals(HOSTILE, ((Element) e.getElementsByTagName("contact").item(0)).getAttribute("callsign"));
        assertEquals("Cyan", ((Element) e.getElementsByTagName("__group").item(0)).getAttribute("name"));
    }

    @Test
    void receivedEventsNeedAUidAndAValidPoint()
    {
        assertTrue(CotJson.receivable(CotRig.in("u", 1, 2)));
        for (double[] p : new double[][] {{Double.NaN, 2}, {1, Double.NaN}, {91, 2}, {1, 181}})
        {
            assertTrue(!CotJson.receivable(CotRig.in("u", p[0], p[1])));
        }
        assertTrue(!CotJson.receivable(CotRig.in("", 1, 2)));
        assertTrue(!CotJson.receivable(CotRig.in(null, 1, 2)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void receivedAltitudeIsNullWhenUnknown()
    {
        for (double hae : new double[] {Double.NaN, CotJson.UNKNOWN})
        {
            final CotJson.In e = CotRig.in("u", 1, 2);
            e.hae = hae;
            final Map<String, Object> v = (Map<String, Object>) Json.parse(CotJson.event(e).text());
            assertTrue(v.containsKey("alt") && v.get("alt") == null, String.valueOf(hae));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void detailTree()
    {
        // <detail a="1"><contact callsign="A"/><link uid="x"/><link uid="y"/><remarks>hi</remarks></detail>
        final CotJson.Node d = new CotJson.Node("detail").attr("a", "1")
                .child(new CotJson.Node("contact").attr("callsign", "A"))
                .child(new CotJson.Node("link").attr("uid", "x"))
                .child(new CotJson.Node("link").attr("uid", "y"));
        final CotJson.Node remarks = new CotJson.Node("remarks");
        remarks.text = "hi";
        d.child(remarks);
        final CotJson.In e = CotRig.in("u", 1, 2);
        e.detail = d;
        final Map<String, Object> v = (Map<String, Object>) Json.parse(CotJson.event(e).text());
        assertEquals(Map.of("a", "1", "contact", Map.of("callsign", "A"), "link", Map.of("uid", "y"), "remarks", Map.of("_text", "hi")),
                v.get("detail"));
        assertEquals(List.of("a", "contact", "link", "remarks"), new ArrayList<>(((Map<String, Object>) v.get("detail")).keySet()));
        assertEquals("A", v.get("callsign"));
        assertEquals("", v.get("team"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void batchCoalescesByUidAndDropsInvalidEvents()
    {
        final CotJson.In a1 = CotRig.in("A", 1, 1);
        final CotJson.In a2 = CotRig.in("A", 2, 2);
        final CotJson.In b = CotRig.in("B", 3, 3);
        final CotJson.In a3 = CotRig.in("A", 4, 4);
        final CotJson.In bad = CotRig.in("C", Double.NaN, 1);
        final List<Map<String, Object>> v = (List<Map<String, Object>>) Json.parse(CotJson.batch(List.of(a1, a2, b, bad, a3)));
        assertEquals(2, v.size());
        assertEquals("B", v.get(0).get("uid"));
        assertEquals("A", v.get(1).get("uid"));
        assertEquals(4.0, v.get(1).get("lat"), "the latest event per uid");
        assertNull(CotJson.batch(List.of(bad)), "never an empty array");
    }
}
