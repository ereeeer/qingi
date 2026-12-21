package com.suix.reader;

/** Lead uses Gemini ScrollPrediction closed loop; coast may compensate render between samples. */
final class ScrollFollow {
    static final long MAX_AGE_MS = 95;
    /** Keep the last aligned translation up while a scroll sample is late, instead of flashing the original. */
    static final long DISPLAY_HOLD_MS = 220;
    static final int LOST_PX = 120;
    /** One container event. Larger than a fast fling frame, smaller than a stale absolute teleport. */
    static final int MAX_CONTAINER_STEP_PX = 160;

    static int containerDx(float previous, float next) {
        return Math.round(next - previous);
    }

    static boolean acceptContainerStep(int dx, int dy) {
        return Math.abs(dx) <= MAX_CONTAINER_STEP_PX && Math.abs(dy) <= MAX_CONTAINER_STEP_PX;
    }

    static final int NO_PAGE_STEP = Integer.MIN_VALUE;

    /**
     * One displacement for the page. Blocks that moved by about the same amount
     * agree, even when that amount is larger than one container step. A single
     * block may contribute only a small step, so one bad coordinate cannot
     * become the page.
     */
    static boolean agrees(int delta, int reference) {
        return Integer.signum(delta) == Integer.signum(reference)
                && Math.abs((long) delta - reference) <= 8;
    }

    // Sort the page's reusable scratch space, never the list of paragraphs.
    static int consensusDelta(int[] deltas, int count) {
        if (deltas == null || count <= 0) return NO_PAGE_STEP;
        java.util.Arrays.sort(deltas, 0, count);
        int median = deltas[count / 2];
        int agree = 0;
        for (int i = 0; i < count; i++) {
            if (agrees(deltas[i], median)) agree++;
        }
        if (count == 1) {
            return Math.abs((long) median) <= MAX_CONTAINER_STEP_PX ? median : NO_PAGE_STEP;
        }
        if (agree >= 2 && agree * 2 > count) return median;
        return NO_PAGE_STEP;
    }
    private static final long MS = 1_000_000L;

    // Ease only the full-tree scan when verified movement is already being drawn.
    // The normal short anchor refresh interval does not change.
    static int treeIntervalMs(boolean freshVisualTracking) { return freshVisualTracking ? 110 : 76; }

    static int probeIntervalMs(boolean moving, int hz) {
        if (!moving) return hz > 0 ? Math.max(12, Math.round(1000f / hz)) : 16;
        return hz >= 100 ? 8 : hz >= 80 ? 10 : 12;
    }

    static boolean renewAt(long previous, long measured) {
        return measured > 0 && previous != Long.MAX_VALUE && measured > previous;
    }

    static boolean current(long sampled, long now, long limitMs) {
        return sampled > 0 && now >= sampled && now - sampled <= limitMs * MS;
    }

    static boolean projectionStable(int shift, int top, int bottom, int clipTop, int clipBottom) {
        return shift != 0 && top > clipTop && bottom < clipBottom
                && (long) top + shift > clipTop && (long) bottom + shift < clipBottom;
    }

    static final class Guard {
        private int destination;
        private long since;
        boolean hidden() { return since != 0; }

        // A single large jump can be a provider reusing a row or returning a clipped rectangle.
        // A true independent correction can still recover with a second agreeing sample.
        boolean accept(int before, int next, long read, boolean trusted) {
            if (trusted || Math.abs((long) before - next) <= LOST_PX
                    || current(since, read, MAX_AGE_MS) && read > since
                            && Math.abs((long) destination - next) <= 44) {
                since = 0;
                return true;
            }
            destination = next;
            since = read;
            return false;
        }
    }

    static final class Lead {
        private final ScrollPrediction prediction = new ScrollPrediction();
        private long at;
        private float y; // last observed absolute origin Y
        private float frameIntervalSec = 1f / 120f;

        void setFrameIntervalSec(float sec) {
            if (sec > 0f) frameIntervalSec = sec;
        }

        /** @param next absolute scroll-container origin Y */
        void observe(float next, long nanos) {
            if (nanos <= at && at != 0) return;
            float nowSec = nanos / 1_000_000_000f;
            if (at == 0) {
                prediction.reset();
                prediction.seedAbsolute(next);
            } else {
                float gapMs = (nanos - at) / 1_000_000f;
                float delta = next - y;
                if (gapMs > 80 || gapMs < 2) {
                    prediction.reset();
                    prediction.seedAbsolute(next);
                } else {
                    prediction.onScrollSample(nowSec, delta, frameIntervalSec);
                }
            }
            y = next;
            at = nanos;
        }

        /** Anchor in the same absolute origin space as observe(). */
        float correctToAnchor(float yAnchorAbsolute) {
            return prediction.onAnchorArrived(yAnchorAbsolute);
        }

        float predictedY() { return prediction.yRender(); }
        float predDeltaY() { return prediction.lastPredDeltaY(); }
        float smoothV() { return prediction.smoothV(); }

        /** Predicted draw offset relative to last observed absolute Y (Gemini blend kept). */
        int offset(long now, boolean moving) {
            if (!moving || at == 0 || !current(at, now, 32)) return 0;
            float age = (now - at) / 1_000_000f;
            float offset = prediction.drawOffset(y);
            if (age > 12f) {
                float horizon = 32f;
                float factor = Math.max(0f, (horizon - age) / (horizon - 12f));
                offset *= factor;
            }
            return Math.round(ScrollPrediction.clamp(offset, -PRED_DELTA_CLAMP_DRAW, PRED_DELTA_CLAMP_DRAW));
        }

        private static final float PRED_DELTA_CLAMP_DRAW = 180f;
    }

}
