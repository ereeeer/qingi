package com.suix.reader;

import static org.junit.Assert.*;
import org.junit.Test;

public class LanguageCatalogTest {
    @Test public void searchAcceptsNamesAndCodes() {
        assertTrue(LanguageCatalog.matches("de","DE"));
        assertTrue(LanguageCatalog.matches("de"," deutsch "));
        assertTrue(LanguageCatalog.matches("ja","日语"));
        assertTrue(LanguageCatalog.matches("fr","French"));
        assertFalse(LanguageCatalog.matches("fr","中文"));
    }
    @Test public void selectedAndBaseLanguagesStayProtected() {
        assertFalse(LanguageCatalog.removable("en","ja","zh"));
        assertFalse(LanguageCatalog.removable("ja","ja","zh"));
        assertFalse(LanguageCatalog.removable("zh","ja","zh"));
        assertTrue(LanguageCatalog.removable("fr","ja","zh"));
    }
    @Test public void everyOptionHasALabel() {
        java.util.Set<String> unique = new java.util.HashSet<>();
        for(String code : SettingsStore.CODES){
            assertTrue(unique.add(code));
            assertFalse(SettingsStore.name(code).isEmpty());
            assertFalse(LanguageCatalog.nativeName(code).isEmpty());
            assertTrue(LanguageCatalog.matches(code,code));
        }
    }
}
