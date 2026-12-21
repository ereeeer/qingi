package com.suix.reader;

import java.util.Locale;

final class LanguageCatalog {
    static String nativeName(String code) {
        Locale locale = Locale.forLanguageTag(code);
        return locale.getDisplayLanguage(locale);
    }

    static boolean matches(String code, String query) {
        String q = query.trim().toLowerCase(Locale.ROOT);
        return q.isEmpty() || code.equals(q) || SettingsStore.name(code).contains(q)
                || nativeName(code).toLowerCase(Locale.ROOT).contains(q)
                || Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH).toLowerCase(Locale.ROOT).contains(q);
    }

    static boolean removable(String code, String source, String target) {
        return !"en".equals(code) && !code.equals(source) && !code.equals(target);
    }
}
