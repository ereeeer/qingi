package com.suix.reader;

/**
 * Gemini 滚动预测闭环（reply 3）：全程使用同一套绝对屏幕 Y。
 * 内容基线 yContent 只跟 deltaYPx；当前帧前向补偿 predΔy 与残差纠偏叠加到 yRender，
 * 不把历史 lead 累加进基线。锚点用融合权重拉回；停稳无锚点时 lead→0 且残差衰减，offset→0。
 *
 * 常量：α_v=0.35, α_a=0.25, kp=0.35,
 * leadSec∈[0.004,0.025], predΔy∈[-180,180],
 * blend=0.65(|e|<80)/0.85, 急停衰减 0.25（连续近零样本后才衰减，样本间隙保持 lead）。
 */
final class ScrollPrediction {
    static final float ALPHA_V = 0.35f;
    static final float ALPHA_A = 0.25f;
    static final float RESIDUAL_GAIN = 0.35f;
    static final float LEAD_MIN_SEC = 0.004f;
    static final float LEAD_MAX_SEC = 0.025f;
    static final float PRED_DELTA_CLAMP = 180f;
    static final float BLEND_NEAR = 0.65f;
    static final float BLEND_FAR = 0.85f;
    static final float BLEND_NEAR_PX = 80f;
    static final float STOP_DELTA_PX = 0.5f;
    static final float STOP_BLEND = 0.25f;
    /** Gemini: decay only after consecutive near-zero samples, not one gap between samples. */
    static final int STOP_STREAK_FRAMES = 3;
    static final float MIN_DT_SEC = 0.0001f;
    static final float MAX_DT_SEC = 0.05f;
    static final float SNAP_SPEED = 30f;
    static final float SNAP_RESIDUAL_PX = 4f;

    private double lastTsSec;
    private float smoothV;
    private float smoothA;
    /** Absolute content position without the current-frame forward lead. */
    private float yContent;
    private float yRender;
    private float lastResidual;
    // The latest anchor may already have corrected the raw forward prediction.
    private float heldOffset, heldLead;

    private void rememberSample() {
        heldOffset = yRender - yContent;
        heldLead = lastPredDeltaY;
    }
    private boolean primed;
    private float lastPredDeltaY;
    private int nearZeroStreak;

    float yRender() { return yRender; }
    float yContent() { return yContent; }
    float lastPredDeltaY() { return lastPredDeltaY; }
    float smoothV() { return smoothV; }
    float lastResidual() { return lastResidual; }
    boolean primed() { return primed; }

    void reset() {
        lastTsSec = 0;
        smoothV = smoothA = yContent = yRender = lastResidual = lastPredDeltaY = 0;
        nearZeroStreak = 0;
        heldOffset = heldLead = 0f;
        primed = false;
    }

    /** Seed absolute screen/page Y so later anchors compare like with like. */
    void seedAbsolute(float absoluteY) {
        yContent = absoluteY;
        yRender = absoluteY;
        heldOffset = heldLead = 0f;
        primed = true;
        lastResidual = 0;
        lastPredDeltaY = 0;
    }

    /**
     * Gemini onScrollSample(nowSec, deltaYPx).
     * deltaYPx advances the content baseline only; predΔy is a one-frame forward
     * overlay (plus residual pull), not an accumulating displacement.
     */
    float onScrollSample(double nowSec, float deltaYPx, float frameIntervalSec) {
        if (!primed) {
            lastTsSec = nowSec;
            primed = true;
            lastPredDeltaY = 0;
            nearZeroStreak = 0;
            return yRender;
        }
        float dt = clamp((float) (nowSec - lastTsSec), MIN_DT_SEC, MAX_DT_SEC);
        lastTsSec = nowSec;

        float instV = deltaYPx / dt;
        boolean nearZero = Math.abs(deltaYPx) < STOP_DELTA_PX;
        if (nearZero) nearZeroStreak++;
        else nearZeroStreak = 0;

        // Between samples / first near-zero frames: keep velocity and one-frame lead.
        // Gemini 「连续几帧」: only after STOP_STREAK_FRAMES near-zero samples decay.
        if (nearZero && nearZeroStreak < STOP_STREAK_FRAMES) {
            yContent += deltaYPx;
            refreshPredLead(frameIntervalSec);
            return yRender;
        }

        boolean reversing = !nearZero && sign(instV) != sign(smoothV);
        boolean stopping = nearZero || reversing;
        if (stopping) {
            smoothV = smoothV * STOP_BLEND + instV * STOP_BLEND;
            smoothA = 0f;
            // Without an anchor, residual must decay with velocity so offset→0 as lead→0.
            lastResidual *= STOP_BLEND;
        } else {
            float prevV = smoothV;
            smoothV = ALPHA_V * instV + (1f - ALPHA_V) * smoothV;
            float instA = (smoothV - prevV) / dt;
            smoothA = ALPHA_A * instA + (1f - ALPHA_A) * smoothA;
        }

        yContent += deltaYPx;
        // One-frame forward compensation on top of content, not sum of past leads.
        refreshPredLead(frameIntervalSec);
        return yRender;
    }

    // Keep a full sampling window for delayed accessibility observations.
    // Fade the displayed offset from the last measurement, never per redraw.
    private static final double HOLD_SEC = 0.050;
    private static final double HALF_LIFE_SEC = 0.008;
    private static final double EXPIRE_SEC = 0.120;

    float coastBetweenSamples(double nowSec, float frameIntervalSec) {
        if (!primed) {
            lastTsSec = nowSec;
            return yRender;
        }
        double gap = nowSec - lastTsSec;
        if (gap >= EXPIRE_SEC) {
            smoothV = smoothA = lastResidual = heldOffset = heldLead = 0f;
        }
        // Never reconstruct a pre-correction position on a redraw without new evidence.
        float weight = gap <= HOLD_SEC ? 1f
                : (float) Math.pow(0.5, (gap - HOLD_SEC) / HALF_LIFE_SEC);
        lastPredDeltaY = heldLead * weight;
        yRender = yContent + heldOffset * weight;
        return yRender;
    }

    private void refreshPredLead(float frameIntervalSec) {
        float leadSec = clamp(frameIntervalSec, LEAD_MIN_SEC, LEAD_MAX_SEC);
        float predDeltaY = smoothV * leadSec + 0.5f * smoothA * leadSec * leadSec;
        predDeltaY = clamp(predDeltaY, -PRED_DELTA_CLAMP, PRED_DELTA_CLAMP);
        lastPredDeltaY = predDeltaY;
        yRender = yContent + predDeltaY + RESIDUAL_GAIN * lastResidual;
        rememberSample();
    }

    /** Forward lead only (no velocity update). */
    float coastDelta(float frameIntervalSec) {
        if (!primed || Math.abs(smoothV) < 1f && Math.abs(smoothA) < 1f) return 0f;
        float leadSec = clamp(frameIntervalSec, LEAD_MIN_SEC, LEAD_MAX_SEC);
        float predDeltaY = smoothV * leadSec + 0.5f * smoothA * leadSec * leadSec;
        return clamp(predDeltaY, -PRED_DELTA_CLAMP, PRED_DELTA_CLAMP);
    }

    /**
     * Gemini onAnchorArrived(yAnchor) — yAnchor must be absolute in the same space as yRender.
     * Returns the pre-blend residual (prediction error) for diagnostics.
     */
    float onAnchorArrived(float yAnchor) {
        if (!primed) {
            seedAbsolute(yAnchor);
            return 0f;
        }
        float residual = yAnchor - yRender;
        lastResidual = residual;
        float blend = Math.abs(residual) < BLEND_NEAR_PX ? BLEND_NEAR : BLEND_FAR;
        yRender = yRender + blend * residual;
        yContent = yAnchor;
        if (Math.abs(smoothV) < SNAP_SPEED && Math.abs(residual) < SNAP_RESIDUAL_PX) {
            yRender = yAnchor;
            lastResidual = 0;
            lastPredDeltaY = 0;
            smoothV = 0;
            smoothA = 0;
        }
        rememberSample();
        return residual;
    }

    /** Draw offset to add onto a measured absolute Y: predicted − measured. */
    float drawOffset(float measuredAbsoluteY) {
        if (!primed) return 0f;
        return clamp(yRender - measuredAbsoluteY, -PRED_DELTA_CLAMP, PRED_DELTA_CLAMP);
    }

    static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : Math.min(v, hi);
    }

    private static int sign(float v) {
        return v < 0f ? -1 : v > 0f ? 1 : 0;
    }
}
