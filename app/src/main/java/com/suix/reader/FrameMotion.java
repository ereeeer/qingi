package com.suix.reader;

/** Detects vertical scrolling common to several parts of a sampled grayscale frame. */
final class FrameMotion {
    static final int WIDTH = 48;
    static final int HEIGHT = 96;
    private static final int SAMPLES_PER_BAND = 32 * 6;

    static boolean scrolls(byte[] before, byte[] after) {
        int[] shifts = new int[3];
        for (int band = 0; band < shifts.length; band++) {
            shifts[band] = bestShift(before, after, band);
            for (int other = 0; other < band; other++) {
                if (shifts[band] != 0 && Integer.signum(shifts[band]) == Integer.signum(shifts[other])
                        && Math.abs(shifts[band] - shifts[other]) <= 1) return true;
            }
        }
        return false;
    }

    private static int bestShift(byte[] before, byte[] after, int band) {
        int best = Integer.MAX_VALUE;
        int runnerUp = Integer.MAX_VALUE;
        int still = 0;
        int shift = 0;
        for (int dy = -12; dy <= 12; dy++) {
            int error = 0;
            for (int y = 16; y < HEIGHT - 16; y += 2) {
                for (int x = 3 + band * 15; x < 15 + band * 15; x += 2) {
                    int oldValue = before[y * WIDTH + x] & 255;
                    int newValue = after[(y + dy) * WIDTH + x] & 255;
                    error += Math.abs(oldValue - newValue);
                }
            }
            if (dy == 0) still = error;
            if (error < best) {
                runnerUp = best;
                best = error;
                shift = dy;
            } else {
                runnerUp = Math.min(runnerUp, error);
            }
        }
        if (still <= SAMPLES_PER_BAND * 5 || best * 2 >= still || runnerUp - best <= SAMPLES_PER_BAND) return 0;
        return shift;
    }
}
