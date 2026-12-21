package com.qingyi.translator.capture;

import android.text.InputType;
import java.util.Locale;
import java.util.Set;

/**
 * 硬件级隐私与敏感页面守卫：
 * 自动避让密码框、正在编辑的输入框、锁屏、金融/密码管理器类敏感包名及助记词页面。
 */
public final class PrivacyGuard {
    private static final String[] SENSITIVE_PACKAGE_KEYWORDS = {
            "keyguard", "password", "bitwarden", "keepass", "1password",
            "authenticator", "totp", "alipay", "wallet", "unionpay", "bank"
    };

    private PrivacyGuard() {}

    public static boolean isSensitivePackage(String packageName, Set<String> userExcludedPackages) {
        if (packageName == null || packageName.isEmpty()) return true;
        if ("com.android.systemui".equals(packageName)) return true;
        if (userExcludedPackages != null && userExcludedPackages.contains(packageName)) return true;
        String lower = packageName.toLowerCase(Locale.ROOT);
        for (String kw : SENSITIVE_PACKAGE_KEYWORDS) {
            if (lower.contains(kw)) return true;
        }
        return false;
    }

    public static boolean isOwnUntranslatableWindow(String packageName, CharSequence windowTitle) {
        if (!"com.qingyi.translator".equals(packageName)) return false;
        String title = windowTitle == null ? "" : windowTitle.toString();
        // 允许跨进程 :benchmark 跟滚试炼场被当作外部目标窗口进行真实原位翻译验收
        return !title.contains("Benchmark") && !title.contains("试炼场");
    }

    public static boolean isPasswordInputType(int inputType) {
        if (inputType == 0) return false;
        int cls = inputType & InputType.TYPE_MASK_CLASS;
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        if (cls == InputType.TYPE_CLASS_TEXT) {
            return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
        }
        if (cls == InputType.TYPE_CLASS_NUMBER) {
            return variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
        }
        return false;
    }

    public static boolean shouldEvadeNode(boolean isPassword, boolean isEditable, int inputType) {
        return isPassword || isEditable || isPasswordInputType(inputType);
    }

    /**
     * 检测加密钱包助记词或高敏恢复码特征（连续多个编号短英文词或敏感提示头），触发整页静默避让。
     */
    public static boolean looksLikeRecoverySeedScreen(int numberedShortWordCount, String concatenatedSample) {
        if (numberedShortWordCount >= 12) return true;
        if (concatenatedSample == null) return false;
        String lower = concatenatedSample.toLowerCase(Locale.ROOT);
        return (lower.contains("recovery phrase") || lower.contains("seed phrase") || lower.contains("secret phrase"))
                && numberedShortWordCount >= 6;
    }
}
