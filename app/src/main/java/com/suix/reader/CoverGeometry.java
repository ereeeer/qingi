package com.suix.reader;

final class CoverGeometry {
    record Span(int start, int end) {}

    /** Cover the whole tracked rectangle, plus a little padding so scroll seams do not show the original. */
    static void padToBounds(android.graphics.Rect mask, int left, int top, int right, int bottom, int pad) {
        if (pad < 0) pad = 0;
        mask.left = Math.min(mask.left, left) - pad;
        mask.top = Math.min(mask.top, top) - pad;
        mask.right = Math.max(mask.right, right) + pad;
        mask.bottom = Math.max(mask.bottom, bottom) + pad;
    }

    static boolean bothEdgesClipped(int top, int bottom, int clipTop, int clipBottom) {
        return Math.abs((long) top - clipTop) <= 1 && Math.abs((long) bottom - clipBottom) <= 1;
    }

    static Span verticalPlacement(int priorTop, int priorBottom, int top, int bottom, int clipTop, int clipBottom) {
        // A provider reporting only the viewport has supplied no new paragraph origin.
        if (priorTop <= clipTop && priorBottom >= clipBottom && bothEdgesClipped(top, bottom, clipTop, clipBottom)) {
            return new Span(priorTop, priorBottom);
        }
        return paragraphSpan(priorBottom - priorTop, top, bottom, clipTop, clipBottom);
    }

    /** Recover the paragraph extent when accessibility only reports its visible part. */
    static Span paragraphSpan(int previousExtent, int start, int end, int clipStart, int clipEnd) {
        if (previousExtent <= (long) end - start) return new Span(start, end);
        boolean leadingClipped = Math.abs(start - clipStart) <= 1;
        boolean trailingClipped = Math.abs(end - clipEnd) <= 1;
        if (leadingClipped && !trailingClipped && (long) end - previousExtent >= Integer.MIN_VALUE) {
            return new Span(end - previousExtent, end);
        }
        if (trailingClipped && !leadingClipped && (long) start + previousExtent <= Integer.MAX_VALUE) {
            return new Span(start, start + previousExtent);
        }
        return new Span(start, end);
    }

    static int rowSpacing(int paragraphHeight, int textHeight, int rows, float textSize) {
        if (rows < 2 || textHeight >= paragraphHeight) return 0;
        return Math.min((paragraphHeight - textHeight) / (rows - 1), Math.round(textSize * 0.65f));
    }

    // Controls on opposite sides must share the same row (at least half the shorter height).
    static int toolbarBottom(int aTop, int aBottom, int bTop, int bBottom) {
        int overlap = Math.min(aBottom, bBottom) - Math.max(aTop, bTop);
        return overlap > 0 && overlap * 2 >= Math.min(aBottom - aTop, bBottom - bTop)
                ? Math.max(aBottom, bBottom) : Integer.MIN_VALUE;
    }

    /** Free space beneath this column ends at the nearest neighboring paragraph. */
    static int overflowBottom(int left, int right, int bottom, int otherLeft, int otherRight,
                              int otherTop, int otherBottom, int limit) {
        if (otherBottom <= bottom || otherRight <= left || otherLeft >= right) return limit;
        return Math.min(limit, Math.max(bottom, otherTop));
    }

    static boolean acceptsTraversal(long previous, long candidate, boolean moving,
                                    boolean refreshed, boolean samePosition) {
        return candidate > previous && !moving && (!refreshed || samePosition);
    }

    /** Tracks the source sample that placed a paragraph, including placement by its scroll container. */
    static final class Placement {
        private long at;
        private boolean live;

        Placement(long initial) { at = initial; }
        boolean accepts(long started) { return started >= at; }
        void observed(long started) { at = Math.max(at, started); live = true; }
        void scanned(long acquired) { at = Math.max(at, acquired); }
        boolean acceptsScan(long acquired, boolean moving, boolean samePosition) {
            return acceptsTraversal(at, acquired, moving, live, samePosition);
        }
        boolean live() { return live; }
        long timestamp() { return at; }
    }

    static final class Claims {
        private int[] rectangles = new int[0];
        private int end;

        void reset(int capacity) {
            end = 0;
            if (rectangles.length < capacity * 4) rectangles = new int[capacity * 4];
        }

        boolean claim(int left, int top, int right, int bottom) {
            if (right <= left || bottom <= top) return false;
            for (int i = 0; i < end; i += 4) {
                int width = Math.min(right, rectangles[i + 2]) - Math.max(left, rectangles[i]);
                int height = Math.min(bottom, rectangles[i + 3]) - Math.max(top, rectangles[i + 1]);
                if (width <= 0 || height <= 0) continue;
                long area = (long) (right - left) * (bottom - top);
                long otherArea = (long) (rectangles[i + 2] - rectangles[i])
                        * (rectangles[i + 3] - rectangles[i + 1]);
                // Accessibility often reports a text wrapper as well as its children.
                // Adjacent line boxes, on the other hand, can legitimately share an edge pixel.
                if (2L * width * height >= Math.min(area, otherArea)) return false;
            }
            rectangles[end++] = left;
            rectangles[end++] = top;
            rectangles[end++] = right;
            rectangles[end++] = bottom;
            return true;
        }
    }

    static boolean completeGlyphCoverage(CharSequence source, int coordinates,
                                         java.util.function.IntPredicate hasBounds) {
        if (coordinates != source.length()) return false;
        boolean hasInk = false;
        for (int i = 0; i < source.length(); i++) {
            if (Character.isWhitespace(source.charAt(i))) continue;
            if (!hasBounds.test(i)) return false;
            hasInk = true;
        }
        return hasInk;
    }
}
