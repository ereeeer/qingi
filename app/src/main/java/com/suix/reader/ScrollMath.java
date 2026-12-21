package com.suix.reader;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class ScrollMath {
    record Point(long time, float x, float y) {}
    record Shift(float x, float y) {
        static final Shift ZERO = new Shift(0, 0);
    }

    /** Persistent paragraph coordinates in its scroll container, established from a screen observation. */
    record Paragraph(int left, int top) {
        static Paragraph bind(int screenLeft, int screenTop, Shift origin) {
            return new Paragraph(screenLeft - Math.round(origin.x), screenTop - Math.round(origin.y));
        }
        Shift originAt(int screenLeft, int screenTop) {
            return new Shift(screenLeft - left, screenTop - top);
        }
        Shift probeOrigin(Shift group, int placedLeft, int placedTop, int left, int top) {
            // latch() intentionally keeps small binding residuals. placeGroup()
            // adds the step to the *placed* frame, so measure from that same
            // frame. Reusing the binding here turns a static residual into a
            // new scroll on every fast probe between batch reads.
            Shift absolute = originAt(left, top);
            Shift before = originAt(placedLeft, placedTop);
            if (!sameObservedShift(before, group)
                    || Math.abs(absolute.y - group.y) > ScrollFollow.LOST_PX) return null;
            Shift next = new Shift(group.x + (left - placedLeft), group.y + (top - placedTop));
            return Math.abs(next.y - group.y) <= ScrollFollow.LOST_PX ? next : null;
        }
        int screenLeft(Shift origin) { return left + Math.round(origin.x); }
        int screenTop(Shift origin) { return top + Math.round(origin.y); }
    }

    /**
     * A fresh on-screen reading wins over a container binding that still points
     * somewhere else. Later scroll steps then start from the text, instead of
     * repeating the old absolute position.
     */
    static Paragraph latch(Paragraph paragraph, int screenLeft, int screenTop, int screenBottom,
                           int clipTop, int clipBottom, Shift basis) {
        if (paragraph == null || basis == null) return paragraph;
        if (screenTop <= clipTop + 1 || screenBottom >= clipBottom - 1) return paragraph;
        int predictedTop = paragraph.screenTop(basis);
        int predictedLeft = paragraph.screenLeft(basis);
        if (Math.abs(predictedTop - screenTop) <= 6 && Math.abs(predictedLeft - screenLeft) <= 3)
            return paragraph;
        return Paragraph.bind(screenLeft, screenTop, basis);
    }

    /** Calibrates a single container's absolute scrollY against screen-space paragraph observations. */
    static final class VerticalScroll {
        private int y = -1, baseline, firstY;
        private long eventTime = -1, receivedAt, geometryTime = -1;
        private boolean candidate, confirmed;
        long appliedAt;

        Integer event(int scrollY, long time, long receipt) {
            if (scrollY < 0 || time < eventTime || time == eventTime && scrollY == y) return null;
            eventTime = time;
            receivedAt = receipt;
            y = scrollY;
            if (!confirmed || time <= geometryTime) return null;
            appliedAt = receipt;
            return baseline - y;
        }

        void observe(int screenOrigin, long batchStarted, long uptime) {
            geometryTime = Math.max(geometryTime, uptime);
            if (y < 0 || batchStarted < receivedAt) return;
            int intercept = screenOrigin + y;
            if (!candidate || baseline != intercept) {
                confirmed = false;
                candidate = true;
                baseline = intercept;
                firstY = y;
            } else if (y != firstY) {
                confirmed = true;
            }
        }
    }

    private final ArrayDeque<Point> samples = new ArrayDeque<>();

    void add(Point sample) {
        samples.addLast(sample);
        while (samples.size() > 2) {
            Point boundary = samples.removeFirst();
            if (sample.time - samples.getFirst().time <= 145) {
                samples.addFirst(boundary);
                break;
            }
        }
    }

    void addDisplacement(long time, Shift delta, float x, float y) {
        if (samples.isEmpty() || time >= samples.getLast().time) {
            add(new Point(time, x, y));
            return;
        }
        // An ancestor and its descendant can deliver events in a different order.
        List<Point> ordered = new ArrayList<>(samples);
        samples.clear();
        Point previous = null;
        for (Point point : ordered) {
            if (point.time <= time) {
                samples.addLast(point);
                previous = point;
            } else {
                if (previous != null) {
                    samples.addLast(new Point(time, previous.x + delta.x, previous.y + delta.y));
                    previous = null;
                }
                samples.addLast(new Point(point.time, point.x + delta.x, point.y + delta.y));
            }
        }
    }

    void rebase(float x, float y) {
        List<Point> recent = new ArrayList<>(samples);
        samples.clear();
        for (Point point : recent) samples.addLast(new Point(point.time, point.x - x, point.y - y));
    }

    // Translation accumulated after a tree or anchor read.
    Shift offsetAfter(long time) {
        Point latest = samples.peekLast();
        if (latest == null || latest.time <= time) return Shift.ZERO;
        Point baseline = samples.peekFirst();
        for (Point point : samples) {
            if (point.time > time) break;
            baseline = point;
        }
        return new Shift(latest.x - baseline.x, latest.y - baseline.y);
    }

    Shift offsetBetween(long from, long to) {
        Shift afterFrom = offsetAfter(from);
        Shift afterTo = offsetAfter(to);
        return new Shift(afterFrom.x - afterTo.x, afterFrom.y - afterTo.y);
    }

    static Shift scanConsensus(List<Shift> offsets, float tolerance) {
        if (offsets.size() < 2) return null;
        List<Float> x = new ArrayList<>(offsets.size());
        List<Float> y = new ArrayList<>(offsets.size());
        for (Shift offset : offsets) {
            x.add(offset.x);
            y.add(offset.y);
        }
        Collections.sort(x);
        Collections.sort(y);
        float left = x.get(x.size() / 2), top = y.get(y.size() / 2);
        float inlierX = 0, inlierY = 0;
        int inliers = 0;
        for (Shift offset : offsets) {
            if (Math.hypot(left - offset.x, top - offset.y) > tolerance) continue;
            inlierX += offset.x;
            inlierY += offset.y;
            inliers++;
        }
        return inliers < 2 || inliers * 2 <= offsets.size() ? null : new Shift(inlierX / inliers, inlierY / inliers);
    }

    static boolean sameObservedShift(Shift a, Shift b) {
        return Math.abs(a.x - b.x) <= 3 && Math.abs(a.y - b.y) <= 6;
    }

    /**
     * Allow a few pixels for accessibility sampling jitter, but use a location which was
     * actually measured. Never extrapolate a large jump or let one outlier move the group.
     */
    static Shift latestAgreedShift(List<Shift> rows, java.util.Map<Shift, Long> times, long notBefore) {
        int bestCount = 1;
        long newest = notBefore;
        Shift chosen = null;
        int eligible = 0;
        for (Shift row : rows) if (times.getOrDefault(row, -1L) >= notBefore) eligible++;
        for (Shift candidate : rows) {
            long when = times.getOrDefault(candidate, -1L);
            if (when < notBefore) continue;
            int supporting = 0;
            for (Shift row : rows) if (times.getOrDefault(row, -1L) >= notBefore && sameObservedShift(candidate, row))
                supporting++;
            if (supporting < 2 || supporting * 2 <= eligible) continue;
            if (supporting > bestCount || supporting == bestCount && when > newest) {
                bestCount = supporting;
                newest = when;
                chosen = candidate;
            }
        }
        return chosen;
    }

    /** A new row needs a baseline from the same lookup. This does not confirm shared movement. */
    static Shift bindingOrigin(List<Shift> measured, boolean groupHasBoundRows, Shift previous) {
        if (measured.isEmpty()) return groupHasBoundRows ? null : previous;
        Shift first = measured.get(0);
        for (Shift other : measured) if (!first.equals(other)) return null;
        return first;
    }

    static boolean acceptAnchor(int agreeing, int stationaryReads, long quietMs, float distance,
                                float tolerance, boolean zero, boolean pendingMotion) {
        if (zero && pendingMotion) return stationaryReads >= 2 && quietMs >= 60;
        return agreeing >= 2 || distance <= tolerance;
    }

    static final long SETTLE_MS = 150;

    static final class SnapshotGate {
        private Shift previous;
        private long previousAt;
        private int previousNode;
        private boolean snapshot;

        boolean snapshot() { return snapshot; }

        void useSnapshots() { snapshot = true; }

        boolean observe(Shift residual, float lineHeight, int node, long sampledAt) {
            if (snapshot) return true;
            if (residual == null || Math.hypot(residual.x, residual.y) < lineHeight) {
                previous = null;
                return false;
            }
            if (previous != null && previousNode == node && sampledAt > previousAt
                    && sampledAt - previousAt <= 2 * SETTLE_MS
                    && Math.hypot(residual.x - previous.x, residual.y - previous.y) < lineHeight) {
                snapshot = true;
            }
            previous = residual;
            previousAt = sampledAt;
            previousNode = node;
            return snapshot;
        }
    }

    static boolean moving(long lastEvent, long now) {
        return lastEvent != 0 && now - lastEvent < SETTLE_MS;
    }

    Shift displayOffset(long now, long event, int lead, float limit, long confirmedAnchorAt,
                        float x, float y) {
        if (!moving(event, now) || confirmedAnchorAt == 0 || now - confirmedAnchorAt > 45) {
            return x == 0f && y == 0f ? Shift.ZERO : new Shift(x, y);
        }
        // Zero means no extrapolation, including the automatic inter-frame prediction.
        return predictDisplay(now, event, lead, limit);
    }

    static Shift coordinateChange(List<Placement> before, List<Placement> after) {
        Shift byNode = coordinateChange(before, after, true);
        return byNode == null ? coordinateChange(before, after, false) : byNode;
    }

    private static Shift coordinateChange(List<Placement> before, List<Placement> after, boolean stableNode) {
        var old = uniquePositions(before, stableNode);
        var current = uniquePositions(after, stableNode);
        List<Integer> x = new ArrayList<>();
        List<Integer> y = new ArrayList<>();
        for (var item : current.entrySet()) {
            Placement previous = old.get(item.getKey());
            Placement next = item.getValue();
            if (previous == null || next == null
                    || !previous.text.equals(next.text)
                    || previous.right - previous.left != next.right - next.left) continue;
            x.add(next.left - previous.left);
            y.add(next.top - previous.top);
        }
        if (x.isEmpty()) return null;
        Collections.sort(x);
        Collections.sort(y);
        return new Shift(x.get(x.size() / 2), y.get(y.size() / 2));
    }

    private static java.util.Map<Object, Placement> uniquePositions(List<Placement> positions, boolean stableNode) {
        java.util.Map<Object, Placement> mapped = new java.util.HashMap<>();
        for (Placement position : positions) {
            if (stableNode && position.node == 0) continue;
            Object key = stableNode ? position.node : position.text;
            if (mapped.containsKey(key)) mapped.put(key, null);
            else mapped.put(key, position);
        }
        return mapped;
    }

    static float remainingOffset(float pending, float applied) {
        if (applied == 0f) return pending;
        if (Math.signum(applied) != Math.signum(pending)
                || Math.abs(applied) + 3f >= Math.abs(pending)) return 0f;
        return pending - applied;
    }

    Shift predict(long now, long gesture, int lead, float limit) {
        return predict(now, gesture, lead, limit, false);
    }

    Shift predictDisplay(long now, long gesture, int lead, float limit) {
        return predict(now, gesture, lead, limit, true);
    }

    private Shift predict(long now, long gesture, int lead, float limit, boolean followFrame) {
        Point last = samples.peekLast();
        if (last == null) return Shift.ZERO;
        Point recent = earlier(last, 25);
        Point history = earlier(last, 85);
        float dt = Math.max(1, last.time - recent.time);
        float span = Math.max(1, last.time - history.time);
        float offset = Math.max(-50, Math.min(50, lead));
        long age = Math.max(0, now - last.time);
        if (now - gesture > 110 || age > 40) offset = 0;
        else if (followFrame) offset = Math.max(-50, Math.min(50, offset + Math.min(16, age)))
                * Math.min(1f, (40f - age) / 18f);
        else if (age > 36) offset = 0;
        float vx = conservative((last.x - recent.x) / dt, (last.x - history.x) / span);
        float vy = conservative((last.y - recent.y) / dt, (last.y - history.y) / span);
        return new Shift(last.x + Math.max(-limit, Math.min(limit, vx * offset)),
                last.y + Math.max(-limit, Math.min(limit, vy * offset)));
    }

    private Point earlier(Point last, long span) {
        Point selected = last;
        for (Point point : samples) {
            selected = point;
            if (last.time - point.time <= span) break;
        }
        return selected;
    }

    static float conservative(float shortVelocity, float longVelocity) {
        if (Math.signum(shortVelocity) != Math.signum(longVelocity)) return 0;
        return Math.abs(shortVelocity) < Math.abs(longVelocity) ? shortVelocity : longVelocity;
    }

    static List<Placement> stableSignature(List<Placement> positions) {
        List<Placement> sorted = new ArrayList<>(positions);
        Collections.sort(sorted);
        return sorted;
    }

    static boolean samePositions(List<Placement> before, List<Placement> after) {
        if (before.size() != after.size()) return false;
        for (int index = 0; index < before.size(); index++) {
            Placement a = before.get(index), b = after.get(index);
            if (a.left != b.left || a.top != b.top || a.right != b.right || a.bottom != b.bottom
                    || !a.text.equals(b.text)) return false;
        }
        return true;
    }

    record Placement(String text, int left, int top, int right, int bottom, int node) implements Comparable<Placement> {
        Placement(String text, int left, int top, int right, int bottom) {
            this(text, left, top, right, bottom, 0);
        }
        @Override public int compareTo(Placement other) {
            int order = Integer.compare(top, other.top);
            if (order == 0) order = Integer.compare(left, other.left);
            if (order == 0) order = Integer.compare(bottom, other.bottom);
            if (order == 0) order = Integer.compare(right, other.right);
            if (order == 0) order = text.compareTo(other.text);
            return order == 0 ? Integer.compare(node, other.node) : order;
        }
    }
}
