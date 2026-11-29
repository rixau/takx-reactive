package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import gov.takx.platform.preferences.PreferencesNode;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The preferences domain (#50) against its golden fixtures: methods/{getPreference,setPreference,removePreference}.json
 * and events/preferenceChanged.json. Typed values are written the way TAKX and plugin code write them, through TAKX's
 * {@link PreferencesNode} ({@code put(key, boolean)}, {@code put(key, Number)}, {@code putAsValues}).
 */
class PreferencesFixturesTest
{
    private static final String OWNER = "fixture-plugin";

    /** Does what a case's {@code given} says, through TAKX's API (typed) or the bridge (the hostile value). */
    private static void given(PreferencesFakes.Rig rig, Map<String, Object> c) throws Exception
    {
        final String given = String.valueOf(c.get("given"));
        final PreferencesNode store = PreferencesFakes.storeOnEdt(rig, OWNER);
        switch (given)
        {
            case "TAKX stored boolean true" -> Edt.run(() -> store.put("test.reactive.typed.bool", true));
            case "TAKX stored int 42" -> Edt.run(() -> store.put("test.reactive.typed.int", (Number) 42));
            case "TAKX stored long 9000000000" -> Edt.run(() -> store.put("test.reactive.typed.long", (Number) 9_000_000_000L));
            case "TAKX stored float 1.5f" -> Edt.run(() -> store.put("test.reactive.typed.float", (Number) 1.5f));
            case "TAKX stored the string set {\"a\"}" ->
                    Edt.run(() -> store.node("test.reactive.typed.set").putAsValues(new LinkedHashSet<>(List.of("a"))));
            case "null" -> {
            }
            default -> {
                if (!given.startsWith("setPreference(\"hostile\"")) throw new AssertionError("unknown given: " + given);
                assertEquals("true", rig.bridge.setPreference("hostile", (String) c.get("returns")));
            }
        }
    }

    @Test
    void getPreference() throws Exception
    {
        Fixtures.run("methods/getPreference.json", c -> {
            final PreferencesFakes.Rig rig = new PreferencesFakes.Rig(OWNER);
            rig.bridge.setPreference("k", "v");
            given(rig, c);
            final List<?> args = (List<?>) c.get("args");
            Fixtures.assertWire(c.get("returns"), rig.bridge.getPreference((String) args.get(0)));
        });
    }

    @Test
    void setPreference() throws Exception
    {
        Fixtures.run("methods/setPreference.json", c -> {
            final boolean unavailable = String.valueOf(c.get("given")).contains("can't be reached");
            final PreferencesFakes.Rig rig = new PreferencesFakes.Rig(OWNER, !unavailable);
            final List<?> args = (List<?>) c.get("args");
            final String key = (String) args.get(0);
            final String value = (String) args.get(1);
            Fixtures.assertWire(c.get("returns"), rig.bridge.setPreference(key, value));
            if (!unavailable && "true".equals(c.get("returns")))
            {
                // Read-your-writes (BHV-HO-38): the very next read sees it, and it is in the plugin's own node.
                assertEquals(value, rig.bridge.getPreference(key));
                assertEquals(value, Edt.call(() -> rig.userRoot.node(PreferencesStore.path(OWNER)).get(key, null)));
            } else
            {
                assertEquals("null", rig.bridge.getPreference(key));
            }
        });
    }

    @Test
    void removePreference() throws Exception
    {
        Fixtures.run("methods/removePreference.json", c -> {
            final PreferencesFakes.Rig rig = new PreferencesFakes.Rig(OWNER);
            assertEquals("true", rig.bridge.setPreference("k", "v"));
            final String key = (String) ((List<?>) c.get("args")).get(0);
            Fixtures.assertWire(c.get("returns"), rig.bridge.removePreference(key));
            assertEquals("null", rig.bridge.getPreference(key));
            if (!"k".equals(key)) assertEquals("v", rig.bridge.getPreference("k"));
        });
    }

    @Test
    void preferenceChanged() throws Exception
    {
        Fixtures.run("events/preferenceChanged.json", c -> {
            final PreferencesFakes.Rig rig = new PreferencesFakes.Rig(OWNER);
            @SuppressWarnings("unchecked") final Map<String, Object> payload = (Map<String, Object>) c.get("payload");
            final String key = (String) payload.get("key");
            final Object value = payload.get("value");
            if ("TAKX stored int 42".equals(c.get("given"))) given(rig, c);
            else if (value == null)
            {
                rig.bridge.setPreference(key, "before");
                rig.awaitEvent(PreferencesValues.changedPayload(key, "before"));
                rig.bridge.removePreference(key);
            } else rig.bridge.setPreference(key, (String) value);
            final String expected = Json.encode(payload);
            final List<String> seen = rig.awaitEvent(expected);
            assertEquals(payload, Json.parse(seen.get(seen.indexOf(expected))));
            // Encoder-built and script-safe (BHV-TX-03): the separators and '<' never appear raw.
            for (String s : seen) assertTrue(s.indexOf(' ') < 0 && s.indexOf(' ') < 0 && s.indexOf('<') < 0, s);
        });
    }
}
