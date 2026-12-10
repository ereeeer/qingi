package com.suix.reader;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

final class BaiduTranslation {
    private static final String URL = "https://fanyi-api.baidu.com/api/trans/vip/translate";
    static final int CHUNK_BYTES = 1800;

    record Credentials(String appId, String key) {
        boolean configured() { return !appId.isEmpty() && !key.isEmpty(); }
    }

    static boolean supports(String from, String to) {
        return "zh".equals(to) && ("en".equals(from) || from != null && from.startsWith("en-"));
    }

    static String translate(List<String> pieces, Credentials credentials) throws IOException, JSONException {
        StringBuilder result = new StringBuilder();
        for (String text : pieces) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Translation cancelled");
            String salt = Integer.toString(ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE));
            String response = OnlineTranslation.post(URL,
                    form(text, credentials, salt).getBytes(StandardCharsets.UTF_8),
                    "application/x-www-form-urlencoded; charset=UTF-8", Map.of());
            if (result.length() > 0) result.append(' ');
            result.append(parse(response));
        }
        return result.toString();
    }

    static String form(String text, Credentials credentials, String salt) throws IOException {
        String input = credentials.appId() + text + salt + credentials.key();
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("MD5").digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IOException("Baidu request signature unavailable", unavailable);
        }
        StringBuilder signature = new StringBuilder(32);
        for (byte b : digest) signature.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return "q=" + URLEncoder.encode(text, "UTF-8") + "&from=en&to=zh&appid="
                + URLEncoder.encode(credentials.appId(), "UTF-8") + "&salt="
                + URLEncoder.encode(salt, "UTF-8") + "&sign=" + signature;
    }

    static String parse(String response) throws IOException, JSONException {
        JSONObject root = new JSONObject(response);
        int error = root.optInt("error_code", 0);
        if (error != 0) {
            if (error == 54003 || error == 54004 || error == 54005)
                throw new OnlineTranslation.HttpFailure(429);
            if (error == 52003 || error == 54001 || error == 58000)
                throw new OnlineTranslation.HttpFailure(403);
            throw new IOException("Baidu translation error " + error);
        }
        JSONArray rows = root.getJSONArray("trans_result");
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < rows.length(); i++) {
            if (i > 0) result.append('\n');
            result.append(rows.getJSONObject(i).getString("dst"));
        }
        String text = result.toString().trim();
        if (text.isEmpty()) throw new JSONException("Empty Baidu translation");
        return text;
    }
}
