package com.suix.reader;

import java.util.Locale;

/**
 * Privacy guardrails for foreground window selection and in-tree sensitive content detection.
 * Any visible password or OS-marked sensitive descendant triggers full-page protection so
 * login, OTP, or payment screens are never scanned, screenshotted, or uploaded.
 */
final class PrivacyGuard {
    private static final String[] BLOCKED_TOKENS = {
            "systemui",
            "permissioncontroller",
            "packageinstaller",
            "keyguard",
            "biometric",
            "1password",
            "onepassword",
            "agilebits",
            "bitwarden",
            "keepass",
            "lastpass",
            "dashlane",
            "enpass",
            "authenticator"
    };

    static boolean triggersSensitivePage(boolean isPassword, boolean accessibilityDataSensitive,
                                         boolean visibleToUser) {
        return visibleToUser && (isPassword || accessibilityDataSensitive);
    }

    static boolean isBlockedPackage(String packageName, String selfPackage) {
        if (packageName == null || packageName.isEmpty()) return true;
        if (packageName.equals(selfPackage)
                || "android".equals(packageName)
                || "com.android.settings".equals(packageName)) {
            return true;
        }
        String lower = packageName.toLowerCase(Locale.ROOT);
        for (String token : BLOCKED_TOKENS) {
            if (lower.contains(token)) return true;
        }
        return false;
    }

    private PrivacyGuard() {}
}
