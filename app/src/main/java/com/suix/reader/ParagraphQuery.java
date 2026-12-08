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

    static ParagraphQuery forFirst(List<Signature> rows) {
        if (rows.size() < 2) return null;
        Signature first = rows.get(0);
        if (first.viewId != null && !first.viewId.isEmpty()) {
            for (int i = 1; i < rows.size(); i++) {
                if (first.viewId.equals(rows.get(i).viewId)) return new ParagraphQuery(first.viewId, true);
            }
        }
        String best = null;
        int bestCount = 1;
        for (String word : first.words) {
            int count = 1;
            for (int i = 1; i < rows.size(); i++) if (rows.get(i).words.contains(word)) count++;
            if (count > bestCount) {
                best = word;
                bestCount = count;
            }
        }
        return best == null ? null : new ParagraphQuery(best, false);
    }
}
