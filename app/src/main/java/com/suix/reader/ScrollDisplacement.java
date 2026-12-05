package com.suix.reader;

/** Keeps event displacement and the measured coordinate origin in the same screen space. */
final class ScrollDisplacement {
    private final Axis horizontal = new Axis();
    private final Axis vertical = new Axis();
    private long lastEvent = -1;
    private long baselineTime = -1;
    private ScrollMath events = new ScrollMath();
    private float x, y;

    ScrollMath.Shift read(int dx, int dy, int scrollX, int scrollY, int width, int height, long time) {
        if (time < lastEvent) return ScrollMath.Shift.ZERO;
        boolean newGesture = lastEvent < 0 || time - lastEvent >= ScrollMath.SETTLE_MS;
        lastEvent = time;
        int resolvedX = horizontal.read(dx, scrollX, width, newGesture);
        int resolvedY = vertical.read(dy, scrollY, height, newGesture);
        if (time <= baselineTime) return ScrollMath.Shift.ZERO;
        return new ScrollMath.Shift(-(long) resolvedX, -(long) resolvedY);
    }

    void move(ScrollMath.Shift delta, long time) {
        if (time <= baselineTime || delta.x() == 0 && delta.y() == 0) return;
        x += delta.x();
        y += delta.y();
        events.addDisplacement(time, delta, x, y);
    }

    ScrollDisplacement() {
        events.add(new ScrollMath.Point(0, 0, 0));
    }

    void rebase(long sampledAt) {
        baselineTime = sampledAt;
        x = y = 0;
        events = new ScrollMath();
        events.add(new ScrollMath.Point(sampledAt, 0, 0));
    }

    ScrollMath.Shift offset() { return new ScrollMath.Shift(x, y); }

    ScrollMath.Shift at(long time) {
        ScrollMath.Shift later = events.offsetAfter(time);
        return new ScrollMath.Shift(x - later.x(), y - later.y());
    }

    private static final class Axis {
        private int previous = -1;
        private boolean relative;

        int read(int delta, int absolute, int extent, boolean newGesture) {
            long change = previous >= 0 && absolute >= 0 ? (long) absolute - previous : 0;
            previous = absolute;
            if (newGesture && relative && (delta == -1 || delta == 0)) {
                relative = false;
                // The first absolute observation after a pause can acknowledge the previous drag.
                return delta == -1 && change == -1 ? -1 : 0;
            }
            if (delta != 0 && delta != -1) relative = true;
            if (relative) {
                if (delta != -1) return delta;
                // Android also uses -1 for an unavailable delta. A matching absolute step
                // disambiguates an actual one-pixel movement. Otherwise start a fresh baseline.
                if (change == -1) return -1;
                relative = false;
                return 0;
            }
            return Math.abs(change) < extent ? (int) change : 0;
        }
    }
}
