package com.suix.reader;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;

final class AheadReading {
    static final int MAX_PENDING = 10;
    static final int MAX_OBSERVED = 40;
    static final int MAX_SPECULATIVE_NODES = 72, MAX_SPECULATIVE_CHILDREN = 12, MAX_DEPTH = 4;

    static boolean exploreHidden(boolean readingBranch, boolean boundsKnown, boolean near,
                                 boolean parentNear, int depth, int visited) {
        return readingBranch && depth < MAX_DEPTH && visited < MAX_SPECULATIVE_NODES
                && (!boundsKnown || near || parentNear);
    }
    record Candidate(String text, int group, int side, int distance) {}
    static Candidate candidate(String text, int group, int top, int bottom, int clipTop, int clipBottom) {
        return top >= clipBottom ? new Candidate(text, group, 1, top - clipBottom)
                : bottom <= clipTop ? new Candidate(text, group, -1, clipTop - bottom) : null;
    }
    record OrderedText(String text, String path, int group, boolean visible) {}

    private static boolean adjacentSiblings(OrderedText a, OrderedText b) {
        int n = a.path.length();
        return n > 1 && n == b.path.length() && a.path.regionMatches(0, b.path, 0, n - 1)
                && Math.abs(a.path.charAt(n - 1) - b.path.charAt(n - 1)) == 1;
    }

    // These candidates have a reading order, but deliberately have no drawable bounds.
    static List<Candidate> fromOrder(List<OrderedText> nodes) {
        List<OrderedText> ordered = new ArrayList<>(nodes);
        ordered.sort(Comparator.comparingInt(OrderedText::group).thenComparing(OrderedText::path));
        List<Candidate> result = new ArrayList<>();
        for (int start = 0; start < ordered.size();) {
            int g = ordered.get(start).group, end = start + 1, first = -1, last = -1, visible = 0;
            while (end < ordered.size() && ordered.get(end).group == g) end++;
            for (int i = start; i < end; i++) if (ordered.get(i).visible) {
                if (first < 0) first = i;
                last = i;
                visible++;
            }
            if (g != 0 && visible >= 2) for (int d = 1; d <= 3; d++) {
                if (last + d < end) result.add(new Candidate(ordered.get(last+d).text, g, 1, 4096+d));
                if (first - d >= start) result.add(new Candidate(ordered.get(first-d).text, g, -1, 4096+d));
            }
            // Sparse readings: a lone visible row can seed only its direct neighbours,
            // never another branch of the same scroll container.
            if (g != 0 && visible == 1) {
                OrderedText anchor = ordered.get(first);
                if (first + 1 < end && adjacentSiblings(anchor, ordered.get(first + 1)))
                    result.add(new Candidate(ordered.get(first + 1).text, g, 1, 4097));
                if (first > start && adjacentSiblings(anchor, ordered.get(first - 1)))
                    result.add(new Candidate(ordered.get(first - 1).text, g, -1, 4097));
            }
            start = end;
        }
        return result;
    }
    static List<String> rank(List<Candidate> candidates, int group, int direction) {
        int preferredSide = direction == 0 ? 1 : direction;
        List<Candidate> ordered = new ArrayList<>(candidates);
        ordered.sort(Comparator.<Candidate>comparingInt(c -> group != 0 && c.group != group ? 1 : 0)
                .thenComparingInt(c -> c.side != preferredSide ? 1 : 0)
                .thenComparingInt(Candidate::distance));
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (Candidate candidate : ordered) {
            result.add(candidate.text);
            if (result.size() == MAX_PENDING) break;
        }
        return new ArrayList<>(result);
    }
    static boolean canStart(boolean ready, boolean noVisibleWaiting, boolean alreadyPrefetching,
                            boolean online, int active, boolean throttled) {
        return ready && noVisibleWaiting && !alreadyPrefetching && !throttled && active < (online ? 2 : 4);
    }
}
