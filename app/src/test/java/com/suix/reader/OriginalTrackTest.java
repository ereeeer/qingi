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
}
