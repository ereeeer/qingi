package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class FinalPlacementTest {
    private static long ms(int n) { return n * 1_000_000L; }

    @Test public void logged427PixelMismatchBlocksFinalMaskAndTextUntilStable() {
        FinalPlacement.Evidence gate = new FinalPlacement.Evidence();
        gate.observe(FinalPlacement.TOP, 102, 1334, ms(100));
        // 2.17 log: original top 1334, preceding mask top 907.
        assertTrue(gate.wouldBeFar(102, 907, 1859, ms(108)));
        assertEquals(FinalPlacement.FAR, gate.check(102, 907, 1859, ms(108)));
        // A stale node cannot unlock a held overlay.
        assertEquals(FinalPlacement.HOLD, gate.check(102, 1334, 2286, ms(138)));
        gate.observe(FinalPlacement.TOP, 102, 1356, ms(142));
        assertEquals(FinalPlacement.HOLD, gate.check(102, 1356, 2308, ms(145)));
        gate.observe(FinalPlacement.TOP, 102, 1360, ms(155));
        assertEquals(FinalPlacement.SHOW, gate.check(102, 1358, 2310, ms(157)));
        assertEquals(FinalPlacement.FAR, gate.check(102, 215, 1167, ms(158)));
    }

    @Test public void latestCorrectedFrameIsNotHeldByOlderDraw() {
        FinalPlacement.Evidence gate = new FinalPlacement.Evidence();
        gate.observe(FinalPlacement.TOP, 102, 1824, ms(100));
        assertTrue(gate.wouldBeFar(102, 1480, 1726, ms(107))); // 2.15 same-block late jump
        assertEquals(FinalPlacement.SHOW, gate.check(102, 1824, 2070, ms(108)));
        gate.observe(FinalPlacement.TOP, 102, 1480, ms(92)); // older IPC completion
        assertEquals(FinalPlacement.SHOW, gate.check(102, 1824, 2070, ms(111)));
        assertEquals(FinalPlacement.FAR, gate.check(625, 1824, 2070, ms(112))); // newer report's X outlier
    }

    @Test public void onlyUnclippedEdgesAreEvidenceAndBottomCanBeUsed() {
        assertEquals(FinalPlacement.NONE, FinalPlacement.edge(391, 1210, 391, 1210));
        assertEquals(FinalPlacement.BOTTOM, FinalPlacement.edge(391, 1090, 391, 1210));
        assertEquals(FinalPlacement.TOP, FinalPlacement.edge(600, 1210, 391, 1210));
        FinalPlacement.Evidence gate = new FinalPlacement.Evidence();
        gate.observe(FinalPlacement.BOTTOM, 100, 1090, ms(100));
        assertEquals(FinalPlacement.SHOW, gate.check(100, -300, 1095, ms(107)));
        assertEquals(FinalPlacement.FAR, gate.check(100, -300, 945, ms(109)));
    }

    @Test public void smallCorrectionsEaseMonotonicallyAndLargeOnesDoNotInterpolate() {
        assertEquals(-40, FinalPlacement.correction(100, 140, ms(100), ms(100)));
        assertEquals(-20, FinalPlacement.correction(100, 140, ms(100), ms(128)));
        assertEquals(0, FinalPlacement.correction(100, 140, ms(100), ms(156)));
        assertEquals(0, FinalPlacement.correction(100, 244, ms(100), ms(115)));
        assertEquals(0, FinalPlacement.correction(100, 140, ms(100), ms(98)));
    }

    @Test public void ocrWaitsFor150msAfterMotion() {
        assertFalse(FinalPlacement.ocrDue(100, 249, 0, true, true, false));
        assertTrue(FinalPlacement.ocrDue(100, 250, 0, true, true, false));
    }

    @Test public void ocrRunsAlongsideNativeTextWhenThePageChanges() {
        assertTrue(FinalPlacement.ocrDue(0, 500, 0, false, true, false));
        assertTrue(FinalPlacement.ocrDue(0, 500, 100, true, true, false));
        assertFalse(FinalPlacement.ocrDue(0, 2050, 100, false, true, false));
        assertTrue(FinalPlacement.ocrDue(0, 2050, 100, false, true, true));
        assertTrue(FinalPlacement.ocrDue(0, 2050, 100, false, false, false));
    }
}
