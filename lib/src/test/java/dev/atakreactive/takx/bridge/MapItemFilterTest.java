package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MapItemFilter} against the SDK's {@code matchesFilter} (BHV-MI-38; rixau/atak-reactive#11): each expectation
 * is what {@code matchesFilter(item, filter)} returns in sdk/src/stores/MapItemStore.ts for the same JSON.
 */
class MapItemFilterTest
{
    private static final Map<String, Object> TRACK = MapItemsRig.typeCase("CoT track");
    private static final Map<String, Object> ORPHAN = MapItemsRig.typeCase("no group, no position, no title");

    private static boolean m(String filter, Map<String, Object> item)
    {
        return MapItemFilter.parse(filter).matches(item);
    }

    @Test
    void emptyFiltersPassEverything()
    {
        assertTrue(MapItemFilter.parse(null).isPassAll());
        assertTrue(MapItemFilter.parse("null").isPassAll());
        assertTrue(m("{}", TRACK));
        assertTrue(m("{}", ORPHAN));
    }

    @Test
    void typeIsExactOrAPrefixWithAStar()
    {
        assertTrue(m("{\"type\":\"a-f-G-U-C\"}", TRACK));
        assertFalse(m("{\"type\":\"a-f-G\"}", TRACK));
        assertTrue(m("{\"type\":\"a-f-*\"}", TRACK));
        assertTrue(m("{\"type\":\"*\"}", ORPHAN));
        assertFalse(m("{\"type\":\"a-h-*\"}", TRACK));
    }

    @Test
    void groupAndVisibleAreExact()
    {
        assertTrue(m("{\"group\":\"Cyan\"}", TRACK));
        assertFalse(m("{\"group\":\"cyan\"}", TRACK));
        assertFalse(m("{\"group\":\"Cyan\"}", ORPHAN));
        assertTrue(m("{\"group\":null}", ORPHAN), "null !== null is false: a null group matches null");
        assertTrue(m("{\"visible\":false}", ORPHAN));
        assertFalse(m("{\"visible\":true}", ORPHAN));
    }

    @Test
    void metaComparesStringOfTheTopLevelField()
    {
        assertTrue(m("{\"meta\":{\"callsign\":\"ALPHA-1\",\"team\":\"Cyan\"}}", TRACK));
        assertTrue(m("{\"meta\":{\"speed\":\"4.2\",\"editable\":\"false\",\"alt\":\"120.5\"}}", TRACK));
        assertTrue(m("{\"meta\":{\"group\":\"\",\"lat\":\"\",\"missing\":\"\"}}", ORPHAN), "null/undefined ?? '' is ''");
        assertFalse(m("{\"meta\":{\"callsign\":\"ALPHA-2\"}}", TRACK));
        assertTrue(m("{\"meta\":{\"speed\":\"0\"}}", ORPHAN));
    }

    @Test
    void criteriaAreAnded()
    {
        assertTrue(m("{\"type\":\"a-f-*\",\"group\":\"Cyan\",\"visible\":true,\"meta\":{\"team\":\"Cyan\"}}", TRACK));
        assertFalse(m("{\"type\":\"a-f-*\",\"group\":\"Cyan\",\"visible\":false}", TRACK));
    }

    @Test
    void jsStringMatchesJavaScript()
    {
        assertEquals("1", MapItemFilter.jsString(1.0));
        assertEquals("0.1", MapItemFilter.jsString(0.1));
        assertEquals("1e+21", MapItemFilter.jsString(1e21));
        assertEquals("true", MapItemFilter.jsString(true));
        assertEquals("1,,a", MapItemFilter.jsString(Json.parse("[1,null,\"a\"]")));
        assertEquals("[object Object]", MapItemFilter.jsString(Json.parse("{}")));
        assertEquals("", MapItemFilter.jsString(null));
    }

    @Test
    void aFilterThatIsNotAnObjectIsRefused()
    {
        assertThrows(IllegalArgumentException.class, () -> MapItemFilter.parse("[1]"));
        assertThrows(IllegalArgumentException.class, () -> MapItemFilter.parse("{\"type\":1}"));
    }
}
