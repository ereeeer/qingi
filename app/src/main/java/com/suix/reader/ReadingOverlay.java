package com.suix.reader;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.LruCache;
import android.view.View;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

final class ReadingOverlay extends View {
    private static final DiagnosticsRecorder DIAG = DiagnosticsRecorder.INSTANCE;
    static final int LEFT = 0;
    static final int CENTER = 1;
    static final int RIGHT = 2;

    private final Paint mask = new Paint();
    private final int[] origin = new int[2];
    private List<Rect> otherWindows = java.util.Collections.emptyList();
    private long settleStarted;
    private final Rect insetMask = new Rect();
    private List<Rect> protectedAreas = java.util.Collections.emptyList();
    private List<Rect> surroundingText = java.util.Collections.emptyList();
    private boolean moving;
    private long lastPageDrawNanos;
    private final VisualTrail visualTrail = new VisualTrail();
    private int flowGroup;
    private java.util.Set<BlockKey> flowKeys = java.util.Collections.emptySet();
    private Rect calibrationArea;
    private long calibrationAt;
    private final List<Patch> patches = new ArrayList<>();
    private final List<Patch> onScreen = new ArrayList<>();
    private final List<Patch> candidates = new ArrayList<>();
    private final List<Patch> readingOrder = new ArrayList<>();
    private final Rect flowCorridor = new Rect();
    private final CoverGeometry.Claims coverage = new CoverGeometry.Claims();
    private final Runnable layoutReady, requestMeasuredAnchor;
    private final java.util.function.Consumer<TextRegion> requestPriorityAnchor;
    private final ExecutorService layoutWorker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean preparing = new AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicInteger layoutGeneration = new java.util.concurrent.atomic.AtomicInteger();
    private final AtomicReference<List<LayoutKey>> requested = new AtomicReference<>();
    private final AtomicBoolean redrawPending = new AtomicBoolean();
    private volatile boolean released;
    private final LruCache<PresentedKey, Fitted> presented = new LruCache<>(160);
    private boolean highRefresh;
    private long lastDrawStart;
    private long lastFrameSample;
    private long nextRefreshSample;
    private boolean wasAnimating;
    private int shortDrawStreak;
    private int displayHz;
    private int scanNodeCount = -1, scanFilteredCount = -1;
    private final LruCache<LayoutKey, Fitted> layouts = new LruCache<>(240);
    private final float density;
    private final Rect usableScreen = new Rect();
    private final Rect drawRect = new Rect(), canvasClip = new Rect(), wideTextBox = new Rect(), sourceMask = new Rect();
    private final LruCache<BlockKey, BlockState> drawStates = new LruCache<>(160);
    private long frameId, blockId, drawSampleNanos;
    private int waitingResults, rejectedResults, skippedResults, frameApplied, frameFailed, frameSkipped, frameClipped, frameCorrected;
    private long lastApplyEvent;

    private record BlockKey(int group, int node, boolean ocr, int x, int y, String source) {
        static BlockKey of(TextRegion region) {
            return new BlockKey(region.group, region.nodeId, region.fromImage,
                    region.fromImage || region.nodeId == 0 ? region.bounds.left : 0,
                    region.fromImage || region.nodeId == 0 ? region.bounds.top : 0, region.source);
        }
    }

    private static final class Sample {
        long frame, nanos, mask, text;
        int x, y, bottom, flags;
        boolean moving;
    }
    private static final class BlockState {
        final long id;
        final FinalPlacement.Evidence evidence = new FinalPlacement.Evidence();
        final ReadingColumn.Memory column = new ReadingColumn.Memory();
        long settleCycle, visualEaseAt;
        int visualEaseFrom, visualEaseTo;
        int settleY;
        int rhythmOffset, predecessorFromTop, rhythmicTextHeight;
        int bridgeTop;
        boolean bridgeReady, bridgeDropped;
        int pageSourceTop;
        long pageSourceAt;
        boolean pageReady;
        DirectPlacement.Source direct;
        PresentedKey paintedKey;
        Fitted paintedFit;
        int paintedVariant;
        long paintedAt;
        Sample last = new Sample(), previous = new Sample();
        final ScrollFollow.Glide glide = new ScrollFollow.Glide();
        boolean relocation;
        long eventAt, comparedFrame;
        BlockState(long id) { this.id = id; }
    }

    static boolean pairableDraw(long frameNanos, long readStarted, long readReturned, int hz) {
        long budget = Math.min(50_000_000L, Math.max(20_000_000L, hz > 0 ? 2_000_000_000L / hz : 34_000_000L));
        return frameNanos > 0 && readStarted >= frameNanos && readReturned >= readStarted
                && readReturned - frameNanos <= budget;
    }

    // The node is read off the UI thread. Pair with a draw BEFORE the IPC began, not with
    // the subsequently corrected placement. Time limits prevent comparing across a long gap.
    void observeOriginal(TextRegion region, Rect target, Rect clip, long readStarted, long readReturned) {
        BlockState state = stateFor(region);
        if (target != null && clip != null && target.left >= clip.left && target.right <= clip.right
                && readReturned >= readStarted && readReturned - readStarted <= 25_000_000L) {
            int edge = FinalPlacement.edge(target.top, target.bottom, clip.top, clip.bottom);
            state.evidence.observe(edge, target.left,
                    edge == FinalPlacement.BOTTOM ? target.bottom : target.top, readStarted);
            if (state.last.nanos != 0 && state.evidence.wouldBeFar(state.last.x, state.last.y, state.last.bottom,
                    android.os.SystemClock.elapsedRealtimeNanos())) postInvalidateOnAnimation();
        }
        if (state.last.nanos == 0) {
            if (moving) DIAG.alignmentMissing();
            return;
        }
        Sample prior = state.last.nanos <= readStarted ? state.last : state.previous;
        if (target == null || clip == null || target.top <= clip.top || target.bottom >= clip.bottom
                || target.left < clip.left || target.right > clip.right
                || !pairableDraw(prior.nanos, readStarted, readReturned, displayHz)) {
            DIAG.alignmentMissing();
            return;
        }
        if (state.comparedFrame == prior.frame) return;
        state.comparedFrame = prior.frame;
        DIAG.alignment(prior.frame, state.id, prior.x - target.left, prior.y - target.top, prior.mask,
                packed(target), (readReturned - prior.nanos) / 1_000L, (readReturned - readStarted) / 1_000L,
                (prior.flags & 4) != 0 ? -1 : coverPermille(prior.mask, target), prior.moving);
    }

    private BlockState stateFor(TextRegion region) {
        BlockKey key = BlockKey.of(region);
        BlockState state = drawStates.get(key);
        if (state == null) {
            state = new BlockState(++blockId);
            drawStates.put(key, state);
        }
        return state;
    }

    void noteDirect(TextRegion region, DirectPlacement.Source source) {
        BlockState state = stateFor(region);
        if (state.direct == null || source.at() >= state.direct.at()) state.direct = source;
    }

    void dropDirect(TextRegion region) { stateFor(region).direct = null; }

    void acceptVisual(TextRegion region, long capturedAt, int previousTop, boolean duringMotion, boolean extentChanged) {
        int edge = region.bounds.top >= region.clip.top ? FinalPlacement.TOP : FinalPlacement.BOTTOM;
        BlockState state = stateFor(region);
        if (state.direct != null && state.direct.at() <= capturedAt) state.direct = null;
        state.evidence.verified(edge, region.bounds.left,
                edge == FinalPlacement.TOP ? region.bounds.top : region.bounds.bottom, capturedAt);
        int delta = previousTop - region.bounds.top;
        state.visualEaseAt = !duringMotion && Math.abs(delta) >= 3 && Math.abs(delta) <= 36 ? capturedAt : 0;
        if (extentChanged) state.paintedKey = null;
        state.visualEaseFrom = previousTop;
        state.visualEaseTo = region.bounds.top;
    }

    void relocated(TextRegion region) {
        BlockState state = drawStates.get(BlockKey.of(region));
        if (state != null) state.relocation = true;
    }

    private static long packed(Rect rect) {
        return rect.isEmpty() ? 0 : DiagnosticsRecorder.packedRect(rect.left, rect.top, rect.right, rect.bottom);
    }

    private static int coverPermille(long mask, Rect target) {
        if (mask == 0 || target.isEmpty()) return 0;
        long width = Math.max(0, Math.min((short) (mask >>> 16), target.right) - Math.max((short) (mask >>> 48), target.left));
        long height = Math.max(0, Math.min((short) mask, target.bottom) - Math.max((short) (mask >>> 32), target.top));
        return (int) (width * height * 1000 / ((long) target.width() * target.height()));
    }

    ReadingOverlay(Context context, Runnable requestMeasuredAnchor, Runnable layoutReady,
                   java.util.function.Consumer<TextRegion> requestPriorityAnchor) {
        super(context);
        this.layoutReady = layoutReady;
        this.requestMeasuredAnchor = requestMeasuredAnchor;
        this.requestPriorityAnchor = requestPriorityAnchor;
        density = context.getResources().getDisplayMetrics().density;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    }

    Rect calibrationArea(long now) {
        return calibrationArea == null || !ScrollFollow.current(calibrationAt, now, 500)
                ? null : new Rect(calibrationArea);
    }

    void flowFrame(int group, List<TextRegion> eligible, long from, long to, float dy) {
        if (flowGroup != group) visualTrail.clear();
        flowGroup = group;
        java.util.Set<BlockKey> keys = new java.util.HashSet<>();
        for (TextRegion row : eligible) keys.add(BlockKey.of(row));
        flowKeys = keys;
        visualTrail.add(from, to, dy);
        postInvalidateOnAnimation();
    }

    boolean hasFreshFlow(int group, long now) { return group == flowGroup && visualTrail.fresh(now); }

    void clearFlow() { visualTrail.clear(); flowGroup = 0; flowKeys = java.util.Collections.emptySet(); }

    void renewSamePlacement(TextRegion row, long at) {
        long now = android.os.SystemClock.elapsedRealtimeNanos();
        if (!ScrollFollow.current(at, now, DirectPlacement.LIVE_MS)) return;
        BlockKey key = BlockKey.of(row);
        for (Patch patch : patches) {
            if (!key.equals(BlockKey.of(patch.baseRegion))
                    || !row.bounds.equals(patch.baseRegion.bounds)
                    || !java.util.Objects.equals(row.clip, patch.baseRegion.clip)
                    || !ScrollFollow.renewAt(patch.trustedAt, at)) continue;
            boolean wasStale = !ScrollFollow.current(patch.trustedAt, now, ScrollFollow.MAX_AGE_MS);
            patch.trustedAt = at;
            if (wasStale) {
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.STATIONARY_ANCHOR_RENEWED, 1);
                postInvalidateOnAnimation();
            }
        }
    }

    record Follow(TextRegion region, long trustedAt) {}

    // Geometry-only movement: reuse the existing glyph layout, compare state and cache.
    // New, changed or lost blocks are reconciled by the normal scan, not invented here.
    boolean movePrepared(List<Follow> rows, List<Rect> controls, List<Rect> surrounding, List<Rect> windows) {
        if (released || patches.isEmpty() || rows.isEmpty()) return false;
        java.util.Map<BlockKey, Follow> known = new java.util.HashMap<>();
        long nanos = android.os.SystemClock.elapsedRealtimeNanos();
        for (Follow row : rows) if (ScrollFollow.current(row.trustedAt(), nanos, ScrollFollow.MAX_AGE_MS))
            known.put(BlockKey.of(row.region()), row);
        if (known.isEmpty()) return false;
        int moved = 0;
        for (Patch patch : patches) {
            TextRegion old = patch.baseRegion;
            Follow target = known.get(BlockKey.of(old));
            if (target == null || patch.trustedAt != Long.MAX_VALUE && target.trustedAt() < patch.trustedAt) continue;
            TextRegion next = target.region();
            if (old.bounds.width() != next.bounds.width() || old.bounds.height() != next.bounds.height()
                    || Math.abs(old.bounds.left - next.bounds.left) > 6 || !sameClipX(old.clip, next.clip)
                    || old.alignment != next.alignment || old.fontStyle != next.fontStyle
                    || !java.util.Objects.equals(old.lines, next.lines)) continue;
            patch.baseRegion = next;
            patch.baseBackground = shader(next);
            patch.trustedAt = target.trustedAt();
            moved++;
        }
        if (moved == 0) return false;
        this.protectedAreas = controls;
        this.surroundingText = surrounding;
        this.otherWindows = windows;
        this.moving = true;
        this.settleStarted = 0;
        // Top-to-bottom order of a translated group is unchanged by a pure move.
        // Absolute per-block validation and all clipping still happen at draw time.
        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FAST_COORDINATE_MOVE, moved);
        invalidate();
        return true;
    }

    private static boolean sameClipX(Rect a, Rect b) {
        return a == null ? b == null : b != null && a.left == b.left && a.right == b.right;
    }

    private record ColumnPlan(ReadingColumn.Span lane, int rightMaskExtension) {}

    private ColumnPlan chooseColumn(TextRegion region, BlockState state, long nanos, List<TextRegion> allRegions) {
        Rect box = region.bounds;
        int margin = Math.max(1, Math.round(6 * density));
        int left = region.clip == null ? usableScreen.left : Math.max(usableScreen.left, region.clip.left);
        int right = region.clip == null ? usableScreen.right : Math.min(usableScreen.right, region.clip.right);
        ReadingColumn.Span source = new ReadingColumn.Span(box.left, box.right);
        ReadingColumn.Span safe = new ReadingColumn.Span(Math.min(box.left, left + margin),
                Math.max(box.right, right - margin));
        safe = new ReadingColumn.Span(Math.max(left, safe.left()), Math.min(right, safe.right()));
        for (Rect area : surroundingText) if (area.bottom > box.top && area.top < box.bottom)
            safe = ReadingColumn.constrainForNeighbor(source, safe, area.left, area.right, margin);
        for (Rect area : protectedAreas) if (area.bottom > box.top && area.top < box.bottom)
            safe = ReadingColumn.constrainForNeighbor(source, safe, area.left, area.right, margin);
        for (Rect area : otherWindows) if (area.bottom > box.top && area.top < box.bottom)
            safe = ReadingColumn.constrainForNeighbor(source, safe, area.left, area.right, margin);
        // The app's text column, not the number of lines in the translation, sets the measure.
        // A narrow Android node can use a wider column only when two same-column paragraphs agree.
        int supportedRight = box.right;
        if (!region.fromImage && region.alignment == LEFT) {
            OriginalColumn evidence = new OriginalColumn();
            int slop = Math.max(3, Math.round(10 * density));
            for (TextRegion peer : allRegions) {
                if (peer == region || peer.nodeId == region.nodeId || peer.fromImage || peer.group != region.group
                        || peer.alignment != LEFT || peer.source.length() < 40 || !sameClipX(peer.clip, region.clip)
                        || !Rect.intersects(peer.bounds, usableScreen)) continue;
                evidence.peer(box.left, peer.bounds.left, peer.bounds.right, slop);
            }
            int cap = Math.max(Math.round(64 * density), Math.min(Math.round(200 * density), box.width() / 2));
            supportedRight = evidence.supportedRight(box.right, safe.right(), cap);
        }
        ReadingColumn.Span effective = new ReadingColumn.Span(source.left(), supportedRight);
        ReadingColumn.Span wanted = ReadingColumn.wider(effective, safe, region.alignment, 0);
        ReadingColumn.Span shown = state.column.choose(source, wanted, safe, moving, nanos);
        if (state.column.retained) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.HORIZONTAL_COLUMN_HELD, 1);
        if (shown.width() > box.width()) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.WIDER_COLUMN, 1);
        boolean maskAllowed = OriginalColumn.mayExtendMask(region.fromImage, region.source.length(),
                region.lines == null ? 0 : region.lines.count(), box.height(), region.lineHeight);
        int extension = maskAllowed ? Math.max(0, Math.min(supportedRight, shown.right()) - box.right) : 0;
        return new ColumnPlan(shown, extension);
    }

    void scanStats(int nodes, int interactive) {
        scanNodeCount = nodes;
        scanFilteredCount = interactive;
    }

    void update(List<TextRegion> regions, Rect viewport, String from, String to,
                boolean online, int fontScale, boolean compare, List<Rect> protectedAreas,
                List<Rect> surroundingText, List<Rect> blockingWindows,
                boolean moving, java.util.function.ToLongFunction<TextRegion> positionTime) {
        long started = System.nanoTime();
        this.protectedAreas = protectedAreas;
        this.surroundingText = surroundingText;
        this.otherWindows = blockingWindows;
        if (this.moving && !moving) settleStarted = android.os.SystemClock.elapsedRealtimeNanos();
        else if (moving) settleStarted = 0;
        this.moving = moving;
        usableScreen.set(viewport);
        patches.clear();
        List<LayoutKey> missing = new ArrayList<>();
        int rejected = 0, pendingLayout = 0, unavailablePosition = 0;
        waitingResults = rejectedResults = skippedResults = 0;
        TranslationEngine engine = TranslationEngine.INSTANCE;
        long nanos = android.os.SystemClock.elapsedRealtimeNanos();
        for (TextRegion region : regions) {
            String translated = engine.get(from, to, online, region.source);
            if (translated == null) {
                waitingResults++;
                continue;
            }
            String text = ParagraphRhythm.normalizeBlankLines(translated.trim());
            if (text.isEmpty() || text.equalsIgnoreCase(region.source.trim())) {
                skippedResults++;
                continue;
            }
            BlockState blockState = stateFor(region);
            ColumnPlan plan = chooseColumn(region, blockState, nanos, regions);
            ReadingColumn.Span column = plan.lane();
            if (column.width() < 9 * density) {
                if (column.width() == 0 && region.bounds.width() >= 9 * density) unavailablePosition++;
                else rejected++;
                rejectedResults++;
                continue;
            }
            LayoutKey key = new LayoutKey(text, region.source, compare, column.width(), region.bounds.height(),
                    region.alignment, region.fontStyle, fontScale, to, region.lines,
                    Math.max(0, Math.round(region.lineHeight / 4f) * 4));
            Fitted fitted = layouts.get(key);
            PresentedKey sameParagraph = region.fromImage || region.nodeId == 0 ? null
                    : new PresentedKey(region.group, region.nodeId, region.source, text, to, compare, fontScale, column.width(), region.alignment, region.fontStyle);
            if (fitted == null) {
                missing.add(key);
                if (sameParagraph != null) fitted = presented.get(sameParagraph);
            } else if (sameParagraph != null) {
                presented.put(sameParagraph, fitted);
            }
            long trustedAt = positionTime.applyAsLong(region);
            if (fitted == null || trustedAt == 0) {
                rejectedResults++;
                if (fitted == null) pendingLayout++;
                else unavailablePosition++;
            } else {
                patches.add(new Patch(region, fitted, shader(region), blockState, trustedAt, column, plan.rightMaskExtension(), sameParagraph));
            }
        }
        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.WIDTH, rejected);
        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.LAYOUT_PENDING, pendingLayout);
        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.POSITION_UNCERTAIN, unavailablePosition);
        patches.sort((left, right) -> TextRegion.COVER_ORDER.compare(left.region, right.region));
        int dropped = 0;
        if (!missing.isEmpty()) {
            List<LayoutKey> superseded = requested.getAndSet(missing);
            if (superseded != null && !superseded.equals(missing)) dropped = 1;
            requestPreparation();
        } else if (requested.getAndSet(null) != null) {
            dropped = 1;
        }
        int glyphFallback = 0, backgroundFallback = 0;
        for (Patch patch : patches) {
            if (patch.region.glyphFallback) glyphFallback++;
            if (patch.region.complexBackgroundFallback) backgroundFallback++;
        }
        long elapsed = DiagnosticsRecorder.microsSince(started);
        DIAG.pipeline(DiagnosticsRecorder.Pipeline.OVERLAY_COMMIT, elapsed, -1, -1, -1, elapsed, dropped);
        DIAG.overlay(scanNodeCount, scanFilteredCount, patches.size(), glyphFallback, backgroundFallback, 0,
                0, rejected);
        invalidate();
    }

    private synchronized void requestPreparation() {
        if (released || !preparing.compareAndSet(false, true)) return;
        layoutWorker.execute(() -> {
            try {
                List<LayoutKey> queue;
                while (!released && (queue = requested.getAndSet(null)) != null) {
                    long started = System.nanoTime();
                    int ready = 0;
                    boolean stale = false;
                    int generation = layoutGeneration.get();
                    for (LayoutKey key : queue) {
                        if (layoutStopped(generation)) {
                            stale = true;
                            break;
                        }
                        if (layouts.get(key) == null) {
                            Fitted layout;
                            android.os.Trace.beginSection("Qingi/LAYOUT_READ");
                            try { layout = prepareLayout(key); }
                            finally { android.os.Trace.endSection(); }
                            if (layoutStopped(generation)) {
                                stale = true;
                                break;
                            }
                            layouts.put(key, layout);
                            if (++ready % 4 == 0) notifyLayoutReady();
                        }
                    }
                    if (ready > 0 || stale) {
                        long elapsed = DiagnosticsRecorder.microsSince(started);
                        DIAG.pipeline(DiagnosticsRecorder.Pipeline.LAYOUT_PREPARE, elapsed,
                                -1, -1, -1, elapsed, stale ? 1 : 0);
                    }
                    if (ready > 0) notifyLayoutReady();
                }
            } finally {
                preparing.set(false);
                if (!released && requested.get() != null) requestPreparation();
            }
        });
    }

    private void notifyLayoutReady() {
        if (!redrawPending.compareAndSet(false, true)) return;
        post(() -> {
            redrawPending.set(false);
            if (!released) layoutReady.run();
        });
    }

    synchronized void release() {
        released = true;
        if (requested.getAndSet(null) != null) DIAG.dropped(DiagnosticsRecorder.Pipeline.STALE_LAYOUT);
        layoutWorker.shutdownNow();
    }

    private boolean layoutStopped(int generation) {
        return released || generation != layoutGeneration.get();
    }

    void clear() {
        layoutGeneration.incrementAndGet();
        clearFlow();
        calibrationArea = null;
        presented.evictAll();
        drawStates.evictAll();
        settleStarted = 0;
        waitingResults = rejectedResults = skippedResults = 0;
        wasAnimating = false;
        shortDrawStreak = 0;
        if (requested.getAndSet(null) != null) DIAG.dropped(DiagnosticsRecorder.Pipeline.STALE_LAYOUT);
        if (patches.isEmpty()) return;
        patches.clear();
        requestRefresh(false);
        invalidate();
    }

    private Fitted prepareLayout(LayoutKey key) {
        int padding = Math.max(1, Math.round(density));
        int width = Math.max(1, key.width - padding * 2);
        float size = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                SettingsStore.bodyTextSp(key.fontScale), getResources().getDisplayMetrics());
        String brief = key.compare ? TranslationExcerpt.from(key.text) : "";
        StaticLayout original = !key.compare ? null
                : layout(key, key.original, width, size * 0.77f, Color.GRAY, Typeface.NORMAL, Locale.getDefault());
        Locale locale = "zh".equals(key.target) ? Locale.SIMPLIFIED_CHINESE : Locale.forLanguageTag(key.target);
        StaticLayout translation = layout(key, key.text, width, size, Color.BLACK, key.style, locale);
        if (!key.compare && translation.getLineCount() >= 2) {
            int glyphSpace = key.lines == null ? key.height : key.height - key.lines.topInset() - key.lines.bottomInset();
            int originalPitch = key.lines != null && key.lines.count() > 1
                    ? glyphSpace / key.lines.count() : key.sourcePitch;
            int extra = ReadingFrame.extraLineSpacing(originalPitch, translation.getLineTop(1),
                    glyphSpace - translation.getHeight(), translation.getLineCount());
            if (extra > 0) translation = layout(key, key.text, width, size, Color.BLACK, key.style, locale, extra);
        }
        StaticLayout shortTranslation = brief.isEmpty() ? null
                : layout(key, brief, width, size * 0.68f, Color.GRAY, Typeface.NORMAL, locale);
        int gap = original == null && shortTranslation == null ? 0 : Math.max(1, Math.round(density));
        // Prepare alternatives off the draw thread, so a tight paragraph can pick one
        // without measuring or wrapping text during a fast scroll.
        StaticLayout small = null, tiny = null, excerpt = null;
        if (!key.compare && (translation.getHeight() > key.height || translation.getLineCount() > 1 && key.height < size * 5)) {
            float compactSize = ReadingFrame.compactTextSize(size, density, key.fontScale, false);
            small = layout(key, key.text, width, compactSize, Color.BLACK, key.style, locale);
            float tightSize = ReadingFrame.compactTextSize(size, density, key.fontScale, true);
            if (tightSize + 0.5f < compactSize && (width < 12 * size || small.getHeight() > key.height))
                tiny = layout(key, key.text, width, tightSize, Color.BLACK, key.style, locale);
            String oneLine = TranslationExcerpt.from(key.text);
            if (oneLine.isEmpty()) oneLine = key.text;
            else if (!oneLine.equals(key.text.trim()) && !oneLine.endsWith("…")) oneLine += "…";
            excerpt = layout(key, oneLine, width, compactSize, Color.BLACK, key.style, locale, 0, true);
        }
        return new Fitted(translation, original, shortTranslation, small, tiny, excerpt, padding, gap,
                firstInk(translation), firstInk(small), firstInk(tiny), firstInk(excerpt),
                lastInk(translation), lastInk(small), lastInk(tiny), lastInk(excerpt));
    }

    private static int firstInk(StaticLayout layout) {
        if (layout == null || layout.getLineCount() == 0) return 0;
        String text = layout.getText().toString();
        int start = layout.getLineStart(0), end = layout.getLineEnd(0);
        while (start < end && Character.isWhitespace(text.charAt(start))) start++;
        while (start < end && Character.isWhitespace(text.charAt(end - 1))) end--;
        if (start >= end) return 0;
        Rect ink = new Rect();
        layout.getPaint().getTextBounds(text, start, end, ink);
        return Math.max(0, layout.getLineBaseline(0) + ink.top);
    }

    private static int lastInk(StaticLayout layout) {
        if (layout == null || layout.getLineCount() == 0) return 0;
        String text = layout.getText().toString();
        int row = layout.getLineCount() - 1;
        int start = layout.getLineStart(row), end = layout.getLineEnd(row);
        while (start < end && Character.isWhitespace(text.charAt(start))) start++;
        while (start < end && Character.isWhitespace(text.charAt(end - 1))) end--;
        if (start >= end) return layout.getHeight();
        Rect ink = new Rect();
        layout.getPaint().getTextBounds(text, start, end, ink);
        return Math.min(layout.getHeight(), Math.max(0, layout.getLineBaseline(row) + ink.bottom));
    }

    private StaticLayout layout(LayoutKey key, String text, int width, float size, int color, int style, Locale locale) {
        return layout(key, text, width, size, color, style, locale, 0);
    }

    private StaticLayout layout(LayoutKey key, String text, int width, float size, int color, int style,
                                Locale locale, int extraSpacing) {
        return layout(key, text, width, size, color, style, locale, extraSpacing, false);
    }

    private StaticLayout layout(LayoutKey key, String text, int width, float size, int color, int style,
                                Locale locale, int extraSpacing, boolean singleLine) {
        TextPaint ink = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        ink.setColor(color);
        ink.setTextSize(size);
        ink.setTypeface(Typeface.create("sans-serif", style));
        ink.setTextLocale(locale);
        Layout.Alignment alignment = switch (key.alignment) {
            case CENTER -> Layout.Alignment.ALIGN_CENTER;
            case RIGHT -> Layout.Alignment.ALIGN_OPPOSITE;
            default -> Layout.Alignment.ALIGN_NORMAL;
        };
        StaticLayout.Builder builder = StaticLayout.Builder.obtain(text, 0, text.length(), ink, width)
                .setAlignment(alignment).setIncludePad(false).setLineSpacing(extraSpacing, 1f);
        if (singleLine) builder.setMaxLines(1).setEllipsize(android.text.TextUtils.TruncateAt.END);
        return builder.build();
    }

    private Shader shader(TextRegion region) {
        if (region.background == region.backgroundEnd) return null;
        Rect box = region.bounds;
        return new LinearGradient(box.left, box.top,
                region.horizontalGradient ? box.right : box.left,
                region.horizontalGradient ? box.top : box.bottom,
                region.background | 0xff000000, region.backgroundEnd | 0xff000000, Shader.TileMode.CLAMP);
    }

    @Override protected void onDraw(Canvas canvas) {
        long drawStarted = System.nanoTime();
        drawSampleNanos = android.os.SystemClock.elapsedRealtimeNanos();
        frameId++;
        frameApplied = frameClipped = frameCorrected = 0;
        frameFailed = rejectedResults;
        frameSkipped = skippedResults;
        super.onDraw(canvas);
        if (patches.isEmpty()) {
            requestRefresh(false);
            recordDraw(drawStarted, moving, 0, 0);
            return;
        }
        getLocationOnScreen(origin);
        int checkpoint = canvas.save();
        canvas.translate(-origin[0], -origin[1]);
        canvas.clipRect(usableScreen);
        android.view.WindowInsets insets = getRootWindowInsets();
        if (insets != null) {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars()
                        | android.view.WindowInsets.Type.displayCutout());
                top = bars.top;
                bottom = bars.bottom;
            }
            canvas.clipRect(origin[0], origin[1] + top, origin[0] + getWidth(), origin[1] + getHeight() - bottom);
        }
        onScreen.clear();
        candidates.clear();
        for (Rect area : protectedAreas) canvas.clipOutRect(area);
        for (Rect area : otherWindows) canvas.clipOutRect(area);
        coverage.reset(patches.size());
        boolean settling = false, needEvidence = false, gliding = false;
        publishPageStep(moving);
        for (Patch patch : patches) {
            patch.region = patch.baseRegion;
            patch.background = patch.baseBackground;
            patch.finalAt = patch.trustedAt;
            patch.exactAt = 0;
            TextRegion region = patch.region;
            if (!region.fromImage) {
                DirectPlacement.Source direct = patch.state.direct;
                long trustedAt = patch.trustedAt;
                if (direct != null && region.clip != null) {
                    long placedAt = trustedAt == Long.MAX_VALUE ? 0 : trustedAt;
                    int dy = direct.correction(region.bounds.left, region.bounds.top, region.bounds.right,
                            region.bounds.bottom, placedAt, drawSampleNanos);
                    if (dy != DirectPlacement.NO_SHIFT) {
                        drawRect.set(region.bounds);
                        drawRect.offset(0, dy);
                        if (Rect.intersects(drawRect, region.clip) && Rect.intersects(drawRect, usableScreen)) {
                            if (dy != 0) {
                                patch.region = region.atPosition(drawRect, region.clip);
                                patch.background = shader(patch.region);
                                region = patch.region;
                                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.DIRECT_DRAW_FOLLOW, 1);
                            }
                            trustedAt = direct.at();
                            patch.exactAt = direct.at();
                            patch.state.evidence.verified(direct.edge(), direct.left(),
                                    direct.edge() == FinalPlacement.BOTTOM ? direct.bottom() : direct.top(), direct.at());
                        }
                    }
                }
                patch.finalAt = trustedAt;
                if (moving && !ScrollFollow.current(trustedAt, drawSampleNanos, ScrollFollow.MAX_AGE_MS)) {
                    requestPriorityAnchor.accept(region);
                    // A late anchor used to erase the translation and flash the original.
                    // Keep the last aligned block until the hold expires.
                    if (!ScrollFollow.current(trustedAt, drawSampleNanos, ScrollFollow.DISPLAY_HOLD_MS)) {
                        // Do not drop the translation. The page step still moves it.
                        needEvidence = true;
                        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.STALE_GEOMETRY_DISCARDED, 1);
                    }
                }
                int flowShift = 0;
                if (moving && region.group != 0 && region.group == flowGroup && region.clip != null
                        && flowKeys.contains(BlockKey.of(region))) {
                    int shift = visualTrail.displacement(trustedAt, drawSampleNanos);
                    if (shift != 0) {
                        drawRect.set(region.bounds);
                        drawRect.offset(0, shift);
                        if (Rect.intersects(drawRect, region.clip) && Rect.intersects(drawRect, usableScreen)
                                && patch.state.evidence.agreesInFrame(drawRect.left, drawRect.top,
                                        drawRect.bottom, drawSampleNanos, visualTrail)) flowShift = shift;
                    }
                }
                int gate = flowShift != 0 ? FinalPlacement.SHOW : patch.state.evidence.check(
                        region.bounds.left, region.bounds.top, region.bounds.bottom, drawSampleNanos);
                if (flowShift != 0) {
                    drawRect.set(region.bounds);
                    drawRect.offset(0, flowShift);
                    patch.region = region.atPosition(drawRect, region.clip);
                    patch.background = shader(patch.region);
                    region = patch.region;
                    DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_DRAW_FOLLOW, 1);
                }
                boolean changed = patch.state.evidence.reasonChanged(gate);
                if (gate != FinalPlacement.SHOW) {
                    if (moving) requestPriorityAnchor.accept(region);
                    DiagnosticsRecorder.RenderIssue issue = gate == FinalPlacement.FAR
                            ? DiagnosticsRecorder.RenderIssue.FINAL_GATE_FAR : DiagnosticsRecorder.RenderIssue.FINAL_GATE_WAITING;
                    if (changed) DIAG.renderIssueSample(issue, 1);
                    else DIAG.renderIssue(issue, 1);
                    needEvidence = true;
                    // Keep the block. Hiding it here uncovers the English.
                }
                if (changed) DIAG.renderIssueSample(DiagnosticsRecorder.RenderIssue.FINAL_GATE_RECOVERED, 1);
                if (!moving && ScrollFollow.current(settleStarted, drawSampleNanos, FinalPlacement.SETTLE_MS)
                        && patch.state.last.nanos != 0) {
                    if (patch.state.settleCycle != settleStarted) {
                        patch.state.settleCycle = settleStarted;
                        patch.state.settleY = patch.state.last.y;
                    }
                    int dy = FinalPlacement.correction(patch.state.settleY, region.bounds.top, settleStarted, drawSampleNanos);
                    if (settleSafe(region, dy) && !patch.state.evidence.wouldBeFar(region.bounds.left,
                            region.bounds.top + dy, region.bounds.bottom + dy, drawSampleNanos)) {
                        drawRect.set(region.bounds);
                        drawRect.offset(0, dy);
                        patch.region = region.atPosition(drawRect, region.clip);
                        patch.background = shader(patch.region);
                        region = patch.region;
                        settling = true;
                        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.SETTLE_FRAME, 1);
                    }
                }
            }
            if (!moving && patch.state.visualEaseAt != 0 && patch.baseRegion.bounds.top == patch.state.visualEaseTo) {
                int dy = FinalPlacement.correction(patch.state.visualEaseFrom, patch.state.visualEaseTo,
                        patch.state.visualEaseAt, drawSampleNanos);
                TextRegion target = patch.baseRegion;
                if (settleSafe(target, dy)) {
                    drawRect.set(target.bounds);
                    drawRect.offset(0, dy);
                    patch.region = target.atPosition(drawRect, target.clip);
                    patch.background = shader(patch.region);
                    region = patch.region;
                    settling = true;
                }
            }
            if (moving && !region.fromImage) {
                long measuredAt = patch.finalAt > 0 && patch.finalAt != Long.MAX_VALUE
                        ? patch.finalAt : drawSampleNanos;
                int measuredTop = region.bounds.top;
                int shown = patch.state.glide.place(measuredTop, measuredAt, drawSampleNanos, true);
                int glideDy = shown - measuredTop;
                // Keep drawing while the page moves. Hiding the block here is
                // what left whole screens in English. The page step keeps the
                // drawn position with the source, so a far reading is ignored
                // instead of being a reason to drop the translation.
                if (glideDy != 0) {
                    drawRect.set(region.bounds);
                    drawRect.offset(0, glideDy);
                    if (region.clip == null || Rect.intersects(drawRect, region.clip)) {
                        patch.region = region.atPosition(drawRect, region.clip);
                        patch.background = shader(patch.region);
                        region = patch.region;
                    }
                }
                if (patch.state.glide.animating(drawSampleNanos)) gliding = true;
            } else patch.state.glide.place(region.bounds.top, drawSampleNanos, drawSampleNanos, false);
            patch.visibleSource.set(region.bounds);
            if (region.clip != null && !patch.visibleSource.intersect(region.clip)
                    || !patch.visibleSource.intersect(usableScreen) || canvas.quickReject(
                    patch.visibleSource.left, patch.visibleSource.top, patch.visibleSource.right,
                    patch.visibleSource.bottom, Canvas.EdgeType.AA)) {
                frameSkipped++;
                continue;
            }
            candidates.add(patch);
        }
        pinBridges(candidates);
        for (Patch patch : candidates) {
            if (moving && conflictsWithVerifiedNeighbor(patch)) {
                requestPriorityAnchor.accept(patch.region);
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.NEIGHBOR_POSITION_CONFLICT, 1);
                needEvidence = true;
                frameFailed++;
                continue;
            }
            Rect shown = patch.visibleSource;
            if (!coverage.claim(shown.left, shown.top, shown.right, shown.bottom)) {
                frameSkipped++;
                continue;
            }
            onScreen.add(patch);
        }
        for (Patch patch : onScreen) planTranslation(patch);
        applyOneLineRhythm();
        anchorTranslatedEnd();
        for (int i = 0; i < onScreen.size(); i++) {
            Patch patch = onScreen.get(i);
            patch.complexClip = false;
            if (hasPaintableText(canvas, patch, i) && hasCoverableSource(canvas, patch)) {
                drawMask(canvas, patch);
            } else {
                // No standalone mask: preserve the original when no line can be read.
                patch.plan.active = false;
                patch.mask = 0;
                patch.state.last.nanos = patch.state.previous.nanos = 0;
                frameFailed++;
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.BLANK_MASK_AVOIDED, 1);
            }
        }
        for (int i = 0; i < onScreen.size(); i++) {
            Patch patch = onScreen.get(i);
            if (patch.plan.active && patch.mask != 0) drawTranslation(canvas, patch, i);
            else if (patch.plan.active) {
                frameFailed++;
                patch.state.last.nanos = patch.state.previous.nanos = 0;
            }
        }
        canvas.restoreToCount(checkpoint);
        requestRefresh(moving);
        recordDraw(drawStarted, moving, frameApplied, protectedAreas.size());
        if (moving && frameApplied > 0 || needEvidence) requestMeasuredAnchor.run();
        // Every frame while the page is moving, so a block that has not been
        // sampled again still gets the same slide as the ones that have.
        if (settling || gliding || moving) postInvalidateOnAnimation();
    }

    private boolean settleSafe(TextRegion region, int dy) {
        if (dy == 0 || region.clip == null || !ScrollFollow.projectionStable(dy, region.cover.top,
                region.cover.bottom, region.clip.top, region.clip.bottom)) return false;
        insetMask.set(region.cover);
        insetMask.offset(0, dy);
        if (!usableScreen.contains(insetMask)) return false;
        for (Rect cut : protectedAreas) if (Rect.intersects(cut, insetMask)) return false;
        for (Rect cut : otherWindows) if (Rect.intersects(cut, insetMask)) return false;
        return true;
    }

    private void recordDraw(long started, boolean animating, int painted, int clips) {
        boolean emitApply = animating || frameApplied > 0 || frameFailed + frameSkipped + waitingResults > 0
                && started - lastApplyEvent > 100_000_000L;
        DIAG.drawnFrame(frameId, frameApplied, frameFailed, frameSkipped, waitingResults, frameClipped,
                frameCorrected, emitApply);
        if (emitApply) lastApplyEvent = started;
        long drawUs = DiagnosticsRecorder.microsSince(started);
        long interval = (started - lastDrawStart) / 1_000L;
        boolean continuous = wasAnimating && animating && interval > 0;
        wasAnimating = animating;
        lastDrawStart = started;
        if (started >= nextRefreshSample) {
            android.view.Display display = getDisplay();
            displayHz = display == null ? 0 : Math.round(display.getRefreshRate());
            nextRefreshSample = started + 1_000_000_000L;
        }
        shortDrawStreak = continuous && displayHz > 0 && interval < 500_000L / displayHz
                ? Math.min(3, shortDrawStreak + 1) : 0;
        long intervalUs = continuous ? interval : DiagnosticsRecorder.UNKNOWN;
        boolean queuedLayout = preparing.get() && requested.get() != null;
        boolean noteworthy = drawUs > 4_000 || DiagnosticsRecorder.missedInterval(displayHz, intervalUs)
                || queuedLayout || shortDrawStreak == 3;
        // Sample details more often when an anomaly occurs. Counters include every draw.
        boolean emit = lastFrameSample == 0 || started - lastFrameSample >= (noteworthy ? 80_000_000L : 250_000_000L);
        DIAG.frame(displayHz, intervalUs, drawUs, painted, clips, queuedLayout, shortDrawStreak == 3, emit);
        if (emit) lastFrameSample = started;
    }

    int diagnosticRefreshHz() { return displayHz; }
    boolean hasTranslations() { return !patches.isEmpty(); }

    /**
     * Choose one page displacement before any block is placed. Agreeing blocks
     * set it, even if the step is large. If no block has a new reading, keep
     * the last page speed for a short coast. A disagreement does not freeze
     * the page and does not adopt one bad coordinate.
     */
    private void publishPageStep(boolean moving) {
        long now = drawSampleNanos;
        float frameMs = 8f;
        if (lastPageDrawNanos > 0 && now > lastPageDrawNanos) {
            frameMs = (now - lastPageDrawNanos) / 1_000_000f;
            if (frameMs < 1f) frameMs = 1f;
            else if (frameMs > 32f) frameMs = 32f;
        }
        lastPageDrawNanos = now;
        if (!moving) {
            ScrollFollow.Glide.publishPageStep(0, false, now);
            return;
        }
        int[] deltas = new int[patches.size()];
        int count = 0;
        boolean anyNew = false;
        for (Patch patch : patches) {
            if (patch.baseRegion.fromImage) continue;
            int measured = patch.baseRegion.bounds.top;
            long at = patch.trustedAt == Long.MAX_VALUE ? 0 : patch.trustedAt;
            if (!patch.state.pageReady) {
                patch.state.pageSourceTop = measured;
                patch.state.pageSourceAt = at;
                patch.state.pageReady = true;
                continue;
            }
            deltas[count++] = measured - patch.state.pageSourceTop;
            if (at > patch.state.pageSourceAt) anyNew = true;
        }
        int consensus = ScrollFollow.consensusDelta(deltas, count);
        int step;
        boolean known;
        if (consensus != ScrollFollow.NO_PAGE_STEP && (anyNew || consensus != 0)) {
            step = consensus;
            known = true;
        } else if (!anyNew) {
            step = ScrollFollow.Glide.coastStep(now, frameMs);
            known = step != 0 || ScrollFollow.Glide.coastFresh(now);
        } else {
            step = ScrollFollow.Glide.coastStep(now, frameMs);
            known = step != 0;
        }
        ScrollFollow.Glide.publishPageStep(step, known, now);
        if (known && anyNew) ScrollFollow.Glide.rememberPageSpeed(step, frameMs, now);
        for (Patch patch : patches) {
            if (patch.baseRegion.fromImage || !patch.state.pageReady) continue;
            int measured = patch.baseRegion.bounds.top;
            int predicted = patch.state.pageSourceTop + step;
            if (Math.abs((long) measured - predicted) <= 48) patch.state.pageSourceTop = measured;
            else patch.state.pageSourceTop = predicted;
            long at = patch.trustedAt == Long.MAX_VALUE ? 0 : patch.trustedAt;
            if (at > patch.state.pageSourceAt) patch.state.pageSourceAt = at;
        }
    }

    /** Pin the paragraph above and the one below, then keep the span between them. */
    private void pinBridges(List<Patch> blocks) {
        if (!moving || blocks.size() < 2) {
            for (Patch patch : blocks) rememberBridge(patch);
            return;
        }
        int slop = Math.max(12, Math.round(24 * density));
        boolean[] used = new boolean[blocks.size()];
        for (int i = 0; i < blocks.size(); i++) {
            if (used[i] || blocks.get(i).region.fromImage) continue;
            int[] run = new int[blocks.size()];
            int count = 0;
            run[count++] = i;
            used[i] = true;
            boolean grew = true;
            while (grew) {
                grew = false;
                for (int j = 0; j < blocks.size(); j++) {
                    if (used[j] || blocks.get(j).region.fromImage) continue;
                    int near = run[count - 1];
                    if (!bridgeNeighbors(blocks.get(near), blocks.get(j), slop)
                            && !bridgeNeighbors(blocks.get(j), blocks.get(near), slop)) continue;
                    run[count++] = j;
                    used[j] = true;
                    grew = true;
                }
            }
            if (count < 2) continue;
            for (int a = 1; a < count; a++) {
                int key = run[a];
                int b = a;
                while (b > 0 && blocks.get(run[b - 1]).region.bounds.top
                        > blocks.get(key).region.bounds.top) {
                    run[b] = run[b - 1];
                    b--;
                }
                run[b] = key;
            }
            int[] now = new int[count];
            int[] last = new int[count];
            for (int n = 0; n < count; n++) {
                Patch patch = blocks.get(run[n]);
                now[n] = patch.region.bounds.top;
                last[n] = patch.state.bridgeReady ? patch.state.bridgeTop : now[n];
            }
            int[] pinned = new int[count];
            if (ScrollFollow.Glide.pageStepKnown()) {
                int step = ScrollFollow.Glide.publishedPageStep();
                for (int n = 0; n < count; n++) {
                    Patch patch = blocks.get(run[n]);
                    pinned[n] = patch.state.bridgeReady ? last[n] + step : now[n];
                }
            } else {
                int[] ends = ScrollFollow.Bridge.ends(now[0], now[count - 1], last[0], last[count - 1]);
                pinned[0] = ends[0];
                pinned[count - 1] = ends[1];
                for (int n = 1; n < count - 1; n++) {
                    pinned[n] = ScrollFollow.Bridge.middle(ends[0], ends[1], last[0], last[count - 1], last[n]);
                }
            }
            for (int n = 0; n < count; n++) {
                moveBridge(blocks.get(run[n]), pinned[n]);
                blocks.get(run[n]).state.glide.syncShown(blocks.get(run[n]).region.bounds.top);
            }
        }
        for (Patch patch : blocks) rememberBridge(patch);
    }

    private static boolean bridgeNeighbors(Patch upper, Patch lower, int slop) {
        if (upper.region.group == 0 || upper.region.group != lower.region.group) return false;
        if (Math.abs(upper.region.bounds.left - lower.region.bounds.left) > slop) return false;
        return lower.region.bounds.top >= upper.region.bounds.top;
    }

    private void moveBridge(Patch patch, int top) {
        int dy = top - patch.region.bounds.top;
        if (dy == 0) return;
        drawRect.set(patch.region.bounds);
        drawRect.offset(0, dy);
        if (patch.region.clip != null && !Rect.intersects(drawRect, patch.region.clip)) {
            // The paragraph has left the screen. Do not keep the edge as its anchor.
            patch.state.bridgeReady = false;
            patch.state.bridgeDropped = true;
            return;
        }
        patch.region = patch.region.atPosition(drawRect, patch.region.clip);
        patch.background = shader(patch.region);
        patch.visibleSource.offset(0, dy);
    }

    private static void rememberBridge(Patch patch) {
        if (patch.state.bridgeDropped) {
            patch.state.bridgeDropped = false;
            patch.state.bridgeReady = false;
            return;
        }
        patch.state.bridgeTop = patch.region.bounds.top;
        patch.state.bridgeReady = true;
    }

    private boolean conflictsWithVerifiedNeighbor(Patch patch) {
        TextRegion row = patch.region;
        if (row.fromImage || row.group == 0) return false;
        Rect a = patch.visibleSource;
        for (Patch other : candidates) {
            TextRegion witness = other.region;
            if (other == patch || witness.group != row.group || witness.fromImage || witness.nodeId == row.nodeId) continue;
            if (!sameClipX(row.clip, witness.clip) || Math.abs((long) row.bounds.left - witness.bounds.left) > 12) continue;
            Rect b = other.visibleSource;
            if (ScrollCollision.withhold(a.left, a.top, a.right, a.bottom,
                    b.left, b.top, b.right, b.bottom, patch.finalAt, other.exactAt, drawSampleNanos))
                return true;
        }
        return false;
    }

    /** Top of a control that cuts this rectangle, so a line is not sliced by the composer. */
    private int obstacleTop(int left, int top, int right, int bottom) {
        int limit = bottom;
        for (Rect area : protectedAreas) {
            if (area.top > top && area.top < limit && area.left < right && area.right > left)
                limit = area.top;
        }
        for (Rect area : otherWindows) {
            if (area.top > top && area.top < limit && area.left < right && area.right > left)
                limit = area.top;
        }
        return limit;
    }

    private void requestRefresh(boolean moving) {
        if (android.os.Build.VERSION.SDK_INT >= 35 && highRefresh != moving) {
            highRefresh = moving;
            setRequestedFrameRate(moving ? REQUESTED_FRAME_RATE_CATEGORY_HIGH
                    : REQUESTED_FRAME_RATE_CATEGORY_DEFAULT);
        }
    }

    private void drawMask(Canvas canvas, Patch patch) {
        TextRegion region = patch.region;
        Rect box = region.bounds;
        int layer = canvas.save();
        patch.mask = 0;
        patch.complexClip = false;
        if (region.clip != null) canvas.clipRect(region.clip);
        sourceMask.set(region.cover);
        if (patch.rightMaskExtension > 0) {
            int right = Math.min(box.right + patch.rightMaskExtension, patch.column.right());
            if (right > sourceMask.right) {
                sourceMask.right = right;
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.MASK_LANE_EXTENDED, 1);
            }
        }
        // Glyph ink is often inset from the line box. Cover the whole tracked
        // rectangle, with a little padding, so English does not show at the edges
        // or in the seam to the next block. The loops below still clip neighbors.
        int columnLeft = patch.column.left();
        int columnRight = patch.column.right();
        CoverGeometry.padToBounds(sourceMask,
                Math.min(box.left, columnLeft), box.top,
                Math.max(box.right, columnRight), box.bottom,
                Math.max(2, Math.round(2 * density)));
        // The translation can be taller than a short node. Cover that ink too,
        // up to the next paragraph, so the last English lines are not left showing.
        int coverBottom = Math.max(box.bottom, patch.plan.bottom);
        if (coverBottom > sourceMask.bottom) sourceMask.bottom = coverBottom;
        int obstacle = obstacleTop(sourceMask.left, sourceMask.top, sourceMask.right, sourceMask.bottom);
        if (obstacle < sourceMask.bottom) sourceMask.bottom = Math.max(sourceMask.top, obstacle);
        if (!box.equals(sourceMask)) {
            for (Rect neighbor : surroundingText) {
                if (!Rect.intersects(neighbor, box) && Rect.intersects(neighbor, sourceMask)) {
                    patch.complexClip = true;
                    canvas.clipOutRect(neighbor);
                }
            }
            for (Patch other : onScreen) {
                Rect neighbor = other.region.bounds;
                if (!Rect.intersects(neighbor, box) && Rect.intersects(neighbor, sourceMask)) {
                    patch.complexClip = true;
                    canvas.clipOutRect(neighbor);
                }
            }
        }
        mask.setColor(region.background | 0xff000000);
        mask.setShader(patch.background);
        for (Rect area : protectedAreas) if (Rect.intersects(sourceMask, area)) {
            patch.complexClip = true;
            break;
        }
        for (Rect area : otherWindows) if (Rect.intersects(sourceMask, area)) {
            patch.complexClip = true;
            break;
        }
        patch.mask = visibleRect(canvas, sourceMask.left, sourceMask.top, sourceMask.right, sourceMask.bottom);
        canvas.drawRect(sourceMask, mask);
        canvas.restoreToCount(layer);
    }

    private void planTranslation(Patch patch) {
        TextRegion region = patch.region;
        Rect box = region.bounds;
        BlockState state = patch.state;
        boolean freeze = patch.signature != null && patch.signature.equals(state.paintedKey)
                && ReadingFrame.samePresentation(state.paintedAt, drawSampleNanos);
        Fitted fitted = freeze ? state.paintedFit : patch.fitted;
        ReadingColumn.Span columnSpan = patch.column;
        wideTextBox.set(columnSpan.left(), box.top, columnSpan.right(), box.bottom);
        Rect textBox = wideTextBox;
        int bottom = box.bottom;
        int visibleBottom = region.clip == null ? usableScreen.bottom : Math.min(usableScreen.bottom, region.clip.bottom);
        int visibleTop = region.clip == null ? usableScreen.top : Math.max(usableScreen.top, region.clip.top);
        StaticLayout presentedLayout;
        int topInset = region.lines == null || fitted.original != null ? 0 : region.lines.topInset();
        // Layout height includes font descender and line spacing. Select by actual ink and
        // stable native paragraph height, not by how much happens to be on screen.
        int availableInk = Math.max(0, box.bottom - OriginalColumn.translationTop(box.top, topInset, region.lineHeight, 0));
        // A one-line excerpt ("…") leaves the rest of the English showing.
        // Use the full translation and clip it on line boundaries instead.
        int variant = freeze && state.paintedVariant != 3 ? state.paintedVariant : fitted.original == null
                ? ReadingFrame.layoutVariant(availableInk, inkHeight(fitted, fitted.layout),
                        inkHeight(fitted, fitted.small), inkHeight(fitted, fitted.tiny), 0)
                : 0;
        presentedLayout = switch (variant) {
            case 1 -> fitted.small;
            case 2 -> fitted.tiny;
            case 3 -> fitted.excerpt;
            default -> fitted.layout;
        };
        if (freeze && fitted != patch.fitted) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.WRAP_HELD, 1);

        int column = Math.max(0, textBox.width() - 2 * fitted.padding - presentedLayout.getWidth());
        int offset = region.alignment == CENTER ? column / 2 : region.alignment == RIGHT ? column : 0;
        int naturalTop = fitted.original != null ? box.top : OriginalColumn.translationTop(box.top, topInset,
                region.lineHeight, fitted.inkFor(presentedLayout));
        int prefix = fitted.original == null ? 0 : fitted.original.getHeight() + fitted.gap;
        int inkEnd = naturalTop + prefix + fitted.lastInkFor(presentedLayout);
        // The node box is often shorter than the paragraph on screen. Extend the
        // mask and the text down through that gap, and stop at the next block.
        if (fitted.original == null && !region.fromImage && inkEnd > box.bottom) {
            int limit = visibleBottom;
            for (Rect neighbor : surroundingText) limit = overflowBottom(textBox, neighbor, limit);
            for (Patch other : onScreen) limit = overflowBottom(textBox, other.region.bounds, limit);
            for (Rect neighbor : protectedAreas) limit = overflowBottom(textBox, neighbor, limit);
            for (Rect neighbor : otherWindows) limit = overflowBottom(textBox, neighbor, limit);
            int seam = Math.max(160, Math.round(region.lineHeight * 3));
            bottom = ReadingFrame.extendedBottom(box.bottom, inkEnd, limit, seam);
        }

        int origin = ReadingFrame.translationOrigin(naturalTop + prefix, presentedLayout.getHeight(), box.top,
                box.bottom, visibleTop, visibleBottom, !region.fromImage && fitted.original == null);
        DrawPlan plan = patch.plan;
        plan.layout = presentedLayout;
        plan.fit = fitted;
        plan.variant = variant;
        plan.baseTop = origin;
        plan.left = textBox.left + fitted.padding + offset;
        plan.right = plan.left + presentedLayout.getWidth();
        plan.translationTop = origin;
        plan.translationBottom = origin + presentedLayout.getHeight();
        plan.top = origin - prefix;
        plan.offset = offset;
        plan.bottom = bottom;
        plan.visibleTop = visibleTop;
        plan.visibleBottom = visibleBottom;
        plan.tail = origin != naturalTop + prefix;
        plan.inkTop = origin + fitted.inkFor(presentedLayout);
        plan.inkBottom = origin + fitted.lastInkFor(presentedLayout);
        plan.pitch = presentedLayout.getLineCount() > 1 ? presentedLayout.getLineTop(1) : presentedLayout.getHeight();
        plan.clipTop = box.top;
        plan.run = 0;
        plan.rhythmic = false;
        plan.bottomAnchored = false;
        plan.active = true;
    }

    private static int inkHeight(Fitted fit, StaticLayout layout) {
        return layout == null ? 0 : ReadingFrame.inkHeight(layout.getHeight(), fit.inkFor(layout), fit.lastInkFor(layout));
    }

    private void applyOneLineRhythm() {
        readingOrder.clear();
        readingOrder.addAll(onScreen);
        readingOrder.sort((a, b) -> {
            int vertical = Integer.compare(a.region.bounds.top, b.region.bounds.top);
            return vertical != 0 ? vertical : Integer.compare(a.region.bounds.left, b.region.bounds.left);
        });
        int laneSlop = Math.max(4, Math.round(12 * density));
        Patch previous = null;
        int run = 0;
        for (Patch patch : readingOrder) {
            DrawPlan plan = patch.plan;
            TextRegion region = patch.region;
            Rect box = region.bounds;
            if (region.fromImage || plan.fit.original != null
                    || !ReadingFrame.hasVisibleTranslation(plan.translationTop, plan.layout.getHeight(),
                            Math.max(plan.clipTop, plan.visibleTop), Math.min(plan.bottom, plan.visibleBottom))) {
                previous = null;
                continue;
            }
            int shift = ParagraphRhythm.SEPARATE;
            if (previous != null && sameReadingLane(previous, patch, laneSlop)) {
                DrawPlan prior = previous.plan;
                int roomBelow = Math.max(0, Math.min(box.bottom, plan.visibleBottom) - plan.translationBottom);
                shift = ParagraphRhythm.oneLineOffset(prior.inkBottom, prior.pitch, plan.inkTop, plan.inkBottom,
                        plan.visibleTop, plan.visibleBottom, roomBelow);
                if (shift != ParagraphRhythm.SEPARATE && !ParagraphRhythm.nearOriginal(shift, plan.pitch)) {
                    DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.CROSS_PARAGRAPH_JUMP_BLOCKED, 1);
                    shift = ParagraphRhythm.SEPARATE;
                }
                if (shift != ParagraphRhythm.SEPARATE
                        && !rhythmClear(previous, patch, shift, prior.run)) shift = ParagraphRhythm.SEPARATE;
                if (shift != ParagraphRhythm.SEPARATE) {
                    plan.run = prior.run;
                    patch.state.predecessorFromTop = previous.region.bounds.bottom - box.top;
                    patch.state.rhythmicTextHeight = plan.layout.getHeight();
                }
            }
            // While scrolling, keep the Chinese on the mask. A paragraph-gap
            // shift during motion uncovers English and then snaps at the boundary.
            int desired = moving || shift == ParagraphRhythm.SEPARATE ? 0 : shift;
            int step = moving ? Math.max(2, plan.pitch / 10) : Math.max(8, plan.pitch / 2);
            int eased = ParagraphRhythm.easedShift(patch.state.rhythmOffset, desired, step);
            patch.state.rhythmOffset = eased;
            if (eased != 0) applyRhythmOffset(plan, eased);
            if (shift == ParagraphRhythm.SEPARATE && eased == 0) {
                plan.run = ++run;
                // Keep a known offset when its predecessor scrolls offscreen, not when a
                // visible untranslated paragraph interrupts the reading run.
                BlockState memory = patch.state;
                if (previous == null && ParagraphRhythm.canRetain(memory.rhythmOffset, memory.predecessorFromTop,
                        box.top, plan.inkTop, plan.inkBottom, plan.layout.getHeight(), memory.rhythmicTextHeight,
                        plan.visibleTop, plan.visibleBottom, laneSlop)
                        && ParagraphRhythm.nearOriginal(memory.rhythmOffset, plan.pitch)
                        && rhythmClear(null, patch, memory.rhythmOffset, plan.run)) {
                    applyRhythmOffset(plan, memory.rhythmOffset);
                } else if (previous != null || box.top + memory.predecessorFromTop > plan.visibleTop + laneSlop) {
                    memory.rhythmOffset = 0;
                }
            }
            previous = patch;
        }
    }

    private void anchorTranslatedEnd() {
        // Translate the finished run as a unit. Its one-line gaps do not grow,
        // and English masks stay on the original rectangles.
        for (int first = 0; first < readingOrder.size();) {
            int end = first + 1;
            int run = readingOrder.get(first).plan.run;
            if (run == 0) { first = end; continue; }
            while (end < readingOrder.size() && readingOrder.get(end).plan.run == run) end++;
            anchorRun(first, end, run);
            first = end;
        }
    }

    private void anchorRun(int first, int end, int run) {
        Patch head = readingOrder.get(first), tail = readingOrder.get(end - 1);
        DrawPlan last = tail.plan;
        Rect nativeTail = tail.region.bounds;
        if (end - first == 1 && head.region.bounds.top >= head.plan.visibleTop
                && (head.region.source.length() < 56 || nativeTail.height() < 3L * last.pitch)) return;
        // If the same column continues onscreen, that is not the passage end.
        int slop = Math.max(4, Math.round(12 * density));
        for (int i = end; i < readingOrder.size(); i++) {
            Patch next = readingOrder.get(i);
            if (sameReadingLane(tail, next, slop)) return;
        }
        for (Rect next : surroundingText) {
            if (next.top >= nativeTail.bottom && next.top < last.visibleBottom
                    && ParagraphRhythm.sameLane(nativeTail.left, nativeTail.right, next.left, next.right, slop)) return;
        }
        int shift = ParagraphRhythm.bottomOffset(last.translationBottom, last.inkBottom, nativeTail.bottom,
                tail.region.lines == null ? 0 : tail.region.lines.bottomInset(), last.visibleBottom, last.pitch);
        if (shift == 0) return;
        for (int i = first; i < end; i++) {
            Patch p = readingOrder.get(i);
            DrawPlan plan = p.plan;
            if (!ParagraphRhythm.nearOriginal(plan.translationTop + shift - plan.baseTop, plan.pitch)) {
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.CROSS_PARAGRAPH_JUMP_BLOCKED, 1);
                return;
            }
            if (plan.translationBottom + shift > plan.visibleBottom
                    || plan.inkBottom + shift <= plan.visibleTop
                    || !rhythmClear(null, p, shift, run)) return;
            for (Patch other : onScreen) {
                if (other.plan.run == run) continue;
                Rect b = other.region.bounds;
                if (b.left < plan.right && b.right > plan.left
                        && b.top < plan.translationBottom + shift && b.bottom > plan.translationTop + shift) return;
            }
        }
        for (int i = first; i < end; i++) {
            DrawPlan plan = readingOrder.get(i).plan;
            applyRhythmOffset(plan, shift);
            plan.bottom = Math.max(plan.bottom, plan.translationBottom);
            plan.bottomAnchored = true;
        }
    }

    private static void applyRhythmOffset(DrawPlan plan, int shift) {
        if (shift == 0) return;
        plan.top += shift;
        plan.translationTop += shift;
        plan.translationBottom += shift;
        plan.inkTop += shift;
        plan.inkBottom += shift;
        plan.clipTop = Math.min(plan.clipTop, plan.translationTop);
        plan.rhythmic = true;
    }

    private static boolean sameReadingLane(Patch previous, Patch current, int slop) {
        TextRegion a = previous.region, b = current.region;
        return a.group == b.group && a.alignment == b.alignment && sameClipX(a.clip, b.clip)
                && b.bounds.top >= a.bounds.bottom - slop
                && ParagraphRhythm.sameLane(previous.column.left(), previous.column.right(),
                        current.column.left(), current.column.right(), slop);
    }

    private boolean rhythmClear(Patch preceding, Patch patch, int shift, int run) {
        if (shift == 0 && preceding == null) return true;
        DrawPlan plan = patch.plan;
        int start = Math.max(plan.visibleTop, Math.min(plan.translationTop, plan.translationTop + shift));
        if (preceding != null) start = Math.min(start, Math.max(plan.visibleTop, preceding.plan.inkBottom));
        int end = Math.min(plan.visibleBottom, Math.max(plan.translationTop, plan.translationBottom + shift));
        if (end <= start) return false;
        flowCorridor.set(plan.left, start, plan.right, end);
        for (Rect area : protectedAreas) if (Rect.intersects(area, flowCorridor)) return false;
        for (Rect area : otherWindows) if (Rect.intersects(area, flowCorridor)) return false;
        for (Rect area : surroundingText) {
            if (!Rect.intersects(area, flowCorridor) || sameOriginalBox(area, patch.region.bounds)) continue;
            boolean coveredInRun = false;
            for (Patch member : readingOrder) {
                if ((member == preceding || member.plan.run == run) && member != patch
                        && sameOriginalBox(area, member.region.bounds)) {
                    coveredInRun = true;
                    break;
                }
            }
            if (!coveredInRun) return false;
        }
        return true;
    }

    private static boolean sameOriginalBox(Rect a, Rect b) {
        long width = Math.min(a.right, b.right) - Math.max(a.left, b.left);
        long height = Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top);
        long smaller = Math.min((long) a.width() * a.height(), (long) b.width() * b.height());
        return width > 0 && height > 0 && smaller > 0
                && width * height * 5 >= smaller * 4
                && Math.abs((long) a.left - b.left) <= 6
                && Math.abs((long) a.top - b.top) <= 10 && Math.abs((long) a.bottom - b.bottom) <= 10;
    }

    private void clipTranslation(Canvas canvas, Patch patch, int index) {
        TextRegion region = patch.region;
        Rect box = region.bounds;
        if (region.clip != null) canvas.clipRect(region.clip);
        Rect textBox = wideTextBox;
        textBox.set(patch.column.left(), patch.plan.clipTop, patch.column.right(), patch.plan.bottom);
        int bottom = patch.plan.bottom;
        canvas.clipRect(textBox.left, textBox.top, textBox.right, bottom);
        // Fast scroll can bring a new neighbor into an already widened lane.
        // Clip only its intersecting extra strips; never cover unrelated content to widen.
        for (Rect neighbor : surroundingText) {
            if (neighbor.bottom <= textBox.top || neighbor.top >= bottom) continue;
            if (textBox.left < box.left && neighbor.left < box.left && neighbor.right > textBox.left) {
                canvas.clipOutRect(neighbor.left, neighbor.top, Math.min(neighbor.right, box.left), neighbor.bottom);
                patch.complexClip = true;
            }
            if (textBox.right > box.right && neighbor.right > box.right && neighbor.left < textBox.right) {
                canvas.clipOutRect(Math.max(neighbor.left, box.right), neighbor.top, neighbor.right, neighbor.bottom);
                patch.complexClip = true;
            }
        }
        for (int i = 0; i < index; i++) {
            Patch other = onScreen.get(i);
            if (patch.plan.run != 0 && other.plan.run == patch.plan.run
                    && (patch.plan.rhythmic || other.plan.rhythmic)) continue;
            TextRegion owner = other.region;
            if (!Rect.intersects(textBox, owner.bounds)) continue;
            Rect limit = owner.clip == null ? usableScreen : owner.clip;
            int x = Math.max(owner.bounds.left, limit.left), y = Math.max(owner.bounds.top, limit.top);
            int right = Math.min(owner.bounds.right, limit.right);
            int ownerBottom = Math.min(owner.bounds.bottom, limit.bottom);
            if (x < right && y < ownerBottom) {
                patch.complexClip = true;
                canvas.clipOutRect(x, y, right, ownerBottom);
            }
        }
    }

    private boolean hasCoverableSource(Canvas canvas, Patch patch) {
        TextRegion row = patch.region;
        Rect cover = row.cover;
        int saved = canvas.save();
        if (row.clip != null) canvas.clipRect(row.clip);
        boolean visible = visibleRect(canvas, cover.left, cover.top, cover.right, cover.bottom) != 0;
        canvas.restoreToCount(saved);
        return visible;
    }

    private boolean hasPaintableText(Canvas canvas, Patch patch, int index) {
        DrawPlan plan = patch.plan;
        int limitTop = Math.max(plan.clipTop, plan.visibleTop);
        int limitBottom = Math.min(plan.bottom, plan.visibleBottom);
        if (!ReadingFrame.hasVisibleTranslation(plan.inkTop, plan.inkBottom - plan.inkTop, limitTop, limitBottom))
            return false;
        // Common case: a text rect fully inside its clip and with no overlapping known UI
        // can skip the stronger canvas preflight. Use the latter at edges or occlusions.
        boolean inspect = plan.translationTop < limitTop || plan.translationBottom > limitBottom
                || plan.left < patch.region.bounds.left || plan.right > patch.region.bounds.right;
        for (Rect area : protectedAreas) if (touchesPlan(area, plan)) {
            if (coversVisiblePlan(area, plan, limitTop, limitBottom)) return false;
            inspect = true;
        }
        for (Rect area : otherWindows) if (touchesPlan(area, plan)) {
            if (coversVisiblePlan(area, plan, limitTop, limitBottom)) return false;
            inspect = true;
        }
        if (!inspect) for (int i = 0; i < index; i++)
            if (touchesPlan(onScreen.get(i).region.bounds, plan)) { inspect = true; break; }
        if (!inspect && canvas.getClipBounds(canvasClip)
                && canvasClip.contains(plan.left, plan.inkTop, plan.right, plan.inkBottom)
                && !canvas.quickReject(plan.left, plan.inkTop, plan.right, plan.inkBottom, Canvas.EdgeType.AA))
            return true;
        int layer = canvas.save();
        clipTranslation(canvas, patch, index);
        boolean visible = false;
        if (canvas.getClipBounds(canvasClip)) {
            // A paragraph rectangle may intersect the viewport even when the only visible
            // pixels are line spacing, or all glyphs fall behind another window. Test the
            // individual lines before replacing the source with an opaque rectangle.
            StaticLayout lines = plan.layout;
            int count = lines.getLineCount();
            int top = Math.max(limitTop, canvasClip.top);
            int bottom = Math.min(limitBottom, canvasClip.bottom);
            int start = count == 0 ? 0 : lines.getLineForVertical(Math.max(0, top - plan.translationTop));
            int end = count == 0 ? -1 : lines.getLineForVertical(Math.max(0, bottom - 1 - plan.translationTop));
            for (int line = start; line <= end; line++) {
                if (lines.getLineStart(line) >= lines.getLineVisibleEnd(line)) continue;
                int y0 = Math.max(plan.inkTop, plan.translationTop + lines.getLineTop(line));
                int y1 = Math.min(plan.inkBottom, plan.translationTop + lines.getLineBottom(line));
                int x0 = plan.left + (int) Math.floor(lines.getLineLeft(line));
                int x1 = plan.left + (int) Math.ceil(lines.getLineRight(line));
                if (!ReadingFrame.readableBand(y0, y1, top, bottom)) continue;
                if (visibleRect(canvas, x0, y0, x1, y1) != 0) {
                    visible = true;
                    break;
                }
            }
        }
        canvas.restoreToCount(layer);
        return visible;
    }

    private static boolean coversVisiblePlan(Rect area, DrawPlan plan, int top, int bottom) {
        return area.contains(plan.left, Math.max(top, plan.translationTop), plan.right,
                Math.min(bottom, plan.translationBottom));
    }

    private static boolean touchesPlan(Rect area, DrawPlan plan) {
        return area.right > plan.left && area.left < plan.right
                && area.bottom > plan.translationTop && area.top < plan.translationBottom;
    }

    private void drawTranslation(Canvas canvas, Patch patch, int index) {
        TextRegion region = patch.region;
        DrawPlan plan = patch.plan;
        int layer = canvas.save();
        clipTranslation(canvas, patch, index);
        Fitted fitted = plan.fit;
        StaticLayout presentedLayout = plan.layout;
        int left = plan.left, top = plan.top, offset = plan.offset, bottom = plan.bottom;
        int translationTop = plan.translationTop, translationBottom = plan.translationBottom;
        int visibleTop = plan.visibleTop, visibleBottom = plan.visibleBottom;
        if (plan.tail) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.VISIBLE_TAIL_ANCHORED, 1);
        if (plan.bottomAnchored) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.READING_END_ALIGNED, 1);
        if (plan.rhythmic) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.ONE_LINE_PARAGRAPH_GAP, 1);
        if (fitted.original == null && region.lines != null)
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.GLYPH_TOP_ALIGNED, 1);
        long text = visibleRect(canvas, left, translationTop, left + presentedLayout.getWidth(), translationBottom);
        long fullText = DiagnosticsRecorder.packedRect(left, translationTop, left + presentedLayout.getWidth(), translationBottom);
        for (Rect area : protectedAreas) if (area.left < left + presentedLayout.getWidth() && area.right > left
                && area.top < translationBottom && area.bottom > translationTop) {
            patch.complexClip = true;
            break;
        }
        boolean didApply = text != 0 && patch.mask != 0;
        boolean windowClipped = false;
        for (Rect area : otherWindows) if (area.left < left + presentedLayout.getWidth() && area.right > left
                && area.top < translationBottom && area.bottom > translationTop) {
            windowClipped = true;
            patch.complexClip = true;
            break;
        }
        int clipFlags = (windowClipped ? 512 : 0) | (presentedLayout != fitted.layout ? 16 : 0)
                | (patch.complexClip ? 128 : 0)
                | (translationTop < visibleTop || translationBottom > visibleBottom ? 256 : 0);
        if (text != fullText) {
            if (text == 0) {
                if (translationBottom > bottom) clipFlags |= 64;
            } else {
                if ((short) (text >>> 48) != left || (short) (text >>> 16) != left + presentedLayout.getWidth()) clipFlags |= 32;
                if ((short) (text >>> 32) != translationTop || (short) text != translationBottom) clipFlags |= 64;
            }
        }
        boolean viewportClipsInk = plan.inkTop < visibleTop || plan.inkBottom > visibleBottom;
        boolean heightClipsInk = plan.inkTop < plan.clipTop || plan.inkBottom > bottom;
        boolean widthClipsLayout = (clipFlags & 32) != 0 && !patch.complexClip
                && left >= usableScreen.left && plan.right <= usableScreen.right;
        if (viewportClipsInk) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.CLIP_VIEWPORT, 1);
        if (heightClipsInk) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.CLIP_LAYOUT_HEIGHT, 1);
        if (widthClipsLayout) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.CLIP_LAYOUT_WIDTH, 1);
        if (patch.complexClip) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.CLIP_OBSTRUCTION, 1);
        boolean truncated = viewportClipsInk || heightClipsInk || (clipFlags & 32) != 0 || patch.complexClip || !didApply;
        int linePitch = plan.pitch > 0 ? plan.pitch : Math.max(1, presentedLayout.getHeight());
        int limit = Math.min(bottom, visibleBottom);
        int obstacle = obstacleTop(left, translationTop, left + presentedLayout.getWidth(), limit);
        if (obstacle < limit) limit = obstacle;
        int fullBottom = ReadingFrame.fullLineBottom(translationTop, linePitch, limit);
        if (fullBottom < translationBottom) canvas.clipRect(left - 8, top, left + presentedLayout.getWidth() + 8,
                Math.max(top, fullBottom));
        canvas.translate(patch.column.left() + fitted.padding, top);
        if (fitted.original != null) {
            fitted.original.getPaint().setColor(Color.luminance(region.background) > 0.3f
                    ? 0xff595959 : 0xffc5c5c5);
            fitted.original.draw(canvas);
            canvas.translate(0, fitted.original.getHeight() + fitted.gap);
        }
        presentedLayout.getPaint().setColor(region.foreground);
        canvas.save();
        canvas.translate(offset, 0);
        presentedLayout.draw(canvas);
        canvas.restore();
        if (fitted.brief != null) {
            canvas.translate(0, presentedLayout.getHeight() + fitted.gap);
            fitted.brief.getPaint().setColor(region.foreground);
            fitted.brief.draw(canvas);
        }
        canvas.restoreToCount(layer);
        if (didApply) {
            if (!moving && !region.fromImage && plan.translationBottom - plan.translationTop >= 90
                    && plan.right - plan.left >= usableScreen.width() / 3
                    && (calibrationArea == null || calibrationAt != drawSampleNanos
                        || plan.right - plan.left > calibrationArea.width())) {
                if (calibrationArea == null) calibrationArea = new Rect();
                calibrationArea.set(plan.left, Math.max(translationTop, plan.visibleTop),
                        plan.right, Math.min(translationBottom, plan.visibleBottom));
                calibrationAt = drawSampleNanos;
            }
            if (patch.signature != null) {
                patch.state.paintedKey = patch.signature;
                patch.state.paintedFit = fitted;
                patch.state.paintedVariant = plan.variant;
                patch.state.paintedAt = drawSampleNanos;
            }
            frameApplied++;
            if (truncated) frameClipped++;
            recordBlock(patch, text, truncated, clipFlags);
        } else {
            frameFailed++;
            DIAG.renderIssue(windowClipped ? DiagnosticsRecorder.RenderIssue.WINDOW_BLOCKED
                    : DiagnosticsRecorder.RenderIssue.OCCLUDED_OR_CLIPPED, 1);
            patch.state.last.nanos = patch.state.previous.nanos = 0;
            DIAG.drawnBlock(frameId, patch.state.id, region.bounds.top, Long.MIN_VALUE, patch.mask, text, 1 | clipFlags);
        }
    }

    private long visibleRect(Canvas canvas, int l, int t, int r, int b) {
        if (l >= r || t >= b || !canvas.getClipBounds(canvasClip) || canvas.quickReject(l, t, r, b, Canvas.EdgeType.AA)) return 0;
        drawRect.set(l, t, r, b);
        return drawRect.intersect(canvasClip) ? packed(drawRect) : 0;
    }

    private void recordBlock(Patch patch, long text, boolean truncated, int clipFlags) {
        BlockState state = patch.state;
        Sample last = state.last;
        long delta = last.frame == frameId - 1 && last.nanos != 0 ? (long) patch.region.bounds.top - last.y : Long.MIN_VALUE;
        int flags = (truncated ? 1 : 0) | (state.relocation ? 2 : 0) | (patch.complexClip ? 4 : 0)
                | (patch.region.fromImage ? 8 : 0) | clipFlags;
        if (state.relocation) frameCorrected++;
        if (frameApplied == 1 || state.relocation || last.mask != patch.mask || last.text != text || last.flags != flags
                || drawSampleNanos - state.eventAt > 250_000_000L) {
            DIAG.drawnBlock(frameId, state.id, patch.region.bounds.top, delta, patch.mask, text, flags);
            state.eventAt = drawSampleNanos;
        }
        state.relocation = false;
        Sample current = state.previous;
        current.frame = frameId;
        current.nanos = drawSampleNanos;
        current.x = patch.region.bounds.left;
        current.y = patch.region.bounds.top;
        current.bottom = patch.region.bounds.bottom;
        current.mask = patch.mask;
        current.text = text;
        current.moving = moving;
        current.flags = flags;
        state.previous = last;
        state.last = current;
    }

    private static int overflowBottom(Rect box, Rect neighbor, int limit) {
        return CoverGeometry.overflowBottom(box.left, box.right, box.bottom, neighbor.left, neighbor.right,
                neighbor.top, neighbor.bottom, limit);
    }

    private record LayoutKey(String text, String original, boolean compare, int width, int height, int alignment, int style,
                             int fontScale, String target, TextRegion.Lines lines, int sourcePitch) {}
    private record PresentedKey(int group, int node, String source, String translation, String target,
                                boolean compare, int fontScale, int columnWidth, int alignment, int style) {}
    private record Fitted(StaticLayout layout, StaticLayout original, StaticLayout brief,
                          StaticLayout small, StaticLayout tiny, StaticLayout excerpt, int padding, int gap,
                          int firstInk, int smallInk, int tinyInk, int excerptInk,
                          int lastInk, int lastSmallInk, int lastTinyInk, int lastExcerptInk) {
        int inkFor(StaticLayout shown) {
            return shown == small ? smallInk : shown == tiny ? tinyInk : shown == excerpt ? excerptInk : firstInk;
        }
        int lastInkFor(StaticLayout shown) {
            return shown == small ? lastSmallInk : shown == tiny ? lastTinyInk : shown == excerpt ? lastExcerptInk : lastInk;
        }
        int height() {
            return layout.getHeight() + (original == null ? 0 : original.getHeight() + gap)
                    + (brief == null ? 0 : brief.getHeight() + gap);
        }
    }
    private static final class DrawPlan {
        StaticLayout layout;
        Fitted fit;
        int variant, baseTop;
        int left, right, top, offset, bottom, visibleTop, visibleBottom, translationTop, translationBottom;
        int inkTop, inkBottom, pitch, clipTop, run;
        boolean active, tail, rhythmic, bottomAnchored;
    }
    private static final class Patch {
        final DrawPlan plan = new DrawPlan();
        final Rect visibleSource = new Rect();
        long exactAt, finalAt;
        TextRegion baseRegion;
        TextRegion region;
        final Fitted fitted;
        Shader baseBackground;
        Shader background;
        final BlockState state;
        long trustedAt;
        final ReadingColumn.Span column;
        final int rightMaskExtension;
        final PresentedKey signature;
        long mask;
        boolean complexClip;
        Patch(TextRegion region, Fitted fitted, Shader background, BlockState state, long trustedAt,
              ReadingColumn.Span column, int rightMaskExtension, PresentedKey signature) {
            this.baseRegion = region;
            this.region = region;
            this.fitted = fitted;
            this.baseBackground = background;
            this.background = background;
            this.state = state;
            this.trustedAt = trustedAt;
            this.column = column;
            this.rightMaskExtension = rightMaskExtension;
            this.signature = signature;
        }
    }
}
