package com.qingyi.translator.translation;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.LruCache;
import java.util.Map;

/**
 * L0 双级译文缓存（内存 LRU + 轻量持久化存储）：
 * 已翻译的导航栏与正文在用户上下回滑时 <0.2ms 瞬时命中，零网络请求、零闪烁。
 */
public final class TranslationCache {
    private static final String PREF_CACHE = "qingyi_translation_cache_v1";
    private static final int MAX_DISK_ENTRIES = 500;

    private final LruCache<String, String> memoryCache = new LruCache<>(640);
    private final SharedPreferences diskPrefs;

    public TranslationCache(Context context) {
        this.diskPrefs = context.getApplicationContext().getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE);
        Map<String, ?> saved = diskPrefs.getAll();
        int loaded = 0;
        for (Map.Entry<String, ?> entry : saved.entrySet()) {
            if (entry.getValue() instanceof String val && !val.isEmpty()) {
                memoryCache.put(entry.getKey(), val);
                if (++loaded >= MAX_DISK_ENTRIES) break;
            }
        }
    }

    public String get(String normalizedSource) {
        if (normalizedSource == null || normalizedSource.isEmpty()) return null;
        return memoryCache.get(normalizedSource);
    }

    public void put(String normalizedSource, String translated) {
        if (normalizedSource == null || normalizedSource.isEmpty()
                || translated == null || translated.trim().isEmpty()) {
            return;
        }
        String clean = translated.trim();
        memoryCache.put(normalizedSource, clean);
        if (normalizedSource.length() <= 600 && clean.length() <= 600) {
            if (diskPrefs.getAll().size() > MAX_DISK_ENTRIES) {
                diskPrefs.edit().clear().putString(normalizedSource, clean).apply();
            } else {
                diskPrefs.edit().putString(normalizedSource, clean).apply();
            }
        }
    }
}
