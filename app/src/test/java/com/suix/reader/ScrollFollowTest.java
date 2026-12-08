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
        ScrollFollow.Glide glide = new ScrollFollow.Glide();
        assertEquals(0, glide.place(0, 1_000 * ms, 1_000 * ms, true));
        // 28px in 14ms is 2px per millisecond. The sample frame lands on the text.
        assertEquals(28, glide.place(28, 1_014 * ms, 1_014 * ms, true));
        assertTrue(glide.animating(1_014 * ms));
        // Eight milliseconds later the page would have moved about 16px. Follow it.
        int coast = glide.place(28, 1_014 * ms, 1_022 * ms, true);
        assertTrue(coast > 28);
        assertTrue(coast - 28 >= 10 && coast - 28 <= 22);
        // The next real sample is where the text is. Do not skate past it.
        assertEquals(60, glide.place(60, 1_030 * ms, 1_030 * ms, true));
    }

    @Test public void glideStopsWhenThePageStopsAndDoesNotFlingAFarJump() {
        long ms = 1_000_000L;
        ScrollFollow.Glide glide = new ScrollFollow.Glide();
        glide.place(0, 2_000 * ms, 2_000 * ms, true);
        assertEquals(40, glide.place(40, 2_020 * ms, 2_020 * ms, true));
        assertEquals(40, glide.place(40, 2_036 * ms, 2_036 * ms, true));
        assertEquals(40, glide.place(40, 2_036 * ms, 2_044 * ms, true));
        assertFalse(glide.animating(2_044 * ms));
        assertEquals(212, glide.place(212, 2_100 * ms, 2_100 * ms, true));
        assertEquals(417, glide.place(417, 2_114 * ms, 2_114 * ms, true));
        assertEquals(417, glide.place(417, 2_114 * ms, 2_122 * ms, true));
    }

    @Test public void correctedOnScreenTopReplacesTheStaleBinding() {
        ScrollMath.Paragraph stale = ScrollMath.Paragraph.bind(102, 446, ScrollMath.Shift.ZERO);
        ScrollMath.Paragraph latched = ScrollMath.latch(stale, 102, 419, 419 + 952, 0, 2400, ScrollMath.Shift.ZERO);
        assertEquals(419, latched.screenTop(ScrollMath.Shift.ZERO));
        assertEquals(430, latched.screenTop(new ScrollMath.Shift(0, 11)));
        assertSame(stale, ScrollMath.latch(stale, 102, 0, 900, 0, 2400, ScrollMath.Shift.ZERO));
        assertSame(stale, ScrollMath.latch(stale, 102, 450, 450 + 952, 0, 2400, ScrollMath.Shift.ZERO));
    }

    @Test public void projectedParagraphMustNotCrossClipOrMoveACroppedParagraph() {
        assertTrue(ScrollFollow.projectionStable(20, 50, 120, 0, 150));
        assertFalse(ScrollFollow.projectionStable(40, 50, 120, 0, 150));
        assertFalse(ScrollFollow.projectionStable(20, -5, 120, 0, 150));
    }
}
