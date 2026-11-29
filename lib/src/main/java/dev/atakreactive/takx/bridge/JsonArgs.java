package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;

import java.util.List;
import java.util.Map;

/**
 * Reading what a page passes, on the JavaFX thread, for {@link BridgeCalls}' validation step. Everything invalid
 * throws {@link BridgeCalls.InvalidInput}, which the call turns into the method's failure value (BHV-TX-01/05).
 * Rules from spec/behavior/takx.md and docs/decisions/43-takx-spec.md: a JSON {@code null} option counts as absent;
 * a present option of the wrong type is invalid; numbers must be finite; coordinates must be in range; a missing JS
 * argument arrives as {@code null} and is invalid where a value is required.
 */
final class JsonArgs
{
    private JsonArgs()
    {
    }

    /** {@code json} as an object (strict {@link Json#parse}). Anything else, null included, is invalid. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> object(String json)
    {
        final Object v = parse(json);
        if (!(v instanceof Map)) throw new BridgeCalls.InvalidInput("not a JSON object");
        return (Map<String, Object>) v;
    }

    /** {@code json} as an array. Anything else is invalid. */
    @SuppressWarnings("unchecked")
    static List<Object> array(String json)
    {
        final Object v = parse(json);
        if (!(v instanceof List)) throw new BridgeCalls.InvalidInput("not a JSON array");
        return (List<Object>) v;
    }

    /** One strict JSON value ({@code null} for JSON null). Invalid text, or a missing argument, is invalid. */
    static Object parse(String json)
    {
        if (json == null) throw new BridgeCalls.InvalidInput("missing JSON argument");
        try
        {
            return Json.parse(json);
        } catch (Json.ParseException e)
        {
            throw new BridgeCalls.InvalidInput("invalid JSON: " + e.getMessage());
        }
    }

    /** Whether {@code key} is present with a non-null value. */
    static boolean has(Map<String, Object> m, String key)
    {
        return m.get(key) != null;
    }

    /** A string option, or {@code fallback} when absent or null. */
    static String string(Map<String, Object> m, String key, String fallback)
    {
        final Object v = m.get(key);
        if (v == null) return fallback;
        if (!(v instanceof String s)) throw new BridgeCalls.InvalidInput(key + " is not a string");
        return s;
    }

    /** A required string option. */
    static String requiredString(Map<String, Object> m, String key)
    {
        final String s = string(m, key, null);
        if (s == null) throw new BridgeCalls.InvalidInput("missing " + key);
        return s;
    }

    /** A finite number option, or {@code fallback} when absent or null. */
    static Double number(Map<String, Object> m, String key, Double fallback)
    {
        final Object v = m.get(key);
        if (v == null) return fallback;
        if (!(v instanceof Double d) || !Double.isFinite(d)) throw new BridgeCalls.InvalidInput(key + " is not a finite number");
        return d;
    }

    /** A required finite number option. */
    static double requiredNumber(Map<String, Object> m, String key)
    {
        final Double d = number(m, key, null);
        if (d == null) throw new BridgeCalls.InvalidInput("missing " + key);
        return d;
    }

    /** A boolean option, or {@code fallback} when absent or null. */
    static Boolean bool(Map<String, Object> m, String key, Boolean fallback)
    {
        final Object v = m.get(key);
        if (v == null) return fallback;
        if (!(v instanceof Boolean b)) throw new BridgeCalls.InvalidInput(key + " is not a boolean");
        return b;
    }

    /** A latitude in [-90, 90]. */
    static double latitude(double lat)
    {
        if (!Double.isFinite(lat) || lat < -90 || lat > 90) throw new BridgeCalls.InvalidInput("latitude out of range: " + lat);
        return lat;
    }

    /** A longitude in [-180, 180]. */
    static double longitude(double lng)
    {
        if (!Double.isFinite(lng) || lng < -180 || lng > 180) throw new BridgeCalls.InvalidInput("longitude out of range: " + lng);
        return lng;
    }

    /** A non-empty string argument (a uid, a key, a name). */
    static String nonEmpty(String what, String value)
    {
        if (value == null || value.isEmpty()) throw new BridgeCalls.InvalidInput("missing " + what);
        return value;
    }
}
