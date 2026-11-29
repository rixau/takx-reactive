package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The SDK's {@code matchesFilter} (sdk/src/stores/MapItemStore.ts, BHV-MI-38) in Java, over serialized
 * {@code MapItemData} (the codec's maps). Not on the wire in 0.1.0: the SDK filters client-side. It exists so a Java
 * consumer filters exactly as the page does, and JUnit pins the two together (rixau/atak-reactive#11).
 * <ul>
 * <li>Present criteria are ANDed; an absent key (not in the filter object) is no criterion.</li>
 * <li>{@code type} ending in {@code *} is a prefix match, otherwise exact.</li>
 * <li>{@code group} and {@code visible} are exact ({@code null} included, as {@code !==} compares).</li>
 * <li>{@code meta[k]} matches {@code String(item[k] ?? '')} on the item's top-level fields, with JavaScript's
 * {@code String()} for numbers, booleans, arrays and objects.</li>
 * </ul>
 */
final class MapItemFilter
{
    private final boolean hasType;
    private final String type;
    private final boolean hasGroup;
    private final Object group;
    private final boolean hasVisible;
    private final Object visible;
    private final Map<String, Object> meta;

    private MapItemFilter(Map<String, Object> f)
    {
        hasType = f.containsKey("type") && f.get("type") != null;
        final Object t = f.get("type");
        if (hasType && !(t instanceof String)) throw new IllegalArgumentException("type is not a string");
        type = hasType ? (String) t : null;
        hasGroup = f.containsKey("group");
        group = f.get("group");
        hasVisible = f.containsKey("visible");
        visible = f.get("visible");
        final Object m = f.get("meta");
        if (m != null && !(m instanceof Map)) throw new IllegalArgumentException("meta is not an object");
        @SuppressWarnings("unchecked") final Map<String, Object> mm = (Map<String, Object>) m;
        meta = mm;
    }

    /** A filter from its JSON object ({@code null}, empty or {@code 'null'} text matches everything). */
    @SuppressWarnings("unchecked")
    static MapItemFilter parse(String json)
    {
        if (json == null || json.isEmpty() || json.equals("null")) return new MapItemFilter(Map.of());
        final Object v = Json.parse(json);
        if (!(v instanceof Map)) throw new IllegalArgumentException("a filter is a JSON object");
        return new MapItemFilter((Map<String, Object>) v);
    }

    /** Whether {@code item} (a parsed MapItemData) passes. */
    boolean matches(Map<String, Object> item)
    {
        if (hasType)
        {
            final Object it = item.get("type");
            final String itemType = it instanceof String s ? s : "";
            if (type.endsWith("*"))
            {
                if (!itemType.startsWith(type.substring(0, type.length() - 1))) return false;
            } else if (!itemType.equals(type)) return false;
        }
        if (hasGroup && !Objects.equals(item.get("group"), group)) return false;
        if (hasVisible && !Objects.equals(item.get("visible"), visible)) return false;
        if (meta != null)
        {
            for (Map.Entry<String, Object> e : meta.entrySet())
            {
                final String want = jsString(e.getValue());
                if (!jsString(item.get(e.getKey())).equals(want)) return false;
            }
        }
        return true;
    }

    /** Whether the filter has no criterion. */
    boolean isPassAll()
    {
        return !hasType && !hasGroup && !hasVisible && meta == null;
    }

    /** JavaScript's {@code String(v ?? '')} for a codec value. */
    static String jsString(Object v)
    {
        if (v == null) return "";
        if (v instanceof String s) return s;
        if (v instanceof Double d) return Double.isNaN(d) ? "NaN" : Double.isInfinite(d) ? (d > 0 ? "Infinity" : "-Infinity") : Json.number(d);
        if (v instanceof Number n) return jsString(n.doubleValue());
        if (v instanceof Boolean b) return b.toString();
        if (v instanceof List<?> l)
        {
            final StringBuilder b = new StringBuilder();
            for (int i = 0; i < l.size(); i++)
            {
                if (i > 0) b.append(',');
                final Object x = l.get(i);
                b.append(x == null ? "" : jsString(x));
            }
            return b.toString();
        }
        return "[object Object]";
    }
}
