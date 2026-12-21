package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class CoordinateFusionTest {
    private static final long MS = 1_000_000L;
    @Test public void visualBridgeDoesNotMoveNeighborsOrPersistIntoNextNodeStep() {
        ScrollMotion motion = new ScrollMotion();
        ScrollMotion.Row a = new ScrollMotion.Row(), b = new ScrollMotion.Row();
        motion.begin(100*MS, 120);
        motion.add(a, 1, 300, 100*MS, true);
        motion.add(b, 1, 600, 100*MS, true);
        motion.finish();
        assertTrue(a.acceptVisual(312, 108*MS, 108*MS));
        assertEquals(300, a.shown());
        assertEquals(600, b.shown());
        motion.begin(116*MS, 120);
        motion.add(a, 1, 320, 116*MS, true);
        motion.add(b, 1, 620, 116*MS, true);
        motion.finish();
        assertFalse(a.acceptVisual(312, 108*MS, 116*MS));
        assertEquals(300, b.shown()-a.shown());
    }
    @Test public void bridgeRejectsStaleFutureLargeAndNewerIndependentObservations() {
        ScrollMotion motion = new ScrollMotion();
        ScrollMotion.Row a = new ScrollMotion.Row();
        motion.begin(100*MS, 120);
        motion.add(a, 1, 300, 100*MS, true);
        motion.finish();
        assertFalse(a.acceptVisual(320, 108*MS, 133*MS));
        assertFalse(a.acceptVisual(320, 113*MS, 110*MS));
        assertFalse(a.acceptVisual(325, 108*MS, 110*MS));
        a.original(300, 109*MS);
        assertFalse(a.acceptVisual(320, 108*MS, 110*MS));
    }
    @Test public void olderOrConflictingSameTimeDirectReadCannotClearHold() {
        FinalPlacement.Evidence e = new FinalPlacement.Evidence();
        e.observe(FinalPlacement.TOP, 12, 500, 100*MS);
        assertEquals(FinalPlacement.FAR, e.check(12, 300, 360, 105*MS));
        e.verified(FinalPlacement.TOP, 12, 300, 98*MS);
        e.verified(FinalPlacement.TOP, 12, 300, 100*MS);
        assertEquals(FinalPlacement.HOLD, e.check(12, 500, 560, 106*MS));
        e.verified(FinalPlacement.TOP, 12, 500, 109*MS);
        assertEquals(FinalPlacement.SHOW, e.check(12, 500, 560, 110*MS));
    }

    @Test public void finalGateUsesLatestSameColumnOriginalButDoesNotVetoNewerPlacement() {
        FinalPlacement.Evidence e = new FinalPlacement.Evidence();
        e.observe(FinalPlacement.TOP, 102, 2268, 185_974*MS);
        assertTrue(e.contradictsFinal(102, 1257, 1495, 185_960*MS, 185_985*MS));
        assertFalse(e.contradictsFinal(102, 2268, 2506, 185_974*MS, 185_985*MS));
        assertFalse(e.contradictsFinal(180, 1257, 1495, 185_960*MS, 185_985*MS));
        assertFalse(e.contradictsFinal(102, 1257, 1495, 185_980*MS, 185_985*MS));
        assertFalse(e.contradictsFinal(102, 1257, 1495, 185_960*MS, 186_011*MS));
        assertFalse(e.contradictsFinal(102, 2200, 2438, 185_960*MS, 185_985*MS));
    }

    @Test public void verifiedLargeLocalCorrectionDoesNotDragASharedPage() {
        ScrollMotion motion = new ScrollMotion();
        ScrollMotion.Row a = new ScrollMotion.Row(), b = new ScrollMotion.Row();
        motion.begin(100*MS, 120);
        motion.add(a, 1, 1257, 100*MS, true);
        motion.add(b, 1, 600, 100*MS, true);
        motion.finish();
        motion.begin(116*MS, 120);
        motion.add(a, 1, 2268, 116*MS, true);
        motion.add(b, 1, 600, 116*MS, true);
        motion.finish();
        assertEquals(1257, a.shown());
        assertEquals(600, b.shown());
        assertTrue(a.useFinalDirect(2268, 116*MS, 116*MS));
        assertFalse(a.useFinalDirect(2268, 99*MS, 116*MS));
        assertFalse(a.useFinalDirect(1300, 116*MS, 116*MS));
        assertEquals(600, b.shown());
    }

    @Test public void earlyAnchorWakesOnlyRecentlyPaintedChangedParagraphs() {
        var source = new DirectPlacement.Source(102, 299, 1346, 537, FinalPlacement.TOP, 106*MS);
        assertTrue(source.needsEarlyFrame(102, 475, 713, 100*MS, 110*MS));
        assertFalse(source.needsEarlyFrame(102, 300, 538, 100*MS, 110*MS));
        assertFalse(source.needsEarlyFrame(102, 475, 713, 108*MS, 110*MS));
        assertFalse(source.needsEarlyFrame(102, 475, 713, 0, 110*MS));
        assertFalse(source.needsEarlyFrame(120, 475, 713, 100*MS, 110*MS));
        assertFalse(source.needsEarlyFrame(102, 475, 713, 100*MS, 145*MS));
    }

    @Test public void earlyBottomWitnessUsesTheUnclippedEdge() {
        var source = new DirectPlacement.Source(102, 140, 1346, 480, FinalPlacement.BOTTOM, 106*MS);
        assertFalse(source.needsEarlyFrame(102, 240, 480, 100*MS, 110*MS));
        assertTrue(source.needsEarlyFrame(102, 140, 620, 100*MS, 110*MS));
    }
}
