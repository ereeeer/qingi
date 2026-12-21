package com.suix.reader;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Concise renderings for a translation that does not fit the original text area.
 * Only complete sentences or complete clauses are offered; never an ellipsis,
 * never a cut prefix, and never an ending on a comma, enumeration mark or hyphen.
 * When no complete shorter form exists, the full wording is kept and fitted by size.
 */
final class TranslationExcerpt {
    private TranslationExcerpt() {}

    /** The longest complete shorter rendering, or the full text when none exists. */
    static String from(String text) {
        List<String> candidates = candidates(text);
        return candidates.isEmpty() ? (text == null ? "" : text.trim()) : candidates.get(0);
    }

    /**
     * Complete shorter renderings, longest first, ending with the shortest complete one.
     * Empty when the text has no complete sentence or clause shorter than itself.
     */
    static List<String> candidates(String text) {
        List<String> result = new ArrayList<>();
        if (text == null) return result;
        text = text.trim();
        if (text.isEmpty()) return result;

        BreakIterator sentences = BreakIterator.getSentenceInstance(Locale.ROOT);
        sentences.setText(text);
        List<Integer> ends = new ArrayList<>();
        for (int end = sentences.next(); end != BreakIterator.DONE; end = sentences.next()) {
            if (end > 0 && end < text.length()) ends.add(end);
        }
        // Longest prefixes first: more sentences kept means more of the meaning.
        // A prefix whose last sentence only opens a condition ("如果…。") and leaves the
        // result to the next sentence is not clear, so it is skipped.
        for (int i = ends.size() - 1; i >= 0; i--) {
            int start = i == 0 ? 0 : ends.get(i - 1);
            String lastSentence = text.substring(start, ends.get(i)).trim();
            if (opensDependentClause(lastSentence) && !closesDependentClause(lastSentence)) continue;
            addCandidate(result, text, ends.get(i), true);
        }

        // Clauses only inside the first sentence, so a clause never drops a later sentence's lead-in.
        int firstSentenceEnd = ends.isEmpty() ? text.length() : ends.get(0);
        List<Integer> clauses = new ArrayList<>();
        for (int i = 0; i < firstSentenceEnd; ) {
            int cp = text.codePointAt(i);
            int next = i + Character.charCount(cp);
            if (isClausePunctuation(cp) && isClauseBreak(text, i, cp)) clauses.add(i);
            i = next;
        }
        for (int i = clauses.size() - 1; i >= 0; i--) {
            addCandidate(result, text, clauses.get(i), false);
        }
        return result;
    }

    private static void addCandidate(List<String> result, String text, int end, boolean sentence) {
        String candidate = stripTrailingJoiners(text.substring(0, end));
        if (candidate.isEmpty() || candidate.equals(text)) return;
        if (!sentence && !endsClauseCleanly(candidate)) return;
        // "如果余额不足，请先充值…" must not shorten to the dangling condition "如果余额不足".
        if (!sentence && opensDependentClause(candidate) && !closesDependentClause(candidate)) return;
        if (!isCompleteConcise(text, candidate)) return;
        if (!result.contains(candidate)) result.add(candidate);
    }

    /** A comma, semicolon or colon that joins clauses — not a thousands separator or decimal comma. */
    private static boolean isClauseBreak(String text, int index, int cp) {
        if (cp == ',' || cp == '，') {
            boolean digitBefore = index > 0 && Character.isDigit(text.codePointBefore(index));
            int after = index + 1;
            boolean digitAfter = after < text.length() && Character.isDigit(text.codePointAt(after));
            if (digitBefore && digitAfter) return false;
        }
        return true;
    }

    private static boolean isClausePunctuation(int cp) {
        return cp == ',' || cp == ';' || cp == ':' || cp == '，' || cp == '；' || cp == '：';
    }

    /** Remove trailing separators so the rendering never ends on ， 、 , ; : or a hyphen. */
    private static String stripTrailingJoiners(String value) {
        String out = value.trim();
        while (!out.isEmpty()) {
            int last = out.codePointBefore(out.length());
            if (Character.isWhitespace(last) || isJoiner(last)) {
                out = out.substring(0, out.length() - Character.charCount(last)).trim();
            } else break;
        }
        return out;
    }

    private static boolean isJoiner(int cp) {
        return cp == ',' || cp == '，' || cp == '、' || cp == ';' || cp == '；' || cp == ':' || cp == '：'
                || cp == '-' || cp == '—' || cp == '–' || cp == '－' || cp == 'ー';
    }

    /** A clause must keep a meaningful amount of the sentence: at least a few characters and words. */
    private static boolean endsClauseCleanly(String candidate) {
        int count = candidate.codePointCount(0, candidate.length());
        if (count < 4) return false;
        if (candidate.indexOf(' ') >= 0) {
            String[] words = candidate.split("\\s+");
            return words.length >= 3;
        }
        return true;
    }

    private static final String[] ZH_DEPENDENT = {"如果", "假如", "要是", "一旦", "虽然", "因为", "由于", "若", "当"};
    private static final String[] ZH_NOT_DEPENDENT = {"当前", "当然", "当时", "当地", "当天", "当初", "当中", "当年", "当今", "若干"};
    private static final String[] EN_DEPENDENT = {"if", "when", "unless", "although", "though", "because", "since"};
    private static final String[] ZH_RESULT = {"就", "则", "那么", "那", "便", "但是", "但", "可是", "却", "所以", "因此"};

    /** True when the text opens a condition, concession or reason that needs a following result. */
    static boolean opensDependentClause(String text) {
        if (text == null) return false;
        String t = text.trim();
        if (t.isEmpty()) return false;
        for (String no : ZH_NOT_DEPENDENT) if (t.startsWith(no)) return false;
        for (String dep : ZH_DEPENDENT) if (t.startsWith(dep)) return true;
        String lower = t.toLowerCase(Locale.ROOT);
        for (String dep : EN_DEPENDENT) {
            if (lower.startsWith(dep) && lower.length() > dep.length()
                    && !Character.isLetter(lower.charAt(dep.length()))) return true;
        }
        return false;
    }

    /** True when the dependent opening is answered inside the same text. */
    private static boolean closesDependentClause(String text) {
        String t = text.trim();
        for (String r : ZH_RESULT) if (t.contains(r)) return true;
        String lower = " " + t.toLowerCase(Locale.ROOT) + " ";
        if (lower.contains(" then ") || lower.contains(",")) {
            // An English condition followed by a comma and a main clause: "If X, do Y".
            int comma = t.indexOf(',');
            if (comma > 0 && comma < t.length() - 1 && t.substring(comma + 1).trim().split("\\s+").length >= 2) return true;
        }
        // Chinese condition answered after its comma: "如果余额不足，请先充值。"
        int comma = t.indexOf('，');
        if (comma > 0 && t.substring(comma + 1).trim().codePointCount(0, t.substring(comma + 1).trim().length()) >= 2) return true;
        return false;
    }

    /**
     * True when whole visible lines may be shown: the visible text is the full text, or ends a
     * complete sentence, or is a complete clear clause that is not a dangling condition.
     */
    static boolean visibleLinesAreComplete(String full, String visible) {
        if (full == null || visible == null) return false;
        String f = full.trim(), v = visible.trim();
        if (v.isEmpty()) return false;
        if (v.equals(f)) return true;
        if (!isCompleteConcise(f, v)) return false;
        int last = v.codePointBefore(v.length());
        boolean sentenceEnd = last == '。' || last == '！' || last == '？' || last == '.' || last == '!' || last == '?'
                || last == '"' || last == '”' || last == '’';
        if (sentenceEnd) return !(opensDependentClause(v) && !closesDependentClause(v));
        // Not a sentence end: accept only a clause boundary in the source that is clear on its own.
        if (!f.startsWith(v)) return false;
        String rest = f.substring(v.length()).trim();
        if (rest.isEmpty()) return true;
        int next = rest.codePointAt(0);
        boolean boundary = next == '，' || next == ',' || next == '；' || next == ';' || next == '：' || next == ':'
                || next == '、' || next == '\n';
        if (!boundary) return false;
        if (opensDependentClause(v) && !closesDependentClause(v)) return false;
        return endsClauseCleanly(v);
    }

    /** True when {@code chosen} is complete and clear: no ellipsis, no dangling joiner, no half word. */
    static boolean isCompleteConcise(String full, String chosen) {
        if (chosen == null) return false;
        String trimmed = chosen.trim();
        if (trimmed.isEmpty()) return false;
        if (trimmed.indexOf('…') >= 0 || trimmed.contains("...")) return false;
        int last = trimmed.codePointBefore(trimmed.length());
        if (isJoiner(last)) return false;
        String source = full == null ? trimmed : full.trim();
        if (trimmed.equals(source)) return true;
        if (!source.startsWith(trimmed)) return false;
        // The cut must fall on a boundary, not inside a word, number or hyphenated word.
        int at = trimmed.length();
        int following = source.codePointAt(at);
        if (isWordChar(last) && (isWordChar(following) || isInnerHyphen(source, at))) return false;
        if (Character.isDigit(last) && (following == ',' || following == '.' || following == '，')
                && at + 1 < source.length() && Character.isDigit(source.codePointAt(at + 1))) return false;
        return true;
    }

    private static boolean isWordChar(int cp) {
        return Character.isLetterOrDigit(cp);
    }

    private static boolean isInnerHyphen(String source, int at) {
        if (at >= source.length()) return false;
        int cp = source.codePointAt(at);
        if (cp != '-' && cp != '‐' && cp != '－') return false;
        int after = at + Character.charCount(cp);
        return after < source.length() && Character.isLetterOrDigit(source.codePointAt(after));
    }
}
