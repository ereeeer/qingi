package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class ProbeStopTest {
    // The service alternates a single witness with a batch of direct reads.
    // Model the five fully tracked rows at the stop, including a legal 5 px latch residual.
    private static final int[] TOP = {995, 1318, 1641, 2202, 2406};
    private static final long MS = 1_000_000L;

    @Test public void stationaryWitnessCannotMoveThePageBetweenBatches() {
        ScrollMath.Shift group = new ScrollMath.Shift(0, 952);
        ScrollMath.Paragraph witness = ScrollMath.Paragraph.bind(102, 1313, group);
        ScrollMotion motion = new ScrollMotion();
        ScrollMotion.Row[] rows = new ScrollMotion.Row[TOP.length];
        int peak = 0, drift = 0;
        long baseline = 0;
        for (int t = 0; t <= 20; t++) {
            boolean batch = t % 2 == 0;
            long now = (1000 + 8 * t) * MS;
            witness = ScrollMath.latch(witness, 102, 1318, 1556, 0, 3168, group);
            int step = batch ? 0 : ScrollFollow.containerDx(group.y(),
                    witness.probeOrigin(group,102,1318,102,1318).y());
            motion.begin(now,120);
            for (int i=0; i<rows.length; i++) {
                if (t == 0) rows[i] = new ScrollMotion.Row();
                if (batch || i == 1) rows[i].original(TOP[i], now);
                motion.add(rows[i], 42, TOP[i] + step, now, batch);
            }
            motion.finish();
            if (t == 0) baseline = rows[0].originY();
            drift = Math.max(drift, (int)Math.abs(rows[0].originY() - baseline));
            for (int i=0; i<rows.length; i++) {
                peak = Math.max(peak, Math.abs(rows[i].shown() - TOP[i]));
                assertEquals(TOP[i]-TOP[0], rows[i].shown()-rows[0].shown());
            }
        }
        assertEquals("max page origin drift = " + drift, 0, peak);
        assertEquals(0, drift);
    }

    @Test public void realMotionSurvivesEveryAllowedBindingResidual() {
        for (int residual=-6; residual<=6; residual++) {
            ScrollMath.Shift group = new ScrollMath.Shift(0,100);
            ScrollMath.Paragraph p = ScrollMath.Paragraph.bind(102,1318-residual,group);
            int placed = 1318;
            for (int step : new int[]{1,1,-1,-2,0,5,-5,45,-65,0,0}) {
                ScrollMath.Shift next = p.probeOrigin(group,102,placed,102,placed+step);
                assertEquals(step, ScrollFollow.containerDx(group.y(),next.y()));
                placed += step;
                group = next;
            }
        }
    }

    @Test public void neitherCoordinateSystemCanBypassTheJumpGuard() {
        ScrollMath.Shift group = ScrollMath.Shift.ZERO;
        ScrollMath.Paragraph p = ScrollMath.Paragraph.bind(102, 1000, group);
        assertNull(p.probeOrigin(group,102,1005,102,1123));
        assertNull(p.probeOrigin(group,102,995,102,1116));
        assertNull(p.probeOrigin(group,102,1020,102,1021));
    }
}
