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

    @Test public void leadAbsoluteClosedLoopBlendsInsteadOfCancelling() {
        ScrollFollow.Lead lead = new ScrollFollow.Lead();
        lead.setFrameIntervalSec(1f / 120f);
        lead.observe(0, ms(100));
        lead.observe(-40, ms(108));
        lead.observe(-80, ms(116));
        float predicted = lead.predictedY();
        lead.offset(ms(120), true);
        float residual = lead.correctToAnchor(-80f);
        assertEquals(-80f - predicted, residual, 1.5f);
        int after = lead.offset(ms(122), true);
        assertTrue(Math.abs(after) <= 180);
        assertEquals(0, lead.offset(ms(120), false));
    }

    @Test public void leadStopsCoastingWhenStale() {
        ScrollFollow.Lead lead = new ScrollFollow.Lead();
        lead.observe(0, ms(100));
        lead.observe(40, ms(108));
        lead.observe(80, ms(116));
        assertEquals(0, lead.offset(ms(160), true));
        assertFalse(ScrollFollow.acceptContainerStep(0, 543));
        assertTrue(ScrollFollow.acceptContainerStep(0, 38));
        assertEquals(11, ScrollFollow.containerDx(100f, 111f));
    }

    @Test public void correctedOnScreenTopReplacesTheStaleBinding() {
        ScrollMath.Paragraph stale = ScrollMath.Paragraph.bind(102, 446, ScrollMath.Shift.ZERO);
        ScrollMath.Paragraph latched = ScrollMath.latch(stale, 102, 419, 419 + 952, 0, 2400, ScrollMath.Shift.ZERO);
        assertEquals(419, latched.screenTop(ScrollMath.Shift.ZERO));
        assertEquals(430, latched.screenTop(new ScrollMath.Shift(0, 11)));
        assertSame(stale, ScrollMath.latch(stale, 102, 0, 900, 0, 2400, ScrollMath.Shift.ZERO));
        assertSame(stale, ScrollMath.latch(stale, 102, 450, 450 + 952, 0, 2400, ScrollMath.Shift.ZERO));
    }

    @Test public void agreeingBlocksSetThePageStepEvenWhenOneReadingIsFar() {
        int[] deltas = {30, 32, 28, 400};
        assertEquals(32, ScrollFollow.consensusDelta(deltas, 4));
        int[] alone = {400};
        assertEquals(ScrollFollow.NO_PAGE_STEP, ScrollFollow.consensusDelta(alone, 1));
    }
}
