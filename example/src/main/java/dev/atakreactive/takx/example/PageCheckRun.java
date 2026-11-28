package dev.atakreactive.takx.example;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Bookkeeping for one run of a page check set (example/web/src/checks/runner.ts): the plan the page announced,
 * when Java stops waiting, and the final list with every planned check that never reported named as failed. Pure,
 * so {@code PageCheckRunTest} covers it without TAKX.
 * <p>
 * Java waits for progress, not for the whole set: after each result it allows the next planned check its own
 * deadline plus {@code slackMs}. A set of any length can run, and one hung check costs only its own deadline.
 */
final class PageCheckRun
{
    /** A check the page said it would run, with its own deadline. */
    record Planned(String id, long deadlineMs)
    {
    }

    /** A result the page reported. */
    record Result(String runId, String id, String status, String detail, long ms)
    {
    }

    private PageCheckRun()
    {
    }

    /** Parses the page's plan: one {@code "<id> <deadline ms>"} line per check. Bad lines are skipped. */
    static List<Planned> parsePlan(String plan)
    {
        final List<Planned> out = new ArrayList<>();
        if (plan == null) return out;
        for (String line : plan.split("\n"))
        {
            final String[] f = line.trim().split(" ");
            if (f.length != 2 || f[0].isEmpty()) continue;
            try
            {
                out.add(new Planned(f[0], Long.parseLong(f[1])));
            } catch (NumberFormatException e)
            {
                // skipped
            }
        }
        return out;
    }

    /**
     * Why Java should stop waiting, or null to keep waiting.
     *
     * @param reported results received so far
     * @param done whether the page said the run is finished
     * @param msSinceProgress time since the plan or the last result arrived
     */
    static String stopReason(List<Planned> plan, int reported, boolean done, long msSinceProgress, long slackMs)
    {
        if (done) return "";
        if (reported >= plan.size()) return ""; // everything is in; checksDone is only a formality
        final Planned next = plan.get(reported);
        final long allowed = next.deadlineMs() + slackMs;
        if (msSinceProgress > allowed)
        {
            return "no result from '" + next.id() + "' within its " + next.deadlineMs() + " ms deadline + " + slackMs
                    + " ms";
        }
        return null;
    }

    /** {@code got} plus a failed result for every planned check that never reported. */
    static List<Result> complete(String runId, List<Planned> plan, List<Result> got, String stopReason)
    {
        final List<Result> out = new ArrayList<>(got);
        final Set<String> seen = new HashSet<>();
        for (Result r : got) seen.add(r.id());
        for (Planned p : plan)
        {
            if (seen.contains(p.id())) continue;
            out.add(new Result(runId, p.id(), "fail", "never reported by the page"
                    + (stopReason == null || stopReason.isEmpty() ? "" : " (" + stopReason + ")"), 0));
        }
        return out;
    }
}
