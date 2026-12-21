package com.suix.reader;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;

/**
 * One screen-space displacement per scroll container. Fresh measurements move
 * the targets; Gemini ScrollPrediction may coast between samples and correct on anchors.
 */
final class ScrollMotion {
    private static final long MS = 1_000_000L;
    static final int MAX_REMAINDER = 8, MAX_VISUAL_RESIDUAL_PX = 24;
    private final HashMap<Object, Page> pages = new HashMap<>();
    private long frame, now, framePeriod, predictionPeriod;
    private int viewportTop;
    void resetViewport(int top) {
        clear();
        viewportTop = top;
    }
    private int recoveredPages, flingPages, relayPages;
    private int staggeredPages, stationaryRepairs, unverifiedReversals;
    private float lastPredictedY, lastAnchorY, lastPredDeltaY;
    private boolean lastHasAnchor;
    private float lastPredictionResidual;
    private int lastCoastPx;
    int unverifiedReversals() { return unverifiedReversals; }
    int stationaryRepairs() { return stationaryRepairs; }
    int staggeredPages() { return staggeredPages; }
    int relayPages() { return relayPages; }
    int flingPages() { return flingPages; }
    int recoveredPages() { return recoveredPages; }
    float lastPredictedY() { return lastPredictedY; }
    float lastAnchorY() { return lastAnchorY; }
    float lastPredDeltaY() { return lastPredDeltaY; }
    boolean lastHasAnchor() { return lastHasAnchor; }
    float lastPredictionResidual() { return lastPredictionResidual; }
    /** Gemini coast between samples — apply on draw, not inside shown(). */
    int predictionCoastPx() { return lastCoastPx; }

    static final class Row {
        private Page page;
        private long frame, seenAt;
        private int target, shown;
        private long contentY, boundAt;
        private void bind(int y) {
            contentY = page.axis.contentY(y);
            boundAt = at;
            target = y;
        }
        private void project() {
            if (joining) bind(measured);
            else target = page.axis.screenY(contentY);
        }
        private long at, pendingAt;
        private int measured, pendingError;
        private boolean joining, fresh, verified, stationaryRepair, allowsLocalRepair;
        private long directAt, repairedAt;
        private int directY;

        long originY() { return page == null ? Long.MIN_VALUE : page.axis.originY(); }
        long contentY() { return contentY; }
        int shown() { return shown; }
        /** Measured shown plus this page's Gemini draw offset (absolute closed loop). */
        int drawY() { return shown + (page == null ? 0 : page.drawCoast); }
        long positionAt() { return page == null ? at : Math.max(boundAt, page.sampledAt); }
        boolean useFinalDirect(int y, long directAt, long now) {
            if (!allowsLocalRepair || directAt < positionAt() || directAt <= repairedAt
                    || !ScrollFollow.current(directAt, now, DirectPlacement.LIVE_MS)
                    || Math.abs((long)y - shown) < FinalPlacement.GROSS_ERROR_PX) return false;
            if (page != null) {
                // This is a checked correction for ONE paragraph. Preserve its
                // document-relative coordinate, not a temporary screen offset.
                // Subsequent page movement still carries it, but the expiration
                // of the direct read can no longer restore the old binding.
                contentY = page.axis.contentY(y);
                target = shown = y;
                boundAt = repairedAt = directAt;
                seenAt = Math.max(seenAt, directAt);
                consumedAt = Math.max(consumedAt, directAt);
                pendingAt = 0;
            }
            return true;
        }

        // Optical motion is a short-lived render bridge, not another page vote.
        // It may fill the gap after a real observation but never undo a newer
        // page/row position or make a large jump away from the measured target.
        boolean acceptVisual(int y, long captureAt, long now) {
            return page != null && captureAt > Math.max(at, page.sampledAt)
                    && captureAt > originalAt
                    && ScrollFollow.current(captureAt, now, 24)
                    && Math.abs((long)y - shown) <= MAX_VISUAL_RESIDUAL_PX;
        }

        // These observations are taken before container reconciliation.
        // Their clock is independent of synthesized placement timestamps.
        private long originalAt, previousOriginalAt, consumedAt, lastVote;
        private int originalY, originalStep;
        private boolean linked, steady, recovered;
        boolean recovered() { return recovered; }
        void original(int y, long at) { original(y, at, at); }

        void original(int y, long at, long returned) {
            if (at <= originalAt || returned < at || returned - at > 25 * MS) return;
            long dy = (long)y - originalY;
            // A refresh samples somewhere inside its IPC interval. Do not
            // order by completion time or extrapolate beyond the measured Y.
            long span = at - originalAt + Math.min(8 * MS, returned - at);
            linked = ScrollFollow.current(originalAt, at, 60)
                    && Math.abs(dy) <= ScrollFollow.MAX_CONTAINER_STEP_PX
                    && Math.abs(dy) * MS <= 6 * span + 8 * MS;
            steady = linked && originalStep != 0 && Long.signum(dy) == Integer.signum(originalStep);
            originalStep = linked ? (int)dy : 0;
            previousOriginalAt = originalAt;
            originalAt = at;
            originalY = y;
        }

        void breakLink() { originalAt = previousOriginalAt = consumedAt = lastVote = 0; originalStep = 0; steady = linked = false; }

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
        final ScreenCoordinates.Axis axis;
        final ScrollPrediction prediction = new ScrollPrediction();
        Page(int top) { axis = new ScreenCoordinates.Axis(top); }
        final ArrayList<Row> rows = new ArrayList<>();
        int[] steps = new int[8];
        long sampledAt, observedAt, remainderAt, duration, recoveredAt, flingAt, pairAt, relayAt;
        int pairDirection;
        int remainder, direction, smallStep, trend;
        int drawCoast;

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
        recoveredPages = flingPages = relayPages = staggeredPages = stationaryRepairs = unverifiedReversals = 0;
        lastHasAnchor = false;
        lastPredictionResidual = 0;
        lastCoastPx = 0;
        long period = 1_000_000_000L / (hz > 0 ? hz : 60);
        if (nanos < now) clear();
        // A slow draw is not a new gesture. The service explicitly ends
        // motion. Until then, discard old timing but keep the shared targets.
        if (now > 0 && nanos - now >= ScrollMath.SETTLE_MS * MS) {
            for (Page page : pages.values()) page.resetTiming();
        }
        // A missed draw limits interpolation, but does not lengthen the next prediction.
        predictionPeriod = period;
        framePeriod = now == 0 ? period : Math.max(period, nanos - now);
        now = nanos;
    }

    void add(Row row, int group, int measured, long at, boolean verified) {
        if (row.frame == frame) return;
        // No container identity means no evidence that two paragraphs move together.
        Object key = group == 0 ? row : Integer.valueOf(group);
        Page page = pages.computeIfAbsent(key, unused -> new Page(viewportTop));
        row.at = at == Long.MAX_VALUE || at > now ? 0 : at;
        row.joining = row.page != page || row.frame != frame - 1;
        row.frame = frame;
        row.recovered = false;
        row.allowsLocalRepair = false;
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
            row.breakLink();
            row.bind(measured);
            row.seenAt = row.at;
            row.pendingAt = 0;
            row.directAt = row.repairedAt = 0;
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
            updateLocalRepairEligibility(page);
            page.rows.clear();
        }
    }

    // On a shared multi-row page, allow single-row useFinalDirect only when another
    // row provides a fresh verified stationary witness; otherwise keep the row's
    // original displacement intact so a staggered peer can trigger recoverFling.
    private void updateLocalRepairEligibility(Page page) {
        int n = page.rows.size();
        if (n <= 1) {
            if (n == 1) page.rows.get(0).allowsLocalRepair = true;
            return;
        }
        for (int i = 0; i < n; i++) {
            Row row = page.rows.get(i);
            long since = Math.max(row.at, page.sampledAt);
            boolean stationaryPeer = false;
            for (int j = 0; j < n; j++) {
                if (i == j) continue;
                Row peer = page.rows.get(j);
                if (peer.directAt >= since
                        && ScrollFollow.current(peer.directAt, now, DirectPlacement.LIVE_MS)
                        && Math.abs((long) peer.directY - peer.target) <= 8) {
                    stationaryPeer = true;
                    break;
                }
            }
            row.allowsLocalRepair = stationaryPeer;
        }
    }

    // A synchronized pair establishes a short-lived direction. During
    // deceleration the reader may return only one *different* row per tick.
    // Keep using absolute coordinates, including below the fling threshold.
    private boolean relay(Page page, int planned) {
        if (page.rows.size() < 2) return false;
        Row lead = null;
        for (Row row : page.rows) {
            if (!row.joining && row.originalAt > row.consumedAt && row.originalAt > page.sampledAt
                    && ScrollFollow.current(row.originalAt, now, 32)
                    && (lead == null || row.originalAt > lead.originalAt)) lead = row;
        }
        if (lead == null) return false;
        long at = lead.originalAt;
        long delta = (long)lead.originalY - lead.target;
        boolean pair = false;
        for (Row row : page.rows) {
            if (row.joining) continue;
            boolean direct = row.fresh && row.verified && row.at >= at;
            boolean peer = row != lead && row.originalAt > page.sampledAt
                    && ScrollFollow.current(row.originalAt, at, 10);
            if ((direct && Math.abs((long)row.measured - row.target - delta) > 8)
                    || (peer && Math.abs((long)row.originalY - row.target - delta) > 8)) {
                page.pairAt = 0;
                return false;
            }
            pair |= peer;
        }
        if (pair) {
            page.pairAt = Math.abs(delta) >= 16 ? at : 0;
            page.pairDirection = Long.signum(delta);
            page.relayAt = at;
            return false; // the normal consensus path owns this sample
        }
        if (page.pairAt > page.sampledAt || !ScrollFollow.current(page.pairAt, at, 120) || at <= page.relayAt
                || !ScrollFollow.current(page.relayAt, at, 60)) return false;
        if (Long.signum(delta) != page.pairDirection) {
            page.pairAt = 0;
            return false;
        }
        if (Math.abs(delta) > ScrollFollow.MAX_CONTAINER_STEP_PX
                || Math.abs(delta) * MS > 6 * (at - page.relayAt) + 8 * MS
                || planned != ScrollFollow.NO_PAGE_STEP && planned != 0
                && !ScrollFollow.agrees(planned, (int)delta)) return false;
        page.relayAt = at;
        lead.lastVote = at;
        for (Row row : page.rows) row.consumedAt = Math.max(row.consumedAt, at);
        applyRecovery(page, (int)delta, at);
        relayPages++;
        return true;
    }

    // Fast flings can return one different node per refresh. Their gaps
    // are relative to the same unmoved page, but measured at different
    // times. Accept only corroborated progress, never project a velocity.
    private boolean recoverFling(Page page, int planned) {
        if (page.rows.size() < 2) return false;
        Row newest = null;
        for (Row row : page.rows) {
            if (!row.joining && row.originalAt > row.consumedAt && row.originalAt > page.sampledAt
                    && ScrollFollow.current(row.originalAt, now, 32)
                    && (newest == null || row.originalAt > newest.originalAt)) newest = row;
        }
        if (newest == null) return false;
        long at = newest.originalAt;
        long gap = (long)newest.originalY - newest.target;
        long distance = Math.abs(gap);
        if (distance < 48 || distance > Integer.MAX_VALUE) return false;
        boolean large = distance > ScrollFollow.MAX_CONTAINER_STEP_PX;
        if (planned != ScrollFollow.NO_PAGE_STEP && planned != 0) return false;
        // After two rows establish the fling, the next node may be a
        // third paragraph. Only continue from the last accepted position.
        boolean confirmed = large && page.flingAt == page.sampledAt
                && ScrollFollow.current(page.flingAt, at, 76)
                && Long.signum(gap) == page.direction
                && distance * MS <= 16 * (at - page.flingAt) + 32 * MS;
        boolean staggered = false;
        for (Row row : page.rows) {
            if (row.joining) continue;
            if (row.fresh && row.verified && row.at >= at
                    && Math.abs((long)row.measured - row.target - gap) > 8) return false;
            if (row == newest || row.originalAt <= page.sampledAt
                    || !ScrollFollow.current(row.originalAt, at, 76)) continue;
            long earlier = (long)row.originalY - row.target;
            long progress = distance - Math.abs(earlier);
            // Allow 16 px/ms for a fling on a high-density screen, plus
            // the sampling uncertainty within one node refresh.
            if (Long.signum(earlier) != Long.signum(gap) || progress < -8
                    || progress * MS > 16 * (at - row.originalAt) + 32 * MS) return false;
            if (large && Math.abs(earlier) > ScrollFollow.MAX_CONTAINER_STEP_PX) confirmed = true;
            // Different nodes may arrive one IPC batch apart. Confirm the
            // page before an isolated repair stretches the paragraph gap.
            long elapsed = at - row.originalAt;
            if (elapsed >= 10 * MS && elapsed <= 60 * MS && Math.abs(earlier) >= 48
                    && progress >= 0 && progress * MS <= 6 * elapsed + 8 * MS) staggered = true;
        }
        if (!confirmed && !staggered) return false;
        for (Row row : page.rows) row.consumedAt = Math.max(row.consumedAt, at);
        newest.lastVote = at;
        applyRecovery(page, (int)gap, at);
        if (confirmed) {
            page.flingAt = at;
            flingPages++;
        } else {
            page.pairAt = page.relayAt = at;
            page.pairDirection = Long.signum(gap);
            staggeredPages++;
        }
        return true;
    }

    // When the layout stalls, let repeated full-node observations move the
    // page directly. Compare against the page target, never add a delta twice.
    private boolean recover(Page page, int planned) {
        int n = 0;
        long latest = 0;
        boolean active = ScrollFollow.current(page.recoveredAt, now, 36);
        boolean stalled = planned == 0 || planned == ScrollFollow.NO_PAGE_STEP;
        for (int i = 0; i < page.rows.size(); i++) {
            Row row = page.rows.get(i);
            if (row.originalAt <= row.consumedAt) continue;
            row.consumedAt = row.originalAt;
            // An older asynchronous node read cannot move an already newer page.
            if (!row.linked || row.joining || row.originalAt <= page.sampledAt
                    || !ScrollFollow.current(row.originalAt, now, 32)) continue;
            int gap = row.originalY - row.target;
            if (Math.abs((long)gap) > ScrollFollow.MAX_CONTAINER_STEP_PX) continue;
            if (row.verified && row.fresh && row.at > row.originalAt) continue;
            boolean continuing = active && row.lastVote == page.recoveredAt;
            boolean slowDrag = row.steady && Math.abs(gap) >= 3;
            if (!continuing && ((!slowDrag && (Math.abs(gap) < 16 || Math.abs(row.originalStep) < 3))
                    || Integer.signum(gap) != Integer.signum(row.originalStep))) continue;
            if (!active && !stalled && (!row.steady || Integer.signum(planned) != Integer.signum(gap)
                    || Math.abs(gap) < Math.abs(planned) + 9)) continue;
            if (active && row.originalStep == 0 && Math.abs(gap) > 8) continue;
            row.lastVote = row.originalAt;
            page.steps[n++] = gap;
            latest = Math.max(latest, row.originalAt);
        }
        if (n == 0 || !active && !stalled && latest <= page.observedAt) return false;
        int step = ScrollFollow.consensusDelta(page.steps, n);
        if (step == ScrollFollow.NO_PAGE_STEP) return false;
        for (int i = 0; i < page.rows.size(); i++) {
            Row row = page.rows.get(i);
            if (row.fresh && row.verified && row.at >= latest
                    && Math.abs((long)row.measured - row.target - step) > 8) return false;
        }
        applyRecovery(page, step, latest);
        return true;
    }

    private void applyRecovery(Page page, int step, long latest) {
        page.resetTiming();
        page.direction = Integer.signum(step);
        page.recoveredAt = step == 0 ? 0 : latest;
        page.sampledAt = Math.max(page.sampledAt, latest);
        page.observedAt = Math.max(page.observedAt, latest);
        page.axis.move(step);
        for (int i = 0; i < page.rows.size(); i++) {
            Row row = page.rows.get(i);
            row.project();
            row.recovered = !row.joining && step != 0;
            row.pendingAt = 0;
            row.shown = row.target;
        }
        // Stability over speculative lead: a catch-up recovery jump (relay/recover/recoverFling)
        // is not a regular 1-frame velocity sample. Re-seed at the recovered origin with zero
        // forward lead so large jumps (e.g. -308px) never freeze a stale overshoot on screen.
        long measuredOrigin = page.axis.originY();
        page.prediction.seedAbsolute(measuredOrigin);
        page.drawCoast = 0;
        lastPredDeltaY = 0f;
        lastPredictedY = measuredOrigin;
        lastCoastPx = 0;
        if (step != 0) recoveredPages++;
    }

    /**
     * Advance ScrollPrediction and publish page.drawCoast for this frame.
     * observedSample=false means this draw had no new scroll observation: keep the
     * lead and do not count it toward the consecutive near-zero stop streak.
     * observedSample=true with step 0 is a real observation of almost no movement.
     */
    private void updatePredictionCoast(Page page, int step, boolean verifiedAnchor, boolean observedSample) {
        float frameSec = predictionPeriod / 1_000_000_000f;
        double nowSec = now / 1_000_000_000d;
        boolean measuredStep = step != 0;
        long measuredOrigin = page.axis.originY();
        if (!page.prediction.primed()) {
            page.prediction.seedAbsolute(measuredOrigin - (measuredStep ? step : 0));
        }
        if (!observedSample) {
            page.prediction.coastBetweenSamples(nowSec, frameSec);
        } else {
            page.prediction.onScrollSample(nowSec, measuredStep ? step : 0f, frameSec);
        }
        lastPredDeltaY = page.prediction.lastPredDeltaY();
        if (verifiedAnchor) {
            float residual = page.prediction.onAnchorArrived(measuredOrigin);
            lastHasAnchor = true;
            lastAnchorY = measuredOrigin;
            lastPredictionResidual = residual;
        }
        lastPredictedY = page.prediction.yRender();
        page.drawCoast = Math.round(page.prediction.drawOffset(measuredOrigin));
        lastCoastPx = page.drawCoast;
    }

    /** Keep a local residual out of page motion. Match independent node reads
     * taken at the same time; coincident projected rectangles are not evidence. */
    private boolean repairStationarySource(Page page, Row row) {
        if (row.joining || !row.linked || row.originalStep != 0
                || row.originalAt <= Math.max(row.repairedAt, row.at)
                || row.previousOriginalAt < row.positionAt()
                || !ScrollFollow.current(row.previousOriginalAt, row.originalAt, 24)
                || !ScrollFollow.current(row.originalAt, now, 24)) return false;
        long gap = Math.abs((long) row.originalY - row.target);
        if (gap < 24 || gap >= FinalPlacement.GROSS_ERROR_PX) return false;
        int peers = 0;
        for (int i = 0; i < page.rows.size(); i++) {
            Row peer = page.rows.get(i);
            if (peer == row || peer.joining || peer.originalAt < peer.positionAt()
                    || Math.abs(peer.originalAt - row.originalAt) > 4 * MS
                    || !ScrollFollow.current(peer.originalAt, now, 24)) continue;
            if (Math.abs((long) peer.originalY - peer.target) > 8) return false;
            peers++;
        }
        if (peers < 2) return false;
        row.bind(row.originalY);
        row.boundAt = row.repairedAt = row.originalAt;
        row.seenAt = Math.max(row.seenAt, row.originalAt);
        row.consumedAt = Math.max(row.consumedAt, row.originalAt);
        row.pendingAt = 0;
        return true;
    }

    private void place(Page page) {
        ArrayList<Row> rows = page.rows;
        if (rows.size() > page.steps.length) page.steps = new int[rows.size()];
        int count = 0;
        boolean allNew = true;
        long latest = 0;
        Row lastFresh = null;
        Row latestNode = null;
        boolean conflictingNodes = false;
        long latestProjection = 0;
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            allNew &= row.joining;
            if (row.fresh || row.joining) latest = Math.max(latest, row.at);
            if (!row.fresh || row.stationaryRepair && rows.size() > 1) continue;
            lastFresh = row;
            int delta = row.measured - row.target;
            page.steps[count++] = delta;
            if (!row.verified) {
                latestProjection = Math.max(latestProjection, row.at);
            } else if (ScrollFollow.current(row.at, now, DirectPlacement.LIVE_MS)) {
                if (latestNode != null && !ScrollFollow.agrees(delta, latestNode.measured - latestNode.target))
                    conflictingNodes = true;
                if (latestNode == null || row.at > latestNode.at) latestNode = row;
            }
        }
        if (allNew) {
            page.sampledAt = page.observedAt = latest;
            page.resetTiming();
        }

        int step = ScrollFollow.consensusDelta(page.steps, count);
        // A container update can produce many copies of the same stale
        // projection. At reversal they must not outvote a newer direct read.
        // Retain normal conflict handling for reflow, large jumps and ties
        // between independent nodes. This never changes a row binding.
        if (latestNode != null && !conflictingNodes && latestProjection > 0
                && latestNode.at >= latestProjection) {
            int exactStep = latestNode.measured - latestNode.target;
            if (ScrollFollow.acceptContainerStep(0, exactStep)) step = exactStep;
        }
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
        // One newly timestamped *projected* row may still carry old
        // geometry. It must not reverse the whole shared container immediately
        // after a measured movement. Fresh direct evidence/consensus may still win.
        boolean heldReverse = rows.size() > 1 && count == 1 && !lastFresh.verified
                && step != ScrollFollow.NO_PAGE_STEP && Math.abs((long) step) >= 24
                && page.direction != 0 && Integer.signum(step) != page.direction
                && ScrollFollow.current(page.sampledAt, now, 32);
        if (heldReverse) step = ScrollFollow.NO_PAGE_STEP;
        if (relay(page, step) || recoverFling(page, step) || recover(page, step)) return;
        if (heldReverse) unverifiedReversals++;
        // A batch can arrive after recovery with a newer service timestamp
        // but the old geometry. Do not bounce back on a synthetic reversal.
        if (ScrollFollow.current(page.recoveredAt, now, 32) && step != ScrollFollow.NO_PAGE_STEP
                && step != 0 && Integer.signum(step) != page.direction) {
            boolean direct = false;
            for (int i = 0; i < rows.size(); i++) {
                Row row = rows.get(i);
                if (row.fresh && row.verified && ScrollFollow.agrees(row.measured - row.target, step))
                    direct = true;
            }
            if (!direct) {
                // Rejected synthetic reversal: not a report of no movement. Keep the lead.
                updatePredictionCoast(page, 0, false, false);
                return;
            }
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

        if (count > 0 && !heldReverse) page.observedAt = Math.max(page.observedAt, latest);
        page.axis.move(step);
        boolean verifiedAnchor = false;
        int remaining = page.remaining(now);
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            row.project();
            if (step == 0 && remaining == 0 && repairStationarySource(page, row)) {
                stationaryRepairs++;
                row.shown = row.target;
                continue;
            }
            if (row.fresh) {
                int error = row.measured - row.target;
                // Two distinct, identity-checked readings can repair a wrong
                // individual binding, without pulling its neighbors along.
                if (row.stationaryRepair && rows.size() > 1) {
                    row.bind(row.measured);
                    row.pendingAt = 0;
                } else if (error == 0 || noise) {
                    row.pendingAt = 0;
                } else if (row.confirms(error, disputed)) {
                    row.bind(row.measured);
                    row.pendingAt = 0;
                } else {
                    row.pendingAt = row.verified ? row.at : 0;
                    row.pendingError = error;
                }
                if (row.verified) verifiedAnchor = true;
            }
            row.shown = row.target - remaining;
        }
        // Gemini: absolute origin loop; drawCoast = one-frame lead (+ residual), not accumulated leads.
        // count==0: no fresh row, so this draw is not a scroll sample.
        // count>0 and step==0: a real near-zero sample only if the fresh rows reported no movement.
        // Disputed/noise can force step to 0 even when those rows moved; that is not a stop sample.
        boolean observedSample = count > 0 && (step != 0 || freshRowsReportedNoMovement(page, count));
        updatePredictionCoast(page, step, verifiedAnchor, observedSample);
    }

    private static boolean freshRowsReportedNoMovement(Page page, int count) {
        for (int i = 0; i < count; i++) {
            if (page.steps[i] != 0) return false;
        }
        return count > 0;
    }
}
