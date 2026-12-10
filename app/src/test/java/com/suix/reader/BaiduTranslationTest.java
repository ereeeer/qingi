package com.suix.reader;

import org.json.JSONException;
import org.junit.Test;

import static org.junit.Assert.*;

public class BaiduTranslationTest {
    @Test public void signsUnescapedUtf8BeforeFormEncoding() throws Exception {
        var credentials = new BaiduTranslation.Credentials("1001", "demo-secret");
        assertEquals("q=Fish+%26+chips%3F+Caf%C3%A9&from=en&to=zh&appid=1001&salt=42"
                        + "&sign=5f9c5ed4c56b1d1fbc925fac4f146434",
                BaiduTranslation.form("Fish & chips? Café", credentials, "42"));
    }

    @Test public void readsTranslationRowsInOrder() throws Exception {
        assertEquals("第一行\n第二行", BaiduTranslation.parse(
                "{\"trans_result\":[{\"dst\":\"第一行\"},{\"dst\":\"第二行\"}]}"));
        assertThrows(JSONException.class, () -> BaiduTranslation.parse("{\"trans_result\":[]}"));
    }

    @Test public void distinguishesUnauthorisedAndLimitedResponses() {
        assertEquals(403, assertThrows(OnlineTranslation.HttpFailure.class,
                () -> BaiduTranslation.parse("{\"error_code\":\"52003\"}")).status);
        assertEquals(429, assertThrows(OnlineTranslation.HttpFailure.class,
                () -> BaiduTranslation.parse("{\"error_code\":\"54003\"}")).status);
    }

    @Test public void onlyRoutesDetectedEnglishToSimplifiedChinese() {
        assertTrue(BaiduTranslation.supports("en", "zh"));
        assertTrue(BaiduTranslation.supports("en-US", "zh"));
        assertFalse(BaiduTranslation.supports(null, "zh"));
        assertFalse(BaiduTranslation.supports("und", "zh"));
        assertFalse(BaiduTranslation.supports("fr", "zh"));
        assertFalse(BaiduTranslation.supports("en", "ja"));
    }
}
