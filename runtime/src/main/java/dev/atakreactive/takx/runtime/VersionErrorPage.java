package dev.atakreactive.takx.runtime;

/**
 * The pages a panel shows instead of the plugin's own when it can't run it: the JavaFX host is too old for this
 * runtime (#304), or the plugin's bridge and runtime versions differ (#9; a plugin built by the takx-reactive Gradle
 * plugin bundles both from one version, so that one only happens to a jar put together by hand). Static HTML, no
 * script; every value is escaped.
 */
final class VersionErrorPage
{
    /** The element id of the host problem, on the page and as the Swing message's component name. */
    static final String HOST_PROBLEM_ID = "takx-host-error";

    private VersionErrorPage()
    {
    }

    /** "JavaFX host too old: needs API {@code required}, installed {@code installed}, run ...". */
    static String hostTooOld(String owner, int required, int installed, String hostVersion)
    {
        final String headline = "JavaFX host too old: needs API " + required + ", installed " + installed + ", "
                + JavaFxHost.INSTALL_HINT;
        return page("JavaFX host too old", "<h1 id=\"" + HOST_PROBLEM_ID + "\">" + esc(headline) + "</h1>"
                + "<p>The plugin <code>" + esc(owner) + "</code> runs on takx-reactive runtime <code>"
                + esc(ReactiveRuntime.version()) + "</code>, which needs the JavaFX host "
                + "(<code>plugin.takx-reactive-javafx</code>) at API level <code>" + required + "</code> or later. "
                + "The installed host" + (hostVersion == null ? "" : ", <code>" + esc(hostVersion) + "</code>,")
                + " provides level <code>" + installed + "</code>.</p>"
                + "<p>Run <code>takx-reactive install-runtime</code> to install a current host, then restart TAKX.</p>");
    }

    /** The plain text for a panel that can't use JavaFX at all (the host's classes can't be linked). */
    static String plainText(String owner, String problem)
    {
        return "takx-reactive: the plugin " + owner + " can't show its panel.\n\n" + problem;
    }

    /** The bridge/runtime version mismatch page (#9). */
    static String bridgeMismatch(String owner, RuntimeCompatibility.Result r)
    {
        return page("takx-reactive version mismatch", "<h1 id=\"takx-version-error\">takx-reactive version mismatch</h1>"
                + "<p>The plugin <code>" + esc(owner) + "</code> can't run on the takx-reactive runtime it carries.</p>"
                + "<p>Plugin bridge: <code>" + esc(r.bridgeVersion()) + "</code><br>Runtime: <code>"
                + esc(r.runtimeVersion()) + "</code></p><p>" + esc(r.problem()) + "</p>");
    }

    private static String page(String title, String body)
    {
        return "<!doctype html><html><head><meta charset=\"utf-8\"><title>" + esc(title) + "</title>"
                + "<style>body{font:14px sans-serif;margin:16px;color:#eee;background:#2b2b2b}"
                + "h1{font-size:16px;color:#ff6b6b}code{color:#fff}</style></head><body>" + body + "</body></html>";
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
