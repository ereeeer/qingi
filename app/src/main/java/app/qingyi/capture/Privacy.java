package app.qingyi.capture;

import java.util.regex.Pattern;

/** Conservative heuristics in addition to the OS flags and the one-app allowlist. */
public final class Privacy {
    private static final Pattern EXCLUDED = Pattern.compile(
            "(?i)bank|wallet|authenticat|password|keyguard|paytm|paypal|alipay|settings|systemui|permissioncontroller|launcher|keychain|credential|keyboard|inputmethod|packageinstaller|vault|securitycenter");
    private static final Pattern PROTECTED = Pattern.compile(
            "(?i)\\b(?:pass\\s?(?:word|code)|sign[ -]?in|log[ -]?in|one[ -]?time (?:password|code)|otp|pin code|verification code|credit card|card number|cvv|checkout|confirm payment|seed phrase|private key|bank account|recovery phrase)\\b|密码|口令|验证码|登录|登入|付款|支付|银行卡|助记词|私钥|身份验证|安全码");
    private static final Pattern PRIVATE_TEXT = Pattern.compile(
            "(?i)https?://|www\\.|[\\w.%-]+@|(?:\\d[ \\-]?){6,}|(?:token|bearer|api[_ -]?key)\\b|\\b[a-z0-9_/-]{30,}");
    private static final Pattern ENGLISH = Pattern.compile("[A-Za-z]{3,}");
    private static final Pattern OTHER_SCRIPT = Pattern.compile("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}\\p{IsCyrillic}]");

    public static boolean excluded(String pkg) {
        return pkg == null || pkg.isBlank() || EXCLUDED.matcher(pkg).find();
    }
    public static boolean protectedPage(CharSequence s) {
        return s != null && PROTECTED.matcher(s).find();
    }
    public static boolean candidate(String s) {
        return s.length() >= 3 && s.length() <= 2400 && ENGLISH.matcher(s).find()
                && !OTHER_SCRIPT.matcher(s).find() && !PRIVATE_TEXT.matcher(s).find()
                && !protectedPage(s);
    }
    private Privacy() {}
}
