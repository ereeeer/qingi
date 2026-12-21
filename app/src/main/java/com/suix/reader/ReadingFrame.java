package com.suix.reader;

/** Layout without stretching the source app's scroll space or line-column width. */
final class ReadingFrame {
    static int extraLineSpacing(int originalPitch, int naturalPitch, int freeHeight, int lines) {
        if (naturalPitch <= 0 || lines < 2 || originalPitch <= naturalPitch || freeHeight <= 0) return 0;
        int readableCap = Math.round(naturalPitch * 0.40f);
        return Math.max(0, Math.min(Math.min(originalPitch - naturalPitch, readableCap), freeHeight / (lines - 1)));
    }

    // A short failure to draw (e.g. a clipped edge) must not reset line breaks.
    static boolean samePresentation(long paintedAt, long now) {
        return paintedAt > 0 && now >= paintedAt && now - paintedAt <= 500_000_000L;
    }

    static int inkHeight(int layoutHeight, int firstInk, int lastInk) {
        int ink = lastInk - firstInk;
        return ink > 0 && ink <= layoutHeight ? ink : layoutHeight;
    }

    static int layoutVariant(int available, int full, int compact, int tight, int excerpt) {
        if (full <= available) return 0;
        if (compact > 0 && compact <= available) return 1;
        if (tight > 0 && tight <= available) return 2;
        if (excerpt > 0 && excerpt <= available) return 3;
        // Prefer a prepared concise rendering over clipping the overflowing full text.
        if (excerpt > 0) return 3;
        return 0;
    }

    // Prefer retaining the selected size. Only borrow a small measured gap when
    // the full text then fits and one whole source line of whitespace remains.
    static int borrowForFullText(int pitch, int missing, int gap) {
        if (pitch <= 0 || missing <= 0 || missing > pitch / 2 || (long) gap - pitch < missing) return 0;
        return missing;
    }

    static boolean complexPaper(boolean gradient, int dominant, int samples, double edgeVariance) {
        // Interior glyphs shouldn't turn an ordinary page into a "photo".
        return !gradient && (dominant * 2 < samples || dominant * 3 < samples * 2 && edgeVariance >= 0.012);
    }

    static float compactTextSize(float selectedPx, float density, int scale, boolean tight) {
        boolean large = scale >= SettingsStore.DEFAULT_FONT_SCALE;
        float ratio = tight ? (large ? 0.84f : 0.72f) : (large ? 0.90f : 0.82f);
        float minimum = (tight ? 9.5f : 10.5f) * density;
        return Math.max(selectedPx * ratio, Math.min(selectedPx, minimum));
    }

    static int translationOrigin(int naturalY, int textHeight, int originalTop, int originalBottom,
                                 int visibleTop, int visibleBottom, boolean allowTail) {
        // With the original start offscreen, a short translation may already be entirely
        // above the clip while the last source lines are still visible. Only a real, visible
        // paragraph end may anchor the translation tail; never use the viewport edge as one.
        if (!allowTail || textHeight <= 0 || originalTop >= visibleTop || naturalY + textHeight > visibleTop
                || originalBottom <= visibleTop || originalBottom >= visibleBottom) return naturalY;
        return Math.max(naturalY, originalBottom - textHeight);
    }

    /** Reject a sliver at the scroll edge before obscuring the source paragraph. */
    static boolean readableBand(int inkTop, int inkBottom, int clipTop, int clipBottom) {
        long height = (long) inkBottom - inkTop;
        long shown = (long) Math.min(inkBottom, clipBottom) - Math.max(inkTop, clipTop);
        return height > 0 && shown > 0 && shown * 3 >= height * 2;
    }

    /** Bottom of the last whole line that fits. A cut line is omitted instead of drawing a broken glyph. */
    /** Don't paint a translation that is still a paragraph away from the source. */
    static boolean closeEnoughToPaint(int drawnTop, int measuredTop, int lineHeight) {
        int line = lineHeight > 0 ? lineHeight : 36;
        int limit = Math.max(72, line * 3);
        return Math.abs((long) drawnTop - measuredTop) <= limit;
    }

    /**
     * Bottom of the mask under a short source box. Follow the translation when it
     * needs more room, and close a short seam above the next paragraph so the
     * last English lines are not left in the gap. A far neighbor is not a seam.
     */
    static int extendedBottom(int boxBottom, int inkBottom, int neighborTop, int maxGap) {
        if (neighborTop <= boxBottom) return boxBottom;
        int wanted = Math.max(boxBottom, inkBottom);
        if (neighborTop - boxBottom <= maxGap) return neighborTop;
        return Math.min(wanted, neighborTop);
    }

    static int fullLineBottom(int firstTop, int pitch, int limit) {
        if (pitch <= 0 || limit <= firstTop) return firstTop;
        return firstTop + ((limit - firstTop) / pitch) * pitch;
    }

    /** Floor a partial lower edge to the layout's actual line boundary.
     * If the layout already fits, never drop its shorter final line. */
    static boolean needsLineCheck(int sourceBottom, int viewportBottom, int limit,
                                  int inkBottom, int textBottom) {
        // A paragraph continuing below the viewport is allowed to scroll through the edge.
        if (viewportBottom < sourceBottom && viewportBottom <= limit) return false;
        return inkBottom > limit || textBottom > limit;
    }

    static int paintBottom(int layoutTop, int layoutBottom, int availableBottom,
                           int crossingTop, int crossingBottom) {
        if (availableBottom >= layoutBottom) return layoutBottom;
        if (availableBottom <= layoutTop) return layoutTop;
        if (crossingBottom <= availableBottom) return availableBottom;
        return Math.max(layoutTop, Math.min(availableBottom, crossingTop));
    }

    static boolean hasVisibleTranslation(int top, int height, int clipTop, int clipBottom) {
        return height > 0 && clipTop < clipBottom && top < clipBottom && (long) top + height > clipTop;
    }
}
