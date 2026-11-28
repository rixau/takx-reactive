package dev.atakreactive.takx.example;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** #32: a Test page run can't pass on skips alone, every skip names its reason, and no skip hides a real method. */
class TestPageVerdictTest
{
    private static final List<String> REQUIRED = List.of("to-mgrs", "distance-to");
    private static final Set<String> BRIDGE = Set.of("getBridgeVersion", "subscribe");
    private static final Set<String> EXAMPLE = Set.of("reportCheck", "writeTypedPreferences");

    private static PageCheckRun.Result r(String id, String status, String detail)
    {
        return new PageCheckRun.Result("run", id, status, detail, 1);
    }

    @Test
    void phase2RunWithRequiredPassesAndReasonedSkipsIsClean()
    {
        final List<PageCheckRun.Result> run = List.of(r("to-mgrs", "pass", "18S"), r("distance-to", "pass", "111006 m"),
                r("add-marker", "skip", "bridge has no addMarker (Phase 3)"),
                r("get-map-item", "skip", "needs add-marker, which skipped: bridge has no addMarker (Phase 3)"));
        assertEquals(List.of(), TestPageVerdict.problems(run, REQUIRED, BRIDGE, EXAMPLE));
        assertEquals("pass=2 skip=2 fail=0", TestPageVerdict.counts(run));
    }

    @Test
    void allSkippedOrNothingReportedFails()
    {
        final List<String> allSkip = TestPageVerdict.problems(List.of(r("to-mgrs", "skip", "x"), r("distance-to", "skip", "y")),
                REQUIRED, BRIDGE, EXAMPLE);
        assertEquals(4, allSkip.size(), allSkip.toString()); // not passing, and skipped for no accepted reason
        assertTrue(allSkip.get(0).contains("to-mgrs must pass but is skip"), allSkip.toString());
        final List<String> none = TestPageVerdict.problems(List.of(), REQUIRED, BRIDGE, EXAMPLE);
        assertTrue(none.contains("the page reported no test-page checks"), none.toString());
        assertTrue(none.contains("to-mgrs never reported"), none.toString());
    }

    @Test
    void skipWithoutReasonFails()
    {
        final List<String> p = TestPageVerdict.problems(List.of(r("to-mgrs", "pass", ""), r("distance-to", "pass", ""),
                r("x", "skip", " ")), REQUIRED, BRIDGE, EXAMPLE);
        assertEquals(List.of("x skipped without a reason"), p);
        final List<String> q = TestPageVerdict.problems(List.of(r("to-mgrs", "pass", ""), r("distance-to", "pass", ""),
                r("get-self-location", "skip", "TAKX has no self location fix")), REQUIRED, BRIDGE, EXAMPLE);
        assertEquals(1, q.size(), q.toString());
        assertTrue(q.get(0).contains("can't accept"), q.get(0));
    }

    @Test
    void skipNamingAMethodTheBridgeHasFails()
    {
        final List<String> p = TestPageVerdict.problems(List.of(r("to-mgrs", "pass", ""), r("distance-to", "pass", ""),
                r("events", "skip", "bridge has no subscribe (Phase 3)")), REQUIRED, BRIDGE, EXAMPLE);
        assertEquals(1, p.size(), p.toString());
        assertTrue(p.get(0).contains("but the bridge has subscribe"), p.get(0));
    }

    @Test
    void exampleBridgeSkipIsCheckedAgainstTheChecksBridge()
    {
        final List<PageCheckRun.Result> base = List.of(r("to-mgrs", "pass", ""), r("distance-to", "pass", ""));
        final List<PageCheckRun.Result> run = new java.util.ArrayList<>(base);
        run.add(r("preference-typed-write", "skip", "example bridge has no writeTypedPreferences (Phase 3)"));
        final List<String> p = TestPageVerdict.problems(run, REQUIRED, BRIDGE, EXAMPLE);
        assertEquals(1, p.size(), p.toString());
        assertTrue(p.get(0).contains("but the example bridge has writeTypedPreferences"), p.get(0));
        assertEquals(List.of(), TestPageVerdict.problems(run, REQUIRED, BRIDGE, Set.of("reportCheck")));
        // A window._takx method of the same name doesn't count for the example bridge, and vice versa.
        assertEquals(List.of(), TestPageVerdict.problems(run, REQUIRED, Set.of("writeTypedPreferences"), Set.of()));
    }

    @Test
    void stubRunMayOnlyPassTheAllowlistAndMustCoverEveryMethod()
    {
        final List<String> may = List.of("to-mgrs", "add-marker");
        final List<PageCheckRun.Result> ok = List.of(r("to-mgrs", "pass", ""), r("add-marker", "pass", "stub-marker"),
                r("get-map-item", "fail", "title Stub"), r("get-self-location", "fail", "getSelfLocation() = 1, 2"),
                r("pan-to", "skip", "needs get-map-center, which failed: x"),
                r("preference-typed-write", "skip", "example bridge has no writeTypedPreferences (Phase 3)"));
        assertEquals(List.of(), TestPageVerdict.stubProblems(ok, may));
        final List<String> p = TestPageVerdict.stubProblems(List.of(r("get-map-groups", "pass", "StubGroup"),
                r("cot-stream-receives", "skip", "bridge has no startCotStream (Phase 3)")), may);
        assertEquals(List.of("get-map-groups passed: StubGroup", "cot-stream-receives skipped: the stub lacks startCotStream"), p);
        assertTrue(TestPageVerdict.stubProblems(List.of(), may).contains("the page reported no test-page checks"));
    }
}
