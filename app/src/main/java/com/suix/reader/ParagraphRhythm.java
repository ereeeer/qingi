package com.suix.reader;

/** Reflows only translated reading runs; the underlying app and its masks never move. */
final class ParagraphRhythm {
    static final int SEPARATE = Integer.MIN_VALUE;
    private static final java.util.regex.Pattern EXTRA_BLANKS =
            java.util.regex.Pattern.compile("\n[ \t]*\n(?:[ \t]*\n)+");

    static String normalizeBlankLines(String text) {
        if (text.indexOf('\n') < 0 && text.indexOf('\r') < 0) return text;
        return EXTRA_BLANKS.matcher(text.replace("\r\n", "\n").replace('\r', '\n')).replaceAll("\n\n");
    }

    static boolean sameLane(int leftA, int rightA, int leftB, int rightB, int tolerance) {
        int smaller = Math.min(rightA - leftA, rightB - leftB);
        int overlap = Math.min(rightA, rightB) - Math.max(leftA, leftB);
        return smaller > 0 && Math.abs((long) leftA - leftB) <= tolerance
                && (long) overlap * 5 >= (long) smaller * 4;
    }

    static int oneLineOffset(int previousInkBottom, int linePitch, int originInkTop, int originInkBottom,
                             int visibleTop, int visibleBottom, int maxPositive) {
        if (linePitch <= 0 || originInkBottom <= originInkTop || visibleBottom <= visibleTop) return SEPARATE;
        long target = (long) previousInkBottom + linePitch;
        long offset = target - originInkTop;
        long end = originInkBottom + offset;
        if (offset < -(visibleBottom - visibleTop) || offset > maxPositive || target < visibleTop || end > visibleBottom)
            return SEPARATE;
        return (int) offset;
    }

    // Use a real, visible source end, not the bottom edge of the viewport.
    static int bottomOffset(int layoutBottom, int lastInkBottom, int nativeBottom,
                            int measuredBottomInset, int visibleBottom, int pitch) {
        if (pitch <= 0 || lastInkBottom > layoutBottom || nativeBottom >= visibleBottom
                || (long) visibleBottom - nativeBottom < Math.max(2, pitch / 3)) return 0;
        int inset = Math.max(0, Math.min(measuredBottomInset, pitch / 2));
        long gap = Math.min((long) nativeBottom - layoutBottom, (long) nativeBottom - inset - lastInkBottom);
        return gap >= Math.max(2, pitch / 4) ? (int) gap : 0;
    }

    /**
     * While the page is moving, or has just stopped, the translation stays on the mask.
     * Walking the paragraph gap across frames is the creep seen after every fling.
     */
    static int weldedOffset(boolean holdOnMask, int current, int rhythmShift, int settleStep) {
        if (holdOnMask) return 0;
        int target = rhythmShift == SEPARATE ? 0 : rhythmShift;
        return easedShift(current, target, settleStep);
    }

    /** Move toward the new paragraph gap a little each frame so a blocked jump does not snap. */
    static int easedShift(int previous, int target, int maxStep) {
        if (target == SEPARATE) target = 0;
        if (maxStep < 1) maxStep = 1;
        int delta = target - previous;
        if (Math.abs(delta) <= maxStep) return target;
        return previous + Integer.signum(delta) * maxStep;
    }

    static boolean nearOriginal(int displacement, int pitch) {
        // A neighboring patch may disappear in one frame. Never leave this
        // paragraph far from its native anchor where that would snap it back.
        return pitch > 0 && Math.abs((long) displacement) <= Math.max(1, pitch / 3);
    }

    static boolean canRetain(int offset, int previousBottomFromThis, int nativeTop, int inkTop, int inkBottom,
                             int currentHeight, int recordedHeight, int clipTop, int clipBottom, int epsilon) {
        return offset != 0 && recordedHeight == currentHeight
                && (long) nativeTop + previousBottomFromThis <= (long) clipTop + epsilon
                && (long) inkBottom + offset > clipTop && (long) inkTop + offset < clipBottom;
    }
}
