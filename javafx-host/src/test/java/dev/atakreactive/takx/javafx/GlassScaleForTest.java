package dev.atakreactive.takx.javafx;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** #155: JavaFX gets Java2D's scale on Linux only when nothing else sets a GTK scale (ported from the runtime). */
class GlassScaleForTest
{
    @Test
    void linuxGetsJava2dsScaleUnlessGtkAlreadyHasOne()
    {
        assertEquals("2.0", TakxJavaFx.glassScaleFor("Linux", null, null, 2.0));
        assertEquals("1.5", TakxJavaFx.glassScaleFor("Linux", null, "", 1.5));
        assertNull(TakxJavaFx.glassScaleFor("Linux", null, null, 1.0));
        assertNull(TakxJavaFx.glassScaleFor("Linux", "1", null, 2.0));
        assertNull(TakxJavaFx.glassScaleFor("Linux", null, "2", 2.0));
        assertNull(TakxJavaFx.glassScaleFor("Windows 11", null, null, 2.0));
        assertNull(TakxJavaFx.glassScaleFor(null, null, null, 2.0));
        assertNull(TakxJavaFx.glassScaleFor("Linux", null, null, Double.NaN));
        assertNull(TakxJavaFx.glassScaleFor("Linux", null, null, 9.0));
    }
}
