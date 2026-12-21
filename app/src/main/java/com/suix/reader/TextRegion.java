package com.suix.reader;

import android.graphics.Color;
import android.graphics.Rect;

final class TextRegion {
    static final java.util.Comparator<TextRegion> COVER_ORDER = java.util.Comparator
            .comparing((TextRegion region) -> region.fromImage)
            .thenComparingLong(region -> (long) region.bounds.width() * region.bounds.height())
            .thenComparingInt(region -> region.bounds.top)
            .thenComparingInt(region -> region.bounds.left);

    record Lines(int count, int topInset, int bottomInset) {}
    final Lines lines;
    final Rect bounds;
    final Rect cover;
    final Rect clip;
    final CardPlacement.Box card;
    final String source;
    final int background;
    final int backgroundEnd;
    final boolean horizontalGradient;
    final int foreground;
    final boolean fromImage;
    final float lineHeight;
    final int alignment;
    final int fontStyle;
    final int group;
    final int nodeId;
    final boolean web;
    final boolean inkVerified;
    final boolean glyphFallback;
    final boolean complexBackgroundFallback;

    TextRegion(Rect bounds, String source, boolean fromImage, float lineHeight, int alignment,
               int background, int foreground) {
        this(bounds, null, source, fromImage, lineHeight, alignment, 0,
                background, background, false, foreground);
    }

    TextRegion(Rect bounds, Rect clip, String source, boolean fromImage, float lineHeight, int alignment,
               int fontStyle, int background, int backgroundEnd, boolean horizontalGradient, int foreground) {
        this(bounds, clip, source, fromImage, lineHeight, alignment, fontStyle, background,
                backgroundEnd, horizontalGradient, foreground, 0, 0, false, false, !fromImage, false, bounds, null, null);
    }

    private TextRegion(Rect bounds, Rect clip, String source, boolean fromImage, float lineHeight,
                       int alignment, int fontStyle, int background, int backgroundEnd,
                       boolean horizontalGradient, int foreground, int group, int nodeId, boolean web,
                       boolean inkVerified, boolean glyphFallback, boolean complexBackgroundFallback, Rect cover, Lines lines, CardPlacement.Box card) {
        this.card = card;
        this.lines = lines;
        this.bounds = new Rect(bounds);
        this.cover = new Rect(cover);
        this.clip = clip == null ? null : new Rect(clip);
        this.source = source;
        this.fromImage = fromImage;
        this.lineHeight = lineHeight;
        this.alignment = alignment;
        this.fontStyle = fontStyle;
        this.group = group;
        this.nodeId = nodeId;
        this.web = web;
        this.inkVerified = inkVerified;
        this.glyphFallback = glyphFallback;
        this.complexBackgroundFallback = complexBackgroundFallback;
        this.background = background;
        this.backgroundEnd = backgroundEnd;
        this.horizontalGradient = horizontalGradient;
        this.foreground = foreground;
    }

    TextRegion inGroup(int id, Rect viewport, boolean webText) {
        return new TextRegion(bounds, viewport, source, fromImage, lineHeight, alignment, fontStyle,
                background, backgroundEnd, horizontalGradient, foreground, id, nodeId, webText, inkVerified, glyphFallback, complexBackgroundFallback, cover, lines, card);
    }

    TextRegion fromNode(int id) {
        return new TextRegion(bounds, clip, source, fromImage, lineHeight, alignment, fontStyle,
                background, backgroundEnd, horizontalGradient, foreground, group, id, web, inkVerified, glyphFallback, complexBackgroundFallback, cover, lines, card);
    }

    TextRegion atPosition(Rect position, Rect viewport) {
        if (bounds.equals(position) && java.util.Objects.equals(clip, viewport)) return this;
        // Keep measured glyph overhangs when Android clips or resizes the paragraph bounds.
        Rect mask = new Rect(position.left + (cover.left - bounds.left), position.top + (cover.top - bounds.top),
                position.right + (cover.right - bounds.right), position.bottom + (cover.bottom - bounds.bottom));
        return new TextRegion(position, viewport, source, fromImage, lineHeight, alignment, fontStyle,
                background, backgroundEnd, horizontalGradient, foreground, group, nodeId, web,
                inkVerified, glyphFallback, complexBackgroundFallback, mask, lines,
                card == null ? null : CardPlacement.follow(card, cardBox(bounds), cardBox(position)));
    }

    static CardPlacement.Box cardBox(Rect rect) {
        return new CardPlacement.Box(rect.left, rect.top, rect.right, rect.bottom);
    }

    TextRegion withCard(CardPlacement.Box next) {
        if (fromImage || next == null || !next.contains(cardBox(bounds))) return this;
        return new TextRegion(bounds, clip, source, fromImage, lineHeight, alignment, fontStyle,
                background, backgroundEnd, horizontalGradient, foreground, group, nodeId, web,
                inkVerified, glyphFallback, complexBackgroundFallback, cover, lines, next);
    }

    TextRegion withCover(Rect mask) {
        return new TextRegion(bounds, clip, source, fromImage, lineHeight, alignment, fontStyle,
                background, backgroundEnd, horizontalGradient, foreground, group, nodeId, web,
                inkVerified, glyphFallback, complexBackgroundFallback, mask, lines, card);
    }

    TextRegion withLines(Lines sourceLines) {
        if (java.util.Objects.equals(lines, sourceLines)) return this;
        return new TextRegion(bounds, clip, source, fromImage, lineHeight, alignment, fontStyle, background,
                backgroundEnd, horizontalGradient, foreground, group, nodeId, web, inkVerified,
                glyphFallback, complexBackgroundFallback, cover, sourceLines, card);
    }

    TextRegion withGlyphFallback(boolean fallback) {
        return new TextRegion(bounds, clip, source, fromImage, lineHeight, alignment, fontStyle,
                background, backgroundEnd, horizontalGradient, foreground, group, nodeId, web,
                inkVerified, fallback, complexBackgroundFallback, cover, lines, card);
    }

    TextRegion withColors(int first, int last, boolean horizontal, int ink, boolean fallback) {
        return new TextRegion(bounds, clip, source, fromImage, lineHeight, alignment, fontStyle,
                first, last, horizontal, ink, group, nodeId, web, inkVerified, glyphFallback, fallback, cover, lines, card);
    }

    TextRegion withAppearance(float line, int align, int style, boolean hasInk) {
        return new TextRegion(bounds, clip, source, fromImage, line, align, style,
                background, backgroundEnd, horizontalGradient, foreground, group, nodeId, web, hasInk, glyphFallback, complexBackgroundFallback, cover, lines, card);
    }

    enum Eligibility { TRANSLATE, SHORT, TARGET_SCRIPT, OTHER }

    static boolean canTranslate(String text, String source, String target) {
        return eligibility(text, source, target) == Eligibility.TRANSLATE;
    }

    static Eligibility eligibility(String text, String source, String target) {
        if (text.length() < 2) return text.isEmpty() ? Eligibility.OTHER : Eligibility.SHORT;
        if (text.length() > 1400 || text.startsWith("http://")
                || text.startsWith("https://") || text.startsWith("@")) return Eligibility.OTHER;
        Character.UnicodeScript picked = sourceScript(source);
        int latin = 0, han = 0, kana = 0, hangul = 0, other = 0, selected = 0;
        for (int offset = 0; offset < text.length();) {
            int code = text.codePointAt(offset);
            offset += Character.charCount(code);
            if (!Character.isLetter(code)) continue;
            Character.UnicodeScript script = Character.UnicodeScript.of(code);
            if (script == picked) selected++;
            switch (script) {
                case LATIN -> latin++;
                case HAN -> han++;
                case HIRAGANA, KATAKANA -> kana++;
                case HANGUL -> hangul++;
                default -> other++;
            }
        }
        int all = latin + han + kana + hangul + other;
        if (all < 2) return Eligibility.SHORT;
        if ("auto".equals(source)) return "zh".equals(target) && han == all
                || "ja".equals(target) && kana > 0 && kana + han == all
                || "ko".equals(target) && hangul + han == all && hangul > 0
                ? Eligibility.TARGET_SCRIPT : Eligibility.TRANSLATE;
        boolean matches = switch (source) {
            case "ja" -> (kana > 0 || !target.equals("zh") && han > 0) && (kana + han) * 2 >= all;
            case "zh" -> kana == 0 && han * 2 >= all;
            case "ko" -> hangul * 2 >= all;
            default -> selected * 2 >= all;
        };
        return matches ? Eligibility.TRANSLATE : Eligibility.OTHER;
    }

    private static Character.UnicodeScript sourceScript(String source) {
        return switch (source) {
            case "be", "bg", "mk", "ru", "uk" -> Character.UnicodeScript.CYRILLIC;
            case "ar", "fa", "ur" -> Character.UnicodeScript.ARABIC;
            case "bn" -> Character.UnicodeScript.BENGALI;
            case "el" -> Character.UnicodeScript.GREEK;
            case "gu" -> Character.UnicodeScript.GUJARATI;
            case "he" -> Character.UnicodeScript.HEBREW;
            case "hi", "mr" -> Character.UnicodeScript.DEVANAGARI;
            case "ka" -> Character.UnicodeScript.GEORGIAN;
            case "kn" -> Character.UnicodeScript.KANNADA;
            case "ta" -> Character.UnicodeScript.TAMIL;
            case "te" -> Character.UnicodeScript.TELUGU;
            case "th" -> Character.UnicodeScript.THAI;
            default -> Character.UnicodeScript.LATIN;
        };
    }

    static int readableInk(int paper) {
        return Color.luminance(paper) < 0.35 ? 0xfff5f4f2 : 0xff181917;
    }
}
