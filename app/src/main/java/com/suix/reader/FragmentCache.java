package com.suix.reader;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Gemini reply 1 item 3：跨帧缓存归一化文本与测量结果，减少重复计算。
 * 键必须包含会影响结果的 text/width/size/locale 等；调用方负责拼好 key。
 */
final class FragmentCache {
    private static final int MAX_ENTRIES = 256;

    /** Glyph / layout metrics. Pads/alignment used by accessibility glyph fallback. */
    record GlyphMeasure(float width, float height, int firstInk, int lastInk, int lineCount,
                        int alignment, int leftPad, int topPad, int rightPad, int bottomPad) {
        GlyphMeasure(float width, float height, int hash) {
            this(width, height, 0, Math.round(height), 1, 0, 0, 0, 0, 0);
        }
        static GlyphMeasure ofLayout(float width, float height, int firstInk, int lastInk, int lineCount) {
            return new GlyphMeasure(width, height, firstInk, lastInk, lineCount, 0, 0, 0, 0, 0);
        }
    }

    private final LinkedHashMap<String, String> normalized = new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> e) {
            return size() > MAX_ENTRIES;
        }
    };
    private final LinkedHashMap<String, GlyphMeasure> glyphs = new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, GlyphMeasure> e) {
            return size() > MAX_ENTRIES;
        }
    };
    private final LinkedHashMap<String, Object> memo = new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Object> e) {
            return size() > MAX_ENTRIES;
        }
    };
    private int normalizeHits, normalizeMisses, glyphHits, glyphMisses, memoHits, memoMisses;

    synchronized String normalize(String raw) {
        if (raw == null) return "";
        String hit = normalized.get(raw);
        if (hit != null) {
            normalizeHits++;
            return hit;
        }
        normalizeMisses++;
        String value = raw.replace('\u00A0', ' ').replaceAll("[\\t\\x0B\\f\\r]+", " ").trim();
        value = value.replaceAll(" +", " ");
        normalized.put(raw, value);
        return value;
    }

    synchronized GlyphMeasure glyph(String key, Supplier<GlyphMeasure> compute) {
        GlyphMeasure hit = glyphs.get(key);
        if (hit != null) {
            glyphHits++;
            return hit;
        }
        glyphMisses++;
        GlyphMeasure value = compute.get();
        if (value != null) glyphs.put(key, value);
        return value;
    }

    synchronized GlyphMeasure glyphIfPresent(String key) {
        GlyphMeasure hit = glyphs.get(key);
        if (hit != null) glyphHits++;
        return hit;
    }

    @SuppressWarnings("unchecked")
    synchronized <T> T memo(String key, Supplier<T> compute) {
        Object hit = memo.get(key);
        if (hit != null) {
            memoHits++;
            return (T) hit;
        }
        memoMisses++;
        T value = compute.get();
        if (value != null) memo.put(key, value);
        return value;
    }

    @SuppressWarnings("unchecked")
    synchronized <T> T memoPeek(String key) {
        Object hit = memo.get(key);
        if (hit != null) {
            memoHits++;
            return (T) hit;
        }
        return null;
    }

    synchronized void memoStore(String key, Object value) {
        if (key == null || value == null) return;
        memo.put(key, value);
    }

    synchronized void clear() {
        normalized.clear();
        glyphs.clear();
        memo.clear();
    }

    synchronized int normalizedSize() { return normalized.size(); }
    synchronized int glyphSize() { return glyphs.size(); }
    synchronized int normalizeHits() { return normalizeHits; }
    synchronized int normalizeMisses() { return normalizeMisses; }
    synchronized int glyphHits() { return glyphHits; }
    synchronized int glyphMisses() { return glyphMisses; }
    synchronized int memoHits() { return memoHits; }
    synchronized int memoMisses() { return memoMisses; }
}
