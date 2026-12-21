package com.suix.reader;

import org.junit.Test;

import static org.junit.Assert.*;

public class ScrollPredictionTest {
    @Test public void settleSnapsToAnchorAndClearsForwardLead() {
        ScrollPrediction p = new ScrollPrediction();
        p.seedAbsolute(100f);
        // One small step followed by an anchor that lands within the snap window.
        p.onScrollSample(1.0f, 3f, 1f / 60f);
        p.onAnchorArrived(103f);
        // A settled page must sit exactly on the anchor with no residual forward lead.
        assertEquals(103f, p.yRender(), 0.001f);
        assertEquals(0f, p.lastPredDeltaY(), 0.001f);
        assertEquals(0f, p.drawOffset(103f), 0.001f);
    }

    @Test public void freshSeedHasNoLeadOrOffset() {
        ScrollPrediction p = new ScrollPrediction();
        p.seedAbsolute(50f);
        assertEquals(50f, p.yRender(), 0.001f);
        assertEquals(0f, p.lastPredDeltaY(), 0.001f);
        assertEquals(0f, p.drawOffset(50f), 0.001f);
    }
}
