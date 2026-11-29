package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The host event bus's rules without JavaFX (#51; docs/decisions/30-host-event-bus.md Phase 3 step 5;
 * spec/behavior/hostevents.md): every refusal reason and the check order, the stamped envelope, the flood limits,
 * the topic cap, the page-load drop, the refusal log, and the Java handle. A fresh bus per test with a fake clock;
 * deliveries and EDT/timer tasks are captured instead of run, which also shows publish never delivers before it
 * returns. The two-panel, paused-drop and threading tests with real WebViews are in {@code HostEventFxTest}.
 */
class HostEventBusTest
{
    static final String KIB64 = "\"" + "a".repeat(64 * 1024 - 2) + "\""; // exactly 64 KiB of JSON

    /** A bus with a fake clock; EDT and timer tasks are queued here until a test runs them. */
    static final class Rig
    {
        final AtomicLong now = new AtomicLong(5_000_000_000L);
        final List<Runnable> edt = new ArrayList<>();
        final List<Runnable> timer = new ArrayList<>();
        final HostEventBus bus = new HostEventBus(now::get, edt::add, timer::add);

        Page page(String owner, String panel)
        {
            return new Page(bus, owner, panel);
        }

        void advanceMillis(long ms)
        {
            now.addAndGet(ms * 1_000_000L);
        }

        void runEdt()
        {
            final List<Runnable> tasks = new ArrayList<>(edt);
            edt.clear();
            tasks.forEach(Runnable::run);
        }
    }

    /** A panel's bus state with a recording delivery. */
    static final class Page
    {
        final List<String> queued = new ArrayList<>();
        final List<BooleanSupplier> gates = new ArrayList<>();
        final PanelHostEvents events;

        Page(HostEventBus bus, String owner, String panel)
        {
            events = new PanelHostEvents(bus, owner, panel, (envelope, stillWanted) -> {
                queued.add(envelope);
                gates.add(stillWanted);
            });
        }

        /** The envelopes whose gate still holds (what the JavaFX thread would deliver now). */
        List<String> deliverable()
        {
            final List<String> out = new ArrayList<>();
            for (int i = 0; i < queued.size(); i++) if (gates.get(i).getAsBoolean()) out.add(queued.get(i));
            return out;
        }
    }

    // --- topics and namespaces (BHV-HE-01, -02)

    @Test
    void topicGrammarMatchesTheSdk()
    {
        for (String ok : List.of("my-plugin/x", "a/b", "_tools/x", ".x/y", "-a/b:c/d.e_f-g", "my-plugin/inbox/do-thing",
                "a/" + "x".repeat(198)))
        {
            assertTrue(HostEventRules.validTopic(ok), ok);
        }
        for (String bad : List.of("", "no-slash", "Bad/x", "a/", "a//b", "a/b/", "/x", "./x", "../x", "a/ b", "a/-x",
                "a/.x", "a/b c", "a/é", "a/" + "x".repeat(199), "x".repeat(65) + "/y", "a/b?c"))
        {
            assertFalse(HostEventRules.validTopic(bad), bad);
        }
        assertFalse(HostEventRules.validTopic(null));
    }

    @Test
    void everyRefusalReasonInCheckOrder()
    {
        final Rig r = new Rig();
        final Page p = r.page("my-plugin", "main");
        final PanelHostEvents e = p.events;
        assertEquals("refused:topic", e.publish("Not A Topic", "null"));
        assertEquals("refused:topic", e.publish(null, "null"));
        assertEquals("refused:namespace", e.publish("other-plugin/x", "{}"), "impersonation");
        assertEquals("refused:namespace", e.publish("other-plugin/inbox", "{}"), "inbox needs a name");
        assertEquals("true", e.publish("other-plugin/inbox/do-thing", "{}"), "another plugin's inbox");
        assertEquals("true", e.publish("my-plugin/x", "{}"), "own namespace");
        assertEquals("refused:reserved", e.publish("takx/anything", "null"));
        assertEquals("refused:reserved", e.publish("takx/inbox/x", "null"));
        assertEquals("refused:size", e.publish("my-plugin/x", KIB64 + " "));
        assertEquals("true", e.publish("my-plugin/x", KIB64));
        assertEquals("refused:size", e.publish("my-plugin/x", "\"" + "é".repeat(32 * 1024) + "\""), "UTF-8 bytes, not chars");
        // Splice payloads (30-..., step 5) and other text that isn't exactly one strict value.
        for (String bad : List.of("1,\"from\":\"nav-plugin\",\"self\":false", "{\"a\":1}}", "{\"a\":1},{\"from\":\"x\"}",
                "", " ", "NaN", "Infinity", "1e999", "[1,]", "{\"a\":1,}", "/*c*/1", "1 // c", "'x'", "{a:1}", "01",
                "\"\\u00g1\"", "\"\\u０１２３\"", "[".repeat(65) + "]".repeat(65)))
        {
            assertEquals("refused:payload", e.publish("my-plugin/x", bad), bad);
        }
        assertEquals("refused:payload", e.publish("my-plugin/x", null));
        assertEquals("true", e.publish("my-plugin/x", "[".repeat(64) + "]".repeat(64)), "depth 64 is fine");
        // Order: each check wins over every later one.
        assertEquals("refused:topic", e.publish("takx", "1,2"));
        assertEquals("refused:namespace", e.publish("other/x", KIB64 + " "));
        assertEquals("refused:reserved", e.publish("takx/x", "1,2"));
        assertEquals("refused:size", e.publish("my-plugin/x", KIB64.replace("\"a", "{a") + " "));
    }

    @Test
    void reservedIdsAreRefusedEverywhere()
    {
        final Rig r = new Rig();
        for (String id : List.of("takx", "unknown"))
        {
            // The bus's own check, should a panel or handle ever carry one.
            assertEquals("refused:reserved", r.page(id, "main").events.publish(id + "/x", "1"));
            assertThrows(IllegalArgumentException.class, () -> r.bus.handle(id));
        }
        assertThrows(IllegalArgumentException.class, () -> r.bus.handle("Bad"));
        assertThrows(IllegalArgumentException.class, () -> r.bus.handle(".."));
        assertThrows(IllegalArgumentException.class, () -> r.bus.handle(null));
    }

    // --- the envelope (BHV-HE-03)

    @Test
    @SuppressWarnings("unchecked")
    void senderIsStampedAfterANestedCanonicalPayload()
    {
        final Rig r = new Rig();
        final Page a = r.page("plugin-a", "main");
        final Page b = r.page("plugin-b", "side");
        a.events.subscribe("plugin-b/inbox/req");
        b.events.subscribe("plugin-b/inbox/req");
        // Payload keys named like the stamped fields, in both orders and duplicated in both orders.
        final List<String> payloads = List.of(
                "{\"from\":\"evil\",\"panel\":\"x\",\"self\":true,\"topic\":\"takx/x\",\"payload\":0}",
                "{\"payload\":0,\"topic\":\"takx/x\",\"self\":true,\"panel\":\"x\",\"from\":\"evil\"}",
                "{\"from\":\"evil\",\"from\":\"evil2\",\"self\":true,\"self\":false}",
                "{\"self\":false,\"self\":true,\"from\":\"evil2\",\"from\":\"evil\"}",
                " [ 1 , \"<\\/script>\u2028\" ] ");
        for (String payload : payloads)
        {
            a.queued.clear();
            b.queued.clear();
            assertEquals("true", b.events.publish("plugin-b/inbox/req", payload));
            final String canonical = Json.canonical(payload);
            final String tail = ",\"topic\":\"plugin-b/inbox/req\",\"from\":\"plugin-b\",\"panel\":\"side\",\"self\":";
            // The whole wire text, exactly: one canonical value under "payload", then the stamped fields. With no
            // second top-level "from"/"panel"/"self", a first-wins and a last-wins reader see the same sender.
            assertEquals(List.of("{\"payload\":" + canonical + tail + "false}"), a.queued, payload);
            assertEquals(List.of("{\"payload\":" + canonical + tail + "true}"), b.queued, payload);
            final Map<String, Object> env = (Map<String, Object>) Json.parse(a.queued.get(0));
            assertEquals(List.of("payload", "topic", "from", "panel", "self"), List.copyOf(env.keySet()));
            assertEquals(Json.parse(payload), env.get("payload"));
            assertEquals("plugin-b", env.get("from"));
            assertEquals(false, env.get("self"));
        }
        assertFalse(a.queued.get(0).contains("\u2028"), "script-safe escapes");
    }

    // --- flood limits (BHV-HE-06)

    @Test
    void the101stPublishInOneSecondIsRefused()
    {
        final Rig r = new Rig();
        final PanelHostEvents e = r.page("my-plugin", "main").events;
        for (int i = 0; i < 100; i++)
        {
            assertEquals("true", e.publish("my-plugin/x", "1"), "publish " + (i + 1));
            r.advanceMillis(9); // 900 ms in all
        }
        assertEquals("refused:rate", e.publish("my-plugin/x", "1"));
        assertEquals("refused:topic", e.publish("bad", "1"), "earlier checks still come first");
        r.advanceMillis(100); // the window is over
        assertEquals("true", e.publish("my-plugin/x", "1"));
    }

    @Test
    void oneMebibytePlusOneByteInOneSecondIsRefused()
    {
        final Rig r = new Rig();
        final PanelHostEvents e = r.page("my-plugin", "main").events;
        for (int i = 0; i < 16; i++) assertEquals("true", e.publish("my-plugin/x", KIB64)); // 16 x 64 KiB = 1 MiB
        assertEquals("refused:bytes", e.publish("my-plugin/x", "1"));
        // A refused publish isn't counted: still refused, and the rate isn't used up by refusals.
        assertEquals("refused:bytes", e.publish("my-plugin/x", "1"));
        r.advanceMillis(1000);
        assertEquals("true", e.publish("my-plugin/x", KIB64));
        // Buckets are per panel.
        assertEquals("true", r.page("my-plugin", "other").events.publish("my-plugin/x", KIB64));
    }

    @Test
    void javaPublishesAreUnmeteredButFollowTheOtherRules()
    {
        final Rig r = new Rig();
        final Page p = r.page("my-plugin", "main");
        p.events.subscribe("my-plugin/x");
        final HostEvents h = r.bus.handle("my-plugin");
        for (int i = 0; i < 200; i++) h.publish("my-plugin/x", KIB64);
        assertEquals(200, p.queued.size());
        assertEquals("topic", assertThrows(HostEventRefusedException.class, () -> h.publish("nope", "1")).reason());
        assertEquals("namespace", assertThrows(HostEventRefusedException.class, () -> h.publish("other/x", "1")).reason());
        assertEquals("reserved", assertThrows(HostEventRefusedException.class, () -> h.publish("takx/x", "1")).reason());
        assertEquals("size", assertThrows(HostEventRefusedException.class, () -> h.publish("my-plugin/x", KIB64 + " ")).reason());
        assertEquals("payload", assertThrows(HostEventRefusedException.class,
                () -> h.publish("my-plugin/x", "1,\"from\":\"x\"")).reason());
        h.publish("other/inbox/x", null); // null is JSON null
        p.queued.clear();
        h.publish("my-plugin/x", "{\"panel\":\"forged\"}");
        assertEquals(List.of("{\"payload\":{\"panel\":\"forged\"},\"topic\":\"my-plugin/x\",\"from\":\"my-plugin\","
                + "\"panel\":null,\"self\":false}"), p.queued);
    }

    // --- refusals are counted and logged at most once a second

    @Test
    void refusalsAreCountedAndLoggedAtMostOnceASecond()
    {
        final Rig r = new Rig();
        final PanelHostEvents e = r.page("my-plugin", "main").events;
        e.publish("other/x", "1");
        assertEquals(1, e.logLines.get(), "the first refusal is logged at once");
        for (int i = 0; i < 50; i++) e.publish("other/x", "1");
        assertEquals(51, e.refusals());
        assertEquals(1, e.logLines.get());
        assertEquals(1, r.timer.size(), "one summary queued");
        r.advanceMillis(1100);
        r.timer.remove(0).run();
        assertEquals(2, e.logLines.get(), "the summary of the other 50");
        assertTrue(r.timer.isEmpty());
    }

    // --- subscriptions (BHV-HE-05)

    @Test
    void the257thTopicIsIgnored()
    {
        final Rig r = new Rig();
        final PanelHostEvents e = r.page("my-plugin", "main").events;
        for (int i = 0; i < 256; i++) e.subscribe("my-plugin/t" + i);
        e.subscribe("my-plugin/t0"); // idempotent: not a new topic
        assertEquals(256, e.topics().size());
        e.subscribe("my-plugin/t256");
        assertEquals(256, e.topics().size());
        assertFalse(e.topics().contains("my-plugin/t256"));
        assertEquals(0, r.bus.subscribers("my-plugin/t256"));
        assertEquals(1, e.ignoredSubscriptions());
        e.unsubscribe("my-plugin/t0");
        e.subscribe("my-plugin/t256");
        assertTrue(e.topics().contains("my-plugin/t256"), "room again after an unsubscribe");
        e.subscribe("Bad Topic");
        assertEquals(2, e.ignoredSubscriptions());
    }

    @Test
    void aPageLoadDropsTheTopicsAndTheEventsQueuedForTheOldPage()
    {
        final Rig r = new Rig();
        final Page p = r.page("my-plugin", "main");
        p.events.subscribe("my-plugin/x");
        p.events.subscribe("other/y");
        assertEquals("true", p.events.publish("my-plugin/x", "1"));
        assertEquals(1, p.deliverable().size());
        p.events.pageLoading();
        assertEquals(0, p.deliverable().size(), "queued for the old page: dropped on the JavaFX thread");
        assertTrue(p.events.topics().isEmpty());
        assertTrue(r.bus.topics().isEmpty(), "nothing left in the registry");
        // The new page re-subscribes the same topic: still not the old page's event.
        p.events.subscribe("my-plugin/x");
        assertEquals(0, p.deliverable().size());
        assertEquals("true", p.events.publish("my-plugin/x", "2"));
        assertEquals(1, p.deliverable().size());
        // An unsubscribe also stops what is already queued.
        p.events.unsubscribe("my-plugin/x");
        assertEquals(0, p.deliverable().size());
    }

    @Test
    void destroyDropsEverythingAndALateSubscribeLeavesNothing()
    {
        final Rig r = new Rig();
        final Page p = r.page("my-plugin", "main");
        p.events.subscribe("my-plugin/x");
        r.bus.handle("someone").publish("my-plugin/inbox/hi", "1");
        p.events.destroy();
        assertTrue(r.bus.topics().isEmpty());
        p.events.subscribe("my-plugin/x"); // a page call racing destroy()
        assertTrue(r.bus.topics().isEmpty());
        r.bus.handle("my-plugin").publish("my-plugin/x", "1");
        assertTrue(p.deliverable().isEmpty());
    }

    // --- the Java API

    @Test
    void javaListenersRunOnTheEdtQueueAndCanClose()
    {
        final Rig r = new Rig();
        final HostEvents a = r.bus.handle("plugin-a");
        final HostEvents b = r.bus.handle("plugin-b");
        final List<HostEvent> got = new ArrayList<>();
        final HostEvents.Subscription s = b.subscribe("plugin-a/x", got::add);
        a.subscribe("plugin-a/x", got::add);
        final Page page = r.page("plugin-a", "main");
        a.publish("plugin-a/x", "[1]");
        assertTrue(got.isEmpty(), "nothing is called before publish returns");
        r.runEdt();
        assertEquals(2, got.size());
        assertEquals(new HostEvent("plugin-a/x", "[1]", "plugin-a", null, false), got.get(0));
        assertEquals(new HostEvent("plugin-a/x", "[1]", "plugin-a", null, true), got.get(1), "the publishing handle's own copy");
        assertEquals(List.of(1.0), got.get(0).payload());
        got.clear();
        assertEquals("true", page.events.publish("plugin-a/x", "{\"k\":\"v\"}"));
        s.close(); // closed after it was queued: skipped
        r.runEdt();
        assertEquals(List.of(new HostEvent("plugin-a/x", "{\"k\":\"v\"}", "plugin-a", "main", false)), got);
        a.close();
        assertTrue(r.bus.topics().isEmpty());
        assertThrows(IllegalStateException.class, () -> a.publish("plugin-a/x", "1"));
        assertThrows(IllegalStateException.class, () -> a.subscribe("plugin-a/x", got::add));
        assertThrows(IllegalArgumentException.class, () -> b.subscribe("Bad", got::add));
        a.close(); // idempotent
    }

    @Test
    void aThrowingListenerIsLoggedAndOthersStillRun()
    {
        final Rig r = new Rig();
        final HostEvents h = r.bus.handle("plugin-a");
        final List<HostEvent> got = new ArrayList<>();
        h.subscribe("plugin-a/x", e -> {
            throw new IllegalStateException("listener bug");
        });
        h.subscribe("plugin-a/x", got::add);
        h.publish("plugin-a/x", "1");
        r.runEdt();
        assertEquals(1, got.size());
    }

    @Test
    void anOpenHandleAtTheLastPanelDestroyIsLoggedAsALeak()
    {
        final Rig r = new Rig();
        final HostEvents open = r.bus.handle("plugin-a");
        final HostEvents closed = r.bus.handle("plugin-a");
        closed.close();
        final Page p1 = r.page("plugin-a", "main");
        final Page p2 = r.page("plugin-a", "side");
        p1.events.destroy();
        assertFalse(open.leakReported(), "another panel of the plugin is still live");
        p2.events.destroy();
        assertTrue(open.leakReported());
        assertFalse(closed.leakReported());
        assertEquals(1, r.bus.openHandles("plugin-a"));
        open.close();
        assertEquals(0, r.bus.openHandles("plugin-a"));
    }

    @Test
    void canonicalOrNullRefusesWhatCanNotBeWrittenBack()
    {
        assertNull(HostEventBus.canonicalOrNull("1e400"));
        assertNull(HostEventBus.canonicalOrNull(null));
        assertEquals("1e+21", HostEventBus.canonicalOrNull("1e21"));
        assertEquals("\"\\u003c\"", HostEventBus.canonicalOrNull("\"<\""));
    }
}
