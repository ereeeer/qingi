package com.suix.reader;

/** A reading lane supported by two other visible, same-container paragraphs. */
final class OriginalColumn {
    private int greatestRight = Integer.MIN_VALUE, secondRight = Integer.MIN_VALUE;

    void peer(int sourceLeft, int peerLeft, int peerRight, int alignmentSlop) {
        if (peerRight <= peerLeft || Math.abs((long) sourceLeft - peerLeft) > alignmentSlop) return;
        if (peerRight >= greatestRight) {
            secondRight = greatestRight;
            greatestRight = peerRight;
        } else if (peerRight > secondRight) {
            secondRight = peerRight;
        }
    }

    int supportedRight(int sourceRight, int safeRight, int maxExtension) {
        if (secondRight <= sourceRight) return sourceRight;
        return Math.max(sourceRight, Math.min(Math.min(secondRight, safeRight), sourceRight + maxExtension));
    }

    static int translationTop(int originalTop, int measuredInkInset, float sourceLineHeight, int firstInkOffset) {
        int inset = Math.max(0, Math.min(measuredInkInset, Math.round(sourceLineHeight * 0.60f)));
        return originalTop + inset - Math.max(0, firstInkOffset);
    }

    static boolean mayExtendMask(boolean imageText, int sourceCharacters, int measuredLines,
                                 int paragraphHeight, float sourceLineHeight) {
        return !imageText && (measuredLines >= 2 || sourceCharacters >= 56
                && sourceLineHeight > 0 && paragraphHeight >= sourceLineHeight * 1.6f);
    }
}
