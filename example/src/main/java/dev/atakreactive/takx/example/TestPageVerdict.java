package dev.atakreactive.takx.example;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whether a run of the page's {@code test-page} set (#32, example/web/src/checks/testPage.ts) shows a working page,
 * beyond each check's own status. Skips never count as passes, so a page that skipped everything (or broke and
 * reported nothing) can't pass the session: the checks in {@link HeadlessChecks#TEST_PAGE_REQUIRED_PASSES} (pure
 * TypeScript, or core bridge only) must really pass, every skip must say why, and a skip that names a bridge method
 * must name one the bridge really lacks. Pure, so {@code TestPageVerdictTest} covers it without TAKX.
 */
final class TestPageVerdict
{
    /**
     * The page's reason for a check whose method is missing (testPage.ts: need / check / typedWriter): on
     * {@code window._takx} ("bridge has no X") or on the example's checks bridge ("example bridge has no X").
     */
    static final Pattern MISSING_METHOD = Pattern.compile("^(example )?bridge has no (\\w+) \\(Phase 3\\)");

    private TestPageVerdict()
    {
    }

    /**
     * Problems with the run, empty if none.
     *
     * @param results what the page reported (planned checks that never reported are already there as failed)
     * @param requiredPasses checks that must pass on any TAKX
     * @param bridgeMethods public method names of the page's {@code window._takx}
     * @param exampleMethods public method names of {@code window.exampleChecks} ({@link ExampleChecksBridge})
     */
    static List<String> problems(List<PageCheckRun.Result> results, List<String> requiredPasses, Set<String> bridgeMethods,
            Set<String> exampleMethods)
    {
        final List<String> out = new ArrayList<>();
        if (results.isEmpty()) out.add("the page reported no test-page checks");
        for (String id : requiredPasses)
        {
            final PageCheckRun.Result r = results.stream().filter(c -> c.id().equals(id)).findFirst().orElse(null);
            if (r == null) out.add(id + " never reported");
            else if (!"pass".equals(r.status())) out.add(id + " must pass but is " + r.status() + ": " + r.detail());
        }
        for (PageCheckRun.Result r : results)
        {
            if (!"skip".equals(r.status())) continue;
            if (r.detail() == null || r.detail().isBlank())
            {
                out.add(r.id() + " skipped without a reason");
                continue;
            }
            final Matcher m = MISSING_METHOD.matcher(r.detail());
            if (!m.find())
            {
                // In a headless TAKX run a check may only skip for a missing method, or because a check it needs
                // didn't pass. Anything else (no self fix, no ground truth, not injected) would be a permanent skip
                // that hides a feature whose method exists.
                if (!r.detail().startsWith("needs ")) out.add(r.id() + " skipped for a reason a headless TAKX run can't accept: " + r.detail());
                continue;
            }
            final boolean example = m.group(1) != null;
            if ((example ? exampleMethods : bridgeMethods).contains(m.group(2)))
            {
                out.add(r.id() + " skipped with \"" + r.detail() + "\", but the " + (example ? "example " : "") + "bridge has "
                        + m.group(2));
            }
        }
        return out;
    }

    /**
     * Problems with a run against {@link StubFeatureBridge}: a check outside {@code mayPass} that passed (it can be
     * satisfied by a bridge returning constants), or a skip for a {@code window._takx} method the stub lacks (the stub
     * must cover every method the page uses, or the proof has a hole).
     */
    static List<String> stubProblems(List<PageCheckRun.Result> results, List<String> mayPass)
    {
        final List<String> out = new ArrayList<>();
        if (results.isEmpty()) out.add("the page reported no test-page checks");
        for (PageCheckRun.Result r : results)
        {
            if ("pass".equals(r.status()) && !mayPass.contains(r.id())) out.add(r.id() + " passed: " + r.detail());
            if (!"skip".equals(r.status()) || r.detail() == null) continue;
            final Matcher m = MISSING_METHOD.matcher(r.detail());
            if (m.find() && m.group(1) == null) out.add(r.id() + " skipped: the stub lacks " + m.group(2));
        }
        return out;
    }

    /** "pass=N skip=N fail=N" over the results. */
    static String counts(List<PageCheckRun.Result> results)
    {
        long pass = results.stream().filter(c -> "pass".equals(c.status())).count();
        long skip = results.stream().filter(c -> "skip".equals(c.status())).count();
        return "pass=" + pass + " skip=" + skip + " fail=" + (results.size() - pass - skip);
    }
}
