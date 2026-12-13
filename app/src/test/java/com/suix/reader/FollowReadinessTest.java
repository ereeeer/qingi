package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class FollowReadinessTest {
    private final VisualTrail trail = new VisualTrail();
    private static final long MS = 1_000_000L;

    @Test public void acceptedButUndrawnHintsCannotSlowNodeReads() {
        for (int i = 1; i <= 244; i++) {
            long t = i * 8 * MS;
            trail.add(t, t + 8 * MS, -10);
            trail.rendered(4, 0);
            assertTrue(trail.fresh(t + 9 * MS));
            assertFalse(trail.supportsPolling(t + 9 * MS));
            assertEquals(8, ScanTuning.anchorInterval(8, trail.supportsPolling(t + 9 * MS), false));
        }
    }

    @Test public void partialEmptyOrExpiredFramesResumeNormalPolling() {
        trail.add(100 * MS, 108 * MS, 10);
        trail.rendered(0, 0);
        assertFalse(trail.supportsPolling(110 * MS));
        trail.rendered(4, 3);
        assertFalse(trail.supportsPolling(110 * MS));
        trail.rendered(4, 4);
        assertTrue(trail.supportsPolling(110 * MS));
        assertFalse(trail.supportsPolling(125 * MS));
        trail.add(108 * MS, 116 * MS, -10);
        assertFalse(trail.supportsPolling(117 * MS));
        trail.rendered(2, 2);
        trail.clear();
        assertFalse(trail.supportsPolling(117 * MS));
    }

    @Test public void quotaResumesAtDeadlineAndLeavesOtherRoutesAlone() {
        assertEquals(45001, TranslationQueue.waitForQuota(1, 45001, "en", "zh", false, false));
        assertEquals(0, TranslationQueue.waitForQuota(45001, 45001, "en", "zh", false, false));
        assertEquals(0, TranslationQueue.waitForQuota(1, 45001, "en", "zh", true, false));
        assertEquals(0, TranslationQueue.waitForQuota(1, 45001, "en", "zh", false, true));
        assertEquals(0, TranslationQueue.waitForQuota(1, 45001, "en", "es", false, false));
    }
}
