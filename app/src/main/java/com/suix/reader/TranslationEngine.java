package com.suix.reader;

import android.content.Context;
import android.os.Handler;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.nl.languageid.LanguageIdentification;
import com.google.mlkit.nl.languageid.LanguageIdentifier;
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions;
import android.os.Looper;
import android.os.SystemClock;
import android.util.LruCache;

import com.google.mlkit.common.MlKitException;
import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.TranslateRemoteModel;
import com.google.mlkit.common.model.RemoteModelManager;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.json.JSONException;

final class TranslationEngine {
    enum State { IDLE, DOWNLOADING, READY, ERROR }

    interface Listener {
        void engineChanged();
    }

    static final TranslationEngine INSTANCE = new TranslationEngine();
    private static final DiagnosticsRecorder DIAG = DiagnosticsRecorder.INSTANCE;
    private static final long ONLINE_HEAD_START_MS = 300;
    private static final long AZURE_REQUEST_MS = 7_000;
    private static final long MODEL_DOWNLOAD_TIMEOUT_MS = 120_000;

    private interface ProviderCall<T> {
        T run() throws IOException, JSONException;
    }

    private interface CancellableProvider<T> {
        T run(AtomicBoolean cancelled) throws IOException, JSONException;
    }

    private final LruCache<String, String> cache = new LruCache<>(650);
    private final Set<Listener> listeners = new LinkedHashSet<>();
    private final Set<String> queued = new LinkedHashSet<>();
    private final Set<String> prefetch = new LinkedHashSet<>();
    private final Set<String> working = new LinkedHashSet<>();
    private final LruCache<String, Long> failures = new LruCache<>(100);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newFixedThreadPool(3);
    private final ExecutorService providers = new ThreadPoolExecutor(3, 3, 0L, TimeUnit.MILLISECONDS,
            new SynchronousQueue<>());
    private final Set<String> availableModels = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Map<String, ModelDownload> modelDownloads = new HashMap<>();
    private final Set<String> modelChecks = new LinkedHashSet<>();

    private static final class ModelDownload {
        State state = State.IDLE;
        int attempt, errorCode;
        long started, retryAt;
    }
    private final Map<String, Future<?>> onlineRequests = new HashMap<>();
    private volatile String azureKey = "";
    private String credentialVersion = "";
    private volatile String azureRegion = "";
    private volatile long azureRetryAt;
    private volatile long memoryRetryAt;
    private volatile long quotaRetryAt;
    private final LanguageIdentifier languageId = LanguageIdentification.getClient(
            new LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.77f).build());
    private boolean online;
    private int consecutiveFailures;
    private Translator translator;
    private String source = "";
    private String onlineSourceHint = "";
    private String target = "";
    private State state = State.IDLE;
    private int generation;
    private long retryAt;

    void addListener(Listener listener) { listeners.add(listener); }
    void removeListener(Listener listener) { listeners.remove(listener); }

    State stateFor(String from, String to, boolean useOnline) {
        if (!useOnline) return offlineState(from, to);
        return online && target.equals(to) ? state : State.IDLE;
    }

    private State offlineState(String from, String to) {
        if (!validPair(from, to)) return State.ERROR;
        State sourceState = modelState(from);
        State targetState = modelState(to);
        if (sourceState == State.ERROR || targetState == State.ERROR) return State.ERROR;
        if (sourceState == State.DOWNLOADING || targetState == State.DOWNLOADING) return State.DOWNLOADING;
        return sourceState == State.READY && targetState == State.READY ? State.READY : State.IDLE;
    }

    private State modelState(String code) {
        if ("en".equals(code) || availableModels.contains(code)) return State.READY;
        ModelDownload item = modelDownloads.get(code);
        return item == null ? State.IDLE : item.state;
    }

    private static boolean validPair(String from, String to) {
        return !from.equals(to) && TranslateLanguage.fromLanguageTag(from) != null
                && TranslateLanguage.fromLanguageTag(to) != null;
    }

    int modelError(String from, String to) {
        if (!validPair(from, to)) return MlKitException.INVALID_ARGUMENT;
        for (String code : new String[]{from, to}) {
            ModelDownload item = modelDownloads.get(code);
            if (item != null && item.state == State.ERROR && !availableModels.contains(code)) return item.errorCode;
        }
        return 0;
    }

    boolean onlineThrottled() { return SystemClock.uptimeMillis() < quotaRetryAt; }

    void checkOfflineModels(String from, String to) {
        if (!validPair(from, to)) return;
        for (String code : new String[]{from, to}) {
            if (modelState(code) != State.IDLE || !modelChecks.add(code)) continue;
            RemoteModelManager.getInstance().isModelDownloaded(new TranslateRemoteModel.Builder(code).build())
                    .addOnCompleteListener(task -> {
                        modelChecks.remove(code);
                        if (task.isSuccessful() && Boolean.TRUE.equals(task.getResult()) && availableModels.add(code)) {
                            refreshOfflineState();
                            if (!online) drain();
                            changed();
                        }
                    });
        }
    }

    void prepareOfflineModels(String from, String to, boolean forceRetry) {
        if (!validPair(from, to)) return;
        downloadModel(from, forceRetry);
        downloadModel(to, forceRetry);
    }

    private void downloadModel(String code, boolean forceRetry) {
        if (modelState(code) == State.READY) return;
        ModelDownload item = modelDownloads.computeIfAbsent(code, ignored -> new ModelDownload());
        long now = SystemClock.uptimeMillis();
        if (item.state == State.DOWNLOADING || !forceRetry && now < item.retryAt) return;
        int attempt = ++item.attempt;
        item.started = now;
        item.state = State.DOWNLOADING;
        recordMlKitModel(DiagnosticsRecorder.ModelEvent.STARTED, 0, 0);
        refreshOfflineState();
        changed();
        RemoteModelManager manager = RemoteModelManager.getInstance();
        TranslateRemoteModel model = new TranslateRemoteModel.Builder(code).build();
        Runnable watchdog = () -> {
            if (modelDownloads.get(code) == item && item.attempt == attempt && modelState(code) == State.DOWNLOADING) {
                modelFailed(item, MlKitException.DEADLINE_EXCEEDED, DiagnosticsRecorder.ModelEvent.TIMEOUT);
            }
        };
        main.postDelayed(watchdog, MODEL_DOWNLOAD_TIMEOUT_MS);
        try {
            manager.download(model, new DownloadConditions.Builder().build()).addOnCompleteListener(task -> {
                main.removeCallbacks(watchdog);
                if (modelDownloads.get(code) != item || item.attempt != attempt) return;
                if (task.isSuccessful()) {
                    availableModels.add(code);
                    item.state = State.READY;
                    recordMlKitModel(DiagnosticsRecorder.ModelEvent.READY, 0, SystemClock.uptimeMillis() - item.started);
                } else {
                    if (item.state != State.DOWNLOADING) return;
                    Exception error = task.getException();
                    int codeValue = error instanceof MlKitException failure ? failure.getErrorCode()
                            : task.isCanceled() ? MlKitException.CANCELLED : MlKitException.UNKNOWN;
                    modelFailed(item, codeValue, DiagnosticsRecorder.ModelEvent.FAILED);
                    return;
                }
                refreshOfflineState();
                if (!online) drain();
                changed();
            });
        } catch (RuntimeException unavailable) {
            main.removeCallbacks(watchdog);
            modelFailed(item, MlKitException.UNAVAILABLE, DiagnosticsRecorder.ModelEvent.FAILED);
        }
    }

    private void modelFailed(ModelDownload item, int code, DiagnosticsRecorder.ModelEvent event) {
        item.state = State.ERROR;
        item.errorCode = code;
        item.retryAt = SystemClock.uptimeMillis() + 30_000;
        recordMlKitModel(event, code, SystemClock.uptimeMillis() - item.started);
        refreshOfflineState();
        changed();
    }

    private static void recordMlKitModel(DiagnosticsRecorder.ModelEvent event, int code, long durationMs) {
        DIAG.modelDownload(event, DiagnosticsRecorder.Engine.MLKIT_OFFLINE, DiagnosticsRecorder.ModelStage.NONE, code, durationMs);
    }

    private void refreshOfflineState() {
        if (online || source.isEmpty() || target.isEmpty()) return;
        state = offlineState(source, target);
        if (state != State.READY) return;
        if (translator == null) {
            translator = Translation.getClient(new TranslatorOptions.Builder()
                    .setSourceLanguage(source).setTargetLanguage(target).build());
        }
    }

    void prepare(String from, String to, boolean useOnline, boolean forceRetry) {
        String selectedSource = useOnline ? "auto" : from;
        if (!source.equals(selectedSource) || !target.equals(to) || online != useOnline
                || useOnline && !onlineSourceHint.equals(from)) {
            if (translator != null) translator.close();
            generation++;
            stopOnline();
            working.clear();
            failures.evictAll();
            retryAt = 0;
            consecutiveFailures = 0;
            online = useOnline;
            source = selectedSource;
            onlineSourceHint = useOnline ? from : "";
            target = to;
            translator = null;
            state = State.IDLE;
            if (useOnline) checkOfflineModels(from, to);
        }
        if (online) {
            if (state == State.READY || state == State.ERROR && !forceRetry && SystemClock.uptimeMillis() < retryAt) return;
            state = State.READY;
            changed();
        } else {
            prepareOfflineModels(from, to, forceRetry);
            refreshOfflineState();
        }
    }

    String get(String from, String to, boolean useOnline, String text) {
        return cache.get(key(from, to, useOnline, text));
    }

    void submit(Context context, String from, String to, boolean useOnline, Set<String> texts, List<String> upcoming) {
        if (useOnline) {
            android.content.SharedPreferences prefs = SettingsStore.prefs(context);
            String stored = prefs.getString(SettingsStore.AZURE_KEY, "");
            String region = prefs.getString(SettingsStore.AZURE_REGION, "");
            if (!stored.equals(credentialVersion) || !region.equals(azureRegion)) {
                stopOnline();
                credentialVersion = stored;
                azureKey = AzureCredentials.key(context);
                azureRegion = region;
                azureRetryAt = 0;
            }
        }
        prepare(from, to, useOnline, false);
        long lookupStarted = System.nanoTime();
        int total = 0;
        int hits = 0;
        int unchanged = 0;
        discardPending();
        for (String text : texts) {
            total++;
            String cached = get(from, to, useOnline, text);
            if (cached != null) {
                if (cached.equals(text)) unchanged++;
                else hits++;
                continue;
            }
            if (queued.size() == 45) continue;
            Long failedAt = failures.get(text);
            if (!working.contains(text)
                    && (failedAt == null || SystemClock.uptimeMillis() - failedAt > 15_000)) {
                queued.add(text);
            }
        }
        for (String text : upcoming) {
            if (texts.contains(text) || working.contains(text) || get(from, to, useOnline, text) != null) continue;
            Long failedAt = failures.get(text);
            if (failedAt == null || SystemClock.uptimeMillis() - failedAt > 15_000) prefetch.add(text);
        }
        if (total > 0) DIAG.translation(diagnosticMode(useOnline, azureKey), total, hits, unchanged,
                hits > 0 ? DiagnosticsRecorder.Engine.CACHE : DiagnosticsRecorder.Engine.NONE,
                DiagnosticsRecorder.microsSince(lookupStarted), DiagnosticsRecorder.Outcome.OK, true);
        drain();
    }

    void recordInputSkips(Context context, int count) {
        if (count > 0) DIAG.translation(diagnosticMode(SettingsStore.online(context), azureKey), 0, 0, count,
                DiagnosticsRecorder.Engine.NONE, DiagnosticsRecorder.UNKNOWN, DiagnosticsRecorder.Outcome.OK, false);
    }

    private static DiagnosticsRecorder.Mode diagnosticMode(boolean online, String credential) {
        if (!online) return DiagnosticsRecorder.Mode.OFFLINE;
        return credential.isEmpty() ? DiagnosticsRecorder.Mode.ONLINE : DiagnosticsRecorder.Mode.AZURE;
    }

    void discardPending() {
        queued.clear();
        prefetch.clear();
    }

    void stopOnline() {
        discardPending();
        if (onlineRequests.isEmpty()) return;
        generation++;
        for (Future<?> request : onlineRequests.values()) request.cancel(true);
        onlineRequests.clear();
        working.clear();
    }

    private void drain() {
        if (state == State.READY && queued.isEmpty() && working.isEmpty() && !prefetch.isEmpty()) {
            String text = prefetch.iterator().next();
            prefetch.remove(text);
            queued.add(text);
        }
        if (online) {
            while (state == State.READY && onlineRequests.size() < 3 && !queued.isEmpty()) {
                List<String> batch = new ArrayList<>();
                for (String text : queued) {
                    batch.add(text);
                    if (batch.size() >= (azureKey.isEmpty() ? 1 : 6)) break;
                }
                queued.removeAll(batch);
                working.addAll(batch);
                startOnline(batch, generation);
            }
            return;
        }
        while (state == State.READY && translator != null && working.size() < 4 && !queued.isEmpty()) {
            String text = queued.iterator().next();
            queued.remove(text);
            working.add(text);
            int request = generation;
            String cacheKey = key(source, target, false, text);
            long started = System.nanoTime();
            var job = translator.translate(text);
            job.addOnCompleteListener(task -> {
                boolean success = task.isSuccessful() && task.getResult() != null;
                DiagnosticsRecorder.Outcome outcome = generation != request || task.isCanceled()
                        ? DiagnosticsRecorder.Outcome.CANCELLED
                        : success ? DiagnosticsRecorder.Outcome.OK : DiagnosticsRecorder.Outcome.FAILED;
                DIAG.translation(DiagnosticsRecorder.Mode.OFFLINE, 1, 0, 0,
                        DiagnosticsRecorder.Engine.MLKIT_OFFLINE,
                        DiagnosticsRecorder.microsSince(started), outcome, false);
                if (generation != request) return;
                working.remove(text);
                if (success) {
                    cache.put(cacheKey, task.getResult());
                } else {
                    failures.put(text, SystemClock.uptimeMillis());
                    if (task.getException() instanceof MlKitException failure
                            && failure.getErrorCode() == MlKitException.NOT_FOUND) {
                        availableModels.remove(source);
                        availableModels.remove(target);
                        modelDownloads.remove(source);
                        modelDownloads.remove(target);
                        refreshOfflineState();
                    }
                }
                changed();
                drain();
            });
        }
    }

    private void startOnline(List<String> batch, int request) {
        String to = target;
        String hint = onlineSourceHint;
        String requestKey = batch.get(0);
        String credential = azureKey;
        String region = azureRegion;
        DiagnosticsRecorder.Mode mode = diagnosticMode(true, credential);
        long dispatchStarted = System.nanoTime();
        Future<?> future = network.submit(() -> {
            Map<String, String> values = new HashMap<>();
            List<String> needsTranslation = new ArrayList<>();
            Map<String, String> detected = new HashMap<>();
            for (String text : batch) {
                if (Thread.currentThread().isInterrupted()) return;
                String language = detectLanguage(text);
                if ("und".equals(language) && !hint.isEmpty() && !hint.equals(to)
                        && TextRegion.canTranslate(text, hint, to)) language = hint;
                if (language.equals(to) || language.startsWith(to + "-")) {
                    values.put(text, text);
                } else {
                    needsTranslation.add(text);
                    detected.put(text, language);
                }
            }
            if (Thread.currentThread().isInterrupted()) return;
            if (!values.isEmpty()) DIAG.translation(mode, 0, 0, values.size(), DiagnosticsRecorder.Engine.NONE,
                    DiagnosticsRecorder.UNKNOWN, DiagnosticsRecorder.Outcome.OK, false);
            boolean tryAzure = !credential.isEmpty() && SystemClock.uptimeMillis() >= azureRetryAt;
            OnlineTranslation.BatchProvider primary = tryAzure ? texts -> {
                Future<List<String>> azure = requestProvider(cancelled -> measured(mode, DiagnosticsRecorder.Engine.AZURE,
                        texts.size(), cancelled, () -> OnlineTranslation.microsoft(to, texts, credential, region)));
                try {
                    return OnlineTranslation.awaitProvider(azure, AZURE_REQUEST_MS);
                } catch (TimeoutException slow) {
                    DIAG.providerDeadline(mode, DiagnosticsRecorder.Engine.AZURE, texts.size(), AZURE_REQUEST_MS);
                    throw new SocketTimeoutException("Translation deadline");
                } catch (IOException | JSONException unavailable) {
                    if (!Thread.currentThread().isInterrupted()
                            && credential.equals(azureKey) && region.equals(azureRegion)) {
                        azureRetryAt = SystemClock.uptimeMillis() + 25_000;
                    }
                    throw unavailable;
                } finally {
                    if (azure != null) azure.cancel(true);
                }
            } : null;
            OnlineTranslation.BatchResult translated = OnlineTranslation.routed(needsTranslation, primary,
                    text -> backupChain(mode, detected.get(text), to, text, tryAzure));
            if (Thread.currentThread().isInterrupted()) return;
            values.putAll(translated.values());
            boolean rateLimited = translated.rateLimited();
            if (!needsTranslation.isEmpty()) {
                DIAG.translation(mode, needsTranslation.size(), 0, 0, DiagnosticsRecorder.Engine.NONE,
                        DiagnosticsRecorder.microsSince(dispatchStarted), translated.values().size() == needsTranslation.size()
                                ? DiagnosticsRecorder.Outcome.OK : rateLimited ? DiagnosticsRecorder.Outcome.THROTTLED
                                : DiagnosticsRecorder.Outcome.FAILED, false);
            }
            main.post(() -> {
                if (generation != request) return;
                working.removeAll(batch);
                onlineRequests.remove(requestKey);
                for (String text : batch) {
                    String result = values.get(text);
                    if (result != null) cache.put(key(hint, to, true, text), result);
                    else failures.put(text, SystemClock.uptimeMillis());
                }
                if (!translated.values().isEmpty()) consecutiveFailures = 0;
                if (!needsTranslation.isEmpty() && translated.values().isEmpty() && ++consecutiveFailures >= 2) {
                    state = State.ERROR;
                    retryAt = SystemClock.uptimeMillis() + 3_000;
                }
                changed();
                drain();
            });
        });
        onlineRequests.put(requestKey, future);
    }

    private static <T> T measured(DiagnosticsRecorder.Mode mode, DiagnosticsRecorder.Engine engine,
                                  int count, AtomicBoolean cancelled, ProviderCall<T> call) throws IOException, JSONException {
        long started = System.nanoTime();
        DiagnosticsRecorder.Outcome outcome = DiagnosticsRecorder.Outcome.FAILED;
        DiagnosticsRecorder.ProviderFailure kind = DiagnosticsRecorder.ProviderFailure.NONE;
        int httpStatus = 0;
        try {
            T value = call.run();
            outcome = DiagnosticsRecorder.Outcome.OK;
            return value;
        } catch (OnlineTranslation.HttpFailure failure) {
            kind = DiagnosticsRecorder.ProviderFailure.HTTP;
            httpStatus = failure.status;
            if (httpStatus == 429) outcome = DiagnosticsRecorder.Outcome.THROTTLED;
            throw failure;
        } catch (SocketTimeoutException timeout) {
            outcome = DiagnosticsRecorder.Outcome.TIMEOUT;
            kind = DiagnosticsRecorder.ProviderFailure.IO;
            throw timeout;
        } catch (UnknownHostException unavailable) {
            kind = DiagnosticsRecorder.ProviderFailure.DNS;
            throw unavailable;
        } catch (SSLException unavailable) {
            kind = DiagnosticsRecorder.ProviderFailure.TLS;
            throw unavailable;
        } catch (JSONException invalidResponse) {
            kind = DiagnosticsRecorder.ProviderFailure.INVALID_RESPONSE;
            throw invalidResponse;
        } catch (IOException unavailable) {
            kind = DiagnosticsRecorder.ProviderFailure.IO;
            throw unavailable;
        } finally {
            if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                outcome = DiagnosticsRecorder.Outcome.CANCELLED;
                kind = DiagnosticsRecorder.ProviderFailure.NONE;
                httpStatus = 0;
            }
            DIAG.provider(mode, engine, count, DiagnosticsRecorder.microsSince(started), outcome, kind, httpStatus);
        }
    }

    private <T> Future<T> requestProvider(CancellableProvider<T> call) {
        AtomicBoolean cancelled = new AtomicBoolean();
        FutureTask<T> task = new FutureTask<T>(() -> call.run(cancelled)) {
            @Override public boolean cancel(boolean mayInterruptIfRunning) {
                if (!isDone()) cancelled.set(true);
                return super.cancel(mayInterruptIfRunning);
            }
        };
        try {
            providers.execute(task);
            return task;
        } catch (RejectedExecutionException busy) {
            return null;
        }
    }

    private String backupChain(DiagnosticsRecorder.Mode mode, String from, String to, String text,
                               boolean localFirst) throws IOException, JSONException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("Translation cancelled");
        boolean triedLocal = localFirst;
        if (triedLocal) {
            String translated = alreadyDownloaded(mode, from, to, text);
            if (translated != null) return translated;
        }
        List<String> memoryPieces = from != null && !"und".equals(from) && !onlineThrottled()
                && SystemClock.uptimeMillis() >= memoryRetryAt
                ? OnlineTranslation.splitUtf8(text, 470) : Collections.emptyList();
        DiagnosticsRecorder.Engine engine = DiagnosticsRecorder.Engine.MYMEMORY;
        Future<String> remote = null;
        if (!memoryPieces.isEmpty()) {
            remote = requestProvider(cancelled -> memory(mode, from, to, memoryPieces, cancelled));
        } else if (OnlineTranslation.apertiumPair(from, to) != null) {
            engine = DiagnosticsRecorder.Engine.APERTIUM;
            remote = requestProvider(cancelled -> measured(mode, DiagnosticsRecorder.Engine.APERTIUM, 1, cancelled,
                    () -> OnlineTranslation.apertium(from, to, text)));
        }
        IOException unavailable = onlineThrottled() ? new OnlineTranslation.HttpFailure(429)
                : new IOException("Translation providers unavailable");
        boolean slow = false;
        try {
            if (remote != null) {
                try {
                    return OnlineTranslation.awaitProvider(remote, ONLINE_HEAD_START_MS);
                } catch (TimeoutException deadline) {
                    slow = true;
                    DIAG.providerDeadline(mode, engine, 1, ONLINE_HEAD_START_MS);
                } catch (OnlineTranslation.HttpFailure failure) {
                    unavailable = failure;
                } catch (IOException | JSONException failed) {
                    // Try the available local model next.
                }
            }
            if (!triedLocal && !Thread.currentThread().isInterrupted()) {
                String translated = alreadyDownloaded(mode, from, to, text);
                if (translated != null) return translated;
            }
            // A first-run device may have no offline model. Its original remote request can still supply the text.
            if (slow && !Thread.currentThread().isInterrupted()) {
                try {
                    return OnlineTranslation.awaitProvider(remote, OnlineTranslation.remoteWaitMillis(memoryPieces.size()));
                } catch (TimeoutException deadline) {
                    unavailable = new SocketTimeoutException("Translation deadline without local model");
                } catch (OnlineTranslation.HttpFailure failure) {
                    unavailable = failure;
                } catch (IOException | JSONException failed) {
                    // The last supported provider may still be available.
                }
            }
            if (!Thread.currentThread().isInterrupted() && engine == DiagnosticsRecorder.Engine.MYMEMORY
                    && OnlineTranslation.apertiumPair(from, to) != null) {
                if (remote != null) remote.cancel(true);
                remote = requestProvider(cancelled -> measured(mode, DiagnosticsRecorder.Engine.APERTIUM, 1, cancelled,
                        () -> OnlineTranslation.apertium(from, to, text)));
                try {
                    return OnlineTranslation.awaitProvider(remote, OnlineTranslation.remoteWaitMillis(1));
                } catch (TimeoutException deadline) {
                    DIAG.providerDeadline(mode, DiagnosticsRecorder.Engine.APERTIUM, 1, OnlineTranslation.remoteWaitMillis(1));
                }
            }
            throw unavailable;
        } finally {
            if (remote != null) remote.cancel(true);
        }
    }

    private String memory(DiagnosticsRecorder.Mode mode, String from, String to, List<String> pieces,
                          AtomicBoolean cancelled) throws IOException, JSONException {
        try {
            return measured(mode, DiagnosticsRecorder.Engine.MYMEMORY, 1, cancelled,
                    () -> OnlineTranslation.memory(from, to, pieces));
        } catch (OnlineTranslation.HttpFailure failure) {
            if (!cancelled.get() && !Thread.currentThread().isInterrupted() && (failure.status == 429 || failure.status == 403)) {
                quotaRetryAt = SystemClock.uptimeMillis() + 45_000;
                memoryRetryAt = quotaRetryAt;
            }
            throw failure;
        } catch (IOException | JSONException unavailable) {
            if (!cancelled.get() && !Thread.currentThread().isInterrupted()) memoryRetryAt = SystemClock.uptimeMillis() + 8_000;
            throw unavailable;
        }
    }

    private String alreadyDownloaded(DiagnosticsRecorder.Mode mode, String source, String target, String text) {
        if (source == null || Thread.currentThread().isInterrupted()) return null;
        String from = TranslateLanguage.fromLanguageTag(source);
        String to = TranslateLanguage.fromLanguageTag(target);
        if (from == null || to == null || from.equals(to)) return null;
        String cached = cache.get(key(from, to, false, text));
        if (cached != null) return cached;
        return translateMlKit(mode, from, to, text);
    }

    private String translateMlKit(DiagnosticsRecorder.Mode mode, String from, String to, String text) {
        if (Thread.currentThread().isInterrupted()) return null;
        Translator local = null;
        long started = 0;
        DiagnosticsRecorder.Outcome outcome = DiagnosticsRecorder.Outcome.FAILED;
        try {
            if (!modelReady(from) || !modelReady(to)) return null;
            started = System.nanoTime();
            local = Translation.getClient(new TranslatorOptions.Builder()
                    .setSourceLanguage(from).setTargetLanguage(to).build());
            String value = Tasks.await(local.translate(text), 5, TimeUnit.SECONDS);
            if (value != null) {
                outcome = DiagnosticsRecorder.Outcome.OK;
                cache.put(key(from, to, false, text), value);
            }
            return value;
        } catch (InterruptedException interrupted) {
            outcome = DiagnosticsRecorder.Outcome.CANCELLED;
            Thread.currentThread().interrupt();
            return null;
        } catch (TimeoutException timeout) {
            outcome = DiagnosticsRecorder.Outcome.TIMEOUT;
            return null;
        } catch (ExecutionException unavailable) {
            return null;
        } finally {
            if (local != null) local.close();
            if (started != 0) DIAG.translation(mode, 1, 0, 0, DiagnosticsRecorder.Engine.MLKIT_OFFLINE,
                    DiagnosticsRecorder.microsSince(started), outcome, false);
        }
    }

    private boolean hasInstalledModel(String code) {
        return "en".equals(code) || availableModels.contains(code);
    }

    private boolean modelReady(String code) throws ExecutionException,
            java.util.concurrent.TimeoutException, InterruptedException {
        if (hasInstalledModel(code)) return true;
        boolean downloaded = Tasks.await(RemoteModelManager.getInstance().isModelDownloaded(
                new TranslateRemoteModel.Builder(code).build()), 900, TimeUnit.MILLISECONDS);
        if (downloaded) availableModels.add(code);
        return downloaded;
    }

    private String detectLanguage(String text) {
        try {
            return Tasks.await(languageId.identifyLanguage(text), 750, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "und";
        } catch (ExecutionException | java.util.concurrent.TimeoutException unknown) {
            return "und";
        }
    }

    private void changed() {
        for (Listener listener : new ArrayList<>(listeners)) listener.engineChanged();
    }

    private static String key(String source, String target, boolean online, String text) {
        return (online ? "online/" : "local/") + source + '/' + target + '/' + text;
    }
}
