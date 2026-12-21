package com.suix.reader;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;
import android.text.TextUtils;

final class SettingsStore {
    static final String ACTIVE = "active";
    static final String SOURCE = "source";
    static final String TARGET = "target";
    static final String PADDLE = "paddle";
    static final String BERGAMOT = "bergamot";
    static final String ENGLISH_OCR = "english_ocr";
    static final String MEMORY_FIRST = "memory_first";
    static final String OCR = "ocr";
    static final String ONLINE = "online";
    static final String FONT_SCALE = "font_scale_v2";
    private static final String LEGACY_FONT_SCALE = "font_scale";
    static final String COMPARE = "compare";
    static final String BALL = "ball";
    static final String AZURE_KEY = "azure_key";
    static final String AZURE_REGION = "azure_region";
    static final String BAIDU_KEY = "baidu_key";
    static final String BAIDU_APP_ID = "baidu_app_id";
    static final int MIN_FONT_SCALE = 70;
    static final int MAX_FONT_SCALE = 150;
    static final int DEFAULT_FONT_SCALE = 125;

    // Exact supported language tags in the bundled ML Kit translation SDK.
    static final String[] CODES = {
        "en", "zh", "ja", "ko", "fr", "de", "es", "it", "pt", "id", "vi", "nl",
        "af", "ar", "be", "bg", "bn", "ca", "cs", "cy", "da", "el", "eo", "et",
        "fa", "fi", "ga", "gl", "gu", "he", "hi", "hr", "ht", "hu", "is", "ka",
        "kn", "lt", "lv", "mk", "mr", "ms", "mt", "no", "pl", "ro", "ru", "sk",
        "sl", "sq", "sv", "sw", "ta", "te", "th", "tl", "tr", "uk", "ur"
    };

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("reading", Context.MODE_PRIVATE);
    }

    static boolean granted(Context context) {
        String enabled = Settings.Secure.getString(
                context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        ComponentName service = new ComponentName(context, ReadingService.class);
        TextUtils.SimpleStringSplitter splitter = new TextUtils.SimpleStringSplitter(':');
        splitter.setString(enabled == null ? "" : enabled);
        for (String entry : splitter) {
            if (service.equals(ComponentName.unflattenFromString(entry))) return true;
        }
        return false;
    }

    static boolean active(Context context) {
        return prefs(context).getBoolean(ACTIVE, false) && granted(context);
    }

    static String source(Context context) {
        return prefs(context).getString(SOURCE, "en");
    }

    static String target(Context context) {
        return prefs(context).getString(TARGET, "zh");
    }

    static boolean ocr(Context context) {
        return Build.VERSION.SDK_INT >= 34 && prefs(context).getBoolean(OCR, true);
    }

    static boolean online(Context context) {
        return online(prefs(context));
    }

    static boolean online(SharedPreferences prefs) {
        // Older installations started offline unless they explicitly chose online.
        return prefs.getBoolean(ONLINE, !prefs.contains(ACTIVE));
    }

    static boolean firstActivation(Context context) {
        return !prefs(context).contains(ACTIVE);
    }

    static void setActive(Context context, boolean active) {
        SharedPreferences prefs = prefs(context);
        SharedPreferences.Editor edit = prefs.edit().putBoolean(ACTIVE, active);
        if (!prefs.contains(ONLINE)) edit.putBoolean(ONLINE, online(prefs));
        edit.apply();
    }

    static float bodyTextSp(int percent) { return 14f * percent / 100f; }

    static int fontScale(Context context) {
        SharedPreferences prefs = prefs(context);
        return effectiveFontScale(prefs.getInt(FONT_SCALE, 0), prefs.getInt(LEGACY_FONT_SCALE, 100));
    }

    static int effectiveFontScale(int saved, int legacy) {
        // An old 100% default gets the new reading default. Keep other custom sizes.
        int requested = saved == 0 ? (legacy == 100 ? DEFAULT_FONT_SCALE : legacy) : saved;
        return Math.max(MIN_FONT_SCALE, Math.min(MAX_FONT_SCALE, requested));
    }

    static int stepFontScale(int current, int delta) {
        int clamped = Math.max(MIN_FONT_SCALE, Math.min(MAX_FONT_SCALE, current));
        return Math.max(MIN_FONT_SCALE, Math.min(MAX_FONT_SCALE, clamped + delta));
    }

    static boolean compare(Context context) { return prefs(context).getBoolean(COMPARE, false); }

    static boolean ball(Context context) { return prefs(context).getBoolean(BALL, true); }

    static String name(String code) {
        return switch (code) {
            case "zh" -> "中文";
            case "ja" -> "日语";
            case "ko" -> "韩语";
            case "tl" -> "他加禄语";
            default -> java.util.Locale.forLanguageTag(code).getDisplayLanguage(java.util.Locale.SIMPLIFIED_CHINESE);
        };
    }
}
