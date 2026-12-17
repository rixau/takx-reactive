package dev.atakreactive.takx.fixture.arsenal;

/** JSON text for the few shapes the bridges return. */
final class Json
{
    private Json()
    {
    }

    /** A JSON string literal, or {@code null}. */
    static String str(String s)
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
                default -> {
                    if (c < 0x20 || c == 0x2028 || c == 0x2029) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }

    /** {@code {"status":N,"body":<text as a string>}}. */
    static String response(int status, String body)
    {
        return "{\"status\":" + status + ",\"body\":" + str(body) + "}";
    }

    /** {@code {"error":"..."}}. */
    static String error(String message)
    {
        return "{\"error\":" + str(message) + "}";
    }
}
