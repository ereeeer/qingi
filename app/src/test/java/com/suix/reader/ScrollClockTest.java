package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class ScrollClockTest {
    @Test public void longUptimeKeepsHighRefreshVelocityStable() {
        ScrollPrediction fresh = new ScrollPrediction();
        ScrollPrediction aged = new ScrollPrediction();
        for (int i = 0; i < 120; i++) {
            double t = 1.0 + i / 120.0;
            fresh.onScrollSample(t, 4f, 1f / 120);
            aged.onScrollSample(1_048_576.0 + t, 4f, 1f / 120);
            assertEquals(fresh.smoothV(), aged.smoothV(), 0.01f);
            assertEquals(fresh.lastPredDeltaY(), aged.lastPredDeltaY(), 0.01f);
        }
    }

    @Test public void redrawBetweenSamplesMustNotInflateMeasuredVelocity() {
        ScrollPrediction baseline = new ScrollPrediction();
        ScrollPrediction redrawn = new ScrollPrediction();
        for (int i = 0; i < 30; i++) {
            double t = 1.0 + i / 60.0;
            baseline.onScrollSample(t, 6f, 1f / 120);
            redrawn.onScrollSample(t, 6f, 1f / 120);
            assertEquals(baseline.smoothV(), redrawn.smoothV(), 0.01f);
            assertEquals(baseline.lastPredDeltaY(), redrawn.lastPredDeltaY(), 0.01f);
            redrawn.coastBetweenSamples(t + 1.0 / 120, 1f / 120);
        }
    }

    @Test public void extendedSilenceDropsTheStaleLead() {
        ScrollPrediction prediction = new ScrollPrediction();
        for (int i = 0; i < 20; i++) {
            prediction.onScrollSample(1.0 + i / 120.0, 8f, 1f / 120);
        }
        float lead = Math.abs(prediction.lastPredDeltaY());
        float held = prediction.yRender();
        assertTrue(lead > 1f);
        assertEquals(held, prediction.coastBetweenSamples(1.0 + 19 / 120.0 + 0.05, 1f / 120), 0.001f);
        assertEquals(held, prediction.coastBetweenSamples(1.0 + 19 / 120.0 + 0.10, 1f / 120), 0.001f);
        assertEquals(held, prediction.coastBetweenSamples(1.0 + 19 / 120.0 + 0.15, 1f / 120), 0.001f);
        assertEquals(0f, prediction.smoothV(), 0.01f);
    }

    @Test public void extraRedrawsDoNotAccelerateStaleLeadDecay() {
        ScrollPrediction p = new ScrollPrediction();
        for (int i = 0; i <= 20; i++) p.onScrollSample(1 + i * 0.01, 10, 0.01f);
        float start = p.yRender();
        assertEquals(start, p.coastBetweenSamples(1.248, 0.01f), 0.001f);
        assertEquals(start, p.coastBetweenSamples(1.264, 0.01f), 0.001f);
        assertEquals(start, p.coastBetweenSamples(1.264, 0.01f), 0.001f);
        assertEquals(start, p.coastBetweenSamples(1.35, 0.01f), 0.001f);
    }

    @Test public void redrawsKeepCorrectedPositionInBothDirections() {
        for (int step : new int[]{-20, 20}) {
            ScrollPrediction p = new ScrollPrediction();
            p.seedAbsolute(1000f);
            for (int i = 1; i <= 12; i++) p.onScrollSample(i * 0.01, step, 0.01f);
            float anchor = p.yContent();
            p.onAnchorArrived(anchor);
            float corrected = p.yRender();
            assertTrue(Math.abs(corrected - anchor) > 1f);
            for (int i = 1; i <= 6; i++)
                assertEquals(corrected, p.coastBetweenSamples(0.12 + i * 0.008, 0.008f), 0.001f);
            assertEquals(corrected, p.coastBetweenSamples(0.18, 0.008f), 0.001f);
            assertEquals(corrected, p.coastBetweenSamples(0.25, 0.008f), 0.001f);
        }
    }

    @Test public void expireBoundaryDoesNotSnapANonZeroOffset() {
        ScrollPrediction p = new ScrollPrediction();
        p.seedAbsolute(1000f);
        for (int i = 1; i <= 12; i++) p.onScrollSample(i * 0.01, 16f, 0.01f);
        assertTrue(Math.abs(p.yRender() - p.yContent()) > 1f);
        float before = p.coastBetweenSamples(0.12 + 0.119, 0.01f);
        float after = p.coastBetweenSamples(0.12 + 0.120, 0.01f);
        assertEquals(before, after, 0.001f);
        assertEquals(0f, p.smoothV(), 0.001f);
        assertTrue(Math.abs(after - p.yContent()) > 1f);
    }

    @Test public void lateSampleFollowsTheMeasurementWithoutInventingSpeed() {
        ScrollPrediction p = new ScrollPrediction();
        p.seedAbsolute(1000f);
        for (int i = 1; i <= 8; i++) p.onScrollSample(i / 120.0, -8f, 1f / 120);
        float landed = p.onScrollSample(8 / 120.0 + 0.20, -40f, 1f / 120);
        assertEquals(p.yContent(), landed, 0.001f);
        assertEquals(0f, p.lastPredDeltaY(), 0.001f);
        assertEquals(0f, p.smoothV(), 0.001f);
        assertEquals(0f, p.drawOffset(p.yContent()), 0.001f);
    }

    @Test public void seededClockDoesNotTreatUptimeAsALateJump() {
        ScrollPrediction p = new ScrollPrediction();
        p.seedAbsolute(1000f);
        p.onScrollSample(591.0, -12f, 1f / 120f);
        assertEquals(-0.75f, p.lastPredDeltaY(), 0.02f);
        assertTrue(Math.abs(p.drawOffset(p.yContent())) > 0.5f);
        p.onScrollSample(591.0 + 1f / 120f, 0f, 1f / 120f);
        assertTrue(Math.abs(p.lastPredDeltaY()) >= 0.5f);
    }
}
