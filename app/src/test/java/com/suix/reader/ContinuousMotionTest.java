package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class ContinuousMotionTest {
    static final int W = ContinuousMotion.WIDTH, H = ContinuousMotion.HEIGHT;
    static byte[] image(int variant) {
        byte[] a = new byte[W*H];
        java.util.Random r = new java.util.Random(variant);
        for (int y=0;y<H;y++) for(int x=0;x<W;x++)
            a[y*W+x] = (byte) ((y/6%2 == 0 && r.nextInt(3) == 0) ? 45 : 245);
        return a;
    }

    static byte[] move(byte[] source, int dy) {
        byte[] next = new byte[W*H];
        java.util.Arrays.fill(next,(byte)245);
        for (int y=0;y<H;y++) if(y+dy>=0 && y+dy<H)
            System.arraycopy(source,y*W,next,(y+dy)*W,W);
        return next;
    }

    @Test public void measuresBothDirectionsAndStop() {
        byte[] a = image(41), up = move(a,-9), down = move(up,5);
        assertEquals(-9, ContinuousMotion.measure(a,up).rows());
        assertEquals(5, ContinuousMotion.measure(up,down).rows());
        assertEquals(0, ContinuousMotion.measure(down,down).rows());
    }

    @Test public void rejectsBlankUnrelatedAndRepeatedRows() {
        assertNull(ContinuousMotion.measure(new byte[W*H],new byte[W*H]));
        assertNull(ContinuousMotion.measure(image(41),image(80)));
        byte[] repeat = image(72);
        for (int y=12;y<H;y++) System.arraycopy(repeat,(y%12)*W,repeat,y*W,W);
        assertNull(ContinuousMotion.measure(repeat,move(repeat,6)));
        assertTrue(ContinuousMotion.sameSource(image(41),image(41),3,20,55,140));
        assertFalse(ContinuousMotion.sameSource(image(41),image(80),3,20,55,140));
    }

    @Test public void normalizesKnownClockDomainsAndDropsStaleImages() {
        long m = 1_000_000L;
        assertEquals(1990*m, VisualTrail.captureTime(1990*m, 2000*m, 1000*m));
        assertEquals(1988*m, VisualTrail.captureTime(988*m, 2000*m, 1000*m));
        assertEquals(0, VisualTrail.captureTime(890*m, 2000*m, 1000*m));
    }

    @Test public void trajectoryInterpolatesOnlyBetweenRecentCapturedFrames() {
        VisualTrail t = new VisualTrail();
        long ms = 1_000_000L, s = 1000*ms;
        t.add(s,s+30*ms,-42); t.add(s+30*ms,s+60*ms,25);
        assertEquals(-17,t.displacement(s,s+62*ms));
        assertEquals(4,t.displacement(s+15*ms,s+62*ms));
        assertEquals(25,t.displacement(s+30*ms,s+62*ms));
        assertEquals(0,t.displacement(s-1,s+62*ms));
        assertEquals(0,t.displacement(s+30*ms,s+116*ms));
        t.add(s+70*ms,s+95*ms,14);
        assertEquals(0,t.displacement(s+60*ms,s+96*ms));
    }

    @Test public void matchesScrollingSourceInBothDirectionsWithoutMovingTheOverlay() {
        byte[] ref = image(41);
        for (int dy : new int[]{-9, 7}) {
            byte[] next = move(ref, dy);
            assertFalse(ContinuousMotion.sameSource(ref,next));
            assertTrue(ContinuousMotion.shiftedSource(ref,next,6,50,58,102));
        }
    }

    @Test public void broadMatchCannotOverrideDifferentParagraphOrClippedReference() {
        byte[] ref = image(41), next = move(ref, 8);
        assertFalse(ContinuousMotion.shiftedSource(ref,next,4,125,50,H));
        System.arraycopy(image(33), 64*W, next, 64*W, 24*W);
        assertFalse(ContinuousMotion.shiftedSource(ref,next,5,56,59,80));
        assertFalse(ContinuousMotion.shiftedSource(ref,image(108),5,56,59,80));
    }

    @Test public void newerNodeBridgesOldLayoutWithoutDoubleApplyingMotion() {
        VisualTrail trail = new VisualTrail();
        long m = VisualTrail.MS;
        trail.add(100*m,132*m,-64);
        FinalPlacement.Evidence e = new FinalPlacement.Evidence();
        e.observe(FinalPlacement.TOP,12,310,116*m);
        assertEquals(-42,e.fromWitness(12,320,420,80*m,140*m,trail));
        assertEquals(-32,e.fromWitness(12,310,410,96*m,140*m,trail));
        assertEquals(VisualTrail.UNTRACKED,e.fromWitness(12,310,410,120*m,140*m,trail));
        assertEquals(VisualTrail.UNTRACKED,e.fromWitness(12,310,410,80*m,160*m,trail));
    }

    @Test public void missingContradictoryOrHeldWitnessCannotMovePage() {
        VisualTrail trail = new VisualTrail();
        long m = VisualTrail.MS;
        trail.add(100*m,132*m,32);
        FinalPlacement.Evidence e = new FinalPlacement.Evidence();
        assertEquals(VisualTrail.UNTRACKED,e.fromWitness(12,320,420,80*m,140*m,trail));
        e.observe(FinalPlacement.BOTTOM,12,390,116*m);
        assertEquals(VisualTrail.UNTRACKED,e.fromWitness(12,320,420,80*m,140*m,trail));
        assertEquals(FinalPlacement.FAR,e.check(12,570,670,136*m));
        assertEquals(VisualTrail.UNTRACKED,e.fromWitness(12,290,390,80*m,140*m,trail));
    }
}
