package com.suix.reader;

/** Short-lived luminance features, never a stored screenshot. */
final class VisualAnchor {
    private static final int COLUMNS = 32, ROWS = 24;
    static final int RANGE = 640;
    static final long MAX_MS = 100, LOCK_MS = 700;
    interface Gray { int at(int x, int y); }
    record Sample(int left, int top, int width, int height, int paragraphTop, int paragraphHeight, byte[] values) {}
    record Match(int top, int cost) {}

    static Sample sample(Gray image, int left, int top, int width, int height, int paragraphTop, int paragraphHeight) {
        if (width < 70 || height < 58) return null;
        byte[] values = new byte[COLUMNS * ROWS];
        int texture = 0, total = 0;
        for (int i = 0; i < values.length; i++) {
            int x = i % COLUMNS, y = i / COLUMNS;
            int a = image.at(left + x * width / COLUMNS, top + y * height / ROWS);
            values[i] = (byte) a;
            if (x != 0) {
                int edge = Math.abs(a - (values[i - 1] & 255));
                if (edge >= 24) { texture++; total += edge; }
            }
        }
        return texture >= 42 && total >= 2300 ? new Sample(left, top, width, height, paragraphTop, paragraphHeight, values) : null;
    }

    static Match find(Sample ref, Gray image, int predictedParagraphTop, int minY, int maxY) {
        int inset = ref.top - ref.paragraphTop;
        int low = Math.max(minY, predictedParagraphTop + inset - RANGE);
        int high = Math.min(maxY - ref.height, predictedParagraphTop + inset + RANGE);
        if (low > high) return null;
        int best = Integer.MAX_VALUE, yBest = low;
        int[] scores = new int[high - low + 1];
        for (int pos = low; pos <= high; pos++) {
            int sum = 0;
            for (int i = 0; i < ref.values.length; i++) {
                int value = image.at(ref.left + (i % COLUMNS) * ref.width / COLUMNS,
                        pos + (i / COLUMNS) * ref.height / ROWS);
                sum += Math.abs(value - (ref.values[i] & 255));
            }
            scores[pos - low] = sum;
            if (sum < best) { best = sum; yBest = pos; }
        }
        int next = Integer.MAX_VALUE;
        for (int pos = low; pos <= high; pos++) if (Math.abs(pos - yBest) > 5)
            next = Math.min(next, scores[pos - low]);
        if (best > 9 * ref.values.length || (long) next - best < 4L * ref.values.length) return null;
        return new Match(yBest - inset, best / ref.values.length);
    }

    static boolean movingMatch(int displacement, boolean agreesWithPeer) {
        return Math.abs((long) displacement) <= 48 || agreesWithPeer;
    }

    static boolean current(long at, int appliedSequence, int sequence, long now, boolean moving) {
        return appliedSequence == sequence && ScrollFollow.current(at, now, moving ? MAX_MS : LOCK_MS);
    }

    static boolean blocks(long at, int appliedSequence, int sequence, long now, int correctedTop,
                          int candidateTop, boolean moving) {
        return current(at, appliedSequence, sequence, now, moving)
                && Math.abs((long) correctedTop - candidateTop) > 12;
    }
}
