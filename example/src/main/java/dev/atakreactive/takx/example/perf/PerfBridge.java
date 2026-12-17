package dev.atakreactive.takx.example.perf;

import dev.atakreactive.takx.runtime.BridgeMethod;

/**
 * The Perf page's channel to Java (#103), a custom bridge the page sees as {@code window.examplePerf}. WebKit calls it
 * on the JavaFX thread: every method only records, or hands work to another thread, and returns at once (it never
 * waits on the EDT, and nothing here makes the EDT wait on JavaFX). Every argument and result is a string, so WebKit's
 * JS -> Java conversion is unambiguous. A named public class (WebKit calls only public classes; Jandex).
 */
public final class PerfBridge
{
    /** The page's name for it. Not reserved (#10). */
    public static final String NAME = "examplePerf";

    private final PerfSession session;

    public PerfBridge(PerfSession session)
    {
        this.session = session;
    }

    /** The harness settings as JSON ({@link PerfConfig#json}). */
    @BridgeMethod
    public String config()
    {
        return session.config().json();
    }

    /** The page entered {@code phase} of scenario run {@code run}: later samples and pings are tagged with it. */
    @BridgeMethod
    public String phase(String run, String phase)
    {
        if (phase == null || phase.isEmpty() || phase.length() > 64) return "false";
        session.phase(parseInt(run, 0), phase);
        return "true";
    }

    /**
     * Drives the load generator, on its own thread: {@code create <n>}, {@code churn <hz>} (with the configured
     * pings), {@code stop}, {@code remove}. Returns at once: {@code "true"} if queued, {@code "false"} without a load
     * generator or for an unknown op. The page sees the effect on the map item stream.
     */
    @BridgeMethod
    public String load(String op, String arg)
    {
        final PerfLoad l = session.load();
        if (l == null || op == null) return "false";
        final Runnable task;
        switch (op)
        {
            case "create" -> {
                final int n = parseInt(arg, session.config().items());
                task = () -> call(() -> l.create(n));
            }
            case "churn" -> {
                final double hz = parseDouble(arg, session.config().hz());
                task = () -> l.churn(hz, session.config().pingMs());
            }
            case "stop" -> task = l::stopChurn;
            case "remove" -> task = () -> call(l::remove);
            default -> {
                return "false";
            }
        }
        final Thread t = new Thread(task, "takx-reactive-example-perf-load-op");
        t.setDaemon(true);
        t.start();
        return "true";
    }

    /** Echoes {@code seq} back as the event {@code perf-echo}: the page times the JS -> Java -> JS round trip. */
    @BridgeMethod
    public String echo(String seq)
    {
        return session.emit("perf-echo", "{\"seq\":" + PerfJson.str(seq == null ? "" : seq) + "}") ? "true" : "false";
    }

    /**
     * A React panel latency sample, ms after the send: when the batch arrived, when React committed, and the second
     * animation frame after that (now). Java ends it at the JFXPanel's next paint ({@link PerfSession#reactFrame}).
     */
    @BridgeMethod
    public String latency(String sent, String bridge, String commit, String frame, String batches)
    {
        final long s = parseLong(sent);
        if (s <= 0) return "false";
        session.reactFrame(s, parseLong(bridge), parseLong(commit), parseLong(frame), parseLong(batches));
        return "true";
    }

    /** The page's result for a run it was asked for ({@code perf-run}, {@code perf-roundtrips}); JSON. */
    @BridgeMethod
    public String result(String runId, String json)
    {
        return session.result(runId, json) ? "true" : "false";
    }

    /** Shows ({@code "true"}) or closes the native control panel. Posted to the EDT. */
    @BridgeMethod
    public String nativePanel(String open)
    {
        session.toggleNativeLater("true".equals(open));
        return "true";
    }

    private interface Body
    {
        Object run() throws Exception;
    }

    private static void call(Body b)
    {
        try
        {
            b.run();
        } catch (Exception e)
        {
            org.slf4j.LoggerFactory.getLogger("takx-reactive-example").warn("[example] perf load op failed", e);
        }
    }

    static int parseInt(String s, int dflt)
    {
        try
        {
            return Integer.parseInt(s.trim());
        } catch (RuntimeException e)
        {
            return dflt;
        }
    }

    static double parseDouble(String s, double dflt)
    {
        try
        {
            final double d = Double.parseDouble(s.trim());
            return Double.isFinite(d) ? d : dflt;
        } catch (RuntimeException e)
        {
            return dflt;
        }
    }

    static long parseLong(String s)
    {
        try
        {
            return Math.round(Double.parseDouble(s.trim()));
        } catch (RuntimeException e)
        {
            return -1;
        }
    }
}
