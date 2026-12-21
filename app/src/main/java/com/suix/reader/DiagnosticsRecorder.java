package com.suix.reader;

import java.io.IOException;
import java.io.Writer;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

/** Numeric-only, bounded, in-process runtime diagnostics. Producers never wait for an export. */
final class DiagnosticsRecorder {
    static final long UNKNOWN = -1;
    private static final int WIDTH = 15;
    private static final int FRAME = 1, PIPELINE = 2, SCROLL = 3, OVERLAY = 4, TRANSLATE = 5, WINDOW = 6,
            SCROLL_GEOMETRY = 7, MODEL_DOWNLOAD = 8, DRAW_BLOCK = 9, DRAW_APPLY = 10, ALIGN = 11, JANK = 12, OCR = 13, RENDER_ISSUE = 14, ORIGIN_PROBE = 15;
    private static final String[] BUCKET_NAMES = {"LE_8_333_MS", "LE_16_667_MS", "LE_33_333_MS", "GT_33_333_MS", "UNKNOWN"};
    private static final String[] TYPES = {"", "F", "P", "S", "O", "T", "W", "G", "D", "B", "A", "Q", "J", "I", "R", "Y"};
    private static final Pipeline[] PIPELINES = Pipeline.values();
    private static final Phase[] PHASES = Phase.values();
    private static final Mode[] MODES = Mode.values();
    private static final Engine[] ENGINES = Engine.values();
    private static final Outcome[] OUTCOMES = Outcome.values();
    private static final ProviderFailure[] FAILURES = ProviderFailure.values();
    private static final Window[] WINDOWS = Window.values();
    private static final ModelEvent[] MODEL_EVENTS = ModelEvent.values();
    private static final RenderIssue[] RENDER_ISSUES = RenderIssue.values();
    static final DiagnosticsRecorder INSTANCE = new DiagnosticsRecorder(4096);

    enum Pipeline {
        SCAN_UPDATE, SNAPSHOT_OCR, OVERLAY_COMMIT, LAYOUT_PREPARE, STALE_SCAN, STALE_SNAPSHOT, STALE_LAYOUT,
        MOTION_SCAN_UPDATE, ANCHOR_UPDATE, ANCHOR_APPLY, SCAN_APPLY, SCAN_CANCELLED_EARLY
    }
    enum RenderIssue { WIDTH, LAYOUT_PENDING, ORIGINAL_NOT_VISIBLE, POSITION_UNCERTAIN, OCCLUDED_OR_CLIPPED,
        STALE_RESULT, CACHED_PLACEMENT_RETRY, FINAL_GATE_FAR, FINAL_GATE_WAITING, FINAL_GATE_RECOVERED,
        SETTLE_FRAME, STALE_GEOMETRY_DISCARDED, WINDOW_BLOCKED, STALE_RETRY_ONCE, OCR_MOTION_EVICTED,
        FAST_COORDINATE_MOVE, AHEAD_STARTED, AHEAD_READY, AHEAD_HIT, AHEAD_TREE_VISITED,
        AHEAD_TREE_TEXT, AHEAD_TREE_FILTERED, AHEAD_TREE_NO_POSITION, AHEAD_TREE_INHERITED,
        AHEAD_TREE_ACCEPTED, AHEAD_QUEUE_ACCEPTED, AHEAD_WAITING_SLOT, WIDER_COLUMN, HORIZONTAL_COLUMN_HELD, MASK_LANE_EXTENDED, GLYPH_TOP_ALIGNED, BLANK_MASK_AVOIDED, VISIBLE_TAIL_ANCHORED, ONE_LINE_PARAGRAPH_GAP, READING_END_ALIGNED, CROSS_PARAGRAPH_JUMP_BLOCKED, NODE_SCROLLED_AWAY, APPLY_DEFERRED, APPLY_MOUNTED_CLIPPED, WRAP_HELD, VISUAL_SEEDED, VISUAL_MATCHED, VISUAL_APPLIED, VISUAL_EXPIRED, VISUAL_IDLE_CAPTURE, VISUAL_MOTION_CAPTURE, VISUAL_SOURCE_CLIPPED, VISUAL_SOURCE_COMPLETE, DIRECT_TRANSIENT_MISS, DIRECT_RECOVERED, DIRECT_DRAW_FOLLOW, FLOW_SOURCE_VERIFIED, FLOW_STEP_ACCEPTED, FLOW_DRAW_FOLLOW, FLOW_ELIGIBLE_BLOCKS, AHEAD_TREE_ORDERED, FLOW_OPENCV_AGREE, FLOW_OPENCV_FALLBACK, FLOW_OPENCV_DISAGREE, CLIP_VIEWPORT, CLIP_LAYOUT_HEIGHT, CLIP_LAYOUT_WIDTH, CLIP_OBSTRUCTION, FLOW_NO_TRUSTED_ROI, FLOW_REFERENCE_NATIVE, FLOW_REFERENCE_READY, FLOW_REFERENCE_GEOMETRY_REJECTED, FLOW_FRAME_NO_REFERENCE, FLOW_FRAME_BAD_CLOCK, FLOW_FRAME_SIZE_MISMATCH, FLOW_FINGERPRINT_MISMATCH, STATIONARY_ANCHOR_RENEWED, NEIGHBOR_POSITION_CONFLICT, PRIORITY_ANCHOR_READ, FLOW_BOOTSTRAP_REQUEST, FLOW_BOOTSTRAP_READY, FLOW_BOOTSTRAP_CAPTURE_FAILED, FLOW_BOOTSTRAP_BUFFER_MATCH, ANCHOR_RATE_REDUCED, MEMORY_CIRCUIT_OPEN, MLKIT_FIRST_USED, NODE_TRACK_RECOVERY, FLING_PAIR_RECOVERY, PAGE_RELAY, FLOW_SHIFT_MATCH, FLOW_WITNESS_TARGET, FLOW_GATE_REJECTED, FLOW_LAYOUT_NEWER, FLOW_TIME_GAP, STAGGERED_PAIR, SECOND_ANCHOR_PROBE, FINAL_SOURCE_CONTRADICTION, FINAL_LOCAL_REPAIR, ANCHOR_EARLY_OFFERED, ANCHOR_EARLY_REDRAW, ANCHOR_EARLY_PAINTED, LOCAL_STATIONARY_REPAIR, NATIVE_CARD_PAINTED, NATIVE_CARD_NO_ROOM, UNVERIFIED_REVERSE_HELD,
        PROBE_RESIDUAL_REMOVED, PROBE_REQUIRES_BATCH, PADDLE_LINES, PADDLE_FALLBACK, BERGAMOT_ERROR }
    private final LongAdder[] renderIssues = counters(RENDER_ISSUES.length);
    enum Phase { IDLE, DRAG, FLING, UNKNOWN }
    enum Mode { OFFLINE, ONLINE, AZURE }
    enum Engine { NONE, CACHE, MLKIT_OFFLINE, GOOGLE, MYMEMORY, APERTIUM, AZURE, BUNDLED_OFFLINE, BAIDU, BERGAMOT }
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
    private final Distribution drawTime = new Distribution(), redrawIntervalTime = new Distribution();
    private final Distribution scanTime = new Distribution(), layoutTime = new Distribution(), ocrTime = new Distribution();
    private final LongAdder appliedDraws = new LongAdder(), failedDraws = new LongAdder(), skippedDraws = new LongAdder();
    private final LongAdder waitingDraws = new LongAdder(), clippedDraws = new LongAdder(), relocations = new LongAdder();
    private final Distribution alignmentY = new Distribution();
    private final LongAdder alignmentMisses = new LongAdder(), alignmentErrorX = new LongAdder();
    private final AtomicLong worstAlignmentX = new AtomicLong();
    private final LongAdder sameNodePairs = new LongAdder(), movedOnSameNode = new LongAdder();
    private final AtomicLong worstSameNodeMove = new AtomicLong();
    private final LongAdder jankBursts = new LongAdder();
    private final AtomicLong worstSlowStreak = new AtomicLong();
    private final JankWindow jank = new JankWindow();
    private final Distribution paragraphBatchTime = new Distribution();
    private final LongAdder usableBatches = new LongAdder(), paragraphBatchRows = new LongAdder();
    private final LongAdder segments = new LongAdder(), cacheHits = new LongAdder(), languageSkips = new LongAdder();
    private final LongAdder errorSumMilliPx = new LongAdder(), errorSamples = new LongAdder();
    private final java.util.concurrent.atomic.AtomicInteger alignSampleCounter = new java.util.concurrent.atomic.AtomicInteger();
    private final AtomicLong maxError = new AtomicLong();
    private final LongAdder scrollSnapshotFallbacks = new LongAdder();
    private final LongAdder placementChecks = new LongAdder(), placementDistance = new LongAdder();
    private final AtomicLong maxPlacementDistance = new AtomicLong();
    private final Distribution[] pipelineTimes = timings(PIPELINES.length);
    private final Distribution[] engineTimes = timings(ENGINES.length);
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

    private static Distribution[] timings(int count) {
        Distribution[] timings = new Distribution[count];
        for (int i = 0; i < count; i++) timings[i] = new Distribution();
        return timings;
    }

    private static final class Distribution {
        final LongAdder count = new LongAdder();
        final LongAdder total = new LongAdder();
        final AtomicLong peak = new AtomicLong();
        // Bounded logarithmic histogram with four subdivisions per octave.
        final java.util.concurrent.atomic.AtomicLongArray histogram = new java.util.concurrent.atomic.AtomicLongArray(256);
        static int bucket(long value) {
            if (value <= 3) return (int) Math.max(0, value);
            int power = 63 - Long.numberOfLeadingZeros(value);
            return power * 4 + (int) ((value >>> (power - 2)) & 3);
        }
        static long upper(int bucket) {
            if (bucket < 8) return Math.min(bucket, 3);
            int power = bucket / 4;
            return ((5L + bucket % 4) << (power - 2)) - 1;
        }
        long percentile(int percent, long samples) {
            long rank = Math.max(1, (long) Math.ceil(samples * (percent / 100.0)));
            for (int i = 0; i < histogram.length(); i++) {
                rank -= histogram.get(i);
                if (rank <= 0) return Math.min(peak.get(), upper(i));
            }
            return peak.get();
        }

        void add(long value) {
            if (value < 0) return;
            histogram.incrementAndGet(bucket(value));
            total.add(value);
            maximum(peak, value);
            count.increment();
        }
    }

    static final class JankWindow {
        private static final long WINDOW_MS = 500;
        private final long[] misses = new long[3];
        private int cursor, samples, streak;
        private long began = -1, lastBad = -1, streakBegan;
        boolean active() { return began >= 0; }
        long began() { return began; }
        int streak() { return streak; }
        // 1 = new cluster, 0 = no change, -1 = cluster ended.
        int record(long now, boolean motion, boolean slow, boolean miss) {
            boolean ended = active() && (!motion || now - lastBad > WINDOW_MS);
            if (ended) began = -1;
            if (!motion) {
                streak = samples = cursor = 0;
                return ended ? -1 : 0;
            }
            if (lastBad < 0 || now - lastBad > WINDOW_MS) streak = 0;
            if (slow || miss) {
                if (streak == 0) streakBegan = now;
                streak = Math.min(1_000_000, streak + 1);
            } else {
                streak = 0;
            }
            if (miss) {
                misses[cursor] = now;
                cursor = (cursor + 1) % misses.length;
                samples = Math.min(misses.length, samples + 1);
            }
            if (slow || miss) lastBad = now;
            boolean clustered = miss && samples == misses.length && now - misses[cursor] <= WINDOW_MS;
            if (!active() && (streak >= 3 || clustered)) {
                began = clustered ? Math.min(misses[cursor], streak == 0 ? now : streakBegan) : streakBegan;
                return 1;
            }
            return ended ? -1 : 0;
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
        drawTime.add(drawUs);
        if (intervalUs > 0) redrawIntervalTime.add(intervalUs);
        long now = (System.nanoTime() - started) / 1_000_000L;
        long previousStart = jank.began();
        int burst = jank.record(now, intervalUs > 0, slow, missed);
        maximum(worstSlowStreak, jank.streak());
        if (burst == 1) jankBursts.increment();
        if (burst != 0) append(JANK, burst, burst > 0 ? jank.began() : previousStart, now,
                jank.streak(), intervalUs, drawUs, 0, 0, 0);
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
        scanTime.add(scanUs);
        ocrTime.add(ocrUs);
        if (step == Pipeline.LAYOUT_PREPARE) layoutTime.add(layoutUs);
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

    // Only record disagreements. A proposed step is not a Canvas measurement.
    void originProbe(int container, int bound, int placed, int node, boolean accepted) {
        if (accepted && bound == placed) return;
        renderIssue(accepted ? RenderIssue.PROBE_RESIDUAL_REMOVED : RenderIssue.PROBE_REQUIRES_BATCH, 1);
        append(ORIGIN_PROBE, container, bound, placed, node, accepted ? 1 : 0, 0, 0, 0, 0);
    }

    void checkPlacement(int previousTop, int measuredTop) {
        long distance = Math.abs((long) previousTop - measuredTop);
        placementChecks.increment();
        placementDistance.add(distance);
        maxPlacementDistance.accumulateAndGet(distance, Math::max);
    }

    void positionedBlock(long frame, long block, int y, long deltaY, long mask, long text, int flags,
                         long originY, long contentY, long overlay, long viewport, int group, long clip) {
        append(DRAW_BLOCK, frame, block, y, deltaY, mask, text, flags, originY, contentY,
                overlay, viewport, group, clip);
    }

    void drawnBlock(long frame, long block, int y, long deltaY, long mask, long text, int flags) {
        append(DRAW_BLOCK, frame, block, y, deltaY, mask, text, flags, 0, 0);
    }

    void drawnFrame(long frame, int applied, int failed, int skipped, int waiting, int clipped, int corrected,
                    boolean emit) {
        appliedDraws.add(applied);
        failedDraws.add(failed);
        skippedDraws.add(skipped);
        waitingDraws.add(waiting);
        clippedDraws.add(clipped);
        relocations.add(corrected);
        if (emit) append(DRAW_APPLY, frame, applied, failed, skipped, waiting, clipped, corrected, 0, 0);
    }

    void alignmentMissing() { alignmentMisses.increment(); }

    void sameNodePosition(long drawDeltaY) {
        sameNodePairs.increment();
        long distance = Math.abs(drawDeltaY);
        if (distance > 2) movedOnSameNode.increment();
        maximum(worstSameNodeMove, distance);
    }

    void alignment(long frame, long block, int dx, int dy, long drawnMask, long target, long ageUs,
                   long readUs, int targetCoveredPermille, boolean moving) {
        if (moving) {
            alignmentY.add(Math.abs((long) dy));
            alignmentErrorX.add(Math.abs((long) dx));
            maximum(worstAlignmentX, Math.abs((long) dx));
        }
        // Gemini: sample high-frequency Q during smooth scroll; full detail on large error / idle settle
        int adx = Math.abs(dx), ady = Math.abs(dy);
        boolean stateChange = ady >= DiagSampling.SCROLL_ERROR_THRESHOLD_PX || adx >= DiagSampling.SCROLL_ERROR_THRESHOLD_PX
                || !moving;
        boolean emit = stateChange || (alignSampleCounter.incrementAndGet() % DiagSampling.SMOOTH_SAMPLE_EVERY) == 0;
        if (emit) append(ALIGN, frame, block, dx, dy, drawnMask, target, ageUs, readUs, targetCoveredPermille);
    }

    void renderIssue(RenderIssue reason, int count) {
        if (count > 0) renderIssues[reason.ordinal()].add(count);
    }

    void renderIssueSample(RenderIssue reason, int count) {
        renderIssue(reason, count);
        if (count > 0) append(RENDER_ISSUE, reason.ordinal(), count, 0, 0, 0, 0, 0, 0, 0);
    }

    void ocrEvidence(int first, int added, boolean retried, boolean retryOk, int scalePermille) {
        append(OCR, first, added, retried ? 1 : 0, retryOk ? 1 : 0, scalePermille, 0, 0, 0, 0);
    }

    static long packedRect(int l, int t, int r, int b) {
        return ((long) (l & 65535) << 48) | ((long) (t & 65535) << 32) | ((long) (r & 65535) << 16) | (b & 65535L);
    }

    private static String rect(long packed) {
        if (packed == 0) return "-";
        return (short) (packed >>> 48) + "," + (short) (packed >>> 32) + ","
                + (short) (packed >>> 16) + "," + (short) packed;
    }

    void sampledScreenFrame() { screenFrames.increment(); }
    void screenMotionHint() { screenHints.increment(); }

    enum BatchResult { NO_CLIP, NO_MATCH, NO_BOUNDS, NO_LEADER, STALE, ACCEPTED, RECOVERED }
    private final LongAdder[] batchResults = counters(BatchResult.values().length);
    private final LongAdder verifiedBatchNodes = new LongAdder();

    void paragraphBatch(int validRows, long elapsedUs, BatchResult result) {
        batchResults[result.ordinal()].increment();
        verifiedBatchNodes.add(validRows);
        paragraphBatchTime.add(elapsedUs);
        if (result == BatchResult.ACCEPTED || result == BatchResult.RECOVERED) {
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
        append(kind, a,b,c,d,e,f,g,h,i,0,0,0,0);
    }

    private void append(int kind, long a, long b, long c, long d, long e, long f, long g, long h, long i,
                        long overlay, long viewport, long group, long clip) {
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
            ring[base + 11] = overlay;
            ring[base + 12] = viewport;
            ring[base + 13] = group;
            ring[base + 14] = clip;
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
        long real = alignmentY.count.sum();
        line(out, "scrollErrorSamples=" + real + " avgScrollErrorPx="
                + (real == 0 ? "-" : decimal(Math.round(1000.0 * alignmentY.total.sum() / real)))
                + " maxScrollErrorPx=" + (real == 0 ? "-" : alignmentY.peak.get())
                + " avgScrollErrorXPx=" + (real == 0 ? "-" : decimal(Math.round(1000.0 * alignmentErrorX.sum() / real)))
                + " maxScrollErrorXPx=" + (real == 0 ? "-" : worstAlignmentX.get())
                + " alignmentMissing=" + alignmentMisses.sum());
        if (real > 0) line(out, "scrollErrorYPx p50=" + alignmentY.percentile(50, real)
                + " p90=" + alignmentY.percentile(90, real) + " p99=" + alignmentY.percentile(99, real));
        line(out, "sameNodeBoundsPairs=" + sameNodePairs.sum() + " drawMoveOver2px=" + movedOnSameNode.sum()
                + " maxDrawMovePx=" + worstSameNodeMove.get());
        line(out, "predictionErrorSamples=" + errors + " avgPredictionErrorPx="
                + (errors == 0 ? "-" : decimal(Math.round((double) errorSumMilliPx.sum() / errors)))
                + " maxPredictionErrorPx=" + (errors == 0 ? "-" : decimal(maxError.get())));
        line(out, "translationApplied=" + appliedDraws.sum() + " translationFailedToApply=" + failedDraws.sum()
                + " translationSkipped=" + skippedDraws.sum() + " awaitingResult=" + waitingDraws.sum()
                + " drawTruncations=" + clippedDraws.sum() + " relocationsDrawn=" + relocations.sum());
        StringBuilder issues = new StringBuilder("renderIssueCounts");
        for (RenderIssue reason : RENDER_ISSUES) issues.append(' ').append(reason).append('=')
                .append(renderIssues[reason.ordinal()].sum());
        line(out, issues.toString());
        line(out, "jankBursts=" + jankBursts.sum() + " worstConsecutiveSlowOrMissedDraws=" + worstSlowStreak.get());
        timingIfPresent(out, "draw=onDraw", drawTime);
        timingIfPresent(out, "draw=redrawInterval", redrawIntervalTime);
        timingIfPresent(out, "path=scan", scanTime);
        timingIfPresent(out, "path=ocr", ocrTime);
        timingIfPresent(out, "path=layout", layoutTime);
        line(out, "scrollSnapshotFallbacks=" + scrollSnapshotFallbacks.sum());
        long checked = placementChecks.sum();
        line(out, "screenFrames=" + screenFrames.sum() + " acceptedScrollHints=" + screenHints.sum());
        long batches = paragraphBatchTime.count.sum();
        line(out, "paragraphBatchReads=" + batches + " usable=" + usableBatches.sum()
                + " matchedNodes=" + paragraphBatchRows.sum() + " avgMs="
                + (batches == 0 ? "-" : decimal(paragraphBatchTime.total.sum() / batches)));
        StringBuilder batchSummary = new StringBuilder("batchVerifiedNodes=").append(verifiedBatchNodes.sum());
        for (BatchResult result : BatchResult.values())
            batchSummary.append(' ').append(result.name()).append('=').append(batchResults[result.ordinal()].sum());
        line(out, batchSummary.toString());
        line(out, "nodePlacementChecks=" + checked + " avgTopCorrectionPx="
                + (checked == 0 ? "-" : decimal(Math.round(1000.0 * placementDistance.sum() / checked)))
                + " maxTopCorrectionPx=" + (checked == 0 ? "-" : maxPlacementDistance.get()));
        for (Pipeline stage : PIPELINES) {
            Distribution timing = pipelineTimes[stage.ordinal()];
            long samples = timing.count.sum();
            if (samples > 0) line(out, timingSummary("pipeline=" + stage, timing, samples)
                    + " p95Ms=" + decimal(timing.percentile(95, samples)));
        }
        for (Engine engine : ENGINES) {
            int index = engine.ordinal() * OUTCOMES.length;
            Distribution timing = engineTimes[engine.ordinal()];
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
        line(out, "B/A: canvas execution and geometric clip bounds, not pixel inspection or compositor presentation. Application counts are per overlay draw or candidate, not unique strings.");
        line(out, "B coordinates: screen rectangles are left,top,right,bottom in px. originYPx + contentYPx = targetYPx. drawMinusTargetPx is internal, not source error. Unbound rows have no page axis.");
        line(out, "Q: recent preceding canvas draw vs independently refreshed, unclipped accessibility node. May include motion between timestamps; age and IPC latency are recorded. No prediction is used as truth.");
        line(out, "sameNodeBoundsPairs compares neighboring motion samples for one block within 50 ms when its node bounds matched. Draw movement includes corrections.");
        line(out, "J: estimated bursts from overlay redraws, not system frame timeline. Percentiles are bounded-histogram estimates.");
        line(out, "FAST_COORDINATE_MOVE counts rows updated through the geometry-only path, not failures.");
        line(out, "CROSS_PARAGRAPH_JUMP_BLOCKED counts rejected line-layout shifts, not observed jumps.");
        line(out, "glyphFallbacksAcrossUpdates counts missing source-glyph geometry, not target font substitutions.");
        line(out, "B textRect is measured after applying the final readable line boundary. Rectangles may still contain clip holes.");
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

    private static void timingIfPresent(Writer out, String label, Distribution timing) throws IOException {
        long count = timing.count.sum();
        if (count > 0) line(out, timingSummary(label, timing, count));
    }

    private static String timingSummary(String label, Distribution timing, long samples) {
        return label + " samples=" + samples + " avgMs=" + decimal(timing.total.sum() / samples)
                + " maxMs=" + decimal(timing.peak.get()) + " p50Ms=" + decimal(timing.percentile(50, samples))
                + " p90Ms=" + decimal(timing.percentile(90, samples)) + " p99Ms=" + decimal(timing.percentile(99, samples));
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
            case SCROLL -> "scrollPhase=" + PHASES[(int) a] + "|refreshRateHz=" + b + (c < 0 ? "" : "|compensationMs=" + c)
                    + "|predictedOffsetPx=" + decimal(d) + "|actualAnchorOffsetPx=" + decimal(e)
                    + "|errorPx=" + decimal(f) + "|staleGhostEvicted=" + g
                    + "|drawnYPx=" + signedDecimal(h) + "|anchorYPx=" + signedDecimal(i);
            case ORIGIN_PROBE -> "container=" + a + "|boundYPx=" + b + "|placedYPx=" + c
                    + "|nodeYPx=" + d + "|bindingStepPx=" + (d-b)
                    + "|proposedStepPx=" + (e == 0 ? "-" : Long.toString(d-c));
            case SCROLL_GEOMETRY -> "basis=screen|container=" + a + "|base=" + b + "|matches=" + c
                    + "|sampleAgeMs=" + d + "|beforeYPx=" + signedDecimal(e)
                    + "|observedYPx=" + signedDecimal(f) + "|appliedYPx=" + signedDecimal(g);
            case DRAW_BLOCK -> "frame=" + a + "|block=" + b + "|drawYPx=" + c
                    + "|deltaYPx=" + (d == Long.MIN_VALUE ? "-" : d) + "|maskRect=" + rect(e)
                    + "|textRect=" + rect(f) + "|truncated=" + ((g & 1) != 0) + "|relocated=" + ((g & 2) != 0)
                    + "|clipHasHoles=" + ((g & 4) != 0) + "|ocr=" + ((g & 8) != 0)
                    + "|compact=" + ((g & 16) != 0) + "|clipWidth=" + ((g & 32) != 0)
                    + "|clipHeight=" + ((g & 64) != 0) + "|clipByLayer=" + ((g & 128) != 0)
                    + "|clipByViewport=" + ((g & 256) != 0) + "|clipByWindow=" + ((g & 512) != 0)
                    + "|nodeTrackRecovery=" + ((g & 1024) != 0)
                    + (rows[index + 11] == 0 ? "" : "|overlayRect=" + rect(rows[index + 11])
                    + "|viewportRect=" + rect(rows[index + 12]) + "|container=" + rows[index + 13]
                    + "|containerClip=" + rect(rows[index + 14])
                    + (h == Long.MIN_VALUE ? "|axis=unbound" : "|originYPx=" + h + "|contentYPx=" + i
                    + "|targetYPx=" + (h + i) + "|drawMinusTargetPx=" + (c - h - i)));
            case DRAW_APPLY -> "frame=" + a + "|applied=" + b + "|failedToApply=" + c
                    + "|skipped=" + d + "|awaitingResult=" + e + "|truncated=" + f + "|relocated=" + g;
            case ALIGN -> "frame=" + a + "|block=" + b + "|deltaXPx=" + c + "|deltaYPx=" + d
                    + "|maskRect=" + rect(e) + "|originalNodeRect=" + rect(f)
                    + "|sampleAgeUs=" + g + "|nodeIpcUs=" + h + "|targetCoveredPermille=" + number(i);
            case JANK -> "burst=" + (a > 0 ? "START" : "END") + "|startMs=" + b + "|reportedAtMs=" + c
                    + "|slowOrMissedStreak=" + d + "|intervalUs=" + number(e) + "|drawUs=" + f;
            case OCR -> "firstPassBlocks=" + a + "|extraBlocks=" + b + "|retried=" + (c != 0)
                    + "|retryOk=" + (d != 0) + "|scalePermille=" + e;
            case RENDER_ISSUE -> "reason=" + RENDER_ISSUES[(int) a] + "|count=" + b;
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
