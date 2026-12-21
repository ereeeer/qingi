package com.suix.reader;

/** Last gate before touching the canvas; authority comes only from actual observations. */
final class FinalPlacement {
    static final int NONE = 0, TOP = 1, BOTTOM = 2;
    static final int GROSS_ERROR_PX = 256;
    static final int SHOW = 0, FAR = 1, HOLD = 2;
    private static final long MS = 1_000_000L;
    static final long REFERENCE_MS = 36, SETTLE_MS = 56;

    static int edge(int top, int bottom, int clipTop, int clipBottom) {
        if (top > clipTop + 1) return TOP;
        if (bottom < clipBottom - 1) return BOTTOM;
        return NONE;
    }

    static final class Evidence {
        private long sampledAt, recentStableAt, holdSince;
        private int point, left, edge, stable, reason;
        private boolean held;

        void observe(int mode, int x, int y, long sample) {
            if (mode == NONE || sample <= sampledAt) return;
            if (held && sample > holdSince) {
                boolean agrees = recentStableAt != 0 && mode == edge
                        && ScrollFollow.current(recentStableAt, sample, 72)
                        && Math.abs((long) y - point) <= 48 && Math.abs((long) x - left) <= 24;
                stable = agrees ? Math.min(2, stable + 1) : 1;
                recentStableAt = sample;
            }
            left = x;
            point = y;
            edge = mode;
            sampledAt = sample;
        }

        void verified(int mode, int x, int y, long sample) {
            if (mode == NONE || sample < sampledAt
                    || sample == sampledAt && (mode != edge || x != left || y != point)) return;
            held = false;
            holdSince = recentStableAt = 0;
            stable = 0;
            observe(mode, x, y, sample);
        }

        boolean wouldBeFar(int x, int top, int bottom, long now) {
            return ScrollFollow.current(sampledAt, now, REFERENCE_MS)
                    && (Math.abs((long) left - x) > ScrollFollow.LOST_PX
                    || Math.abs((long) point - (edge == TOP ? top : bottom)) > ScrollFollow.LOST_PX);
        }

        // Called after page reconciliation. Suppress only a gross, current
        // contradiction for this same paragraph and column. A late witness
        // must not veto a newer location or an already projected visual frame.
        boolean contradictsFinal(int x, int top, int bottom, long placementAt, long now) {
            long placed = placementAt == Long.MAX_VALUE ? 0 : placementAt;
            return edge != NONE && sampledAt >= placed && ScrollFollow.current(sampledAt, now, REFERENCE_MS)
                    && Math.abs((long) left - x) <= 12
                    && Math.abs((long) point - (edge == TOP ? top : bottom)) >= GROSS_ERROR_PX;
        }

        // If the layout predates the visual trail, use a newer original
        // observed inside it. Compute an absolute destination so a layout
        // correction cannot be added to the optical displacement twice.
        int fromWitness(int x, int top, int bottom, long layoutAt, long now, VisualTrail trail) {
            if (held || sampledAt <= layoutAt || Math.abs((long)left - x) > 4
                    || !ScrollFollow.current(sampledAt, now, 55)
                    || !ScrollFollow.current(sampledAt, trail.latestAt(), REFERENCE_MS)
                    || !ScrollFollow.current(trail.latestAt(), now, 24)) return VisualTrail.UNTRACKED;
            int shift = trail.trackedDisplacement(sampledAt, now);
            if (shift == VisualTrail.UNTRACKED || shift == 0) return VisualTrail.UNTRACKED;
            long gap = (long)point - (edge == TOP ? top : bottom);
            long result = gap + shift;
            if (Math.abs(gap) > 44 || Math.abs(result) > 100 || Long.signum(result) != Integer.signum(shift))
                return VisualTrail.UNTRACKED;
            return (int)result;
        }

        // Project the independent witness to the same captured frame as the overlay.
        // Never allow optical motion alone to clear a held or missing source anchor.
        boolean agreesInFrame(int x, int top, int bottom, long now, VisualTrail trail) {
            if (held || !ScrollFollow.current(sampledAt, now, REFERENCE_MS)) return false;
            int shift = trail.trackedDisplacement(sampledAt, now);
            return shift != VisualTrail.UNTRACKED && Math.abs((long) left - x) <= 24
                    && Math.abs((long) point + shift - (edge == TOP ? top : bottom)) <= 44;
        }

        int check(int x, int top, int bottom, long now) {
            boolean fresh = ScrollFollow.current(sampledAt, now, REFERENCE_MS);
            if (wouldBeFar(x, top, bottom, now)) {
                if (!held || holdSince != sampledAt) {
                    held = true;
                    holdSince = sampledAt;
                    recentStableAt = 0;
                    stable = 0;
                }
                return FAR;
            }
            if (held) {
                if (!fresh || stable < 2 || Math.abs((long) point - (edge == TOP ? top : bottom)) > 44
                        || Math.abs((long) left - x) > 24) return HOLD;
                held = false;
            }
            return SHOW;
        }

        boolean reasonChanged(int next) {
            boolean changed = next != reason;
            reason = next;
            return changed;
        }
    }

    /** Cosmetic transitions cannot replace the current, verified placement. */
    static int chooseSettle(int currentY, long exactAt, long committedAt, int settleFrom, long started,
                            int visualFrom, int visualTarget, long capturedAt, long now) {
        if (exactAt != 0) return 0;
        long committed = committedAt == Long.MAX_VALUE ? 0 : committedAt;
        if (visualTarget == currentY && capturedAt >= committed
                && ScrollFollow.current(capturedAt, now, SETTLE_MS))
            return correction(visualFrom, currentY, capturedAt, now);
        return correction(settleFrom, currentY, started, now);
    }

    static int correction(int previousY, int targetY, long began, long now) {
        long delta = (long) previousY - targetY;
        if (Math.abs(delta) > 48 || !ScrollFollow.current(began, now, SETTLE_MS)) return 0;
        double p = (now - began) / (SETTLE_MS * (double) MS);
        return (int) Math.round(delta * (1 - p * p * (3 - 2 * p)));
    }

    static boolean ocrDue(long lastMotion, long now, long lastOcr, boolean contentChanged,
                          boolean hasNativeText, boolean hasImageText) {
        if (lastMotion != 0 && now - lastMotion < 150) return false;
        if (lastOcr == 0 || contentChanged) return true;
        // On an unchanged native page, repeat OCR only if it previously found image text.
        return (!hasNativeText || hasImageText) && now - lastOcr >= 1950;
    }
}
