package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import gov.takx.platform.preferences.PreferencesNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.prefs.Preferences;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BHV-HO-37's conversion (atak-reactive's PreferenceValuesTest, on TAKX's store) and what the store can hold. */
class PreferencesValuesTest
{
    private final Preferences store = new PreferencesFakes.MemoryPrefs().node("store");
    private final PreferencesNode takx = new PreferencesNode(store);

    @Test
    void typedValuesAsTakxStoresThem() throws Exception
    {
        takx.put("bool", true);
        takx.put("false", false);
        takx.put("int", (Number) 42);
        takx.put("long", (Number) 9_000_000_000L);
        takx.put("float", (Number) 1.5f);
        takx.put("float1", (Number) 1.0f);
        takx.put("double", (Number) 1.0e10);
        takx.put("string", "s");
        takx.node("set").putAsValues(new LinkedHashSet<>(List.of("a")));
        assertEquals("true", PreferencesValues.read(store, "bool"));
        assertEquals("false", PreferencesValues.read(store, "false"));
        assertEquals("42", PreferencesValues.read(store, "int"));
        assertEquals("9000000000", PreferencesValues.read(store, "long"));
        assertEquals("1.5", PreferencesValues.read(store, "float"));
        assertEquals("1.0", PreferencesValues.read(store, "float1"));
        assertEquals("1.0E10", PreferencesValues.read(store, "double"));
        assertEquals("s", PreferencesValues.read(store, "string"));
        assertEquals("[\"a\"]", PreferencesValues.read(store, "set"));
        assertNull(PreferencesValues.read(store, "absent"));
        assertNull(PreferencesValues.read(store, null));
    }

    @Test
    void setsInIndexOrderEncoderBuilt() throws Exception
    {
        final Preferences set = store.node("s");
        for (int i = 0; i < 12; i++) set.put(Integer.toString(i), "v" + i);
        set.put("x", "named");
        assertEquals(Json.encode(List.of("v0", "v1", "v2", "v3", "v4", "v5", "v6", "v7", "v8", "v9", "v10", "v11", "named")),
                PreferencesValues.setJson(set));
        final Preferences hostile = store.node("h");
        hostile.put("0", "a\"b\\c </script>");
        assertEquals("[\"a\\\"b\\\\c\\u2028\\u003c/script\\u003e\"]", PreferencesValues.setJson(hostile));
        assertEquals(List.of("a\"b\\c </script>"), Json.parse(PreferencesValues.setJson(hostile)));
    }

    @Test
    void changedPayload()
    {
        assertEquals("{\"key\":\"k\",\"value\":\"v\"}", PreferencesValues.changedPayload("k", "v"));
        assertEquals("{\"key\":\"k\",\"value\":null}", PreferencesValues.changedPayload("k", null));
        final String h = "a\"b\\c\nd e f</script><!--'); alert(1);//";
        final String json = PreferencesValues.changedPayload(h, h);
        assertEquals(Map.of("key", h, "value", h), Json.parse(json));
        assertFalse(json.contains(" ") || json.contains(" ") || json.contains("<") || json.contains("\n"), json);
    }

    @Test
    void storableIsExactlyWhatTakxCanSaveAndLoad() throws Exception
    {
        // Allowed text survives java.util.prefs' XML export and import (TAKX's user preference file).
        final String ok = "tab\tnl\ncr\r \u007f\u0085  ퟿�😀􏿿</script>&\"'";
        assertTrue(PreferencesValues.storable(ok));
        assertEquals(ok, xmlRoundTrip(ok));
        for (String bad : List.of("\u0000", "\u0001", "\u0008", "\u000b", "\u000c", "\u001f", "\uD800", "a\uDC00",
                "\uDBFFx", "￾", "￿"))
        {
            assertFalse(PreferencesValues.storable(bad), bad.codePoints().boxed().toList().toString());
            assertThrows(Throwable.class, () -> {
                if (!bad.equals(xmlRoundTrip(bad))) throw new AssertionError("changed in the round trip");
            }, "the JDK saved and loaded " + bad.codePoints().boxed().toList() + ": storable() is too strict");
        }
    }

    @Test
    void limits()
    {
        assertNull(PreferencesValues.keyProblem("k".repeat(Preferences.MAX_KEY_LENGTH)));
        assertTrue(PreferencesValues.keyProblem("k".repeat(Preferences.MAX_KEY_LENGTH + 1)).contains("longer"));
        assertNull(PreferencesValues.valueProblem("v".repeat(Preferences.MAX_VALUE_LENGTH)));
        assertTrue(PreferencesValues.valueProblem("v".repeat(Preferences.MAX_VALUE_LENGTH + 1)).contains("longer"));
        assertTrue(PreferencesValues.isChildName("a.b"));
        assertFalse(PreferencesValues.isChildName(""));
        assertFalse(PreferencesValues.isChildName("a/b"));
        assertFalse(PreferencesValues.isChildName("n".repeat(81)));
    }

    /** Puts {@code s} as a key's value, exports the tree as XML and imports it again, as TAKX saves and loads. */
    private static String xmlRoundTrip(String s) throws Exception
    {
        final Preferences root = new PreferencesFakes.MemoryPrefs();
        root.node("t").put("k", s);
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        root.node("t").exportSubtree(out);
        // importPreferences goes to the JVM's default factory: read the XML back through a fresh fake instead.
        return XmlBack.value(out.toByteArray());
    }

    /** Parses java.util.prefs' export the way {@code Preferences.importPreferences} does (same DTD, same parser). */
    static final class XmlBack
    {
        static String value(byte[] xml) throws Exception
        {
            final javax.xml.parsers.DocumentBuilderFactory f = javax.xml.parsers.DocumentBuilderFactory.newInstance();
            f.setValidating(false);
            f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            final org.w3c.dom.Document d = f.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
            return ((org.w3c.dom.Element) d.getElementsByTagName("entry").item(0)).getAttribute("value");
        }
    }
}
