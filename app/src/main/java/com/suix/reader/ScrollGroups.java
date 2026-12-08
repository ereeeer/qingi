package com.suix.reader;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

/** Scroll events schedule observations. Screen positions come from accessibility nodes. */
final class ScrollGroups {
    record Container(int id, Rect area, AccessibilityNodeInfo node, Container parent, ScrollMath.Shift nativeOrigin) {}

    private long touchStarted, touchEnded, eventAt, reportedAt;
    private int diagnosticHz;
    private DiagnosticsRecorder.Phase phase = DiagnosticsRecorder.Phase.IDLE;

    void clear() {
        touchStarted = touchEnded = eventAt = reportedAt = 0;
        reportIdle(0);
    }

    void diagnosticsSettings(int refreshHz) { diagnosticHz = refreshHz; }

    void touchInteraction(boolean started, long now) {
        if (started) touchStarted = now;
        else if (touchStarted != 0) touchEnded = now;
    }

    void reportIdle(long now) {
        if (phase == DiagnosticsRecorder.Phase.IDLE || ScrollMath.moving(eventAt, now)) return;
        phase = DiagnosticsRecorder.Phase.IDLE;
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
        DiagnosticsRecorder.INSTANCE.scroll(phase, diagnosticHz, 0, 0, 0, false, 0, 0, 0, true);
    }
}
