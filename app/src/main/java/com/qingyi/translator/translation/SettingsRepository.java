package com.qingyi.translator.translation;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * 持久化配置存储（固定包名与固化签名确保跨版本覆盖安装后所有设置 100% 保留）。
 */
public final class SettingsRepository {
    private static final String PREFS_NAME = "qingyi_settings_v1";
    private static final String KEY_ENABLED = "translation_enabled";
    private static final String KEY_ENGINE_MODE = "engine_mode";
    private static final String KEY_OCR_ENABLED = "idle_ocr_enabled";
    private static final String KEY_CUSTOM_API_URL = "custom_api_url";
    private static final String KEY_CUSTOM_API_KEY = "custom_api_key";
    private static final String KEY_CUSTOM_API_MODEL = "custom_api_model";
    private static final String KEY_EXCLUDED_PKGS = "excluded_packages";

    public enum EngineMode {
        OFFLINE_FIRST,
        SMART_ONLINE,
        CUSTOM_AI_API
    }

    private final SharedPreferences prefs;

    public SettingsRepository(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public boolean isTranslationEnabled() {
        return prefs.getBoolean(KEY_ENABLED, true);
    }

    public void setTranslationEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    public EngineMode getEngineMode() {
        String raw = prefs.getString(KEY_ENGINE_MODE, EngineMode.OFFLINE_FIRST.name());
        try {
            return EngineMode.valueOf(raw);
        } catch (IllegalArgumentException e) {
            return EngineMode.OFFLINE_FIRST;
        }
    }

    public void setEngineMode(EngineMode mode) {
        prefs.edit().putString(KEY_ENGINE_MODE, mode.name()).apply();
    }

    public boolean isIdleOcrEnabled() {
        return prefs.getBoolean(KEY_OCR_ENABLED, true);
    }

    public void setIdleOcrEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_OCR_ENABLED, enabled).apply();
    }

    public String getCustomApiUrl() {
        return prefs.getString(KEY_CUSTOM_API_URL, "https://api.openai.com/v1/chat/completions");
    }

    public String getCustomApiKey() {
        return prefs.getString(KEY_CUSTOM_API_KEY, "");
    }

    public String getCustomApiModel() {
        return prefs.getString(KEY_CUSTOM_API_MODEL, "gpt-4o-mini");
    }

    public void saveCustomApiConfig(String url, String apiKey, String model) {
        prefs.edit()
                .putString(KEY_CUSTOM_API_URL, url == null ? "" : url.trim())
                .putString(KEY_CUSTOM_API_KEY, apiKey == null ? "" : apiKey.trim())
                .putString(KEY_CUSTOM_API_MODEL, model == null || model.trim().isEmpty() ? "gpt-4o-mini" : model.trim())
                .apply();
    }

    public Set<String> getExcludedPackages() {
        Set<String> set = prefs.getStringSet(KEY_EXCLUDED_PKGS, Collections.emptySet());
        return set == null ? Collections.emptySet() : new HashSet<>(set);
    }

    public void registerListener(SharedPreferences.OnSharedPreferenceChangeListener listener) {
        prefs.registerOnSharedPreferenceChangeListener(listener);
    }

    public void unregisterListener(SharedPreferences.OnSharedPreferenceChangeListener listener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener);
    }
}
