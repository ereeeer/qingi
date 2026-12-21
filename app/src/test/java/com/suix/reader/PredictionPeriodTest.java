package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class PredictionPeriodTest {
    private float lead(int hz, int gapMs) {
        ScrollMotion motion = new ScrollMotion();
        ScrollMotion.Row row = new ScrollMotion.Row();
        long t = 1_000_000_000L;
        motion.begin(t, 120);
        motion.add(row, 1, 500, t, true);
        motion.finish();
        t += gapMs * 1_000_000L;
        motion.begin(t, hz);
        motion.add(row, 1, 520, t, true);
        motion.finish();
        return motion.lastPredDeltaY();
    }

    @Test public void delayedDrawStillUsesCurrentDisplayPeriod() {
        float fast = lead(120, 20);
        assertTrue(fast > 0);
        assertEquals(fast * 2, lead(60, 20), 0.01f);
        assertEquals(fast * 4 / 3, lead(90, 20), 0.01f);
        assertEquals(lead(60, 20), lead(0, 20), 0.01f);
    }

    @Test public void missedDrawDoesNotAmplifyLeadForSameOpeningStep() {
        // The first measured step has no velocity history and uses the same
        // initial speed estimate for the same 20 px displacement.
        assertEquals(lead(120, 8), lead(120, 24), 0.01f);
    }

    @Test public void missedDrawAfterClockStartsDoesNotDoubleTheNextLead() {
        float steady = leadAfterClock(8, 10);
        float missed = leadAfterClock(16, 20);
        assertTrue(Math.abs(steady) > 1f);
        assertEquals(steady, missed, 1.5f);
        assertTrue(Math.abs(missed) < Math.abs(steady) * 1.5f);
    }

    private float leadAfterClock(int gapMs, int stepPx) {
        ScrollMotion motion = new ScrollMotion();
        ScrollMotion.Row row = new ScrollMotion.Row();
        long t = 2_000_000_000L;
        motion.begin(t, 120);
        motion.add(row, 1, 500, t, true);
        motion.finish();
        t += 8_000_000L;
        motion.begin(t, 120);
        motion.add(row, 1, 510, t, true);
        motion.finish();
        t += gapMs * 1_000_000L;
        motion.begin(t, 120);
        motion.add(row, 1, 510 + stepPx, t, true);
        motion.finish();
        return motion.lastPredDeltaY();
    }
}
