package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class ScrollMotionTest {
    private static final long MS = 1_000_000L;
    private final ScrollMotion motion = new ScrollMotion();
    private final ScrollMotion.Row a = new ScrollMotion.Row(), b = new ScrollMotion.Row(),
            c = new ScrollMotion.Row(), d = new ScrollMotion.Row();

    private void start(int drawMs) { motion.begin(drawMs * MS, 120); }
    private void add(ScrollMotion.Row row, int measured, int at) {
        motion.add(row, 1, measured, at * MS, true);
    }
    private int one(int now, int at, int y) {
        start(now);
        add(a, y, at);
        motion.finish();
        return a.shown();
    }
    private void pair(int now, int at, int y, int z) {
        start(now);
        add(a, y, at);
        add(b, z, at);
        motion.finish();
    }

    @Test public void finishesMeasuredStepBetweenSamplesWithoutPassingIt() {
        one(1000, 1000, 0);
        one(1008, 1000, 0);
        int stepped = one(1016, 1016, 28);
        assertTrue(stepped >= 20 && stepped < 28);
        assertEquals(28, one(1024, 1016, 28));
        assertEquals(28, one(1032, 1016, 28));
        assertEquals(28, one(1040, 1016, 28));
    }

    @Test public void smallSampleTwitchesDoNotHopTheOverlay() {
        int[] samples = {1928, 1931, 1926, 1932, 1934, 1929, 1933, 1930, 1930};
        for (int i = 0; i < samples.length; i++) {
            int at = 3000 + i * 14;
            assertTrue(Math.abs(one(at, at, samples[i]) - 1928) <= 2);
        }
    }

    @Test public void stopsOnStationaryReadingAndNeverCoastsThroughAnOutlier() {
        one(2000, 2000, 0);
        assertEquals(40, one(2020, 2020, 40));
        assertEquals(40, one(2036, 2036, 40));
        assertEquals(40, one(2100, 2036, 40));
        assertEquals(40, one(2108, 2100, 212));
        assertEquals(40, one(2116, 2100, 212));
    }

    @Test public void everyBlockMovesWhenOnlyOneSeesThePageMove() {
        pair(4000, 4000, 0, 800);
        for (int i = 1; i <= 16; i++) {
            start(4000 + i * 8);
            int sample = i / 2;
            add(a, sample * 32, 4000 + sample * 16);
            add(b, 800, 4000);
            motion.finish();
            assertEquals(800, b.shown() - a.shown());
            assertTrue(a.shown() <= sample * 32);
            assertTrue(a.shown() >= sample * 32 - ScrollMotion.MAX_REMAINDER);
        }
        pair(4136, 4136, 256, 1056);
        assertEquals(256, a.shown());
        assertEquals(1056, b.shown());
    }

    @Test public void badBridgeEndOrMiddleDoesNotBreakTheSpan() {
        for (int bad = 0; bad < 3; bad++) {
            motion.clear();
            for (int i = 0; i <= 1; i++) {
                int t = 100 + i * 16, y = 100 + i * 20;
                start(t);
                add(a, y + (bad == 0 ? 430 * i : 0), t);
                add(b, y + 150 + (bad == 1 ? -600 * i : 0), t);
                add(c, y + 300 + (bad == 2 ? 280 * i : 0), t);
                motion.finish();
                assertEquals(y, a.shown());
                assertEquals(y + 150, b.shown());
                assertEquals(y + 300, c.shown());
            }
        }
    }

    @Test public void repeatedSameFarPacketCannotRebindButIndependentConfirmationCan() {
        assertEquals(100, one(6000, 6000, 100));
        assertEquals(100, one(6016, 6016, 360));
        assertEquals(100, one(6024, 6016, 360));
        assertEquals(100, one(6032, 6008, 360));
        assertEquals(360, one(6040, 6040, 360));
    }

    @Test public void unverifiedJumpCannotWalkAcrossFrames() {
        for (int t = 6000; t <= 6096; t += 16) {
            start(t);
            motion.add(a, 1, t == 6000 ? 100 : 360, t * MS, false);
            motion.finish();
            assertEquals(100, a.shown());
        }
    }

    @Test public void displacedEdgeRecoversAndDoesNotPullTheOtherEndAlong() {
        pair(100, 100, 400, 2330);
        pair(116, 116, 400, 926);
        assertEquals(2330, b.shown());
        pair(132, 132, 400, 926);
        assertEquals(926, b.shown());
        assertEquals(400, a.shown());
    }

    @Test public void anOldAnchorIsNotDraggedByALaterMeasuringFrame() {
        start(5000);
        add(a, 0, 5000);
        add(b, 400, 1000);
        motion.finish();
        start(5016);
        add(a, 36, 5016);
        add(b, 400, 1000);
        motion.finish();
        assertEquals(400, b.shown());
    }

    @Test public void latePacketFromAnotherRowCannotReplayOrReverseTheLastStep() {
        pair(100, 100, 100, 400);
        start(116);
        add(a, 136, 116);
        add(b, 400, 100);
        motion.finish();
        assertEquals(436, b.shown());
        start(124);
        add(a, 136, 116);
        add(b, 400, 112);
        motion.finish();
        assertEquals(136, a.shown());
        assertEquals(436, b.shown());
    }

    @Test public void realStopAt614DoesNotKeepAnOldTranslationAt437() {
        // Positions from report 4, block 85. Q samples are sparse so this tests
        // the stop, not the timing of Android's accessibility or compositor.
        int[] positions = {743, 705, 672, 641, 614, 614, 614, 614, 614};
        for (int i = 0; i < positions.length; i++) {
            int t = 100 + i * 16;
            one(t, t, positions[i]);
            if (i == 4) assertTrue(a.shown() >= 614 && a.shown() <= 614 + ScrollMotion.MAX_REMAINDER);
            if (i >= 5) assertEquals(614, a.shown());
            one(t + 8, t, positions[i]);
            assertEquals(positions[i], a.shown());
        }
    }

    @Test public void twoVerifiedStopsRepairDifferentResidualsFromReportFour() {
        pair(100, 100, 1107, 1768);
        pair(108, 108, 1090, 1770);
        pair(116, 116, 1090, 1770);
        assertEquals(1090, a.shown());
        assertEquals(1770, b.shown());
    }

    @Test public void freshReverseCancelsUnfinishedForwardStep() {
        one(1000, 1000, 100);
        one(1008, 1000, 100);
        int partial = one(1016, 1016, 140);
        assertTrue(partial < 140 && partial >= 132);
        assertEquals(110, one(1024, 1024, 110));
        assertEquals(110, one(1032, 1024, 110));
        assertEquals(110, one(1064, 1024, 110));
    }

    @Test public void sameTimestampIsNeverAnotherVoteEvenWithDifferentCoordinates() {
        one(1000, 1000, 500);
        assertEquals(536, one(1016, 1016, 536));
        assertEquals(536, one(1024, 1016, 500));
        assertEquals(536, one(1032, 1012, 560));
    }

    @Test public void trueSlowOnePixelStepsAreNotSuppressed() {
        for (int i = 0; i <= 80; i++) {
            int y = one(100 + i * 8, 100 + i * 8, 500 - i);
            assertTrue(Math.abs(y - (500 - i)) <= 2);
        }
        assertEquals(420, a.shown());
    }

    @Test public void containersAndUngroupedNodesNeverBorrowMotion() {
        for (int i = 0; i <= 1; i++) {
            int t = 100 + i * 16;
            start(t);
            add(a, 200 + 60 * i, t);
            motion.add(b, 2, 200 - 30 * i, t * MS, true);
            motion.add(c, 0, 500 + 15 * i, t * MS, true);
            motion.add(d, 0, 500, 100 * MS, true);
            motion.finish();
        }
        assertEquals(260, a.shown());
        assertEquals(170, b.shown());
        assertEquals(515, c.shown());
        assertEquals(500, d.shown());
    }

    @Test public void leavingAndRejoiningUsesLivePositionOnce() {
        pair(100, 100, 400, 700);
        one(116, 116, 420);
        pair(132, 132, 440, 1200);
        assertEquals(440, a.shown());
        assertEquals(1200, b.shown());
        motion.clear();
        pair(140, 140, 1080, 1500);
        assertEquals(1080, a.shown());
        assertEquals(1500, b.shown());
    }

    @Test public void equalFactionsAndOppositeDirectionsAreNotMajorities() {
        assertEquals(ScrollFollow.NO_PAGE_STEP, ScrollFollow.consensusDelta(new int[]{0,0,200,200},4));
        assertEquals(ScrollFollow.NO_PAGE_STEP, ScrollFollow.consensusDelta(new int[]{-3,3},2));
        assertEquals(-240, ScrollFollow.consensusDelta(new int[]{-240,-240,500},3));
    }

    @Test public void sparseFlingCanRecoverBeforeTheParagraphStopsMoving() {
        // A single coordinate from rest is ambiguous. Two fresh, same-direction
        // positions from the sparse run (block 97) confirm the movement.
        one(1000, 1000, 1824);
        assertEquals(1824, one(1083, 1083, 1524));
        assertEquals(1290, one(1183, 1183, 1290));
        assertEquals(1191, one(1249, 1249, 1191));
        assertEquals(1160, one(1282, 1282, 1160));
    }

    @Test public void continuingFastFlingMaySpanSeveralFramesButCannotReverseOnOneWildSample() {
        pair(100, 100, 900, 1400);
        pair(116, 116, 840, 1340);
        start(176);
        add(a, 570, 176);
        add(b, 1340, 116);
        motion.finish();
        assertEquals(570, a.shown());
        assertEquals(1070, b.shown());
        start(236);
        add(a, 840, 236);
        add(b, 1340, 116);
        motion.finish();
        assertEquals(570, a.shown());
        assertEquals(1070, b.shown());
    }

    @Test public void aShortDeliberateDragIsNotLostWhenItStopsWithinSixPixels() {
        one(1000, 1000, 100);
        one(1016, 1016, 104);
        assertEquals(104, one(1032, 1032, 104));
    }

    @Test public void aStillAnchorAndAnIndependentlyMovingOneCannotDeadlockEachOther() {
        pair(100, 100, 500, 900);
        pair(116, 116, 500, 860);
        pair(132, 132, 500, 820);
        assertEquals(500, a.shown());
        assertEquals(820, b.shown());
    }

    @Test public void slowFirstDrawDoesNotSeverTheBindingDuringActiveMotion() {
        pair(100, 100, 330, 830);
        start(310);
        add(a, 318, 310);
        add(b, 830, 100);
        motion.finish();
        assertEquals(318, a.shown());
        assertEquals(818, b.shown());
        start(550);
        add(a, 318, 310);
        add(b, 830, 100);
        motion.finish();
        assertEquals(318, a.shown());
        assertEquals(818, b.shown());
    }

    @Test public void noAccumulatedDriftOverLongDragsAtDifferentRefreshRates() {
        for (int hz : new int[]{60, 90, 120, 144}) {
            for (int interval : new int[]{1, 2, 3, 4}) {
                motion.clear();
                long period = 1_000_000_000L / hz;
                int last = 2000;
                for (int tick = 0; tick <= 240; tick++) {
                    long time = 1000 * MS + tick * period;
                    int i = tick / interval;
                    int y = 2000 - i * 12;
                    long at = time - tick % interval * period;
                    motion.begin(time, hz);
                    motion.add(a, 10, y, at, true);
                    motion.add(b, 10, y + 445, at, true);
                    motion.finish();
                    assertTrue(a.shown() <= last);
                    assertTrue(a.shown() >= y && a.shown() <= y + ScrollMotion.MAX_REMAINDER);
                    assertEquals(445, b.shown() - a.shown());
                    last = a.shown();
                }
            }
        }
    }

    @Test public void staleNeighborReturningAtSameYMustNotUndoThePageStep() {
        pair(100, 100, 1695, 1711);
        start(108);
        add(a, 1670, 108);
        add(b, 1711, 100);
        motion.finish();
        assertEquals(1686, b.shown());
        start(116);
        add(a, 1670, 108);
        add(b, 1711, 116);
        motion.finish();
        assertEquals(1670, a.shown());
        assertEquals(1711, b.shown());
    }

    @Test public void isolatedRebindingCannotTeleportUnmeasuredNeighbor() {
        pair(100, 100, 100, 800);
        for (int t : new int[]{116, 132}) {
            start(t);
            add(a, 2028, t);
            add(b, 800, 100);
            motion.finish();
            assertEquals(800, b.shown());
        }
        assertEquals(2028, a.shown());
    }

    @Test public void lateBatchDoesNotAddAnotherFrameOfLag() {
        pair(100, 100, 1695, 1711);
        pair(108, 100, 1695, 1711);
        pair(116, 100, 1695, 1711);
        pair(125, 116, 1586, 1602);
        assertEquals(1586, a.shown());
        assertEquals(1602, b.shown());
    }
}
