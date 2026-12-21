package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class GeminiScrollAdviceTest {
    @Test public void absolutePredictionAndAnchorShareOneSpace() {
        ScrollPrediction p = new ScrollPrediction();
        p.seedAbsolute(1000f);
        float dt = 1f / 120f;
        p.onScrollSample(dt, 20f, dt);
        // Content at 1020; yRender = content + one-frame lead
        assertEquals(1020f, p.yContent(), 0.05f);
        assertEquals(1020f + p.lastPredDeltaY(), p.yRender(), 0.05f);
        assertTrue(Math.abs(p.lastPredDeltaY()) <= ScrollPrediction.PRED_DELTA_CLAMP);
        float predictedBefore = p.yRender();
        float residual = p.onAnchorArrived(1020f);
        assertEquals(1020f - predictedBefore, residual, 0.05f);
        float blend = Math.abs(residual) < 80f ? 0.65f : 0.85f;
        float expected = predictedBefore + blend * residual;
        if (Math.abs(p.smoothV()) < 30f && Math.abs(residual) < 4f) expected = 1020f;
        assertEquals(expected, p.yRender(), 0.15f);
    }

    @Test public void drawOffsetKeepsForwardLeadAfterAnchorBlend() {
        ScrollPrediction p = new ScrollPrediction();
        float dt = 1f / 120f;
        p.reset();
        p.seedAbsolute(500f);
        p.onScrollSample(dt, -16f, dt);
        float measured = 484f;
        float before = p.yRender();
        assertTrue("prediction should lead past measured", before != measured);
        float residual = p.onAnchorArrived(measured);
        assertEquals(measured - before, residual, 0.05f);
        float offset = p.drawOffset(measured);
        float blend = Math.abs(residual) < 80f ? 0.65f : 0.85f;
        if (Math.abs(p.smoothV()) >= 30f || Math.abs(residual) >= 4f) {
            assertEquals((1f - blend) * -residual, offset, 0.2f);
            assertTrue("blend must leave some offset unless snapped", Math.abs(offset) > 0.01f || Math.abs(residual) < 0.01f);
        }
    }

    @Test public void oneFrameLeadDoesNotAccumulateWithoutAnchor() {
        ScrollPrediction p = new ScrollPrediction();
        p.seedAbsolute(1000f);
        float dt = 1f / 120f;
        float lastLead = 0f;
        for (int i = 0; i < 40; i++) {
            p.onScrollSample((i + 1) * dt, -16f, dt);
            float offset = p.drawOffset(1000f - 16f * (i + 1));
            lastLead = p.lastPredDeltaY();
            // Drawn offset stays near one frame of lead, not a walking sum
            assertTrue("offset drifted unbound: " + offset,
                    Math.abs(offset) <= Math.abs(lastLead) + Math.abs(ScrollPrediction.RESIDUAL_GAIN * p.lastResidual()) + 2f);
            assertTrue(Math.abs(offset) < 80f);
        }
        assertTrue(Math.abs(lastLead) > 0.5f);
        assertTrue(Math.abs(lastLead) < 40f);
    }

    @Test public void stopWithoutAnchorReturnsOffsetToZero() {
        ScrollPrediction p = new ScrollPrediction();
        p.seedAbsolute(200f);
        float dt = 1f / 120f;
        for (int i = 0; i < 10; i++) p.onScrollSample((i + 1) * dt, -16f, dt);
        float measured = 200f - 16f * 10f;
        assertTrue(Math.abs(p.drawOffset(measured)) > 0.5f);
        for (int i = 0; i < 12; i++) p.onScrollSample((20 + i) * dt, 0f, dt);
        assertTrue(Math.abs(p.smoothV()) < 30f);
        assertTrue("coast must return to 0 without anchor as lead decays: " + p.drawOffset(measured),
                Math.abs(p.drawOffset(measured)) < 1.5f);
    }

    @Test public void stopSnapsToAnchor() {
        ScrollPrediction p = new ScrollPrediction();
        p.seedAbsolute(200f);
        float dt = 1f / 120f;
        p.onScrollSample(dt, 0.1f, dt);
        for (int i = 0; i < 8; i++) p.onScrollSample((2 + i) * dt, 0f, dt);
        assertTrue(Math.abs(p.smoothV()) < 30f);
        p.onAnchorArrived(201f);
        p.onScrollSample(20 * dt, 0f, dt);
        float r = p.onAnchorArrived(200f);
        assertTrue(Math.abs(p.drawOffset(200f)) < 1f || Math.abs(r) < 4f);
    }

    @Test public void predictionMatchesAnchorGivesNearZeroResidual() {
        ScrollPrediction p = new ScrollPrediction();
        p.seedAbsolute(300f);
        float dt = 1f / 120f;
        p.onScrollSample(dt, 10f, dt);
        float predicted = p.yRender();
        float residual = p.onAnchorArrived(predicted);
        assertEquals(0f, residual, 0.05f);
        assertEquals(0f, p.drawOffset(predicted), 0.05f);
    }

    @Test public void jumpToleranceUsesGeminiBaseAndFastRules() {
        assertEquals(48, JumpTolerance.baseTolerancePx(20));
        assertEquals(Math.round(1.5f * 40), JumpTolerance.baseTolerancePx(40));
        assertEquals(Math.max(48, Math.round(2.0f * 50 + 60)), JumpTolerance.fastTolerancePx(20, 50f));
        assertEquals(JumpTolerance.Decision.ALLOW,
                JumpTolerance.decide(true, true, 30, 40, 100, 0, true, true));
        assertEquals(JumpTolerance.Decision.HARD_BLOCK,
                JumpTolerance.decide(false, false, 500, 20, 40, 0, false, false));
        assertEquals(10, JumpTolerance.softStep(0, 40, 10));
    }

    @Test public void applyFailureGraceAndReasonCodes() {
        assertEquals(40, ApplyFailure.GRACE_MS);
        assertTrue(ApplyFailure.withinGrace(100, 130));
        assertFalse(ApplyFailure.withinGrace(100, 150));
        assertTrue(ApplyFailure.shouldDefer(ApplyFailure.Reason.LAYOUT_PENDING));
        assertTrue(ApplyFailure.keepPending(ApplyFailure.Reason.ORIGINAL_NOT_VISIBLE, 100, 120));
        assertFalse(ApplyFailure.isTrueFailure(ApplyFailure.Reason.MOUNTED_BUT_CLIPPED));
        assertTrue(ApplyFailure.isTrueFailure(ApplyFailure.Reason.NODE_SCROLLED_AWAY));
    }

    @Test public void diagSamplingEmitsOnStateChangeAndSamplesSmooth() {
        DiagSampling s = new DiagSampling();
        assertTrue(s.shouldEmitDetail(true, 1, false, false, 0));
        assertTrue(s.shouldEmitDetail(true, 0, true, false, 0));
        DiagSampling smooth = new DiagSampling();
        int emits = 0;
        for (int i = 0; i < 16; i++) if (smooth.shouldEmitDetail(true, 0, false, false, 0)) emits++;
        assertEquals(2, emits);
    }

    @Test public void fragmentCacheNormalizesAndCaps() {
        FragmentCache cache = new FragmentCache();
        String a = cache.normalize("  hello\tworld  ");
        String b = cache.normalize("  hello\tworld  ");
        assertSame(a, b);
        FragmentCache.GlyphMeasure m = cache.glyph("k", () -> new FragmentCache.GlyphMeasure(3f, 4f, 1));
        assertSame(m, cache.glyph("k", () -> new FragmentCache.GlyphMeasure(9f, 9f, 2)));
    }

    @Test public void fragmentCacheReusesAndMissesOnWidthOrSizeChange() {
        FragmentCache cache = new FragmentCache();
        String n1 = cache.normalize("  ab  cd  ");
        String n2 = cache.normalize("  ab  cd  ");
        assertSame(n1, n2);
        assertEquals(1, cache.normalizeHits());
        assertEquals(1, cache.normalizeMisses());
        FragmentCache.GlyphMeasure first = cache.glyph("hello|100|16",
                () -> FragmentCache.GlyphMeasure.ofLayout(100, 40, 2, 38, 2));
        FragmentCache.GlyphMeasure again = cache.glyph("hello|100|16",
                () -> FragmentCache.GlyphMeasure.ofLayout(999, 999, 0, 0, 9));
        assertSame(first, again);
        assertEquals(1, cache.glyphHits());
        assertEquals(1, cache.glyphMisses());
        FragmentCache.GlyphMeasure wider = cache.glyph("hello|200|16",
                () -> FragmentCache.GlyphMeasure.ofLayout(200, 40, 2, 38, 2));
        assertNotSame(first, wider);
        assertEquals(2, cache.glyphMisses());
        FragmentCache.GlyphMeasure bigger = cache.glyph("hello|100|24",
                () -> FragmentCache.GlyphMeasure.ofLayout(100, 60, 2, 58, 2));
        assertNotSame(first, bigger);
        assertEquals(3, cache.glyphMisses());
        String memoA = cache.memo("fit|w100|s16", () -> "LAYOUT_A");
        String memoB = cache.memo("fit|w100|s16", () -> "LAYOUT_B");
        assertSame(memoA, memoB);
        assertEquals(1, cache.memoHits());
        assertNotSame(memoA, cache.memo("fit|w200|s16", () -> "LAYOUT_C"));
    }

    @Test public void myMemoryTimeoutPreservesSoleOnlineRoute() {
        assertEquals(5_800, MemoryCircuit.MYMEMORY_TIMEOUT_MS);
        assertEquals(5_800, OnlineTranslation.myMemoryWaitMillis(1));
        assertEquals(8_000, OnlineTranslation.myMemoryWaitMillis(2));
        assertEquals(25_000, OnlineTranslation.myMemoryWaitMillis(20));
        assertEquals(2_500, MemoryCircuit.deadline(true, 5_800));
        assertEquals(1_200, MemoryCircuit.deadline(true, 1_200));
        assertEquals(5_800, MemoryCircuit.deadline(false, 5_800));
    }

    @Test public void leadUsesAbsoluteOriginAndOffsetAffectsDrawDelta() {
        ScrollFollow.Lead lead = new ScrollFollow.Lead();
        lead.setFrameIntervalSec(1f / 120f);
        long t0 = 100_000_000L;
        lead.observe(1000f, t0);
        lead.observe(980f, t0 + 8_000_000L);
        int coast = lead.offset(t0 + 10_000_000L, true);
        assertTrue(Math.abs(lead.predictedY() - 980f) > 0.01f || coast != 0 || Math.abs(lead.predDeltaY()) > 0);
        float residual = lead.correctToAnchor(980f);
        assertTrue(Float.isFinite(residual));
        int after = lead.offset(t0 + 12_000_000L, true);
        assertTrue(Math.abs(after) <= 180);
    }

    @Test public void scrollMotionSteadyNoAnchorCoastStaysNearOneFrameLead() {
        final long MS = 1_000_000L;
        ScrollMotion motion = new ScrollMotion();
        ScrollMotion.Row a = new ScrollMotion.Row(), b = new ScrollMotion.Row();
        // Establish page with verified, then scroll with unverified so anchors do not correct
        motion.begin(100 * MS, 120);
        motion.add(a, 9, 500, 100 * MS, true);
        motion.add(b, 9, 800, 100 * MS, true);
        motion.finish();
        int yA = 500, yB = 800;
        int maxAbsCoast = 0;
        float lastLead = 0;
        for (int i = 1; i <= 30; i++) {
            long t = (100 + i * 8L) * MS;
            yA -= 16;
            yB -= 16;
            motion.begin(t, 120);
            // verified=false: no onAnchorArrived path
            motion.add(a, 9, yA, t, false);
            motion.add(b, 9, yB, t, false);
            motion.finish();
            int coast = motion.predictionCoastPx();
            lastLead = motion.lastPredDeltaY();
            maxAbsCoast = Math.max(maxAbsCoast, Math.abs(coast));
            assertTrue("coast walked toward clamp: " + coast + " lead=" + lastLead,
                    Math.abs(coast) <= Math.max(48, Math.abs(lastLead) + 8));
            assertTrue(Math.abs(coast) < 180);
        }
        assertTrue("expected a non-trivial one-frame lead during steady scroll", Math.abs(lastLead) > 0.5f);
        assertTrue("must not reach ±180 clamp: max=" + maxAbsCoast, maxAbsCoast < 100);
    }

    @Test public void scrollMotionStopNoAnchorCoastReturnsToZero() {
        final long MS = 1_000_000L;
        ScrollMotion motion = new ScrollMotion();
        ScrollMotion.Row a = new ScrollMotion.Row(), b = new ScrollMotion.Row();
        motion.begin(10 * MS, 120);
        motion.add(a, 4, 600, 10 * MS, true);
        motion.add(b, 4, 900, 10 * MS, true);
        motion.finish();
        int yA = 600, yB = 900;
        for (int i = 1; i <= 8; i++) {
            long t = (10 + i * 8L) * MS;
            yA -= 16;
            yB -= 16;
            motion.begin(t, 120);
            motion.add(a, 4, yA, t, false);
            motion.add(b, 4, yB, t, false);
            motion.finish();
        }
        assertTrue(Math.abs(motion.predictionCoastPx()) > 0);
        for (int i = 0; i < 10; i++) {
            long t = (90 + i * 8L) * MS;
            motion.begin(t, 120);
            motion.add(a, 4, yA, t, false);
            motion.add(b, 4, yB, t, false);
            motion.finish();
        }
        assertTrue("after stop without anchors coast must return near 0, was "
                        + motion.predictionCoastPx(),
                Math.abs(motion.predictionCoastPx()) <= 2);
    }

    @Test public void scrollMotionSteadyWithAnchorsKeepsSmallForwardLead() {
        final long MS = 1_000_000L;
        ScrollMotion motion = new ScrollMotion();
        ScrollMotion.Row a = new ScrollMotion.Row(), b = new ScrollMotion.Row();
        motion.begin(100 * MS, 120);
        motion.add(a, 7, 400, 100 * MS, true);
        motion.add(b, 7, 700, 100 * MS, true);
        motion.finish();
        int yA = 400, yB = 700;
        for (int i = 1; i <= 20; i++) {
            long t = (100 + i * 8L) * MS;
            yA -= 16;
            yB -= 16;
            motion.begin(t, 120);
            motion.add(a, 7, yA, t, true);
            motion.add(b, 7, yB, t, true);
            motion.finish();
            int coast = motion.predictionCoastPx();
            assertTrue("with anchors coast stuck/large: " + coast, Math.abs(coast) < 80);
            assertEquals(a.shown() + coast, a.drawY());
        }
        assertTrue(motion.lastHasAnchor());
    }


    @Test public void betweenSampleZerosKeepLeadWithoutRetreat() {
        ScrollPrediction p = new ScrollPrediction();
        p.seedAbsolute(1000f);
        float dt = 1f / 120f;
        for (int i = 0; i < 6; i++) p.onScrollSample((i + 1) * dt, -16f, dt);
        float lead = p.lastPredDeltaY();
        float measured = p.yContent();
        float offset = p.drawOffset(measured);
        assertTrue("need established lead", Math.abs(lead) > 0.5f);
        assertTrue(Math.abs(offset) > 0.5f);
        // Simulate 1–2 draw frames between samples (delta 0) — must not collapse lead
        for (int gap = 0; gap < ScrollPrediction.STOP_STREAK_FRAMES - 1; gap++) {
            p.onScrollSample((10 + gap) * dt, 0f, dt);
            assertTrue("lead retreated between samples at gap " + gap + ": " + p.lastPredDeltaY()
                            + " was " + lead,
                    Math.abs(p.lastPredDeltaY()) >= Math.abs(lead) * 0.85f);
            assertTrue("offset retreated between samples: " + p.drawOffset(measured),
                    Math.abs(p.drawOffset(measured)) >= Math.abs(offset) * 0.85f);
        }
        // Next real sample must not need to re-jump from a collapsed lead
        float beforeNext = Math.abs(p.lastPredDeltaY());
        p.onScrollSample(20 * dt, -16f, dt);
        assertTrue(Math.abs(p.lastPredDeltaY()) > 0.5f);
        assertTrue("lead after resume should stay continuous, before=" + beforeNext
                        + " after=" + p.lastPredDeltaY(),
                Math.abs(p.lastPredDeltaY()) >= beforeNext * 0.5f);
    }

    @Test public void consecutiveNearZeroSamplesReturnOffsetTowardZero() {
        ScrollPrediction p = new ScrollPrediction();
        p.seedAbsolute(200f);
        float dt = 1f / 120f;
        for (int i = 0; i < 10; i++) p.onScrollSample((i + 1) * dt, -16f, dt);
        float measured = p.yContent();
        assertTrue(Math.abs(p.drawOffset(measured)) > 0.5f);
        // Fewer than STOP_STREAK zeros: lead held
        for (int i = 0; i < ScrollPrediction.STOP_STREAK_FRAMES - 1; i++) {
            p.onScrollSample((20 + i) * dt, 0f, dt);
        }
        assertTrue("lead must still be held before streak completes",
                Math.abs(p.lastPredDeltaY()) > 0.5f);
        // More consecutive zeros: decay toward 0 (real stop)
        for (int i = 0; i < 14; i++) {
            p.onScrollSample((40 + i) * dt, 0f, dt);
        }
        assertTrue(Math.abs(p.smoothV()) < 30f);
        assertTrue("after consecutive near-zeros offset must return near 0: " + p.drawOffset(measured),
                Math.abs(p.drawOffset(measured)) < 1.5f);
    }

    @Test public void scrollMotionBetweenSamplesDoesNotCollapseThenJump() {
        final long MS = 1_000_000L;
        ScrollMotion motion = new ScrollMotion();
        ScrollMotion.Row a = new ScrollMotion.Row(), b = new ScrollMotion.Row();
        motion.begin(100 * MS, 120);
        motion.add(a, 9, 500, 100 * MS, true);
        motion.add(b, 9, 800, 100 * MS, true);
        motion.finish();
        int yA = 500, yB = 800;
        int lastCoastOnSample = 0;
        for (int i = 1; i <= 24; i++) {
            long t = (100 + i * 8L) * MS;
            boolean sampleFrame = (i % 2) == 1;
            motion.begin(t, 120);
            if (sampleFrame) {
                yA -= 16;
                yB -= 16;
                motion.add(a, 9, yA, t, false);
                motion.add(b, 9, yB, t, false);
            } else {
                // Between samples: same Y, stale at → not fresh → step 0 coast path
                motion.add(a, 9, yA, t - 8 * MS, false);
                motion.add(b, 9, yB, t - 8 * MS, false);
            }
            motion.finish();
            int coast = motion.predictionCoastPx();
            if (sampleFrame) {
                lastCoastOnSample = coast;
                assertTrue("sample frame should carry forward lead, coast=" + coast,
                        Math.abs(coast) > 0 || i == 1);
            } else if (i > 2) {
                // Must not collapse relative to the preceding sample lead (the 2.72 bug)
                assertTrue("between-sample coast collapsed: sample=" + lastCoastOnSample
                                + " between=" + coast,
                        Math.abs(coast) >= Math.max(1, Math.abs(lastCoastOnSample) * 0.5f)
                                || Math.abs(lastCoastOnSample) <= 1);
            }
        }
    }


    @Test public void missingSampleDrawsHoldLeadAcrossThreeFourAndSixFrames() {
        final long MS = 1_000_000L;
        for (int gap : new int[] {3, 4, 6}) {
            ScrollMotion motion = new ScrollMotion();
            ScrollMotion.Row a = new ScrollMotion.Row(), b = new ScrollMotion.Row();
            motion.begin(100 * MS, 120);
            motion.add(a, 11, 500, 100 * MS, true);
            motion.add(b, 11, 800, 100 * MS, true);
            motion.finish();
            int yA = 500, yB = 800;
            long sampleAt = 100 * MS;
            for (int s = 1; s <= 6; s++) {
                sampleAt += 8 * MS;
                yA -= 16;
                yB -= 16;
                motion.begin(sampleAt, 120);
                motion.add(a, 11, yA, sampleAt, false);
                motion.add(b, 11, yB, sampleAt, false);
                motion.finish();
            }
            int lead = motion.predictionCoastPx();
            assertTrue("gap " + gap + " needs a forward lead, was " + lead, Math.abs(lead) > 1);
            for (int k = 1; k <= gap; k++) {
                long t = sampleAt + k * 8L * MS;
                motion.begin(t, 120);
                // Same coordinates and the previous sample time: rows are not fresh, count==0.
                motion.add(a, 11, yA, sampleAt, false);
                motion.add(b, 11, yB, sampleAt, false);
                motion.finish();
                int coast = motion.predictionCoastPx();
                assertTrue("lead collapsed on missing-sample draw " + k + " of " + gap
                                + ": sample=" + lead + " coast=" + coast,
                        Math.abs(coast) >= Math.abs(lead) - 1);
            }
        }
    }

    @Test public void consecutiveRealNearZeroObservationsStillDecayLead() {
        final long MS = 1_000_000L;
        ScrollMotion motion = new ScrollMotion();
        ScrollMotion.Row a = new ScrollMotion.Row(), b = new ScrollMotion.Row();
        motion.begin(100 * MS, 120);
        motion.add(a, 12, 500, 100 * MS, true);
        motion.add(b, 12, 800, 100 * MS, true);
        motion.finish();
        int yA = 500, yB = 800;
        long t = 100 * MS;
        for (int s = 1; s <= 6; s++) {
            t += 8 * MS;
            yA -= 16;
            yB -= 16;
            motion.begin(t, 120);
            motion.add(a, 12, yA, t, false);
            motion.add(b, 12, yB, t, false);
            motion.finish();
            // Four draws with no new observation between samples must not spend the stop streak.
            for (int k = 1; k <= 4; k++) {
                long hold = t + k * 8L * MS;
                motion.begin(hold, 120);
                motion.add(a, 12, yA, t, false);
                motion.add(b, 12, yB, t, false);
                motion.finish();
            }
            t += 4 * 8 * MS;
        }
        int held = motion.predictionCoastPx();
        assertTrue("lead should survive missing-sample gaps, was " + held, Math.abs(held) > 1);
        for (int i = 0; i < 12; i++) {
            t += 8 * MS;
            motion.begin(t, 120);
            // New timestamps, unchanged Y: real observations of no movement.
            motion.add(a, 12, yA, t, false);
            motion.add(b, 12, yB, t, false);
            motion.finish();
        }
        assertTrue("consecutive real near-zero samples must return coast near 0, was "
                        + motion.predictionCoastPx(),
                Math.abs(motion.predictionCoastPx()) <= 2);
    }

    @Test public void softViewportExpansionStaysInsideOriginalNodeBottom() {
        // Translation must stay inside the original text area — no spill past plan.bottom.
        assertEquals(100, ReadingOverlay.softExpandedBottom(100, 400, 160));
        assertEquals(100, ReadingOverlay.softExpandedBottom(100, 400, 90));
        assertEquals(100, ReadingOverlay.effectiveTranslationClipBottom(100, 90));
        assertEquals(160, ReadingOverlay.effectiveTranslationClipBottom(100, 160));
        assertEquals(100, ReadingOverlay.softExpandedBottom(100, 200, 220));
        assertEquals(100, ReadingOverlay.softExpandedBottom(100, 200, 300));
    }

    @Test public void preBlendResidualIsPredictionErrorMagnitude() {
        ScrollPrediction p = new ScrollPrediction();
        p.seedAbsolute(500f);
        float dt = 1f / 120f;
        p.onScrollSample(dt, -20f, dt);
        float yPred = p.yRender();
        float yAnchor = 480f;
        float residual = p.onAnchorArrived(yAnchor);
        assertEquals(yAnchor - yPred, residual, 0.05f);
        // Logged error should be |pre-blend residual|, not post-blend |yRender-anchor|
        float loggedError = Math.abs(yAnchor - (yAnchor - residual));
        assertEquals(Math.abs(residual), loggedError, 0.05f);
        float postBlend = Math.abs(p.yRender() - yAnchor);
        assertTrue("post-blend remaining must be smaller than pre-blend when blend>0",
                postBlend <= Math.abs(residual) + 0.05f);
    }

    @Test public void extremeStepRespectsPredictionLimit() {
        ScrollPrediction p = new ScrollPrediction();
        p.seedAbsolute(1000f);
        float dt = 1f / 120f;
        p.onScrollSample(dt, -4000f, dt);
        assertEquals(-ScrollPrediction.PRED_DELTA_CLAMP, p.lastPredDeltaY(), 0.001f);
        assertEquals(-ScrollPrediction.PRED_DELTA_CLAMP, p.drawOffset(p.yContent()), 0.001f);
    }

    @Test public void recoveryJumpLandsOnTargetWithoutStuckOvershoot() {
        final long MS = 1_000_000L;
        ScrollMotion motion = new ScrollMotion();
        ScrollMotion.Row a = new ScrollMotion.Row(), b = new ScrollMotion.Row();
        motion.begin(100 * MS, 120);
        motion.add(a, 5, 900, 100 * MS, true);
        motion.add(b, 5, 1300, 100 * MS, true);
        motion.finish();

        // Two corroborated rows recover a -308px fling jump (build #81 frame 14948 pattern)
        a.original(700, 110 * MS);
        b.original(992, 124 * MS);
        motion.begin(125 * MS, 120);
        motion.add(a, 5, 900, 100 * MS, false);
        motion.add(b, 5, 1300, 100 * MS, false);
        motion.finish();
        assertEquals(1, motion.flingPages());
        assertEquals("recovery jump must not invent forward overshoot", 0, motion.predictionCoastPx());
        assertEquals(b.shown(), b.drawY());

        // Subsequent missing-sample frames must stay landed at 0 offset, never stuck at -52px
        for (int k = 1; k <= 16; k++) {
            long t = (125 + k * 8L) * MS;
            motion.begin(t, 120);
            motion.add(a, 5, 900, 100 * MS, false);
            motion.add(b, 5, 1300, 100 * MS, false);
            motion.finish();
            assertEquals("no stuck coast after recovery at frame +" + k, 0, motion.predictionCoastPx());
            assertEquals(b.shown(), b.drawY());
        }
    }

    @Test public void scrollGroupsConsumesAnchorResidualOnceAndClearsOnIdle() throws Exception {
        long before = predictionErrorSamples();
        ScrollGroups groups = new ScrollGroups();
        groups.diagnosticsSettings(120);
        groups.predictionSnapshot(-173.924f, true, -40f, 133.924f);
        groups.scrolling(1000);
        groups.scrolling(1200);
        groups.scrolling(1400);
        groups.reportIdle(2000);
        assertEquals("anchor residual must be logged once, not replayed on periodic/idle reports",
                1L, predictionErrorSamples() - before);
    }

    @Test public void staggeredTwoRowFlingIsNotSwallowedByPrematureLocalRepair() {
        final long MS = 1_000_000L;
        ScrollMotion motion = new ScrollMotion();
        ScrollMotion.Row a = new ScrollMotion.Row(), b = new ScrollMotion.Row();
        motion.begin(100 * MS, 120);
        motion.add(a, 7, 1090, 100 * MS, true);
        motion.add(b, 7, 184, 100 * MS, true);
        motion.finish();

        // Frame 2: row a jumps +451px while peer b has no fresh stationary witness yet.
        a.original(1541, 116 * MS);
        motion.begin(116 * MS, 120);
        motion.add(a, 7, 1541, 116 * MS, true);
        motion.add(b, 7, 184, 100 * MS, false);
        motion.finish();
        assertFalse("must not locally rewrite row a without a fresh stationary peer",
                a.useFinalDirect(1541, 116 * MS, 116 * MS));

        // Frame 3: peer b arrives one frame later with the same +451px displacement.
        b.original(635, 132 * MS);
        motion.begin(132 * MS, 120);
        motion.add(a, 7, 1541, 116 * MS, false);
        motion.add(b, 7, 635, 132 * MS, true);
        motion.finish();
        assertEquals("recoverFling must move the shared page when both rows agree", 1, motion.flingPages());
        assertEquals(1541, a.shown());
        assertEquals(635, b.shown());
        assertEquals(a.originY(), b.originY());
    }

    @Test public void singleRowPageStillAllowsFinalLocalRepair() {
        final long MS = 1_000_000L;
        ScrollMotion motion = new ScrollMotion();
        ScrollMotion.Row solo = new ScrollMotion.Row();
        motion.begin(100 * MS, 120);
        motion.add(solo, 8, 500, 100 * MS, true);
        motion.finish();

        motion.begin(116 * MS, 120);
        motion.add(solo, 8, 900, 116 * MS, true);
        motion.finish();
        assertTrue(solo.useFinalDirect(900, 116 * MS, 116 * MS));
        assertEquals(900, solo.shown());
    }

    private static long predictionErrorSamples() throws Exception {
        java.io.StringWriter writer = new java.io.StringWriter();
        DiagnosticsRecorder.INSTANCE.writeReport(writer, 120);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("predictionErrorSamples=(\\d+)")
                .matcher(writer.toString());
        assertTrue(m.find());
        return Long.parseLong(m.group(1));
    }
}
