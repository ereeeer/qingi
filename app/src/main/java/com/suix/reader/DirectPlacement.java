package com.suix.reader;

/** Geometry from a freshly refreshed and identity-checked original node. */
final class DirectPlacement {
    static final long LIVE_MS = 36, GRACE_MS = 32;
    static final int NO_SHIFT = Integer.MIN_VALUE;

    record Source(int left, int top, int right, int bottom, int edge, long at) {
        static Source validated(int left, int top, int right, int bottom,
                                int clipLeft, int clipTop, int clipRight, int clipBottom,
                                int knownLeft, int knownRight, int knownHeight,
                                long startedAt, long returnedAt) {
            if (startedAt <= 0 || returnedAt < startedAt || returnedAt - startedAt > 25_000_000L
                    || left < clipLeft || right > clipRight || right <= left || top >= clipBottom
                    || bottom <= clipTop || bottom <= top || Math.abs((long) left - knownLeft) > 4
                    || Math.abs((long) right - knownRight) > 6 || knownHeight < 20) return null;
            int edge = FinalPlacement.edge(top, bottom, clipTop, clipBottom);
            if (edge == FinalPlacement.NONE) return null;
            long extent = (long) bottom - top;
            boolean full = top > clipTop + 1 && bottom < clipBottom - 1;
            if (full && Math.abs(extent - knownHeight) > 12 || !full && extent > (long) knownHeight + 12)
                return null;
            return new Source(left, top, right, bottom, edge, startedAt);
        }

        int correction(int currentLeft, int currentTop, int currentRight, int currentBottom,
                       long geometryAt, long now) {
            if (!ScrollFollow.current(at, now, LIVE_MS)
                    || Math.abs((long) left - currentLeft) > 4 || Math.abs((long) right - currentRight) > 6)
                return NO_SHIFT;
            int displacement = edge == FinalPlacement.BOTTOM ? bottom - currentBottom : top - currentTop;
            long newer = geometryAt - at;
            if (newer > 12_000_000L) return NO_SHIFT;
            if (newer > 0) {
                int gap = Math.abs(displacement);
                // Same-frame container motion can sit a line ahead of the node.
                // Draw on the node. Ignore noise, and ignore a large gap so an
                // older row cannot drag the page backward.
                if (gap <= 16 || gap > 48) return NO_SHIFT;
            }
            return displacement;
        }

        boolean conflicts(int candidateTop, int candidateBottom, long now) {
            if (!ScrollFollow.current(at, now, LIVE_MS)) return false;
            return Math.abs(edge == FinalPlacement.BOTTOM ? (long) bottom - candidateBottom
                    : (long) top - candidateTop) > ScrollFollow.LOST_PX;
        }
    }

    static boolean allowTemporaryMiss(boolean unknown, int consecutiveMisses, long lastObserved, long now,
                                      boolean safelyInside) {
        return unknown && consecutiveMisses == 0 && safelyInside
                && ScrollFollow.current(lastObserved, now, GRACE_MS);
    }
}
