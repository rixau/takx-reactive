package dev.atakreactive.takx.bridge;

import gov.takx.platform.preferences.PreferencesNode;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.prefs.Preferences;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The plugin preference store (#50): isolation, limits, events from every writer, the listener's life, saving. */
class PreferencesDomainTest
{
    private static final String HOSTILE = "a\"b\\c\nd\u2028e\u2029f</script><!--'); alert(1);//";

    @Test
    void storeIsThePluginsOwnNodeUnderTakxUserPreferences() throws Exception
    {
        final PreferencesFakes.Rig rig = new PreferencesFakes.Rig("plugin-a");
        rig.bridge.setPreference("k", "v");
        rig.bridge.getPreference("k");
        assertEquals("v", Edt.call(() -> rig.root.node("rx/user/takx-reactive/plugin-a/preferences").get("k", null)));
        assertTrue(rig.prefs.entryKeys.stream().allMatch("takx-reactive/plugin-a/preferences"::equals), rig.prefs.entryKeys.toString());
        // Nothing else was written: not the plugin's reserved node, not TAKX's own keys.
        assertFalse(Edt.call(() -> rig.root.node("rx/user/takx-reactive/plugin-a").nodeExists(PreferencesStore.RESERVED)));
        assertEquals(0, Edt.call(() -> rig.userRoot.keys().length));
    }

    @Test
    void pluginsCantReadOrClobberEachOther() throws Exception
    {
        final PreferencesFakes.Rig a = new PreferencesFakes.Rig("plugin-a");
        final PreferencesFakes.Rig b = new PreferencesFakes.Rig(a, "plugin-b");
        a.bridge.setPreference("shared-name", "a's");
        b.bridge.setPreference("shared-name", "b's");
        assertEquals("a's", a.bridge.getPreference("shared-name"));
        assertEquals("b's", b.bridge.getPreference("shared-name"));
        b.bridge.removePreference("shared-name");
        assertEquals("a's", a.bridge.getPreference("shared-name"));
        // b hears nothing of a's key.
        a.bridge.setPreference("only-a", "1");
        a.awaitEvent(PreferencesValues.changedPayload("only-a", "1"));
        assertTrue(b.events().stream().noneMatch(e -> e.contains("only-a")), "b got a's event");
    }

    @Test
    void slashKeysAreKeysNotPathsOutOfTheStore() throws Exception
    {
        final PreferencesFakes.Rig a = new PreferencesFakes.Rig("plugin-a");
        final PreferencesFakes.Rig b = new PreferencesFakes.Rig(a, "plugin-b");
        b.bridge.setPreference("secret", "b's secret");
        Edt.run(() -> a.userRoot.put("callsign", "TAKX's own"));
        // java.util.prefs (TAKX's MemoryPreferences) reads an absent key with '/' as a path: never through the bridge.
        for (String k : List.of("/rx/user/takx-reactive/plugin-b/preferences/secret", "../../plugin-b/preferences/secret",
                "/rx/user/callsign", "x//y", "/", "//"))
        {
            assertEquals("null", a.bridge.getPreference(k), k);
        }
        assertEquals("null", a.bridge.getPreference("plugin-b/preferences/secret"));
        // ...and such keys are ordinary keys in the plugin's node.
        assertEquals("true", a.bridge.setPreference("/rx/user/callsign", "mine"));
        assertEquals("mine", a.bridge.getPreference("/rx/user/callsign"));
        assertEquals("TAKX's own", Edt.call(() -> a.userRoot.get("callsign", null)));
        assertEquals("b's secret", b.bridge.getPreference("secret"));
        // A read never creates nodes.
        assertFalse(Edt.call(() -> a.userRoot.node(PreferencesStore.path("plugin-a")).nodeExists("x")));
    }

    @Test
    void hostileKeysAndValuesRoundTrip() throws Exception
    {
        final PreferencesFakes.Rig rig = new PreferencesFakes.Rig("plugin-a");
        for (String s : List.of(HOSTILE, "", " ", "null", "\uD83D\uDE00", "x".repeat(80), "\t\r\n"))
        {
            assertEquals("true", rig.bridge.setPreference(s, s + "=v"), s);
            assertEquals(s + "=v", rig.bridge.getPreference(s), s);
        }
        assertEquals("true", rig.bridge.setPreference("big", "v".repeat(Preferences.MAX_VALUE_LENGTH)));
        assertEquals("v".repeat(Preferences.MAX_VALUE_LENGTH), rig.bridge.getPreference("big"));
        // The drift BHV-HO-38 keeps: a stored "null" reads as absent through getPreference.
        rig.bridge.setPreference("n", "null");
        assertEquals("null", rig.bridge.getPreference("n"));
    }

    @Test
    void textTheStoreCantHoldIsRefused() throws Exception
    {
        final PreferencesFakes.Rig rig = new PreferencesFakes.Rig("plugin-a");
        for (String bad : List.of("a\u0000b", "a\u0001b", "\u001f", "a\uD800", "\uDC00a", "\uFFFE", "\uFFFF"))
        {
            assertEquals("false", rig.bridge.setPreference("k", bad), "value " + bad.codePoints().boxed().toList());
            assertEquals("false", rig.bridge.setPreference(bad, "v"), "key " + bad.codePoints().boxed().toList());
            assertEquals("true", rig.bridge.removePreference(bad), "a key that can't be stored can't be there");
        }
        assertEquals("false", rig.bridge.setPreference("x".repeat(81), "v"));
        assertEquals("false", rig.bridge.setPreference("k", "v".repeat(Preferences.MAX_VALUE_LENGTH + 1)));
        assertEquals("false", rig.bridge.setPreference(null, "v"));
        assertEquals("false", rig.bridge.setPreference("k", null));
        assertEquals("false", rig.bridge.removePreference(null));
        assertEquals("null", rig.bridge.getPreference(null));
        assertEquals("null", rig.bridge.getPreference("k"));
        assertEquals(0, Edt.call(() -> rig.userRoot.node(PreferencesStore.path("plugin-a")).keys().length));
    }

    @Test
    void storeUnavailable() throws Exception
    {
        final PreferencesFakes.Rig rig = new PreferencesFakes.Rig("plugin-a", false);
        assertEquals("false", rig.bridge.setPreference("k", "v"));
        assertEquals("false", rig.bridge.removePreference("k"));
        assertEquals("null", rig.bridge.getPreference("k"));
    }

    @Test
    void readAfterWriteInOneTaskSeesIt() throws Exception
    {
        final PreferencesFakes.Rig rig = new PreferencesFakes.Rig("plugin-a");
        for (int i = 0; i < 50; i++)
        {
            assertEquals("true", rig.bridge.setPreference("k", "v" + i));
            assertEquals("v" + i, rig.bridge.getPreference("k"));
            assertEquals("true", rig.bridge.removePreference("k"));
            assertEquals("null", rig.bridge.getPreference("k"));
        }
    }

    @Test
    void typedValuesAndStringSetsFromTakxApi() throws Exception
    {
        final PreferencesFakes.Rig rig = new PreferencesFakes.Rig("plugin-a");
        final PreferencesNode store = PreferencesFakes.storeOnEdt(rig, "plugin-a");
        Edt.run(() -> {
            store.put("bool", false);
            store.put("double", (Number) 1.0e10);
            store.put("neg", (Number) (-7L));
            store.node("set").putAsValues(new LinkedHashSet<>(List.of("b", "a", "</script>\u2028")));
            store.node("empty");
        });
        assertEquals("false", rig.bridge.getPreference("bool"));
        assertEquals("1.0E10", rig.bridge.getPreference("double"));
        assertEquals("-7", rig.bridge.getPreference("neg"));
        assertEquals("[\"b\",\"a\",\"\\u003c/script\\u003e\\u2028\"]", rig.bridge.getPreference("set"));
        assertEquals("[]", rig.bridge.getPreference("empty"));
        // removePreference removes a set too; a scalar of the same name wins over a set.
        Edt.run(() -> store.put("set", "scalar"));
        assertEquals("scalar", rig.bridge.getPreference("set"));
        rig.bridge.removePreference("set");
        assertEquals("null", rig.bridge.getPreference("set"));
        assertFalse(Edt.call(() -> rig.userRoot.node(PreferencesStore.path("plugin-a")).nodeExists("set")));
    }

    @Test
    void preferenceChangedForEveryWriterOfTheStore() throws Exception
    {
        final PreferencesFakes.Rig rig = new PreferencesFakes.Rig("plugin-a");
        final PreferencesNode store = PreferencesFakes.storeOnEdt(rig, "plugin-a");
        // Plugin Java code (or TAKX), through TAKX's API.
        Edt.run(() -> store.put("int", (Number) 42));
        rig.awaitEvent("{\"key\":\"int\",\"value\":\"42\"}");
        // Another panel of the same plugin.
        final PreferencesFakes.Rig other = new PreferencesFakes.Rig(rig, "plugin-a");
        other.bridge.setPreference("from-other", "x");
        rig.awaitEvent("{\"key\":\"from-other\",\"value\":\"x\"}");
        // A removal is value null; a string set is sent whole, as it reads; its removal too.
        Edt.run(() -> store.remove("int"));
        rig.awaitEvent("{\"key\":\"int\",\"value\":null}");
        Edt.run(() -> store.node("set").putAsValues(new LinkedHashSet<>(List.of("a"))));
        final List<String> setEvents = rig.awaitEvent("{\"key\":\"set\",\"value\":\"[\\\"a\\\"]\"}");
        assertTrue(setEvents.stream().filter(e -> e.contains("\"set\"")).allMatch(e -> e.contains("[\\\"a\\\"]")),
                "a set is read whole after its writer's EDT task: " + setEvents);
        Edt.run(() -> store.removeChildNode("set"));
        rig.awaitEvent("{\"key\":\"set\",\"value\":null}");
        // A set that existed before the listener started is watched too.
        Edt.run(() -> store.node("old").putAsValues(List.of("1")));
        final PreferencesFakes.Rig late = new PreferencesFakes.Rig(rig, "plugin-a");
        Edt.run(() -> store.node("old").putAsValues(List.of("2")));
        late.awaitEvent("{\"key\":\"old\",\"value\":\"[\\\"2\\\"]\"}");
    }

    @Test
    void droppedWhilePausedNotSubscriptionGated() throws Exception
    {
        final PreferencesFakes.Rig rig = new PreferencesFakes.Rig("plugin-a");
        assertFalse(rig.bridge.isSubscribed(PreferencesDomain.EVENT));
        rig.page.paused = true;
        rig.bridge.setPreference("k", "while paused");
        PreferencesFakes.await("the write", () -> "while paused".equals(rig.bridge.getPreference("k")));
        Thread.sleep(200);
        Edt.drain();
        assertTrue(rig.page.queued.isEmpty(), "sent while paused: " + rig.page.queued);
        rig.page.paused = false;
        rig.bridge.setPreference("k", "resumed");
        rig.awaitEvent("{\"key\":\"k\",\"value\":\"resumed\"}");
    }

    @Test
    void oneListenerPerBridgeRemovedOnDestroy() throws Exception
    {
        final PreferencesFakes.Rig rig = new PreferencesFakes.Rig("plugin-a");
        // More page loads don't add listeners: each change is sent once.
        rig.ctx.pageLoading();
        rig.ctx.pageLoading();
        Edt.drain();
        rig.bridge.setPreference("k", "1");
        rig.awaitEvent("{\"key\":\"k\",\"value\":\"1\"}");
        Thread.sleep(200);
        Edt.drain();
        assertTrue(rig.events().isEmpty());
        Edt.run(rig.ctx::panelDestroyed);
        final PreferencesNode store = PreferencesFakes.storeOnEdt(rig, "plugin-a");
        Edt.run(() -> store.put("k", "after destroy"));
        Thread.sleep(200);
        Edt.drain();
        assertTrue(rig.events().isEmpty(), "sent after destroy");
        // Reads and writes still answer (the page is gone anyway).
        assertEquals("after destroy", rig.bridge.getPreference("k"));
    }

    @Test
    void listenerFollowsAReplacedNode() throws Exception
    {
        final PreferencesFakes.Rig rig = new PreferencesFakes.Rig("plugin-a");
        // TAKX reloading its user preferences from file removes and rebuilds the node tree.
        Edt.run(() -> {
            try
            {
                rig.root.node("rx/user/takx-reactive").removeNode();
            } catch (java.util.prefs.BackingStoreException e)
            {
                throw new IllegalStateException(e);
            }
        });
        assertEquals("null", rig.bridge.getPreference("anything")); // re-resolves, re-attaches
        final PreferencesNode store = PreferencesFakes.storeOnEdt(rig, "plugin-a");
        Edt.run(() -> store.put("k", "new node"));
        rig.awaitEvent("{\"key\":\"k\",\"value\":\"new node\"}");
    }

    @Test
    void savesTakxUserPreferencesOnceAfterWrites() throws Exception
    {
        final PreferencesFakes.Rig rig = new PreferencesFakes.Rig("plugin-a");
        rig.bridge.setPreference("a", "1");
        rig.bridge.setPreference("b", "2");
        rig.bridge.removePreference("a");
        rig.bridge.removePreference("never-set"); // nothing changed: no extra save
        Edt.drain();
        assertEquals(0, rig.prefs.saves.get());
        Edt.run(() -> rig.clock.advance(PreferencesDomain.SAVE_DELAY_MS - 1));
        assertEquals(0, rig.prefs.saves.get());
        Edt.run(() -> rig.clock.advance(1));
        assertEquals(1, rig.prefs.saves.get());
        Edt.run(() -> rig.clock.advance(10 * PreferencesDomain.SAVE_DELAY_MS));
        assertEquals(1, rig.prefs.saves.get());
        assertNull(Edt.call(() -> rig.userRoot.node(PreferencesStore.path("plugin-a")).get("a", null)));
    }
}
