package com.suix.reader;

import java.util.Arrays;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.*;

public class OfflineLanguagesTest {
    @Test public void catalogMatchesThePinnedMlKitSdk() {
        Set<String> configured = Set.copyOf(Arrays.asList(SettingsStore.CODES));
        assertEquals(59, configured.size());
        assertEquals(SettingsStore.CODES.length, configured.size());
        assertEquals(Set.copyOf(com.google.mlkit.nl.translate.TranslateLanguage.getAllLanguages()), configured);
        assertFalse(SettingsStore.name("ru").isEmpty());
    }

    @Test public void allowsReadableNonLatinSourceTextForTheNewLanguages() {
        assertTrue(TextRegion.canTranslate("Сегодня хорошая погода.", "ru", "zh"));
        assertTrue(TextRegion.canTranslate("مرحبا بكم في المدينة", "ar", "zh"));
        assertTrue(TextRegion.canTranslate("สวัสดีครับ", "th", "zh"));
        assertTrue(TextRegion.canTranslate("आप कैसे हैं", "hi", "zh"));
        assertTrue(TextRegion.canTranslate("Γεια σας φίλοι", "el", "fr"));
        assertTrue(TextRegion.canTranslate("שלום וברכה", "he", "ru"));
        assertTrue(TextRegion.canTranslate("Bonjour tout le monde", "fr", "ja"));
    }

    @Test public void preservesWrongScriptAndLinkFiltering() {
        assertFalse(TextRegion.canTranslate("Bonjour tout le monde", "ru", "zh"));
        assertFalse(TextRegion.canTranslate("https://example.org", "fr", "zh"));
        assertFalse(TextRegion.canTranslate("这段文字原本就是中文", "ru", "zh"));
        assertFalse(TextRegion.canTranslate("한", "ko", "zh"));
    }
}
