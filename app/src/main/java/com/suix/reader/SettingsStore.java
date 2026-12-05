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
    static final String OCR = "ocr";
    static final String ONLINE = "online";
    static final String FONT_SCALE = "font_scale";
    static final String COMPARE = "compare";
    static final String BALL = "ball";
    static final String AZURE_KEY = "azure_key";
    static final String AZURE_REGION = "azure_region";
    static final int MIN_FONT_SCALE = 70;
    static final int MAX_FONT_SCALE = 130;

    static final String[] CODES = {"en", "zh", "ja", "ko", "fr", "de", "es", "it", "pt", "id", "vi", "nl"};
    static final String[] NAMES = {"英语", "中文", "日语", "韩语", "法语", "德语", "西班牙语", "意大利语", "葡萄牙语", "印度尼西亚语", "越南语", "荷兰语"};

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
        return prefs(context).getBoolean(ONLINE, false);
    }

    static float bodyTextSp(int percent) { return 14f * percent / 100f; }

    static int fontScale(Context context) {
        return Math.max(MIN_FONT_SCALE, Math.min(MAX_FONT_SCALE, prefs(context).getInt(FONT_SCALE, 100)));
    }

    static boolean compare(Context context) { return prefs(context).getBoolean(COMPARE, false); }

    static boolean ball(Context context) { return prefs(context).getBoolean(BALL, true); }

    static String name(String code) {
        for (int i = 0; i < CODES.length; i++) {
            if (CODES[i].equals(code)) return NAMES[i];
        }
        return code;
    }
}
