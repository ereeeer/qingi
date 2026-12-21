package com.suix.reader;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Selects a single Android accessibility query for adjacent paragraphs of one container. */
record ParagraphQuery(String value, boolean byViewId) {
    private static final Pattern WORD = Pattern.compile("\\p{L}{3,}");

    record Signature(String viewId, List<String> words) {
        static Signature of(String viewId, String text) {
            Set<String> words = new LinkedHashSet<>();
            Matcher matcher = WORD.matcher(text);
            while (words.size() < 16 && matcher.find()) {
                if (matcher.end() - matcher.start() <= 32) words.add(matcher.group().toLowerCase(Locale.ROOT));
            }
            return new Signature(viewId, new ArrayList<>(words));
        }
    }

    // Distinct, bound rows from one container only. Never infer movement from a lone row.
    static boolean corroborated(List<ScrollMath.Shift> origins, ScrollMath.Shift previous) {
        if (origins.size() < 2) return false;
        ScrollMath.Shift first = origins.get(0);
        int direction = Float.compare(first.y(), previous.y());
        for (ScrollMath.Shift next : origins) {
            if (Float.compare(next.y(), previous.y()) != direction
                    || !ScrollMath.sameObservedShift(first, next)) return false;
        }
        return true;
    }

    static final class Retry {
        private long retryAt;
        private int backoffStep;
        private boolean preferWord;

        boolean ready(long now) { return now >= retryAt; }

        ParagraphQuery select(List<Signature> rows, long now) {
            if (!ready(now)) return null;
            if (preferWord && rows.size() >= 2) {
                ParagraphQuery alternate = sharedWord(rows);
                if (alternate != null) return alternate;
            }
            return forFirst(rows);
        }

        void record(boolean responsive, long now) {
            if (responsive) {
                backoffStep = 0;
                preferWord = false;
                retryAt = 0;
                return;
            }
            retryAt = now + (1000L << backoffStep);
            backoffStep = Math.min(3, backoffStep + 1);
            preferWord = !preferWord;
        }
    }

    static ParagraphQuery forFirst(List<Signature> rows) {
        if (rows.size() < 2) return null;
        Signature first = rows.get(0);
        if (first.viewId != null && !first.viewId.isEmpty()) {
            for (int i = 1; i < rows.size(); i++) {
                if (first.viewId.equals(rows.get(i).viewId)) return new ParagraphQuery(first.viewId, true);
            }
        }
        return sharedWord(rows);
    }

    private static boolean common(String word) {
        return switch (word) {
            case "the", "and", "for", "with", "that", "this", "from", "are", "was" -> true;
            default -> false;
        };
    }

    private static ParagraphQuery sharedWord(List<Signature> rows) {
        Signature first = rows.get(0);
        String best = null;
        int bestCount = 1;
        for (String word : first.words) {
            int count = 1;
            for (int i = 1; i < rows.size(); i++) if (rows.get(i).words.contains(word)) count++;
            if (count < 2) continue;
            if (best == null || (common(best) && !common(word))
                    || (common(best) == common(word) && count > bestCount)) {
                best = word;
                bestCount = count;
            }
        }
        return best == null ? null : new ParagraphQuery(best, false);
    }
}
