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
    private static final int ONLINE_BATCH_LIMIT = 2;
    private static final long MODEL_PROBE_MS = 180;
    private final MemoryCircuit memoryCircuit = new MemoryCircuit();
    private final java.util.concurrent.ConcurrentHashMap<String, Long> missingModelRetry =
            new java.util.concurrent.ConcurrentHashMap<>();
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
    private final LruCache<String, Boolean> prefetchedResults = new LruCache<>(160);
    private String aheadWorking;
    private final Set<String> working = new LinkedHashSet<>();
    private final Set<String> visibleRequests = new LinkedHashSet<>();
    private final LruCache<String, Boolean> lateRetryUsed = new LruCache<>(192);
    private int lateRetriesWaiting;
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
    private final Map<String, Translator> fallbackTranslators = new HashMap<>();
    private volatile String azureKey = "";
    private String credentialVersion = "";
    private volatile String azureRegion = "";
    private volatile long azureRetryAt;
    private volatile BaiduTranslation.Credentials baidu = new BaiduTranslation.Credentials("", "");
    private String baiduCredentialVersion = "";
    private volatile long baiduRetryAt;
    private volatile long memoryRetryAt;
    private volatile long quotaRetryAt;
    private final LanguageIdentifier languageId = LanguageIdentification.getClient(
            new LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.77f).build());
    private boolean online;
    private int consecutiveFailures;
    private Translator translator;
    private BergamotRunner runner;
    private boolean bergamot;
    State bergamotState(){return bergamot ? state : State.IDLE;}
    void closeBergamot(){
        if(!bergamot)return;
        if(runner!=null)runner.close();
        runner=null;
        generation++;
        working.clear();
        discardPending();
        aheadWorking=null;
        state=State.IDLE;
    }
    private String source = "";
    private String onlineSourceHint = "";
    private String target = "";
    private State state = State.IDLE;
    private int generation;
    private long retryAt;

    private long scheduledQuota;
    private final Runnable quotaWake = () -> {
        scheduledQuota = 0;
        if (online && !visibleRequests.isEmpty()) {
            if (state == State.ERROR && SystemClock.uptimeMillis() >= retryAt) state = State.READY;
            drain();
            changed();
        }
    };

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

    private boolean memoryFirst;
    private final Set<String> deleting = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private int revision;

    boolean deleting(String code) { return deleting.contains(code); }

    void listPacks(java.util.function.Consumer<Boolean> result) {
        int snapshot = revision;
        RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel.class)
                .addOnCompleteListener(task -> {
                    if (task.isSuccessful() && revision == snapshot) {
                        for (TranslateRemoteModel model : task.getResult()) {
                            String language = model.getLanguage();
                            if (!deleting(language)) availableModels.add(language);
                        }
                        refreshOfflineState();
                        changed();
                    }
                    result.accept(task.isSuccessful());
                });
    }

    void removePack(Context context, String code, java.util.function.Consumer<Boolean> result) {
        if (!LanguageCatalog.removable(code, SettingsStore.source(context), SettingsStore.target(context))
                || modelState(code) != State.READY || !deleting.add(code)) return;
        revision++;
        changed();
        RemoteModelManager.getInstance().deleteDownloadedModel(new TranslateRemoteModel.Builder(code).build())
                .addOnCompleteListener(task -> {
                    revision++;
                    if (task.isSuccessful()) {
                        availableModels.remove(code);
                        modelDownloads.remove(code);
                        missingModelRetry.remove(code);
                        closeFallbackTranslators();
                    }
                    deleting.remove(code);
                    refreshOfflineState();
                    changed();
                    result.accept(task.isSuccessful());
                });
    }

    State modelState(String code) {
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
            int snapshot = revision;
            RemoteModelManager.getInstance().isModelDownloaded(new TranslateRemoteModel.Builder(code).build())
                    .addOnCompleteListener(task -> {
                        modelChecks.remove(code);
                        if (snapshot == revision && !deleting(code) && task.isSuccessful() && Boolean.TRUE.equals(task.getResult()) && availableModels.add(code)) {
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

    void downloadModel(String code, boolean forceRetry) {
        if (deleting(code)) return;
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
        if (bergamot || online || source.isEmpty() || target.isEmpty()) return;
        state = offlineState(source, target);
        if (state != State.READY) return;
        if (translator == null) {
            translator = Translation.getClient(new TranslatorOptions.Builder()
                    .setSourceLanguage(source).setTargetLanguage(target).build());
        }
    }

    void prepare(Context context,String from, String to, boolean useOnline, boolean forceRetry) {
        boolean useBergamot = !useOnline && SettingsStore.prefs(context).getBoolean(SettingsStore.BERGAMOT,false);
        String selectedSource = useOnline ? "auto" : from;
        if (useBergamot!=bergamot || !source.equals(selectedSource) || !target.equals(to) || online != useOnline
                || useOnline && !onlineSourceHint.equals(from)) {
            closeBergamot();
            bergamot=useBergamot;
            if (translator != null) translator.close();
            generation++;
            aheadWorking = null;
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
        if (bergamot) {
            if(runner!=null || state==State.ERROR && !forceRetry)return;
            if(!BergamotPacks.get(context).complete(from,to))return;
            state=State.DOWNLOADING;
            int request=generation;
            runner=new BergamotRunner();
            runner.start(context,BergamotPacks.route(from,to),()->{
                if(request!=generation)return;
                state=State.READY;
                changed();
                drain();
            },()->{
                if(request!=generation)return;
                closeBergamot();
                state=State.ERROR;
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.BERGAMOT_ERROR,1);
                changed();
            });
        } else if (online) {
            if (state == State.READY || state == State.ERROR && !forceRetry && SystemClock.uptimeMillis() < retryAt) return;
            state = State.READY;
            changed();
        } else {
            prepareOfflineModels(from, to, forceRetry);
            refreshOfflineState();
        }
    }

    String cachedForDisplay(String from,String to,boolean useOnline,boolean useBergamot,String text){
        if(!useOnline && useBergamot!=bergamot)return null;
        return get(from,to,useOnline,text);
    }

    String get(String from, String to, boolean useOnline, String text) {
        return cache.get(!useOnline && bergamot ? bergamotKey(from,to,text) : key(from, to, useOnline, text));
    }

    void submit(Context context, String from, String to, boolean useOnline, Set<String> texts, List<String> upcoming) {
        if (useOnline) {
            android.content.SharedPreferences prefs = SettingsStore.prefs(context);
            boolean preferMemory = prefs.getBoolean(SettingsStore.MEMORY_FIRST, false);
            if (memoryFirst != preferMemory) {
                memoryFirst = preferMemory;
                stopOnline();
                clearOnlineResults();
            }
            String stored = prefs.getString(SettingsStore.AZURE_KEY, "");
            String region = prefs.getString(SettingsStore.AZURE_REGION, "");
            if (!stored.equals(credentialVersion) || !region.equals(azureRegion)) {
                stopOnline();
                credentialVersion = stored;
                azureKey = TranslationCredentials.key(context, SettingsStore.AZURE_KEY);
                azureRegion = region;
                azureRetryAt = 0;
                clearOnlineResults();
            }
            String baiduStored = prefs.getString(SettingsStore.BAIDU_KEY, "");
            String appId = prefs.getString(SettingsStore.BAIDU_APP_ID, "");
            if (!baiduStored.equals(baiduCredentialVersion) || !appId.equals(baidu.appId())) {
                stopOnline();
                baiduCredentialVersion = baiduStored;
                baidu = new BaiduTranslation.Credentials(appId,
                        TranslationCredentials.key(context, SettingsStore.BAIDU_KEY));
                baiduRetryAt = 0;
                clearOnlineResults();
            }
        }
        prepare(context,from, to, useOnline, false);
        long lookupStarted = System.nanoTime();
        int total = 0;
        int hits = 0;
        int unchanged = 0;
        TranslationQueue.reconcileVisibleQueue(queued, visibleRequests, texts);
        for (String text : texts) {
            total++;
            String cached = get(from, to, useOnline, text);
            if (cached != null) {
                queued.remove(text);
                if (prefetchedResults.remove(bergamot ? bergamotKey(from,to,text) : key(from, to, useOnline, text)) != null)
                    DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.AHEAD_HIT, 1);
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
        setAhead(upcoming, from, to, useOnline);
        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.AHEAD_QUEUE_ACCEPTED, prefetch.size());
        if (!prefetch.isEmpty() && !AheadReading.canStart(state == State.READY, queued.isEmpty(), aheadWorking != null,
                online, online ? onlineRequests.size() : working.size(), online && onlineThrottled()))
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.AHEAD_WAITING_SLOT, 1);
        if (total > 0) DIAG.translation(diagnosticMode(useOnline, azureKey), total, hits, unchanged,
                hits > 0 ? DiagnosticsRecorder.Engine.CACHE : DiagnosticsRecorder.Engine.NONE,
                DiagnosticsRecorder.microsSince(lookupStarted), DiagnosticsRecorder.Outcome.OK, true);
        drain();
    }

    private void setAhead(List<String> upcoming, String from, String to, boolean useOnline) {
        prefetch.clear();
        for (String text : upcoming) {
            if (prefetch.size() >= AheadReading.MAX_PENDING) break;
            if (visibleRequests.contains(text) || working.contains(text) || get(from, to, useOnline, text) != null) continue;
            Long failedAt = failures.get(text);
            if (failedAt == null || SystemClock.uptimeMillis() - failedAt > 15_000) prefetch.add(text);
        }
    }

    void reorderPrefetch(List<String> upcoming) {
        // A direction change may reorder candidates but must never revive a discarded scene.
        if (source.isEmpty() || target.isEmpty() || visibleRequests.isEmpty()) return;
        setAhead(upcoming, online ? onlineSourceHint : source, target, online);
        drain();
    }

    private String peekAhead() {
        var pending = prefetch.iterator();
        while (pending.hasNext()) {
            String text = pending.next();
            pending.remove();
            if (!visibleRequests.contains(text) && !working.contains(text) && !queued.contains(text)) return text;
        }
        return null;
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
        main.removeCallbacks(quotaWake);
        scheduledQuota = 0;
        visibleRequests.clear();
        queued.clear();
        prefetch.clear();
    }

    private void deferAzure(String credential, String region) {
        if (!Thread.currentThread().isInterrupted()
                && credential.equals(azureKey) && region.equals(azureRegion)) {
            azureRetryAt = SystemClock.uptimeMillis() + 25_000;
        }
    }

    private void clearOnlineResults() {
        failures.evictAll(); // Failures are indexed by raw text.
        removeOnlineEntries(cache);
        removeOnlineEntries(prefetchedResults);
        removeOnlineEntries(lateRetryUsed);
    }

    private static void removeOnlineEntries(LruCache<String, ?> entries) {
        for (String id : entries.snapshot().keySet()) {
            if (id.startsWith("online/")) entries.remove(id);
        }
    }

    void stopOnline() {
        discardPending();
        closeFallbackTranslators();
        if (onlineRequests.isEmpty()) return;
        generation++;
        for (Future<?> request : onlineRequests.values()) request.cancel(true);
        onlineRequests.clear();
        working.clear();
        aheadWorking = null;
    }

    private long quotaWait() {
        return TranslationQueue.waitForQuota(SystemClock.uptimeMillis(), quotaRetryAt, onlineSourceHint,
                target, !azureKey.isEmpty() || baidu.configured(), modelState(target) == State.READY);
    }

    private static String bergamotKey(String from,String to,String text){
        return "bergamot/"+from+"/"+to+"/"+text;
    }

    private void drainBergamot(){
        if(state!=State.READY || runner==null || !working.isEmpty()) return;
        boolean ahead=queued.isEmpty();
        String text=ahead?peekAhead():queued.iterator().next();
        if(text==null)return;
        queued.remove(text);
        if(ahead)aheadWorking=text;
        working.add(text);
        int request=generation;
        String id=bergamotKey(source,target,text);
        long start=System.nanoTime();
        runner.translate(text,value->{
            if(request!=generation)return;
            working.remove(text);
            aheadWorking=null;
            boolean success=value!=null&&!value.trim().isEmpty();
            DIAG.translation(DiagnosticsRecorder.Mode.OFFLINE,1,0,0,DiagnosticsRecorder.Engine.BERGAMOT,
                    DiagnosticsRecorder.microsSince(start),success?DiagnosticsRecorder.Outcome.OK:
                            DiagnosticsRecorder.Outcome.FAILED,false);
            if(success){
                cache.put(id,value);
                if(ahead)noteAheadResult(text,id);
            }else failures.put(text,SystemClock.uptimeMillis());
            changed();
            drain();
        });
    }

    private void drain() {
        if(bergamot){drainBergamot();return;}
        if (online) {
            long wake = quotaWait();
            if (wake != 0 && !queued.isEmpty()) {
                if (scheduledQuota != wake) {
                    main.removeCallbacks(quotaWake);
                    scheduledQuota = wake;
                    main.postAtTime(quotaWake, wake);
                }
                return;
            }
            while (state == State.READY && onlineRequests.size() < ONLINE_BATCH_LIMIT && !queued.isEmpty()) {
                List<String> batch = new ArrayList<>();
                for (String text : queued) {
                    batch.add(text);
                    if (batch.size() >= (azureKey.isEmpty() ? 1 : 6)) break;
                }
                queued.removeAll(batch);
                working.addAll(batch);
                startOnline(batch, generation, false);
            }
            if (AheadReading.canStart(state == State.READY, queued.isEmpty(), aheadWorking != null,
                    true, onlineRequests.size(), onlineThrottled())) {
                String next = peekAhead();
                if (next != null) {
                    aheadWorking = next;
                    working.add(next);
                    DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.AHEAD_STARTED, 1);
                    startOnline(java.util.Collections.singletonList(next), generation, true);
                }
            }
            return;
        }
        while (state == State.READY && translator != null && working.size() < 4 && !queued.isEmpty()) {
            String text = queued.iterator().next();
            queued.remove(text);
            startOffline(text, false);
        }
        if (translator != null && AheadReading.canStart(state == State.READY, queued.isEmpty(), aheadWorking != null,
                false, working.size(), false)) {
            String next = peekAhead();
            if (next != null) startOffline(next, true);
        }
    }

    private void startOffline(String text, boolean ahead) {
            if (ahead) {
                aheadWorking = text;
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.AHEAD_STARTED, 1);
            }
            working.add(text);
            int request = generation;
            String requestSource = source, requestTarget = target;
            boolean requestedOnScreen = visibleRequests.contains(text);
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
                if (generation != request) {
                    if (success && requestedOnScreen) {
                        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.STALE_RESULT, 1);
                        if (!online && source.equals(requestSource) && target.equals(requestTarget))
                            retryCurrentTextOnce(text, requestSource, requestTarget, false);
                    }
                    return;
                }
                working.remove(text);
                if (ahead && text.equals(aheadWorking)) aheadWorking = null;
                if (success) {
                    if (requestedOnScreen && !visibleRequests.contains(text))
                        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.STALE_RESULT, 1);
                    cache.put(cacheKey, task.getResult());
                    if (ahead && !text.equals(task.getResult())) noteAheadResult(text, cacheKey);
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

    private void noteAheadResult(String text, String cacheKey) {
        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.AHEAD_READY, 1);
        if (visibleRequests.contains(text)) {
            // It was promoted to visible before finishing; not an ahead-of-scroll hit.
            return;
        }
        prefetchedResults.put(cacheKey, Boolean.TRUE);
    }

    private void startOnline(List<String> batch, int request, boolean ahead) {
        String to = target;
        String hint = onlineSourceHint;
        String requestKey = batch.get(0);
        Set<String> startedOnScreen = new java.util.HashSet<>();
        for (String text : batch) if (visibleRequests.contains(text)) startedOnScreen.add(text);
        boolean preferMemory = memoryFirst;
        String credential = preferMemory ? "" : azureKey;
        String region = azureRegion;
        BaiduTranslation.Credentials baiduConfig = baidu;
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
                    deferAzure(credential, region);
                    DIAG.providerDeadline(mode, DiagnosticsRecorder.Engine.AZURE, texts.size(), AZURE_REQUEST_MS);
                    throw new SocketTimeoutException("Translation deadline");
                } catch (IOException | JSONException unavailable) {
                    deferAzure(credential, region);
                    throw unavailable;
                } finally {
                    if (azure != null) azure.cancel(true);
                }
            } : null;
            OnlineTranslation.BatchResult translated = OnlineTranslation.routed(needsTranslation, primary,
                    text -> backupChain(mode, baiduConfig, detected.get(text), to, text, preferMemory));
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
                if (generation != request) {
                    int discarded = 0;
                    for (String text : startedOnScreen) if (values.containsKey(text)) {
                        discarded++;
                        if (online && target.equals(to) && onlineSourceHint.equals(hint)
                                && credential.equals(azureKey) && region.equals(azureRegion) && baiduConfig.equals(baidu))
                            retryCurrentTextOnce(text, hint, to, true);
                    }
                    DIAG.renderIssueSample(DiagnosticsRecorder.RenderIssue.STALE_RESULT, discarded);
                    return;
                }
                working.removeAll(batch);
                onlineRequests.remove(requestKey);
                if (ahead && requestKey.equals(aheadWorking)) aheadWorking = null;
                int offscreen = 0;
                for (String text : batch) {
                    String result = values.get(text);
                    if (result != null) {
                        if (startedOnScreen.contains(text) && !visibleRequests.contains(text)) offscreen++;
                        String cacheKey = key(hint, to, true, text);
                        cache.put(cacheKey, result);
                        if (ahead && !result.equals(text)) noteAheadResult(text, cacheKey);
                    } else if (rateLimited && quotaWait() != 0) {
                        if (visibleRequests.contains(text)) queued.add(text);
                    } else failures.put(text, SystemClock.uptimeMillis());
                }
                DIAG.renderIssueSample(DiagnosticsRecorder.RenderIssue.STALE_RESULT, offscreen);
                if (!translated.values().isEmpty()) consecutiveFailures = 0;
                if (!ahead && !(rateLimited && quotaWait() != 0) && !needsTranslation.isEmpty() && translated.values().isEmpty() && ++consecutiveFailures >= 2) {
                    state = State.ERROR;
                    retryAt = SystemClock.uptimeMillis() + 3_000;
                }
                changed();
                drain();
            });
        });
        onlineRequests.put(requestKey, future);
    }

    private void retryCurrentTextOnce(String text, String from, String to, boolean useOnline) {
        String cacheKey = key(from, to, useOnline, text);
        if (lateRetriesWaiting >= 4 || working.contains(text) || !visibleRequests.contains(text)
                || cache.get(cacheKey) != null || lateRetryUsed.get(cacheKey) != null
                || useOnline && onlineThrottled()) return;
        lateRetryUsed.put(cacheKey, Boolean.TRUE);
        lateRetriesWaiting++;
        int expectedGeneration = generation;
        main.postDelayed(() -> {
            lateRetriesWaiting--;
            if (expectedGeneration != generation || !visibleRequests.contains(text)
                    || cache.get(cacheKey) != null || working.contains(text)
                    || useOnline && onlineThrottled()) return;
            // One bounded retry, only for still-visible text still lacking a valid result.
            if (queued.size() >= 45 && !queued.contains(text)) return;
            queued.remove(text);
            List<String> existing = new ArrayList<>(queued);
            queued.clear();
            queued.add(text);
            queued.addAll(existing);
            DIAG.renderIssueSample(DiagnosticsRecorder.RenderIssue.STALE_RETRY_ONCE, 1);
            drain();
        }, 110);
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

    private String backupChain(DiagnosticsRecorder.Mode mode, BaiduTranslation.Credentials baiduConfig,
                               String from, String to, String text, boolean preferMemory)
            throws IOException, JSONException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("Translation cancelled");
        if (!preferMemory && baiduConfig.configured() && BaiduTranslation.supports(from, to)
                && SystemClock.uptimeMillis() >= baiduRetryAt) {
            String translated = translateBaidu(mode, baiduConfig, text);
            if (translated != null) return translated;
        }
        // An installed local model avoids a call to the public backup services.
        String local = preferMemory ? null : alreadyDownloaded(mode, from, to, text);
        if (local != null) {
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.MLKIT_FIRST_USED, 1);
            return local;
        }
        boolean alternate = OnlineTranslation.apertiumPair(from, to) != null;
        long now = SystemClock.uptimeMillis();
        boolean canCall = from != null && !"und".equals(from) && !onlineThrottled()
                && now >= memoryRetryAt && memoryCircuit.allow(now, alternate);
        List<String> pieces = canCall ? OnlineTranslation.splitUtf8(text, 470) : Collections.emptyList();
        Exception failure = onlineThrottled() ? new OnlineTranslation.HttpFailure(429)
                : new IOException("Translation providers unavailable");
        if (!pieces.isEmpty()) {
            Future<String> remote = requestProvider(cancelled -> memory(mode, from, to, pieces, cancelled));
            if (remote != null) {
                long limit = MemoryCircuit.deadline(alternate, OnlineTranslation.myMemoryWaitMillis(pieces.size()));
                try {
                    String translated = OnlineTranslation.awaitProvider(remote, limit);
                    if (translated != null && !translated.isBlank()) {
                        memoryCircuit.success();
                        return translated;
                    }
                    if (memoryCircuit.failed(SystemClock.uptimeMillis(), alternate))
                        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.MEMORY_CIRCUIT_OPEN, 1);
                } catch (TimeoutException timeout) {
                    DIAG.providerDeadline(mode, DiagnosticsRecorder.Engine.MYMEMORY, 1, limit);
                    if (memoryCircuit.failed(SystemClock.uptimeMillis(), alternate))
                        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.MEMORY_CIRCUIT_OPEN, 1);
                    failure = new SocketTimeoutException("MyMemory deadline");
                } catch (IOException | JSONException unavailable) {
                    if (!Thread.currentThread().isInterrupted()
                            && memoryCircuit.failed(SystemClock.uptimeMillis(), alternate))
                        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.MEMORY_CIRCUIT_OPEN, 1);
                    failure = unavailable;
                } finally {
                    remote.cancel(true);
                }
            }
        }
        // Gemini: MyMemory 超时/失败后及时回退离线引擎或缓存，不把长尾拖在在线路径上
        if (!Thread.currentThread().isInterrupted()) {
            local = alreadyDownloaded(mode, from, to, text);
            if (local != null) return local;
        }
        if (alternate && !Thread.currentThread().isInterrupted()) {
            Future<String> other = requestProvider(cancelled -> measured(mode, DiagnosticsRecorder.Engine.APERTIUM,
                    1, cancelled, () -> OnlineTranslation.apertium(from, to, text)));
            if (other != null) {
                long limit = OnlineTranslation.remoteWaitMillis(1);
                try {
                    String translated = OnlineTranslation.awaitProvider(other, limit);
                    if (translated != null && !translated.isBlank()) return translated;
                } catch (TimeoutException deadline) {
                    DIAG.providerDeadline(mode, DiagnosticsRecorder.Engine.APERTIUM, 1, limit);
                } finally {
                    other.cancel(true);
                }
            }
        }
        if (failure instanceof JSONException json) throw json;
        throw (IOException) failure;
    }

    private String translateBaidu(DiagnosticsRecorder.Mode mode, BaiduTranslation.Credentials credentials, String text) {
        List<String> pieces = OnlineTranslation.splitUtf8(text, BaiduTranslation.CHUNK_BYTES);
        if (pieces.isEmpty()) return null;
        Future<String> remote = requestProvider(cancelled -> measured(mode, DiagnosticsRecorder.Engine.BAIDU,
                1, cancelled, () -> BaiduTranslation.translate(pieces, credentials)));
        if (remote == null) return null;
        long deadline = OnlineTranslation.remoteWaitMillis(pieces.size());
        long delay = 15_000;
        try {
            return OnlineTranslation.awaitProvider(remote, deadline);
        } catch (TimeoutException slow) {
            DIAG.providerDeadline(mode, DiagnosticsRecorder.Engine.BAIDU, 1, deadline);
        } catch (OnlineTranslation.HttpFailure rejected) {
            if (rejected.status == 429 || rejected.status == 403) delay = 60_000;
        } catch (IOException | JSONException unavailable) {
            // The original text can still use the previously available engines.
        } finally {
            remote.cancel(true);
        }
        if (!Thread.currentThread().isInterrupted() && credentials.equals(baidu))
            baiduRetryAt = SystemClock.uptimeMillis() + delay;
        return null;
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

    private Translator fallbackTranslator(String from, String to) {
        String pair = from + "->" + to;
        synchronized (fallbackTranslators) {
            Translator existing = fallbackTranslators.get(pair);
            if (existing != null) return existing;
            if (fallbackTranslators.size() >= 4) {
                var oldest = fallbackTranslators.entrySet().iterator();
                if (oldest.hasNext()) {
                    var entry = oldest.next();
                    oldest.remove();
                    try { entry.getValue().close(); } catch (RuntimeException ignored) {}
                }
            }
            Translator created = Translation.getClient(new TranslatorOptions.Builder()
                    .setSourceLanguage(from).setTargetLanguage(to).build());
            fallbackTranslators.put(pair, created);
            return created;
        }
    }

    private void closeFallbackTranslators() {
        synchronized (fallbackTranslators) {
            for (Translator client : fallbackTranslators.values()) {
                try { client.close(); } catch (RuntimeException ignored) {}
            }
            fallbackTranslators.clear();
        }
    }

    private String translateMlKit(DiagnosticsRecorder.Mode mode, String from, String to, String text) {
        if (Thread.currentThread().isInterrupted()) return null;
        long started = 0;
        DiagnosticsRecorder.Outcome outcome = DiagnosticsRecorder.Outcome.FAILED;
        try {
            if (!modelReady(from) || !modelReady(to)) return null;
            started = System.nanoTime();
            Translator local = fallbackTranslator(from, to);
            String value = Tasks.await(local.translate(text), 850, TimeUnit.MILLISECONDS);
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
        long now = SystemClock.uptimeMillis();
        if (now < missingModelRetry.getOrDefault(code, 0L)) return false;
        boolean downloaded = Tasks.await(RemoteModelManager.getInstance().isModelDownloaded(
                new TranslateRemoteModel.Builder(code).build()), MODEL_PROBE_MS, TimeUnit.MILLISECONDS);
        if (downloaded) {
            availableModels.add(code);
            missingModelRetry.remove(code);
        } else missingModelRetry.put(code, now + 15_000);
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
