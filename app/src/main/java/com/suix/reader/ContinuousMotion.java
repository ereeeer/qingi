package com.suix.reader;

/** Small grayscale patches vote on the displacement between two actual frames. */
final class ContinuousMotion {
    static final int WIDTH = 64, HEIGHT = 176, RANGE = 24;
    record Step(int rows, int votes) {}

    static Step measure(byte[] from, byte[] to) {
        return measure(from, to, null);
    }

    static Step measure(byte[] from, byte[] to, int[] excludedRects) {
        if (from == null || to == null || from.length != WIDTH * HEIGHT || to.length != from.length) return null;
        int[] votes = new int[RANGE * 2 + 1];
        int[] rowStarts = excludedRects == null ? new int[]{31, 68, 105} : new int[]{26, 60, 94, 128};
        for (int col = 0; col < 3; col++) for (int sy : rowStarts) {
            int sx = 4 + col * 19;
            int texture = 0;
            for (int y = sy; y < sy + 22; y += 2) for (int x = sx; x < sx + 15; x += 2)
                if (Math.abs(edge(from, x, y)) > 16) texture++;
            if (texture < 11) continue;
            int first = Integer.MAX_VALUE, second = Integer.MAX_VALUE, still = Integer.MAX_VALUE, offset = 0;
            int[] scores = new int[votes.length];
            java.util.Arrays.fill(scores, Integer.MAX_VALUE);
            for (int dy = -RANGE; dy <= RANGE; dy++) {
                int cost = 0, used = 0, usedTex = 0, total = 0;
                for (int y = sy; y < sy + 22; y += 2) for (int x = sx; x < sx + 15; x += 2) {
                    total++;
                    if (excludedRects != null && isExcluded(x, y + dy, excludedRects)) continue;
                    int e = edge(from, x, y);
                    if (Math.abs(e) > 16) usedTex++;
                    cost += Math.abs(e - edge(to, x, y + dy));
                    used++;
                }
                if (excludedRects != null && (used * 10 < total * 6 || usedTex < 11)) continue;
                int normalized = used == total ? cost : (int) ((long) cost * total / used);
                scores[dy + RANGE] = normalized;
                if (dy == 0) still = normalized;
                if (normalized < first) { first = normalized; offset = dy; }
            }
            if (first == Integer.MAX_VALUE) continue;
            for (int j = -RANGE; j <= RANGE; j++) if (Math.abs(j - offset) >= 2)
                second = Math.min(second, scores[j + RANGE]);
            if (second == Integer.MAX_VALUE) continue;
            // Reject stationary overlays, aliasing from repeated lines and near ties.
            if (offset == 0 && first <= texture * 12 && second - first > texture * 9) votes[RANGE]++;
            else if (offset != 0 && (still == Integer.MAX_VALUE || first * 100L < still * 65L)
                    && second - first >= texture * 6 && first <= texture * 75) votes[offset + RANGE]++;
        }
        int best = 0, winner = 0, runnerUp = 0;
        for (int dy = -RANGE; dy <= RANGE; dy++) {
            int v = clustered(votes, dy);
            if (v > best || v == best && votes[dy + RANGE] > votes[winner + RANGE]) { best = v; winner = dy; }
        }
        for (int dy = -RANGE; dy <= RANGE; dy++) if (Math.abs(dy - winner) > 2)
            runnerUp = Math.max(runnerUp, clustered(votes, dy));
        return best >= 3 && best > runnerUp && votes[winner + RANGE] > 0 ? new Step(winner, best) : null;
    }

    private static int clustered(int[] votes, int dy) {
        int i = dy + RANGE;
        if (dy == 0) return votes[i];
        return votes[i] + (i > 0 && dy != 1 ? votes[i-1] : 0)
                + (i < votes.length-1 && dy != -1 ? votes[i+1] : 0);
    }

    private static int edge(byte[] pixels, int x, int y) {
        return (pixels[y * WIDTH + x + 1] & 255) - (pixels[y * WIDTH + x - 1] & 255);
    }

    // Identity test against accessibility's target-only image. Weak/blank images
    // are not allowed to establish a stream as a source of coordinates.
    static boolean sameSource(byte[] ref, byte[] frame) {
        return sameSource(ref, frame, null);
    }

    static boolean sameSource(byte[] ref, byte[] frame, int[] excludedRects) {
        return sameSource(ref, frame, 5, 24, WIDTH - 5, HEIGHT - 24, excludedRects);
    }

    static boolean sameSource(byte[] ref, byte[] frame, int x0, int y0, int x1, int y1) {
        return alignedSource(ref, frame, x0, y0, x1, y1, 0, null);
    }

    static boolean sameSource(byte[] ref, byte[] frame, int x0, int y0, int x1, int y1, int[] excludedRects) {
        return alignedSource(ref, frame, x0, y0, x1, y1, 0, excludedRects);
    }

    // Reference and projection frames arrive asynchronously. Require a
    // distinct multi-patch vote and the same offset in both identity checks.
    // The offset is only for matching, never a scroll command.
    static boolean shiftedSource(byte[] ref, byte[] frame, int l, int t, int r, int b) {
        return shiftedSource(ref, frame, l, t, r, b, null);
    }

    static boolean shiftedSource(byte[] ref, byte[] frame, int l, int t, int r, int b, int[] excludedRects) {
        Step step = measure(ref, frame, excludedRects);
        if (step == null || step.rows() == 0 || step.votes() < 4) return false;
        int dy = step.rows();
        if (t + dy < 0 || b + dy > HEIGHT) return false;
        return alignedSource(ref, frame, 5, 24, WIDTH - 5, HEIGHT - 24, dy, excludedRects)
                && alignedSource(ref, frame, l, t, r, b, dy, excludedRects);
    }

    private static boolean isExcluded(int x, int y, int[] excludedRects) {
        for (int i = 0; i + 3 < excludedRects.length; i += 4) {
            if (x >= excludedRects[i] && x < excludedRects[i + 2]
                    && y >= excludedRects[i + 1] && y < excludedRects[i + 3]) {
                return true;
            }
        }
        return false;
    }

    private static boolean alignedSource(byte[] ref, byte[] frame, int x0, int y0, int x1, int y1,
                                         int dy, int[] excludedRects) {
        if (ref == null || frame == null || ref.length != WIDTH * HEIGHT || frame.length != ref.length) return false;
        int textured = 0, agreement = 0, wrong = 0;
        for (int y = Math.max(1, y0); y < Math.min(HEIGHT - 1, y1); y += 2) {
            int fy = y + dy;
            if (fy < 1 || fy >= HEIGHT - 1) continue;
            for (int x = Math.max(1, x0); x < Math.min(WIDTH - 1, x1); x += 2) {
                if (excludedRects != null && (isExcluded(x, y, excludedRects)
                        || (dy != 0 && isExcluded(x, fy, excludedRects)))) continue;
                int a = edge(ref, x, y), b = edge(frame, x, fy);
                if (Math.max(Math.abs(a), Math.abs(b)) < 30) continue;
                textured++;
                if (Integer.signum(a) == Integer.signum(b) && Math.abs(a - b) <= 72) agreement++;
                if (Math.abs(a - b) > 80) wrong++;
            }
        }
        return textured >= 40 && agreement * 100 >= textured * 73 && wrong * 100 <= textured * 24;
    }
}
