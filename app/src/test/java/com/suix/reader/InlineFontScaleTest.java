package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class InlineFontScaleTest {
    @Test public void stepsFontScaleWithinConfiguredBounds() {
        assertEquals(135, SettingsStore.stepFontScale(125, 10));
        assertEquals(115, SettingsStore.stepFontScale(125, -10));
        assertEquals(SettingsStore.MAX_FONT_SCALE,
                SettingsStore.stepFontScale(SettingsStore.MAX_FONT_SCALE, 10));
        assertEquals(SettingsStore.MIN_FONT_SCALE,
                SettingsStore.stepFontScale(SettingsStore.MIN_FONT_SCALE, -10));
        assertEquals(SettingsStore.MIN_FONT_SCALE,
                SettingsStore.stepFontScale(SettingsStore.MIN_FONT_SCALE - 20, -10));
    }
}
