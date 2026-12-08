package com.suix.reader;

/** Both window snapshots and MediaProjection use the same small pixel grid. */
final class FrameSampling {
    static int rasterSize(int side, int other) {
        return Math.max(1, (int)Math.round(side * (512.0 / Math.max(side,other))));
    }

    static int center(int cell, int pixels, int samples) {
        return (int)(((2L*cell+1)*pixels)/(2L*samples));
    }

    static byte shade(int red, int green, int blue) {
        return (byte)((red + 2*green + blue) / 4);
    }

    static boolean sameAspect(int aw, int ah, int bw, int bh) {
        if (aw <= 0 || ah <= 0 || bw <= 0 || bh <= 0) return false;
        long a=(long)aw*bh, b=(long)bw*ah;
        // Allow rescaling but reject status-bar/letterbox crop, rotation and wonky fitting.
        return Math.abs(a-b) <= Math.max(a,b) / 250;
    }
}
