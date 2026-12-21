package com.suix.reader;

import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;
import static org.junit.Assert.*;

public class ShareCalibrationTest {
    private static final int W = ContinuousMotion.WIDTH;
    private static final int H = ContinuousMotion.HEIGHT;

    private static void paintOverlay(byte[] frame, byte[] replacement, int l, int t, int r, int b) {
        for (int y = Math.max(0, t); y < Math.min(H, b); y++) {
            for (int x = Math.max(0, l); x < Math.min(W, r); x++) {
                frame[y * W + x] = replacement[y * W + x];
            }
        }
    }

    @Test public void picksUncoveredBandInsteadOfTranslatedOverlay() {
        var frame = new ShareCalibration.Box(0, 142, 1440, 3168);
        var covered1 = new ShareCalibration.Box(90, 500, 1350, 1500);
        var covered2 = new ShareCalibration.Box(90, 1560, 1350, 2600);
        var roi = ShareCalibration.selectUnoccludedRoi(frame, Arrays.asList(covered1, covered2), covered1);
        assertNotNull(roi);
        assertEquals(0, roi.left());
        assertEquals(1440, roi.right());
        // Bottom unoccluded band (2608..3168 = 560px) is taller than top band (142..492 = 350px)
        assertTrue("ROI should avoid covered paragraphs, got top=" + roi.top(), roi.top() >= 2600);
        assertEquals(3168, roi.bottom());
    }

    @Test public void rejectsCoveredFallbackUnderHeavyOcclusionAndAllowsUnoccludedFallback() {
        var frame = new ShareCalibration.Box(0, 0, 1000, 1000);
        var fullCover = new ShareCalibration.Box(20, 40, 980, 960);
        var coveredFallback = new ShareCalibration.Box(50, 100, 950, 400);
        // Codex review: under heavy occlusion, never fall back to an already-covered paragraph.
        assertNull(ShareCalibration.selectUnoccludedRoi(frame, Collections.singletonList(fullCover), coveredFallback));
        assertNull(ShareCalibration.selectUnoccludedRoi(frame, Collections.singletonList(fullCover), null));

        // If only the right column is covered, an unoccluded left-column fallback is still accepted.
        var rightColumnCover = new ShareCalibration.Box(500, 40, 980, 960);
        var leftColumnFallback = new ShareCalibration.Box(20, 100, 460, 420);
        assertEquals(leftColumnFallback,
                ShareCalibration.selectUnoccludedRoi(frame, Collections.singletonList(rightColumnCover), leftColumnFallback));
    }

    @Test public void rejectsLowTextureUncoveredRemainderEvenWhenPixelsAreIdentical() {
        // Build a screen where only the covered middle has texture and the uncovered border is flat/blank.
        byte[] flatWithTexturedMiddle = new byte[W * H];
        java.util.Arrays.fill(flatWithTexturedMiddle, (byte) 240);
        byte[] textured = ContinuousMotionTest.image(41);
        paintOverlay(flatWithTexturedMiddle, textured, 4, 42, 60, 136);

        int[] excluded = new int[]{3, 41, 61, 137};
        // Even against an identical frame, excluding the only textured area leaves < 40 textured samples -> reject.
        assertFalse(ContinuousMotion.sameSource(flatWithTexturedMiddle, flatWithTexturedMiddle.clone(), excluded));
        assertFalse(ContinuousMotion.sameSource(flatWithTexturedMiddle, flatWithTexturedMiddle.clone(), 4, 6, 60, 38, excluded));
        assertFalse(ContinuousMotion.shiftedSource(flatWithTexturedMiddle,
                ContinuousMotionTest.move(flatWithTexturedMiddle, -6), 4, 140, 60, 170, excluded));
    }

    @Test public void excludedOverlayMaskRestoresVerificationWithoutWeakeningIdentity() {
        byte[] appScreen = ContinuousMotionTest.image(41);
        byte[] chineseOverlay = ContinuousMotionTest.image(99);
        byte[] differentApp = ContinuousMotionTest.image(77);

        // Simulate MediaProjection frame: identical app screen, but middle 55% painted by our overlay.
        byte[] projected = appScreen.clone();
        paintOverlay(projected, chineseOverlay, 4, 42, 60, 136);

        // Without mask exclusion, the painted overlay breaks broad fingerprint verification.
        assertFalse(ContinuousMotion.sameSource(appScreen, projected));

        // With our overlay rectangle excluded and ROI in the uncovered top band, verification succeeds.
        int[] excluded = new int[]{3, 41, 61, 137};
        assertTrue(ContinuousMotion.sameSource(appScreen, projected, excluded));
        assertTrue(ContinuousMotion.sameSource(appScreen, projected, 4, 6, 60, 38, excluded));

        // Security preserved: a different app still fails even with the same exclusion mask.
        assertFalse(ContinuousMotion.sameSource(appScreen, differentApp, excluded));
        assertFalse(ContinuousMotion.sameSource(appScreen, differentApp, 4, 6, 60, 38, excluded));

        // Security preserved: masking almost the entire frame cannot bypass verification (< 40 textured samples).
        int[] almostAll = new int[]{0, 0, W, H - 4};
        assertFalse(ContinuousMotion.sameSource(appScreen, projected, almostAll));
    }

    @Test public void shiftedSourceMatchesScrollingAppWithExcludedOverlayAndRejectsWrongApp() {
        byte[] appScreen = ContinuousMotionTest.image(41);
        byte[] moved = ContinuousMotionTest.move(appScreen, -8);
        byte[] chineseOverlay = ContinuousMotionTest.image(99);
        paintOverlay(moved, chineseOverlay, 4, 48, 60, 118);

        int[] excluded = new int[]{3, 47, 61, 119};
        assertTrue(ContinuousMotion.shiftedSource(appScreen, moved, 4, 124, 60, 168, excluded));
        assertFalse(ContinuousMotion.shiftedSource(appScreen, ContinuousMotionTest.image(88), 4, 124, 60, 168, excluded));
    }

    @Test public void convertsOverlayBoxesIntoPaddedLowResGridCoordinates() {
        var frame = new ShareCalibration.Box(0, 100, 1000, 2100);
        var overlay = new ShareCalibration.Box(100, 600, 900, 1600);
        int[] grid = ShareCalibration.toExcludedGrid(frame, Collections.singletonList(overlay), W, H);
        assertNotNull(grid);
        assertEquals(4, grid.length);
        assertTrue(grid[0] >= 0 && grid[0] < grid[2] && grid[2] <= W);
        assertTrue(grid[1] >= 0 && grid[1] < grid[3] && grid[3] <= H);
    }

    @Test public void overlappingMasksCountOnlyOnceAtQuarterCoverageBoundary() {
        var frame = new ShareCalibration.Box(0, 0, 1000, 600);
        var fallback = new ShareCalibration.Box(0, 0, 800, 600);
        var a = new ShareCalibration.Box(640, 0, 1000, 600);
        var b = new ShareCalibration.Box(560, 0, 1000, 300);
        var c = new ShareCalibration.Box(560, 0, 1000, 301);
        assertEquals(fallback, ShareCalibration.selectUnoccludedRoi(frame, Arrays.asList(a, a, b), fallback));
        assertNull(ShareCalibration.selectUnoccludedRoi(frame, Arrays.asList(c, a), fallback));
    }
}
