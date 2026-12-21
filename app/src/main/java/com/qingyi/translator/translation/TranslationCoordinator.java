package com.qingyi.translator.translation;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;
import com.qingyi.translator.metrics.AcceptanceMetrics;
import com.qingyi.translator.model.DocumentBlock;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 分层翻译引擎调度器：
 * 1. L0 缓存 + 高频内置词库瞬时命中（<1ms）；
 * 2. L2 自定义 OpenAI 兼容 AI 引擎（整屏上下文结构化合批，保留语气与术语一致性，22s 充裕等待预算）；
 * 3. L1 智能在线通道（16s 等待预算）与 ML Kit 本地离线神经网络兜底，在途请求自动去重（Single-Flight）。
 */
public final class TranslationCoordinator {
    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int ONLINE_READ_TIMEOUT_MS = 16_000;
    private static final int AI_BATCH_READ_TIMEOUT_MS = 24_000;

    private final SettingsRepository settings;
    private final TranslationCache cache;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService networkPool = Executors.newFixedThreadPool(3);
    private final Set<String> inFlightKeys = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private volatile Translator mlKitEnZh;
    private volatile boolean mlKitModelReady = false;

    public TranslationCoordinator(Context context, SettingsRepository settings) {
        this.settings = settings;
        this.cache = new TranslationCache(context);
        warmupOfflineTranslatorAsync();
    }

    public String lookupInstant(String normalizedKey) {
        String cached = cache.get(normalizedKey);
        if (cached != null) {
            AcceptanceMetrics.INSTANCE.recordCacheHit();
            return cached;
        }
        String builtin = BuiltinLexicon.lookup(normalizedKey);
        if (builtin != null) {
            cache.put(normalizedKey, builtin);
            AcceptanceMetrics.INSTANCE.recordCacheHit();
            return builtin;
        }
        return null;
    }

    /**
     * 提交当前屏幕可见尚未命中缓存的外文块集合，按所选引擎分层异步翻译，完成后回调主线程。
     */
    public void requestBatch(
            String appPackageContext,
            List<DocumentBlock> missingBlocks,
            BiConsumer<String, String> onResolvedOnMain
    ) {
        if (missingBlocks == null || missingBlocks.isEmpty()) return;

        List<DocumentBlock> freshToDispatch = new ArrayList<>();
        for (DocumentBlock b : missingBlocks) {
            String key = b.normalizedKey();
            String instant = lookupInstant(key);
            if (instant != null) {
                mainHandler.post(() -> onResolvedOnMain.accept(key, instant));
                continue;
            }
            if (inFlightKeys.add(key)) {
                AcceptanceMetrics.INSTANCE.recordTranslationDispatched();
                freshToDispatch.add(b);
            }
        }
        if (freshToDispatch.isEmpty()) return;

        SettingsRepository.EngineMode mode = settings.getEngineMode();
        if (mode == SettingsRepository.EngineMode.CUSTOM_AI_API && !settings.getCustomApiKey().isEmpty()) {
            networkPool.execute(() -> runCustomAiContextBatch(appPackageContext, freshToDispatch, onResolvedOnMain));
            return;
        }

        for (DocumentBlock block : freshToDispatch) {
            networkPool.execute(() -> runSingleTiered(block, mode, onResolvedOnMain));
        }
    }

    private void runCustomAiContextBatch(
            String appPkg,
            List<DocumentBlock> batch,
            BiConsumer<String, String> callback
    ) {
        // 每次最多将 10 段同屏元素合批注入上下文，兼顾响应速度与语境一致性
        int step = 10;
        for (int start = 0; start < batch.size(); start += step) {
            List<DocumentBlock> slice = batch.subList(start, Math.min(batch.size(), start + step));
            try {
                JSONArray items = new JSONArray();
                for (int i = 0; i < slice.size(); i++) {
                    DocumentBlock b = slice.get(i);
                    JSONObject item = new JSONObject();
                    item.put("id", i);
                    item.put("role", b.uiControl() ? "UI_BUTTON_OR_LABEL" : "ARTICLE_OR_FEED_TEXT");
                    item.put("text", b.sourceText());
                    items.put(item);
                }

                String sysPrompt = "你是「轻译」原位翻译引擎。用户正在浏览应用 (" + appPkg + ")。"
                        + "请将输入的 JSON 数组中的外文自然、准确地译为简体中文。"
                        + "UI_BUTTON_OR_LABEL 必须简洁地道（如 Follow->关注, Post->发帖），"
                        + "ARTICLE_OR_FEED_TEXT 必须通顺自然、忠实保留原语气。"
                        + "仅输出 JSON 数组：[{\"id\":0,\"zh\":\"译文\"},...]，不要任何多余解释。";

                JSONObject payload = new JSONObject();
                payload.put("model", settings.getCustomApiModel());
                payload.put("temperature", 0.2);
                JSONArray messages = new JSONArray();
                messages.put(new JSONObject().put("role", "system").put("content", sysPrompt));
                messages.put(new JSONObject().put("role", "user").put("content", items.toString()));
                payload.put("messages", messages);

                String rawResp = postJson(settings.getCustomApiUrl(), settings.getCustomApiKey(),
                        payload.toString(), AI_BATCH_READ_TIMEOUT_MS);
                if (rawResp != null) {
                    JSONArray parsed = extractAiArray(rawResp);
                    if (parsed != null) {
                        boolean[] resolvedFlags = new boolean[slice.size()];
                        for (int i = 0; i < parsed.length(); i++) {
                            JSONObject obj = parsed.optJSONObject(i);
                            if (obj == null) continue;
                            int id = obj.optInt("id", -1);
                            String zh = obj.optString("zh", "").trim();
                            if (id >= 0 && id < slice.size() && !zh.isEmpty()) {
                                resolvedFlags[id] = true;
                                completeKey(slice.get(id).normalizedKey(), zh, callback);
                            }
                        }
                        for (int i = 0; i < slice.size(); i++) {
                            if (!resolvedFlags[i]) {
                                runSingleTiered(slice.get(i), SettingsRepository.EngineMode.SMART_ONLINE, callback);
                            }
                        }
                        continue;
                    }
                }
            } catch (Throwable ignored) {
            }
            // AI 接口不可达或格式异常时优雅降级至智能在线/离线通道，绝不丢段留白
            for (DocumentBlock b : slice) {
                runSingleTiered(b, SettingsRepository.EngineMode.SMART_ONLINE, callback);
            }
        }
    }

    private void runSingleTiered(
            DocumentBlock block,
            SettingsRepository.EngineMode mode,
            BiConsumer<String, String> callback
    ) {
        String key = block.normalizedKey();
        try {
            String result = null;
            if (mode == SettingsRepository.EngineMode.OFFLINE_FIRST) {
                result = translateOfflineMlKit(block.sourceText());
                if (result == null) {
                    result = translateSmartOnline(block.sourceText());
                }
            } else {
                result = translateSmartOnline(block.sourceText());
                if (result == null) {
                    result = translateOfflineMlKit(block.sourceText());
                }
            }
            completeKey(key, result, callback);
        } catch (Throwable t) {
            completeKey(key, null, callback);
        }
    }

    private void completeKey(String normalizedKey, String translated, BiConsumer<String, String> callback) {
        inFlightKeys.remove(normalizedKey);
        if (translated != null && !translated.trim().isEmpty()
                && !translated.trim().equalsIgnoreCase(normalizedKey)) {
            String clean = translated.trim();
            cache.put(normalizedKey, clean);
            AcceptanceMetrics.INSTANCE.recordTranslationResult(true);
            mainHandler.post(() -> callback.accept(normalizedKey, clean));
        } else {
            AcceptanceMetrics.INSTANCE.recordTranslationResult(false);
        }
    }

    private String translateOfflineMlKit(String text) {
        Translator tr = mlKitEnZh;
        if (tr == null || !mlKitModelReady) return null;
        AtomicReference<String> ref = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        tr.translate(text)
                .addOnSuccessListener(res -> {
                    ref.set(res);
                    latch.countDown();
                })
                .addOnFailureListener(err -> latch.countDown());
        try {
            latch.await(4, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return ref.get();
    }

    private String translateSmartOnline(String text) {
        // 通道 1：Google GTX 公共翻译端点（支持自动语种检测与长段落，16s 宽裕超时预算）
        try {
            String encoded = URLEncoder.encode(text, StandardCharsets.UTF_8.name());
            String urlStr = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=zh-CN&dt=t&q=" + encoded;
            String body = getHttp(urlStr, ONLINE_READ_TIMEOUT_MS);
            if (body != null && body.startsWith("[")) {
                JSONArray outer = new JSONArray(body);
                JSONArray sentences = outer.optJSONArray(0);
                if (sentences != null) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < sentences.length(); i++) {
                        JSONArray seg = sentences.optJSONArray(i);
                        if (seg != null && !seg.isNull(0)) {
                            sb.append(seg.optString(0, ""));
                        }
                    }
                    if (sb.length() > 0) return sb.toString();
                }
            }
        } catch (Throwable ignored) {
        }

        // 通道 2：MyMemory 备用在线翻译通道（同样赋予 16s 预算）
        try {
            if (text.length() <= 480) {
                String encoded = URLEncoder.encode(text, StandardCharsets.UTF_8.name());
                String body = getHttp("https://api.mymemory.translated.net/get?q=" + encoded + "&langpair=en|zh-CN",
                        ONLINE_READ_TIMEOUT_MS);
                if (body != null) {
                    JSONObject obj = new JSONObject(body);
                    JSONObject data = obj.optJSONObject("responseData");
                    if (data != null) {
                        String tr = data.optString("translatedText", "").trim();
                        if (!tr.isEmpty() && !tr.contains("MYMEMORY WARNING")) {
                            return tr;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void warmupOfflineTranslatorAsync() {
        try {
            TranslatorOptions options = new TranslatorOptions.Builder()
                    .setSourceLanguage(TranslateLanguage.ENGLISH)
                    .setTargetLanguage(TranslateLanguage.CHINESE)
                    .build();
            mlKitEnZh = Translation.getClient(options);
            DownloadConditions conditions = new DownloadConditions.Builder().build();
            mlKitEnZh.downloadModelIfNeeded(conditions)
                    .addOnSuccessListener(unused -> mlKitModelReady = true);
        } catch (Throwable ignored) {
        }
    }

    private static JSONArray extractAiArray(String rawResponse) throws Exception {
        JSONObject root = new JSONObject(rawResponse);
        JSONArray choices = root.optJSONArray("choices");
        if (choices == null || choices.length() == 0) return null;
        String content = choices.getJSONObject(0).getJSONObject("message").optString("content", "").trim();
        int start = content.indexOf('[');
        int end = content.lastIndexOf(']');
        if (start >= 0 && end > start) {
            return new JSONArray(content.substring(start, end + 1));
        }
        return null;
    }

    private static String getHttp(String urlStr, int readTimeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) Qingyi/0.1");
            if (conn.getResponseCode() != 200) return null;
            return readStream(conn.getInputStream());
        } finally {
            conn.disconnect();
        }
    }

    private static String postJson(String urlStr, String bearerKey, String jsonBody, int readTimeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(readTimeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("Authorization", "Bearer " + bearerKey);
            byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
            if (conn.getResponseCode() != 200) return null;
            return readStream(conn.getInputStream());
        } finally {
            conn.disconnect();
        }
    }

    private static String readStream(InputStream is) throws Exception {
        StringBuilder sb = new StringBuilder(512);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            char[] buf = new char[1024];
            int n;
            while ((n = reader.read(buf)) != -1) {
                sb.append(buf, 0, n);
            }
        }
        return sb.toString();
    }

    public void shutdown() {
        networkPool.shutdownNow();
        Translator tr = mlKitEnZh;
        if (tr != null) {
            try {
                tr.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
