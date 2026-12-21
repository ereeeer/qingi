package com.qingyi.translator.capture;

/**
 * 零正则分配的外文文本判定与规范化过滤器。
 */
public final class LanguageFilter {
    private LanguageFilter() {}

    public static String normalizeKey(CharSequence raw) {
        if (raw == null) return "";
        int len = raw.length();
        StringBuilder sb = new StringBuilder(Math.min(len, 256));
        boolean inSpace = true;
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (Character.isWhitespace(c) || c == '\u00A0') {
                if (!inSpace) {
                    sb.append(' ');
                    inSpace = true;
                }
            } else {
                sb.append(c);
                inSpace = false;
            }
        }
        int outLen = sb.length();
        if (outLen > 0 && sb.charAt(outLen - 1) == ' ') {
            sb.setLength(outLen - 1);
        }
        return sb.toString();
    }

    public static boolean shouldTranslate(String normalized) {
        if (normalized == null) return false;
        int len = normalized.length();
        if (len < 2 || len > 1800) return false;

        // 跳过纯 URL / 邮箱 / 代码路径
        if (normalized.startsWith("http://") || normalized.startsWith("https://")
                || normalized.startsWith("www.")) {
            return false;
        }
        if (normalized.indexOf(' ') < 0 && normalized.indexOf('@') > 0 && normalized.indexOf('.') > 0) {
            return false;
        }

        int latinLetters = 0;
        int kanaOrHangul = 0;
        int hanIdeographs = 0;
        int digits = 0;

        for (int i = 0; i < len; i++) {
            char c = normalized.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= 0x00C0 && c <= 0x024F)) {
                latinLetters++;
            } else if ((c >= 0x3040 && c <= 0x30FF) || (c >= 0xAC00 && c <= 0xD7AF)) {
                kanaOrHangul++;
            } else if (c >= 0x4E00 && c <= 0x9FFF) {
                hanIdeographs++;
            } else if (c >= '0' && c <= '9') {
                digits++;
            }
        }

        int totalAlpha = latinLetters + kanaOrHangul + hanIdeographs;
        if (totalAlpha == 0) return false;

        // 已是中文为主且不含日韩假名/谚文时跳过，避免重复盖住中文
        if (kanaOrHangul == 0 && hanIdeographs * 100 >= totalAlpha * 45) {
            return false;
        }
        if (kanaOrHangul >= 1) return true;
        if (latinLetters < 2) return false;
        // 避免把纯版本号、时间码（如 12:30 PM / v2.4.1 / 100km）误作正文遮盖
        if (latinLetters <= 2 && digits >= 2) return false;
        return true;
    }
}
