package com.qingyi.translator;

import com.qingyi.translator.capture.SentinelConsensus;
import com.qingyi.translator.capture.SentinelConsensus.Decision;
import com.qingyi.translator.capture.SentinelConsensus.Phase;
import com.qingyi.translator.capture.SentinelConsensus.Reading;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SentinelConsensusTest {
    @Test
    public void sentinelsWithinEightPixelsMovePhaseTogether() {
        Phase phase = SentinelConsensus.initial(3);
        Decision decision = SentinelConsensus.evaluate(phase, Arrays.asList(
                reading(3, "a", 400, 200),
                reading(3, "b", 700, 492)
        ), 10L);
        assertTrue(decision.phaseChanged());
        assertEquals(200f, decision.scrollY(), 0f);
        assertEquals(0, decision.splitRejected());
        assertEquals(0, decision.staleRejected());
    }

    @Test
    public void disagreementAboveEightPixelsDoesNotChangePhase() {
        Phase held = new Phase(3, 80f, 5L);
        Decision decision = SentinelConsensus.evaluate(held, Arrays.asList(
                reading(3, "a", 400, 320),
                reading(3, "b", 700, 560)
        ), 9L);
        assertFalse(decision.phaseChanged());
        assertEquals(80f, decision.scrollY(), 0f);
        assertEquals(1, decision.splitRejected());
        assertEquals(0, decision.staleRejected());
        assertTrue(decision.consumed());
        assertEquals(60, Math.abs(SentinelConsensus.impliedScroll(400, 320) - SentinelConsensus.impliedScroll(700, 560)));
    }

    @Test
    public void eightPixelSpreadIsStillAgreement() {
        Phase phase = SentinelConsensus.initial(1);
        Decision edge = SentinelConsensus.evaluate(phase, Arrays.asList(
                reading(1, "a", 100, 0),
                reading(1, "b", 208, 100)
        ), 1L);
        assertEquals(0, edge.splitRejected());
        assertTrue(edge.phaseChanged());
        assertTrue(SentinelConsensus.agrees(100, 108));
        Decision over = SentinelConsensus.evaluate(phase, Arrays.asList(
                reading(1, "a", 100, 0),
                reading(1, "b", 209, 100)
        ), 1L);
        assertEquals(1, over.splitRejected());
        assertFalse(over.phaseChanged());
        assertEquals(0f, over.scrollY(), 0f);
    }

    @Test
    public void olderSampleIsStaleAndCannotPullPhaseBackward() {
        Phase held = new Phase(2, 140f, 30L);
        Decision stale = SentinelConsensus.evaluate(held, Arrays.asList(
                reading(2, "a", 400, 400, 12L)
        ), 12L);
        assertFalse(stale.phaseChanged());
        assertEquals(140f, stale.scrollY(), 0f);
        assertEquals(1, stale.staleRejected());
        assertEquals(0, stale.splitRejected());
        assertFalse(stale.consumed());
    }

    @Test
    public void readingOlderThanAcceptedPhaseIsDroppedBeforeVote() {
        Phase held = new Phase(2, 40f, 20L);
        Decision decision = SentinelConsensus.evaluate(held, Arrays.asList(
                reading(2, "old", 500, 200, 10L),
                reading(2, "new", 500, 450, 21L)
        ), 21L);
        assertEquals(1, decision.staleRejected());
        assertEquals(0, decision.splitRejected());
        assertEquals(50f, decision.scrollY(), 0f);
    }

    @Test
    public void clippedBoundsDoNotVoteAndDoNotRebakePhase() {
        Phase held = new Phase(4, 20f, 1L);
        Decision decision = SentinelConsensus.evaluate(held, Arrays.asList(
                reading(4, "cut", 300, 120, true, false, 2L),
                reading(4, "full", 500, 300, false, false, 2L)
        ), 2L);
        assertEquals(1, decision.clippedIgnored());
        assertEquals(0, decision.splitRejected());
        assertEquals(200f, decision.scrollY(), 0f);
    }

    @Test
    public void chromeDoesNotRideTheContentPhase() {
        Phase held = SentinelConsensus.initial(5);
        Decision decision = SentinelConsensus.evaluate(held, Arrays.asList(
                reading(5, "bar", 40, 40, false, true, 3L),
                reading(5, "body", 800, 600, false, false, 3L)
        ), 3L);
        assertEquals(200f, decision.scrollY(), 0f);
        assertEquals(0, decision.splitRejected());
    }

    @Test
    public void inPageBaselineIsNotPulledByALaterSplit() {
        Phase page = SentinelConsensus.initial(7);
        Decision welded = SentinelConsensus.evaluate(page, Arrays.asList(
                reading(7, "page", 900, 700)
        ), 4L);
        assertEquals(200f, welded.scrollY(), 0f);
        Phase held = new Phase(7, welded.scrollY(), 4L);
        Decision split = SentinelConsensus.evaluate(held, Arrays.asList(
                reading(7, "page", 900, 700),
                reading(7, "lag", 900, 640)
        ), 8L);
        assertEquals(1, split.splitRejected());
        assertFalse(split.phaseChanged());
        assertEquals(200f, split.scrollY(), 0f);
    }

    @Test
    public void splitDoesNotLockOutALaterAgreeingSample() {
        Phase held = new Phase(8, 10f, 1L);
        Decision split = SentinelConsensus.evaluate(held, Arrays.asList(
                reading(8, "a", 100, 90),
                reading(8, "b", 100, 40)
        ), 2L);
        assertEquals(1, split.splitRejected());
        Decision next = SentinelConsensus.evaluate(new Phase(8, split.scrollY(), 2L), Arrays.asList(
                reading(8, "a", 100, 40),
                reading(8, "b", 100, 36)
        ), 3L);
        assertEquals(0, next.splitRejected());
        assertEquals(60f, next.scrollY(), 0f);
    }

    @Test
    public void containersDoNotShareAPhase() {
        List<Decision> decisions = SentinelConsensus.evaluateAll(
                Arrays.asList(new Phase(1, 15f, 1L), SentinelConsensus.initial(2)),
                Arrays.asList(
                        reading(1, "a", 200, 180),
                        reading(1, "b", 200, 100),
                        reading(2, "c", 500, 450)
                ),
                6L);
        Decision first = decisions.get(0);
        Decision second = decisions.get(1);
        assertEquals(1, first.splitRejected());
        assertEquals(15f, first.scrollY(), 0f);
        assertEquals(0, second.splitRejected());
        assertEquals(50f, second.scrollY(), 0f);
    }

    private static Reading reading(int containerId, String key, int docTop, int screenTop) {
        return reading(containerId, key, docTop, screenTop, false, false, 100L);
    }

    private static Reading reading(int containerId, String key, int docTop, int screenTop, long sampledAtNanos) {
        return reading(containerId, key, docTop, screenTop, false, false, sampledAtNanos);
    }

    private static Reading reading(int containerId, String key, int docTop, int screenTop,
            boolean clipped, boolean chrome, long sampledAtNanos) {
        return new Reading(containerId, key, docTop, screenTop, true, clipped, chrome, sampledAtNanos);
    }
}
