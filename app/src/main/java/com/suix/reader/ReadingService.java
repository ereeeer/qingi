package com.suix.reader;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognizer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ReadingService extends AccessibilityService
        implements SharedPreferences.OnSharedPreferenceChangeListener, TranslationEngine.Listener {
    private static final DiagnosticsRecorder DIAG = DiagnosticsRecorder.INSTANCE;
    private static final int MOVING_SCAN_INTERVAL_MS = 76;
    private static final int ANCHORS_PER_READ = 12;
    private static final int MAX_MOVING_SCAN_AGE_MS = 140;
    private boolean webWindow;
    private long visualMotionAt;
    private final Runnable screenMotion = this::screenMotionObserved;

    private void screenMotionObserved() {
        if (!isActive() || windowId < 0 || secureWindow == windowId || visible.isEmpty()
                || Build.VERSION.SDK_INT >= 34 && verifiedWindow != windowId) return;
        DIAG.screenMotionHint();
        visualMotionAt = SystemClock.uptimeMillis();
        requestAnchors(0);
    }
    private long nextDiagnosticDisplayCheck;
    private int diagnosticDisplayHz;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = this::scan;
    private final TranslationEngine translator = TranslationEngine.INSTANCE;
    private final ExecutorService images = Executors.newSingleThreadExecutor();
    private final ExecutorService treeReader = Executors.newSingleThreadExecutor();
    private final ExecutorService anchorReader = Executors.newSingleThreadExecutor();
    private final ExecutorService paragraphReader = Executors.newSingleThreadExecutor();
    private final ExecutorService scrollReader = Executors.newFixedThreadPool(2);
    private final Runnable originTick = this::readGroupOrigin;
    private boolean originScheduled, readingOrigin;
    private int movingGroup;
    private AccessibilityEvent pendingScrollEvent;
    private boolean resolvingScroll;
    private final Runnable anchorTick = this::readAnchors;
    private SharedPreferences settings;
    private boolean readingTree;
    private volatile int windowEpoch;
    private final android.util.LruCache<GlyphKey, GlyphShape> glyphShapes = new android.util.LruCache<>(180);
    private boolean renderQueued;
    private final Runnable renderCached = this::renderAfterQueue;
    private List<Rect> protectedAreas = Collections.emptyList();
    private List<Rect> accessibleTextAreas = Collections.emptyList();
    private List<AreaPlacement> sceneAreas = Collections.emptyList();
    private final Map<String, TextRecognizer> recognizers = new HashMap<>();
    private final Map<String, TextRegion> styleCache = new HashMap<>();
    private List<TextRegion> visible = Collections.emptyList();
    private final Map<RegionKey, LiveAnchor> anchors = new LinkedHashMap<>();
    private final Map<Integer, ScrollMath.Shift> groupOrigins = new HashMap<>();
    private final Map<Integer, Long> groupSampleTimes = new HashMap<>();
    private final Map<Integer, Rect> groupClips = new HashMap<>();
    private final Map<Integer, Long> clipSampleTimes = new HashMap<>();
    private boolean readingParagraphs;
    private int responsiveBatchGroup;
    private final Map<Integer, Long> batchRetryAt = new HashMap<>();
    private final Map<Integer, ScrollMath.VerticalScroll> verticalScrolls = new HashMap<>();
    private final Map<Integer, NativeOrigin> nativeOrigins = new HashMap<>();
    private boolean readingAnchors, anchorScheduled;
    private int anchorCursor, contentRevision, remainingAtRest;
    private long lastAnchorRead, nextAnchorRead, lastGeometryReport;
    private List<String> upcomingText = Collections.emptyList();
    private List<TextRegion> imageText = Collections.emptyList();
    private WindowManager windowManager;
    private ScrollGroups groups;
    private FloatingControl control;
    private ReadingOverlay overlay;
    private Rect viewport = new Rect();
    private String currentPackage = "";
    private int windowId = -1;
    private int scene;
    private int secureWindow = -1;
    private int verifiedWindow = -1;
    private long lastOcr;
    private final Map<String, Long> imageFingerprints = new HashMap<>();
    private volatile long lastMotion;
    private int scrollSequence;
    private final Runnable settleScroll = this::finishScroll;
    private long lastCapture;
    private long nextScan;
    private long lastNativeScan;
    private boolean visualDirty;
    private boolean capturing;
    private boolean scheduled;
    private boolean destroyed;

    private final Runnable reportTick = new Runnable() {
        @Override public void run() {
            ReadingReports.checkpoint(ReadingService.this, false);
            handler.postDelayed(this, 5000);
        }
    };

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        ScreenShareService.motionDetected = screenMotion;
        windowManager = getSystemService(WindowManager.class);
        if (groups == null) groups = new ScrollGroups();
        if (control == null) control = new FloatingControl(this, windowManager);
        settings = SettingsStore.prefs(this);
        syncControl();
        settings.registerOnSharedPreferenceChangeListener(this);
        translator.addListener(this);
        getSharedPreferences("report-state", MODE_PRIVATE).edit().putLong("connected", System.currentTimeMillis()).apply();
        recordWindow(DiagnosticsRecorder.Window.SERVICE_CONNECTED);
        handler.removeCallbacks(reportTick);
        handler.postDelayed(reportTick, 5000);
        schedule(0, true);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (windowManager == null) return;
        int eventType = event.getEventType();
        if (eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START
                || eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_END) {
            if (groups != null && isActive()) groups.touchInteraction(
                    eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START, SystemClock.uptimeMillis());
            return;
        }
        if (!isActive()) {
            if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) syncControl();
            return;
        }
        CharSequence owner = event.getPackageName();
        if (getPackageName().contentEquals(owner == null ? "" : owner)) {
            if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) schedule(30, true);
            return;
        }
        int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            if (event.getWindowId() != windowId) {
                schedule(20, true);
                return;
            }
            lastMotion = SystemClock.uptimeMillis();
            scrollSequence++;
            followAbsoluteScroll(event);
            handler.removeCallbacks(settleScroll);
            handler.postAtTime(settleScroll, lastMotion + ScrollMath.SETTLE_MS);
            scene++;
            visualDirty = true;
            updateScrollDiagnostics(lastMotion);
            groups.scrolling(lastMotion);
            requestOrigin(0);
            requestAnchors(0);
            if (!imageText.isEmpty()) {
                // A screenshot has no live source node to anchor its text after the page moves.
                imageText = Collections.emptyList();
                imageFingerprints.clear();
                render();
            }
            schedule(Math.max(12, MOVING_SCAN_INTERVAL_MS - (lastMotion - lastNativeScan)), true);
        } else if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            syncControl();
            if (windowId >= 0 && event.getWindowId() != windowId && owner != null
                    && !currentPackage.contentEquals(owner)) clearScene();
            schedule(16, true);
        } else if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            if (event.getWindowId() == windowId && Build.VERSION.SDK_INT >= 28) {
                int flags = event.getWindowChanges();
                if ((flags & AccessibilityEvent.WINDOWS_CHANGE_REMOVED) != 0) clearScene();
                else if ((flags & AccessibilityEvent.WINDOWS_CHANGE_BOUNDS) != 0 && !viewport.isEmpty()
                        && windowBoundsChanged()) {
                    clearWindowGeometry();
                }
            }
            schedule(20, true);
        } else if (event.getWindowId() == windowId) {
            if (type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                    || (event.getContentChangeTypes() & AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT) != 0) {
                scene++;
                contentRevision++;
                verticalScrolls.clear();
            }
            visualDirty = true;
            requestAnchors(0);
            schedule(45, true);
        }
    }

    private boolean windowBoundsChanged() {
        // Bounds notifications can be coalesced. Keep verified covers if the reported window
        // already has exactly the bounds in use, including its screen origin.
        try {
            for (AccessibilityWindowInfo window : getWindows()) {
                if (window.getId() != windowId) continue;
                Rect reported = new Rect();
                window.getBoundsInScreen(reported);
                return !viewport.equals(reported);
            }
        } catch (RuntimeException ignored) {
            // The window may have disappeared before the notification arrived.
        }
        return true;
    }

    @Override public void onInterrupt() {
        recordWindow(DiagnosticsRecorder.Window.SERVICE_INTERRUPTED);
        clearScene();
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        recordWindow(DiagnosticsRecorder.Window.CONFIGURATION_CHANGED);
        nextDiagnosticDisplayCheck = 0;
        if (control != null) control.adjust();
        clearScene();
        schedule(0, true);
    }

    @Override public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
        if (SettingsStore.ACTIVE.equals(key)) {
            ReadingReports.checkpoint(this, true);
            if (!isActive()) stopService(new android.content.Intent(this, ScreenShareService.class));
            recordWindow(isActive() ? DiagnosticsRecorder.Window.RESUMED
                    : DiagnosticsRecorder.Window.PAUSED);
        } else if (SettingsStore.SOURCE.equals(key) || SettingsStore.TARGET.equals(key)) {
            recordWindow(DiagnosticsRecorder.Window.LANG_CHANGED);
        } else if (SettingsStore.FONT_SCALE.equals(key)) {
            recordWindow(DiagnosticsRecorder.Window.FONT_SCALE_CHANGED);
        } else if (SettingsStore.ONLINE.equals(key)) {
            recordWindow(DiagnosticsRecorder.Window.MODE_CHANGED);
        } else if (SettingsStore.OCR.equals(key)) {
            recordWindow(DiagnosticsRecorder.Window.OCR_CHANGED);
        } else if (SettingsStore.COMPARE.equals(key)) {
            recordWindow(DiagnosticsRecorder.Window.COMPARE_CHANGED);
        }
        if (SettingsStore.BALL.equals(key) || SettingsStore.ACTIVE.equals(key)) syncControl();
        if (SettingsStore.BALL.equals(key) || key != null && key.startsWith("ball_position")) return;
        if (SettingsStore.COMPARE.equals(key)) {
            boolean hadOverlay = overlay != null;
            detachOverlay();
            if (hadOverlay) prepareOverlay();
            render();
            return;
        }
        if (SettingsStore.FONT_SCALE.equals(key)) {
            render();
            return;
        }
        clearScene();
        if (overlay != null && !isActive()) detachOverlay();
        schedule(0, true);
    }

    @Override public void engineChanged() {
        scheduleRender();
    }

    private void renderAfterQueue() {
        renderQueued = false;
        if (!destroyed) render();
    }

    private void scheduleRender() {
        if (destroyed || renderQueued) return;
        renderQueued = true;
        if (overlay != null) overlay.postOnAnimation(renderCached);
        else handler.post(renderCached);
    }

    @Override public void onDestroy() {
        recordWindow(DiagnosticsRecorder.Window.SERVICE_DESTROYED);
        ReadingReports.checkpoint(this, true);
        destroyed = true;
        if (ScreenShareService.motionDetected == screenMotion) {
            ScreenShareService.motionDetected = null;
            stopService(new android.content.Intent(this, ScreenShareService.class));
        }
        handler.removeCallbacksAndMessages(null);
        if (settings != null) settings.unregisterOnSharedPreferenceChangeListener(this);
        translator.removeListener(this);
        translator.stopOnline();
        if (control != null) control.hide();
        if (groups != null) groups.clear();
        detachOverlay();
        images.shutdown();
        treeReader.shutdownNow();
        anchorReader.shutdownNow();
        paragraphReader.shutdownNow();
        scrollReader.shutdownNow();
        for (TextRecognizer recognizer : recognizers.values()) recognizer.close();
        super.onDestroy();
    }

    private void recordWindow(DiagnosticsRecorder.Window event) {
        DIAG.window(event, webWindow, Build.VERSION.SDK_INT);
    }

    private void updateScrollDiagnostics(long now) {
        int overlayHz = overlay == null ? 0 : overlay.diagnosticRefreshHz();
        if (overlayHz > 0) diagnosticDisplayHz = overlayHz;
        else if (now >= nextDiagnosticDisplayCheck) {
            diagnosticDisplayHz = Math.round(windowManager.getDefaultDisplay().getRefreshRate());
            nextDiagnosticDisplayCheck = now + 1000;
        }
        groups.diagnosticsSettings(diagnosticDisplayHz);
    }

    private void schedule(long delay, boolean urgent) {
        if (destroyed) return;
        long due = SystemClock.uptimeMillis() + delay;
        if (scheduled) {
            if (!urgent || due >= nextScan) return;
            handler.removeCallbacks(tick);
        }
        nextScan = due;
        scheduled = true;
        handler.postAtTime(tick, due);
    }

    private boolean isActive() {
        return !destroyed && settings != null && settings.getBoolean(SettingsStore.ACTIVE, false);
    }

    private boolean unlocked() {
        return getSystemService(PowerManager.class).isInteractive()
                && !getSystemService(KeyguardManager.class).isKeyguardLocked();
    }

    private void syncControl() {
        syncControl(unlocked());
    }

    private void syncControl(boolean unlocked) {
        if (control == null) return;
        if (SettingsStore.ball(this) && unlocked && (secureWindow < 0 || secureWindow != windowId)) control.show();
        else control.hide();
    }

    private static boolean webClass(CharSequence name) {
        if (name == null) return false;
        String value = name.toString().toLowerCase(java.util.Locale.ROOT);
        return value.contains("webview") || value.contains("webarea");
    }

    private void scan() {
        scheduled = false;
        if (destroyed || windowManager == null) return;
        boolean unlocked = unlocked();
        syncControl(unlocked);
        if (!isActive()) {
            groups.reportIdle(SystemClock.uptimeMillis());
            if (SettingsStore.ball(this)) schedule(1000, false);
            return;
        }
        if (!unlocked) {
            if (windowId >= 0) clearScene();
            detachOverlay();
            schedule(700, false);
            return;
        }

        long now = SystemClock.uptimeMillis();
        updateScrollDiagnostics(now);
        groups.reportIdle(now);
        scheduleNextScan(now);
        if (readingTree) return;
        boolean startedMoving = ScrollMath.moving(lastMotion, now);
        long untilNextMotionScan = MOVING_SCAN_INTERVAL_MS - (now - lastNativeScan);
        if (startedMoving && untilNextMotionScan > 0) {
            schedule(untilNextMotionScan, true);
            return;
        }
        readingTree = true;
        lastNativeScan = now;
        long pipelineStarted = System.nanoTime();
        int epoch = windowEpoch;
        int previousWindow = windowId;
        int verified = verifiedWindow;
        String previousOwner = currentPackage;
        Rect previousBounds = new Rect(viewport);
        String source = SettingsStore.online(this) ? "auto" : SettingsStore.source(this);
        String target = SettingsStore.target(this);
        Map<String, TextRegion> styles = new HashMap<>(styleCache);
        int motionAtStart = scrollSequence;
        int revisionAtStart = contentRevision;
        boolean refine = !startedMoving;
        treeReader.execute(() -> {
            Foreground foreground = null;
            NodeScan result = null;
            ForegroundChange change = ForegroundChange.NONE;
            long foregroundUs;
            long sampledAt = SystemClock.uptimeMillis();
            long readBeganAt = SystemClock.elapsedRealtimeNanos();
            long scanUs = DiagnosticsRecorder.UNKNOWN;
            try {
                foreground = foreground(previousWindow, previousOwner);
                if (foreground != null) {
                    change = ForegroundChange.between(previousWindow, previousOwner, foreground.id,
                            foreground.owner, foreground.bounds.equals(previousBounds));
                }
            } catch (RuntimeException ignored) {
                // Android may invalidate a window while it is being enumerated.
            }
            foregroundUs = DiagnosticsRecorder.microsSince(pipelineStarted);
            if (foreground != null && foreground.root != null
                    && (Build.VERSION.SDK_INT < 34 || change == ForegroundChange.NONE && verified == foreground.id)) {
                long scanStarted = System.nanoTime();
                sampledAt = SystemClock.uptimeMillis();
                readBeganAt = SystemClock.elapsedRealtimeNanos();
                try {
                    result = collect(foreground.root, foreground.bounds, source, target, refine, epoch, styles);
                } catch (RuntimeException ignored) {
                    // The next scan will retry the tree.
                }
                scanUs = DiagnosticsRecorder.microsSince(scanStarted);
            }
            Foreground found = foreground;
            NodeScan finished = result;
            ForegroundChange observedChange = change;
            long scanDuration = scanUs;
            long readBegan = sampledAt;
            long scanStartedAt = readBeganAt;
            handler.post(() -> {
                readingTree = false;
                boolean stale = !isActive() || epoch != windowEpoch;
                if (stale) {
                    DIAG.scan(DiagnosticsRecorder.Pipeline.STALE_SCAN, DiagnosticsRecorder.microsSince(pipelineStarted),
                            foregroundUs, scanDuration, 1);
                    return;
                }
                if (found == null) {
                    if (windowId >= 0) clearScene();
                    detachOverlay();
                    return;
                }
                if (observedChange == ForegroundChange.REPLACED) {
                    clearScene();
                    recordWindow(DiagnosticsRecorder.Window.WINDOW_CHANGED);
                    currentPackage = found.owner;
                    windowId = found.id;
                    viewport = found.bounds;
                } else if (observedChange == ForegroundChange.RESIZED) {
                    // Translation requests refer to source text. Only their screen positions expired.
                    if (!viewport.isEmpty()) clearWindowGeometry();
                    viewport = found.bounds;
                    recordWindow(DiagnosticsRecorder.Window.WINDOW_RESIZED);
                }
                long appliedAt = SystemClock.uptimeMillis();
                if (Build.VERSION.SDK_INT >= 34 && verifiedWindow != windowId) {
                    if (secureWindow != windowId && !capturing && !ScrollMath.moving(lastMotion, appliedAt)
                            && appliedAt - lastCapture >= 360) {
                        capture(windowId, source, target);
                    }
                    schedule(secureWindow == windowId ? 500 : 115, true);
                    return;
                }
                boolean moving = ScrollMath.moving(lastMotion, appliedAt);
                if (observedChange == ForegroundChange.NONE && (finished == null || !finished.sensitive)
                        && (revisionAtStart != contentRevision || (moving ? appliedAt - readBegan > MAX_MOVING_SCAN_AGE_MS
                            : startedMoving || motionAtStart != scrollSequence))) {
                    DIAG.scan(DiagnosticsRecorder.Pipeline.STALE_SCAN, DiagnosticsRecorder.microsSince(pipelineStarted),
                            foregroundUs, scanDuration, 1);
                    if (!moving) schedule(0, true);
                    return;
                }
                applyScan(finished, scanStartedAt, moving);
                DIAG.scan(moving ? DiagnosticsRecorder.Pipeline.MOTION_SCAN_UPDATE : DiagnosticsRecorder.Pipeline.SCAN_UPDATE,
                        DiagnosticsRecorder.microsSince(pipelineStarted),
                        foregroundUs, scanDuration, 0);
                if (Build.VERSION.SDK_INT >= 34 && !capturing && !moving
                        && appliedAt - lastCapture >= 360
                        && (appliedAt - lastCapture >= 2000
                            || visualDirty && (!visible.isEmpty() || SettingsStore.ocr(this))
                            || SettingsStore.ocr(this) && (!imageText.isEmpty() && appliedAt - lastCapture >= 650
                                || visible.size() < 4 && appliedAt - lastCapture >= 1400))) {
                    capture(windowId, source, target);
                }
            });
        });
    }

    private void scheduleNextScan(long now) {
        schedule(now - lastMotion < 320 ? MOVING_SCAN_INTERVAL_MS : imageText.isEmpty() ? 480 : 320, false);
    }

    private void finishScroll() {
        if (!isActive()) return;
        long now = SystemClock.uptimeMillis();
        if (ScrollMath.moving(lastMotion, now)) return;
        groups.reportIdle(now);
        movingGroup = 0;
        remainingAtRest = visible.size();
        requestAnchors(0);
        schedule(0, true);
    }

    private void applyScan(NodeScan results, long scanStarted, boolean moving) {
        readingTree = false;
        if (results == null) return;
        boolean nowWeb = results.web;
        if (nowWeb != webWindow) {
            webWindow = nowWeb;
            recordWindow(DiagnosticsRecorder.Window.WINDOW_WEB_CLASSIFIED);
        }
        if (results.sensitive) {
            recordWindow(DiagnosticsRecorder.Window.PROTECTED_WINDOW_SKIPPED);
            translator.stopOnline();
            clearContent();
            return;
        }
        DIAG.readingScan();
        ReadingReports.checkpoint(this, false);
        translator.recordInputSkips(this, results.skipped);
        registerAreas(results, moving);
        upcomingText = results.upcoming;
        if (overlay != null) overlay.scanStats(results.inspected, results.interactive);
        mergeScan(results, scanStarted, moving);
        updateAreaRects();
        imageText = removeAccessibleText(imageText);
        prepareOverlay();
        if (overlay != null) overlay.scanStats(results.inspected, results.interactive);
        submitAndRender();
        if (moving || remainingAtRest > 0) requestAnchors(0);
    }

    private void mergeScan(NodeScan results, long scanStarted, boolean moving) {
        if (moving && results.regions.isEmpty()) return;
        Map<RegionKey, TextRegion> previous = new LinkedHashMap<>();
        for (TextRegion region : visible) previous.put(RegionKey.of(region), region);
        Map<RegionKey, LiveAnchor> nextAnchors = new LinkedHashMap<>();
        List<TextRegion> next = new ArrayList<>(results.regions.size());
        for (TextRegion region : results.regions) {
            RegionKey key = RegionKey.of(region);
            LiveAnchor incoming = results.bindings.get(region);
            LiveAnchor current = anchors.get(key);
            TextRegion prior = previous.remove(key);
            if (current != null && current.node == null && current.readAt >= scanStarted) {
                nextAnchors.put(key, current);
                continue;
            }
            if (prior != null && current != null) {
                boolean moved = !prior.bounds.equals(paragraphBounds(prior, region.bounds, region.clip))
                        || !prior.clip.equals(region.clip);
                if (!current.placement.acceptsScan(incoming.readAt, moving, !moved)) {
                    next.add(prior);
                    if (!moving && moved) remainingAtRest = Math.max(remainingAtRest, results.regions.size());
                } else {
                    TextRegion positioned = reusePlacement(prior, region);
                    next.add(positioned);
                    current.placement.scanned(incoming.readAt);
                }
                nextAnchors.put(key, current);
                continue;
            }
            // Traversal results may have been cached before a drag or a layout pass.
            // Prepare translation now, but place the first painted frame from the live node.
            incoming.pending = true;
            remainingAtRest = Math.max(remainingAtRest, results.regions.size());
            if (moving && groupClips.containsKey(region.group)) region = region.atPosition(region.bounds, groupClips.get(region.group));
            next.add(region);
            nextAnchors.put(key, incoming);
        }
        // A node refreshed after this scan started remains authoritative even if the traversal missed it.
        if (moving) {
            for (Map.Entry<RegionKey, TextRegion> entry : previous.entrySet()) {
                LiveAnchor current = anchors.get(entry.getKey());
                if (current != null && current.node != null && !current.pending
                        && Rect.intersects(entry.getValue().bounds, entry.getValue().clip)) {
                    next.add(entry.getValue());
                    nextAnchors.put(entry.getKey(), current);
                }
            }
        }
        // Keep recent invalidations until a newer tree traversal has passed them.
        for (Map.Entry<RegionKey, LiveAnchor> entry : anchors.entrySet()) {
            if (entry.getValue().node == null && entry.getValue().readAt >= scanStarted) {
                nextAnchors.putIfAbsent(entry.getKey(), entry.getValue());
            }
        }
        next.sort(Comparator.comparingInt((TextRegion region) -> region.bounds.top)
                .thenComparingInt(region -> region.bounds.left));
        visible = next;
        anchors.clear();
        anchors.putAll(nextAnchors);
    }

    private ScrollMath.Shift origin(int group) {
        return groupOrigins.getOrDefault(group, ScrollMath.Shift.ZERO);
    }

    private void bindPosition(LiveAnchor anchor, TextRegion region) {
        bindPosition(anchor, region, origin(region.group));
    }

    private void bindPosition(LiveAnchor anchor, TextRegion region, ScrollMath.Shift measuredOrigin) {
        ScrollMath.Paragraph previous = anchor.paragraph;
        anchor.paragraph = region.group == 0 ? null : ScrollMath.Paragraph.bind(region.bounds.left, region.bounds.top, measuredOrigin);
        if (!java.util.Objects.equals(previous, anchor.paragraph)) anchor.sharedMotion = false;
        anchor.independent = false;
        anchor.provisional = false;
        if (anchor.container != null && anchor.container.nativeOrigin() != null) {
            nativeOrigins.putIfAbsent(region.group, new NativeOrigin(anchor.container.nativeOrigin(), origin(region.group)));
        }
    }

    private void registerAreas(NodeScan scan, boolean moving) {
        // A tree walk can finish several refreshes after the rectangles it contains were sampled.
        Map<Integer, List<ScrollMath.Shift>> votes = new HashMap<>();
        for (TextRegion region : scan.regions) {
            LiveAnchor anchor = anchors.get(RegionKey.of(region));
            if (anchor == null || anchor.paragraph == null || anchor.independent || !region.clip.contains(region.bounds)
                    || region.bounds.top <= region.clip.top || region.bounds.bottom >= region.clip.bottom) continue;
            votes.computeIfAbsent(region.group, unused -> new ArrayList<>()).add(anchor.observedOrigin(region.bounds));
        }
        Map<Integer, ScrollMath.Shift> scannedOrigins = new HashMap<>();
        for (var group : votes.entrySet()) {
            ScrollMath.Shift seen = ScrollMath.scanConsensus(group.getValue(), 0);
            if (seen != null) scannedOrigins.put(group.getKey(), seen);
        }
        Map<AreaKey, AreaPlacement> previous = new HashMap<>();
        for (AreaPlacement placed : sceneAreas) previous.put(placed.area.key, placed);
        List<AreaPlacement> next = new ArrayList<>(scan.areas.size());
        for (ScreenArea area : scan.areas) {
            int group = area.key.group;
            ScrollMath.Shift observed = scannedOrigins.get(group);
            AreaPlacement old = previous.get(area.key);
            if (moving && group != 0 && observed == null && old != null && !area.pinned) next.add(old);
            else next.add(new AreaPlacement(area, observed == null ? origin(group) : observed));
        }
        sceneAreas = next;
    }

    private void updateAreaRects() {
        Map<AreaKey, TextRegion> positioned = new HashMap<>();
        for (TextRegion region : visible) positioned.put(new AreaKey(region.group, region.nodeId), region);
        List<Rect> controls = new ArrayList<>(), surrounding = new ArrayList<>();
        for (AreaPlacement placement : sceneAreas) {
            ScreenArea area = placement.area;
            TextRegion match = area.control ? null : positioned.get(area.key);
            Rect box = new Rect(match == null ? area.bounds : match.bounds);
            if (match == null && area.key.group != 0 && !area.pinned) {
                ScrollMath.Shift current = origin(area.key.group);
                box.offset(Math.round(current.x() - placement.origin.x()), Math.round(current.y() - placement.origin.y()));
            }
            if (box.intersect(groupClips.getOrDefault(area.key.group, match == null ? area.clip : match.clip))) {
                (area.control ? controls : surrounding).add(box);
            }
        }
        int headerBottom = viewport.top;
        int band = Math.round(120 * getResources().getDisplayMetrics().density);
        for (AreaPlacement left : sceneAreas) {
            ScreenArea a = left.area;
            if (!a.control || a.key.group != 0 && !a.pinned || a.bounds.left > viewport.left + viewport.width() / 4
                    || a.bounds.right > viewport.centerX() || a.bounds.top < viewport.top
                    || a.bounds.bottom > viewport.top + band) continue;
            for (AreaPlacement right : sceneAreas) {
                ScreenArea b = right.area;
                if (!b.control || b.key.group != 0 && !b.pinned || b.bounds.right < viewport.right - viewport.width() / 4
                        || b.bounds.left < viewport.centerX() || b.bounds.bottom > viewport.top + band) continue;
                int bottom = CoverGeometry.toolbarBottom(a.bounds.top, a.bounds.bottom, b.bounds.top, b.bounds.bottom);
                headerBottom = Math.max(headerBottom, bottom);
            }
        }
        if (headerBottom > viewport.top) controls.add(new Rect(viewport.left, viewport.top, viewport.right, headerBottom));
        protectedAreas = controls;
        accessibleTextAreas = surrounding;
    }

    private static TextRegion reusePlacement(TextRegion prior, TextRegion observed) {
        if (prior.bounds.width() == observed.bounds.width() && prior.bounds.height() == observed.bounds.height()) {
            // Keep the line map of the paragraph already on screen when a later scan refines its style.
            observed = observed.withLines(prior.lines);
        }
        Rect placement = paragraphBounds(prior, observed.bounds, observed.clip);
        if (!placement.equals(observed.bounds)) return prior.atPosition(placement, observed.clip);
        if (!observed.glyphFallback || prior.glyphFallback) return observed;
        TextRegion stable = prior.atPosition(placement, observed.clip);
        return observed.withCover(stable.cover).withGlyphFallback(false);
    }

    private static Rect paragraphBounds(TextRegion prior, Rect observed, Rect clip) {
        CoverGeometry.Span x = prior.bounds.width() > 2L * clip.width()
                ? new CoverGeometry.Span(observed.left, observed.right)
                : CoverGeometry.paragraphSpan(prior.bounds.width(), observed.left, observed.right, clip.left, clip.right);
        CoverGeometry.Span y = CoverGeometry.verticalPlacement(prior.bounds.top, prior.bounds.bottom,
                observed.top, observed.bottom, clip.top, clip.bottom);
        return new Rect(x.start(), y.start(), x.end(), y.end());
    }

    private void followAbsoluteScroll(AccessibilityEvent event) {
        int y = event.getScrollY();
        if (visible.isEmpty() || y < 0 || event.getMaxScrollY() < Math.max(1, y)) return;
        if (SystemClock.uptimeMillis() - event.getEventTime() >= ScrollMath.SETTLE_MS) return;
        if (pendingScrollEvent != null) pendingScrollEvent.recycle();
        pendingScrollEvent = AccessibilityEvent.obtain(event);
        resolveScrollSource();
    }

    private void resolveScrollSource() {
        if (resolvingScroll || pendingScrollEvent == null || destroyed) return;
        AccessibilityEvent event = pendingScrollEvent;
        pendingScrollEvent = null;
        resolvingScroll = true;
        int epoch = windowEpoch, revision = contentRevision;
        int y = event.getScrollY();
        long eventTime = event.getEventTime();
        scrollReader.execute(() -> {
            AccessibilityNodeInfo resolved = null;
            try {
                resolved = Build.VERSION.SDK_INT >= 33 ? event.getSource(0) : event.getSource();
            } catch (RuntimeException ignored) {
                // A source may disappear while the event is in transit.
            } finally {
                event.recycle();
            }
            AccessibilityNodeInfo source = resolved;
            handler.post(() -> {
                resolvingScroll = false;
                if (epoch == windowEpoch && revision == contentRevision && isActive() && pendingScrollEvent == null
                        && SystemClock.uptimeMillis() - eventTime < ScrollMath.SETTLE_MS) applyScrollSource(source, y, eventTime);
                resolveScrollSource();
            });
        });
    }

    private void applyScrollSource(AccessibilityNodeInfo source, int y, long eventTime) {
        if (source == null || source.getWindowId() != windowId) return;
        int group = source.hashCode();
        boolean known = false;
        for (LiveAnchor anchor : anchors.values()) {
            if (anchor.container != null && anchor.container.id() == group && source.equals(anchor.container.node())) {
                known = true;
                break;
            }
        }
        if (!known) return;
        movingGroup = group;
        ScrollMath.VerticalScroll axis = verticalScrolls.computeIfAbsent(group, unused -> new ScrollMath.VerticalScroll());
        long receipt = SystemClock.elapsedRealtimeNanos();
        long sampledAt = receipt - Math.max(0, SystemClock.uptimeMillis() - eventTime) * 1_000_000L;
        if (sampledAt < groupSampleTimes.getOrDefault(group, 0L)) return;
        Integer screenY = axis.event(y, eventTime, receipt);
        if (screenY != null) placeGroup(group, new ScrollMath.Shift(origin(group).x(), screenY), sampledAt);
    }

    private void placeGroup(int group, ScrollMath.Shift offset, long sampledAt) {
        if (sampledAt < groupSampleTimes.getOrDefault(group, 0L)) return;
        if (offset.equals(origin(group))) return;
        groupSampleTimes.put(group, sampledAt);
        groupOrigins.put(group, offset);
        movingGroup = group;
        List<TextRegion> next = new ArrayList<>(visible.size());
        for (TextRegion region : visible) {
            LiveAnchor anchor = anchors.get(RegionKey.of(region));
            if (region.group == group && anchor != null && movesWithContainer(anchor)
                    && anchor.placement.accepts(sampledAt)) {
                Rect box = new Rect(region.bounds);
                box.offsetTo(anchor.paragraph.screenLeft(offset), anchor.paragraph.screenTop(offset));
                region = region.atPosition(box, region.clip);
                anchor.placement.observed(sampledAt);
            }
            next.add(region);
        }
        visible = next;
        updateAreaRects();
        render();
    }

    private static boolean movesWithContainer(LiveAnchor anchor) {
        return anchor.paragraph != null && !anchor.independent && !anchor.provisional;
    }

    private void observedMotion() {
        long now = SystemClock.uptimeMillis();
        lastMotion = now;
        handler.removeCallbacks(settleScroll);
        handler.postAtTime(settleScroll, now + ScrollMath.SETTLE_MS);
        scene++;
        visualDirty = true;
        if (!imageText.isEmpty()) {
            imageText = Collections.emptyList();
            imageFingerprints.clear();
        }
        schedule(Math.max(0, MOVING_SCAN_INTERVAL_MS - (now - lastNativeScan)), true);
        requestOrigin(0);
    }

    private void requestOrigin(long delay) {
        if (originScheduled || readingOrigin || !isActive() || overlay == null || !overlay.hasTranslations()
                || !ScrollMath.moving(lastMotion, SystemClock.uptimeMillis())) return;
        originScheduled = true;
        handler.postDelayed(originTick, delay);
    }

    private void readGroupOrigin() {
        originScheduled = false;
        if (readingOrigin || !isActive() || !ScrollMath.moving(lastMotion, SystemClock.uptimeMillis())) return;
        TextRegion witness = null;
        int nearest = Integer.MAX_VALUE;
        for (TextRegion region : visible) {
            if (region.group == 0 || movingGroup != 0 && region.group != movingGroup || !Rect.intersects(region.bounds, region.clip)) continue;
            LiveAnchor anchor = anchors.get(RegionKey.of(region));
            if (anchor == null || anchor.node == null || anchor.pending || anchor.container == null) continue;
            boolean nativeGroup = nativeOrigins.containsKey(region.group);
            if (!nativeGroup && (!anchor.sharedMotion || anchor.independent || !region.clip.contains(region.bounds)
                    || region.bounds.top <= region.clip.top || region.bounds.bottom >= region.clip.bottom)) continue;
            int distance = Math.abs(region.bounds.centerY() - region.clip.centerY());
            if (distance < nearest) { witness = region; nearest = distance; }
        }
        if (witness == null) return;
        RegionKey key = RegionKey.of(witness);
        LiveAnchor anchor = anchors.get(key);
        int epoch = windowEpoch, revision = contentRevision;
        Rect clip = witness.clip;
        boolean nativeGroup = nativeOrigins.containsKey(key.group);
        AnchorRequest request = new AnchorRequest(key, anchor.node, anchor.container, witness.web);
        long began = SystemClock.uptimeMillis();
        readingOrigin = true;
        scrollReader.execute(() -> {
            long startedAt = SystemClock.elapsedRealtimeNanos();
            ScrollMath.Shift nativePosition = null;
            Rect observed = null;
            if (nativeGroup) {
                AccessibilityNodeInfo container = copyNode(request.container.node());
                try {
                    if (container.refresh() && container.isVisibleToUser()) {
                        Rect box = new Rect();
                        container.getBoundsInScreen(box);
                        nativePosition = nativeOrigin(container, box);
                    }
                } catch (RuntimeException ignored) {
                    // An invalidated container is picked up by the next window or tree observation.
                }
            } else {
                observed = refreshAnchor(request, clip).bounds;
            }
            ScrollMath.Shift position = nativePosition;
            Rect bounds = observed;
            handler.post(() -> {
                boolean usable = false;
                if (isActive() && epoch == windowEpoch && revision == contentRevision
                        && startedAt >= groupSampleTimes.getOrDefault(key.group, 0L)) {
                    LiveAnchor current = anchors.get(key);
                    NativeOrigin base = nativeOrigins.get(key.group);
                    ScrollMath.Shift absolute = null;
                    if (position != null && base != null) {
                        base.last = position;
                        absolute = base.at(position);
                    } else if (bounds != null && current != null && current.placement.accepts(startedAt)
                            && current.sharedMotion && !current.independent && current.paragraph != null
                            && clip.contains(bounds) && bounds.top > clip.top && bounds.bottom < clip.bottom) {
                        absolute = current.observedOrigin(bounds);
                    }
                    if (absolute != null) {
                        usable = true;
                        if (!absolute.equals(origin(key.group))) observedMotion();
                        placeGroup(key.group, absolute, startedAt);
                    }
                }
                readingOrigin = false;
                int period = diagnosticDisplayHz > 0 ? Math.max(4, Math.round(1000f / diagnosticDisplayHz)) : 16;
                if (usable) requestOrigin(Math.max(0, began + period - SystemClock.uptimeMillis()));
                else if (ScrollMath.moving(lastMotion, SystemClock.uptimeMillis())) requestAnchors(0);
            });
        });
    }

    @SuppressWarnings("deprecation")
    private static ScrollMath.Shift nativeOrigin(AccessibilityNodeInfo node, Rect box) {
        // Framework ScrollView uses getDrawingRect() for these local bounds. Their origin is
        // its content scroll offset. Virtual web nodes and clipped/scaled containers use anchors.
        if (!android.text.TextUtils.equals(node.getClassName(), "android.widget.ScrollView")
                && !android.text.TextUtils.equals(node.getClassName(), "android.widget.HorizontalScrollView")) return null;
        Rect local = new Rect();
        node.getBoundsInParent(local);
        if (local.isEmpty() || local.width() != box.width() || local.height() != box.height()) return null;
        return new ScrollMath.Shift(box.left - local.left, box.top - local.top);
    }

    private void requestAnchors(long delay) {
        if (readingAnchors || !isActive() || visible.isEmpty()) return;
        int interval = diagnosticDisplayHz > 0 ? Math.max(4, Math.round(1000f / diagnosticDisplayHz)) : 16;
        if (readingOrigin || originScheduled && movingGroup != 0) interval = MOVING_SCAN_INTERVAL_MS;
        long due = Math.max(lastAnchorRead + interval, SystemClock.uptimeMillis() + delay);
        if (anchorScheduled && nextAnchorRead <= due) return;
        if (anchorScheduled) handler.removeCallbacks(anchorTick);
        anchorScheduled = true;
        nextAnchorRead = due;
        handler.postAtTime(anchorTick, due);
    }

    private void readAnchors() {
        anchorScheduled = false;
        if (!isActive() || readingAnchors || visible.isEmpty()) return;
        lastAnchorRead = SystemClock.uptimeMillis();
        int epoch = windowEpoch;
        int revision = contentRevision;
        int count = visible.size();
        boolean moving = ScrollMath.moving(lastMotion, lastAnchorRead) || ScrollMath.moving(visualMotionAt, lastAnchorRead);
        boolean idleProbe = remainingAtRest == 0 && !moving;
        List<AnchorRequest> batch = new ArrayList<>(Math.min(count, ANCHORS_PER_READ));
        for (int i = 0; i < count && batch.size() < ANCHORS_PER_READ; i++) {
            TextRegion region = visible.get((anchorCursor + i) % count);
            RegionKey key = RegionKey.of(region);
            LiveAnchor anchor = anchors.get(key);
            if (anchor != null && anchor.node != null) batch.add(new AnchorRequest(key, anchor.node, anchor.container, region.web));
        }
        if (batch.isEmpty()) return;
        Rect screen = new Rect(viewport);
        ParagraphQuery lookup = moving && !readingParagraphs ? paragraphQuery(batch) : null;
        if (lookup != null) {
            boolean preferred = responsiveBatchGroup == batch.get(0).key.group;
            readParagraphBatch(lookup, batch, screen, preferred);
            if (preferred) {
                // If this provider stalls, the next tick still performs ordinary node refreshes.
                requestAnchors(0);
                return;
            }
        }
        readingAnchors = true;
        anchorReader.execute(() -> {
            long began = System.nanoTime();
            long geometryStarted = SystemClock.elapsedRealtimeNanos();
            long startUptime = SystemClock.uptimeMillis();
            Map<RegionKey, AnchorReading> observed = new LinkedHashMap<>();
            Map<Integer, Rect> clips = new HashMap<>();
            Map<Integer, ScrollMath.Shift> nativePositions = new HashMap<>();
            for (AnchorRequest request : batch) {
                if (idleProbe && !observed.isEmpty()) break;
                if (observed.size() >= 2 && System.nanoTime() - began >= 12_000_000L) break;
                ScrollGroups.Container container = request.container;
                Rect clip = screen;
                if (container != null) {
                    clip = refreshClip(container, screen, clips, nativePositions);
                    ScrollMath.Shift position = nativePositions.remove(container.id());
                    if (position != null) handler.post(() -> {
                        if (epoch != windowEpoch || revision != contentRevision || !isActive()) return;
                        if (geometryStarted < groupSampleTimes.getOrDefault(container.id(), 0L)) return;
                        ScrollMath.VerticalScroll axis = verticalScrolls.get(container.id());
                        if (axis != null && geometryStarted < axis.appliedAt) return;
                        NativeOrigin baseline = nativeOrigins.get(container.id());
                        if (axis != null && baseline != null) axis.observe(Math.round(baseline.at(position).y()), geometryStarted, startUptime);
                        if (baseline != null && !baseline.last.equals(position)) {
                            baseline.last = position;
                            observedMotion();
                            placeGroup(container.id(), baseline.at(position), geometryStarted);
                        }
                    });
                }
                AnchorReading reading = refreshAnchor(request, clip);
                if (observed.isEmpty() && reading.bounds != null && container != null && container.nativeOrigin() == null) {
                    handler.post(() -> {
                        if (epoch != windowEpoch || revision != contentRevision || !isActive()) return;
                        LiveAnchor anchor = anchors.get(request.key);
                        ScrollMath.VerticalScroll axis = verticalScrolls.get(request.key.group);
                        if (anchor == null || !anchor.sharedMotion || anchor.independent || anchor.paragraph == null
                                || anchor.readAt >= reading.readAt || axis != null && geometryStarted < axis.appliedAt
                                || reading.clip == null || reading.bounds.top <= reading.clip.top
                                || reading.bounds.bottom >= reading.clip.bottom) return;
                        ScrollMath.Shift position = anchor.observedOrigin(reading.bounds);
                        if (!position.equals(origin(request.key.group))) {
                            observedMotion();
                            placeGroup(request.key.group, position, reading.startedAt);
                        }
                    });
                }
                observed.put(request.key, reading);
            }
            long elapsed = DiagnosticsRecorder.microsSince(began);
            handler.post(() -> {
                readingAnchors = false;
                anchorCursor = (anchorCursor + observed.size()) % count;
                if (epoch == windowEpoch && revision == contentRevision && isActive()) {
                    applyAnchors(observed, clips, geometryStarted, startUptime, false);
                    remainingAtRest = Math.max(0, remainingAtRest - observed.size());
                    DIAG.scan(DiagnosticsRecorder.Pipeline.ANCHOR_UPDATE, elapsed,
                            DiagnosticsRecorder.UNKNOWN, elapsed, 0);
                }
                boolean tracking = remainingAtRest > 0 || ScrollMath.moving(lastMotion, SystemClock.uptimeMillis());
                if (tracking || overlay != null && overlay.hasTranslations()) requestAnchors(tracking ? 0 : 80);
            });
        });
    }

    private static AccessibilityNodeInfo copyNode(AccessibilityNodeInfo node) {
        return Build.VERSION.SDK_INT >= 30 ? new AccessibilityNodeInfo(node) : AccessibilityNodeInfo.obtain(node);
    }

    private void readParagraphBatch(ParagraphQuery lookup, List<AnchorRequest> batch, Rect screen, boolean preferred) {
        int epoch = windowEpoch, revision = contentRevision, cursor = anchorCursor;
        AnchorRequest first = batch.get(0);
        int group = first.key.group;
        readingParagraphs = true;
        paragraphReader.execute(() -> {
            long started = SystemClock.elapsedRealtimeNanos();
            long uptime = SystemClock.uptimeMillis();
            Map<Integer, Rect> clips = new HashMap<>();
            Rect clip = refreshClip(first.container, screen, clips, new HashMap<>());
            Map<RegionKey, AnchorReading> found = clip == null || clip.isEmpty() ? new LinkedHashMap<>()
                    : queryParagraphs(lookup, batch, clip, SystemClock.elapsedRealtimeNanos());
            long elapsed = (SystemClock.elapsedRealtimeNanos() - started) / 1000;
            handler.post(() -> {
                readingParagraphs = false;
                if (!isActive() || epoch != windowEpoch || revision != contentRevision) return;
                int valid = 0;
                for (AnchorReading row : found.values()) if (row.bounds != null) valid++;
                boolean usable = valid >= 2 && found.containsKey(first.key)
                        && SystemClock.uptimeMillis() - uptime <= MAX_MOVING_SCAN_AGE_MS;
                DIAG.paragraphBatch(usable ? valid : 0, elapsed);
                if (!usable || elapsed > MOVING_SCAN_INTERVAL_MS * 1000L) {
                    batchRetryAt.put(group, SystemClock.uptimeMillis() + 1000);
                    if (responsiveBatchGroup == group) responsiveBatchGroup = 0;
                } else {
                    responsiveBatchGroup = group;
                }
                if (!usable) return;
                if (preferred && cursor == anchorCursor && !visible.isEmpty()) {
                    // Matched rows need not be contiguous. Give the first missing row its own turn.
                    int advance = 0;
                    for (AnchorRequest row : batch) {
                        if (!found.containsKey(row.key)) break;
                        advance++;
                    }
                    anchorCursor = (cursor + advance) % visible.size();
                }
                applyAnchors(found, clips, started, uptime, true);
            });
        });
    }

    private ParagraphQuery paragraphQuery(List<AnchorRequest> batch) {
        int group = batch.get(0).key.group;
        if (group == 0 || nativeOrigins.containsKey(group) || lastAnchorRead < batchRetryAt.getOrDefault(group, 0L)) return null;
        List<ParagraphQuery.Signature> rows = new ArrayList<>();
        for (AnchorRequest request : batch) {
            if (request.key.group != group) continue;
            LiveAnchor anchor = anchors.get(request.key);
            if (anchor.lookup == null) anchor.lookup = ParagraphQuery.Signature.of(request.node.getViewIdResourceName(), request.key.text);
            rows.add(anchor.lookup);
        }
        return ParagraphQuery.forFirst(rows);
    }

    private static Map<RegionKey, AnchorReading> queryParagraphs(ParagraphQuery query, List<AnchorRequest> batch,
                                                                Rect clip, long startedAt) {
        AnchorRequest first = batch.get(0);
        Map<RegionKey, AnchorReading> found = new LinkedHashMap<>();
        try {
            AccessibilityNodeInfo container = copyNode(first.container.node());
            List<AccessibilityNodeInfo> nodes = query.byViewId()
                    ? container.findAccessibilityNodeInfosByViewId(query.value())
                    : container.findAccessibilityNodeInfosByText(query.value());
            long returnedAt = SystemClock.elapsedRealtimeNanos();
            Map<AccessibilityNodeInfo, AnchorRequest> wanted = new HashMap<>();
            for (AnchorRequest row : batch) {
                if (row.key.group == first.key.group && row.container != null
                        && row.container.node().equals(container)) wanted.put(row.node, row);
            }
            for (AccessibilityNodeInfo node : nodes) {
                AnchorRequest row = wanted.get(node);
                if (row != null) found.put(row.key, readReportedNode(row, node, clip, startedAt, returnedAt));
            }
        } catch (RuntimeException ignored) {
            // Some virtual providers only implement individual node refreshes.
            found.clear();
        }
        return found;
    }

    private static Rect refreshClip(ScrollGroups.Container container, Rect screen, Map<Integer, Rect> clips,
                                    Map<Integer, ScrollMath.Shift> nativePositions) {
        if (clips.containsKey(container.id())) return clips.get(container.id());
        AccessibilityNodeInfo node = copyNode(container.node());
        Rect result = null;
        try {
            if (node.refresh() && node.isVisibleToUser()) {
                Rect clip = new Rect();
                node.getBoundsInScreen(clip);
                ScrollMath.Shift nativePosition = nativeOrigin(node, clip);
                if (nativePosition != null) nativePositions.put(container.id(), nativePosition);
                ScrollGroups.Container parent = container.parent();
                Rect limit = parent == null ? screen : refreshClip(parent, screen, clips, nativePositions);
                if (limit == null) limit = parent.area();
                result = clip.intersect(limit) ? clip : new Rect();
            }
        } catch (RuntimeException unavailable) {
            // A vanished container cannot supply a new clipping boundary.
        }
        clips.put(container.id(), result);
        return result;
    }

    private static AnchorReading refreshAnchor(AnchorRequest request, Rect clip) {
        long startedAt = SystemClock.elapsedRealtimeNanos();
        AccessibilityNodeInfo node = copyNode(request.node);
        try {
            if (node.refresh()) return readReportedNode(request, node, clip, startedAt, SystemClock.elapsedRealtimeNanos());
        } catch (RuntimeException ignored) {
            // The node can disappear while the source view is recycling it.
        }
        return new AnchorReading(null, null, clip, startedAt, SystemClock.elapsedRealtimeNanos());
    }

    private static AnchorReading readReportedNode(AnchorRequest request, AccessibilityNodeInfo node, Rect clip,
                                                  long startedAt, long returnedAt) {
        Rect bounds = null;
        if (node.isVisibleToUser() && !node.isPassword() && !node.isEditable() && !node.isCheckable()
                    && (node.getActions() & AccessibilityNodeInfo.ACTION_SET_TEXT) == 0
                    && (Build.VERSION.SDK_INT < 34 || !node.isAccessibilityDataSensitive())
                    && node.getText() != null && request.key.text.equals(node.getText().toString().trim())) {
            Rect measured = new Rect();
            node.getBoundsInScreen(measured);
            restoreNativeHeight(node, measured, clip, request.web);
            if (!measured.isEmpty()) bounds = measured;
        }
        return new AnchorReading(bounds == null ? null : node, bounds, clip, startedAt, returnedAt);
    }

    @SuppressWarnings("deprecation")
    private static void restoreNativeHeight(AccessibilityNodeInfo node, Rect box, Rect clip, boolean web) {
        if (web || clip == null || box.isEmpty() || !android.text.TextUtils.equals(node.getClassName(), "android.widget.TextView")
                || box.top > clip.top + 1 && box.bottom < clip.bottom - 1) return;
        // A native TextView exposes its full local drawing size even when screen bounds are clipped.
        // Only its height is used. A width mismatch can indicate scaling or a virtual coordinate space.
        Rect local = new Rect();
        node.getBoundsInParent(local);
        if (local.width() != box.width()) return;
        CoverGeometry.Span y = CoverGeometry.paragraphSpan(local.height(), box.top, box.bottom, clip.top, clip.bottom);
        box.top = y.start();
        box.bottom = y.end();
    }

    private void applyAnchors(Map<RegionKey, AnchorReading> measured, Map<Integer, Rect> clips, long batchStarted,
                              long startUptime, boolean joint) {
        // An event already placed this container at a newer absolute position during the IPC read.
        measured.keySet().removeIf(key -> {
            ScrollMath.VerticalScroll axis = verticalScrolls.get(key.group);
            AnchorReading reading = measured.get(key);
            LiveAnchor anchor = anchors.get(key);
            return axis != null && reading.startedAt < axis.appliedAt
                    || anchor != null && (!anchor.placement.accepts(reading.startedAt)
                    || reading.bounds != null && anchor.paragraph != null && !anchor.independent
                            && reading.startedAt < groupSampleTimes.getOrDefault(key.group, 0L));
        });
        Map<RegionKey, TextRegion> positioned = new HashMap<>();
        Map<Integer, List<ScrollMath.Shift>> votes = new HashMap<>();
        Map<Integer, Map<ScrollMath.Shift, Long>> sampleTimes = new HashMap<>();
        for (TextRegion region : visible) {
            RegionKey key = RegionKey.of(region);
            AnchorReading reading = measured.get(key);
            LiveAnchor anchor = anchors.get(key);
            if (reading == null || anchor == null || reading.readAt <= anchor.readAt) continue;
            Rect clip = reading.clip == null ? region.clip : reading.clip;
            if (batchStarted < clipSampleTimes.getOrDefault(region.group, 0L)) clip = groupClips.getOrDefault(region.group, clip);
            if (reading.bounds == null || !Rect.intersects(reading.bounds, clip)) continue;
            Rect bounds = anchor.pending ? reading.bounds : paragraphBounds(region, reading.bounds, clip);
            positioned.put(key, region.atPosition(bounds, clip));
            if (anchor.paragraph != null && !anchor.independent
                    && !CoverGeometry.bothEdgesClipped(reading.bounds.top, reading.bounds.bottom, clip.top, clip.bottom)
                    && region.bounds.width() == bounds.width()
                    && region.bounds.height() == bounds.height()) {
                ScrollMath.Shift offset = anchor.observedOrigin(bounds);
                votes.computeIfAbsent(region.group, unused -> new ArrayList<>()).add(offset);
                sampleTimes.computeIfAbsent(region.group, unused -> new HashMap<>()).merge(offset, reading.startedAt, Math::min);
            }
        }
        Map<Integer, ScrollMath.Shift> agreed = new HashMap<>();
        ScrollMath.Shift jointBaseline = null;
        if (joint && positioned.size() >= 2) {
            int group = positioned.keySet().iterator().next().group;
            boolean hasBoundRows = false;
            for (TextRegion region : visible) {
                LiveAnchor anchor = anchors.get(RegionKey.of(region));
                if (region.group == group && anchor != null && anchor.paragraph != null && !anchor.independent) {
                    hasBoundRows = true;
                    break;
                }
            }
            if (measured.values().iterator().next().startedAt >= groupSampleTimes.getOrDefault(group, 0L)) {
                jointBaseline = ScrollMath.bindingOrigin(votes.getOrDefault(group, Collections.emptyList()), hasBoundRows, origin(group));
            }
        }
        Map<Integer, Long> voteTimes = new HashMap<>();
        Set<Integer> movingTogether = new java.util.HashSet<>();
        for (var entry : votes.entrySet()) {
            ScrollMath.Shift position = ScrollMath.scanConsensus(entry.getValue(), 0);
            if (position != null) {
                Long first = sampleTimes.get(entry.getKey()).get(position);
                if (first == null || first < groupSampleTimes.getOrDefault(entry.getKey(), 0L)) continue;
                voteTimes.put(entry.getKey(), first);
                groupSampleTimes.put(entry.getKey(), first);
                agreed.put(entry.getKey(), position);
                if (!position.equals(origin(entry.getKey()))) movingTogether.add(entry.getKey());
                ScrollMath.VerticalScroll axis = verticalScrolls.get(entry.getKey());
                if (axis != null) axis.observe(Math.round(position.y()), batchStarted, startUptime);
            }
        }
        groupOrigins.putAll(agreed);
        long now = SystemClock.uptimeMillis();
        boolean moving = ScrollMath.moving(lastMotion, now);
        if (!moving) {
            for (TextRegion region : visible) {
                TextRegion seen = positioned.get(RegionKey.of(region));
                if (region.group != 0 && seen != null && !anchors.get(RegionKey.of(region)).pending && region.bounds.width() == seen.bounds.width()
                        && region.bounds.height() == seen.bounds.height()
                        && (Math.abs(seen.bounds.top - region.bounds.top) > 1 || Math.abs(seen.bounds.left - region.bounds.left) > 1)) {
                    observedMotion();
                    moving = true;
                    break;
                }
            }
        }
        boolean report = moving && now - lastGeometryReport >= 100;
        List<TextRegion> next = new ArrayList<>(visible.size());
        boolean changed = false;
        for (var observed : clips.entrySet()) {
            Rect clip = observed.getValue();
            int group = observed.getKey();
            if (clip == null || batchStarted < clipSampleTimes.getOrDefault(group, 0L)) continue;
            clipSampleTimes.put(group, batchStarted);
            if (!clip.equals(groupClips.put(group, clip))) changed = true;
        }
        for (TextRegion region : visible) {
            RegionKey key = RegionKey.of(region);
            AnchorReading reading = measured.get(key);
            LiveAnchor anchor = anchors.get(key);
            ScrollMath.Shift common = agreed.get(region.group);
            TextRegion updated = region;
            if (anchor != null && reading != null && reading.readAt > anchor.readAt) {
                updated = positioned.get(key);
                anchor.node = updated == null ? null : reading.node;
                anchor.readAt = reading.readAt;
                anchor.placement.observed(reading.startedAt);
                changed |= anchor.pending;
                anchor.pending = false;
                if (updated == null) {
                    changed = true;
                    continue;
                }
                if (moving) DIAG.checkPlacement(region.bounds.top, updated.bounds.top);
                if (report && (common != null || region.bounds.top != updated.bounds.top)) {
                    int matches = 0;
                    if (common != null) for (ScrollMath.Shift vote : votes.get(region.group)) {
                        if (common.equals(vote)) matches++;
                    }
                    DIAG.scrollGeometry(region.group, region.nodeId, matches,
                            (SystemClock.elapsedRealtimeNanos() - reading.readAt) / 1_000_000,
                            region.bounds.top, reading.bounds.top, updated.bounds.top);
                    lastGeometryReport = now;
                    report = false;
                }
                if (common != null && movesWithContainer(anchor) && updated.bounds.height() > updated.clip.height()
                        && CoverGeometry.bothEdgesClipped(reading.bounds.top, reading.bounds.bottom, updated.clip.top, updated.clip.bottom)) {
                    Rect full = new Rect(updated.bounds);
                    full.offsetTo(full.left, anchor.paragraph.screenTop(common));
                    updated = updated.atPosition(full, updated.clip);
                }
                if (!moving) bindPosition(anchor, updated);
                else if (anchor.paragraph == null) {
                    ScrollMath.Shift baseline = joint ? jointBaseline : common;
                    if (baseline != null && updated.bounds.top > updated.clip.top && updated.bounds.bottom < updated.clip.bottom) {
                        bindPosition(anchor, updated, baseline);
                        anchor.provisional = joint;
                    }
                } else if (common != null) {
                    anchor.independent = !anchor.observedOrigin(updated.bounds).equals(common);
                    if (anchor.independent) anchor.sharedMotion = false;
                    else if (movingTogether.contains(region.group)) {
                        anchor.sharedMotion = true;
                        anchor.provisional = false;
                    }
                }
            } else if (anchor != null && movesWithContainer(anchor) && common != null
                    && anchor.placement.accepts(voteTimes.get(region.group))) {
                Rect box = new Rect(region.bounds);
                box.offsetTo(anchor.paragraph.screenLeft(common), anchor.paragraph.screenTop(common));
                updated = region.atPosition(box, region.clip);
                anchor.placement.observed(voteTimes.get(region.group));
            }
            Rect groupClip = groupClips.get(region.group);
            if (groupClip != null) updated = updated.atPosition(updated.bounds, groupClip);
            changed |= updated != region;
            next.add(updated);
        }
        if (changed) {
            visible = next;
            updateAreaRects();
            render();
        }
    }

    private List<TextRegion> removeAccessibleText(List<TextRegion> images) {
        List<TextRegion> filtered = filterRegions(images, protectedAreas);
        if (filtered.isEmpty() || accessibleTextAreas.isEmpty()) return filtered;
        List<TextRegion> separate = new ArrayList<>(filtered.size());
        for (TextRegion region : filtered) {
            if (!ImageReading.overlaps(region.bounds, accessibleTextAreas)) separate.add(region);
        }
        return separate;
    }

    private Foreground foreground(int previousWindow, String previousOwner) {
        List<AccessibilityWindowInfo> windows = getWindows();
        AccessibilityWindowInfo active = null;
        for (AccessibilityWindowInfo window : windows) {
            if (window.isActive() && window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                active = window;
                break;
            }
        }
        if (active == null && previousWindow >= 0) {
            for (AccessibilityWindowInfo window : windows) {
                if (window.getId() == previousWindow && window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION
                        && window.isFocused()) {
                    active = window;
                    break;
                }
            }
        }
        if (active == null) return null;
        Rect bounds = new Rect();
        active.getBoundsInScreen(bounds);
        if (bounds.isEmpty()) return null;
        AccessibilityNodeInfo root = active.getRoot();
        if (root == null || root.getPackageName() == null) {
            return active.getId() == previousWindow && !previousOwner.isEmpty()
                    ? new Foreground(active.getId(), previousOwner, bounds, null) : null;
        }
        String pkg = root.getPackageName().toString();
        if (pkg.equals(getPackageName()) || pkg.equals("android") || pkg.contains("systemui")
                || pkg.equals("com.android.settings") || pkg.contains("permissioncontroller")
                || pkg.contains("packageinstaller")) return null;
        return new Foreground(active.getId(), pkg, bounds, root);
    }

    private static boolean nearViewport(Rect box, Rect clip) {
        if (box.isEmpty()) return false;
        Rect nearby = new Rect(clip);
        nearby.inset(-clip.width() / 2, -clip.height());
        return Rect.intersects(box, nearby);
    }

    private NodeScan collect(AccessibilityNodeInfo root, Rect screen, String source, String target,
                             boolean refineBounds, int epoch, Map<String, TextRegion> styles) {
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        int paper = dark ? 0xff171819 : 0xfffafafa;
        int ink = TextRegion.readableInk(paper);
        ArrayDeque<NodeEntry> pending = new ArrayDeque<>();
        pending.add(new NodeEntry(root, null, false));
        List<TextRegion> regions = new ArrayList<>();
        Map<TextRegion, LiveAnchor> bindings = new HashMap<>();
        List<Rect> excluded = new ArrayList<>();
        List<ScreenArea> areas = new ArrayList<>();
        boolean hasWeb = false;
        boolean sensitive = false;
        Set<String> upcoming = new LinkedHashSet<>();
        int inspected = 0, interactiveCount = 0, skipped = 0;
        int refinements = 0;
        int inspectionLimit = refineBounds ? 450 : 320;
        while (!pending.isEmpty() && inspected < inspectionLimit) {
            if (epoch != windowEpoch) return null;
            inspected++;
            NodeEntry entry = pending.removeFirst();
            AccessibilityNodeInfo node = entry.node;
            boolean nodeVisible = node.isVisibleToUser();
            Rect box = new Rect();
            node.getBoundsInScreen(box);
            long boxReadAt = entry.acquiredAt;
            boolean privateNode = node.isPassword()
                    || Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive();
            if (privateNode && node == root) {
                sensitive = true;
                break;
            }
            if (privateNode || interactive(node, box, screen)) {
                interactiveCount++;
                Rect limit = entry.container == null ? screen : entry.container.area();
                if (Rect.intersects(box, limit)) {
                    box.inset(-2, -2);
                    Rect clipped = new Rect(box);
                    clipped.intersect(limit);
                    excluded.add(clipped);
                    int group = entry.container == null ? 0 : entry.container.id();
                    boolean pinned = box.top <= limit.top + 2 || box.bottom >= limit.bottom - 2
                            || String.valueOf(node.getClassName()).endsWith("Toolbar");
                    areas.add(new ScreenArea(new AreaKey(group, node.hashCode()), box, limit, true, pinned));
                }
                continue;
            }
            boolean web = entry.web || webClass(node.getClassName());
            hasWeb |= web;
            ScrollGroups.Container container = entry.container;
            if (node.isScrollable() || web && !entry.web) {
                Rect area = new Rect(box);
                if (area.intersect(container == null ? screen : container.area())) {
                    container = new ScrollGroups.Container(node.hashCode(), area, node, container, nativeOrigin(node, box));
                }
            }
            Rect groupClip = container == null ? screen : container.area();
            boolean draw = nodeVisible && Rect.intersects(box, groupClip);
            if (!draw && (container == null || upcoming.size() >= 8 || !nearViewport(box, groupClip))) continue;
            CharSequence raw = node.getText();
            String text = raw == null ? "" : raw.toString().trim();
            int childCount = node.getChildCount();
            boolean wrapper = childCount > 0 && (node == root || node.isScrollable() || webClass(node.getClassName()));
            TextRegion.Eligibility eligibility = TextRegion.eligibility(text, source, target);
            if (eligibility == TextRegion.Eligibility.SHORT || eligibility == TextRegion.Eligibility.TARGET_SCRIPT) skipped++;
            boolean translatable = eligibility == TextRegion.Eligibility.TRANSLATE;
            for (int index = 0; index < childCount && pending.size() < 450; index++) {
                AccessibilityNodeInfo child = node.getChild(index);
                if (child != null) pending.add(new NodeEntry(child, container, web));
            }
            if (draw && !wrapper && text.length() >= 2 && !box.isEmpty()) {
                int group = container == null ? 0 : container.id();
                areas.add(new ScreenArea(new AreaKey(group, node.hashCode()), new Rect(box), groupClip, false, false));
            }
            if (node.isCheckable() || regions.size() >= 130 || wrapper
                    || !translatable || box.isEmpty()) continue;
            if (!draw) {
                if (!Rect.intersects(box, groupClip) && !node.isClickable()
                        && !node.isFocusable() && childCount == 0) upcoming.add(text);
                continue;
            }
            restoreNativeHeight(node, box, groupClip, web);
            Rect clipped = new Rect(box);
            float lineHeight = estimateLineHeight(box, text);
            int alignment = ReadingOverlay.LEFT;
            int nodeId = node.hashCode();
            GlyphKey glyphKey = new GlyphKey(root.hashCode(), nodeId, text, box.width(), box.height());
            GlyphShape shape = glyphShapes.get(glyphKey);
            if (shape == null && refineBounds && !ScrollMath.moving(lastMotion, SystemClock.uptimeMillis()) && refinements < 12 && raw.length() <= 380
                    && node.getAvailableExtraData().contains(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY)) {
                refinements++;
                GlyphMeasurement measurement = glyphBounds(node, box, groupClip, raw);
                if (measurement != null) {
                    Rect glyphs = measurement.bounds;
                    int leftGap = glyphs.left - box.left;
                    int rightGap = box.right - glyphs.right;
                    if (leftGap > lineHeight * 0.4f && rightGap > lineHeight * 0.4f
                            && Math.abs(leftGap - rightGap) < lineHeight * 0.7f) {
                        alignment = ReadingOverlay.CENTER;
                    } else if (leftGap > lineHeight && rightGap < lineHeight * 0.5f) {
                        alignment = ReadingOverlay.RIGHT;
                    }
                    shape = new GlyphShape(alignment, Math.max(0, box.left - glyphs.left),
                            Math.max(0, box.top - glyphs.top), Math.max(0, glyphs.right - box.right),
                            Math.max(0, glyphs.bottom - box.bottom), measurement.lines);
                    glyphShapes.put(glyphKey, shape);
                }
            }
            if (shape != null) alignment = shape.alignment;
            if (clipped.width() < 10) continue;
            int fontStyle = android.graphics.Typeface.NORMAL;
            if (raw instanceof android.text.Spanned spanned) {
                for (android.text.style.StyleSpan span : spanned.getSpans(0, raw.length(),
                        android.text.style.StyleSpan.class)) {
                    if (spanned.getSpanEnd(span) - spanned.getSpanStart(span) >= raw.length() * 0.8f) {
                        fontStyle |= span.getStyle();
                    }
                }
            }
            int id = container == null ? 0 : container.id();
            TextRegion region = new TextRegion(clipped, null, text, false, lineHeight,
                    alignment, fontStyle, paper, paper, false, ink).inGroup(id, groupClip, web).fromNode(nodeId).withGlyphFallback(shape == null);
            int edge = Math.max(1, Math.round(getResources().getDisplayMetrics().density));
            Rect mask = shape == null ? new Rect(box.left - edge, box.top - edge, box.right + edge, box.bottom + edge)
                    : new Rect(box.left - shape.left, box.top - shape.top,
                        box.right + shape.right, box.bottom + shape.bottom);
            region = region.withCover(mask);
            if (shape != null) region = region.withLines(shape.lines);
            TextRegion style = styles.get(styleKey(region));
            if (style != null) region = region.withColors(style.background, style.backgroundEnd,
                    style.horizontalGradient, style.foreground, style.complexBackgroundFallback)
                    .withAppearance(style.lineHeight, style.alignment, style.fontStyle, style.inkVerified);
            regions.add(region);
            bindings.put(region, new LiveAnchor(node, container, boxReadAt));
        }
        List<TextRegion> unique = new ArrayList<>();
        List<TextRegion> candidates = new ArrayList<>(filterRegions(regions, excluded));
        candidates.sort(TextRegion.COVER_ORDER);
        CoverGeometry.Claims claimed = new CoverGeometry.Claims();
        claimed.reset(candidates.size());
        for (TextRegion region : candidates) {
            Rect box = region.bounds;
            Rect clip = region.clip;
            if (!Rect.intersects(box, clip) || !claimed.claim(box.left, box.top, box.right, box.bottom)) continue;
            unique.add(region);
            if (unique.size() == 65) break;
        }
        unique.sort(Comparator.comparingInt((TextRegion item) -> item.bounds.top)
                .thenComparingInt(item -> item.bounds.left));
        return new NodeScan(unique, bindings, areas, hasWeb, sensitive, inspected, interactiveCount,
                skipped, new ArrayList<>(upcoming));
    }

    private boolean interactive(AccessibilityNodeInfo node, Rect box, Rect screen) {
        if (node.isEditable() || node.isCheckable()
                || (node.getActions() & AccessibilityNodeInfo.ACTION_SET_TEXT) != 0) return true;
        String role = String.valueOf(node.getClassName()).toLowerCase(java.util.Locale.ROOT);
        String id = String.valueOf(node.getViewIdResourceName()).toLowerCase(java.util.Locale.ROOT);
        boolean toolbar = role.endsWith("toolbar") || id.endsWith("/top_app_bar") || id.endsWith("/action_bar")
                || id.endsWith("/toolbar") || id.endsWith("/top_bar");
        if (toolbar && !box.isEmpty() && box.height() < screen.height() / 3) return true;
        boolean small = !box.isEmpty() && box.height() <= Math.min(screen.height() * 0.23,
                getResources().getDisplayMetrics().density * 140);
        if (small && (role.endsWith("button") || role.endsWith("edittext") || role.endsWith("searchview")
                || role.endsWith("spinner") || role.endsWith("seekbar") || role.endsWith("toolbar")
                || role.endsWith("switch") || id.contains("composer") || id.contains("input_bar")
                || id.contains("keyboard") || id.contains("bottom_action"))) return true;
        CharSequence text = node.getText();
        return small && node.isClickable() && (text == null && node.getChildCount() <= 1
                || text != null && text.length() <= 24 && box.width() < screen.width() * 0.65);
    }

    private static List<TextRegion> filterRegions(List<TextRegion> regions, List<Rect> excluded) {
        if (excluded.isEmpty() || regions.isEmpty()) return regions;
        List<TextRegion> reading = new ArrayList<>();
        for (TextRegion region : regions) {
            boolean blocked = false;
            for (Rect area : excluded) {
                Rect overlap = new Rect(region.bounds);
                if (overlap.intersect(area) && (area.contains(region.bounds.centerX(), region.bounds.centerY())
                        || (long) overlap.width() * overlap.height() * 3
                        >= (long) region.bounds.width() * region.bounds.height())) {
                    blocked = true;
                    break;
                }
            }
            if (!blocked) reading.add(region);
        }
        return reading;
    }

    private float estimateLineHeight(Rect bounds, String text) {
        float scale = getResources().getDisplayMetrics().scaledDensity;
        int hardLines = 1;
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '\n') hardLines++;
        int averageWidth = Math.max(1, Math.round(7.5f * scale));
        int lines = Math.max(hardLines, (int) Math.ceil((float) text.length() * averageWidth / bounds.width()));
        if (bounds.height() < 36 * scale || lines == 1) {
            return Math.min(bounds.height(), Math.max(18 * scale, bounds.height() * 0.80f));
        }
        return Math.max(13 * scale, Math.min(32 * scale, (float) bounds.height() / lines));
    }

    private GlyphMeasurement glyphBounds(AccessibilityNodeInfo node, Rect original, Rect viewport, CharSequence raw) {
        android.os.Bundle extras = new android.os.Bundle();
        extras.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, 0);
        extras.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, raw.length());
        String field = AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY;
        if (!node.refreshWithExtraData(field, extras)) return null;
        Rect refreshed = new Rect();
        node.getBoundsInScreen(refreshed);
        if (!original.equals(refreshed)) return null;
        Rect limits = new Rect(original);
        int overhang = Math.max(1, Math.round(3 * getResources().getDisplayMetrics().density));
        limits.inset(-overhang, -overhang);
        if (!limits.intersect(viewport)) return null;
        Parcelable[] values = node.getExtras().getParcelableArray(field);
        if (values == null) return null;
        Rect bounds = new Rect();
        boolean complete = CoverGeometry.completeGlyphCoverage(raw, values.length, index -> {
            if (!(values[index] instanceof android.graphics.RectF glyph) || glyph.isEmpty()) return false;
            Rect rounded = new Rect();
            glyph.roundOut(rounded);
            if (!rounded.intersect(limits)) return false;
            bounds.union(rounded);
            return true;
        });
        if (!complete) return null;
        int lines = 0;
        float rowTop = 0, rowBottom = 0;
        for (int i = 0; i < values.length; i++) {
            if (Character.isWhitespace(raw.charAt(i))) continue;
            android.graphics.RectF glyph = (android.graphics.RectF) values[i];
            if (lines == 0 || glyph.top >= rowBottom) {
                lines++;
                rowTop = glyph.top;
                rowBottom = glyph.bottom;
            } else if (glyph.bottom <= rowTop) {
                return new GlyphMeasurement(bounds, null);
            } else {
                rowTop = Math.min(rowTop, glyph.top);
                rowBottom = Math.max(rowBottom, glyph.bottom);
            }
        }
        return new GlyphMeasurement(bounds, new TextRegion.Lines(lines,
                Math.max(0, bounds.top - original.top), Math.max(0, original.bottom - bounds.bottom)));
    }

    @android.annotation.TargetApi(34)
    private void capture(int id, String from, String to) {
        if (ScrollMath.moving(lastMotion, SystemClock.uptimeMillis())) return;
        long snapshotStarted = System.nanoTime();
        lastCapture = SystemClock.uptimeMillis();
        capturing = true;
        int version = scene;
        int epoch = windowEpoch;
        boolean refreshOcr = visualDirty;
        visualDirty = false;
        Rect frame = new Rect(viewport);
        try {
            takeScreenshotOfWindow(id, images, new TakeScreenshotCallback() {
                @Override public void onSuccess(ScreenshotResult screenshot) {
                    Bitmap readable = null;
                    try (HardwareBuffer buffer = screenshot.getHardwareBuffer()) {
                        Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.getColorSpace());
                        if (hardware != null) {
                            try {
                                readable = hardware.copy(Bitmap.Config.ARGB_8888, false);
                            } finally {
                                hardware.recycle();
                            }
                        }
                    } catch (RuntimeException ignored) {
                        // A discarded surface can invalidate a frame while the user switches apps.
                    }
                    Bitmap bitmap = readable;
                    handler.post(() -> {
                        if (destroyed || epoch != windowEpoch || id != windowId) {
                            if (bitmap != null) bitmap.recycle();
                            capturing = false;
                            recordSnapshot(snapshotStarted, -1, -1, true);
                            return;
                        }
                        if (secureWindow != id && verifiedWindow != id) {
                            verifiedWindow = id;
                            if (bitmap != null) bitmap.recycle();
                            capturing = false;
                            visualDirty = true;
                            schedule(0, true);
                            recordSnapshot(snapshotStarted, DiagnosticsRecorder.microsSince(snapshotStarted), -1, false);
                            return;
                        }
                        readImage(bitmap, version, id, frame, from, to, refreshOcr, snapshotStarted);
                    });
                }

                @Override public void onFailure(int error) {
                    handler.post(() -> {
                        capturing = false;
                        if (destroyed || epoch != windowEpoch || id != windowId) {
                            recordSnapshot(snapshotStarted, -1, -1, true);
                            return;
                        }
                        recordSnapshot(snapshotStarted, -1, -1, false);
                        if (error == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                            if (secureWindow != id) recordWindow(DiagnosticsRecorder.Window.PROTECTED_WINDOW_SKIPPED);
                            secureWindow = id;
                            verifiedWindow = -1;
                            syncControl();
                            translator.stopOnline();
                            clearContent();
                        } else {
                            visualDirty = true;
                        }
                    });
                }
            });
        } catch (RuntimeException ignored) {
            capturing = false;
            visualDirty = true;
            recordSnapshot(snapshotStarted, -1, -1, false);
        }
    }

    private void recordSnapshot(long started, long pickUs, long ocrUs, boolean stale) {
        DIAG.pipeline(stale ? DiagnosticsRecorder.Pipeline.STALE_SNAPSHOT : DiagnosticsRecorder.Pipeline.SNAPSHOT_OCR,
                DiagnosticsRecorder.microsSince(started), -1, pickUs, ocrUs, -1, stale ? 1 : 0);
    }

    private void readImage(Bitmap bitmap, int version, int id, Rect frame, String from, String to,
                           boolean refreshOcr, long snapshotStarted) {
        if (bitmap == null || destroyed || version != scene || !isActive()) {
            recordSnapshot(snapshotStarted, -1, -1, destroyed || version != scene || !isActive());
            if (bitmap != null) bitmap.recycle();
            if (!destroyed && version == scene) visualDirty = true;
            capturing = false;
            return;
        }
        List<TextRegion> nativeSnapshot = visible;
        List<TextRegion> imageSnapshot = imageText;
        Map<String, Long> fingerprints = new HashMap<>(imageFingerprints);
        images.execute(() -> {
            Map<String, TextRegion> samples = new HashMap<>();
            List<TextRegion> checked = new ArrayList<>();
            try {
                for (TextRegion item : nativeSnapshot) {
                    TextRegion styled = ImageReading.sample(item, bitmap, frame);
                    samples.put(styleKey(styled), styled);
                }
                for (TextRegion item : imageSnapshot) {
                    Long fingerprint = fingerprints.get(styleKey(item));
                    if (fingerprint != null && Long.bitCount(fingerprint
                            ^ ImageReading.fingerprint(item, bitmap, frame)) <= 10) checked.add(item);
                }
                long pickUs = DiagnosticsRecorder.microsSince(snapshotStarted);
                handler.post(() -> applyImage(bitmap, version, id, frame, from, to,
                        refreshOcr, samples, imageSnapshot, checked, snapshotStarted, pickUs));
            } catch (RuntimeException unavailable) {
                recordSnapshot(snapshotStarted, -1, -1, false);
                bitmap.recycle();
                handler.post(() -> capturing = false);
            }
        });
    }

    private void applyImage(Bitmap bitmap, int version, int id, Rect frame, String from, String to,
                            boolean refreshOcr, Map<String, TextRegion> samples,
                            List<TextRegion> imageSnapshot, List<TextRegion> checked,
                            long snapshotStarted, long pickUs) {
        if (destroyed || id != windowId || version != scene || !isActive()) {
            recordSnapshot(snapshotStarted, pickUs, -1, true);
            bitmap.recycle();
            capturing = false;
            return;
        }
        styleCache.putAll(samples);
        if (styleCache.size() > 550) {
            styleCache.clear();
            styleCache.putAll(samples);
        }
        List<TextRegion> nativeText = new ArrayList<>();
        for (TextRegion item : visible) {
            TextRegion style = samples.get(styleKey(item));
            nativeText.add(style == null ? item : item.withColors(style.background, style.backgroundEnd,
                    style.horizontalGradient, style.foreground, style.complexBackgroundFallback).withAppearance(style.lineHeight,
                    style.alignment, style.fontStyle, style.inkVerified));
        }
        visible = nativeText;
        boolean imageChanged = checked.size() != imageSnapshot.size();
        if (imageChanged) imageText = removeAccessibleText(checked);
        submitAndRender();
        long now = SystemClock.uptimeMillis();
        if (!SettingsStore.ocr(this) || !refreshOcr && !imageChanged && now - lastOcr < 1950) {
            recordSnapshot(snapshotStarted, pickUs, -1, false);
            bitmap.recycle();
            capturing = false;
            return;
        }
        lastOcr = now;
        String ocrSource = "auto".equals(from) ? SettingsStore.source(this) : from;
        TextRecognizer recognizer = recognizers.computeIfAbsent(ocrSource, ImageReading::recognizer);
        long ocrStarted = System.nanoTime();
        recognizer.process(InputImage.fromBitmap(bitmap, 0)).addOnCompleteListener(task -> {
            if (destroyed || version != scene || !isActive() || !task.isSuccessful()) {
                recordSnapshot(snapshotStarted, pickUs, DiagnosticsRecorder.microsSince(ocrStarted),
                        destroyed || version != scene || !isActive());
                bitmap.recycle();
                capturing = false;
                return;
            }
            List<Rect> textAreas = accessibleTextAreas;
            images.execute(() -> {
                List<TextRegion> styled = new ArrayList<>();
                Map<String, Long> fingerprints = new HashMap<>();
                try {
                    int[] skips = {0};
                    List<TextRegion> found = ImageReading.regions(task.getResult(), frame, bitmap.getWidth(),
                            bitmap.getHeight(), textAreas, from, to, count -> skips[0] += count);
                    for (TextRegion item : found) {
                        TextRegion region = ImageReading.sample(item, bitmap, frame);
                        styled.add(region);
                        fingerprints.put(styleKey(region), ImageReading.fingerprint(region, bitmap, frame));
                    }
                    handler.post(() -> {
                        capturing = false;
                        boolean stale = destroyed || version != scene || !isActive();
                        if (stale) {
                            recordSnapshot(snapshotStarted, pickUs, DiagnosticsRecorder.microsSince(ocrStarted), true);
                            return;
                        }
                        translator.recordInputSkips(this, skips[0]);
                        imageFingerprints.clear();
                        imageFingerprints.putAll(fingerprints);
                        imageText = removeAccessibleText(styled);
                        long ocrUs = DiagnosticsRecorder.microsSince(ocrStarted);
                        submitAndRender();
                        recordSnapshot(snapshotStarted, pickUs, ocrUs, false);
                    });
                } catch (RuntimeException unavailable) {
                    recordSnapshot(snapshotStarted, pickUs, DiagnosticsRecorder.microsSince(ocrStarted), false);
                    handler.post(() -> capturing = false);
                } finally {
                    bitmap.recycle();
                }
            });
        });
    }

    private String styleKey(TextRegion region) {
        return region.source + '\n' + region.group + ':' + region.bounds.left + ':'
                + region.bounds.width() + ':' + region.bounds.height();
    }

    private void prepareOverlay() {
        if (overlay != null) return;
        ReadingOverlay candidate = new ReadingOverlay(this, this::scheduleRender);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.setTitle("轻译译文");
        if (Build.VERSION.SDK_INT >= 30) params.setFitInsetsTypes(0);
        try {
            windowManager.addView(candidate, params);
            overlay = candidate;
            if (control != null) control.adjust();
        } catch (WindowManager.BadTokenException ignored) {
            candidate.release();
        }
    }

    private void detachOverlay() {
        if (overlay == null) return;
        overlay.removeCallbacks(renderCached);
        renderQueued = false;
        overlay.release();
        windowManager.removeViewImmediate(overlay);
        overlay = null;
    }

    private void submitAndRender() {
        String from = SettingsStore.source(this);
        String to = SettingsStore.target(this);
        Set<String> strings = new LinkedHashSet<>();
        for (TextRegion region : visible) strings.add(region.source);
        for (TextRegion region : imageText) strings.add(region.source);

        boolean online = SettingsStore.online(this);
        if ((!strings.isEmpty() || !upcomingText.isEmpty()) && (!online || Build.VERSION.SDK_INT < 34 || verifiedWindow == windowId)) {
            translator.submit(this, from, to, online, strings, upcomingText);
        } else {
            translator.discardPending();
        }
        render();
    }

    private void render() {
        if (overlay == null) return;
        if (!isActive() || windowId < 0
                || SettingsStore.online(this) && Build.VERSION.SDK_INT >= 34 && verifiedWindow != windowId) {
            overlay.clear();
            return;
        }
        List<TextRegion> frame = new ArrayList<>(visible);
        frame.addAll(imageText);
        overlay.update(frame, viewport, SettingsStore.source(this), SettingsStore.target(this),
                SettingsStore.online(this), SettingsStore.fontScale(this),
                SettingsStore.compare(this), protectedAreas, accessibleTextAreas,
                ScrollMath.moving(lastMotion, SystemClock.uptimeMillis()), region -> {
                    if (region.fromImage) return true;
                    LiveAnchor anchor = anchors.get(RegionKey.of(region));
                    return anchor != null && !anchor.pending;
                });
        if (overlay.hasTranslations()) requestAnchors(80);
    }

    private void clearContent() {
        visible = Collections.emptyList();
        anchors.clear();
        groupOrigins.clear();
        groupSampleTimes.clear();
        groupClips.clear();
        visualMotionAt = 0;
        batchRetryAt.clear();
        clipSampleTimes.clear();
        responsiveBatchGroup = 0;
        handler.removeCallbacks(originTick);
        originScheduled = false;
        movingGroup = 0;
        verticalScrolls.clear();
        nativeOrigins.clear();
        if (pendingScrollEvent != null) {
            pendingScrollEvent.recycle();
            pendingScrollEvent = null;
        }
        remainingAtRest = 0;
        anchorCursor = 0;
        handler.removeCallbacks(anchorTick);
        anchorScheduled = false;
        imageText = Collections.emptyList();
        upcomingText = Collections.emptyList();
        sceneAreas = Collections.emptyList();
        protectedAreas = Collections.emptyList();
        accessibleTextAreas = Collections.emptyList();
        if (groups != null) groups.clear();
        imageFingerprints.clear();
        translator.discardPending();
        if (overlay != null) overlay.clear();
    }

    private void clearScene() {
        translator.stopOnline();
        clearWindowGeometry();
        windowId = -1;
        currentPackage = "";
    }

    private void clearWindowGeometry() {
        scene++;
        lastMotion = 0;
        scrollSequence++;
        contentRevision++;
        handler.removeCallbacks(settleScroll);
        windowEpoch++;
        webWindow = false;
        protectedAreas = Collections.emptyList();
        secureWindow = -1;
        verifiedWindow = -1;
        lastOcr = 0;
        viewport = new Rect();
        visualDirty = true;
        styleCache.clear();
        glyphShapes.evictAll();
        clearContent();
    }

    enum ForegroundChange {
        NONE, RESIZED, REPLACED;

        static ForegroundChange between(int previousId, String previousOwner, int id, String owner, boolean sameBounds) {
            if (previousId != id || !previousOwner.equals(owner)) return REPLACED;
            return sameBounds ? NONE : RESIZED;
        }
    }

    private record GlyphKey(int root, int node, String text, int width, int height) {}
    private record GlyphMeasurement(Rect bounds, TextRegion.Lines lines) {}
    private record GlyphShape(int alignment, int left, int top, int right, int bottom, TextRegion.Lines lines) {}
    private record RegionKey(int group, int node, String text) {
        static RegionKey of(TextRegion region) { return new RegionKey(region.group, region.nodeId, region.source); }
    }
    private record Foreground(int id, String owner, Rect bounds, AccessibilityNodeInfo root) {}
    private static final class LiveAnchor {
        AccessibilityNodeInfo node;
        final ScrollGroups.Container container;
        long readAt;
        final CoverGeometry.Placement placement;
        boolean pending, independent, sharedMotion, provisional;
        ScrollMath.Paragraph paragraph;
        ParagraphQuery.Signature lookup;

        LiveAnchor(AccessibilityNodeInfo node, ScrollGroups.Container container, long readAt) {
            this.node = node;
            this.container = container;
            this.readAt = readAt;
            placement = new CoverGeometry.Placement(readAt);
        }

        ScrollMath.Shift observedOrigin(Rect screenBounds) {
            return paragraph.originAt(screenBounds.left, screenBounds.top);
        }
    }
    private record AnchorRequest(RegionKey key, AccessibilityNodeInfo node, ScrollGroups.Container container, boolean web) {}
    private record AnchorReading(AccessibilityNodeInfo node, Rect bounds, Rect clip, long startedAt, long readAt) {}
    private record AreaKey(int group, int node) {}
    private record ScreenArea(AreaKey key, Rect bounds, Rect clip, boolean control, boolean pinned) {}
    private record AreaPlacement(ScreenArea area, ScrollMath.Shift origin) {}
    private static final class NativeOrigin {
        final ScrollMath.Shift first, initialGroup;
        ScrollMath.Shift last;

        NativeOrigin(ScrollMath.Shift first, ScrollMath.Shift initialGroup) {
            this.first = first;
            this.initialGroup = initialGroup;
            last = first;
        }
        ScrollMath.Shift at(ScrollMath.Shift current) {
            return new ScrollMath.Shift(initialGroup.x() + current.x() - first.x(), initialGroup.y() + current.y() - first.y());
        }
    }
    private record NodeScan(List<TextRegion> regions, Map<TextRegion, LiveAnchor> bindings,
                            List<ScreenArea> areas, boolean web,
                            boolean sensitive, int inspected, int interactive, int skipped, List<String> upcoming) {}
    private record NodeEntry(AccessibilityNodeInfo node, ScrollGroups.Container container, boolean web, long acquiredAt) {
        NodeEntry(AccessibilityNodeInfo node, ScrollGroups.Container container, boolean web) {
            this(node, container, web, SystemClock.elapsedRealtimeNanos());
        }
    }
}
