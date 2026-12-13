package com.suix.reader;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;

/**
 * One screen-space displacement per scroll container. Only fresh measurements
 * move the targets. A draw can finish a measured step, never extend it.
 */
final class ScrollMotion {
    private static final long MS = 1_000_000L;
    static final int MAX_REMAINDER = 8;
    private final HashMap<Object, Page> pages = new HashMap<>();
    private long frame, now, framePeriod;

    static final class Row {
        private Page page;
        private long frame, seenAt;
        private int target, shown;
        private long at, pendingAt;
        private int measured, pendingError;
        private boolean joining, fresh, verified, stationaryRepair;
        private long directAt;
        private int directY;

        int shown() { return shown; }

        private boolean confirms(int error, boolean disputed) {
            if (!verified || at <= pendingAt || !ScrollFollow.current(pendingAt, at, ScrollMath.SETTLE_MS)
                    || Integer.signum(error) != Integer.signum(pendingError)) return false;
            long change = Math.abs((long) error - pendingError);
            // With no page consensus the paragraph itself may still be moving.
            // A second direct read can confirm it before the fling ends.
            return change <= 6 || disputed && plausible(change, at - pendingAt);
        }
    }

    private static final class Page {
        final ArrayList<Row> rows = new ArrayList<>();
        int[] steps = new int[8];
        long sampledAt, observedAt, remainderAt, duration;
        int remainder, direction, smallStep, trend;

        void resetTiming() {
            direction = remainder = smallStep = trend = 0;
        }

        // An isolated few-pixel sign change can be sampling noise. Keep the
        // absolute baseline so that even a 1 px/reading drag eventually passes.
        boolean noise(int step) {
            if (step == 0 || Math.abs(step) > 6 || direction != 0) {
                smallStep = trend = 0;
                return false;
            }
            if (step == smallStep) return false;
            if (step * smallStep <= 0 || Math.abs(step) < Math.abs(smallStep)) trend = 0;
            trend++;
            smallStep = step;
            return trend < 3;
        }

        void measure(int step, long at, long now, long period) {
            // A confirmation after a held reading is a correction, not the
            // start of a fresh animation over the whole disputed interval.
            long span = observedAt > sampledAt ? 0 : at - sampledAt;
            boolean reversal = direction != 0 && Integer.signum(step) != direction;
            remainder = 0;
            // Split a step only when the display has a spare frame. The
            // sampling interval is between source reads, not between draws.
            if (!reversal && sampledAt > 0 && span > period * 5 / 4 && span <= 50 * MS
                    && now - at < period && Math.abs(step) > 1) {
                duration = Math.min(16 * MS, span - period);
                remainder = Integer.signum(step) * Math.min(MAX_REMAINDER,
                        Math.round(Math.abs(step) * (duration / (float) span)));
                remainderAt = now;
            }
            sampledAt = at;
            direction = Integer.signum(step);
            smallStep = trend = 0;
        }

        int remaining(long now) {
            if (remainder == 0 || now - remainderAt >= duration) return 0;
            return Math.round(remainder * ((remainderAt + duration - now) / (float) duration));
        }
    }

    // Same 5 px/ms envelope as the scroll reader. It only validates
    // measured displacement across a gap, it never generates motion.
    private static boolean plausible(long distance, long elapsed) {
        return elapsed > 0 && elapsed < ScrollMath.SETTLE_MS * MS && distance * MS <= 5L * elapsed;
    }

    void clear() {
        pages.clear();
        now = 0;
    }

    void begin(long nanos, int hz) {
        frame++;
        long period = 1_000_000_000L / (hz > 0 ? hz : 60);
        if (nanos < now) clear();
        // A slow draw is not a new gesture. The service explicitly ends
        // motion. Until then, discard old timing but keep the shared targets.
        if (now > 0 && nanos - now >= ScrollMath.SETTLE_MS * MS) {
            for (Page page : pages.values()) page.resetTiming();
        }
        framePeriod = now == 0 ? period : Math.max(period, nanos - now);
        now = nanos;
    }

    void add(Row row, int group, int measured, long at, boolean verified) {
        if (row.frame == frame) return;
        // No container identity means no evidence that two paragraphs move together.
        Object key = group == 0 ? row : Integer.valueOf(group);
        Page page = pages.computeIfAbsent(key, unused -> new Page());
        row.at = at == Long.MAX_VALUE || at > now ? 0 : at;
        row.joining = row.page != page || row.frame != frame - 1;
        row.frame = frame;
        // An old patch first encountered on this page has no common baseline.
        // An already bound paragraph can still ride through a missed sample.
        if (row.joining && !ScrollFollow.current(row.at, now, ScrollFollow.DISPLAY_HOLD_MS)) {
            row.page = null;
            row.shown = measured;
            return;
        }
        row.page = page;
        row.measured = measured;
        row.verified = verified;
        if (row.joining) {
            row.target = measured;
            row.seenAt = row.at;
            row.pendingAt = 0;
            row.directAt = 0;
        }
        row.fresh = row.at > row.seenAt && row.at > page.sampledAt
                && ScrollFollow.current(row.at, now, ScrollFollow.MAX_AGE_MS);
        row.seenAt = Math.max(row.at, row.seenAt);
        // A node read twice at the same Y after borrowing its neighbor's
        // motion has a local residual, not evidence of a page reversal.
        row.stationaryRepair = row.fresh && verified && row.directY == measured
                && measured != row.target && row.at > row.directAt
                && ScrollFollow.current(row.directAt, row.at, 50);
        if (verified && (row.joining || row.fresh)) {
            row.directAt = row.at;
            row.directY = measured;
        }
        page.rows.add(row);
    }

    void finish() {
        for (Iterator<Page> it = pages.values().iterator(); it.hasNext();) {
            Page page = it.next();
            if (page.rows.isEmpty()) {
                it.remove();
                continue;
            }
            place(page);
            page.rows.clear();
        }
    }

    private void place(Page page) {
        ArrayList<Row> rows = page.rows;
        if (rows.size() > page.steps.length) page.steps = new int[rows.size()];
        int count = 0;
        boolean allNew = true;
        long latest = 0;
        Row lastFresh = null;
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            allNew &= row.joining;
            if (row.fresh || row.joining) latest = Math.max(latest, row.at);
            if (!row.fresh || row.stationaryRepair && rows.size() > 1) continue;
            lastFresh = row;
            page.steps[count++] = row.measured - row.target;
        }
        if (allNew) {
            page.sampledAt = page.observedAt = latest;
            page.resetTiming();
        }

        int step = ScrollFollow.consensusDelta(page.steps, count);
        // A single verified node may travel farther than one container
        // event when the system skipped several display frames.
        if (count == 1 && step == ScrollFollow.NO_PAGE_STEP && lastFresh.verified) {
            int jump = page.steps[0];
            boolean continuing = Integer.signum(jump) == page.direction
                    && plausible(Math.abs((long) jump), lastFresh.at - page.observedAt);
            boolean confirmed = lastFresh.pendingAt > page.sampledAt && lastFresh.confirms(jump, true);
            // A confirmed isolated relocation repairs this row below.
            // Missing neighbors only follow a plausible continuing fling.
            if (continuing || confirmed && rows.size() == 1) step = jump;
        }
        boolean disputed = step == ScrollFollow.NO_PAGE_STEP;
        boolean noise = count == 1 && !disputed && page.noise(step);
        if (noise || disputed) {
            step = 0;
            if (count > 0) page.remainder = 0;
        } else {
            long at = 0;
            for (int i = 0; i < rows.size(); i++) {
                Row row = rows.get(i);
                if (row.fresh && ScrollFollow.agrees(row.measured - row.target, step)) at = Math.max(at, row.at);
            }
            page.measure(step, at, now, framePeriod);
        }

        if (count > 0) page.observedAt = Math.max(page.observedAt, latest);
        int remaining = page.remaining(now);
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            if (!row.joining) row.target += step;
            if (row.fresh) {
                int error = row.measured - row.target;
                // Two distinct, identity-checked readings can repair a wrong
                // individual binding, without pulling its neighbors along.
                if (row.stationaryRepair && rows.size() > 1) {
                    row.target = row.measured;
                    row.pendingAt = 0;
                } else if (error == 0 || noise) {
                    row.pendingAt = 0;
                } else if (row.confirms(error, disputed)) {
                    row.target = row.measured;
                    row.pendingAt = 0;
                } else {
                    row.pendingAt = row.verified ? row.at : 0;
                    row.pendingError = error;
                }
            }
            row.shown = row.target - remaining;
        }
    }
}
