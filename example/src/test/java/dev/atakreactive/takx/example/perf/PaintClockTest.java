package dev.atakreactive.takx.example.perf;

import org.junit.jupiter.api.Test;

import javax.swing.JPanel;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** #103 review round 1: a React sample ends at the first paint pass after a JFXPanel repaint requested after its report. */
class PaintClockTest
{
    @Test
    void reactSampleWaitsForAJfxRepaintRequestedAfterTheReport()
    {
        final JPanel jfx = new JPanel();
        final PaintClock.Manager m = new PaintClock.Manager(jfx);
        final List<Long> stamps = new ArrayList<>();
        m.addDirtyRegion(jfx, 0, 0, 1, 1); // a repaint from before the report: not enough
        m.waiters.add(new PaintClock.Waiter(m.jfxDirty.get(), stamps::add));
        m.paintDirtyRegions();
        assertTrue(stamps.isEmpty(), "painted the old repaint");
        m.addDirtyRegion(new JPanel(), 0, 0, 1, 1); // another component's repaint
        m.paintDirtyRegions();
        assertTrue(stamps.isEmpty(), "another component's paint ended it");
        m.addDirtyRegion(jfx, 0, 0, 1, 1);
        m.paintDirtyRegions();
        assertEquals(1, stamps.size());
        assertTrue(m.waiters.isEmpty());
    }

    @Test
    void nativeSampleEndsWithThePassItWasDrawnIn()
    {
        final PaintClock.Manager m = new PaintClock.Manager(null);
        final List<Long> stamps = new ArrayList<>();
        m.thisPass.add(stamps::add);
        m.paintDirtyRegions();
        assertEquals(1, stamps.size());
        m.paintDirtyRegions();
        assertEquals(1, stamps.size());
    }
}
