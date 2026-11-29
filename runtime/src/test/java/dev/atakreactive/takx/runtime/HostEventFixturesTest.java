package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The spec's host event fixtures (spec/fixtures, #43) against the real bus (#51): every {@code publishHostEvent}
 * case's {@code returns}, as the page {@code my-plugin} would get it, and every {@code __takxHostEvent} case as the
 * envelope the bus builds for it. lib's {@code HostEventsFixturesTest} covers the bridge's pass-through.
 */
class HostEventFixturesTest
{
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> cases(String fixture) throws IOException
    {
        final Path root = Path.of(System.getProperty("takxReactive.repoRoot", ".."));
        final String text = Files.readString(root.resolve("spec/fixtures").resolve(fixture), StandardCharsets.UTF_8);
        return (List<Map<String, Object>>) ((Map<String, Object>) Json.parse(text)).get("cases");
    }

    private static String wire(Object arg)
    {
        if (arg instanceof Map<?, ?> m && m.containsKey("json")) return Json.encode(m.get("json"));
        return (String) arg;
    }

    @Test
    void publishHostEventReturns() throws IOException
    {
        final List<Map<String, Object>> cases = cases("methods/publishHostEvent.json");
        assertTrue(cases.size() >= 9);
        for (Map<String, Object> c : cases)
        {
            final HostEventBusTest.Rig r = new HostEventBusTest.Rig();
            final PanelHostEvents page = r.page("my-plugin", "main").events;
            final String given = String.valueOf(c.get("given"));
            if (given.contains("100 publishes"))
            {
                for (int i = 0; i < 100; i++) assertEquals("true", page.publish("my-plugin/fill", "null"));
            }
            final List<?> args = (List<?>) c.get("args");
            assertEquals(c.get("returns"), page.publish((String) args.get(0), wire(args.get(1))), (String) c.get("name"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void envelopesMatchTheEventFixtures() throws IOException
    {
        for (Map<String, Object> c : cases("events/__takxHostEvent.json"))
        {
            final Map<String, Object> want = (Map<String, Object>) c.get("payload");
            final String panel = (String) want.get("panel");
            final HostEventEnvelope e = new HostEventEnvelope((String) want.get("topic"), Json.encode(want.get("payload")),
                    (String) want.get("from"), panel, new Object());
            final String text = e.text((Boolean) want.get("self"));
            assertEquals(want, Json.parse(text), (String) c.get("name"));
            assertEquals(List.copyOf(want.keySet()), List.copyOf(((Map<String, Object>) Json.parse(text)).keySet()),
                    "key order: payload first");
        }
    }
}
