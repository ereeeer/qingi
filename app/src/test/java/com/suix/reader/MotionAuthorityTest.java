package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public final class MotionAuthorityTest {
    private static final long MS = 1_000_000L;

    private int direct(boolean moving, long measured, long placed, int proposed, int current) {
        DirectPlacement.Source source = new DirectPlacement.Source(102, proposed, 1346, proposed + 238,
                FinalPlacement.TOP, measured * MS);
        return source.correction(102, current, 1346, current + 238, placed * MS, 1016 * MS, moving);
    }

    private static int settle(int currentY, long exact, long committed, int settleFrom, long started,
                              int visualFrom, int visualTarget, long captured, long now) {
        return FinalPlacement.chooseSettle(currentY, exact * MS, committed * MS, settleFrom, started * MS,
                visualFrom, visualTarget, captured * MS, now * MS);
    }

    @Test public void oldDirectReadCannotMoveAStationaryNewerRowButCanCorrectMovingProjection() throws Exception {
        assertEquals(DirectPlacement.NO_SHIFT, direct(false,1000,1008,1445,1473));
        assertEquals(-28, direct(true,1000,1008,1445,1473));
        assertEquals(DirectPlacement.NO_SHIFT, DirectPlacement.rigidCorrection(true, -28));
        assertEquals(0, DirectPlacement.rigidCorrection(true, 0));
        assertEquals(-28, DirectPlacement.rigidCorrection(false, -28));
        assertEquals(-28, direct(false,1008,1000,1445,1473));
    }
    @Test public void noEasingMovesAnAlreadyVerifiedFinalPosition() throws Exception {
        assertEquals(0, settle(1423,150696,150696,1473,150690,1465,1450,150692,150702));
    }
    @Test public void outdatedVisualTransitionCannotReplaceLaterGeometry() throws Exception {
        assertEquals(0, settle(1423,0,150696,1423,150696,1465,1450,150692,150702));
    }
    @Test public void genuineFreshVisualOfferStillHasOneShortEase() throws Exception {
        int adjusted = settle(1423,0,150696,1430,150701,1450,1423,150701,150710);
        assertTrue(adjusted >= 18 && adjusted <= 27);
    }

    private static class Pair {
        final ScrollMotion motion = new ScrollMotion();
        final ScrollMotion.Row a = new ScrollMotion.Row(), b = new ScrollMotion.Row();
        void frame(int now, int atA, int ay, boolean exactA, int atB, int by, boolean exactB) {
            motion.begin(now*MS,120);
            motion.add(a,48911,ay,atA*MS,exactA);
            motion.add(b,48911,by,atB*MS,exactB);
            motion.finish();
        }
        void moved() {
            frame(100,100,800,true,100,1100,true);
            frame(108,108,718,true,108,1018,true);
        }
    }
    @Test public void soleUnverifiedOppositeJumpDoesNotPullTheWholePage() {
        Pair p=new Pair();p.moved();
        p.frame(116,116,768,false,108,1018,false);
        assertEquals(718,p.a.shown());
        assertEquals(1018,p.b.shown());
        p.frame(124,116,768,false,108,1018,false);
        assertEquals(1018,p.b.shown());
        p.frame(132,132,770,true,108,1018,false);
        assertEquals(770,p.a.shown());
        assertEquals(1070,p.b.shown());
    }
    @Test public void twoIndependentRowsCanConfirmRealReverseWithoutWait() {
        Pair p=new Pair();p.moved();
        p.frame(116,116,768,false,116,1068,false);
        assertEquals(768,p.a.shown());
        assertEquals(1068,p.b.shown());
    }
    @Test public void smallReversalsAreNotHeldByNewSharedRule() {
        Pair p=new Pair();p.moved();
        p.frame(116,116,728,false,108,1018,false);
        assertEquals(728,p.a.shown());
        assertEquals(1028,p.b.shown());
    }
    @Test public void oneOffReversalDropsNoVerifiedMovesAcrossDifferentCadences() {
        final java.util.SplittableRandom rng = new java.util.SplittableRandom(213824);
        for (int i = 0; i < 900; i++) {
            int initial = rng.nextInt(200, 3500), spacing = rng.nextInt(120, 900);
            int hz = new int[]{60,90,120}[i%3];
            int tick = (int)Math.ceil(1000.0/hz);
            int forward = (i%2==0 ? -1 : 1) * rng.nextInt(45, 115);
            int reverse = -(Integer.signum(forward)) * rng.nextInt(25, 100);
            ScrollMotion m = new ScrollMotion();
            ScrollMotion.Row a = new ScrollMotion.Row(), b = new ScrollMotion.Row();
            m.begin(1000*MS,hz);
            m.add(a,1,initial,1000*MS,true); m.add(b,1,initial+spacing,1000*MS,true); m.finish();
            m.begin((1000+tick)*MS,hz);
            m.add(a,1,initial+forward,(1000+tick)*MS,true);
            m.add(b,1,initial+spacing+forward,(1000+tick)*MS,true); m.finish();
            m.begin((1000+2*tick)*MS,hz);
            m.add(a,1,initial+forward+reverse,(1000+2*tick)*MS,false);
            m.add(b,1,initial+spacing+forward,(1000+tick)*MS,false); m.finish();
            assertEquals(1,m.unverifiedReversals()); assertEquals(initial+forward,a.shown());
            assertEquals(spacing,b.shown()-a.shown());
            m.begin((1000+3*tick)*MS,hz);
            m.add(a,1,initial+forward+reverse,(1000+3*tick)*MS,true);
            m.add(b,1,initial+spacing+forward,(1000+tick)*MS,false); m.finish();
            assertEquals(initial+forward+reverse,a.shown()); assertEquals(spacing,b.shown()-a.shown());
        }
    }

}
