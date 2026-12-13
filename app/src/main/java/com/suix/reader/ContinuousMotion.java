package com.suix.reader;

/** Small grayscale patches vote on the displacement between two actual frames. */
final class ContinuousMotion {
    static final int WIDTH = 64, HEIGHT = 176, RANGE = 24;
    record Step(int rows, int votes) {}

    static Step measure(byte[] from, byte[] to) {
        if (from == null || to == null || from.length != WIDTH * HEIGHT || to.length != from.length) return null;
        int[] votes = new int[RANGE * 2 + 1];
        for (int col = 0; col < 3; col++) for (int row = 0; row < 3; row++) {
            int sx = 4 + col * 19, sy = 31 + row * 37;
            int texture = 0;
            for (int y = sy; y < sy + 22; y += 2) for (int x = sx; x < sx + 15; x += 2)
                if (Math.abs(edge(from, x, y)) > 16) texture++;
            if (texture < 11) continue;
            int first = Integer.MAX_VALUE, second = Integer.MAX_VALUE, still = 0, offset = 0;
            int[] scores = new int[votes.length];
            for (int dy = -RANGE; dy <= RANGE; dy++) {
                int cost = 0;
                for (int y = sy; y < sy + 22; y += 2) for (int x = sx; x < sx + 15; x += 2)
                    cost += Math.abs(edge(from, x, y) - edge(to, x, y + dy));
                scores[dy + RANGE] = cost;
                if (dy == 0) still = cost;
                if (cost < first) { first = cost; offset = dy; }
            }
            for (int j = -RANGE; j <= RANGE; j++) if (Math.abs(j - offset) >= 2)
                second = Math.min(second, scores[j + RANGE]);
            // Reject stationary overlays, aliasing from repeated lines and near ties.
            if (offset == 0 && first <= texture * 12 && second - first > texture * 9) votes[RANGE]++;
            else if (offset != 0 && first * 100L < still * 65L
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
        return sameSource(ref, frame, 5, 24, WIDTH - 5, HEIGHT - 24);
    }

    static boolean sameSource(byte[] ref, byte[] frame, int x0, int y0, int x1, int y1) {
        return alignedSource(ref, frame, x0, y0, x1, y1, 0);
    }

    // Reference and projection frames arrive asynchronously. Require a
    // distinct multi-patch vote and the same offset in both identity checks.
    // The offset is only for matching, never a scroll command.
    static boolean shiftedSource(byte[] ref, byte[] frame, int l, int t, int r, int b) {
        Step step = measure(ref, frame);
        if (step == null || step.rows() == 0 || step.votes() < 4) return false;
        int dy = step.rows();
        if (t + dy < 0 || b + dy > HEIGHT) return false;
        return alignedSource(ref, frame, 5, 24, WIDTH - 5, HEIGHT - 24, dy)
                && alignedSource(ref, frame, l, t, r, b, dy);
    }

    private static boolean alignedSource(byte[] ref, byte[] frame, int x0, int y0, int x1, int y1, int dy) {
        if (ref == null || frame == null || ref.length != WIDTH * HEIGHT || frame.length != ref.length) return false;
        int textured = 0, agreement = 0, wrong = 0;
        for (int y = Math.max(1,y0); y < Math.min(HEIGHT-1,y1); y += 2) for (int x = Math.max(1,x0); x < Math.min(WIDTH-1,x1); x += 2) {
            int a = edge(ref, x, y), b = edge(frame, x, y + dy);
            if (Math.max(Math.abs(a), Math.abs(b)) < 30) continue;
            textured++;
            if (Integer.signum(a) == Integer.signum(b) && Math.abs(a - b) <= 72) agreement++;
            if (Math.abs(a - b) > 80) wrong++;
        }
        return textured >= 40 && agreement * 100 >= textured * 73 && wrong * 100 <= textured * 24;
    }
}
