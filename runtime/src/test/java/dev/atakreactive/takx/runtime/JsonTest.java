package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The strict codec. The spec's golden encoding cases (spec/fixtures/encoding.json) run in lib's ContractTest. */
class JsonTest
{
    @Test
    void parsesEveryValueType()
    {
        final Object v = Json.parse(" {\"a\":[1,-2.5,3e2,true,false,null,\"x\"],\"b\":{},\"c\":[]} ");
        final Map<String, Object> m = asMap(v);
        assertEquals(Arrays.asList(1.0, -2.5, 300.0, true, false, null, "x"), m.get("a"));
        assertEquals(Map.of(), m.get("b"));
        assertEquals(List.of(), m.get("c"));
        assertNull(Json.parse("null"));
        assertEquals("é\u2028/\b\f", Json.parse("\"\\u00e9\\u2028\\/\\b\\f\""));
    }

    @Test
    void nullValuedKeysArePresent()
    {
        final Map<String, Object> m = asMap(Json.parse("{\"alt\":null}"));
        assertTrue(m.containsKey("alt"));
        assertNull(m.get("alt"));
    }

    @Test
    void duplicateKeysKeepTheLastValueLikeJsonParse()
    {
        assertEquals(Map.of("from", "b"), Json.parse("{\"from\":\"a\",\"from\":\"b\"}"));
    }

    @Test
    void refusesEverythingThatIsNotOneStrictValue()
    {
        for (String bad : new String[] {"", " ", "1,\"from\":\"x\"", "{\"a\":1}x", "{\"a\":1},", "NaN", "Infinity",
                "-Infinity", "[1,]", "{\"a\":1,}", "{'a':1}", "{a:1}", "01", "1.", ".5", "-", "1e", "+1", "\"\u0001\"",
                "\"a\nb\"", "\"\\x41\"", "\"\\u12\"", "// c\n1", "/* c */1", "[1 2]", "{\"a\" 1}", "tru", "nul",
                "\"unterminated", "[", "{", "1e400", "\uFEFF1"})
        {
            assertThrows(Json.ParseException.class, () -> Json.parse(bad), bad);
        }
        assertThrows(Json.ParseException.class, () -> Json.parse(null));
    }

    @Test
    void nestingIsLimited()
    {
        final String ok = "[".repeat(Json.MAX_DEPTH) + "]".repeat(Json.MAX_DEPTH);
        Json.parse(ok);
        final String deep = "[".repeat(Json.MAX_DEPTH + 1) + "]".repeat(Json.MAX_DEPTH + 1);
        assertThrows(Json.ParseException.class, () -> Json.parse(deep));
        final String deepObj = "{\"a\":".repeat(Json.MAX_DEPTH + 1) + "1" + "}".repeat(Json.MAX_DEPTH + 1);
        assertThrows(Json.ParseException.class, () -> Json.parse(deepObj));
        // A string full of brackets is not nesting.
        Json.parse("\"" + "[".repeat(1000) + "\"");
    }

    @Test
    void numbersAreWrittenAsJavaScriptWritesThem()
    {
        final Object[][] cases = {
                {0.0, "0"}, {-0.0, "0"}, {1.0, "1"}, {-1.0, "-1"}, {123.0, "123"}, {100.0, "100"}, {0.5, "0.5"},
                {-77.0365, "-77.0365"}, {38.8977, "38.8977"}, {1.5, "1.5"}, {1e20, "100000000000000000000"},
                {1e21, "1e+21"}, {1.5e300, "1.5e+300"}, {0.000001, "0.000001"}, {1e-7, "1e-7"}, {1.25e-7, "1.25e-7"},
                {-16711936.0, "-16711936"}, {9999999.0, "9999999"}, {0.1 + 0.2, "0.30000000000000004"},
                {Double.MAX_VALUE, "1.7976931348623157e+308"}, {Double.MIN_VALUE, "5e-324"}, {1e7, "10000000"},
                {123456789012.0, "123456789012"}, {1.0E-4, "0.0001"}};
        for (Object[] c : cases) assertEquals(c[1], Json.number((Double) c[0]), String.valueOf(c[0]));
        assertThrows(IllegalArgumentException.class, () -> Json.number(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> Json.encode(Double.POSITIVE_INFINITY));
        assertThrows(IllegalArgumentException.class, () -> Json.encode(List.of(1.0, Double.NaN)));
    }

    @Test
    void stringsUseTheScriptSafeEscapes()
    {
        assertEquals("\"a\\\"b\\\\c\\nd\\u2028e\\u2029f\\u003c/script\\u003e\\u0000\\u001f\"",
                Json.encode("a\"b\\c\nd\u2028e\u2029f</script>\u0000\u001f"));
        assertEquals("\"Zürich 東京 🛰\"", Json.encode("Zürich 東京 🛰"));
        // Same as the runtime's JS literal encoder, by construction.
        final String hostile = "x\u2028\u2029<>\"\\\r\t\b";
        assertEquals(Js.string(hostile), Json.quote(hostile));
    }

    @Test
    void canonicalRoundTripsAndNeutralisesText()
    {
        final String in = "{ \"t\" : \"a\u2028b</script>\" , \"n\" : 1.50, \"e\":1E2, \"l\":[ ] }";
        final String c = Json.canonical(in);
        assertEquals("{\"t\":\"a\\u2028b\\u003c/script\\u003e\",\"n\":1.5,\"e\":100,\"l\":[]}", c);
        assertEquals(Json.parse(in), Json.parse(c));
        assertEquals(c, Json.canonical(c));
        assertFalse(c.contains("\u2028"));
    }

    @Test
    void hostileStringsRoundTripExactly()
    {
        final List<String> hostile = new ArrayList<>(List.of("", "\"", "\\", "\u2028\u2029", "</script><!--",
                "a\"b\\c\nd\u2028e\u2029f</script><!--'); alert(1);//", "\uD83D\uDEF0", "\uD800", "\u0000\u007f\u0080"));
        for (int c = 0; c < 0x80; c++) hostile.add("<" + (char) c + ">");
        for (String s : hostile)
        {
            final String text = Json.encode(s);
            assertEquals(s, Json.parse(text), text);
            assertFalse(text.contains("\u2028") || text.contains("\u2029") || text.contains("<") || text.contains(">"));
            for (int i = 0; i < text.length(); i++) assertTrue(text.charAt(i) >= 0x20, text);
        }
    }

    @Test
    void objBuilderFollowsThePayloadRules()
    {
        final String text = Json.obj().string("title", null).nullableString("group", null).optionalString("how", null)
                .number("speed", Double.NaN, 0).nullable("alt", Double.NaN).optional("lat", Double.POSITIVE_INFINITY)
                .optional("lng", 2.0).bool("visible", true).value("points", List.of()).value("raw", Json.raw(" [1 , 2] "))
                .text();
        assertEquals("{\"title\":\"\",\"group\":null,\"speed\":0,\"alt\":null,\"lng\":2,\"visible\":true,\"points\":[],"
                + "\"raw\":[1,2]}", text);
        assertThrows(Json.ParseException.class, () -> Json.raw("{\"a\":1},\"from\":\"x\""));
    }

    @Test
    void encodesMapsAndListsInOrder()
    {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("b", 1);
        m.put("a", Arrays.asList("x", null, false));
        m.put("o", Json.obj().string("k", "v"));
        assertEquals("{\"b\":1,\"a\":[\"x\",null,false],\"o\":{\"k\":\"v\"}}", Json.encode(m));
        assertThrows(IllegalArgumentException.class, () -> Json.encode(Map.of(1, 2)));
        assertThrows(IllegalArgumentException.class, () -> Json.encode(new Object()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o)
    {
        return (Map<String, Object>) o;
    }
}
