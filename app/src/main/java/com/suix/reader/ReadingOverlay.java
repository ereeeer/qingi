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
    private boolean moving, firstPaintSaved;
    private final ScrollMotion motion = new ScrollMotion();
    private final VisualTrail visualTrail = new VisualTrail();
    private final DiagSampling diagSampling = new DiagSampling();
    private final FragmentCache fragmentCache = new FragmentCache();
    private float lastPredDeltaY;
    private int flowGroup, flowPainted;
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
    private final ScreenCoordinates coordinates = new ScreenCoordinates();
    private final Rect usableScreen = new Rect();
    private final Rect drawRect = new Rect(), canvasClip = new Rect(), wideTextBox = new Rect(), sourceMask = new Rect();
    private final Rect translationTextBox = new Rect();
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
        DirectPlacement.Source direct;
        PresentedKey paintedKey;
        Fitted paintedFit;
        int paintedVariant;
        long paintedAt;
        Sample last = new Sample(), previous = new Sample();
        final ScrollMotion.Row motion = new ScrollMotion.Row();
        boolean relocation;
        long eventAt, comparedFrame, comparedAt, comparedBounds, earlyAt;
        int comparedDrawY;
        ApplyFailure.Reason lastApplyFailure = ApplyFailure.Reason.NONE;
        long applyDeferSince;
        BlockState(long id) { this.id = id; }
    }

    static boolean pairableDraw(long frameNanos, long readStarted, long readReturned, int hz) {
        long budget = Math.min(50_000_000L, Math.max(20_000_000L, hz > 0 ? 2_000_000_000L / hz : 34_000_000L));
        return frameNanos > 0 && readStarted >= frameNanos && readReturned >= readStarted
                && readReturned - frameNanos <= budget;
    }

    // The node is read off the UI thread. Pair with a draw BEFORE the IPC began, not with
    // the subsequently corrected placement. Time limits prevent comparing across a long gap.
    void trackOriginal(TextRegion region, Rect target, Rect clip, long readStarted, long readReturned) {
        BlockState state = stateFor(region);
        // Capture the original before delayed group/layout events can discard it.
        if (moving && !region.fromImage && region.nodeId != 0 && target != null && clip != null
                && target.top > clip.top + 1 && target.bottom < clip.bottom - 1
                && DirectPlacement.Source.validated(target.left, target.top, target.right, target.bottom,
                        clip.left, clip.top, clip.right, clip.bottom, region.bounds.left, region.bounds.right,
                        region.bounds.height(), readStarted, readReturned) != null) {
            state.motion.original(target.top, readStarted, readReturned);
        } else state.motion.breakLink();
    }

    void observeOriginal(TextRegion region, Rect target, Rect clip, long readStarted, long readReturned) {
        trackOriginal(region, target, clip, readStarted, readReturned);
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
            // Gemini: LAYOUT_PENDING / 缺锚点时优先复用上一帧有效坐标过渡，不直接丢失对齐
            if (moving && prior.nanos != 0 && prior.mask != 0) {
                state.comparedAt = prior.nanos;
                // keep prior draw; skip miss count when we still have a usable last frame
                return;
            }
            DIAG.alignmentMissing();
            return;
        }
        if (state.comparedFrame == prior.frame) return;
        state.comparedFrame = prior.frame;
        long targetBounds = packed(target);
        if (prior.moving && state.comparedBounds == targetBounds && readStarted > state.comparedAt
                && ScrollFollow.current(state.comparedAt, readStarted, 50)) {
            DIAG.sameNodePosition((long) prior.y - state.comparedDrawY);
        }
        state.comparedAt = prior.moving ? readStarted : 0;
        state.comparedBounds = targetBounds;
        state.comparedDrawY = prior.y;
        DIAG.alignment(prior.frame, state.id, prior.x - target.left, prior.y - target.top, prior.mask,
                targetBounds, (readReturned - prior.nanos) / 1_000L, (readReturned - readStarted) / 1_000L,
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
        if (state.direct == null || source.at() >= state.direct.at()) {
            state.direct = source;
            state.earlyAt = 0;
        }
    }

    void noteEarlyDirect(TextRegion region, DirectPlacement.Source source, long now) {
        if (!moving) return;
        // rigidCorrection() rejects any single-paragraph correction while the page
        // moves (rigid sheet), so the early-paint offer here can never land. It only
        // burned ANCHOR_EARLY_OFFERED/REDRAW and requested redraws that changed nothing
        // (device log: 10618 offered / 0 painted). Keep the newer direct source for the
        // post-stop correction and drop the dead early-paint machinery.
        noteDirect(region, source);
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
        if (!patches.isEmpty()) postInvalidateOnAnimation();
    }

    boolean hasFreshFlow(int group, long now) { return moving && !patches.isEmpty() && group == flowGroup && visualTrail.supportsPolling(now); }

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
                    || !java.util.Objects.equals(old.lines, next.lines)
                    || !sameCardPlacement(old, next)) continue;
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

    private static boolean sameCardPlacement(TextRegion old, TextRegion next) {
        if (old.card == null || next.card == null) return old.card == next.card;
        return CardPlacement.follow(old.card, TextRegion.cardBox(old.bounds), TextRegion.cardBox(next.bounds))
                .equals(next.card);
    }

    private static boolean sameClipX(Rect a, Rect b) {
        return a == null ? b == null : b != null && a.left == b.left && a.right == b.right;
    }

    private record ColumnPlan(ReadingColumn.Span lane, int rightMaskExtension) {}

    private ColumnPlan chooseColumn(TextRegion region, BlockState state, long nanos, List<TextRegion> allRegions, boolean compare) {
        Rect box = region.bounds;
        int margin = Math.max(1, Math.round(6 * density));
        int left = region.clip == null ? usableScreen.left : Math.max(usableScreen.left, region.clip.left);
        int right = region.clip == null ? usableScreen.right : Math.min(usableScreen.right, region.clip.right);
        ReadingColumn.Span source = new ReadingColumn.Span(box.left, box.right);
        ReadingColumn.Span safe = new ReadingColumn.Span(Math.min(box.left, left + margin),
                Math.max(box.right, right - margin));
        safe = new ReadingColumn.Span(Math.max(left, safe.left()), Math.min(right, safe.right()));
        CardPlacement.Box card = compare ? null : region.card;
        if (card != null) {
            int cap = Math.min(right, card.right() - Math.min(margin, Math.max(0, card.right() - box.right)));
            CardPlacement.Box original = TextRegion.cardBox(box);
            for (Rect area : surroundingText)
                cap = CardPlacement.reserveRight(original, cap, TextRegion.cardBox(area), margin);
            for (Rect area : protectedAreas)
                cap = CardPlacement.reserveRight(original, cap, TextRegion.cardBox(area), margin);
            for (Rect area : otherWindows)
                cap = CardPlacement.reserveRight(original, cap, TextRegion.cardBox(area), margin);
            for (TextRegion other : allRegions) if (other != region)
                cap = CardPlacement.reserveRight(original, cap, TextRegion.cardBox(other.bounds), margin);
            int start = Math.max(Math.max(left, card.left()), box.left);
            int end = region.alignment == LEFT ? cap : Math.min(box.right, cap);
            // Keep the original leading edge. Don't borrow the neighbouring control's lane.
            return new ColumnPlan(new ReadingColumn.Span(start, Math.max(start, end)), 0);
        }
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

    void update(List<TextRegion> regions, Rect viewport, String to,
                java.util.function.Function<String, String> translation,
                int fontScale, boolean compare, List<Rect> protectedAreas,
                List<Rect> surroundingText, List<Rect> blockingWindows,
                boolean moving, java.util.function.ToLongFunction<TextRegion> positionTime) {
        long started = System.nanoTime();
        this.protectedAreas = protectedAreas;
        this.surroundingText = surroundingText;
        this.otherWindows = blockingWindows;
        if (this.moving && !moving) {
            motion.clear();
            settleStarted = android.os.SystemClock.elapsedRealtimeNanos();
        } else if (moving) settleStarted = 0;
        this.moving = moving;
        usableScreen.set(viewport);
        boolean hadPatches = !patches.isEmpty();
        // Gemini: LAYOUT_PENDING / POSITION_UNCERTAIN 时复用上一帧有效贴片做过渡，不立刻丢对齐
        java.util.HashMap<BlockKey, Patch> priorPatches = new java.util.HashMap<>();
        for (Patch p : patches) priorPatches.put(BlockKey.of(p.region), p);
        patches.clear();
        List<LayoutKey> missing = new ArrayList<>();
        int rejected = 0, pendingLayout = 0, unavailablePosition = 0;
        waitingResults = rejectedResults = skippedResults = 0;
        long nanos = android.os.SystemClock.elapsedRealtimeNanos();
        for (TextRegion region : regions) {
            String sourceNorm = fragmentCache.normalize(region.source);
            String translated = translation.apply(region.source);
            if (translated == null) {
                waitingResults++;
                Patch kept = priorPatches.get(BlockKey.of(region));
                if (kept != null) {
                    kept.region = region;
                    kept.baseRegion = region;
                    patches.add(kept);
                } else {
                    patches.add(coverWhileWaiting(region, stateFor(region), nanos, regions, compare,
                            positionTime.applyAsLong(region)));
                }
                continue;
            }
            String text = fragmentCache.normalize(ParagraphRhythm.normalizeBlankLines(translated.trim()));
            if (text.isEmpty() || text.equalsIgnoreCase(sourceNorm)) {
                skippedResults++;
                continue;
            }
            BlockState blockState = stateFor(region);
            ColumnPlan plan = chooseColumn(region, blockState, nanos, regions, compare);
            ReadingColumn.Span column = plan.lane();
            if (column.width() < 9 * density) {
                if (column.width() == 0 && region.bounds.width() >= 9 * density) unavailablePosition++;
                else rejected++;
                rejectedResults++;
                continue;
            }
            // Lay the translation out within the original box: a wider supported column is
            // for the mask only. A neighbor-constrained narrower column still applies.
            int textWidth = translationSpan(column.left(), column.right(),
                    region.bounds.left, region.bounds.right)[1]
                    - translationSpan(column.left(), column.right(),
                    region.bounds.left, region.bounds.right)[0];
            LayoutKey key = new LayoutKey(text, sourceNorm, compare, textWidth, region.bounds.height(),
                    region.alignment, region.fontStyle, fontScale, to, region.lines,
                    Math.max(0, Math.round(region.lineHeight / 4f) * 4));
            Fitted fitted = layouts.get(key);
            if (fitted == null) {
                String fitMemo = fitMemoKey(key);
                fitted = fragmentCache.memoPeek(fitMemo);
                if (fitted != null) layouts.put(key, fitted);
            }
            PresentedKey sameParagraph = region.fromImage || region.nodeId == 0 ? null
                    : new PresentedKey(region.group, region.nodeId, sourceNorm, text, to, compare, fontScale, textWidth, region.alignment, region.fontStyle);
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
                Patch kept = priorPatches.get(BlockKey.of(region));
                if (kept != null) {
                    kept.region = region;
                    kept.baseRegion = region;
                    kept.state.lastApplyFailure = fitted == null
                            ? ApplyFailure.Reason.LAYOUT_PENDING
                            : ApplyFailure.Reason.POSITION_UNCERTAIN;
                    if (kept.state.applyDeferSince == 0) {
                        kept.state.applyDeferSince = android.os.SystemClock.uptimeMillis();
                    }
                    DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.APPLY_DEFERRED, 1);
                    patches.add(kept);
                } else {
                    // Cover the original until layout/position is ready so English does not leak.
                    BlockState waiting = blockState;
                    waiting.lastApplyFailure = fitted == null
                            ? ApplyFailure.Reason.LAYOUT_PENDING
                            : ApplyFailure.Reason.POSITION_UNCERTAIN;
                    if (waiting.applyDeferSince == 0) {
                        waiting.applyDeferSince = android.os.SystemClock.uptimeMillis();
                    }
                    DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.APPLY_DEFERRED, 1);
                    patches.add(coverWhileWaiting(region, waiting, nanos, regions, compare, trustedAt));
                }
            } else {
                blockState.lastApplyFailure = ApplyFailure.Reason.NONE;
                blockState.applyDeferSince = 0;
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
        // Clear the previous frame once. While all translations are pending
        // the next layout or result will invalidate the layer when ready.
        if (hadPatches || !patches.isEmpty()) invalidate();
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
                            fragmentCache.memoStore(fitMemoKey(key), layout);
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
        motion.clear();
        moving = false;
        calibrationArea = null;
        presented.evictAll();
        drawStates.evictAll();
        fragmentCache.clear();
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
            // Gemini: auto font shrink; StaticLayout is memoized; store glyph metrics after measure
            float compactSize = ReadingFrame.compactTextSize(size, density, key.fontScale, false);
            String compactGlyphKey = key.text + "|c|" + width + "|" + compactSize + "|" + locale + "|" + key.style + "|" + key.alignment;
            small = layout(key, key.text, width, compactSize, Color.BLACK, key.style, locale);
            final float smallH = small.getHeight();
            final int smallFirst = firstInk(small);
            final int smallLast = lastInk(small);
            final int smallLines = small.getLineCount();
            fragmentCache.glyph(compactGlyphKey, () -> FragmentCache.GlyphMeasure.ofLayout(
                    width, smallH, smallFirst, smallLast, smallLines));
            float tightSize = ReadingFrame.compactTextSize(size, density, key.fontScale, true);
            FragmentCache.GlyphMeasure compactHit = fragmentCache.glyphIfPresent(compactGlyphKey);
            boolean needTiny = tightSize + 0.5f < compactSize
                    && (width < 12 * size || (compactHit != null ? compactHit.height() : smallH) > key.height);
            if (needTiny) {
                String tightGlyphKey = key.text + "|t|" + width + "|" + tightSize + "|" + locale + "|" + key.style + "|" + key.alignment;
                tiny = layout(key, key.text, width, tightSize, Color.BLACK, key.style, locale);
                final float tinyH = tiny.getHeight();
                final int tinyFirst = firstInk(tiny);
                final int tinyLast = lastInk(tiny);
                final int tinyLines = tiny.getLineCount();
                fragmentCache.glyph(tightGlyphKey, () -> FragmentCache.GlyphMeasure.ofLayout(
                        width, tinyH, tinyFirst, tinyLast, tinyLines));
            }
            // Complete shorter renderings first (longest first). When none exists the
            // full wording is kept and fitted by shrinking, never cut mid-sentence.
            java.util.List<String> conciseForms = TranslationExcerpt.candidates(key.text);
            String concise = conciseForms.isEmpty() ? key.text.trim() : conciseForms.get(0);
            if (concise.isEmpty()) concise = key.text;
            float tightForExcerpt = ReadingFrame.compactTextSize(size, density, key.fontScale, true);
            int room = key.height;
            if (key.lines != null) room = Math.max(1, key.height - key.lines.topInset() - key.lines.bottomInset());
            excerpt = fitCompleteText(key, concise, width, compactSize, tightForExcerpt, room, locale);
            if (inkSpan(excerpt) > room) {
                for (int c = 1; c < conciseForms.size(); c++) {
                    StaticLayout shorter = fitCompleteText(key, conciseForms.get(c), width, compactSize,
                            tightForExcerpt, room, locale);
                    if (inkSpan(shorter) <= room) { excerpt = shorter; break; }
                    if (inkSpan(shorter) < inkSpan(excerpt)) excerpt = shorter;
                }
            }
        }
        return new Fitted(translation, original, shortTranslation, small, tiny, excerpt, padding, gap,
                firstInk(translation), firstInk(small), firstInk(tiny), firstInk(excerpt),
                lastInk(translation), lastInk(small), lastInk(tiny), lastInk(excerpt));
    }

    private static int inkSpan(StaticLayout layout) {
        if (layout == null) return 0;
        int span = lastInk(layout) - firstInk(layout);
        return span > 0 ? span : layout.getHeight();
    }

    /**
     * Lay out complete text so its ink fits {@code room}: start at {@code startSize}, then
     * shrink toward the tight size, and below it only while still readable (>= 8sp).
     */
    private StaticLayout fitCompleteText(LayoutKey key, String text, int width, float startSize,
                                         float tightSize, int room, Locale locale) {
        StaticLayout best = layout(key, text, width, startSize, Color.BLACK, key.style, locale);
        if (inkSpan(best) <= room) return best;
        float floor = Math.min(startSize, Math.max(8f * density, tightSize * 0.8f));
        float size = startSize;
        while (size > floor + 0.25f) {
            size = Math.max(floor, size * 0.92f);
            StaticLayout smaller = layout(key, text, width, size, Color.BLACK, key.style, locale);
            best = smaller;
            if (inkSpan(smaller) <= room) break;
        }
        return best;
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

    private static String fitMemoKey(LayoutKey key) {
        return "fit4|" + key.text + "|" + key.original + "|" + key.width + "|" + key.height + "|" + key.fontScale
                + "|" + key.target + "|" + key.compare + "|" + key.alignment + "|" + key.style
                + "|" + key.sourcePitch + "|" + (key.lines == null ? 0 : key.lines.count());
    }

    private StaticLayout layout(LayoutKey key, String text, int width, float size, int color, int style,
                                Locale locale, int extraSpacing, boolean singleLine) {
        // Gemini: cache fitted StaticLayout by text/width/size/locale/style so repeated frames reuse
        String cacheKey = text + "|" + width + "|" + size + "|" + color + "|" + style + "|" + locale
                + "|" + extraSpacing + "|" + singleLine + "|" + key.alignment;
        return fragmentCache.memo(cacheKey, () -> {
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
        });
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
            motion.clear();
            requestRefresh(false);
            recordDraw(drawStarted, false, 0, 0);
            return;
        }
        getLocationOnScreen(origin);
        int checkpoint = canvas.save();
        if (coordinates.update(origin[0], origin[1], getWidth(), getHeight(),
                usableScreen.left, usableScreen.top, usableScreen.right, usableScreen.bottom)) {
            motion.resetViewport(coordinates.top());
            clearFlow();
        }
        canvas.translate(coordinates.localX(0), coordinates.localY(0));
        canvas.clipRect(coordinates.left(), coordinates.top(), coordinates.right(), coordinates.bottom());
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
        boolean settling = false, needEvidence = false;
        if (moving) motion.begin(drawSampleNanos, displayHz);
        else motion.clear();
        for (Patch patch : patches) {
            patch.region = patch.baseRegion;
            patch.background = patch.baseBackground;
            patch.finalAt = patch.trustedAt;
            patch.exactAt = 0;
            patch.usedEarly = false;
            patch.flowTop = Integer.MIN_VALUE;
            patch.flowAt = 0;
            TextRegion region = patch.region;
            if (!region.fromImage) {
                DirectPlacement.Source direct = patch.state.direct;
                long trustedAt = patch.trustedAt;
                if (direct != null && region.clip != null) {
                    long placedAt = trustedAt == Long.MAX_VALUE ? 0 : trustedAt;
                    int dy = DirectPlacement.rigidCorrection(moving, direct.correction(
                            region.bounds.left, region.bounds.top, region.bounds.right,
                            region.bounds.bottom, placedAt, drawSampleNanos, moving));
                    if (dy != DirectPlacement.NO_SHIFT) {
                        drawRect.set(region.bounds);
                        drawRect.offset(0, dy);
                        if (Rect.intersects(drawRect, region.clip) && Rect.intersects(drawRect, usableScreen)) {
                            if (dy != 0) {
                                patch.region = region.atPosition(drawRect, region.clip);
                                patch.background = shader(patch.region);
                                region = patch.region;
                                patch.usedEarly = patch.state.earlyAt == direct.at();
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
                int flowShift = VisualTrail.UNTRACKED;
                if (moving && region.group != 0 && region.group == flowGroup && region.clip != null
                        && flowKeys.contains(BlockKey.of(region))) {
                    int shift = visualTrail.trackedDisplacement(trustedAt, drawSampleNanos);
                    boolean witness = false;
                    if (shift == VisualTrail.UNTRACKED && visualTrail.latestAt() > trustedAt) {
                        shift = patch.state.evidence.fromWitness(region.bounds.left, region.bounds.top,
                                region.bounds.bottom, trustedAt, drawSampleNanos, visualTrail);
                        witness = shift != VisualTrail.UNTRACKED;
                    }
                    if (shift != 0 && shift != VisualTrail.UNTRACKED && visualTrail.latestAt() > trustedAt) {
                        drawRect.set(region.bounds);
                        drawRect.offset(0, shift);
                        if (Rect.intersects(drawRect, region.clip) && Rect.intersects(drawRect, usableScreen)
                                && (witness || patch.state.evidence.agreesInFrame(drawRect.left, drawRect.top,
                                        drawRect.bottom, drawSampleNanos, visualTrail))) {
                            flowShift = shift;
                            if (witness) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_WITNESS_TARGET, 1);
                        } else DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_GATE_REJECTED, 1);
                    } else if (shift == VisualTrail.UNTRACKED) {
                        DIAG.renderIssue(visualTrail.latestAt() <= trustedAt
                                ? DiagnosticsRecorder.RenderIssue.FLOW_LAYOUT_NEWER
                                : DiagnosticsRecorder.RenderIssue.FLOW_TIME_GAP, 1);
                    }
                }
                int gate = flowShift != VisualTrail.UNTRACKED ? FinalPlacement.SHOW : patch.state.evidence.check(
                        region.bounds.left, region.bounds.top, region.bounds.bottom, drawSampleNanos);
                if (flowShift != VisualTrail.UNTRACKED && flowShift != 0) {
                    patch.flowTop = region.bounds.top + flowShift;
                    patch.flowAt = visualTrail.latestAt();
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
                if (changed && gate == FinalPlacement.SHOW) DIAG.renderIssueSample(DiagnosticsRecorder.RenderIssue.FINAL_GATE_RECOVERED, 1);
            }
            if (!moving) {
                BlockState state = patch.state;
                long stop = !region.fromImage && state.last.nanos != 0 ? settleStarted : 0;
                if (patch.exactAt != 0) {
                    // Once verified, do not resume either older easing path when this read expires.
                    state.settleCycle = stop;
                    state.settleY = region.bounds.top;
                    if (state.visualEaseAt <= patch.exactAt) state.visualEaseAt = 0;
                } else if (stop != 0 && state.settleCycle != stop) {
                    state.settleCycle = stop;
                    state.settleY = state.last.y;
                }
                int dy = FinalPlacement.chooseSettle(region.bounds.top, patch.exactAt, patch.finalAt,
                        state.settleY, stop, state.visualEaseFrom, state.visualEaseTo, state.visualEaseAt,
                        drawSampleNanos);
                if (settleSafe(region, dy) && !state.evidence.wouldBeFar(region.bounds.left,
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
            if (moving && !region.fromImage) {
                motion.add(patch.state.motion, region.group, region.bounds.top, patch.finalAt,
                        patch.exactAt != 0 && patch.exactAt == patch.finalAt);
            }
        }

        // Collect corrected node/flow coordinates first. Place each paragraph
        // exactly once, then clip the resulting position, including at screen edges.
        if (moving) {
            motion.finish();
            // Gemini: 打通预测与锚点闭环，记录 predictionErrorPx
            lastPredDeltaY = motion.lastPredDeltaY();
            if (motion.lastHasAnchor()) {
                // Gemini: predictionError = pre-blend |yAnchor - yPred|, not post-blend remaining.
                float preBlendPredY = motion.lastAnchorY() - motion.lastPredictionResidual();
                DIAG.scroll(DiagnosticsRecorder.Phase.UNKNOWN, displayHz,
                        Math.round(Math.abs(motion.lastPredictionResidual())),
                        0, preBlendPredY, true, 0, motion.lastAnchorY(), 0, true);
            } else if (motion.lastPredictedY() != 0 || lastPredDeltaY != 0) {
                DIAG.scroll(DiagnosticsRecorder.Phase.UNKNOWN, displayHz, 0,
                        0, motion.lastPredictedY(), false, 0, 0, 0, false);
            }
            if (motion.unverifiedReversals() > 0)
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.UNVERIFIED_REVERSE_HELD, motion.unverifiedReversals());
            if (motion.stationaryRepairs() > 0)
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.LOCAL_STATIONARY_REPAIR, motion.stationaryRepairs());
            if (motion.staggeredPages() > 0)
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.STAGGERED_PAIR, motion.staggeredPages());
            if (motion.relayPages() > 0)
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.PAGE_RELAY, motion.relayPages());
            if (motion.flingPages() > 0)
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLING_PAIR_RECOVERY, motion.flingPages());
            if (motion.recoveredPages() > 0)
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.NODE_TRACK_RECOVERY, motion.recoveredPages());
        }
        int flowVisible = 0;
        flowPainted = 0;
        for (Patch patch : patches) {
            TextRegion region = patch.region;
            if (moving && !region.fromImage) {
                // Gemini: per-page absolute closed loop offset on the drawn position
                int target = patch.state.motion.drawY();
                patch.finalAt = patch.state.motion.positionAt();
                if (patch.state.motion.useFinalDirect(region.bounds.top, patch.exactAt, drawSampleNanos)) {
                    target = region.bounds.top;
                    patch.finalAt = patch.exactAt;
                    patch.flowTop = Integer.MIN_VALUE;
                    DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FINAL_LOCAL_REPAIR, 1);
                } else if (patch.flowAt != 0) {
                    int optical = patch.flowTop;
                    drawRect.set(region.bounds);
                    drawRect.offset(0, optical - region.bounds.top);
                    if (optical != target && patch.state.motion.acceptVisual(optical, patch.flowAt, drawSampleNanos)
                            && region.clip != null && Rect.intersects(drawRect, region.clip)
                            && Rect.intersects(drawRect, usableScreen)) {
                        target = optical;
                        patch.finalAt = patch.flowAt;
                    } else {
                        patch.flowTop = Integer.MIN_VALUE;
                        if (optical != target) {
                            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_GATE_REJECTED, 1);
                            if (Math.abs((long) optical - target) > ScrollMotion.MAX_VISUAL_RESIDUAL_PX)
                                requestPriorityAnchor.accept(region);
                        }
                    }
                }
                int dy = target - region.bounds.top;
                if (dy != 0) {
                    // Neighbor checks may trust an exact rectangle only when
                    // that is still the rectangle handed to the renderer.
                    patch.exactAt = 0;
                    drawRect.set(region.bounds);
                    drawRect.offset(0, dy);
                    patch.region = region.atPosition(drawRect, region.clip);
                    patch.background = shader(patch.region);
                    region = patch.region;
                }
            }
            if (moving && !region.fromImage && patch.state.evidence.contradictsFinal(
                    region.bounds.left, region.bounds.top, region.bounds.bottom, patch.finalAt, drawSampleNanos)) {
                requestPriorityAnchor.accept(region);
                needEvidence = true;
                frameFailed++;
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FINAL_SOURCE_CONTRADICTION, 1);
                // No paint (including no mask) over an independently disproved
                // position. Keep the row bound so validated peers can recover it.
                continue;
            }
            patch.visibleSource.set(region.bounds);
            if (region.clip != null && !patch.visibleSource.intersect(region.clip)
                    || !patch.visibleSource.intersect(usableScreen) || canvas.quickReject(
                    patch.visibleSource.left, patch.visibleSource.top, patch.visibleSource.right,
                    patch.visibleSource.bottom, Canvas.EdgeType.AA)) {
                frameSkipped++;
                continue;
            }
            if (moving && flowGroup != 0 && region.group == flowGroup && !region.fromImage) flowVisible++;
            candidates.add(patch);
        }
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
            if (patch.coverOnly) {
                if (hasCoverableSource(canvas, patch)) {
                    drawMask(canvas, patch);
                } else {
                    patch.plan.active = false;
                    patch.mask = 0;
                    frameFailed++;
                    DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.BLANK_MASK_AVOIDED, 1);
                }
                continue;
            }
            if (patch.plan.active && hasPaintableText(canvas, patch, i) && hasCoverableSource(canvas, patch)) {
                drawMask(canvas, patch);
            } else if (patch.plan.active && hasCoverableSource(canvas, patch)) {
                // 稳定优先：文字这一帧排不下时，遮罩仍然盖住原文，绝不露原文闪一下。
                // plan 保持活跃，下一帧文字能排就恢复；译文最多短暂缺字，不会闪回原文。
                drawMask(canvas, patch);
                frameFailed++;
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.BLANK_MASK_AVOIDED, 1);
            } else {
                // 原文不可见或不可盖：没有原文可闪，保持原样。
                patch.plan.active = false;
                patch.mask = 0;
                frameFailed++;
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.BLANK_MASK_AVOIDED, 1);
            }
        }
        for (int i = 0; i < onScreen.size(); i++) {
            Patch patch = onScreen.get(i);
            if (patch.coverOnly) continue;
            if (patch.plan.active && patch.mask != 0 && hasPaintableText(canvas, patch, i)) {
                drawTranslation(canvas, patch, i);
            }
            else if (patch.plan.active) {
                ApplyFailure.Reason why = patch.state.lastApplyFailure == ApplyFailure.Reason.NONE
                        ? ApplyFailure.Reason.NO_ANCHOR : patch.state.lastApplyFailure;
                if (ApplyFailure.shouldDefer(why) && patch.state.applyDeferSince == 0) {
                    patch.state.applyDeferSince = android.os.SystemClock.uptimeMillis();
                }
                long nowMs = android.os.SystemClock.uptimeMillis();
                if (ApplyFailure.keepPending(why, patch.state.applyDeferSince, nowMs)) {
                    // Gemini: 短时等待/延迟重试，不立刻记 failedToApply
                    waitingResults++;
                    DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.APPLY_DEFERRED, 1);
                } else {
                    // 异步译文到达时原节点已滚走
                    if (patch.visibleSource.bottom < usableScreen.top
                            || patch.visibleSource.top > usableScreen.bottom) {
                        why = ApplyFailure.Reason.NODE_SCROLLED_AWAY;
                        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.NODE_SCROLLED_AWAY, 1);
                    }
                    frameFailed++;
                    patch.state.lastApplyFailure = why;
                    DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.POSITION_UNCERTAIN, 1);
                    patch.state.last.nanos = patch.state.previous.nanos = 0;
                }
            }
        }
        canvas.restoreToCount(checkpoint);
        visualTrail.rendered(flowVisible, flowPainted);
        requestRefresh(moving);
        recordDraw(drawStarted, moving, frameApplied, protectedAreas.size());
        if (frameApplied > 0 && !firstPaintSaved) {
            firstPaintSaved = true;
            ReadingReports.checkpoint(getContext(), true);
        }
        if (moving && frameApplied > 0 || needEvidence) requestMeasuredAnchor.run();
        // Every frame while the page is moving, so a block that has not been
        // sampled again still gets the same slide as the ones that have.
        if (settling || moving) postInvalidateOnAnimation();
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
        boolean stateChange = frameFailed > 0 || frameCorrected > 0;
        boolean emitApply = diagSampling.shouldEmitDetail(
                moving && !stateChange && Math.abs(lastPredDeltaY) < 40,
                frameFailed, frameCorrected > 0, false,
                Math.round(Math.abs(motion.lastPredictionResidual())))
                || animating || frameApplied > 0 || frameFailed + frameSkipped + waitingResults > 0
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

    private static void clipNativeCard(Canvas canvas, DrawPlan plan, TextRegion region) {
        if (plan.nativeCard) {
            CardPlacement.Box card = region.card;
            canvas.clipRect(card.left(), card.top(), card.right(), card.bottom());
        }
    }

    private void drawMask(Canvas canvas, Patch patch) {
        TextRegion region = patch.region;
        Rect box = region.bounds;
        int layer = canvas.save();
        patch.mask = 0;
        patch.complexClip = false;
        if (region.clip != null) canvas.clipRect(region.clip);
        clipNativeCard(canvas, patch.plan, region);
        sourceMask.set(region.cover);
        if (patch.rightMaskExtension > 0) {
            int right = Math.min(box.right + patch.rightMaskExtension, patch.plan.columnRight);
            if (right > sourceMask.right) {
                sourceMask.right = right;
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.MASK_LANE_EXTENDED, 1);
            }
        }
        // Glyph ink is often inset from the line box. Cover the whole tracked
        // rectangle, with a little padding, so English does not show at the edges
        // or in the seam to the next block. The loops below still clip neighbors.
        int columnLeft = patch.plan.columnLeft;
        int columnRight = patch.plan.columnRight;
        CoverGeometry.padToBounds(sourceMask,
                Math.min(box.left, columnLeft), box.top,
                Math.max(box.right, columnRight), box.bottom,
                Math.max(2, Math.round(2 * density)));
        // region.cover plus padToBounds deliberately extend past the node so the
        // original's edge does not show. Never shrink the mask below that padded cover.
        sourceMask.bottom = maskBottomKeepingCover(sourceMask.bottom, region.cover.bottom);
        if (patch.plan.nativeCard) {
            // Ink and mask share the same measured slot; never recreate the entire card background.
            if (!sourceMask.intersect(region.card.left(), region.card.top(), region.card.right(),
                    region.card.bottom())) {
                canvas.restoreToCount(layer);
                return;
            }
        }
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

    private Patch coverWhileWaiting(TextRegion region, BlockState state, long nanos,
                                      List<TextRegion> regions, boolean compare, long trustedAt) {
        ColumnPlan plan = chooseColumn(region, state, nanos, regions, compare);
        ReadingColumn.Span column = plan.lane();
        if (column.width() < 9 * density && region.bounds.width() >= 9 * density) {
            column = new ReadingColumn.Span(region.bounds.left, region.bounds.right);
        }
        return Patch.coverPending(region, shader(region), state, trustedAt, column, plan.rightMaskExtension());
    }

    private void planCoverOnly(Patch patch) {
        TextRegion region = patch.region;
        Rect box = region.bounds;
        DrawPlan plan = patch.plan;
        int visibleBottom = region.clip == null ? usableScreen.bottom : Math.min(usableScreen.bottom, region.clip.bottom);
        int visibleTop = region.clip == null ? usableScreen.top : Math.max(usableScreen.top, region.clip.top);
        plan.layout = null;
        plan.fit = null;
        plan.variant = -1;
        plan.baseTop = box.top;
        plan.left = box.left;
        plan.right = box.right;
        plan.translationTop = box.top;
        plan.translationBottom = box.bottom;
        plan.top = box.top;
        plan.offset = 0;
        plan.bottom = box.bottom;
        plan.visibleTop = visibleTop;
        plan.visibleBottom = visibleBottom;
        plan.tail = false;
        plan.inkTop = box.top;
        plan.inkBottom = box.bottom;
        plan.pitch = Math.max(1, Math.round(region.lineHeight));
        plan.clipTop = box.top;
        plan.run = 0;
        plan.rhythmic = false;
        plan.bottomAnchored = false;
        plan.columnLeft = patch.column.left();
        plan.columnRight = patch.column.right();
        plan.nativeCard = false;
        plan.paintBottom = box.bottom;
        plan.active = true;
    }

    /** Unit-testable: an unready block must cover the original bounds instead of leaving English. */
    static boolean coversUnreadyOriginal(boolean translationReady, boolean hasPriorPatch, boolean coverOnlyPatch) {
        if (translationReady) return true;
        return hasPriorPatch || coverOnlyPatch;
    }

    /**
     * Horizontal span for laying out and drawing the translation: the column intersected
     * with the original box. Never wider than the box; a narrower constrained column is kept.
     */
    static int[] translationSpan(int columnLeft, int columnRight, int boxLeft, int boxRight) {
        int left = Math.max(columnLeft, boxLeft);
        int right = Math.min(columnRight, boxRight);
        if (right <= left) return new int[] {boxLeft, boxRight};
        return new int[] {left, right};
    }

    /** Unit-testable: the mask bottom never shrinks below the padded original cover. */
    static int maskBottomKeepingCover(int paddedMaskBottom, int coverBottom) {
        return Math.max(paddedMaskBottom, coverBottom);
    }

    /** Unit-testable: presented translation ink must stay inside the original box. */
    static boolean translationInsideOriginal(int inkTop, int inkBottom, int boxTop, int boxBottom) {
        return inkTop >= boxTop && inkBottom <= boxBottom;
    }

    private void planTranslation(Patch patch) {
        TextRegion region = patch.region;
        Rect box = region.bounds;
        if (patch.coverOnly) {
            planCoverOnly(patch);
            return;
        }
        BlockState state = patch.state;
        boolean freeze = patch.signature != null && patch.signature.equals(state.paintedKey)
                && ReadingFrame.samePresentation(state.paintedAt, drawSampleNanos);
        Fitted fitted = freeze ? state.paintedFit : patch.fitted;
        ReadingColumn.Span columnSpan = patch.column;
        boolean nativeCard = region.card != null && fitted.original == null;
        int horizontalShift = nativeCard ? box.left - patch.columnSourceLeft : 0;
        wideTextBox.set(columnSpan.left() + horizontalShift, box.top,
                columnSpan.right() + horizontalShift, box.bottom);
        // Translation placement uses the column limited to the original box. The wide
        // column stays on the plan for the mask only.
        int[] span = translationSpan(wideTextBox.left, wideTextBox.right, box.left, box.right);
        Rect textBox = translationTextBox;
        textBox.set(span[0], box.top, span[1], box.bottom);
        int bottom = box.bottom;
        int visibleBottom = region.clip == null ? usableScreen.bottom : Math.min(usableScreen.bottom, region.clip.bottom);
        int visibleTop = region.clip == null ? usableScreen.top : Math.max(usableScreen.top, region.clip.top);
        StaticLayout presentedLayout;
        int topInset = region.lines == null || fitted.original != null ? 0 : region.lines.topInset();
        // Layout height includes font descender and line spacing. Select by actual ink and
        // stable native paragraph height, not by how much happens to be on screen.
        int availableInk = Math.max(0, box.bottom - OriginalColumn.translationTop(box.top, topInset, region.lineHeight, 0));
        // Prefer compact/tiny/concise so glyphs stay inside the original text area.
        int excerptInk = inkHeight(fitted, fitted.excerpt);
        int variant = freeze && state.paintedVariant != 3 ? state.paintedVariant : fitted.original == null
                ? ReadingFrame.layoutVariant(availableInk, inkHeight(fitted, fitted.layout),
                        inkHeight(fitted, fitted.small), inkHeight(fitted, fitted.tiny), excerptInk)
                : 0;
        presentedLayout = switch (variant) {
            case 1 -> fitted.small != null ? fitted.small : fitted.layout;
            case 2 -> fitted.tiny != null ? fitted.tiny : fitted.small != null ? fitted.small : fitted.layout;
            case 3 -> fitted.excerpt != null ? fitted.excerpt : fitted.layout;
            default -> fitted.layout;
        };
        if (freeze && fitted != patch.fitted) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.WRAP_HELD, 1);

        int column = Math.max(0, textBox.width() - 2 * fitted.padding - presentedLayout.getWidth());
        int offset = region.alignment == CENTER ? column / 2 : region.alignment == RIGHT ? column : 0;
        int naturalTop = fitted.original != null ? box.top : OriginalColumn.translationTop(box.top, topInset,
                region.lineHeight, fitted.inkFor(presentedLayout));
        int prefix = fitted.original == null ? 0 : fitted.original.getHeight() + fitted.gap;
        int inkEnd = naturalTop + prefix + fitted.lastInkFor(presentedLayout);
        // Keep translation and mask inside the original text area; do not spill downward.
        bottom = box.bottom;

        boolean cardFits = true;
        if (nativeCard) {
            int gap = Math.max(1, Math.round(3 * density));
            int left = textBox.left + fitted.padding + offset;
            int right = left + presentedLayout.getWidth();
            int ceiling = region.card.bottom();
            int floor = ceiling - Math.min(gap, Math.max(0, ceiling - box.bottom));
            for (Rect other : surroundingText) floor = reserveCardBottom(left, right, box, floor, other, gap);
            for (Rect other : protectedAreas) floor = reserveCardBottom(left, right, box, floor, other, gap);
            for (Rect other : otherWindows) floor = reserveCardBottom(left, right, box, floor, other, gap);
            for (Patch other : onScreen) if (other != patch)
                floor = reserveCardBottom(left, right, box, floor, other.region.bounds, gap);
            bottom = Math.min(floor, Math.max(box.bottom, inkEnd));
            cardFits = region.card.left() <= left && right <= region.card.right()
                    && CardPlacement.fits(naturalTop + fitted.inkFor(presentedLayout), inkEnd, floor);
            if (!cardFits) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.NATIVE_CARD_NO_ROOM, 1);
        }
        int origin = ReadingFrame.translationOrigin(naturalTop + prefix, presentedLayout.getHeight(), box.top,
                box.bottom, visibleTop, visibleBottom, !nativeCard && !region.fromImage && fitted.original == null);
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
        plan.columnLeft = wideTextBox.left;
        plan.columnRight = wideTextBox.right;
        plan.textLeft = textBox.left;
        plan.textRight = textBox.right;
        plan.nativeCard = nativeCard;
        plan.active = !nativeCard || cardFits;
    }

    private static int reserveCardBottom(int left, int right, Rect source, int limit, Rect other, int gap) {
        return CardPlacement.reserveBottom(left, right, source.top, source.bottom, limit,
                other.left, other.top, other.right, other.bottom, gap);
    }

    private static int inkHeight(Fitted fit, StaticLayout layout) {
        return layout == null ? 0 : ReadingFrame.inkHeight(layout.getHeight(), fit.inkFor(layout), fit.lastInkFor(layout));
    }

    /** After the finger lifts, do not walk paragraph gaps while the eye is still judging the stop. */
    private boolean rhythmHeld(long now) {
        return settleStarted != 0 && now >= settleStarted && now - settleStarted < 220_000_000L;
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
            if (patch.coverOnly || plan.fit == null || plan.layout == null
                    || plan.nativeCard || region.fromImage || plan.fit.original != null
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
                if (shift != ParagraphRhythm.SEPARATE) {
                    // Gemini reply 4: 容器校验 + 动态容差，软跟随 vs 硬拦截
                    boolean sameContainer = previous.region.group != 0 && previous.region.group == patch.region.group;
                    JumpTolerance.Decision jump = JumpTolerance.decide(
                            sameContainer, true, shift, plan.pitch, box.height(), lastPredDeltaY,
                            plan.inkTop + shift >= plan.visibleTop - JumpTolerance.paragraphMarginPx(box.height())
                                    && plan.inkBottom + shift <= plan.visibleBottom + JumpTolerance.paragraphMarginPx(box.height()),
                            Integer.signum(shift) == 0 || Integer.signum(shift) == Integer.signum(Math.round(lastPredDeltaY)));
                    if (jump == JumpTolerance.Decision.HARD_BLOCK) {
                        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.CROSS_PARAGRAPH_JUMP_BLOCKED, 1);
                        shift = ParagraphRhythm.SEPARATE;
                    } else if (jump == JumpTolerance.Decision.SOFT_FOLLOW) {
                        int capped = JumpTolerance.softStep(0, shift, JumpTolerance.fastTolerancePx(plan.pitch, lastPredDeltaY));
                        shift = capped;
                    }
                }
                if (shift != ParagraphRhythm.SEPARATE
                        && !rhythmClear(previous, patch, shift, prior.run)) shift = ParagraphRhythm.SEPARATE;
                if (shift != ParagraphRhythm.SEPARATE) {
                    plan.run = prior.run;
                    patch.state.predecessorFromTop = previous.region.bounds.bottom - box.top;
                    patch.state.rhythmicTextHeight = plan.layout.getHeight();
                }
            }
            // While scrolling, and for a short hold after the finger lifts, keep the
            // Chinese on the mask. Easing the paragraph gap across those frames is the
            // creep that makes a stopped page look like it is still settling.
            boolean holdOnMask = moving || rhythmHeld(drawSampleNanos);
            int step = Math.max(8, plan.pitch / 2);
            int eased = ParagraphRhythm.weldedOffset(holdOnMask, patch.state.rhythmOffset, shift, step);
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
            int runDisp = plan.translationTop + shift - plan.baseTop;
            JumpTolerance.Decision runJump = JumpTolerance.decide(
                    true, true, runDisp, plan.pitch, nativeTail.height(), lastPredDeltaY,
                    plan.translationBottom + shift <= plan.visibleBottom, true);
            if (runJump == JumpTolerance.Decision.HARD_BLOCK) {
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.CROSS_PARAGRAPH_JUMP_BLOCKED, 1);
                return;
            }
            if (runJump == JumpTolerance.Decision.SOFT_FOLLOW) {
                shift = JumpTolerance.softStep(0, shift, JumpTolerance.fastTolerancePx(plan.pitch, lastPredDeltaY));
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
        clipNativeCard(canvas, patch.plan, region);
        Rect textBox = wideTextBox;
        // Translation glyphs stay inside the original text area. Rhythm may move text,
        // but the clip never opens above the original top or below the original bottom.
        int bottom = Math.min(box.bottom, effectiveTranslationClipBottom(patch.plan.bottom, patch.plan.paintBottom));
        int clipTop = Math.max(patch.plan.clipTop, box.top);
        // Glyphs are also clipped to the original left and right edges.
        int glyphLeft = Math.max(patch.plan.textLeft, box.left);
        int glyphRight = Math.min(patch.plan.textRight, box.right);
        textBox.set(patch.plan.columnLeft, clipTop, patch.plan.columnRight, bottom);
        canvas.clipRect(glyphLeft, clipTop, glyphRight, bottom);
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
        plan.paintBottom = readableBottom(plan);
        int limitBottom = plan.paintBottom;
        // Only this frame's final clip may veto the mask. The plan is reused across draws.
        if (clippedInsideOriginalIsIncomplete(patch, limitBottom)) return false;
        if (!ReadingFrame.hasVisibleTranslation(plan.inkTop, plan.inkBottom - plan.inkTop, limitTop, limitBottom))
            return false;
        // Common case: a text rect fully inside its clip and with no overlapping known UI
        // can skip the stronger canvas preflight. Use the latter at edges or occlusions.
        boolean inspect = plan.translationTop < limitTop || plan.translationBottom > limitBottom
                || plan.left < patch.region.bounds.left || plan.right > patch.region.bounds.right;
        for (Rect area : protectedAreas) if (touchesPlan(area, plan)) {
            if (plan.nativeCard || coversVisiblePlan(area, plan, limitTop, limitBottom)) return false;
            inspect = true;
        }
        for (Rect area : otherWindows) if (touchesPlan(area, plan)) {
            if (plan.nativeCard || coversVisiblePlan(area, plan, limitTop, limitBottom)) return false;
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
        clipReadableTranslation(canvas, plan);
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

    /** Gemini soft expansion: clip/draw bottom may exceed plan.bottom up to paintBottom. */
    static int effectiveTranslationClipBottom(int planBottom, int paintBottom) {
        return paintBottom > planBottom ? paintBottom : planBottom;
    }

    /** Clip bottom stays inside the planned original text area (no spill past planBottom). */
    static int softExpandedBottom(int planBottom, int visibleBottom, int translationBottom) {
        return Math.min(planBottom, visibleBottom);
    }

    /**
     * When the original area itself cuts the translation (not the viewport edge while scrolling),
     * the visible whole lines must form a complete sentence or clear clause. Otherwise the
     * translation is not drawn and the mask keeps the original covered.
     */
    private boolean clippedInsideOriginalIsIncomplete(Patch patch, int currentBottom) {
        DrawPlan plan = patch.plan;
        if (plan.layout == null || plan.fit == null || plan.fit.original != null || patch.region.fromImage) return false;
        Rect box = patch.region.bounds;
        int limit = Math.min(box.bottom, currentBottom);
        if (!ReadingFrame.needsLineCheck(box.bottom, plan.visibleBottom, limit,
                plan.inkBottom, plan.translationBottom)) return false;
        StaticLayout lines = plan.layout;
        String text = lines.getText().toString();
        int visibleEnd = 0;
        for (int line = 0; line < lines.getLineCount(); line++) {
            int lineBottom = plan.translationTop + lines.getLineBottom(line);
            int inkBottom = Math.min(lineBottom, plan.translationTop + plan.fit.lastInkFor(lines));
            if (lineBottom > limit && inkBottom > limit) break;
            visibleEnd = lines.getLineEnd(line);
        }
        if (visibleEnd <= 0) return true;
        String visible = text.substring(0, Math.min(visibleEnd, text.length()));
        return !TranslationExcerpt.visibleLinesAreComplete(text, visible);
    }

    private int readableBottom(DrawPlan plan) {
        int start = plan.translationTop, end = plan.translationBottom;
        // Gemini: 高度不足时允许适度扩展到视口底，按 viewport 软裁剪而非严格原节点高度
        int expanded = softExpandedBottom(plan.bottom, plan.visibleBottom, end);
        int available = obstacleTop(plan.left, start, plan.right, expanded);
        if (available <= start || available >= end || plan.layout.getLineCount() == 0)
            return ReadingFrame.paintBottom(start, end, available, start, start);
        int line = plan.layout.getLineForVertical(available - start - 1);
        return ReadingFrame.paintBottom(start, end, available,
                start + plan.layout.getLineTop(line), start + plan.layout.getLineBottom(line));
    }

    private static void clipReadableTranslation(Canvas canvas, DrawPlan plan) {
        if (plan.paintBottom < plan.translationBottom)
            canvas.clipRect(plan.left - 8, plan.top, plan.right + 8, plan.paintBottom);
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
        clipReadableTranslation(canvas, plan);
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
        if (didApply && plan.nativeCard) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.NATIVE_CARD_PAINTED, 1);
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
        boolean heightClipsInk = plan.inkTop < plan.clipTop || plan.inkBottom > plan.paintBottom;
        boolean widthClipsLayout = (clipFlags & 32) != 0 && !patch.complexClip
                && left >= usableScreen.left && plan.right <= usableScreen.right;
        if (viewportClipsInk) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.CLIP_VIEWPORT, 1);
        if (heightClipsInk) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.CLIP_LAYOUT_HEIGHT, 1);
        if (widthClipsLayout) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.CLIP_LAYOUT_WIDTH, 1);
        if (patch.complexClip) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.CLIP_OBSTRUCTION, 1);
        // Gemini: 按视口软裁剪；区分「挂载但被裁剪」与真正无法挂载
        boolean truncated = viewportClipsInk || heightClipsInk || (clipFlags & 32) != 0 || patch.complexClip || !didApply;
        if (didApply && truncated) {
            patch.state.lastApplyFailure = ApplyFailure.Reason.MOUNTED_BUT_CLIPPED;
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.APPLY_MOUNTED_CLIPPED, 1);
        }
        canvas.translate(plan.textLeft + fitted.padding, top);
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
            if (patch.usedEarly && patch.exactAt != 0 && patch.finalAt == patch.exactAt
                    && patch.state.earlyAt == patch.exactAt) {
                patch.state.earlyAt = 0;
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.ANCHOR_EARLY_PAINTED, 1);
            }
            if (patch.flowTop != Integer.MIN_VALUE && patch.flowTop == patch.region.bounds.top) {
                flowPainted++;
                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_DRAW_FOLLOW, 1);
            }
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
                | (patch.region.fromImage ? 8 : 0) | clipFlags
                | (moving && !patch.region.fromImage && state.motion.recovered() ? 1024 : 0);
        if (state.relocation) frameCorrected++;
        boolean blockChanged = frameApplied == 1 || state.relocation || last.mask != patch.mask
                || last.text != text || last.flags != flags
                || drawSampleNanos - state.eventAt > 250_000_000L;
        // Gemini: 平滑滚动时对高频 B 采样（每 8 帧），状态突变时记全量；不推进帧级 DiagSampling
        boolean emitBlock = blockChanged && (state.relocation || truncated || frameFailed > 0
                || (delta != Long.MIN_VALUE && Math.abs(delta) >= DiagSampling.SCROLL_ERROR_THRESHOLD_PX)
                || (frameId & (DiagSampling.SMOOTH_SAMPLE_EVERY - 1)) == 0);
        if (blockChanged) {
            if (emitBlock) {
                ScrollMotion.Row row = moving && !patch.region.fromImage ? state.motion : null;
                DIAG.positionedBlock(frameId, state.id, patch.region.bounds.top, delta, patch.mask, text, flags,
                        row == null ? Long.MIN_VALUE : row.originY(), row == null ? 0 : row.contentY(),
                        coordinates.overlayRect(), coordinates.viewportRect(), patch.region.group,
                        patch.region.clip == null ? 0 : packed(patch.region.clip));
            }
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
        int paintBottom;
        StaticLayout layout;
        Fitted fit;
        int variant, baseTop, columnLeft, columnRight, textLeft, textRight;
        int left, right, top, offset, bottom, visibleTop, visibleBottom, translationTop, translationBottom;
        int inkTop, inkBottom, pitch, clipTop, run;
        boolean active, tail, rhythmic, bottomAnchored, nativeCard;
    }
    private static final class Patch {
        final DrawPlan plan = new DrawPlan();
        final Rect visibleSource = new Rect();
        long exactAt, finalAt, flowAt;
        int flowTop;
        TextRegion baseRegion;
        TextRegion region;
        final Fitted fitted;
        final boolean coverOnly;
        Shader baseBackground;
        Shader background;
        final BlockState state;
        long trustedAt;
        final ReadingColumn.Span column;
        final int rightMaskExtension, columnSourceLeft;
        final PresentedKey signature;
        long mask;
        boolean complexClip, usedEarly;
        Patch(TextRegion region, Fitted fitted, Shader background, BlockState state, long trustedAt,
              ReadingColumn.Span column, int rightMaskExtension, PresentedKey signature) {
            this(region, fitted, background, state, trustedAt, column, rightMaskExtension, signature, false);
        }
        static Patch coverPending(TextRegion region, Shader background, BlockState state, long trustedAt,
                                  ReadingColumn.Span column, int rightMaskExtension) {
            return new Patch(region, null, background, state, trustedAt, column, rightMaskExtension, null, true);
        }
        private Patch(TextRegion region, Fitted fitted, Shader background, BlockState state, long trustedAt,
                      ReadingColumn.Span column, int rightMaskExtension, PresentedKey signature, boolean coverOnly) {
            this.baseRegion = region;
            this.region = region;
            this.fitted = fitted;
            this.coverOnly = coverOnly;
            this.baseBackground = background;
            this.background = background;
            this.state = state;
            this.trustedAt = trustedAt;
            this.column = column;
            this.rightMaskExtension = rightMaskExtension;
            this.columnSourceLeft = region.bounds.left;
            this.signature = signature;
        }
    }
}
