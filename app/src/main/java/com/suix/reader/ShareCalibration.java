package com.suix.reader;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Selects unoccluded reference regions and computes low-res overlay exclusion rects
 * for ScreenShare source identity verification.
 *
 * takeScreenshotOfWindow() captures only the target app (original text), whereas
 * MediaProjection captures the composited display (with ReadingOverlay painted on top).
 * Excluding our own painted masks keeps strict identity verification on the real,
 * uncovered pixels of the target app instead of failing on our own translations.
 */
final class ShareCalibration {
    static final int MIN_ROI_HEIGHT_PX = 100;
    private static final int MASK_VERTICAL_PAD_PX = 8;

    record Box(int left, int top, int right, int bottom) {
        int width() { return Math.max(0, right - left); }
        int height() { return Math.max(0, bottom - top); }
        boolean empty() { return right <= left || bottom <= top; }

        Box intersect(Box other) {
            int l = Math.max(left, other.left);
            int t = Math.max(top, other.top);
            int r = Math.min(right, other.right);
            int b = Math.min(bottom, other.bottom);
            return r > l && b > t ? new Box(l, t, r, b) : null;
        }
    }

    /**
     * Pick the largest horizontal band inside {@code frame} that is not covered by our own
     * translation overlay. Falls back to {@code fallback} only when no uncovered band of
     * at least {@value #MIN_ROI_HEIGHT_PX}px exists.
     */
    static Box selectUnoccludedRoi(Box frame, List<Box> coveredOverlays, Box fallback) {
        if (frame == null || frame.empty() || frame.height() < MIN_ROI_HEIGHT_PX) return null;
        if (coveredOverlays == null || coveredOverlays.isEmpty()) {
            return validFallback(frame, fallback) ? fallback.intersect(frame) : frame;
        }
        int minBlockWidth = Math.max(1, frame.width() / 4);
        List<int[]> intervals = new ArrayList<>();
        for (Box overlay : coveredOverlays) {
            if (overlay == null) continue;
            Box clipped = overlay.intersect(frame);
            if (clipped == null || clipped.width() < minBlockWidth) continue;
            int top = Math.max(frame.top, clipped.top - MASK_VERTICAL_PAD_PX);
            int bottom = Math.min(frame.bottom, clipped.bottom + MASK_VERTICAL_PAD_PX);
            if (bottom > top) intervals.add(new int[]{top, bottom});
        }
        if (intervals.isEmpty()) {
            return validFallback(frame, fallback) ? fallback.intersect(frame) : frame;
        }
        intervals.sort(Comparator.comparingInt(a -> a[0]));
        int bestTop = -1, bestBottom = -1;
        int cursor = frame.top;
        for (int[] span : intervals) {
            if (span[0] > cursor) {
                int gapH = span[0] - cursor;
                if (gapH >= MIN_ROI_HEIGHT_PX && gapH > bestBottom - bestTop) {
                    bestTop = cursor;
                    bestBottom = span[0];
                }
            }
            if (span[1] > cursor) cursor = span[1];
        }
        if (frame.bottom > cursor) {
            int gapH = frame.bottom - cursor;
            if (gapH >= MIN_ROI_HEIGHT_PX && gapH > bestBottom - bestTop) {
                bestTop = cursor;
                bestBottom = frame.bottom;
            }
        }
        if (bestBottom - bestTop >= MIN_ROI_HEIGHT_PX) {
            return new Box(frame.left, bestTop, frame.right, bestBottom);
        }
        return validUnoccludedFallback(frame, coveredOverlays, fallback);
    }

    private static boolean validFallback(Box frame, Box fallback) {
        if (fallback == null) return false;
        Box clipped = fallback.intersect(frame);
        return clipped != null && clipped.height() >= MIN_ROI_HEIGHT_PX
                && clipped.width() >= frame.width() / 3;
    }

    /**
     * When no full-width unoccluded band exists, only accept a fallback ROI if at least
     * 75% of its area is uncovered by our own overlay masks. Never pick an already-covered
     * paragraph as the reference ROI, because its pixels would be excluded or mismatched.
     */
    private static Box validUnoccludedFallback(Box frame, List<Box> coveredOverlays, Box fallback) {
        if (!validFallback(frame, fallback)) return null;
        Box clipped = fallback.intersect(frame);
        long area = (long) clipped.width() * clipped.height();
        if (area <= 0) return null;
        // A mask can overlap its neighbor. Count the union, not the sum of their areas.
        List<Box> masks = new ArrayList<>();
        java.util.TreeSet<Integer> edges = new java.util.TreeSet<>();
        for (Box overlay : coveredOverlays) {
            if (overlay == null) continue;
            Box overlap = clipped.intersect(overlay);
            if (overlap == null) continue;
            if ((long) overlap.width() * overlap.height() * 4 > area) return null;
            masks.add(overlap);
            edges.add(overlap.top);
            edges.add(overlap.bottom);
        }
        masks.sort(Comparator.comparingInt(Box::left));
        long coveredArea = 0;
        int top = clipped.top;
        for (int bottom : edges) {
            int right = clipped.left;
            for (Box mask : masks) {
                if (mask.top > top || mask.bottom <= top || mask.right <= right) continue;
                coveredArea += (long) (mask.right - Math.max(right, mask.left)) * (bottom - top);
                if (coveredArea * 4 > area) return null;
                right = mask.right;
            }
            top = bottom;
        }
        return clipped;
    }

    /**
     * Pack overlay rectangles into low-resolution grid coordinates [l0, t0, r0, b0, ...]
     * padded by 1 grid cell so edge-derivative kernels do not straddle mask boundaries.
     */
    static int[] toExcludedGrid(Box frame, List<Box> coveredOverlays, int gridWidth, int gridHeight) {
        if (frame == null || frame.empty() || coveredOverlays == null || coveredOverlays.isEmpty()
                || gridWidth <= 0 || gridHeight <= 0) {
            return null;
        }
        int fw = frame.width(), fh = frame.height();
        int[] packed = new int[coveredOverlays.size() * 4];
        int count = 0;
        for (Box overlay : coveredOverlays) {
            if (overlay == null) continue;
            Box clipped = overlay.intersect(frame);
            if (clipped == null) continue;
            int l = Math.max(0, (clipped.left - frame.left) * gridWidth / fw - 1);
            int t = Math.max(0, (clipped.top - frame.top) * gridHeight / fh - 1);
            int r = Math.min(gridWidth, ((clipped.right - frame.left) * gridWidth + fw - 1) / fw + 1);
            int b = Math.min(gridHeight, ((clipped.bottom - frame.top) * gridHeight + fh - 1) / fh + 1);
            if (r > l && b > t) {
                packed[count++] = l;
                packed[count++] = t;
                packed[count++] = r;
                packed[count++] = b;
            }
        }
        if (count == 0) return null;
        return count == packed.length ? packed : java.util.Arrays.copyOf(packed, count);
    }

    private ShareCalibration() {}
}
