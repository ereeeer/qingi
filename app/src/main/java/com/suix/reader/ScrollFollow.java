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
     * Continuous slide at the page rate. A step the size of the text is followed.
     * A few pixels of accessibility noise is not: landing on every sample is what
     * made the block hop up and down.
     */
    static final class Glide {
        private static final long MS = 1_000_000L;
        /** Sign-flips of about this size showed up as fast little jumps on device. */
        private static final float NOISE = 8f;
        private boolean has;
        private float shown, sample, velocity;
        private long sampleAt = Long.MIN_VALUE, drawnAt;

        int place(int measured, long measuredAt, long now, boolean moving) {
            if (!moving || !has || measuredAt <= 0) {
                snap(measured, measuredAt > 0 ? measuredAt : now, now);
                return measured;
            }
            if (measuredAt > sampleAt) accept(measured, measuredAt);
            float frame = (now - drawnAt) / (float) MS;
            if (frame < 1f) frame = 1f;
            else if (frame > 32f) frame = 32f;
            float age = (now - sampleAt) / (float) MS;
            if (age > 48f) velocity = 0f;
            float lead = 0f;
            if (velocity != 0f && age >= 0f && age <= 48f) {
                lead = velocity * Math.min(age, 12f);
                if (lead > 16f) lead = 16f;
                else if (lead < -16f) lead = -16f;
            }
            float error = sample + lead - shown;
            float page = Math.abs(velocity) * frame;
            float step = 0f;
            if (Math.abs(error) > 0.5f && (page >= 0.4f || Math.abs(error) > NOISE)) {
                float limit = page >= 0.4f ? page : 3f;
                step = Math.copySign(Math.min(Math.abs(error), limit), error);
            }
            shown += step;
            drawnAt = now;
            return Math.round(shown);
        }

        /** True while the block is still sliding with the page. */
        boolean animating(long now) {
            if (!has) return false;
            float age = (now - sampleAt) / (float) MS;
            return velocity != 0f && age >= 0f && age < 48f
                    || Math.abs(shown - sample) > 1.5f && age >= 0f && age < 48f;
        }

        private void accept(int measured, long measuredAt) {
            float gap = (measuredAt - sampleAt) / (float) MS;
            float distance = measured - sample;
            if (Math.abs(distance) > MAX_CONTAINER_STEP_PX || gap > 90f && Math.abs(distance) > NOISE) {
                snap(measured, measuredAt, measuredAt);
                return;
            }
            if (gap < 2f) return;
            if (Math.abs(distance) < 1f) {
                velocity = 0f;
                sampleAt = measuredAt;
                return;
            }
            // A few pixels either way is the accessibility wobble, not the page.
            // Keep the clock fresh so a pause cannot turn the next wobble into a jump.
            if (Math.abs(distance) <= NOISE) {
                if (velocity != 0f && Math.signum(distance) != Math.signum(velocity)) velocity = 0f;
                sampleAt = measuredAt;
                return;
            }
            float v = distance / gap;
            if (velocity != 0f && Math.signum(v) != Math.signum(velocity)) velocity = v * 0.45f;
            else velocity = Math.abs(velocity) < 0.05f ? v : velocity * 0.45f + v * 0.55f;
            sample = measured;
            sampleAt = measuredAt;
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
