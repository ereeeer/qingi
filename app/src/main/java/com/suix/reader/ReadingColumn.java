package com.suix.reader;

/** Horizontal layout only: the original mask keeps its independently measured rectangle. */
final class ReadingColumn {
    record Span(int left, int right) {
        int width() { return Math.max(0, right - left); }
        boolean contains(Span other) { return left <= other.left && right >= other.right; }
    }

    static Span wider(Span source, Span safe, int alignment, int extra) {
        int left = Math.max(source.left, safe.left), right = Math.min(source.right, safe.right);
        if (right <= left) return new Span(left, left);
        int freeLeft = left - safe.left, freeRight = safe.right - right;
        int addLeft = alignment == 0 ? 0 : Math.min(freeLeft, alignment == 1 ? extra / 2 : extra);
        int addRight = alignment == 2 ? 0 : Math.min(freeRight, extra - addLeft);
        if (alignment == 1) addLeft = Math.min(freeLeft, extra - addRight);
        return new Span(left - addLeft, right + addRight);
    }

    static Span constrainForNeighbor(Span source, Span safe, int left, int right, int gap) {
        if (right <= source.left) return new Span(Math.max(safe.left, Math.min(source.left, right + gap)), safe.right);
        if (left >= source.right) return new Span(safe.left, Math.min(safe.right, Math.max(source.right, left - gap)));
        return safe;
    }

    static final class Memory {
        private Span held, candidate;
        private long candidateSince;
        boolean retained;

        Span choose(Span original, Span wanted, Span safe, boolean moving, long nanos) {
            retained = false;
            if (held == null || held.width() <= 0) return held = wanted;
            if (wanted.width() <= 0) return wanted;
            if (!safe.contains(held)) {
                // A newly visible adjacent column or a resized viewport wins immediately.
                candidate = null;
                return held = wanted;
            }
            if (close(held, wanted)) {
                candidate = null;
                retained = !held.equals(wanted);
                return held;
            }
            if (candidate == null || !close(candidate, wanted)) {
                candidate = wanted;
                candidateSince = nanos;
            } else if (nanos >= candidateSince + (moving ? 64_000_000L : 32_000_000L)) {
                candidate = null;
                return held = wanted;
            }
            if (overlap(held, original) * 2 < Math.min(original.width(), held.width())) {
                // Do not pin a paragraph in a different column during a genuine horizontal move.
                return new Span(wanted.left, wanted.left);
            }
            retained = true;
            return held;
        }

        private static boolean close(Span a, Span b) {
            return Math.abs((long) a.left - b.left) <= 6 && Math.abs((long) a.right - b.right) <= 10;
        }

        private static int overlap(Span a, Span b) {
            return Math.max(0, Math.min(a.right, b.right) - Math.max(a.left, b.left));
        }
    }
}
