package com.suix.reader;

import java.util.Arrays;

final class FlowConsensus {
    static Integer vertical(double[] dy, int[] bands, int n) {
        if (n < 10) return null;
        double[] ordered = Arrays.copyOf(dy, n);
        Arrays.sort(ordered);
        double median = ordered[n / 2];
        if (!Double.isFinite(median) || Math.abs(median) > 12) return null;
        int count = 0, locations = 0;
        for (int i = 0; i < n; i++) if (Math.abs(dy[i] - median) <= 0.85) {
            count++;
            locations |= bands[i];
        }
        return count >= 10 && count * 4 >= n * 3 && (locations & 3) == 3
                && Integer.bitCount(locations & 28) >= 2 ? (int) Math.round(median) : null;
    }
}
