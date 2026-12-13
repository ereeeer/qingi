package com.suix.reader;

/** Short, render-only history; absolute positions remain owned by accessibility. */
final class VisualTrail {
    static final long MS = 1_000_000L;
    private final long[] time = new long[9];
    private final float[] y = new float[9];
    private int count;

    // Image timestamps can be MONOTONIC while accessibility uses BOOTTIME.
    // Convert only when one of the clock readings can account for a recent image.
    static long captureTime(long stamp, long elapsed, long monotonic) {
        if (ScrollFollow.current(stamp, elapsed, 90)) return stamp;
        if (ScrollFollow.current(stamp, monotonic, 90)) return elapsed - (monotonic - stamp);
        return 0;
    }

    private long paintedAt;

    void clear() { count = 0; paintedAt = 0; }

    // A motion hint may be accepted yet never pass the placement and clipping gates.
    // Only a rendered correction for the whole visible group may relax polling.
    void rendered(int visible, int followed) {
        paintedAt = visible > 0 && visible == followed ? latestAt() : 0;
    }

    boolean supportsPolling(long now) {
        return paintedAt == latestAt() && fresh(now) && ScrollFollow.current(paintedAt, now, 16);
    }

    void add(long from, long to, float dy) {
        if (from <= 0 || to <= from || to - from > 65 * MS || !Float.isFinite(dy)) { clear(); return; }
        if (count == 0 || time[count - 1] != from) {
            clear(); time[0] = from; y[0] = 0; count = 1;
        }
        if (count == time.length) {
            System.arraycopy(time, 1, time, 0, count - 1);
            System.arraycopy(y, 1, y, 0, count - 1);
            count--;
        }
        time[count] = to;
        y[count] = y[count - 1] + dy;
        count++;
    }

    long latestAt() { return count == 0 ? 0 : time[count - 1]; }

    boolean fresh(long now) { return count > 1 && ScrollFollow.current(time[count-1], now, 55); }

    static final int UNTRACKED = Integer.MIN_VALUE;

    int displacement(long anchoredAt, long now) {
        int shift = trackedDisplacement(anchoredAt, now);
        return shift == UNTRACKED ? 0 : shift;
    }

    int trackedDisplacement(long anchoredAt, long now) {
        if (!fresh(now) || anchoredAt < time[0] || !ScrollFollow.current(anchoredAt, now, 70)
                || anchoredAt > time[count - 1]) return UNTRACKED;
        if (anchoredAt == time[count - 1]) return 0;
        for (int i = 1; i < count; i++) if (anchoredAt <= time[i]) {
            float ratio = (float) (anchoredAt - time[i-1]) / (time[i] - time[i-1]);
            float at = y[i-1] + ratio * (y[i] - y[i-1]);
            int corrected = Math.round(y[count - 1] - at);
            return Math.abs(corrected) <= 100 ? corrected : UNTRACKED;
        }
        return UNTRACKED;
    }
}
