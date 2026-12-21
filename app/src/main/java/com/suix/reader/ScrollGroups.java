package com.suix.reader;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

/** Scroll events schedule observations. Screen positions come from accessibility nodes. */
final class ScrollGroups {
    record Container(int id, Rect area, AccessibilityNodeInfo node, Container parent, ScrollMath.Shift nativeOrigin) {}

    private long touchStarted, touchEnded, eventAt, reportedAt;
    private int diagnosticHz;
    private DiagnosticsRecorder.Phase phase = DiagnosticsRecorder.Phase.IDLE;
    private float predictedX, predictedY, anchorX, anchorY;
    private float predictionResidual;
    private boolean hasAnchor;

    void clear() {
        touchStarted = touchEnded = eventAt = reportedAt = 0;
        predictedX = predictedY = anchorX = anchorY = 0;
        predictionResidual = 0;
        hasAnchor = false;
        reportIdle(0);
    }

    void diagnosticsSettings(int refreshHz) { diagnosticHz = refreshHz; }

    /** Gemini: feed prediction/anchor so DIAG.scroll records predictionErrorSamples. */
    void predictionSnapshot(float predictedY, boolean hasAnchor, float anchorY) {
        predictionSnapshot(predictedY, hasAnchor, anchorY, 0f);
    }

    /** @param residual pre-blend yAnchor - yPred (Gemini predictionError). */
    void predictionSnapshot(float predictedY, boolean hasAnchor, float anchorY, float residual) {
        this.predictedY = predictedY;
        this.hasAnchor = hasAnchor;
        this.anchorY = anchorY;
        this.predictionResidual = residual;
    }

    void touchInteraction(boolean started, long now) {
        if (started) touchStarted = now;
        else if (touchStarted != 0) touchEnded = now;
    }

    void reportIdle(long now) {
        if (phase == DiagnosticsRecorder.Phase.IDLE || ScrollMath.moving(eventAt, now)) return;
        phase = DiagnosticsRecorder.Phase.IDLE;
        hasAnchor = false;
        predictionResidual = 0f;
        report();
    }

    void scrolling(long now) {
        DiagnosticsRecorder.Phase next = DiagnosticsRecorder.Phase.UNKNOWN;
        if (touchStarted > touchEnded && now - touchStarted < 10_000) next = DiagnosticsRecorder.Phase.DRAG;
        else if (touchEnded != 0 && now - touchEnded < 750) next = DiagnosticsRecorder.Phase.FLING;
        eventAt = now;
        if (next != phase || now - reportedAt >= 120) {
            phase = next;
            reportedAt = now;
            report();
        }
    }

    private void report() {
        // Log pre-blend prediction when residual is known so avgPredictionErrorPx = |yAnchor-yPred|.
        // Consume each anchor snapshot once so periodic/idle reports never replay a stale residual.
        float predY = hasAnchor ? anchorY - predictionResidual : predictedY;
        int compensationMs = -1; // No duration measured. Prediction error is in pixels.
        DiagnosticsRecorder.INSTANCE.scroll(phase, diagnosticHz, compensationMs,
                predictedX, predY, hasAnchor, anchorX, anchorY, 0, true);
        hasAnchor = false;
        predictionResidual = 0f;
    }
}
