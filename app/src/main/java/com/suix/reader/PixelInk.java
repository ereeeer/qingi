package com.suix.reader;

final class PixelInk {
    interface Pixels { int color(int x, int y); }

    record Shape(boolean present, float pitch, float glyphHeight, int ink, int alignment) {}

    static Shape analyze(Pixels pixels, int width, int height, int paper) {
        int cols = Math.min(38, width);
        int rows = Math.min(140, height);
        if (cols < 5 || rows < 5) return new Shape(false, 0, 0, paper, 0);
        int runs = 0, firstRun = -1, lastRun = -1, runStart = -1, totalRun = 0;
        int left = cols, right = -1, total = 0, strongest = 0, ink = paper;
        for (int y = 0; y <= rows; y++) {
            int marked = 0;
            if (y < rows) {
                for (int x = 0; x < cols; x++) {
                    int pixel = pixels.color((int) ((x + 0.5f) * width / cols),
                            (int) ((y + 0.5f) * height / rows));
                    int distance = ColorMatch.distance(pixel, paper);
                    if (distance < 47) continue;
                    marked++;
                    left = Math.min(left, x);
                    right = Math.max(right, x);
                    if (distance > strongest) {
                        strongest = distance;
                        ink = pixel;
                    }
                }
            }
            total += marked;
            if (marked >= Math.max(2, cols / 10)) {
                if (runStart < 0) runStart = y;
            } else if (runStart >= 0) {
                int length = y - runStart;
                if (length >= 2) {
                    if (firstRun < 0) firstRun = runStart;
                    lastRun = runStart;
                    totalRun += length;
                    runs++;
                }
                runStart = -1;
            }
        }
        boolean present = runs > 0 && total >= 9 && total * 10 < rows * cols * 7;
        float step = (float) height / rows;
        float glyph = runs == 0 ? 0 : totalRun * step / runs;
        float pitch = runs > 1 ? (lastRun - firstRun) * step / (runs - 1) : glyph * 1.32f;
        int leftGap = left;
        int rightGap = cols - 1 - right;
        int align = leftGap >= 3 && rightGap >= 3 && Math.abs(leftGap - rightGap) <= 2 ? 1
                : leftGap >= 4 && rightGap <= 1 ? 2 : 0;
        return new Shape(present, pitch, glyph, ink, align);
    }
}
