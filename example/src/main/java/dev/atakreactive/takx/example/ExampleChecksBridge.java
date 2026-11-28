package dev.atakreactive.takx.example;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The page check channel (#11), a custom bridge (#10) the page sees as {@code window.exampleChecks}: the page's
 * check runner ({@code example/web/src/checks/runner.ts}) announces its plan, reports each result as it finishes,
 * then says it is done. WebKit calls these on the JavaFX thread, so they only record what arrived;
 * {@link HeadlessChecks#runPageChecks} reads it. A named public class (WebKit only calls public classes, and TAKX's
 * Jandex indexer refuses an anonymous class declared in a lambda).
 */
public final class ExampleChecksBridge
{
    /** The page's name for it. Not reserved (#10: {@code _takx*}, {@code __takx*}, {@code __atak*}, {@code _atak}). */
    static final String NAME = "exampleChecks";

    /** Checks the page ran and reported, in arrival order, for every run. */
    final List<PageCheckRun.Result> results = new CopyOnWriteArrayList<>();
    /** runId -> the page's plan for it ({@link PageCheckRun#parsePlan}). */
    final Map<String, String> plans = new ConcurrentHashMap<>();
    /** runId -> number of checks the page said it ran. */
    final Map<String, Integer> done = new ConcurrentHashMap<>();

    /** Before a run: one "<id> <deadline ms>" line per check the page will run. */
    public void checksPlanned(String runId, String plan)
    {
        plans.put(runId, plan == null ? "" : plan);
    }

    /** One result (all strings: WebKit's JS -> Java conversion is then unambiguous). */
    public void reportCheck(String runId, String id, String status, String detail, String ms)
    {
        long millis;
        try
        {
            millis = Math.round(Double.parseDouble(ms));
        } catch (RuntimeException e)
        {
            millis = 0;
        }
        results.add(new PageCheckRun.Result(runId, id, status, detail, millis));
    }

    /** The page finished the run {@code runId} after reporting {@code count} checks. */
    public void checksDone(String runId, String count)
    {
        try
        {
            done.put(runId, Integer.parseInt(count));
        } catch (RuntimeException e)
        {
            done.put(runId, -1);
        }
    }
}
