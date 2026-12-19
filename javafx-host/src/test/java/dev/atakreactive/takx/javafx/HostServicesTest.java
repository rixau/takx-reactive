package dev.atakreactive.takx.javafx;

import org.junit.jupiter.api.Test;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.List;

import static dev.atakreactive.takx.javafx.CopyLoaders.assertDifferentCopies;
import static dev.atakreactive.takx.javafx.CopyLoaders.awaitCollected;
import static dev.atakreactive.takx.javafx.CopyLoaders.loaderOf;
import static dev.atakreactive.takx.javafx.CopyLoaders.newCopy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The host's shared services that need no JavaFX toolkit (#302): the host event routing table, plugin-id claims and
 * cross-copy panel counts, used by two runtime copies in two class loaders over the one host loader. The console and
 * navigation services are in {@link HostServicesFxTest}. Each test uses its own ids and topics (the host is one per
 * JVM, and this class's tests share a JVM).
 * <p>
 * The host holds a claim's key weakly (a copy's class, here {@code RuntimeCopy.class} through its copy), so a test
 * keeps each key or copy in a local and ends with {@link Reference#reachabilityFence}: otherwise a GC after the key's
 * last use closes the claim mid-test (#329).
 */
class HostServicesTest
{
    @Test
    void apiLevelIsTwo()
    {
        assertEquals(2, TakxJavaFx.apiLevel());
    }

    // --- host event routing table

    @Test
    void eventsCrossCopiesWithTheirFieldsAndSelf()
    {
        final CopyProbe a = newCopy("a");
        final CopyProbe b = newCopy("b");
        assertDifferentCopies(a, b);
        a.claim("ev-a");
        b.claim("ev-b");
        a.subscribe("ev-b/inbox/x");
        b.subscribe("ev-b/inbox/x");
        assertEquals(2, TakxJavaFx.hostEventSubscribers("ev-b/inbox/x"));

        assertEquals(2, a.publish("ev-b/inbox/x", "{\"n\":1}"));
        assertEquals(List.of("ev-b/inbox/x|{\"n\":1}|ev-a|p|self=true"), a.received());
        assertEquals(List.of("ev-b/inbox/x|{\"n\":1}|ev-a|p|self=false"), b.received());

        // Exact topics only, no wildcards.
        assertEquals(0, a.publish("ev-b/inbox", "1"));
        assertEquals(0, a.publish("ev-b/inbox/x/y", "1"));
        assertEquals(1, a.received().size());
        Reference.reachabilityFence(a);
        Reference.reachabilityFence(b);
    }

    @Test
    void subscribeIsIdempotentAndUnsubscribeReleases()
    {
        final CopyProbe a = newCopy("a");
        a.claim("idem-a");
        a.subscribe("idem-a/t");
        a.subscribe("idem-a/t");
        assertEquals(1, TakxJavaFx.hostEventSubscribers("idem-a/t"));
        assertEquals(1, a.publish("idem-a/t", "1"));
        a.unsubscribe("idem-a/t");
        assertEquals(0, TakxJavaFx.hostEventSubscribers("idem-a/t"));
        assertEquals(0, a.publish("idem-a/t", "2"));
        assertEquals(1, a.received().size());
        Reference.reachabilityFence(a);
    }

    @Test
    void aFailingSubscriberDoesNotStopTheOthers()
    {
        final HostRegistration bad = TakxJavaFx.subscribeHostEvent("fail/t", (t, p, f, pn, s) -> {
            throw new IllegalStateException("boom");
        });
        final CopyProbe a = newCopy("a");
        a.claim("fail-a");
        a.subscribe("fail/t");
        assertEquals(1, a.publish("fail/t", "1"));
        assertEquals(1, a.received().size());
        bad.close();
        assertFalse(bad.isOpen());
        Reference.reachabilityFence(a);
    }

    @Test
    void aSubscriptionClosedDuringFanOutGetsNothingMore()
    {
        final CopyProbe a = newCopy("a");
        a.claim("race-a");
        final HostRegistration[] second = new HostRegistration[1];
        final int[] secondGot = {0};
        final HostRegistration first = TakxJavaFx.subscribeHostEvent("race/t", (t, p, f, pn, s) -> second[0].close());
        second[0] = TakxJavaFx.subscribeHostEvent("race/t", (t, p, f, pn, s) -> secondGot[0]++);
        assertEquals(1, a.publish("race/t", "1"));
        assertEquals(0, secondGot[0]);
        first.close();
        Reference.reachabilityFence(a);
    }

    @Test
    void publishRefusesMissingFields()
    {
        final Object src = new Object();
        final Object key = new Object();
        final PluginClaim c = TakxJavaFx.claimPlugin("fields-x", key);
        assertThrows(NullPointerException.class, () -> c.publishHostEvent(null, "1", null, src));
        assertThrows(NullPointerException.class, () -> c.publishHostEvent("x/t", null, null, src));
        assertThrows(NullPointerException.class, () -> c.publishHostEvent("x/t", "1", null, null));
        assertEquals(0, c.publishHostEvent("x/t", "1", null, src)); // panel may be null (Java)
        c.close();
        Reference.reachabilityFence(key);
    }

    /** {@code from} is the claim's id, always: a plugin can't publish as another (#328 review). */
    @Test
    void fromIsTheClaimsIdAndAClosedClaimCantPublish()
    {
        final java.util.List<String> got = new java.util.concurrent.CopyOnWriteArrayList<>();
        final HostRegistration r = TakxJavaFx.subscribeHostEvent("stamp/t", (t, p, f, pn, s) -> got.add(f + "|" + pn));
        final Object key = new Object();
        final PluginClaim x = TakxJavaFx.claimPlugin("stamp-x", key);
        assertEquals(1, x.publishHostEvent("stamp/t", "1", "panel", new Object()));
        assertEquals(1, x.publishHostEvent("stamp/t", "2", null, new Object()));
        assertEquals(java.util.List.of("stamp-x|panel", "stamp-x|null"), got);
        x.close();
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> x.publishHostEvent("stamp/t", "3", null, new Object()));
        assertTrue(e.getMessage().contains("claim is closed"), e.getMessage());
        assertEquals(2, got.size());
        r.close();
        Reference.reachabilityFence(key);
    }

    /** A registration the copy no longer holds is dropped by the host: weak, so nothing pins the copy. */
    @Test
    void anUnreachableRegistrationEndsByItself() throws Exception
    {
        WeakReference<HostRegistration> ref = new WeakReference<>(
                TakxJavaFx.subscribeHostEvent("gone/t", (t, p, f, pn, s) -> { }));
        awaitCollected(ref, "a dropped registration");
        assertEquals(0, TakxJavaFx.hostEventSubscribers("gone/t"));
    }

    // --- the console fallback (the real listener and WebViews: HostServicesFxTest)

    @Test
    void theFallbackLineIsEscapedCutRedactedAndRateLimited()
    {
        final List<String> out = new java.util.ArrayList<>();
        final long[] now = {0};
        final ConsoleRouting r = new ConsoleRouting(out::add, () -> now[0]);
        final String token = "Zz9_" + "-".repeat(39);
        r.dispatch(null, "a\nb\u0007 /" + token + "/x\r\n", 7, "http://h/" + token + "/s.js");
        assertEquals("[console:unknown/unknown] a\\nb\\u0007 /Zz9_…/x (http://h/Zz9_…/s.js:7)", out.get(0));
        // Cut at MAX_MESSAGE (not base64url, so the token pattern leaves it alone).
        r.dispatch(null, "~".repeat(ConsoleRouting.MAX_MESSAGE + 5), 0, null);
        assertTrue(out.get(1).endsWith("~... (5 more characters) (:0)"), out.get(1));
        // A token glued to other base64url characters is still shortened (#304 review): the whole run goes.
        r.dispatch(null, "k".repeat(44), 0, "");
        assertTrue(out.get(2).contains("] kkkk… ("), out.get(2));
        out.clear();
        final String t = "AbCdEf" + "g".repeat(37); // 43
        for (String line : List.of(
                "http%3A%2F%2F127.0.0.1%3A41234%2F" + t + "%2Findex.html", // encodeURIComponent(location.href)
                "x" + t + "y", "?t=" + t + "&n=1", t, "/" + t, t + "/", "%2F" + t + "%2F", "\"" + t + "\"",
                "2F" + t + "2F"))
        {
            r.dispatch(null, line, 1, line);
        }
        assertEquals(9, out.size(), out.toString());
        for (String l : out)
        {
            assertFalse(l.contains(t.substring(4)), "a token's body reached the fallback line: " + l);
            assertFalse(l.contains(t.substring(10, 20)), "part of a token reached the fallback line: " + l);
        }
        // What isn't a long base64url run is left alone.
        r.dispatch(null, "short ids abc-123 and " + "k".repeat(42), 0, "");
        assertTrue(out.get(9).contains("abc-123 and " + "k".repeat(42)), out.get(9));

        out.clear();
        now[0] = 10_000_000_000L; // a new second
        for (int i = 0; i < ConsoleRouting.FALLBACK_LINES_PER_SECOND + 50; i++) r.dispatch(null, "flood", 0, "");
        assertEquals(ConsoleRouting.FALLBACK_LINES_PER_SECOND, out.size());
        now[0] += 1_000_000_000L;
        r.dispatch(null, "next", 0, "");
        assertTrue(out.get(out.size() - 2).contains("50 console line(s) of unrouted WebViews dropped"), out.toString());
        assertTrue(out.get(out.size() - 1).contains("] next ("), out.toString());
    }

    // --- plugin-id claims and panel counts

    @Test
    void oneCopyPerPluginIdAndOneIdPerCopy()
    {
        final CopyProbe a = newCopy("a");
        final CopyProbe b = newCopy("b");
        assertEquals("claim-x", a.claim("claim-x"));
        final IllegalStateException taken = assertThrows(IllegalStateException.class, () -> b.claim("claim-x"));
        assertTrue(taken.getMessage().contains("already claimed by another"), taken.getMessage());
        final IllegalStateException second = assertThrows(IllegalStateException.class, () -> a.claim("claim-y"));
        assertTrue(second.getMessage().contains("already claimed plugin id 'claim-x'"), second.getMessage());
        assertEquals("claim-x", a.claim("claim-x")); // the same copy again: its own claim
        assertTrue(TakxJavaFx.claimedPlugins().contains("claim-x"));

        a.releaseClaim();
        assertFalse(TakxJavaFx.claimedPlugins().contains("claim-x"));
        assertEquals("claim-x", b.claim("claim-x")); // free again after release
        b.releaseClaim();
    }

    @Test
    void claimArguments()
    {
        assertThrows(NullPointerException.class, () -> TakxJavaFx.claimPlugin(null, new Object()));
        assertThrows(NullPointerException.class, () -> TakxJavaFx.claimPlugin("args", null));
        // The runtime's plugin-id rule (RuntimeData.validId, HostEventRules.RESERVED_IDS), from the host for everyone.
        for (String bad : new String[]{"", ".", "..", "takx", "unknown", "Upper", "a/b", "a b", "\u00fcn", "x".repeat(65)})
        {
            assertThrows(IllegalArgumentException.class, () -> TakxJavaFx.claimPlugin(bad, new Object()), bad);
        }
        for (String good : new String[]{"a", "a.b_c-1", "...", "x".repeat(64), "takx-x", "unknown2"})
        {
            final Object key = new Object();
            final PluginClaim c = TakxJavaFx.claimPlugin(good, key);
            assertEquals(good, c.pluginId());
            assertTrue(c.isOpen(), good);
            c.close();
            Reference.reachabilityFence(key);
        }
    }

    @Test
    void panelCountsAddUpAcrossCopies()
    {
        final int before = TakxJavaFx.openPanels();
        final CopyProbe a = newCopy("a");
        final CopyProbe b = newCopy("b");
        a.claim("count-a");
        b.claim("count-b");
        a.openPanel();
        a.openPanel();
        b.openPanel();
        assertEquals(before + 3, TakxJavaFx.openPanels());
        a.closePanel();
        assertEquals(before + 2, TakxJavaFx.openPanels());
        b.closePanel();
        b.closePanel(); // never below 0
        assertEquals(before + 1, TakxJavaFx.openPanels());
        a.releaseClaim(); // a released copy's panels no longer count
        assertEquals(before, TakxJavaFx.openPanels());
        b.releaseClaim();
    }

    @Test
    void aClaimObjectReportsItsState()
    {
        final Object key = new Object();
        final PluginClaim c = TakxJavaFx.claimPlugin("state-x", key);
        assertSame(c, TakxJavaFx.claimPlugin("state-x", key));
        assertTrue(c.isOpen());
        c.panelOpened();
        assertEquals(1, c.openPanels());
        c.close();
        c.close(); // idempotent
        assertFalse(c.isOpen());
        final PluginClaim again = TakxJavaFx.claimPlugin("state-x", key);
        assertTrue(again.isOpen());
        assertEquals(0, again.openPanels());
        again.close();
        Reference.reachabilityFence(key);
    }

    // --- a copy whose class loader is dropped leaves nothing behind

    @Test
    void aCollectedCopyReleasesItsClaimPanelsAndSubscriptions() throws Exception
    {
        final int before = TakxJavaFx.openPanels();
        final CopyProbe b = newCopy("b");
        b.claim("gc-b");
        b.subscribe("gc/t");
        final WeakReference<ClassLoader> loader = startCopyThatIsThenDropped();
        assertEquals(before + 1, TakxJavaFx.openPanels());
        assertEquals(2, TakxJavaFx.hostEventSubscribers("gc/t"));
        assertTrue(TakxJavaFx.claimedPlugins().contains("gc-a"));

        awaitCollected(loader, "the dropped copy's class loader");

        assertEquals(before, TakxJavaFx.openPanels());
        assertEquals(1, TakxJavaFx.hostEventSubscribers("gc/t"));
        assertFalse(TakxJavaFx.claimedPlugins().contains("gc-a"));
        assertEquals(1, b.publish("gc/t", "1")); // only the live copy is left
        final CopyProbe a2 = newCopy("a2");
        assertEquals("gc-a", a2.claim("gc-a")); // the id is free for the plugin's next copy
        a2.releaseClaim();
        b.releaseClaim();
    }

    /** A copy that claims, opens a panel and subscribes, and is then dropped without releasing anything. */
    private static WeakReference<ClassLoader> startCopyThatIsThenDropped()
    {
        final CopyProbe a = newCopy("a");
        a.claim("gc-a");
        a.openPanel();
        a.subscribe("gc/t");
        return loaderOf(a);
    }
}
