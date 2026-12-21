package com.qingyi.translator.service;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import com.qingyi.translator.capture.LanguageFilter;
import com.qingyi.translator.capture.SentinelConsensus;
import com.qingyi.translator.capture.TreeExtractor;
import com.qingyi.translator.capture.WindowPixelSampler;
import com.qingyi.translator.metrics.AcceptanceMetrics;
import com.qingyi.translator.model.ContainerTrack;
import com.qingyi.translator.model.DocumentBlock;
import com.qingyi.translator.model.MountedBlock;
import com.qingyi.translator.model.SceneState;
import com.qingyi.translator.model.VisualStyle;
import com.qingyi.translator.render.OverlayView;
import com.qingyi.translator.render.TypesettingEngine;
import com.qingyi.translator.tracking.MonotonicScrollFusion;
import com.qingyi.translator.translation.SettingsRepository;
import com.qingyi.translator.translation.TranslationCoordinator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 轻译无障碍核心编排服务：
 * 严格串联「内容抓取 -> 刚体容器单调跟踪 -> 原位排版渲染 -> 分层翻译引擎」四层，
 * 维护唯一权威不可变 SceneState，不做任何激进预测，绝不在滚动中隐藏已挂载译文。
 */
public final class QingyiAccessibilityService extends AccessibilityService
        implements SharedPreferences.OnSharedPreferenceChangeListener, ScreenCaptureService.MotionListener {

    private static volatile boolean connected = false;
    private static volatile Runnable statusObserver;

    public static boolean isConnected() {
        return connected;
    }

    public static void setStatusObserver(Runnable observer) {
        statusObserver = observer;
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final TreeExtractor treeExtractor = new TreeExtractor();
    private final WindowPixelSampler pixelSampler = new WindowPixelSampler();
    private final TypesettingEngine typesetter = new TypesettingEngine();
    private final ExecutorService scanExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService sentinelExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService pixelExecutor = Executors.newSingleThreadExecutor();

    private SettingsRepository settings;
    private TranslationCoordinator translator;
    private OverlayView overlayView;
    private TextRecognizer latinOcr;

    private int sceneEpoch = 1;
    private int activeWindowId = -1;
    private String activePackage = "";
    private Rect activeWindowBounds = new Rect(0, 0, 1080, 2400);
    private int primaryScrollContainerId = 0;

    private final Map<Integer, MonotonicScrollFusion> containerTrackers = new HashMap<>();
    private final Map<Integer, Rect> containerViewports = new HashMap<>();
    private List<Rect> staticChromeClipOuts = List.of();
    private List<Rect> upperWindowMasks = List.of();
    private List<TreeExtractor.SentinelProbe> activeSentinels = List.of();

    // 活跃文档块与已挂载译文块（一旦挂载，滚动中绝不退回英文）
    private final Map<String, DocumentBlock> discoveredBlocks = new LinkedHashMap<>();
    private final Map<String, MountedBlock> mountedBlocks = new LinkedHashMap<>();
    private final Map<String, VisualStyle> sampledStyles = new HashMap<>();

    // 织女 SentinelConsensus：每个容器已接受的哨兵批次时刻（含分歧拒止的批次，防止同批重放）
    private final Map<Integer, Long> consensusAcceptedAt = new HashMap<>();
    private int scrollReportFrame = 0;

    /** 一次哨兵 refresh 的原始读数，携带起止时刻供时间对齐。 */
    private record SentinelSample(SentinelConsensus.Reading reading, long tStart, long tEnd) {}

    private boolean scanScheduled = false;
    private boolean scanInFlight = false;
    private boolean sentinelProbeInFlight = false;
    private int lastEligibleVisibleCount = 0;
    private long lastScrollSignalUptimeMs = 0L;

    private final Runnable debouncedScanTask = () -> {
        scanScheduled = false;
        triggerStructuralScan();
    };

    private final Runnable settleCheckTask = this::onScrollSettleCheck;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        settings = new SettingsRepository(this);
        settings.registerListener(this);
        translator = new TranslationCoordinator(this, settings);
        try {
            latinOcr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
        } catch (Throwable ignored) {
        }
        attachOverlayWindow();
        ScreenCaptureService.setMotionListener(this);
        connected = true;
        notifyStatusChanged();
        scheduleStructuralScan(60L);
    }

    private void attachOverlayWindow() {
        if (overlayView != null) return;
        OverlayView view = new OverlayView(this, typesetter);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
        );
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.setTitle("QingyiInPlaceOverlay");
        if (Build.VERSION.SDK_INT >= 30) {
            lp.setFitInsetsTypes(0);
        }
        WindowManager wm = getSystemService(WindowManager.class);
        wm.addView(view, lp);
        overlayView = view;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || settings == null || !settings.isTranslationEnabled()) {
            clearSceneAndIncrementEpoch();
            return;
        }
        KeyguardManager km = getSystemService(KeyguardManager.class);
        if (km != null && km.isKeyguardLocked()) {
            clearSceneAndIncrementEpoch();
            return;
        }

        int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            scheduleStructuralScan(32L);
            return;
        }

        if (type == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            lastScrollSignalUptimeMs = SystemClock.uptimeMillis();
            long nowNanos = SystemClock.elapsedRealtimeNanos();
            if (primaryScrollContainerId != 0 && !ScreenCaptureService.isRunning()) {
                int dy = Build.VERSION.SDK_INT >= 28 ? event.getScrollDeltaY() : 0;
                if (dy != 0) {
                    MonotonicScrollFusion tracker = getOrCreateTracker(primaryScrollContainerId, nowNanos);
                    float before = tracker.currentScrollY();
                    int prevDir = tracker.activeDirection();
                    float after = tracker.onNativeScrollDelta(dy, nowNanos);
                    checkReboundInvariant(prevDir, before, after);
                    publishSceneSnapshot(nowNanos);
                }
            }
            triggerFastSentinelProbe();
            mainHandler.removeCallbacks(settleCheckTask);
            mainHandler.postDelayed(settleCheckTask, 140L);
            return;
        }

        if (type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            long idleSinceScroll = SystemClock.uptimeMillis() - lastScrollSignalUptimeMs;
            if (idleSinceScroll >= 130L) {
                scheduleStructuralScan(90L);
            }
        }
    }

    @Override
    public void onVisualMotion(long frameNanos, float containerScrollDeltaYPx, boolean sceneCut) {
        if (settings == null || !settings.isTranslationEnabled()) return;
        if (sceneCut) {
            clearSceneAndIncrementEpoch();
            scheduleStructuralScan(50L);
            return;
        }
        if (primaryScrollContainerId == 0) return;

        MonotonicScrollFusion tracker = getOrCreateTracker(primaryScrollContainerId, frameNanos);
        float before = tracker.currentScrollY();
        int prevDir = tracker.activeDirection();
        float after = tracker.onVisualStep(frameNanos, containerScrollDeltaYPx);
        checkReboundInvariant(prevDir, before, after);

        if (Math.abs(after - before) >= 0.25f) {
            lastScrollSignalUptimeMs = SystemClock.uptimeMillis();
            publishSceneSnapshot(frameNanos);
            triggerFastSentinelProbe();
            mainHandler.removeCallbacks(settleCheckTask);
            mainHandler.postDelayed(settleCheckTask, 130L);
        } else if (tracker.isSettled(frameNanos)) {
            publishSceneSnapshot(frameNanos);
        }
    }

    @Override
    public int[] queryExclusionMasksForFullScreenCapture() {
        return overlayView != null ? overlayView.latestDrawnScreenMaskRects() : new int[0];
    }

    @Override
    public int queryViewportTopPx() {
        Rect vp = containerViewports.get(primaryScrollContainerId);
        return vp != null ? vp.top : 120;
    }

    @Override
    public int queryViewportBottomPx() {
        Rect vp = containerViewports.get(primaryScrollContainerId);
        return vp != null ? vp.bottom : (activeWindowBounds.bottom - 120);
    }

    private void triggerFastSentinelProbe() {
        if (sentinelProbeInFlight || activeSentinels.isEmpty()) return;
        List<TreeExtractor.SentinelProbe> probes = activeSentinels;
        int epochSnapshot = sceneEpoch;
        sentinelProbeInFlight = true;

        sentinelExecutor.execute(() -> {
            List<SentinelSample> batch = new ArrayList<>(2);
            try {
                // 同一批读完全部哨兵（每容器最多 2 个），交给 SentinelConsensus 做分歧拒止，而不是只信第一个
                for (int i = 0; i < Math.min(4, probes.size()); i++) {
                    TreeExtractor.SentinelProbe probe = probes.get(i);
                    Rect containerClip = containerViewports.get(probe.containerId());
                    if (containerClip == null) continue;

                    long tStart = SystemClock.elapsedRealtimeNanos();
                    boolean ok = probe.node().refresh();
                    long tEnd = SystemClock.elapsedRealtimeNanos();
                    if (!ok || !probe.node().isVisibleToUser()) continue;

                    Rect box = new Rect();
                    probe.node().getBoundsInScreen(box);
                    // 撞上视口上下沿或高度变化的哨兵标记为 clipped，由 SentinelConsensus 剔除出投票
                    boolean clipped = box.top <= containerClip.top + 3
                            || box.bottom >= containerClip.bottom - 3
                            || Math.abs(box.height() - probe.unclippedHeight()) > 6;
                    batch.add(new SentinelSample(new SentinelConsensus.Reading(
                            probe.containerId(), probe.normalizedKey(), probe.docTop(), box.top,
                            true, clipped, false, tEnd), tStart, tEnd));
                }
            } catch (Throwable ignored) {
            } finally {
                mainHandler.post(() -> {
                    sentinelProbeInFlight = false;
                    if (!batch.isEmpty()) applySentinelBatchOnMain(epochSnapshot, batch);
                });
            }
        });
    }

    /**
     * 哨兵批次接线：
     * 1. 按容器交给 SentinelConsensus（织女）：分歧 >8px 整批拒止、过期剔除、截断不投票；
     * 2. 仅当共识通过时，把共识相位喂给 MonotonicScrollFusion（河鼓）做时间对齐与单调门控；
     * 3. 每条未截断读数写入 AcceptanceMetrics（心宿）的跟滚偏移与 scroll_report CSV 明细。
     */
    private void applySentinelBatchOnMain(int epoch, List<SentinelSample> batch) {
        if (epoch != sceneEpoch) return;
        long nowNanos = SystemClock.elapsedRealtimeNanos();

        Map<Integer, List<SentinelSample>> byContainer = new LinkedHashMap<>();
        for (SentinelSample s : batch) {
            byContainer.computeIfAbsent(s.reading().containerId(), k -> new ArrayList<>()).add(s);
        }

        boolean anyMoved = false;
        for (Map.Entry<Integer, List<SentinelSample>> entry : byContainer.entrySet()) {
            int cid = entry.getKey();
            List<SentinelSample> samples = entry.getValue();
            MonotonicScrollFusion tracker = getOrCreateTracker(cid, nowNanos);
            boolean settled = tracker.isSettled(nowNanos);
            float beforeY = tracker.currentScrollY();

            List<SentinelConsensus.Reading> readings = new ArrayList<>(samples.size());
            long batchStart = Long.MAX_VALUE;
            long batchEnd = Long.MIN_VALUE;
            boolean anyUnclipped = false;
            for (SentinelSample s : samples) {
                readings.add(s.reading());
                if (!s.reading().clipped()) {
                    anyUnclipped = true;
                    batchStart = Math.min(batchStart, s.tStart());
                    batchEnd = Math.max(batchEnd, s.tEnd());
                }
            }
            long sampleNanos = 0L;
            for (SentinelSample s : samples) sampleNanos = Math.max(sampleNanos, s.tEnd());

            SentinelConsensus.Phase phase = new SentinelConsensus.Phase(
                    cid, beforeY, consensusAcceptedAt.getOrDefault(cid, Long.MIN_VALUE));
            SentinelConsensus.Decision decision = SentinelConsensus.evaluate(phase, readings, sampleNanos);
            if (decision.consumed()) {
                // 含分歧拒止：仍推进已接受时刻，同一批过期数据不能再重放
                consensusAcceptedAt.put(cid, sampleNanos);
            }

            // 跟滚偏移指标：用修正前的实际绘制位置对比每条未截断哨兵（与共识结果无关，如实暴露偏差）
            int frame = ++scrollReportFrame;
            for (SentinelSample s : samples) {
                SentinelConsensus.Reading r = s.reading();
                if (r.clipped()) continue;
                float drawnTop = r.docTop() - beforeY;
                AcceptanceMetrics.INSTANCE.recordScrollOffsetSample(Math.abs(drawnTop - r.screenTop()), settled);
                AcceptanceMetrics.INSTANCE.recordScrollReportRow(
                        settled ? "settled" : "moving", frame,
                        "b" + Integer.toHexString(r.blockKey() == null ? 0 : r.blockKey().hashCode()),
                        (float) r.screenTop(), drawnTop, true, false, null, null);
            }

            boolean agreed = decision.consumed() && decision.splitRejected() == 0
                    && anyUnclipped && batchEnd >= batchStart;
            if (!agreed) continue;

            // 共识相位等价于 docTop=scrollY、screenTop=0 的单条读数，交由融合器做时间对齐与单调保护
            int prevDir = tracker.activeDirection();
            float afterY = tracker.onSentinelMeasured(
                    Math.round(decision.scrollY()), 0, batchStart, batchEnd, nowNanos);
            checkReboundInvariant(prevDir, beforeY, afterY);
            if (Math.abs(afterY - beforeY) >= 0.4f) anyMoved = true;
        }

        if (anyMoved) {
            publishSceneSnapshot(nowNanos);
        }
    }

    private void onScrollSettleCheck() {
        long nowNanos = SystemClock.elapsedRealtimeNanos();
        for (MonotonicScrollFusion tracker : containerTrackers.values()) {
            tracker.notifyIdleCheck(nowNanos);
        }
        publishSceneSnapshot(nowNanos);
        scheduleStructuralScan(20L);
    }

    private void scheduleStructuralScan(long delayMs) {
        if (scanScheduled) return;
        scanScheduled = true;
        mainHandler.postDelayed(debouncedScanTask, delayMs);
    }

    private void triggerStructuralScan() {
        if (scanInFlight || settings == null || !settings.isTranslationEnabled()) return;
        scanInFlight = true;

        DisplayMetrics dm = getResources().getDisplayMetrics();
        int sw = dm.widthPixels;
        int sh = dm.heightPixels;
        Map<Integer, Float> scrollSnapshot = new HashMap<>();
        for (Map.Entry<Integer, MonotonicScrollFusion> e : containerTrackers.entrySet()) {
            scrollSnapshot.put(e.getKey(), e.getValue().currentScrollY());
        }
        var excludedPkgs = settings.getExcludedPackages();

        scanExecutor.execute(() -> {
            TreeExtractor.ExtractionResult result;
            try {
                result = treeExtractor.extract(
                        getWindows(), getRootInActiveWindow(),
                        scrollSnapshot, excludedPkgs, sw, sh,
                        SystemClock.elapsedRealtimeNanos()
                );
            } catch (Throwable t) {
                result = null;
            }
            TreeExtractor.ExtractionResult finalRes = result;
            mainHandler.post(() -> {
                scanInFlight = false;
                if (finalRes != null) {
                    applyExtractionResult(finalRes);
                }
            });
        });
    }

    private void applyExtractionResult(TreeExtractor.ExtractionResult res) {
        if (res.sensitiveScreenBlocked() || res.windowId() < 0) {
            if (! res.packageName().equals("com.qingyi.translator")) {
                clearSceneAndIncrementEpoch();
            }
            return;
        }

        long nowNanos = SystemClock.elapsedRealtimeNanos();
        if (res.windowId() != activeWindowId || !res.packageName().equals(activePackage)) {
            clearSceneAndIncrementEpoch();
            activeWindowId = res.windowId();
            activePackage = res.packageName();
        }

        activeWindowBounds = new Rect(res.windowBounds());
        upperWindowMasks = res.upperWindowMasks();
        staticChromeClipOuts = res.staticChromeClipOuts();
        recycleSentinels(activeSentinels);
        activeSentinels = res.sentinels();

        containerViewports.clear();
        containerViewports.putAll(res.containerViewports());

        // 选择面积最大的滚动容器作为主跟滚容器
        int bestCid = 0;
        int bestArea = 0;
        for (Map.Entry<Integer, Rect> e : containerViewports.entrySet()) {
            if (e.getKey() == 0) continue;
            int area = e.getValue().width() * e.getValue().height();
            if (area > bestArea) {
                bestArea = area;
                bestCid = e.getKey();
            }
            getOrCreateTracker(e.getKey(), nowNanos);
        }
        primaryScrollContainerId = bestCid;

        // 清理已滑出保留视界（>1.6 屏）的旧挂载块，以及静止态下同位置文本实质变更的旧块
        pruneOutdatedMountedBlocks(res.discoveredBlocks());

        List<DocumentBlock> missingTranslation = new ArrayList<>();
        lastEligibleVisibleCount = res.discoveredBlocks().size();

        for (DocumentBlock block : res.discoveredBlocks()) {
            discoveredBlocks.put(block.blockId(), block);
            if (mountedBlocks.containsKey(block.blockId())) continue;

            String instant = translator.lookupInstant(block.normalizedKey());
            if (instant != null) {
                tryMountBlock(block, instant, nowNanos);
            } else {
                missingTranslation.add(block);
            }
        }

        // 在 Android 14+ 静止态异步获取无遮挡原窗口画面，用于精准背景配色更新与无节点图文 OCR 补盲
        boolean isIdle = (SystemClock.uptimeMillis() - lastScrollSignalUptimeMs) >= 180L;
        if (isIdle) {
            requestUnoccludedWindowSampling(activeWindowId, sceneEpoch);
            int completeVisible = countMountedVisibleBlocks();
            AcceptanceMetrics.INSTANCE.recordSettledCompleteness(lastEligibleVisibleCount, completeVisible);
        }

        publishSceneSnapshot(nowNanos);

        if (!missingTranslation.isEmpty()) {
            int epochForBatch = sceneEpoch;
            translator.requestBatch(activePackage, missingTranslation,
                    (normKey, zhText) -> onTranslationArrived(epochForBatch, normKey, zhText));
        }
    }

    private void onTranslationArrived(int epoch, String normalizedKey, String translatedText) {
        if (epoch != sceneEpoch) return;
        long nowNanos = SystemClock.elapsedRealtimeNanos();
        boolean mountedAny = false;
        for (DocumentBlock block : discoveredBlocks.values()) {
            if (block.normalizedKey().equals(normalizedKey) && !mountedBlocks.containsKey(block.blockId())) {
                if (tryMountBlock(block, translatedText, nowNanos)) {
                    mountedAny = true;
                }
            }
        }
        if (mountedAny) {
            int completeVisible = countMountedVisibleBlocks();
            AcceptanceMetrics.INSTANCE.recordSettledCompleteness(lastEligibleVisibleCount, completeVisible);
            publishSceneSnapshot(nowNanos);
        }
    }

    private boolean tryMountBlock(DocumentBlock block, String translatedText, long nowNanos) {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        boolean darkHint = isSystemNightMode();
        float estSize = Math.max(12f * dm.scaledDensity,
                (block.docHeight() / (float) Math.max(1, block.estimatedLineCount())) * 0.68f);
        VisualStyle style = sampledStyles.getOrDefault(
                block.blockId(),
                darkHint ? VisualStyle.fallbackDark(estSize, dm.density) : VisualStyle.fallbackLight(estSize, dm.density)
        );
        TypesettingEngine.BakedLayout baked = typesetter.typeset(
                block, translatedText, style, dm.density, dm.scaledDensity, nowNanos);
        if (baked == null) return false;
        mountedBlocks.put(block.blockId(), baked.mountedBlock());
        return true;
    }

    private void requestUnoccludedWindowSampling(int winId, int expectedEpoch) {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        boolean darkHint = isSystemNightMode();
        Rect winBoundsCopy = new Rect(activeWindowBounds);

        pixelSampler.requestUnoccludedWindowFrame(this, winId, pixelExecutor, frame -> {
            Bitmap bmp = frame.softwareBitmap();
            if (bmp == null) return;
            mainHandler.post(() -> {
                if (expectedEpoch != sceneEpoch || winId != activeWindowId) {
                    bmp.recycle();
                    return;
                }
                updateStylesAndRunIdleOcr(bmp, winBoundsCopy, darkHint, dm, expectedEpoch);
            });
        });
    }

    private void updateStylesAndRunIdleOcr(
            Bitmap bmp,
            Rect winBounds,
            boolean darkHint,
            DisplayMetrics dm,
            int expectedEpoch
    ) {
        long nowNanos = SystemClock.elapsedRealtimeNanos();
        boolean updatedAnyStyle = false;
        Rect screenRect = new Rect();
        List<Rect> existingNodeRects = new ArrayList<>();

        for (DocumentBlock b : discoveredBlocks.values()) {
            MonotonicScrollFusion tr = containerTrackers.get(b.containerId());
            float sy = tr != null ? tr.currentScrollY() : 0f;
            b.mapToScreen(0f, sy, screenRect);
            existingNodeRects.add(new Rect(screenRect));

            if (!sampledStyles.containsKey(b.blockId()) && Rect.intersects(screenRect, winBounds)) {
                float estSize = Math.max(12f * dm.scaledDensity,
                        (b.docHeight() / (float) Math.max(1, b.estimatedLineCount())) * 0.68f);
                VisualStyle sampled = WindowPixelSampler.sampleStyle(
                        bmp, screenRect, winBounds, darkHint, estSize, dm.density);
                sampledStyles.put(b.blockId(), sampled);
                MountedBlock existingMounted = mountedBlocks.get(b.blockId());
                if (existingMounted != null) {
                    TypesettingEngine.BakedLayout rebaked = typesetter.typeset(
                            b, existingMounted.translatedText(), sampled, dm.density, dm.scaledDensity, nowNanos);
                    if (rebaked != null) {
                        mountedBlocks.put(b.blockId(), rebaked.mountedBlock());
                        updatedAnyStyle = true;
                    }
                }
            }
        }

        if (updatedAnyStyle) {
            publishSceneSnapshot(nowNanos);
        }

        // 静止态局部 OCR：仅补充无障碍未覆盖的纯图片/自绘画布外文，并注册进同一滚动容器刚体同滚！
        if (settings.isIdleOcrEnabled() && latinOcr != null) {
            try {
                InputImage image = InputImage.fromBitmap(bmp, 0);
                latinOcr.process(image)
                        .addOnSuccessListener(visionText -> {
                            onOcrCompleted(expectedEpoch, visionText, bmp, winBounds, existingNodeRects, darkHint, dm);
                            bmp.recycle();
                        })
                        .addOnFailureListener(e -> bmp.recycle());
                return;
            } catch (Throwable ignored) {
            }
        }
        bmp.recycle();
    }

    private void onOcrCompleted(
            int expectedEpoch,
            Text visionText,
            Bitmap bmp,
            Rect winBounds,
            List<Rect> coveredByNodes,
            boolean darkHint,
            DisplayMetrics dm
    ) {
        if (expectedEpoch != sceneEpoch || visionText == null) return;
        long nowNanos = SystemClock.elapsedRealtimeNanos();
        int targetCid = primaryScrollContainerId;
        MonotonicScrollFusion tracker = containerTrackers.get(targetCid);
        float sy = tracker != null ? tracker.currentScrollY() : 0f;
        Rect targetViewport = containerViewports.getOrDefault(targetCid, winBounds);

        float scaleX = winBounds.width() / (float) Math.max(1, bmp.getWidth());
        float scaleY = winBounds.height() / (float) Math.max(1, bmp.getHeight());
        List<DocumentBlock> newOcrBlocks = new ArrayList<>();

        for (Text.TextBlock tb : visionText.getTextBlocks()) {
            Rect bb = tb.getBoundingBox();
            if (bb == null || bb.width() < 24 || bb.height() < 16) continue;
            String norm = LanguageFilter.normalizeKey(tb.getText());
            if (!LanguageFilter.shouldTranslate(norm)) continue;

            Rect screenBox = new Rect(
                    winBounds.left + Math.round(bb.left * scaleX),
                    winBounds.top + Math.round(bb.top * scaleY),
                    winBounds.left + Math.round(bb.right * scaleX),
                    winBounds.top + Math.round(bb.bottom * scaleY)
            );
            if (!targetViewport.contains(screenBox)) continue;

            boolean overlapsAccessibility = false;
            for (Rect nr : coveredByNodes) {
                if (Rect.intersects(screenBox, nr)) {
                    overlapsAccessibility = true;
                    break;
                }
            }
            if (overlapsAccessibility) continue;

            int docTop = screenBox.top + Math.round(sy);
            int docBottom = screenBox.bottom + Math.round(sy);
            int lines = Math.max(1, tb.getLines().size());
            String blockId = activeWindowId + ":ocr:" + targetCid + ":" + norm.hashCode() + ":" + (docTop / 32);
            if (mountedBlocks.containsKey(blockId)) continue;

            DocumentBlock ocrDoc = new DocumentBlock(
                    blockId, activeWindowId, targetCid, norm.hashCode(),
                    tb.getText(), norm,
                    screenBox.left, docTop, screenBox.right, docBottom,
                    screenBox.width(), screenBox.height() + 24, lines,
                    false, true, nowNanos
            );
            float estSize = Math.max(12f * dm.scaledDensity, (screenBox.height() / (float) lines) * 0.7f);
            sampledStyles.put(blockId, WindowPixelSampler.sampleStyle(
                    bmp, screenBox, winBounds, darkHint, estSize, dm.density));
            discoveredBlocks.put(blockId, ocrDoc);

            String instant = translator.lookupInstant(norm);
            if (instant != null) {
                tryMountBlock(ocrDoc, instant, nowNanos);
            } else {
                newOcrBlocks.add(ocrDoc);
            }
        }

        publishSceneSnapshot(nowNanos);
        if (!newOcrBlocks.isEmpty()) {
            translator.requestBatch(activePackage, newOcrBlocks,
                    (k, zh) -> onTranslationArrived(expectedEpoch, k, zh));
        }
    }

    private void pruneOutdatedMountedBlocks(List<DocumentBlock> freshVisible) {
        int horizonPx = Math.max(2400, activeWindowBounds.height() * 3 / 2);
        Rect tempScreen = new Rect();

        Iterator<Map.Entry<String, MountedBlock>> it = mountedBlocks.entrySet().iterator();
        while (it.hasNext()) {
            MountedBlock mb = it.next().getValue();
            DocumentBlock db = mb.block();
            MonotonicScrollFusion tr = containerTrackers.get(db.containerId());
            float sy = tr != null ? tr.currentScrollY() : 0f;
            db.mapToScreen(0f, sy, tempScreen);

            // 1. 滑出 1.5 屏保留视界后卸载渲染图元（L0 译文缓存仍永久保留，回滑首帧秒出）
            if (tempScreen.bottom < activeWindowBounds.top - horizonPx
                    || tempScreen.top > activeWindowBounds.bottom + horizonPx) {
                it.remove();
                discoveredBlocks.remove(db.blockId());
                continue;
            }

            // 2. 静止态下同一控件位置文本发生实质刷新（如点击展开、计数更新）时替换旧译文
            for (DocumentBlock fresh : freshVisible) {
                if (fresh.containerId() == db.containerId()
                        && Math.abs(fresh.docTop() - db.docTop()) <= 10
                        && Math.abs(fresh.docLeft() - db.docLeft()) <= 16
                        && !fresh.normalizedKey().equals(db.normalizedKey())) {
                    it.remove();
                    discoveredBlocks.remove(db.blockId());
                    break;
                }
            }
        }
    }

    private int countMountedVisibleBlocks() {
        int count = 0;
        Rect s = new Rect();
        for (MountedBlock mb : mountedBlocks.values()) {
            DocumentBlock db = mb.block();
            ContainerTrack vpTrack = null;
            Rect vp = containerViewports.getOrDefault(db.containerId(), activeWindowBounds);
            MonotonicScrollFusion tr = containerTrackers.get(db.containerId());
            db.mapToScreen(0f, tr != null ? tr.currentScrollY() : 0f, s);
            if (Rect.intersects(s, vp)) count++;
        }
        return count;
    }

    private void publishSceneSnapshot(long nowNanos) {
        if (overlayView == null) return;
        Map<Integer, ContainerTrack> tracks = new HashMap<>();
        tracks.put(0, ContainerTrack.staticRoot(activeWindowBounds, staticChromeClipOuts, nowNanos));
        for (Map.Entry<Integer, Rect> e : containerViewports.entrySet()) {
            int cid = e.getKey();
            if (cid == 0) continue;
            MonotonicScrollFusion tr = getOrCreateTracker(cid, nowNanos);
            tracks.put(cid, new ContainerTrack(
                    cid, e.getValue(), staticChromeClipOuts,
                    0f, tr.currentScrollY(), tr.activeDirection(),
                    tr.isSettled(nowNanos), nowNanos
            ));
        }

        SceneState snapshot = new SceneState(
                sceneEpoch, activeWindowId, activePackage, isSystemNightMode(),
                tracks, new ArrayList<>(mountedBlocks.values()),
                upperWindowMasks, lastEligibleVisibleCount, nowNanos
        );
        overlayView.submitScene(snapshot);
    }

    private void clearSceneAndIncrementEpoch() {
        sceneEpoch++;
        activeWindowId = -1;
        activePackage = "";
        primaryScrollContainerId = 0;
        containerTrackers.clear();
        containerViewports.clear();
        discoveredBlocks.clear();
        mountedBlocks.clear();
        sampledStyles.clear();
        consensusAcceptedAt.clear();
        recycleSentinels(activeSentinels);
        activeSentinels = List.of();
        if (overlayView != null) {
            overlayView.submitScene(SceneState.empty());
        }
    }

    private MonotonicScrollFusion getOrCreateTracker(int cid, long nowNanos) {
        return containerTrackers.computeIfAbsent(cid, k -> {
            MonotonicScrollFusion f = new MonotonicScrollFusion();
            f.reset(nowNanos);
            return f;
        });
    }

    private static void checkReboundInvariant(int prevDirection, float beforeY, float afterY) {
        float step = afterY - beforeY;
        if (prevDirection > 0 && step < -0.5f) {
            AcceptanceMetrics.INSTANCE.recordReboundViolation();
        } else if (prevDirection < 0 && step > 0.5f) {
            AcceptanceMetrics.INSTANCE.recordReboundViolation();
        }
    }

    private static void recycleSentinels(List<TreeExtractor.SentinelProbe> list) {
        if (list == null) return;
        for (TreeExtractor.SentinelProbe p : list) {
            try {
                if (p.node() != null) p.node().recycle();
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean isSystemNightMode() {
        int mask = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mask == Configuration.UI_MODE_NIGHT_YES;
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
        if (settings != null && !settings.isTranslationEnabled()) {
            clearSceneAndIncrementEpoch();
        } else {
            scheduleStructuralScan(30L);
        }
    }

    @Override
    public void onInterrupt() {
        clearSceneAndIncrementEpoch();
    }

    @Override
    public void onDestroy() {
        connected = false;
        notifyStatusChanged();
        ScreenCaptureService.setMotionListener(null);
        if (settings != null) settings.unregisterListener(this);
        if (translator != null) translator.shutdown();
        if (latinOcr != null) latinOcr.close();
        scanExecutor.shutdownNow();
        sentinelExecutor.shutdownNow();
        pixelExecutor.shutdownNow();
        if (overlayView != null) {
            try {
                getSystemService(WindowManager.class).removeView(overlayView);
            } catch (Throwable ignored) {
            }
            overlayView = null;
        }
        super.onDestroy();
    }

    private static void notifyStatusChanged() {
        Runnable obs = statusObserver;
        if (obs != null) {
            new Handler(Looper.getMainLooper()).post(obs);
        }
    }
}
