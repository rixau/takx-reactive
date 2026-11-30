package dev.atakreactive.takx.example.perf;

/**
 * The latency probe's title (#103): {@code LAT-<epoch ms at send>}. The load generator sends it, both panels read the
 * send time back from the title they show, so "send -> painted" uses one clock (TAKX's JVM and its WebView share the
 * OS clock). Same rule as {@code probeSent} in {@code example/web/src/perf/stats.ts}.
 */
public final class LatencyTitle
{
    public static final String PREFIX = "LAT-";

    private LatencyTitle()
    {
    }

    public static String of(long sentMs)
    {
        return PREFIX + sentMs;
    }

    /** The send time in {@code title}, or 0 if it isn't a probe title with a positive time. */
    public static long sent(String title)
    {
        if (title == null || !title.startsWith(PREFIX) || title.length() == PREFIX.length() || title.length() > 24) return 0;
        long v = 0;
        for (int i = PREFIX.length(); i < title.length(); i++)
        {
            final char c = title.charAt(i);
            if (c < '0' || c > '9') return 0;
            v = v * 10 + (c - '0');
        }
        return v;
    }
}
