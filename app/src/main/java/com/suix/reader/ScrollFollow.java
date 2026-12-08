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
     * One page rate, applied to every block. A block that has not been sampled
     * again still slides with the blocks that have. A few pixels of noise do not
     * hop it, and a fresh still reading does not keep an extra lead.
     */
    static final class Glide {
        private static final long MS = 1_000_000L;
        /** Sign-flips of about this size showed up as fast little jumps on device. */
        private static final float NOISE = 8f;
        /** How far a block may run past its last real sample. More than this uncovers English. */
        private static final float LEAD_CAP = 10f;
        private static float sharedVelocity;
        private static long sharedAt = Long.MIN_VALUE;

        /** Tests start from a quiet page. Production calls replace the rate on the next real step. */
        static void resetShared() {
            sharedVelocity = 0f;
            sharedAt = Long.MIN_VALUE;
        }

        /** A confirmed far reading may close by at most this much in one frame. */
        private static final float HOLD_STEP = 28f;
        private boolean has, followPage = true;
        private float shown, sample, velocity;
        private int heldY;
        private long sampleAt = Long.MIN_VALUE, drawnAt, heldAt;

        int place(int measured, long measuredAt, long now, boolean moving) {
            if (!moving || !has || measuredAt <= 0) {
                // A first sample joins the page. Stopping the gesture does not.
                snap(measured, measuredAt > 0 ? measuredAt : now, now, moving && !has);
                return measured;
            }
            boolean newer = measuredAt > sampleAt;
            boolean rewritten = measuredAt >= sampleAt && Math.round(sample) != measured;
            if (newer || rewritten) accept(measured, measuredAt, now);
            float frame = (now - drawnAt) / (float) MS;
            if (frame < 1f) frame = 1f;
            else if (frame > 32f) frame = 32f;
            float age = (now - sampleAt) / (float) MS;
            if (age > 64f) velocity = 0f;
            float rate = velocity != 0f ? velocity : followPage ? shared(now) : 0f;
            float lead = 0f;
            if (rate != 0f && age > 0f && age <= 64f) {
                lead = rate * Math.min(age, 10f);
                if (lead > LEAD_CAP) lead = LEAD_CAP;
                else if (lead < -LEAD_CAP) lead = -LEAD_CAP;
            }
            float error = sample + lead - shown;
            float page = Math.abs(rate) * frame;
            float step = 0f;
            if (Math.abs(error) > 0.5f && (page >= 0.4f || Math.abs(error) > NOISE)) {
                float limit = page >= 0.4f ? page : 3f;
                step = Math.copySign(Math.min(Math.abs(error), limit), error);
            }
            shown += step;
            drawnAt = now;
            return Math.round(shown);
        }

        /** True while this block, or the page it belongs to, is still sliding. */
        boolean animating(long now) {
            if (!has) return false;
            float age = (now - sampleAt) / (float) MS;
            float rate = velocity != 0f ? velocity : followPage ? shared(now) : 0f;
            return rate != 0f && age >= 0f && age < 64f
                    || Math.abs(shown - sample) > 1.5f && age >= 0f && age < 64f;
        }

        private void accept(int measured, long measuredAt, long now) {
            float gap = measuredAt > sampleAt
                    ? (measuredAt - sampleAt) / (float) MS
                    : Math.max(8f, (now - drawnAt) / (float) MS);
            float distance = measured - sample;
            if (Math.abs(distance) > MAX_CONTAINER_STEP_PX || gap > 90f && Math.abs(distance) > NOISE) {
                // A far or late reading is not the page. Pinning to it in one frame
                // is the 200px snap. Hold until a second sample agrees, then take
                // only a short step. Do not publish that step as the page speed.
                boolean confirmed = heldAt > 0 && measuredAt > heldAt
                        && (measuredAt - heldAt) / (float) MS <= 80f
                        && Math.abs(measured - heldY) <= 44f;
                if (!confirmed) {
                    heldY = measured;
                    heldAt = measuredAt;
                    return;
                }
                float room = measured - shown;
                float step = Math.copySign(Math.min(Math.abs(room), HOLD_STEP), room);
                shown += step;
                sample = shown;
                sampleAt = measuredAt;
                velocity = 0f;
                heldAt = 0;
                return;
            }
            if (gap < 2f) return;
            if (Math.abs(distance) < 1f) {
                // Measured again and it did not move. Do not keep an extra lead
                // on this frame. The page rate stays for every other block.
                velocity = 0f;
                sampleAt = measuredAt;
                return;
            }
            // A few pixels the other way is wobble. Same-direction drift accumulates
            // until it is a real step, so a slow page still starts the slide.
            if (Math.abs(distance) <= NOISE) {
                if (velocity != 0f && Math.signum(distance) != Math.signum(velocity)) velocity = 0f;
                return;
            }
            float v = distance / gap;
            if (velocity != 0f && Math.signum(v) != Math.signum(velocity)) velocity = v * 0.45f;
            else velocity = Math.abs(velocity) < 0.05f ? v : velocity * 0.45f + v * 0.55f;
            sample = measured;
            sampleAt = measuredAt;
            followPage = true;
            sharedVelocity = velocity;
            sharedAt = measuredAt;
        }

        private static float shared(long now) {
            if (sharedAt == Long.MIN_VALUE || now < sharedAt) return 0f;
            if ((now - sharedAt) / (float) MS > 56f) return 0f;
            return sharedVelocity;
        }

        private void snap(float y, long at, long now, boolean follow) {
            has = true;
            shown = sample = y;
            velocity = 0f;
            followPage = follow;
            sampleAt = at;
            drawnAt = now;
        }
    }

    /**
     * Two adjacent paragraphs are the ends of one bridge. An end that jumps
     * alone keeps the other end's last stable side. The block between them
     * stays on that span and cannot teleport by itself.
     */
    static final class Bridge {
        static int[] ends(int upperNow, int lowerNow, int lastUpper, int lastLower) {
            int du = upperNow - lastUpper;
            int dl = lowerNow - lastLower;
            boolean upperTrusted = Math.abs(du) <= MAX_CONTAINER_STEP_PX;
            boolean lowerTrusted = Math.abs(dl) <= MAX_CONTAINER_STEP_PX;
            int upper;
            int lower;
            if (upperTrusted && lowerTrusted) {
                upper = upperNow;
                lower = lowerNow;
            } else if (upperTrusted) {
                upper = upperNow;
                lower = lastLower + du;
            } else if (lowerTrusted) {
                lower = lowerNow;
                upper = lastUpper + dl;
            } else {
                upper = lastUpper;
                lower = lastLower;
            }
            int gap = Math.max(0, lastLower - lastUpper);
            if (lower < upper) lower = upper + gap;
            return new int[] { upper, lower };
        }

        static int middle(int upper, int lower, int lastUpper, int lastLower, int lastMiddle) {
            int span = lastLower - lastUpper;
            if (span <= 0 || lower <= upper) return upper;
            float fraction = (lastMiddle - lastUpper) / (float) span;
            if (fraction < 0f) fraction = 0f;
            else if (fraction > 1f) fraction = 1f;
            return upper + Math.round((lower - upper) * fraction);
        }
    }
}
