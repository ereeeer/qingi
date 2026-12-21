package com.suix.reader;

import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import javax.net.ssl.HttpsURLConnection;

final class OnlineTranslation {
    private static final String AZURE = "https://api.cognitive.microsofttranslator.com/translate";
    private static final int RESPONSE_LIMIT = 96 * 1024;

    static long remoteWaitMillis(int chunks) {
        return Math.min(25_000, 5_800L + Math.max(0, chunks - 1) * 2_200L);
    }

    /** Match sequential chunk GETs so sole-route MyMemory requests can finish reliably. */
    static long myMemoryWaitMillis(int chunks) {
        return Math.min(25_000L, MemoryCircuit.MYMEMORY_TIMEOUT_MS + Math.max(0, chunks - 1) * 2_200L);
    }

    static String memory(String from, String to, List<String> pieces) throws IOException, JSONException {
        if (from == null || "und".equals(from)) throw new IOException("Source language unavailable");
        List<String> translated = new ArrayList<>();
        for (String piece : pieces) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Translation cancelled");
            String address = Uri.parse("https://api.mymemory.translated.net/get").buildUpon()
                    .appendQueryParameter("q", piece)
                    .appendQueryParameter("langpair", language(from) + '|' + language(to))
                    .build().toString();
            translated.add(parseBackup(get(address)));
        }
        return android.text.TextUtils.join(" ", translated);
    }

    static String apertium(String from, String to, String text) throws IOException, JSONException {
        String pair = apertiumPair(from, to);
        if (pair == null) throw new IOException("Apertium does not support this language pair");
        String address = Uri.parse("https://apertium.org/apy/translate").buildUpon()
                .appendQueryParameter("q", text).appendQueryParameter("langpair", pair)
                .appendQueryParameter("markUnknown", "no").build().toString();
        return parseBackup(get(address));
    }

    static String apertiumPair(String from, String to) {
        if (from == null || to == null) return null;
        return switch (from + "-" + to) {
            case "en-es" -> "eng|spa";
            case "es-en" -> "spa|eng";
            case "es-pt" -> "spa|por";
            case "pt-es" -> "por|spa";
            case "es-fr" -> "spa|fra";
            case "fr-es" -> "fra|spa";
            case "es-it" -> "spa|ita";
            case "it-es" -> "ita|spa";
            default -> null;
        };
    }

    static List<String> splitUtf8(String text, int limit) {
        if (limit < 4) throw new IllegalArgumentException("The limit must allow a Unicode code point");
        List<String> pieces = new ArrayList<>();
        int start = 0, end = 0, bytes = 0, boundary = 0;
        while (end < text.length()) {
            int cp = text.codePointAt(end);
            int width = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (bytes + width > limit) {
                int cut = boundary > start ? boundary : end;
                String part = text.substring(start, cut).trim();
                if (!part.isEmpty()) pieces.add(part);
                start = end = cut;
                bytes = 0;
                continue;
            }
            bytes += width;
            end += Character.charCount(cp);
            if (Character.isWhitespace(cp) || ".!?。！？；".indexOf(cp) >= 0) boundary = end;
        }
        if (start < text.length()) pieces.add(text.substring(start).trim());
        return pieces;
    }

    static String parseBackup(String response) throws IOException, JSONException {
        JSONObject root = new JSONObject(response);
        int status = root.getInt("responseStatus");
        if (status != 200) throw new HttpFailure(status);
        String value = root.getJSONObject("responseData").getString("translatedText").trim();
        if (value.isEmpty()) throw new JSONException("Empty backup translation");
        return value.replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
    }

    private static String get(String address) throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) new URL(address).openConnection();
        connection.setConnectTimeout(2400);
        connection.setReadTimeout(3300);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        try {
            return read(connection);
        } finally {
            connection.disconnect();
        }
    }

    static <T> T awaitProvider(Future<T> future, long waitMs)
            throws IOException, JSONException, TimeoutException {
        if (future == null) throw new IOException("Translation providers busy");
        try {
            return future.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Translation cancelled");
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof IOException unavailable) throw unavailable;
            if (cause instanceof JSONException invalidResponse) throw invalidResponse;
            throw new IOException("Translation provider failed");
        }
    }

    interface BatchProvider {
        List<String> translate(List<String> texts) throws IOException, JSONException;
    }

    interface SingleProvider {
        String translate(String text) throws IOException, JSONException;
    }

    record BatchResult(Map<String, String> values, boolean rateLimited) {}

    static BatchResult routed(List<String> texts, BatchProvider primary, SingleProvider fallback) {
        Map<String, String> translated = new HashMap<>();
        if (texts.isEmpty() || Thread.currentThread().isInterrupted()) return new BatchResult(translated, false);
        if (primary != null) {
            try {
                List<String> response = primary.translate(texts);
                if (response.size() != texts.size()) throw new JSONException("Unexpected batch length");
                for (int i = 0; i < texts.size(); i++) translated.put(texts.get(i), response.get(i));
                return new BatchResult(translated, false);
            } catch (IOException | JSONException ignored) {
                // The secondary provider receives the original text if the batch fails.
            }
        }
        boolean rateLimited = false;
        for (String text : texts) {
            if (Thread.currentThread().isInterrupted()) break;
            try {
                translated.put(text, fallback.translate(text));
            } catch (HttpFailure failure) {
                rateLimited |= failure.status == 429;
            } catch (IOException | JSONException ignored) {
                // Other entries in the batch can still succeed.
            }
        }
        return new BatchResult(translated, rateLimited);
    }

    static List<String> microsoft(String to, List<String> texts, String key, String region)
            throws IOException, JSONException {
        String address = Uri.parse(AZURE).buildUpon().appendQueryParameter("api-version", "3.0")
                .appendQueryParameter("to", "zh".equals(to) ? "zh-Hans" : to).build().toString();
        JSONArray request = new JSONArray();
        for (String text : texts) request.put(new JSONObject().put("Text", text));
        Map<String, String> headers = new HashMap<>();
        headers.put("Ocp-Apim-Subscription-Key", key);
        if (!region.isEmpty()) headers.put("Ocp-Apim-Subscription-Region", region);
        return parseMicrosoft(post(address, request.toString().getBytes(StandardCharsets.UTF_8),
                "application/json; charset=UTF-8", headers), texts.size());
    }

    static List<String> parseMicrosoft(String response, int count) throws JSONException {
        JSONArray rows = new JSONArray(response);
        if (rows.length() != count) throw new JSONException("Unexpected number of translated items");
        List<String> translated = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String text = rows.getJSONObject(i).getJSONArray("translations")
                    .getJSONObject(0).getString("text").trim();
            if (text.isEmpty()) throw new JSONException("Empty translation");
            translated.add(text);
        }
        return translated;
    }

    static String post(String address, byte[] payload, String type, Map<String, String> headers)
            throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) new URL(address).openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(2600);
        connection.setReadTimeout(4200);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", type);
        for (Map.Entry<String, String> header : headers.entrySet()) {
            connection.setRequestProperty(header.getKey(), header.getValue());
        }
        connection.setFixedLengthStreamingMode(payload.length);
        try {
            try (OutputStream out = connection.getOutputStream()) {
                out.write(payload);
            }
            return read(connection);
        } finally {
            connection.disconnect();
        }
    }

    private static String read(HttpsURLConnection connection) throws IOException {
        int status = connection.getResponseCode();
        if (status != 200) throw new HttpFailure(status);
        try (InputStream in = connection.getInputStream()) {
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = in.read(buffer)) != -1) {
                if (response.size() + count > RESPONSE_LIMIT) throw new IOException("Response exceeds limit");
                response.write(buffer, 0, count);
            }
            return new String(response.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String language(String tag) {
        return "zh".equals(tag) ? "zh-CN" : tag;
    }

    static final class HttpFailure extends IOException {
        final int status;

        HttpFailure(int status) {
            super("Translation HTTP " + status);
            this.status = status;
        }
    }

    private OnlineTranslation() {}
}
