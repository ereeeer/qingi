package com.suix.reader;

import java.text.BreakIterator;
import java.util.Locale;

/** A local excerpt for the compact translation in comparison mode. */
final class TranslationExcerpt {
    private TranslationExcerpt() {}

    static String from(String text) {
        text = text.trim();
        int count = text.codePointCount(0, text.length());
        if (count <= 16) return text;
        int limit = text.offsetByCodePoints(0, Math.min(72, Math.max(16, count / 2)));
        BreakIterator sentences = BreakIterator.getSentenceInstance(Locale.ROOT);
        sentences.setText(text);
        int end = sentences.next();
        if (end != BreakIterator.DONE && end <= limit && end >= limit / 3) {
            return text.substring(0, end).trim();
        }
        BreakIterator words = BreakIterator.getWordInstance(Locale.ROOT);
        words.setText(text);
        int boundary = words.isBoundary(limit) ? limit : words.preceding(limit);
        if (boundary >= limit / 2) limit = boundary;
        return text.substring(0, limit).trim() + "…";
    }
}
