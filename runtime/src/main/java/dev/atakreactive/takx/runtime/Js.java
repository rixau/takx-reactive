package dev.atakreactive.takx.runtime;

/** JavaScript literal encoding. */
final class Js
{
    private Js()
    {
    }

    /** A JS/JSON string literal for {@code s}, safe to splice into a script (escapes quotes, controls, U+2028/9). */
    static String string(String s)
    {
        if (s == null) return "null";
        final StringBuilder b = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++)
        {
            final char c = s.charAt(i);
            switch (c)
            {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                case ' ' -> b.append("\\u2028");
                case ' ' -> b.append("\\u2029");
                default -> {
                    if (c < 0x20 || c == '<' || c == '>') b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }
}
