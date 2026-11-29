package dev.atakreactive.takx.bridge;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Argument rules from the spec: JSON null options are absent, wrong types and non-finite numbers are invalid. */
class JsonArgsTest
{
    @Test
    void optionsFollowTheNullAndTypeRules()
    {
        final Map<String, Object> o = JsonArgs.object("{\"title\":null,\"lat\":1.5,\"type\":\"a-f-G\",\"n\":\"1\",\"v\":true}");
        assertFalse(JsonArgs.has(o, "title"));
        assertEquals("dflt", JsonArgs.string(o, "title", "dflt"), "JSON null counts as absent");
        assertEquals("a-f-G", JsonArgs.requiredString(o, "type"));
        assertEquals(1.5, JsonArgs.requiredNumber(o, "lat"));
        assertEquals(7.0, JsonArgs.number(o, "missing", 7.0));
        assertTrue(JsonArgs.bool(o, "v", false));
        assertThrows(BridgeCalls.InvalidInput.class, () -> JsonArgs.number(o, "n", null), "a string is not a number");
        assertThrows(BridgeCalls.InvalidInput.class, () -> JsonArgs.string(o, "lat", null));
        assertThrows(BridgeCalls.InvalidInput.class, () -> JsonArgs.bool(o, "type", null));
        assertThrows(BridgeCalls.InvalidInput.class, () -> JsonArgs.requiredString(o, "title"));
    }

    @Test
    void textMustBeOneValueOfTheRightShape()
    {
        for (String bad : new String[] {null, "", "null", "[]", "1", "{\"a\":1}x", "{'a':1}", "{\"a\":NaN}"})
        {
            assertThrows(BridgeCalls.InvalidInput.class, () -> JsonArgs.object(bad), String.valueOf(bad));
        }
        assertEquals(List.of("a", "b"), JsonArgs.array("[\"a\",\"b\"]"));
        assertThrows(BridgeCalls.InvalidInput.class, () -> JsonArgs.array("{}"));
    }

    @Test
    void coordinatesAndUids()
    {
        assertEquals(90.0, JsonArgs.latitude(90));
        assertEquals(-180.0, JsonArgs.longitude(-180));
        for (double bad : new double[] {90.0001, -91, Double.NaN, Double.POSITIVE_INFINITY})
        {
            assertThrows(BridgeCalls.InvalidInput.class, () -> JsonArgs.latitude(bad));
        }
        assertThrows(BridgeCalls.InvalidInput.class, () -> JsonArgs.longitude(180.5));
        assertThrows(BridgeCalls.InvalidInput.class, () -> JsonArgs.nonEmpty("uid", ""));
        assertThrows(BridgeCalls.InvalidInput.class, () -> JsonArgs.nonEmpty("uid", null));
        assertEquals("u", JsonArgs.nonEmpty("uid", "u"));
    }
}
