package com.suix.reader;

/** Render-only lead and timeout policy. Never feed a prediction back to measured geometry. */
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
        private static final long HORIZON_MS = 32;
        private long at;
        private float y, speed;
        private int direction, consistent;
        void observe(float next, long nanos) {
            if (nanos <= at) return;
            float gapMs = (nanos - at) / 1_000_000f;
            float delta = next - y;
            if (at == 0 || gapMs > 80 || gapMs < 2 || Math.abs(delta) < 1 || Math.abs(delta) > 300) {
                speed = 0;
                direction = consistent = 0;
            } else {
                int sign = delta < 0 ? -1 : 1;
                float measured = Math.max(-5, Math.min(5, delta / gapMs));
                if (sign != direction) {
                    consistent = 1;
                    speed = measured;
                } else {
                    consistent = Math.min(3, consistent + 1);
                    speed = speed * 0.4f + measured * 0.6f;
                }
                direction = sign;
            }
            y = next;
            at = nanos;
        }
        int offset(long now, boolean moving) {
            if (!moving || consistent < 2 || !current(at, now, HORIZON_MS)) return 0;
            float age = (now - at) / 1_000_000f;
            // Coast only for the time since the last real sample. A fixed 16ms
            // lead draws the translation ahead of text that was just measured,
            // and the next anchor teleports it back.
            float coast = age <= 12f ? age : 12f * (HORIZON_MS - age) / (HORIZON_MS - 12f);
            if (coast <= 0f) return 0;
            return Math.round(Math.max(-18, Math.min(18, speed * coast)));
        }
    }

    /**
     * Soft slide at the page's own rate. A new measurement is where the text is,
     * so the block lands there. Until the next measurement, it keeps moving by
     * the same pixels per millisecond the text just moved — not faster, and not
     * frozen in place.
     */
    static final class Glide {
        private static final long MS = 1_000_000L;
        private boolean has;
        private float shown, sample, velocity;
        private long sampleAt = Long.MIN_VALUE, drawnAt;

        int place(int measured, long measuredAt, long now, boolean moving) {
            if (!moving || !has || measuredAt <= 0) {
                snap(measured, measuredAt > 0 ? measuredAt : now, now);
                return measured;
            }
            if (measuredAt > sampleAt) {
                float gap = (measuredAt - sampleAt) / (float) MS;
                float distance = measured - sample;
                if (Math.abs(distance) > MAX_CONTAINER_STEP_PX || gap > 90f || gap < 2f) {
                    snap(measured, measuredAt, now);
                    return measured;
                }
                if (Math.abs(distance) < 1f) velocity = 0f;
                else {
                    float v = distance / gap;
                    velocity = Math.abs(velocity) < 0.05f ? v : velocity * 0.4f + v * 0.6f;
                }
                sample = shown = measured;
                sampleAt = drawnAt = measuredAt;
                return measured;
            }
            float age = (now - sampleAt) / (float) MS;
            float frame = (now - drawnAt) / (float) MS;
            if (frame < 1f) frame = 1f;
            else if (frame > 32f) frame = 32f;
            if (age < 0f || age > 40f || velocity == 0f) {
                drawnAt = now;
                return Math.round(shown);
            }
            float travel = velocity * frame;
            float already = shown - sample;
            float horizon = velocity * 32f;
            if (Math.abs(already + travel) > Math.abs(horizon)) {
                travel = horizon - already;
            }
            shown += travel;
            drawnAt = now;
            return Math.round(shown);
        }

        /** True while the block still has the page's rate to follow. */
        boolean animating(long now) {
            if (!has || velocity == 0f) return false;
            float age = (now - sampleAt) / (float) MS;
            return age >= 0f && age < 40f;
        }

        private void snap(float y, long at, long now) {
            has = true;
            shown = sample = y;
            velocity = 0f;
            sampleAt = at;
            drawnAt = now;
        }
    }
}
