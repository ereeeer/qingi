package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class OriginalTrackTest {
    static final long MS = 1000000L;
    private final ScrollMotion motion = new ScrollMotion();
    private final ScrollMotion.Row a = new ScrollMotion.Row(), b = new ScrollMotion.Row();
    private void frame(int t, int layoutAt, int y) {
        motion.begin(t*MS,120);
        motion.add(a, 8, y, layoutAt*MS,false);
        motion.add(b, 8, y+445, layoutAt*MS,false);
        motion.finish();
        assertEquals(445,b.shown()-a.shown());
    }
    @Test public void frozenLayoutContinuesOnOriginalReadingsAndStops() {
        frame(100,100,1724);
        int[] samples={1649,1613,1578,1544,1511,1479,1479};
        for (int i=0; i<samples.length; i++) {
            int t=116+i*16;
            a.original(samples[i],(t-4)*MS);
            frame(t,100,1724);
            assertEquals(i==0?1724:samples[i], a.shown());
            frame(t+8,100,1724);
            assertEquals(i==0?1724:samples[i], a.shown());
        }
        frame(250,100,1724);
        assertEquals(1479,a.shown());
    }
    @Test public void staleLayoutCannotUndoRecoveryButActualReverseCan() {
        frame(100,100,1724);
        a.original(1649,110*MS); a.original(1613,126*MS);
        frame(130,100,1724);
        assertEquals(1613,a.shown());
        frame(138,135,1724);
        assertEquals(1613,a.shown());
        a.original(1640,143*MS);
        frame(146,135,1724);
        assertEquals(1640,a.shown());
    }
    @Test public void isolatedStaleClippedOrOpposingSamplesDoNotDrivePage() {
        frame(100,100,1724);
        a.original(1700,108*MS); a.original(1589,109*MS);
        frame(114,100,1724);
        assertEquals(1724,a.shown());
        a.breakLink();
        a.original(1620,120*MS);
        frame(125,100,1724);
        assertEquals(1724,a.shown());
        a.original(1600,136*MS);
        b.original(2190,120*MS); b.original(2210,136*MS);
        frame(140,100,1724);
        assertEquals(1724,a.shown());
        a.original(1580,152*MS);
        frame(199,100,1724);
        assertEquals(1724,a.shown());
    }
    @Test public void liveLayoutIsNeverAppliedTwice() {
        frame(100,100,1724);
        a.original(1710,108*MS); a.original(1680,120*MS);
        frame(124,120,1680);
        assertEquals(1680,a.shown());
        assertEquals(0,motion.recoveredPages());
    }

    @Test public void slowDragNeedsTwoConsistentStepsBeforeMovingBothRows() {
        frame(100,100,1309);
        a.original(1309,101*MS);
        a.original(1307,109*MS);
        frame(110,100,1309);
        assertEquals(1309,a.shown());
        a.original(1305,117*MS);
        frame(118,100,1309);
        assertEquals(1305,a.shown());
        assertTrue(b.recovered());
        frame(126,100,1309);
        assertFalse(b.recovered());
        assertEquals(1305,a.shown());
    }

    @Test public void alternatingSamplesDoNotQualifyAsSlowDrag() {
        frame(100,100,1309);
        int i=0;
        for (int y:new int[]{1309,1305,1312,1304,1309}) {
            int t=108+8*i++;
            a.original(y,t*MS);
            frame(t,100,1309);
            assertEquals(1309,a.shown());
        }
    }

    @Test public void slowRefreshMayMeasureMotionInsideTheCallWithoutReplayingIt() {
        frame(100,100,1309);
        a.original(1309,110*MS,111*MS);
        a.original(1250,117*MS,127*MS);
        frame(128,100,1309);
        assertEquals(1250,a.shown());
        a.original(1309,116*MS,130*MS);
        frame(136,100,1309);
        assertEquals(1250,a.shown());
    }

    @Test public void freshOriginalCanFinishAnOlderPartialBatch() {
        frame(100,100,1309);
        a.original(1309,101*MS);
        a.original(1250,117*MS);
        frame(128,117,1250);
        a.original(1187,134*MS,145*MS);
        frame(146,126,1220);
        assertEquals(1187,a.shown());
        a.original(1129,150*MS,161*MS);
        frame(162,134,1187);
        assertEquals(1129,a.shown());
    }

    @Test public void sparseFlingUsesTheNewerOfTwoDifferentNodesOnce() {
        frame(100,100,328);
        a.original(1553,110*MS);
        frame(120,100,328);
        assertEquals(328,a.shown());
        b.original(773+1608,143*MS);
        frame(153,100,328);
        assertEquals(1936,a.shown());
        assertEquals(1,motion.flingPages());
        frame(161,100,328);
        assertEquals(1936,a.shown());
        assertEquals(0,motion.flingPages());
        a.original(328+2035,210*MS);
        frame(220,100,328);
        assertEquals(2363,a.shown());
        b.original(773+1608,230*MS);
        frame(235,100,328);
        assertEquals(2363,a.shown());
    }

    @Test public void fastUpwardMovementCanAlsoBeCorroborated() {
        frame(100,100,2000);
        b.original(2100,112*MS);
        frame(119,100,2000);
        a.original(1350,145*MS);
        frame(154,100,2000);
        assertEquals(1350,a.shown());
    }

    @Test public void disagreementImpossibleSpeedAndExpiredReadCannotMovePage() {
        for (int[] sample : new int[][]{{-360,143},{900,114},{360,200},{190,143}}) {
            motion.clear();
            frame(100,100,700);
            a.original(1000,110*MS);
            frame(111,100,700);
            b.original(1145+sample[0],sample[1]*MS);
            frame(sample[1]+2,100,700);
            assertEquals(700,a.shown());
        }
    }

    @Test public void twoReadingsOfOneDisplacedNodeCannotPullNeighbors() {
        frame(100,100,700);
        a.original(1200,110*MS);
        frame(112,100,700);
        a.original(1510,143*MS);
        frame(148,100,700);
        assertEquals(700,a.shown());
    }

    private final ScrollMotion.Row c = new ScrollMotion.Row();
    private void trio(int now, int layoutAt, int top) {
        motion.begin(now*MS,120);
        motion.add(a, 8, top, layoutAt*MS,false);
        motion.add(b, 8, top+323, layoutAt*MS,false);
        motion.add(c, 8, top+765, layoutAt*MS,false);
        motion.finish();
    }

    private void pairedScroll() {
        trio(100,100,1045);
        a.original(716,121*MS);
        b.original(1039,128*MS);
        trio(136,128,716);
        assertEquals(716,a.shown());
    }

    @Test public void differentRowsTakeTurnsAsFlingSlows() {
        pairedScroll();
        c.original(1377,155*MS);
        trio(164,128,716);
        assertEquals(1,motion.relayPages());
        assertEquals(612,a.shown());
        a.original(521,188*MS);
        trio(198,128,716);
        assertEquals(1,motion.relayPages());
        a.original(446,222*MS);
        trio(231,128,716);
        assertEquals(446,a.shown());
        assertEquals(769,b.shown());
        assertEquals(1211,c.shown());
        trio(239,128,716);
        assertEquals(0,motion.relayPages());
        assertEquals(446,a.shown());
    }

    @Test public void conflictingFreshPeerCancelsRelay() {
        pairedScroll();
        c.original(1377,155*MS);
        b.original(1039,158*MS);
        trio(164,128,716);
        assertEquals(0,motion.relayPages());
        assertEquals(716,a.shown());
    }

    @Test public void idleGapOrReversalDoesNotBorrowEarlierDirection() {
        pairedScroll();
        c.original(1541,155*MS);
        trio(164,128,716);
        assertEquals(0,motion.relayPages());
        assertEquals(716,a.shown());
        motion.clear();
        pairedScroll();
        c.original(1377,225*MS);
        trio(234,128,716);
        assertEquals(0,motion.relayPages());
        assertEquals(716,a.shown());
    }

    @Test public void staggeredReadsBelowFlingThresholdPreserveTheOriginalSpacing() {
        trio(100,100,324);
        a.original(458,110*MS);
        trio(120,100,324);
        assertEquals(324,a.shown());
        c.original(324+765+150,143*MS);
        trio(153,100,324);
        assertEquals(1,motion.staggeredPages());
        assertEquals(474,a.shown());
        assertEquals(323,b.contentY()-a.contentY());
        assertEquals(323,b.shown()-a.shown());
        assertEquals(a.shown(),a.originY()+a.contentY());
        trio(162,100,324);
        assertEquals(474,a.shown());
    }

    @Test public void staggeredPairMayCrossTheSingleStepLimit() {
        trio(100,100,458);
        c.original(458+765+150,110*MS);
        trio(121,100,458);
        a.original(725,168*MS);
        trio(171,100,458);
        assertEquals(725,a.shown());
        assertEquals(1048,b.shown());
    }

    @Test public void staleOrContradictoryMediumGapsCannotStartRelay() {
        for (int[] sample : new int[][]{{-100,143},{60,143},{150,180},{150,115}}) {
            motion.clear();
            trio(100,100,458);
            a.original(558,110*MS);
            trio(112,100,458);
            b.original(781+sample[0],sample[1]*MS);
            trio(sample[1]+3,100,458);
            assertEquals(458,a.shown());
            assertEquals(0,motion.staggeredPages());
        }
    }
}
