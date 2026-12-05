package com.suix.reader;

import java.io.IOException;
import java.io.Writer;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

/** Numeric-only, bounded, in-process runtime diagnostics. Producers never wait for an export. */
final class DiagnosticsRecorder {
    static final long UNKNOWN = -1;
    private static final int WIDTH = 11;
    private static final int FRAME = 1, PIPELINE = 2, SCROLL = 3, OVERLAY = 4, TRANSLATE = 5, WINDOW = 6,
            SCROLL_GEOMETRY = 7, MODEL_DOWNLOAD = 8;
    private static final String[] BUCKET_NAMES = {"LE_8_333_MS", "LE_16_667_MS", "LE_33_333_MS", "GT_33_333_MS", "UNKNOWN"};
    private static final String[] TYPES = {"", "F", "P", "S", "O", "T", "W", "G", "D"};
    private static final Pipeline[] PIPELINES = Pipeline.values();
    private static final Phase[] PHASES = Phase.values();
    private static final Mode[] MODES = Mode.values();
    private static final Engine[] ENGINES = Engine.values();
    private static final Outcome[] OUTCOMES = Outcome.values();
    private static final ProviderFailure[] FAILURES = ProviderFailure.values();
    private static final Window[] WINDOWS = Window.values();
    private static final ModelEvent[] MODEL_EVENTS = ModelEvent.values();
    static final DiagnosticsRecorder INSTANCE = new DiagnosticsRecorder(1200);

    enum Pipeline {
        SCAN_UPDATE, SNAPSHOT_OCR, OVERLAY_COMMIT, LAYOUT_PREPARE, STALE_SCAN, STALE_SNAPSHOT, STALE_LAYOUT,
        MOTION_SCAN_UPDATE, ANCHOR_UPDATE
    }
    enum Phase { IDLE, DRAG, FLING, UNKNOWN }
    enum Mode { OFFLINE, ONLINE, AZURE }
    enum Engine { NONE, CACHE, MLKIT_OFFLINE, GOOGLE, MYMEMORY, APERTIUM, AZURE, BUNDLED_OFFLINE }
    enum Outcome { OK, FAILED, THROTTLED, TIMEOUT, CANCELLED, FALLBACK_STARTED }
    enum ProviderFailure { NONE, HTTP, DNS, TLS, INVALID_RESPONSE, IO }
    enum ModelEvent { STARTED, READY, FAILED, TIMEOUT }
    enum ModelStage { NONE, WEBVIEW, PAGE, ASSETS, INFERENCE, WORKER, RENDERER }
    enum Window {
        SERVICE_CONNECTED, SERVICE_INTERRUPTED, SERVICE_DESTROYED, WINDOW_CHANGED, WINDOW_WEB_CLASSIFIED,
        PROTECTED_WINDOW_SKIPPED, PAUSED, RESUMED, LANG_CHANGED, FONT_SCALE_CHANGED,
        COMPENSATION_CHANGED, MODE_CHANGED, OCR_CHANGED, COMPARE_CHANGED, CONFIGURATION_CHANGED, WINDOW_RESIZED
    }

    private final long started = System.nanoTime();
    private final int capacity;
    private final long[] ring;
    private final ReentrantLock lock = new ReentrantLock();
    private int next;
    private int size;
    private long overwritten;
    private final LongAdder contended = new LongAdder();
    private final LongAdder[] intervals = counters(BUCKET_NAMES.length);
    private final LongAdder draws = new LongAdder(), slowDraws = new LongAdder(), estimatedMisses = new LongAdder();
    private final LongAdder backloggedDraws = new LongAdder();
    private final AtomicLong maxDraw = new AtomicLong();
    private final LongAdder stale = new LongAdder(), evicted = new LongAdder();
    private final LongAdder screenFrames = new LongAdder(), screenHints = new LongAdder();
    private final Timing paragraphBatchTime = new Timing();
    private final LongAdder usableBatches = new LongAdder(), paragraphBatchRows = new LongAdder();
    private final LongAdder segments = new LongAdder(), cacheHits = new LongAdder(), languageSkips = new LongAdder();
    private final LongAdder errorSumMilliPx = new LongAdder(), errorSamples = new LongAdder();
    private final AtomicLong maxError = new AtomicLong();
    private final LongAdder scrollSnapshotFallbacks = new LongAdder();
    private final LongAdder placementChecks = new LongAdder(), placementDistance = new LongAdder();
    private final AtomicLong maxPlacementDistance = new AtomicLong();
    private final Timing[] pipelineTimes = timings(PIPELINES.length);
    private final Timing[] engineTimes = timings(ENGINES.length);
    private final LongAdder[] engineOutcomes = counters(ENGINES.length * OUTCOMES.length);
    private final LongAdder[] engineModeOutcomes = counters(MODES.length * ENGINES.length * OUTCOMES.length);
    private final java.util.concurrent.ConcurrentHashMap<Integer, LongAdder> providerFailureCounts =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final LongAdder[] windowEvents = counters(WINDOWS.length);
    private final LongAdder[] modelEvents = counters(MODEL_EVENTS.length);
    private final LongAdder overlayUpdates = new LongAdder(), truncatedBlocks = new LongAdder();
    private final LongAdder pendingCovers = new LongAdder(), unfitLayouts = new LongAdder();
    private final LongAdder glyphFallbacks = new LongAdder(), backgroundFallbacks = new LongAdder();
    private final AtomicLong maxMergedBlocks = new AtomicLong();

    DiagnosticsRecorder(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("Empty ring");
        this.capacity = capacity;
        ring = new long[capacity * WIDTH];
    }

    private static LongAdder[] counters(int count) {
        LongAdder[] counters = new LongAdder[count];
        for (int i = 0; i < count; i++) counters[i] = new LongAdder();
        return counters;
    }

    private static Timing[] timings(int count) {
        Timing[] timings = new Timing[count];
        for (int i = 0; i < count; i++) timings[i] = new Timing();
        return timings;
    }

    private static final class Timing {
        final LongAdder count = new LongAdder();
        final LongAdder totalUs = new LongAdder();
        final AtomicLong maxUs = new AtomicLong();

        void add(long elapsedUs) {
            if (elapsedUs == UNKNOWN) return;
            totalUs.add(elapsedUs);
            maximum(maxUs, elapsedUs);
            count.increment();
        }
    }

    static long microsSince(long begin) {
        return (System.nanoTime() - begin) / 1_000L;
    }

    static int intervalBucket(long intervalUs) {
        if (intervalUs <= 0) return 4;
        if (intervalUs <= 8_333) return 0;
        if (intervalUs <= 16_667) return 1;
        if (intervalUs <= 33_333) return 2;
        return 3;
    }

    static boolean missedInterval(int refreshHz, long intervalUs) {
        return refreshHz > 0 && intervalUs > 1_250_000L / refreshHz;
    }

    private final LongAdder readingScans = new LongAdder(), paintedFrames = new LongAdder();
    void readingScan() { readingScans.increment(); }
    long activityCount() { return readingScans.sum() + draws.sum() + segments.sum() + screenFrames.sum(); }

    void frame(int refreshHz, long intervalUs, long drawUs, int covers, int clips,
               boolean backlog, boolean frequent, boolean emitSample) {
        int bucket = intervalBucket(intervalUs);
        boolean slow = drawUs > 4_000;
        boolean missed = missedInterval(refreshHz, intervalUs);
        draws.increment();
        if (covers > 0) paintedFrames.increment();
        intervals[bucket].increment();
        if (slow) slowDraws.increment();
        if (missed) estimatedMisses.increment();
        if (backlog) backloggedDraws.increment();
        maximum(maxDraw, drawUs);
        if (emitSample) append(FRAME, refreshHz, intervalUs, drawUs, covers, clips,
                slow ? 1 : 0, bucket, missed ? 1 : 0, (backlog ? 1 : 0) | (frequent ? 2 : 0));
    }

    void pipeline(Pipeline step, long totalUs, long scanUs, long pickUs, long ocrUs, long layoutUs, int dropped) {
        pipeline(step, totalUs, scanUs, pickUs, ocrUs, layoutUs, dropped, UNKNOWN);
    }

    void scan(Pipeline step, long totalUs, long foregroundUs, long scanUs, int dropped) {
        pipeline(step, totalUs, scanUs, UNKNOWN, UNKNOWN, UNKNOWN, dropped, foregroundUs);
    }

    private void pipeline(Pipeline step, long totalUs, long scanUs, long pickUs, long ocrUs, long layoutUs,
                          int dropped, long foregroundUs) {
        if (dropped > 0) stale.add(dropped);
        pipelineTimes[step.ordinal()].add(totalUs);
        append(PIPELINE, step.ordinal(), totalUs, scanUs, pickUs, ocrUs, layoutUs, dropped, foregroundUs, 0);
    }

    void dropped(Pipeline step) {
        pipeline(step, UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN, 1);
    }

    void scroll(Phase phase, int refreshHz, int compensationMs, float predictedX, float predictedY,
                boolean hasAnchor, float anchorX, float anchorY, int removed, boolean emitSample) {
        long predicted = milliPx(predictedX, predictedY);
        long actual = hasAnchor ? milliPx(anchorX, anchorY) : UNKNOWN;
        long error = hasAnchor ? milliPx(predictedX - anchorX, predictedY - anchorY) : UNKNOWN;
        if (error >= 0) {
            errorSamples.increment();
            errorSumMilliPx.add(error);
            maximum(maxError, error);
        }
        if (removed > 0) evicted.add(removed);
        if (emitSample) append(SCROLL, phase.ordinal(), refreshHz, compensationMs,
                predicted, actual, error, removed, Math.round(predictedY * 1000.0),
                hasAnchor ? Math.round(anchorY * 1000.0) : Long.MIN_VALUE);
    }

    private static long milliPx(float x, float y) {
        return Math.round(Math.hypot(x, y) * 1000);
    }

    void scrollGeometry(int container, int base, int matches, long sampleAgeMs,
                        float beforeY, float observedY, float appliedY) {
        if (matches == -2) scrollSnapshotFallbacks.increment();
        append(SCROLL_GEOMETRY, container, base, matches, sampleAgeMs, Math.round(beforeY * 1000.0),
                Math.round(observedY * 1000.0), Math.round(appliedY * 1000.0), 0, 0);
    }

    void checkPlacement(int previousTop, int measuredTop) {
        long distance = Math.abs((long) previousTop - measuredTop);
        placementChecks.increment();
        placementDistance.add(distance);
        maxPlacementDistance.accumulateAndGet(distance, Math::max);
    }

    void sampledScreenFrame() { screenFrames.increment(); }
    void screenMotionHint() { screenHints.increment(); }

    void paragraphBatch(int validRows, long elapsedUs) {
        paragraphBatchTime.add(elapsedUs);
        if (validRows > 0) {
            usableBatches.increment();
            paragraphBatchRows.add(validRows);
        }
    }

    void overlay(int nodes, int interactive, int merged, int glyphFallback, int backgroundFallback, int truncated) {
        overlay(nodes, interactive, merged, glyphFallback, backgroundFallback, truncated, 0, 0);
    }

    void overlay(int nodes, int interactive, int merged, int glyphFallback, int backgroundFallback, int truncated,
                 int pending, int rejected) {
        overlayUpdates.increment();
        truncatedBlocks.add(truncated);
        glyphFallbacks.add(glyphFallback);
        backgroundFallbacks.add(backgroundFallback);
        pendingCovers.add(pending);
        unfitLayouts.add(rejected);
        maximum(maxMergedBlocks, merged);
        append(OVERLAY, nodes, interactive, merged, glyphFallback, backgroundFallback, truncated, pending, rejected, 0);
    }

    void translation(Mode mode, int total, int hits, int skipped, Engine engine, long elapsedUs,
                     Outcome outcome, boolean inputBatch) {
        translation(mode, total, hits, skipped, engine, elapsedUs, outcome, inputBatch, 0);
    }

    void provider(Mode mode, Engine engine, int count, long elapsedUs, Outcome outcome,
                  ProviderFailure failure, int httpStatus) {
        long failureCode = httpStatus >= 100 && httpStatus <= 599 ? httpStatus : -failure.ordinal();
        if (failureCode != 0 && outcome != Outcome.CANCELLED) {
            int key = engine.ordinal() * 1_000 + (int) failureCode + 100;
            providerFailureCounts.computeIfAbsent(key, ignored -> new LongAdder()).increment();
        }
        translation(mode, count, 0, 0, engine, elapsedUs, outcome, false, failureCode);
    }

    void providerDeadline(Mode mode, Engine engine, int count, long deadlineMs) {
        translation(mode, count, 0, 0, engine, deadlineMs * 1_000, Outcome.FALLBACK_STARTED, false, 0);
    }

    private void translation(Mode mode, int total, int hits, int skipped, Engine engine, long elapsedUs,
                             Outcome outcome, boolean inputBatch, long failureCode) {
        if (inputBatch) {
            segments.add(total);
            cacheHits.add(hits);
        }
        languageSkips.add(skipped);
        if (engine != Engine.NONE && engine != Engine.CACHE) {
            if (outcome != Outcome.FALLBACK_STARTED) engineTimes[engine.ordinal()].add(elapsedUs);
            int engineOutcome = engine.ordinal() * OUTCOMES.length + outcome.ordinal();
            engineOutcomes[engineOutcome].increment();
            engineModeOutcomes[mode.ordinal() * engineOutcomes.length + engineOutcome].increment();
        }
        append(TRANSLATE, mode.ordinal(), total, hits, skipped, engine.ordinal(),
                elapsedUs, outcome.ordinal(), inputBatch ? 1 : 0, failureCode);
    }

    void window(Window event, boolean web, int sdk) {
        window(event, web, sdk, Integer.MIN_VALUE);
    }

    void window(Window event, boolean web, int sdk, int compensationMs) {
        windowEvents[event.ordinal()].increment();
        append(WINDOW, event.ordinal(), web ? 1 : 0, sdk, compensationMs, 0, 0, 0, 0, 0);
    }

    void modelDownload(ModelEvent event, Engine engine, ModelStage stage, int code, long durationMs) {
        modelEvents[event.ordinal()].increment();
        append(MODEL_DOWNLOAD, event.ordinal(), code, durationMs, engine.ordinal(), stage.ordinal(), 0, 0, 0, 0);
    }

    private static void maximum(AtomicLong counter, long candidate) {
        long existing = counter.get();
        while (candidate > existing && !counter.compareAndSet(existing, candidate)) existing = counter.get();
    }

    private void append(int kind, long a, long b, long c, long d, long e, long f, long g, long h, long i) {
        if (!lock.tryLock()) {
            contended.increment();
            return;
        }
        try {
            int base = next * WIDTH;
            ring[base] = kind;
            ring[base + 1] = (System.nanoTime() - started) / 1_000_000L;
            ring[base + 2] = a;
            ring[base + 3] = b;
            ring[base + 4] = c;
            ring[base + 5] = d;
            ring[base + 6] = e;
            ring[base + 7] = f;
            ring[base + 8] = g;
            ring[base + 9] = h;
            ring[base + 10] = i;
            next = (next + 1) % capacity;
            if (size < capacity) size++;
            else overwritten++;
        } finally {
            lock.unlock();
        }
    }

    void writeReport(Writer out, int androidSdk) throws IOException {
        writeReport(out, androidSdk, 0);
    }

    void writeReport(Writer out, int androidSdk, int versionCode) throws IOException {
        writeReport(out, androidSdk, versionCode, false, false);
    }

    void writeReport(Writer out, int androidSdk, int versionCode,
                     boolean accessibilityEnabled, boolean translationRequested) throws IOException {
        writeReport(out, androidSdk, versionCode, accessibilityEnabled, translationRequested, null);
    }

    void writeReport(Writer out, int androidSdk, int versionCode,
                     boolean accessibilityEnabled, boolean translationRequested, Settings settings) throws IOException {
        long[] snapshot = new long[ring.length];
        int count;
        long replaced;
        lock.lock();
        try {
            count = size;
            replaced = overwritten;
            int first = (next + capacity - size) % capacity;
            int tail = Math.min(size, capacity - first);
            System.arraycopy(ring, first * WIDTH, snapshot, 0, tail * WIDTH);
            if (tail < size) System.arraycopy(ring, 0, snapshot, tail * WIDTH, (size - tail) * WIDTH);
        } finally {
            lock.unlock();
        }

        long errors = errorSamples.sum(), inputs = segments.sum(), hits = cacheHits.sum();
        line(out, "SUIYI_RUNTIME_DIAGNOSTICS schema=1 androidSdk=" + androidSdk
                + " versionCode=" + versionCode + " time=process_elapsed_ms");
        line(out, "accessibilityEnabled=" + accessibilityEnabled + " translationRequested=" + translationRequested);
        if (settings != null) {
            line(out, "translationMode=" + settings.mode + " sourceLanguage=" + settings.source
                    + " targetLanguage=" + settings.target);
        }
        line(out, "events=" + count + " capacity=" + capacity + " overwritten=" + replaced
                + " contentionDropped=" + contended.sum());
        line(out, "readingScans=" + readingScans.sum() + " framesWithTranslation=" + paintedFrames.sum());
        line(out, "draws=" + draws.sum() + " slowDraws=" + slowDraws.sum() + " maxDrawUs=" + maxDraw.get()
                + " estimatedMissedIntervals=" + estimatedMisses.sum() + " backloggedDraws=" + backloggedDraws.sum());
        StringBuilder histogram = new StringBuilder("fpsBucket");
        for (int i = 0; i < intervals.length; i++) histogram.append(' ').append(BUCKET_NAMES[i])
                .append('=').append(intervals[i].sum());
        line(out, histogram.toString());
        line(out, "droppedStaleTasks=" + stale.sum() + " staleGhostEvicted=" + evicted.sum());
        line(out, "overlayUpdates=" + overlayUpdates.sum() + " maxMergedBlocks=" + maxMergedBlocks.get()
                + " glyphFallbacksAcrossUpdates=" + glyphFallbacks.sum()
                + " backgroundFallbacksAcrossUpdates=" + backgroundFallbacks.sum()
                + " truncatedBlocksAcrossUpdates=" + truncatedBlocks.sum()
                + " pendingCoversAcrossUpdates=" + pendingCovers.sum() + " unfitLayoutsAcrossUpdates=" + unfitLayouts.sum());
        line(out, "cacheHits=" + hits + " submittedSegments=" + inputs + " cacheHitPct="
                + (inputs == 0 ? "-" : String.valueOf(Math.round(hits * 1000.0 / inputs) / 10.0))
                + " skippedSameLangCount=" + languageSkips.sum());
        line(out, "scrollErrorSamples=" + errors + " avgScrollErrorPx="
                + (errors == 0 ? "-" : decimal(Math.round((double) errorSumMilliPx.sum() / errors)))
                + " maxScrollErrorPx=" + (errors == 0 ? "-" : decimal(maxError.get())));
        line(out, "scrollSnapshotFallbacks=" + scrollSnapshotFallbacks.sum());
        long checked = placementChecks.sum();
        line(out, "screenFrames=" + screenFrames.sum() + " acceptedScrollHints=" + screenHints.sum());
        long batches = paragraphBatchTime.count.sum();
        line(out, "paragraphBatchReads=" + batches + " usable=" + usableBatches.sum()
                + " matchedNodes=" + paragraphBatchRows.sum() + " avgMs="
                + (batches == 0 ? "-" : decimal(paragraphBatchTime.totalUs.sum() / batches)));
        line(out, "nodePlacementChecks=" + checked + " avgTopCorrectionPx="
                + (checked == 0 ? "-" : decimal(Math.round(1000.0 * placementDistance.sum() / checked)))
                + " maxTopCorrectionPx=" + (checked == 0 ? "-" : maxPlacementDistance.get()));
        for (Pipeline stage : PIPELINES) {
            Timing timing = pipelineTimes[stage.ordinal()];
            long samples = timing.count.sum();
            if (samples > 0) line(out, timingSummary("pipeline=" + stage, timing, samples));
        }
        for (Engine engine : ENGINES) {
            int index = engine.ordinal() * OUTCOMES.length;
            Timing timing = engineTimes[engine.ordinal()];
            long samples = timing.count.sum();
            if (samples == 0 && engineOutcomes[index + Outcome.FALLBACK_STARTED.ordinal()].sum() == 0) continue;
            StringBuilder stats = new StringBuilder(samples == 0 ? "engine=" + engine + " samples=0"
                    : timingSummary("engine=" + engine, timing, samples));
            for (Outcome outcome : OUTCOMES) stats.append(' ').append(outcome).append('=')
                    .append(engineOutcomes[index + outcome.ordinal()].sum());
            line(out, stats.toString());
        }
        for (Mode mode : MODES) {
            for (Engine engine : ENGINES) {
                int index = mode.ordinal() * engineOutcomes.length + engine.ordinal() * OUTCOMES.length;
                StringBuilder counts = new StringBuilder();
                for (Outcome outcome : OUTCOMES) {
                    long total = engineModeOutcomes[index + outcome.ordinal()].sum();
                    if (total > 0) counts.append(' ').append(outcome).append('=').append(total);
                }
                if (counts.length() > 0) line(out, "engineMode=" + mode + " engine=" + engine + counts);
            }
        }
        for (var failure : new java.util.TreeMap<>(providerFailureCounts).entrySet()) {
            int key = failure.getKey();
            int code = key % 1_000 - 100;
            line(out, "providerFailure=" + ENGINES[key / 1_000]
                    + " kind=" + (code > 0 ? ProviderFailure.HTTP : FAILURES[-code])
                    + (code > 0 ? " status=" + code : "") + " count=" + failure.getValue().sum());
        }
        StringBuilder windows = new StringBuilder("windowCounts");
        for (Window event : WINDOWS) {
            long total = windowEvents[event.ordinal()].sum();
            if (total > 0) windows.append(' ').append(event).append('=').append(total);
        }
        line(out, windows.toString());
        StringBuilder models = new StringBuilder("offlineModelDownloads");
        for (ModelEvent event : MODEL_EVENTS) {
            models.append(' ').append(event).append('=').append(modelEvents[event.ordinal()].sum());
        }
        line(out, models.toString());
        line(out, "Frame timing scope: overlay redraw intervals during motion. A miss is a gap >1.25 display periods.");
        line(out, "Pipeline timings belong to the named stage. '-' indicates an unavailable measure.");
        line(out, "allocWarning signals repeated short draw gaps or queued layout work.");
        line(out, "Events capped at ring capacity. Aggregate counters cover the app process.");
        for (int row = 0; row < count; row++) writeEvent(out, snapshot, row * WIDTH);
    }

    record Settings(Mode mode, String source, String target) {
        Settings {
            source = languageCode(source);
            target = languageCode(target);
        }

        private static String languageCode(String code) {
            for (String language : SettingsStore.CODES) if (language.equals(code)) return language;
            return "unknown";
        }
    }

    private static String timingSummary(String label, Timing timing, long samples) {
        return label + " samples=" + samples + " avgMs=" + decimal(timing.totalUs.sum() / samples)
                + " maxMs=" + decimal(timing.maxUs.get());
    }

    private static void writeEvent(Writer out, long[] rows, int index) throws IOException {
        int type = (int) rows[index];
        long a = rows[index + 2], b = rows[index + 3], c = rows[index + 4], d = rows[index + 5];
        long e = rows[index + 6], f = rows[index + 7], g = rows[index + 8], h = rows[index + 9], i = rows[index + 10];
        String fields = switch (type) {
            case FRAME -> "refreshRateHz=" + a + "|frameIntervalMs=" + decimal(b) + "|onDrawDurationUs=" + c
                    + "|overlayCount=" + d + "|clipRectCount=" + e + "|slowDraw=" + (f != 0)
                    + "|fpsBucket=" + BUCKET_NAMES[(int) g] + "|estimatedMiss=" + (h != 0) + "|allocWarning=" + (i != 0)
                    + "|layoutBacklog=" + ((i & 1) != 0) + "|shortDrawBurst=" + ((i & 2) != 0);
            case PIPELINE -> "stage=" + PIPELINES[(int) a] + "|pipelineTotalMs=" + decimal(b) + "|scanMs=" + decimal(c)
                    + "|screenshotPickMs=" + decimal(d) + "|ocrMs=" + decimal(e)
                    + "|layoutMs=" + decimal(f) + "|droppedStaleTasks=" + g + "|foregroundMs=" + decimal(h);
            case SCROLL -> "scrollPhase=" + PHASES[(int) a] + "|refreshRateHz=" + b + "|compensationMs=" + c
                    + "|predictedOffsetPx=" + decimal(d) + "|actualAnchorOffsetPx=" + decimal(e)
                    + "|errorPx=" + decimal(f) + "|staleGhostEvicted=" + g
                    + "|drawnYPx=" + signedDecimal(h) + "|anchorYPx=" + signedDecimal(i);
            case SCROLL_GEOMETRY -> "basis=screen|container=" + a + "|base=" + b + "|matches=" + c
                    + "|sampleAgeMs=" + d + "|beforeYPx=" + signedDecimal(e)
                    + "|observedYPx=" + signedDecimal(f) + "|appliedYPx=" + signedDecimal(g);
            case MODEL_DOWNLOAD -> "outcome=" + MODEL_EVENTS[(int) a] + "|errorCode=" + b + "|durationMs=" + c
                    + "|engine=" + ENGINES[(int) d] + "|stage=" + ModelStage.values()[(int) e];
            case OVERLAY -> "rawNodeCount=" + number(a) + "|filteredInteractiveCount=" + number(b)
                    + "|mergedBlockCount=" + number(c) + "|glyphFallbackCount=" + number(d)
                    + "|complexBgFallbackCount=" + number(e) + "|truncatedBlockCount=" + number(f)
                    + "|pendingCoverCount=" + g + "|unfitLayoutCount=" + h;
            case TRANSLATE -> "mode=" + MODES[(int) a] + "|totalSegments=" + b + "|memCacheHits=" + c
                    + "|skippedSameLangCount=" + d + "|engineUsed=" + ENGINES[(int) e]
                    + "|engineLatencyMs=" + decimal(f) + "|rateLimitedOrFailed="
                    + (OUTCOMES[(int) g] == Outcome.FAILED || OUTCOMES[(int) g] == Outcome.THROTTLED
                        || OUTCOMES[(int) g] == Outcome.TIMEOUT)
                    + "|outcome=" + OUTCOMES[(int) g] + "|submission=" + (h != 0)
                    + "|failureKind=" + (i > 0 ? ProviderFailure.HTTP : FAILURES[(int) -i])
                    + "|httpStatus=" + (i > 0 ? Long.toString(i) : "-");
            case WINDOW -> "eventType=" + WINDOWS[(int) a] + "|isWebNodePresent=" + (b != 0) + "|androidSdk=" + c
                    + (d == Integer.MIN_VALUE ? "" : "|compensationMs=" + d);
            default -> "";
        };
        line(out, TYPES[type] + '|' + rows[index + 1] + '|' + fields);
    }

    private static String decimal(long thousandths) {
        return thousandths < 0 ? "-" : String.valueOf(thousandths / 1000.0);
    }

    private static String signedDecimal(long thousandths) {
        return thousandths == Long.MIN_VALUE ? "-" : String.valueOf(thousandths / 1000.0);
    }

    private static String number(long value) {
        return value < 0 ? "-" : String.valueOf(value);
    }

    private static void line(Writer out, String text) throws IOException {
        out.write(text);
        out.write('\n');
    }
}
