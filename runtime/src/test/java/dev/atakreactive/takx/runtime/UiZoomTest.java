package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** How the page zoom is chosen (#155): the override, FlatLaf's user scale, or 1. */
class UiZoomTest
{
    private static UiZoom.Reading read(Map<String, String> props, Double flatLaf)
    {
        return UiZoom.read("my-plugin", props::get, () -> flatLaf);
    }

    @Test
    void flatLafsUserScaleIsTheZoom()
    {
        assertEquals(new UiZoom.Reading(2, "FlatLaf user scale"), read(Map.of(), 2.0));
        assertEquals(1.5, read(Map.of(), 1.5).zoom());
        assertEquals(1, read(Map.of(), 1.0).zoom());
    }

    @Test
    void withoutFlatLafTheZoomIs1()
    {
        final UiZoom.Reading r = read(Map.of(), null);
        assertEquals(1, r.zoom());
        assertTrue(r.source().startsWith("no FlatLaf user scale"), r.source());
        assertEquals(1, read(Map.of(), 0.0).zoom());
        assertEquals(1, read(Map.of(), Double.NaN).zoom());
        assertEquals(1, read(Map.of(), 100.0).zoom());
    }

    @Test
    void thePluginsOverrideWins()
    {
        assertEquals(new UiZoom.Reading(1.25, "-Dtakx.reactive.zoom.my-plugin=1.25"),
                read(Map.of("takx.reactive.zoom.my-plugin", "1.25"), 2.0));
        assertEquals(1.5, read(Map.of("takx.reactive.zoom.my-plugin", " 150% "), 2.0).zoom());
        assertEquals(2, read(Map.of("takx.reactive.zoom.my-plugin", "2x"), 1.0).zoom());
        // Another plugin's override doesn't apply.
        assertEquals(2, read(Map.of("takx.reactive.zoom.other", "1"), 2.0).zoom());
    }

    @Test
    void anInvalidOverrideIsIgnored()
    {
        for (String bad : new String[] {"", " ", "abc", "0", "-1", "9", "NaN", "Infinity", "1.5dpi", "%"})
        {
            assertEquals(new UiZoom.Reading(2, "FlatLaf user scale"),
                    read(Map.of("takx.reactive.zoom.my-plugin", bad), 2.0), bad);
        }
    }

    @Test
    void parse()
    {
        assertEquals(1.5, UiZoom.parse("1.5"));
        assertEquals(1.5, UiZoom.parse("150%"));
        assertEquals(1.5, UiZoom.parse("1.5X"));
        assertEquals(0.25, UiZoom.parse("0.25"));
        assertEquals(8.0, UiZoom.parse("8"));
        assertNull(UiZoom.parse("0.2"));
        assertNull(UiZoom.parse("8.5"));
        assertNull(UiZoom.parse("NaN"));
    }

    @Test
    void javaFxGetsJava2DsScaleOnlyWhenNothingElseSetsIt()
    {
        assertEquals("2.0", ReactiveRuntime.glassScaleFor("Linux", null, null, 2.0));
        assertEquals("1.5", ReactiveRuntime.glassScaleFor("Linux", null, "", 1.5));
        assertNull(ReactiveRuntime.glassScaleFor("Linux", null, null, 1.0));
        assertNull(ReactiveRuntime.glassScaleFor("Linux", "1", null, 2.0));
        assertNull(ReactiveRuntime.glassScaleFor("Linux", null, "2", 2.0));
        assertNull(ReactiveRuntime.glassScaleFor("Windows 11", null, null, 2.0));
        assertNull(ReactiveRuntime.glassScaleFor(null, null, null, 2.0));
        assertNull(ReactiveRuntime.glassScaleFor("Linux", null, null, Double.NaN));
    }
}
