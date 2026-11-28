package dev.atakreactive.takx.runtime;

/** The page a panel shows instead of the plugin's own when the bridge/runtime version check fails. */
final class VersionErrorPage
{
    private VersionErrorPage()
    {
    }

    static String html(String owner, RuntimeCompatibility.Result r)
    {
        return "<!doctype html><html><head><meta charset=\"utf-8\"><title>takx-reactive version mismatch</title>"
                + "<style>body{font:14px sans-serif;margin:16px;color:#eee;background:#2b2b2b}"
                + "h1{font-size:16px;color:#ff6b6b}code{color:#fff}</style></head><body>"
                + "<h1 id=\"takx-version-error\">takx-reactive version mismatch</h1>"
                + "<p>The plugin <code>" + esc(owner) + "</code> can't run on the installed takx-reactive runtime.</p>"
                + "<p>Plugin bridge: <code>" + esc(r.bridgeVersion()) + "</code><br>Runtime: <code>"
                + esc(r.runtimeVersion()) + "</code></p><p>" + esc(r.problem()) + "</p></body></html>";
    }

    static String esc(String s)
    {
        if (s == null) return "";
        final StringBuilder b = new StringBuilder(s.length());
        for (char c : s.toCharArray())
        {
            switch (c)
            {
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '&' -> b.append("&amp;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&#39;");
                default -> b.append(c);
            }
        }
        return b.toString();
    }
}
