package dev.atakreactive.takx.example.perf;

import java.util.List;
import java.util.Map;

/**
 * A small JSON writer for the Perf results (#103): maps (insertion order), lists, strings, numbers, booleans, null,
 * and {@link Raw} text the page already encoded. Pure, so unit tests can use it without the runtime's {@code Json}.
 */
public final class PerfJson
{
    /** Already-encoded JSON, written as is. */
    public record Raw(String text)
    {
    }

    private PerfJson()
    {
    }

    public static String encode(Object v)
    {
        final StringBuilder b = new StringBuilder();
        write(b, v, 0);
        return b.toString();
    }

    /** Pretty for maps and lists of maps; leaf lists of numbers stay on one line. */
    private static void write(StringBuilder b, Object v, int depth)
    {
        if (v == null) b.append("null");
        else if (v instanceof String s) b.append(str(s));
        else if (v instanceof Boolean x) b.append(x ? "true" : "false");
        else if (v instanceof Number n) b.append(num(n.doubleValue()));
        else if (v instanceof Raw r) b.append(r.text() == null || r.text().isBlank() ? "null" : r.text());
        else if (v instanceof Map<?, ?> m)
        {
            if (m.isEmpty())
            {
                b.append("{}");
                return;
            }
            b.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet())
            {
                b.append(first ? "" : ",").append('\n').append("  ".repeat(depth + 1)).append(str(String.valueOf(e.getKey())))
                        .append(": ");
                write(b, e.getValue(), depth + 1);
                first = false;
            }
            b.append('\n').append("  ".repeat(depth)).append('}');
        } else if (v instanceof List<?> l)
        {
            final boolean flat = l.stream().allMatch(x -> x == null || x instanceof Number || x instanceof String
                    || x instanceof Boolean);
            b.append('[');
            for (int i = 0; i < l.size(); i++)
            {
                if (i > 0) b.append(',');
                if (!flat) b.append('\n').append("  ".repeat(depth + 1));
                write(b, l.get(i), flat ? depth : depth + 1);
            }
            if (!flat && !l.isEmpty()) b.append('\n').append("  ".repeat(depth));
            b.append(']');
        } else b.append(str(v.toString()));
    }

    /** A finite number as JSON (integers without a fraction); NaN and infinities as null. */
    public static String num(double d)
    {
        if (!Double.isFinite(d)) return "null";
        if (d == Math.rint(d) && Math.abs(d) < 1e15) return Long.toString((long) d);
        final double r = Math.round(d * 1000) / 1000.0;
        return Double.toString(r);
    }

    public static String str(String s)
    {
        final StringBuilder b = new StringBuilder("\"");
        for (char ch : s.toCharArray())
        {
            switch (ch)
            {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (ch < 0x20 || ch == 0x2028 || ch == 0x2029) b.append(String.format("\\u%04x", (int) ch));
                    else b.append(ch);
                }
            }
        }
        return b.append('"').toString();
    }
}
