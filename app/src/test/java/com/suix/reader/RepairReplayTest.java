package com.suix.reader;
import org.junit.Test;
import static org.junit.Assert.*;
public class RepairReplayTest {
    private static final long MS = 1_000_000L;

    @Test public void logBlock110KeepsACheckedLocalRepairAfterTheFastSampleExpires() {
        replay(124_864, 124_890, 1741, 2134);
    }

    @Test public void logBlock112KeepsACheckedLocalRepairWithoutMovingItsNeighbor() {
        replay(125_312, 125_337, 2081, 2368);
    }

    // Coordinates and spacing between the observed draw and reversion come
    // from the two log stretches. The earlier sample arrival and the absence
    // of an intervening valid reading are modeled, not logged IPC inputs.
    private static void replay(long repairedDraw, long revertedDraw, int oldY, int correctedY) {
        int neighborY = 830;
        int group = 7;
        long baseline = (repairedDraw-20)*MS;
        long direct = (revertedDraw-37)*MS;
        ScrollMotion motion = new ScrollMotion();
        ScrollMotion.Row row = new ScrollMotion.Row(), neighbor = new ScrollMotion.Row();

        motion.begin(baseline, 120);
        motion.add(row, group, oldY, baseline, true);
        motion.add(neighbor, group, neighborY, baseline, true);
        motion.finish();

        motion.begin(repairedDraw*MS, 120);
        motion.add(row, group, correctedY, direct, true);
        motion.add(neighbor, group, neighborY, direct, true);
        motion.finish();
        assertEquals(oldY, row.shown());
        assertTrue(row.useFinalDirect(correctedY, direct, repairedDraw*MS));
        assertEquals(neighborY, neighbor.shown());

        motion.begin(revertedDraw*MS, 120);
        motion.add(row, group, oldY, baseline, false);
        motion.add(neighbor, group, neighborY, direct, true);
        motion.finish();
        assertEquals("an expired fast sample must not reintroduce old coordinates", correctedY, row.shown());
        assertEquals(neighborY, neighbor.shown());

        // A genuine subsequent page step still moves both paragraphs, and
        // the old local witness cannot override the newer page position.
        long next = (revertedDraw + 50)*MS;
        motion.begin(next, 120);
        motion.add(row, group, oldY, baseline, false);
        motion.add(neighbor, group, neighborY+42, next, true);
        motion.finish();
        assertEquals(42, neighbor.shown()-neighborY);
        assertEquals(correctedY+42, row.shown());
        assertFalse(row.useFinalDirect(oldY, direct, next));
    }
}
