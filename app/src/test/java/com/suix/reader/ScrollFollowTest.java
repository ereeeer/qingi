package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class ScrollFollowTest {
    private static long ms(int n) { return n * 1_000_000L; }

    @Test public void activeProbesStayWithinTargetBudgetAndOldObservationsExpire() {
        assertEquals(8, ScrollFollow.probeIntervalMs(true, 120));
        assertEquals(10, ScrollFollow.probeIntervalMs(true, 90));
        assertEquals(12, ScrollFollow.probeIntervalMs(true, 60));
        assertTrue(ScrollFollow.current(ms(30), ms(125), ScrollFollow.MAX_AGE_MS));
        assertFalse(ScrollFollow.current(ms(30), ms(126), ScrollFollow.MAX_AGE_MS));
        assertFalse(ScrollFollow.current(ms(126), ms(125), ScrollFollow.MAX_AGE_MS));
        assertTrue(ScrollFollow.DISPLAY_HOLD_MS > ScrollFollow.MAX_AGE_MS);
        assertTrue(ScrollFollow.current(ms(30), ms(250), ScrollFollow.DISPLAY_HOLD_MS));
        assertFalse(ScrollFollow.current(ms(30), ms(251), ScrollFollow.DISPLAY_HOLD_MS));
    }

    @Test public void holdsOneUnconfirmedLargeJumpButFreshEvidenceRecovers() {
        ScrollFollow.Guard guard = new ScrollFollow.Guard();
        assertFalse(guard.accept(1480, 1824, ms(120), false));
        assertTrue(guard.hidden());
        assertFalse(guard.accept(1480, 1950, ms(134), false));
        assertTrue(guard.accept(1480, 1961, ms(146), false));
        assertFalse(guard.hidden());
        assertTrue(guard.accept(1961, 2305, ms(162), true));
        assertFalse(guard.accept(2305, 2679, ms(176), false));
        assertFalse(guard.accept(2305, 2681, ms(273), false));
        assertTrue(guard.accept(2305, 2307, ms(285), false));
    }

    @Test public void predictionStopsOnFirstReversalAndTapersWithoutObservations() {
        ScrollFollow.Lead lead = new ScrollFollow.Lead();
        lead.observe(0, ms(100));
        lead.observe(-45, ms(112));
        assertEquals(0, lead.offset(ms(114), true));
        lead.observe(-95, ms(124));
        int normal = lead.offset(ms(137), true);
        assertTrue(normal < 0 && normal >= -40);
        assertTrue(Math.abs(lead.offset(ms(153), true)) < Math.abs(normal));
        assertEquals(0, lead.offset(ms(157), true));
        assertEquals(0, lead.offset(ms(138), false));
        lead.observe(-65, ms(140)); // first reverse observation disables old velocity
        assertEquals(0, lead.offset(ms(143), true));
        lead.observe(-35, ms(152));
        assertTrue(lead.offset(ms(153), true) > 0);
        lead.observe(-75, ms(145)); // late packet cannot re-enable prior direction
        assertTrue(lead.offset(ms(153), true) > 0);
    }

    @Test public void freshSampleDoesNotThrowTheOverlayAheadOfTheText() {
        ScrollFollow.Lead lead = new ScrollFollow.Lead();
        lead.observe(0, ms(100));
        lead.observe(40, ms(112));
        lead.observe(80, ms(124));
        assertEquals(0, lead.offset(ms(124), true));
        int coast = lead.offset(ms(132), true);
        assertTrue(coast > 0 && coast <= 18);
        assertFalse(ScrollFollow.acceptContainerStep(0, 543));
        assertTrue(ScrollFollow.acceptContainerStep(0, 38));
        assertEquals(11, ScrollFollow.containerDx(100f, 111f));
    }

    @Test public void glideKeepsThePageRateBetweenSamples() {
        long ms = 1_000_000L;
        ScrollFollow.Glide.resetShared();
        ScrollFollow.Glide glide = new ScrollFollow.Glide();
        assertEquals(0, glide.place(0, 1_000 * ms, 1_000 * ms, true));
        // 28px in 14ms is the page's own step. Follow it, do not sit still.
        int stepped = glide.place(28, 1_014 * ms, 1_014 * ms, true);
        assertTrue(stepped >= 20 && stepped <= 32);
        assertTrue(glide.animating(1_014 * ms));
        int coast = glide.place(28, 1_014 * ms, 1_022 * ms, true);
        assertTrue(coast > stepped);
        assertTrue(coast - 28 <= 20);
        int landed = glide.place(60, 1_030 * ms, 1_030 * ms, true);
        assertTrue(Math.abs(landed - 60) <= 8);
    }

    @Test public void smallSampleTwitchesDoNotHopTheOverlay() {
        long ms = 1_000_000L;
        ScrollFollow.Glide.resetShared();
        ScrollFollow.Glide glide = new ScrollFollow.Glide();
        // 2.41 log: one block hopped +3, -5, +6, +2, -5, +4, -3 around a steady line.
        int[] samples = {1928, 1931, 1926, 1932, 1934, 1929, 1933, 1930, 1930};
        int y = glide.place(samples[0], 3_000 * ms, 3_000 * ms, true);
        int min = y, max = y;
        int previous = y;
        for (int i = 1; i < samples.length; i++) {
            y = glide.place(samples[i], (3_000 + i * 14L) * ms, (3_000 + i * 14L) * ms, true);
            if (y < min) min = y;
            if (y > max) max = y;
            // A reversal of the drawn position is the chatter the owner saw.
            if (i > 1) assertTrue(Math.abs(y - previous) <= 2);
            previous = y;
        }
        assertTrue(max - min <= 2);
        assertEquals(1928, y);
    }

    @Test public void glideStopsWhenThePageStopsAndDoesNotFlingAFarJump() {
        long ms = 1_000_000L;
        ScrollFollow.Glide.resetShared();
        ScrollFollow.Glide glide = new ScrollFollow.Glide();
        glide.place(0, 2_000 * ms, 2_000 * ms, true);
        int moved = glide.place(40, 2_020 * ms, 2_020 * ms, true);
        assertTrue(moved >= 32 && moved <= 44);
        int held = glide.place(40, 2_036 * ms, 2_036 * ms, true);
        assertTrue(Math.abs(held - 40) <= 8);
        // The slide does not run on after the page rate has gone quiet.
        assertFalse(glide.animating(2_100 * ms));
        int rested = glide.place(40, 2_036 * ms, 2_100 * ms, true);
        assertTrue(Math.abs(rested - 40) <= 10);
        // A single far reading is not adopted. The block stays where it was.
        int ignored = glide.place(212, 2_100 * ms, 2_100 * ms, true);
        assertTrue(Math.abs(ignored - rested) <= 2);
        assertTrue(Math.abs(ignored - 212) > 28);
    }

    @Test public void everyBlockSlidesWhenAnyBlockSeesThePageMove() {
        long ms = 1_000_000L;
        ScrollFollow.Glide.resetShared();
        ScrollFollow.Glide moving = new ScrollFollow.Glide();
        ScrollFollow.Glide quiet = new ScrollFollow.Glide();
        assertEquals(0, moving.place(0, 4_000 * ms, 4_000 * ms, true));
        assertEquals(800, quiet.place(800, 4_000 * ms, 4_000 * ms, true));
        int stepped = moving.place(32, 4_016 * ms, 4_016 * ms, true);
        assertTrue(stepped >= 24 && stepped <= 36);
        // No new reading for the second block. It still moves with the page, and not a line past its text.
        int coast = quiet.place(800, 4_000 * ms, 4_016 * ms, true);
        assertTrue(coast > 800);
        assertTrue(coast - 800 <= 10);
        assertTrue(quiet.animating(4_008 * ms));
        // A fresh reading that did not move drops that block's extra lead.
        int held = quiet.place(800, 4_024 * ms, 4_024 * ms, true);
        assertTrue(Math.abs(held - 800) <= 10);
    }

    @Test public void twoParagraphEndsHoldTheBlockBetweenThem() {
        // Last stable span: 100 above, 250 in the middle, 400 below.
        int[] held = ScrollFollow.Bridge.ends(120, 700, 100, 400);
        // The lower reading jumped alone. It keeps the upper end's motion.
        assertEquals(120, held[0]);
        assertEquals(420, held[1]);
        assertEquals(270, ScrollFollow.Bridge.middle(held[0], held[1], 100, 400, 250));
        // Both ends trusted and moving together: the span moves as one piece.
        int[] both = ScrollFollow.Bridge.ends(80, 380, 100, 400);
        assertEquals(80, both[0]);
        assertEquals(380, both[1]);
        assertEquals(230, ScrollFollow.Bridge.middle(both[0], both[1], 100, 400, 250));
        // Only the lower end is trusted. The upper end stays on its last stable side.
        int[] lowerOnly = ScrollFollow.Bridge.ends(500, 415, 100, 400);
        assertEquals(115, lowerOnly[0]);
        assertEquals(415, lowerOnly[1]);
        // Neither reading is usable. Both ends stay put.
        int[] neither = ScrollFollow.Bridge.ends(900, 1200, 100, 400);
        assertEquals(100, neither[0]);
        assertEquals(400, neither[1]);
    }

    @Test public void aFarReadingIsHeldUntilASecondSampleAgrees() {
        long ms = 1_000_000L;
        ScrollFollow.Glide.resetShared();
        ScrollFollow.Glide glide = new ScrollFollow.Glide();
        assertEquals(100, glide.place(100, 6_000 * ms, 6_000 * ms, true));
        // One outlier must not teleport the block.
        assertEquals(100, glide.place(360, 6_016 * ms, 6_016 * ms, true));
        assertEquals(100, glide.place(100, 6_016 * ms, 6_024 * ms, true));
        // The same far offset again must not walk or reverse.
        assertEquals(100, glide.place(360, 6_040 * ms, 6_040 * ms, true));
        assertEquals(100, glide.place(360, 6_056 * ms, 6_056 * ms, true));
    }

    @Test public void anEdgeHoldFollowsWhenTheSourceHasMovedOn() {
        // Drawn at the bottom edge, source already up the page.
        assertEquals(926, ScrollFollow.Bridge.releaseEdge(2330, 926, 80, 2337));
        // A far reading that is not stuck on the edge stays held.
        assertEquals(400, ScrollFollow.Bridge.releaseEdge(400, 900, 80, 2337));
        // Still near the edge and the source is close: stay.
        assertEquals(2330, ScrollFollow.Bridge.releaseEdge(2330, 2280, 80, 2337));
    }

    @Test public void anOldAnchorIsNotDraggedByALaterMeasuringFrame() {
        long ms = 1_000_000L;
        ScrollFollow.Glide.resetShared();
        ScrollFollow.Glide mover = new ScrollFollow.Glide();
        ScrollFollow.Glide stale = new ScrollFollow.Glide();
        mover.place(0, 5_000 * ms, 5_000 * ms, true);
        stale.place(400, 1_000 * ms, 1_000 * ms, true);
        mover.place(36, 5_016 * ms, 5_016 * ms, true);
        // 2.44 timed the page speed from this later frame and pulled the old block along.
        assertEquals(400, stale.place(400, 1_000 * ms, 5_024 * ms, true));
        assertFalse(stale.animating(5_024 * ms));
    }

    @Test public void correctedOnScreenTopReplacesTheStaleBinding() {
        ScrollMath.Paragraph stale = ScrollMath.Paragraph.bind(102, 446, ScrollMath.Shift.ZERO);
        ScrollMath.Paragraph latched = ScrollMath.latch(stale, 102, 419, 419 + 952, 0, 2400, ScrollMath.Shift.ZERO);
        assertEquals(419, latched.screenTop(ScrollMath.Shift.ZERO));
        assertEquals(430, latched.screenTop(new ScrollMath.Shift(0, 11)));
        assertSame(stale, ScrollMath.latch(stale, 102, 0, 900, 0, 2400, ScrollMath.Shift.ZERO));
        assertSame(stale, ScrollMath.latch(stale, 102, 450, 450 + 952, 0, 2400, ScrollMath.Shift.ZERO));
    }

    @Test public void aPublishedPageStepMovesABlockWhoseReadingStayedBehind() {
        long ms = 1_000_000L;
        ScrollFollow.Glide.resetShared();
        ScrollFollow.Glide glide = new ScrollFollow.Glide();
        assertEquals(500, glide.place(500, 7_000 * ms, 7_000 * ms, true));
        ScrollFollow.Glide.publishPageStep(36, true, 7_016 * ms);
        // The reading is still the old coordinate. The page step carries the block.
        int carried = glide.place(500, 7_000 * ms, 7_016 * ms, true);
        assertTrue(Math.abs(carried - 536) <= 2);
        ScrollFollow.Glide.resetShared();
    }

    @Test public void agreeingBlocksSetThePageStepEvenWhenOneReadingIsFar() {
        int[] deltas = {30, 32, 28, 400};
        assertEquals(32, ScrollFollow.consensusDelta(deltas, 4));
        int[] alone = {400};
        assertEquals(ScrollFollow.NO_PAGE_STEP, ScrollFollow.consensusDelta(alone, 1));
    }

    @Test public void projectedParagraphMustNotCrossClipOrMoveACroppedParagraph() {
        assertTrue(ScrollFollow.projectionStable(20, 50, 120, 0, 150));
        assertFalse(ScrollFollow.projectionStable(40, 50, 120, 0, 150));
        assertFalse(ScrollFollow.projectionStable(20, -5, 120, 0, 150));
    }
}
