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

    private int movingScanInterval() {
        boolean supported = overlay != null && movingGroup != 0
                && overlay.hasFreshFlow(movingGroup, SystemClock.elapsedRealtimeNanos());
        return ScrollFollow.treeIntervalMs(supported);
    }
    private static final int ANCHORS_PER_READ = 12;
    private static final int MAX_MOVING_SCAN_AGE_MS = (int) ScrollFollow.MAX_AGE_MS;
    private boolean webWindow;
    private long visualMotionAt;
    private final Runnable screenMotion = this::screenMotionObserved;
    private final Runnable shareReferenceDemand = this::queueShareReference;
    private final Runnable shareReferenceTick = this::bootstrapShareReference;
    private final ExecutorService shareReferenceReader = Executors.newSingleThreadExecutor();
    private long shareBootstrapGeneration = -1, shareBootstrapUntil;
    private long shareReferenceAttempt, shareReferenceTicket;
    private boolean shareReferenceInFlight;
    private final ScreenShareService.FlowListener screenFlow = this::screenFlowObserved;

    private void screenFlowObserved(int epoch, int id, long from, long to, float dy) {
        if (epoch != windowEpoch || id != windowId || secureWindow == id || verifiedWindow != id
                || overlay == null || !isActive()) return;
        int group = movingGroup;
        if (group == 0) {
            for (TextRegion r : visible) {
                if (r.group == 0 || r.fromImage) continue;
                if (group != 0 && group != r.group) return;
                group = r.group;
            }
        }
        if (group == 0) return;
        if (dy != 0) {
            long now = SystemClock.uptimeMillis();
            // Wake the regular measurement path, without adding a full OCR pass per frame.
            if (!ScrollMath.moving(Math.max(lastMotion, visualMotionAt), now)) screenMotionObserved();
            else { visualMotionAt = now; requestAnchors(0); }
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_STEP_ACCEPTED, 1);
        }
        List<TextRegion> eligible = new ArrayList<>();
        for (TextRegion r : visible) if (r.group == group) {
            LiveAnchor a = anchors.get(RegionKey.of(r));
            if (a != null && a.node != null && !a.pending && !a.guard.hidden()
                    && movesWithContainer(a) && !visualProtects(a)) eligible.add(r);
        }
        if (!eligible.isEmpty()) {
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_ELIGIBLE_BLOCKS, eligible.size());
            overlay.flowFrame(group, eligible, from, to, dy);
        }
    }


    private void screenMotionObserved() {
        if (!isActive() || windowId < 0 || secureWindow == windowId
                || Build.VERSION.SDK_INT >= 34 && verifiedWindow != windowId) return;
        DIAG.screenMotionHint();
        visualMotionAt = SystemClock.uptimeMillis();
        if (capturing || !imageText.isEmpty()) {
            scene++;
            visualDirty = true;
            if (dropMovedOcr()) render();
        }
        requestAnchors(0);
        captureVisualDuringMotion();
        handler.removeCallbacks(visualSettle);
        handler.postDelayed(visualSettle, ScrollMath.SETTLE_MS);
    }
    private long nextDiagnosticDisplayCheck;
    private int diagnosticDisplayHz;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = this::scan;
    private final TranslationEngine translator = TranslationEngine.INSTANCE;
    // English recognition must not queue behind or block visual scroll tracking.
    private PaddleReader paddle;
    private final ExecutorService englishReader = Executors.newSingleThreadExecutor();
    private final ExecutorService images = Executors.newSingleThreadExecutor(work -> new Thread(() -> {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        work.run();
    }, "Qingi image"));
    private final ExecutorService treeReader = Executors.newSingleThreadExecutor();
    private final ExecutorService anchorReader = Executors.newSingleThreadExecutor();
    private final ExecutorService paragraphReader = Executors.newSingleThreadExecutor();
    private final ExecutorService scrollReader = Executors.newFixedThreadPool(2);
    private final Runnable originTick = this::readGroupOrigin;
    private boolean originScheduled, readingOrigin;
    private int movingGroup, readingDirection;
    private AccessibilityEvent pendingScrollEvent;
    private boolean resolvingScroll;
    private final Runnable anchorTick = this::readAnchors;
    private boolean freshnessScheduled;
    private final Runnable freshnessTick = () -> {
        freshnessScheduled = false;
        render();
    };
    private SharedPreferences settings;
    private boolean readingTree;
    private volatile int windowEpoch;
    private final android.util.LruCache<GlyphKey, GlyphShape> glyphShapes = new android.util.LruCache<>(180);
    private final FragmentCache fragmentCache = new FragmentCache();
    private boolean renderQueued;
    private final Runnable renderCached = this::renderAfterQueue;
    private List<Rect> protectedAreas = Collections.emptyList();
    private List<Rect> blockingWindows = Collections.emptyList();
    private List<Rect> accessibleTextAreas = Collections.emptyList();
    private List<AreaPlacement> sceneAreas = Collections.emptyList();
    private final Map<String, TextRecognizer> recognizers = new HashMap<>();
    private final Map<String, TextRegion> styleCache = new HashMap<>();
    private List<TextRegion> visible = Collections.emptyList();
    private final Map<RegionKey, LiveAnchor> anchors = new LinkedHashMap<>();
    private final Map<Integer, ScrollMath.Shift> groupOrigins = new HashMap<>();
    private final Map<Integer, ScrollFollow.Lead> motionLeads = new HashMap<>();
    private final Map<Integer, Long> groupSampleTimes = new HashMap<>();
    private final Map<Integer, Rect> groupClips = new HashMap<>();
    private final Map<Integer, Long> clipSampleTimes = new HashMap<>();
    private boolean readingParagraphs;
    private int responsiveBatchGroup;
    private final Map<Integer, ParagraphQuery.Retry> batchRetries = new HashMap<>();
    private final Map<Integer, ScrollMath.VerticalScroll> verticalScrolls = new HashMap<>();
    private final Map<Integer, NativeOrigin> nativeOrigins = new HashMap<>();
    private boolean readingAnchors, anchorScheduled;
    private int anchorCursor, remainingAtRest;
    private volatile int contentRevision;
    private long treeDebounceUntil;
    private long lastAnchorRead, nextAnchorRead, lastGeometryReport;
    private List<AheadReading.Candidate> upcomingText = Collections.emptyList();
    private List<TextRegion> imageText = Collections.emptyList();
    private WindowManager windowManager;
    private ScrollGroups groups;
    private FloatingControl control;
    private ReadingOverlay overlay;
    private Rect viewport = new Rect();
    private String currentPackage = "";
    private int windowId = -1;
    private volatile int scene;
    private int secureWindow = -1;
    private int verifiedWindow = -1;
    private boolean sensitiveContent;
    private long lastOcr, lastOcrRetry, lastOcrApplied;
    private final Map<String, Long> imageFingerprints = new HashMap<>();
    private volatile long lastMotion;
    private volatile int scrollSequence;
    private final Runnable settleScroll = this::finishScroll;
    private long lastCapture;
    private final Map<RegionKey, VisualAnchor.Sample> visualTemplates = new LinkedHashMap<>();
    private final Runnable visualSettle = this::captureAfterSettle;

    private record VisualInput(RegionKey key, int top, Rect clip, Rect bounds,
                               boolean seedable, VisualAnchor.Sample seed) {}
    private record VisualResult(Map<RegionKey, VisualAnchor.Sample> seeds, Map<RegionKey, Integer> tops) {}

    private long nextScan;
    private long lastNativeScan;
    private boolean visualDirty;
    private boolean capturing;
    private boolean scheduled;
    private volatile boolean destroyed;

    private boolean screenReceiverRegistered;
    private final android.content.BroadcastReceiver screenReceiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context context, android.content.Intent intent) {
            if (destroyed || intent == null) return;
            String action = intent.getAction();
            if (android.content.Intent.ACTION_SCREEN_OFF.equals(action)) {
                handler.removeCallbacks(tick);
                scheduled = false;
                handler.removeCallbacks(reportTick);
                syncControl(false);
                if (windowId >= 0) clearScene();
                detachOverlay();
            } else if (android.content.Intent.ACTION_SCREEN_ON.equals(action)
                    || android.content.Intent.ACTION_USER_PRESENT.equals(action)) {
                boolean awake = unlocked();
                syncControl(awake);
                if (awake && isActive()) {
                    handler.removeCallbacks(reportTick);
                    handler.postDelayed(reportTick, 5000);
                    schedule(0, true);
                }
            }
        }
    };

    private final Runnable reportTick = new Runnable() {
        @Override public void run() {
            ReadingReports.checkpoint(ReadingService.this, false);
            handler.postDelayed(this, 5000);
        }
    };

    private final BergamotPacks.Listener packListener=this::onPackChange;
    private void onPackChange(boolean progressOnly){
        if(progressOnly || destroyed || !isActive() || SettingsStore.online(this)
                || !SettingsStore.prefs(this).getBoolean(SettingsStore.BERGAMOT,false)) return;
        if(BergamotPacks.get(this).complete(SettingsStore.source(this),SettingsStore.target(this)))
            schedule(0,true);
    }

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        ScreenShareService.motionDetected = screenMotion;
        ScreenShareService.flowListener = screenFlow;
        ScreenShareService.referenceRequested = shareReferenceDemand;
        windowManager = getSystemService(WindowManager.class);
        if (groups == null) groups = new ScrollGroups();
        if (control == null) control = new FloatingControl(this, windowManager);
        settings = SettingsStore.prefs(this);
        syncControl();
        settings.registerOnSharedPreferenceChangeListener(this);
        translator.addListener(this);
        BergamotPacks.get(this).listen(packListener);
        getSharedPreferences("report-state", MODE_PRIVATE).edit().putLong("connected", System.currentTimeMillis()).apply();
        recordWindow(DiagnosticsRecorder.Window.SERVICE_CONNECTED);
        if (!screenReceiverRegistered) {
            android.content.IntentFilter filter = new android.content.IntentFilter();
            filter.addAction(android.content.Intent.ACTION_SCREEN_OFF);
            filter.addAction(android.content.Intent.ACTION_SCREEN_ON);
            filter.addAction(android.content.Intent.ACTION_USER_PRESENT);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenReceiver, filter);
            }
            screenReceiverRegistered = true;
        }
        handler.removeCallbacks(reportTick);
        if (isActive() && unlocked()) handler.postDelayed(reportTick, 5000);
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
            if (Build.VERSION.SDK_INT >= 28) {
                int dy = event.getScrollDeltaY();
                if (dy > 1 || dy < -1) {
                    int newDirection = Integer.signum(dy);
                    if (readingDirection != newDirection) {
                        readingDirection = newDirection;
                        translator.reorderPrefetch(AheadReading.rank(upcomingText, movingGroup, readingDirection));
                    }
                }
            }
            followAbsoluteScroll(event);
            handler.removeCallbacks(settleScroll);
            handler.postAtTime(settleScroll, lastMotion + ScrollMath.SETTLE_MS);
            scene++;
            visualDirty = true;
            updateScrollDiagnostics(lastMotion);
            groups.scrolling(lastMotion);
            requestOrigin(0);
            requestAnchors(0);
            if (dropMovedOcr()) render();
            if (Build.VERSION.SDK_INT >= 28 && Math.abs((long) event.getScrollDeltaY()) >= 40)
                captureVisualDuringMotion();
            schedule(Math.max(12, movingScanInterval() - (lastMotion - lastNativeScan)), true);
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
        if (SettingsStore.PADDLE.equals(key) || SettingsStore.ACTIVE.equals(key)) {
            if (!isActive() || !prefs.getBoolean(SettingsStore.PADDLE,false)) englishReader.execute(this::releasePaddle);
        }
        if (SettingsStore.ACTIVE.equals(key) && !isActive() || SettingsStore.BERGAMOT.equals(key)) {
            translator.closeBergamot();
        }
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
        } else if (SettingsStore.OCR.equals(key) || SettingsStore.ENGLISH_OCR.equals(key)) {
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
            ScreenShareService.flowListener = null;
            if (ScreenShareService.referenceRequested == shareReferenceDemand) ScreenShareService.referenceRequested = null;
            ScreenShareService.clearReference();
            stopService(new android.content.Intent(this, ScreenShareService.class));
        }
        handler.removeCallbacksAndMessages(null);
        if (screenReceiverRegistered) {
            try { unregisterReceiver(screenReceiver); } catch (IllegalArgumentException ignored) {}
            screenReceiverRegistered = false;
        }
        if (settings != null) settings.unregisterOnSharedPreferenceChangeListener(this);
        BergamotPacks.get(this).unlisten(packListener);
        translator.removeListener(this);
        translator.stopOnline();
        if (control != null) control.hide();
        if (groups != null) groups.clear();
        detachOverlay();
        translator.closeBergamot();
        englishReader.execute(this::releasePaddle);
        englishReader.shutdown();
        images.shutdown();
        shareReferenceReader.shutdown();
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
            handler.removeCallbacks(reportTick);
            return;
        }
        if (!unlocked) {
            if (windowId >= 0) clearScene();
            detachOverlay();
            handler.removeCallbacks(reportTick);
            return;
        }

        long now = SystemClock.uptimeMillis();
        updateScrollDiagnostics(now);
        groups.reportIdle(now);
        scheduleNextScan(now);
        if (readingTree) return;
        boolean startedMoving = ScrollMath.moving(lastMotion, now);
        long untilNextMotionScan = movingScanInterval() - (now - lastNativeScan);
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
        boolean mayCollect = now >= treeDebounceUntil;
        ScanRun run = new ScanRun(epoch, revisionAtStart, motionAtStart, startedMoving);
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
            boolean traversed = mayCollect && foreground != null && foreground.root != null
                    && (Build.VERSION.SDK_INT < 34 || change == ForegroundChange.NONE && verified == foreground.id);
            if (traversed) {
                long scanStarted = System.nanoTime();
                sampledAt = SystemClock.uptimeMillis();
                readBeganAt = SystemClock.elapsedRealtimeNanos();
                try {
                    android.os.Trace.beginSection("Qingi/SCAN_READ");
                    try { result = collect(foreground.root, foreground.bounds, source, target, refine, run, styles); }
                    finally { android.os.Trace.endSection(); }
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
                if (run.cancelled) {
                    DIAG.scan(DiagnosticsRecorder.Pipeline.SCAN_CANCELLED_EARLY, DiagnosticsRecorder.microsSince(pipelineStarted),
                            foregroundUs, scanDuration, 1);
                    schedule(ScanTuning.cancelledRetryMs(ScrollMath.moving(lastMotion, SystemClock.uptimeMillis())), true);
                    return;
                }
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
                boolean changedWindows = !blockingWindows.equals(found.blocking);
                blockingWindows = found.blocking;
                if (changedWindows) render();
                long appliedAt = SystemClock.uptimeMillis();
                if (Build.VERSION.SDK_INT >= 34 && verifiedWindow != windowId) {
                    if (secureWindow != windowId && !capturing && !ScrollMath.moving(lastMotion, appliedAt)
                            && appliedAt - lastCapture >= 360) {
                        capture(windowId, source, target);
                    }
                    schedule(secureWindow == windowId ? 500 : 115, true);
                    return;
                }
                if (!mayCollect || appliedAt < treeDebounceUntil) {
                    schedule(Math.max(0, treeDebounceUntil - appliedAt), true);
                    return;
                }
                boolean moving = ScrollMath.moving(lastMotion, appliedAt);
                if (observedChange == ForegroundChange.NONE && (finished == null || !finished.sensitive)
                        && (revisionAtStart != contentRevision || (moving ? finished == null || appliedAt - readBegan > MAX_MOVING_SCAN_AGE_MS
                            : startedMoving || motionAtStart != scrollSequence))) {
                    DIAG.scan(DiagnosticsRecorder.Pipeline.STALE_SCAN, DiagnosticsRecorder.microsSince(pipelineStarted),
                            foregroundUs, scanDuration, 1);
                    if (moving) requestAnchors(0);
                    else schedule(0, true);
                    return;
                }
                long commit = System.nanoTime();
                android.os.Trace.beginSection("Qingi/SCAN_APPLY");
                try { applyScan(finished, scanStartedAt, moving); }
                finally { android.os.Trace.endSection(); recordMainStep(DiagnosticsRecorder.Pipeline.SCAN_APPLY, commit); }
                DIAG.scan(moving ? DiagnosticsRecorder.Pipeline.MOTION_SCAN_UPDATE : DiagnosticsRecorder.Pipeline.SCAN_UPDATE,
                        DiagnosticsRecorder.microsSince(pipelineStarted),
                        foregroundUs, scanDuration, 0);
                if (Build.VERSION.SDK_INT >= 34 && !capturing && !moving
                        && appliedAt - lastCapture >= 360
                        && (visualDirty && (!visible.isEmpty() || SettingsStore.ocr(this))
                            || SettingsStore.ocr(this) && (!imageText.isEmpty() && appliedAt - lastCapture >= 650
                                || visible.size() < 4 && appliedAt - lastCapture >= 1400))) {
                    capture(windowId, source, target);
                }
            });
        });
    }

    private void scheduleNextScan(long now) {
        // Scroll events still schedule discovery. This is a slower safety check for
        // providers that don't emit events, not a full-tree loop at the event rate.
        schedule(ScanTuning.safetyScanMs(now - lastMotion < 320, !imageText.isEmpty()), false);
    }

    private void recordMainStep(DiagnosticsRecorder.Pipeline step, long started) {
        DIAG.pipeline(step, DiagnosticsRecorder.microsSince(started), -1, -1, -1, -1, 0);
    }

    private void finishScroll() {
        if (!isActive()) return;
        long now = SystemClock.uptimeMillis();
        if (ScrollMath.moving(lastMotion, now)) return;
        groups.reportIdle(now);
        movingGroup = 0;
        motionLeads.clear();
        render();
        remainingAtRest = visible.size();
        handler.removeCallbacks(visualSettle);
        handler.post(visualSettle);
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
        sensitiveContent = results.sensitive;
        if (sensitiveContent) {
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
        imageText = filterImageText(imageText);
        if (imageText.isEmpty()) imageFingerprints.clear();
        prepareOverlay();
        if (overlay != null) overlay.scanStats(results.inspected, results.interactive);
        submitAndRender();
        if (moving || remainingAtRest > 0) requestAnchors(0);
        if (ScreenShareService.active && ScreenShareService.reference == null) queueShareReference();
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
                    if (visualBlocks(current, positioned.bounds.top)) next.add(prior);
                    else {
                        next.add(positioned);
                        current.placement.scanned(incoming.readAt);
                    }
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
            // A fresh glyph observation can recover the original paragraph start. Only
            // retain the prior line map when this scan did not obtain one.
            if (observed.lines == null && prior.lines != null) observed = observed.withLines(prior.lines);
        }
        Rect placement = paragraphBounds(prior, observed.bounds, observed.clip);
        if (!placement.equals(observed.bounds)) {
            TextRegion retained = prior.atPosition(placement, observed.clip);
            // Do not use the glyph inset of a cropped rectangle as the full paragraph start.
            if (placement.top == observed.bounds.top && observed.lines != null) retained = retained.withLines(observed.lines);
            return retained;
        }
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
        ScrollFollow.Lead lead = motionLeads.computeIfAbsent(group, unused -> new ScrollFollow.Lead());
        if (diagnosticDisplayHz > 0) lead.setFrameIntervalSec(1f / diagnosticDisplayHz);
        lead.observe(offset.y(), sampledAt);
        ScrollMath.Shift priorOrigin = origin(group);
        // Gemini closed loop: correct prediction to the new anchor when origin moved
        if (!offset.equals(priorOrigin)) {
            float residual = lead.correctToAnchor(offset.y());
            groups.predictionSnapshot(lead.predictedY(), true, offset.y(), residual);
        } else {
            groups.predictionSnapshot(lead.predictedY(), false, 0, 0f);
        }
        if (offset.equals(priorOrigin)) return;
        int deltaY = Math.round(offset.y() - priorOrigin.y());
        if (Math.abs(deltaY) >= 2 && readingDirection != -Integer.signum(deltaY)) {
            readingDirection = -Integer.signum(deltaY);
            translator.reorderPrefetch(AheadReading.rank(upcomingText, group, readingDirection));
        }
        groupSampleTimes.put(group, sampledAt);
        groupOrigins.put(group, offset);
        movingGroup = group;
        List<TextRegion> next = new ArrayList<>(visible.size());
        List<ReadingOverlay.Follow> moved = new ArrayList<>();
        for (TextRegion region : visible) {
            LiveAnchor anchor = anchors.get(RegionKey.of(region));
            if (region.group == group && anchor != null && movesWithContainer(anchor)
                    && !anchor.guard.hidden() && anchor.placement.accepts(sampledAt)) {
                int dx = ScrollFollow.containerDx(priorOrigin.x(), offset.x());
                int dy = ScrollFollow.containerDx(priorOrigin.y(), offset.y());
                // Shift from where the translation already sits. Replaying the
                // binding's absolute screen position jumps ahead of the text and
                // the next node reading teleports it back.
                // Prediction coast is applied on draw frames between samples (ScrollMotion /
                // Lead.offset), not stacked again onto this fresh measured step.
                if (!ScrollFollow.acceptContainerStep(dx, dy)) {
                    next.add(region);
                    continue;
                }
                Rect box = new Rect(region.bounds);
                box.offset(dx, dy);
                if (visualBlocks(anchor, box.top) || directConflicts(anchor, box)) {
                    next.add(region);
                    continue;
                }
                region = region.atPosition(box, region.clip);
                anchor.placement.observed(sampledAt);
                anchor.trustedAt = sampledAt;
                anchor.staleHidden = false;
                moved.add(new ReadingOverlay.Follow(region, sampledAt));
            }
            next.add(region);
        }
        visible = next;
        updateAreaRects();
        if (overlay == null || !overlay.movePrepared(moved, protectedAreas, accessibleTextAreas, blockingWindows)) render();
        else {
            requestAnchors(0);
            keepFreshnessPulse();
        }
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
        if (dropMovedOcr()) render();
        schedule(Math.max(0, movingScanInterval() - (now - lastNativeScan)), true);
        requestOrigin(0);
    }

    private boolean dropMovedOcr() {
        if (imageText.isEmpty()) return false;
        DIAG.renderIssueSample(DiagnosticsRecorder.RenderIssue.OCR_MOTION_EVICTED, imageText.size());
        imageText = Collections.emptyList();
        imageFingerprints.clear();
        return true;
    }

    private void requestOrigin(long delay) {
        if (originScheduled || readingOrigin || !isActive() || overlay == null || !overlay.hasTranslations()
                || !ScrollMath.moving(lastMotion, SystemClock.uptimeMillis())) return;
        originScheduled = true;
        handler.postDelayed(originTick, delay);
    }

    private RegionKey secondProbeAfter;
    private long secondProbeAt;

    private void readGroupOrigin() {
        originScheduled = false;
        if (readingOrigin || !isActive() || !ScrollMath.moving(lastMotion, SystemClock.uptimeMillis())) return;
        RegionKey skip = ScrollFollow.current(secondProbeAt, SystemClock.elapsedRealtimeNanos(), 60)
                ? secondProbeAfter : null;
        secondProbeAfter = null;
        TextRegion witness = null;
        int nearest = Integer.MAX_VALUE;
        boolean preferredNative = false;
        for (TextRegion region : visible) {
            if (region.group == 0 || movingGroup != 0 && region.group != movingGroup || !Rect.intersects(region.bounds, region.clip)) continue;
            LiveAnchor anchor = anchors.get(RegionKey.of(region));
            if (anchor == null || anchor.node == null || anchor.pending || anchor.container == null) continue;
            if (skip != null && (skip.group != region.group || skip.equals(RegionKey.of(region)))) continue;
            boolean nativeGroup = nativeOrigins.containsKey(region.group);
            if (!nativeGroup && (!anchor.sharedMotion || anchor.independent || !region.clip.contains(region.bounds)
                    || region.bounds.top <= region.clip.top || region.bounds.bottom >= region.clip.bottom)) continue;
            int distance = Math.abs(region.bounds.centerY() - region.clip.centerY());
            if (witness == null || nativeGroup && !preferredNative || nativeGroup == preferredNative && distance < nearest) {
                witness = region;
                nearest = distance;
                preferredNative = nativeGroup;
            }
        }
        if (witness == null) return;
        if (skip != null) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.SECOND_ANCHOR_PROBE, 1);
        RegionKey key = RegionKey.of(witness);
        LiveAnchor anchor = anchors.get(key);
        int epoch = windowEpoch, revision = contentRevision;
        TextRegion selected = witness;
        Rect clip = witness.clip;
        boolean nativeGroup = nativeOrigins.containsKey(key.group);
        AnchorRequest request = new AnchorRequest(key, anchor.node, anchor.container, witness.web);
        long began = SystemClock.uptimeMillis();
        readingOrigin = true;
        scrollReader.execute(() -> {
            long startedAt = SystemClock.elapsedRealtimeNanos();
            ScrollMath.Shift nativePosition = null;
            AnchorReading original = null;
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
                original = refreshAnchor(request, clip);
            }
            ScrollMath.Shift position = nativePosition;
            AnchorReading reading = original;
            Rect bounds = reading == null ? null : reading.bounds;
            handler.post(() -> {
                boolean usable = false;
                if (isActive() && epoch == windowEpoch && revision == contentRevision
                        && ScrollFollow.current(startedAt, SystemClock.elapsedRealtimeNanos(), ScrollFollow.MAX_AGE_MS)
                        && startedAt >= groupSampleTimes.getOrDefault(key.group, 0L)) {
                    LiveAnchor current = anchors.get(key);
                    // A batch may replace or relocate the witness during the IPC.
                    // Never feed its old observation into the new row's motion history.
                    boolean liveWitness = reading != null && current == anchor && current != null
                            && current.placement.accepts(startedAt) && visible.contains(selected);
                    if (overlay != null && liveWitness) overlay.observeOriginal(selected, bounds, clip,
                            reading.startedAt, reading.readAt);
                    NativeOrigin base = nativeOrigins.get(key.group);
                    ScrollMath.Shift absolute = null;
                    if (position != null && base != null) {
                        base.last = position;
                        absolute = base.at(position);
                    } else if (bounds != null && liveWitness
                            && current.sharedMotion && !current.independent && current.paragraph != null
                            && clip.contains(bounds) && bounds.top > clip.top && bounds.bottom < clip.bottom) {
                        ScrollMath.Shift group = origin(key.group);
                        ScrollMath.Shift candidate = current.paragraph.probeOrigin(group,
                                selected.bounds.left, selected.bounds.top, bounds.left, bounds.top);
                        DIAG.originProbe(key.group, current.paragraph.screenTop(group),
                                selected.bounds.top, bounds.top, candidate != null);
                        // A single web node must not jump the whole page. Let a normal batch
                        // validate the large movement and update individual blocks if necessary.
                        if (candidate != null) absolute = candidate;
                        else if (skip == null && !current.guard.hidden() && !current.staleHidden
                                && !visualBlocks(current, bounds.top)) {
                            secondProbeAfter = key;
                            secondProbeAt = startedAt;
                        }
                    }
                    if (absolute != null) {
                        usable = true;
                        if (!absolute.equals(origin(key.group))) observedMotion();
                        placeGroup(key.group, absolute, startedAt);
                    }
                }
                readingOrigin = false;
                int period = ScrollFollow.probeIntervalMs(true, diagnosticDisplayHz);
                if (usable) requestOrigin(Math.max(0, began + period - SystemClock.uptimeMillis()));
                else if (secondProbeAfter != null) {
                    requestAnchors(0);
                    requestOrigin(0);
                } else if (ScrollMath.moving(lastMotion, SystemClock.uptimeMillis())) requestAnchors(0);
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

    private void offerEarlyAnchor(RegionKey key, TextRegion row, AnchorReading read) {
        LiveAnchor anchor = anchors.get(key);
        if (anchor == null || row.fromImage || read.bounds == null || anchor.pending || anchor.staleHidden
                || anchor.guard.hidden() || read.startedAt < clipSampleTimes.getOrDefault(row.group, 0L)
                || visualBlocks(anchor, read.bounds.top)) return;
        overlay.trackOriginal(row, read.bounds, read.clip, read.startedAt, read.readAt);
        long now = SystemClock.elapsedRealtimeNanos();
        long geometryAt = Math.max(anchor.placement.timestamp(), groupSampleTimes.getOrDefault(row.group, 0L));
        DirectPlacement.Source source = directSource(row, read, read.clip, now);
        long uptime = SystemClock.uptimeMillis();
        boolean moving = ScrollMath.moving(lastMotion, uptime) || ScrollMath.moving(visualMotionAt, uptime);
        if (source != null && source.correction(row.bounds.left, row.bounds.top, row.bounds.right,
                row.bounds.bottom, geometryAt, now, moving) != DirectPlacement.NO_SHIFT)
            overlay.noteEarlyDirect(row, source, now);
    }

    private final AnchorUrgency<RegionKey> recoveryAnchors = new AnchorUrgency<>();

    private void prioritizePlacement(TextRegion row) {
        RegionKey key = RegionKey.of(row);
        long now = SystemClock.uptimeMillis();
        LiveAnchor anchor = anchors.get(key);
        if (anchor == null || anchor.node == null || !Rect.intersects(row.bounds, viewport)) return;
        recoveryAnchors.offer(key, now);
        requestAnchors(0);
    }

    private void requestAnchors(long delay) {
        if (readingAnchors || !isActive() || visible.isEmpty()) return;
        long now = SystemClock.uptimeMillis();
        boolean moving = ScrollMath.moving(lastMotion, now) || ScrollMath.moving(visualMotionAt, now);
        // A web witness and a bounded node read can overlap; do not throttle the
        // individual paragraphs to the full-tree polling rate when one is running.
        boolean fastWitness = moving && movingGroup != 0 && overlay != null
                && overlay.hasFreshFlow(movingGroup, SystemClock.elapsedRealtimeNanos());
        boolean urgent = recoveryAnchors.hasWork(now) || remainingAtRest > 0;
        int interval = ScanTuning.anchorInterval(ScrollFollow.probeIntervalMs(moving, diagnosticDisplayHz), fastWitness, urgent);
        if (moving && !urgent && !fastWitness && movingGroup != 0 && nativeOrigins.containsKey(movingGroup) && readingOrigin)
            interval *= 2;
        long due = Math.max(lastAnchorRead + interval, now + delay);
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
        boolean flowBudget = moving && movingGroup != 0 && overlay != null
                && overlay.hasFreshFlow(movingGroup, SystemClock.elapsedRealtimeNanos())
                && !recoveryAnchors.hasWork(lastAnchorRead) && remainingAtRest == 0;
        int batchLimit = flowBudget ? 3 : ANCHORS_PER_READ;
        if (flowBudget) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.ANCHOR_RATE_REDUCED, 1);
        List<AnchorRequest> batch = new ArrayList<>(Math.min(count, batchLimit));
        RegionKey priority = moving ? recoveryAnchors.take(lastAnchorRead) : null;
        if (priority != null) {
            LiveAnchor urgent = anchors.get(priority);
            if (urgent != null && urgent.node != null) for (TextRegion row : visible) if (RegionKey.of(row).equals(priority)) {
                if (Rect.intersects(row.bounds, viewport)) {
                    batch.add(new AnchorRequest(priority, urgent.node, urgent.container, row.web));
                    DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.PRIORITY_ANCHOR_READ, 1);
                }
                break;
            }
        }
        boolean priorityQueued = !batch.isEmpty();
        for (int i = 0; i < count && batch.size() < batchLimit; i++) {
            TextRegion region = visible.get((anchorCursor + i) % count);
            RegionKey key = RegionKey.of(region);
            if (priorityQueued && key.equals(priority)) continue;
            LiveAnchor anchor = anchors.get(key);
            if (anchor != null && anchor.node != null) batch.add(new AnchorRequest(key, anchor.node, anchor.container, region.web));
        }
        if (batch.isEmpty()) return;
        Rect screen = new Rect(viewport);
        ParagraphQuery lookup = moving && !priorityQueued && !readingParagraphs ? paragraphQuery(batch) : null;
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
            android.os.Trace.beginSection("Qingi/ANCHOR_READ");
            try {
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
                observed.put(request.key, reading);
                // Hand a fresh, checked row to the renderer as soon as it
                // returns. The full batch still owns layout, clipping and metrics.
                if (moving && observed.size() <= 2 && observed.size() < batch.size() && reading.bounds != null) {
                    handler.post(() -> {
                        if (epoch != windowEpoch || revision != contentRevision || overlay == null
                                || !isActive() || !ScrollMath.moving(lastMotion, SystemClock.uptimeMillis())) return;
                        for (TextRegion row : visible) if (request.key.equals(RegionKey.of(row))) {
                            offerEarlyAnchor(request.key, row, reading);
                            break;
                        }
                    });
                }
            }
            } finally { android.os.Trace.endSection(); }
            long elapsed = DiagnosticsRecorder.microsSince(began);
            handler.post(() -> {
                readingAnchors = false;
                anchorCursor = (anchorCursor + Math.max(1, observed.size() - (priorityQueued ? 1 : 0))) % count;
                if (epoch == windowEpoch && revision == contentRevision && isActive()) {
                    applyMeasuredAnchors(observed, clips, geometryStarted, startUptime, false);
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
                AnchorReading leading = found.get(first.key);
                long now = SystemClock.uptimeMillis();
                DiagnosticsRecorder.BatchResult outcome;
                if (clip == null || clip.isEmpty()) outcome = DiagnosticsRecorder.BatchResult.NO_CLIP;
                else if (found.isEmpty()) outcome = DiagnosticsRecorder.BatchResult.NO_MATCH;
                else if (valid == 0) outcome = DiagnosticsRecorder.BatchResult.NO_BOUNDS;
                else if (now - uptime > MAX_MOVING_SCAN_AGE_MS) outcome = DiagnosticsRecorder.BatchResult.STALE;
                else if (leading != null && leading.bounds != null) outcome = DiagnosticsRecorder.BatchResult.ACCEPTED;
                else if (valid >= 2 && recoverBatch(group, found, clip, started))
                    outcome = DiagnosticsRecorder.BatchResult.RECOVERED;
                else outcome = DiagnosticsRecorder.BatchResult.NO_LEADER;
                boolean recovered = outcome == DiagnosticsRecorder.BatchResult.RECOVERED;
                boolean usable = recovered || outcome == DiagnosticsRecorder.BatchResult.ACCEPTED;
                DIAG.paragraphBatch(valid, elapsed, outcome);
                // A recovered batch must not displace individual refreshes of its missing leader.
                boolean responsive = !recovered && usable && valid >= 2 && elapsed <= MOVING_SCAN_INTERVAL_MS * 1000L;
                batchRetries.computeIfAbsent(group, ignored -> new ParagraphQuery.Retry()).record(responsive, now);
                if (!responsive) {
                    if (responsiveBatchGroup == group) responsiveBatchGroup = 0;
                } else {
                    responsiveBatchGroup = group;
                }
                if (!usable) return;
                if (preferred && cursor == anchorCursor && !visible.isEmpty()) {
                    // Matched rows need not be contiguous. Give the first missing row its own turn.
                    int advance = 0;
                    for (AnchorRequest row : batch) {
                        AnchorReading measured = found.get(row.key);
                        if (measured == null || measured.bounds == null) break;
                        advance++;
                    }
                    anchorCursor = (cursor + advance) % visible.size();
                }
                applyMeasuredAnchors(found, clips, started, uptime, true);
            });
        });
    }

    private boolean recoverBatch(int group, Map<RegionKey, AnchorReading> found, Rect clip, long started) {
        if (started < groupSampleTimes.getOrDefault(group, 0L)
                || started < clipSampleTimes.getOrDefault(group, 0L)) return false;
        ScrollMath.VerticalScroll axis = verticalScrolls.get(group);
        if (axis != null && started < axis.appliedAt) return false;
        Map<RegionKey, ScrollMath.Shift> origins = new LinkedHashMap<>();
        for (TextRegion region : visible) {
            if (region.group != group) continue;
            RegionKey key = RegionKey.of(region);
            AnchorReading row = found.get(key);
            LiveAnchor anchor = anchors.get(key);
            if (row == null || row.bounds == null || anchor == null || anchor.pending
                    || anchor.independent || anchor.paragraph == null || anchor.guard.hidden()
                    || row.node == null || !row.node.equals(anchor.node)
                    || row.readAt <= anchor.readAt || row.startedAt < anchor.placement.timestamp()
                    || (anchor.direct != null && row.startedAt < anchor.direct.at())
                    || !Rect.intersects(row.bounds, clip)
                    || CoverGeometry.bothEdgesClipped(row.bounds.top, row.bounds.bottom, clip.top, clip.bottom)) continue;
            Rect bounds = paragraphBounds(region, row.bounds, clip);
            if (region.bounds.width() == bounds.width() && region.bounds.height() == bounds.height())
                origins.put(key, anchor.observedOrigin(bounds));
        }
        if (!ParagraphQuery.corroborated(new ArrayList<>(origins.values()), origin(group))) return false;
        found.keySet().retainAll(origins.keySet());
        return true;
    }

    private ParagraphQuery paragraphQuery(List<AnchorRequest> batch) {
        int group = batch.get(0).key.group;
        AnchorRequest first = batch.get(0);
        if (group == 0 || nativeOrigins.containsKey(group) || first.container == null) return null;
        ParagraphQuery.Retry retry = batchRetries.computeIfAbsent(group, ignored -> new ParagraphQuery.Retry());
        if (!retry.ready(lastAnchorRead)) return null;
        List<ParagraphQuery.Signature> rows = new ArrayList<>();
        for (AnchorRequest request : batch) {
            if (request.key.group != group || request.container == null
                    || !request.container.node().equals(first.container.node())) continue;
            LiveAnchor anchor = anchors.get(request.key);
            if (anchor.lookup == null) anchor.lookup = ParagraphQuery.Signature.of(request.node.getViewIdResourceName(), request.key.text);
            rows.add(anchor.lookup);
        }
        return retry.select(rows, lastAnchorRead);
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
        return new AnchorReading(null, null, clip, startedAt, SystemClock.elapsedRealtimeNanos(), true);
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
        return new AnchorReading(bounds == null ? null : node, bounds, clip, startedAt, returnedAt, false);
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

    private void applyMeasuredAnchors(Map<RegionKey, AnchorReading> measured, Map<Integer, Rect> clips,
                                      long batchStarted, long startUptime, boolean joint) {
        long started = System.nanoTime();
        android.os.Trace.beginSection("Qingi/ANCHOR_APPLY");
        try { applyAnchors(measured, clips, batchStarted, startUptime, joint); }
        finally { android.os.Trace.endSection(); recordMainStep(DiagnosticsRecorder.Pipeline.ANCHOR_APPLY, started); }
    }

    private void applyAnchors(Map<RegionKey, AnchorReading> measured, Map<Integer, Rect> clips, long batchStarted,
                              long startUptime, boolean joint) {
        // Diagnostics compare to a prior actual canvas draw even when this reading is too old
        // to APPLY to layout. The overlay enforces its own strict frame / IPC time limit.
        boolean visualMismatch = false;
        int mismatches = 0;
        if (overlay != null) for (TextRegion region : visible) {
            AnchorReading reading = measured.get(RegionKey.of(region));
            LiveAnchor a = anchors.get(RegionKey.of(region));
            if (reading != null && visualTemplates.containsKey(RegionKey.of(region))) {
                if (reading.bounds == null) visualMismatch = true;
                else if (reading.clip != null && reading.bounds.top > reading.clip.top + 1
                        && Math.abs((long) reading.bounds.top - region.bounds.top) >= 40) {
                    if (Math.abs((long) reading.bounds.top - region.bounds.top) >= 120 || ++mismatches >= 2)
                        visualMismatch = true;
                }
            }
            if (reading != null && (reading.bounds == null || a == null || !visualBlocks(a, reading.bounds.top)))
                overlay.observeOriginal(region, reading.bounds,
                    reading.clip == null ? region.clip : reading.clip, reading.startedAt, reading.readAt);
        }
        // A late IPC result is useful as a diagnostic only, never to move an overlay.
        long nowNanos = SystemClock.elapsedRealtimeNanos();
        long nowUptime = SystemClock.uptimeMillis();
        boolean inMotion = ScrollMath.moving(lastMotion, nowUptime) || ScrollMath.moving(visualMotionAt, nowUptime);
        if (inMotion && visualMismatch) captureVisualDuringMotion();
        if (!ScrollFollow.current(batchStarted, nowNanos, ScrollFollow.MAX_AGE_MS)) {
            DIAG.renderIssueSample(DiagnosticsRecorder.RenderIssue.STALE_GEOMETRY_DISCARDED, measured.size());
            // Gemini: 几何过期时走轻量重定位（容器偏移已由 placeGroup/motion 携带），
            // 仅在完全超出 display hold 时丢弃本批。
            if (!ScrollFollow.current(batchStarted, nowNanos, ScrollFollow.DISPLAY_HOLD_MS)) {
                return;
            }
            // Within hold: continue with measured rows for light relocation.
        }
        // Reconcile an asynchronous group event with a fresh identity-checked row.
        // A slightly newer group timestamp alone must not discard a strongly conflicting row.
        Map<RegionKey, TextRegion> visibleByKey = new HashMap<>();
        for (TextRegion row : visible) visibleByKey.put(RegionKey.of(row), row);
        measured.keySet().removeIf(key -> {
            ScrollMath.VerticalScroll axis = verticalScrolls.get(key.group);
            AnchorReading reading = measured.get(key);
            LiveAnchor anchor = anchors.get(key);
            if (anchor == null || anchor.direct != null && reading.startedAt < anchor.direct.at()) return true;
            long groupAt = reading.bounds != null && anchor.paragraph != null && !anchor.independent
                    ? groupSampleTimes.getOrDefault(key.group, 0L) : 0;
            long newest = Math.max(Math.max(axis == null ? 0 : axis.appliedAt, groupAt), anchor.placement.timestamp());
            if (newest <= reading.startedAt) return false;
            TextRegion row = visibleByKey.get(key);
            DirectPlacement.Source exact = row == null ? null
                    : directSource(row, reading, reading.clip == null ? row.clip : reading.clip, nowNanos);
            return exact == null || exact.correction(row.bounds.left, row.bounds.top, row.bounds.right,
                    row.bounds.bottom, newest, nowNanos, inMotion) == DirectPlacement.NO_SHIFT;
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
            ScrollMath.Shift position = ScrollMath.latestAgreedShift(entry.getValue(), sampleTimes.get(entry.getKey()),
                    groupSampleTimes.getOrDefault(entry.getKey(), 0L));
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
        Map<Integer, ScrollMath.Shift> originsBeforeAgree = new HashMap<>(groupOrigins);
        groupOrigins.putAll(agreed);
        for (var accepted : agreed.entrySet()) {
            motionLeads.computeIfAbsent(accepted.getKey(), unused -> new ScrollFollow.Lead())
                    .observe(accepted.getValue().y(), voteTimes.get(accepted.getKey()));
        }
        long now = SystemClock.uptimeMillis();
        boolean moving = inMotion;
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
        boolean changed = false, needsFullUpdate = false;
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
                anchor.readAt = reading.readAt;
                if (updated == null && !anchor.pending && region.clip != null
                        && DirectPlacement.allowTemporaryMiss(reading.unknown, anchor.missedReads,
                                anchor.trustedAt, nowNanos,
                                region.bounds.top > region.clip.top + 16
                                && region.bounds.bottom < region.clip.bottom - 16
                                && viewport.contains(region.bounds))) {
                    anchor.missedReads++;
                    DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.DIRECT_TRANSIENT_MISS, 1);
                    next.add(region);
                    continue;
                }
                anchor.missedReads = 0;
                changed |= anchor.pending;
                needsFullUpdate |= anchor.pending;
                anchor.pending = false;
                if (updated == null) {
                    if (visualProtects(anchor)) { next.add(region); continue; }
                    long nowMs = SystemClock.uptimeMillis();
                    if (anchor.unusableSince == 0) anchor.unusableSince = nowMs;
                    DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.ORIGINAL_NOT_VISIBLE, 1);
                    // Gemini: 几十毫秒宽容期（40ms），短暂不可见不立刻清空待应用译文
                    if (ApplyFailure.keepPending(ApplyFailure.Reason.ORIGINAL_NOT_VISIBLE,
                            anchor.unusableSince, nowMs)) {
                        next.add(region);
                        continue;
                    }
                    anchor.node = null;
                    anchor.direct = null;
                    if (overlay != null) overlay.dropDirect(region);
                    anchor.placement.observed(reading.startedAt);
                    changed = true;
                    needsFullUpdate = true;
                    continue;
                }
                anchor.unusableSince = 0;
                anchor.node = reading.node;
                if (updated.clip != null && reading.bounds.top > updated.clip.top + 1
                        && reading.bounds.bottom < updated.clip.bottom - 1) {
                    anchor.visualNativeBounds = new Rect(reading.bounds);
                    anchor.visualNativeAt = reading.startedAt;
                }
                if (visualBlocks(anchor, updated.bounds.top)) {
                    next.add(region);
                    continue;
                }
                DirectPlacement.Source direct = directSource(region, reading, updated.clip, nowNanos);
                boolean independentlyPlaced = direct != null;
                if (independentlyPlaced) {
                    anchor.direct = direct;
                    if (overlay != null) overlay.noteDirect(region, direct);
                    if (Math.abs((long) updated.bounds.top - region.bounds.top) > ScrollFollow.LOST_PX)
                        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.DIRECT_RECOVERED, 1);
                }
                boolean recovering = anchor.guard.hidden();
                boolean coherent = common != null && anchor.paragraph != null
                        && ScrollMath.sameObservedShift(anchor.observedOrigin(updated.bounds), common);
                if (!anchor.guard.accept(region.bounds.top, updated.bounds.top, reading.startedAt,
                        independentlyPlaced || coherent || !moving && !recovering)) {
                    DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.POSITION_UNCERTAIN, 1);
                    next.add(region);
                    changed = true;
                    needsFullUpdate = true;
                    continue;
                }
                anchor.placement.observed(reading.startedAt);
                Rect refClip = reading.clip == null ? region.clip : reading.clip;
                boolean reliable = coherent || refClip != null && reading.bounds.left >= refClip.left
                        && reading.bounds.right <= refClip.right
                        && FinalPlacement.edge(reading.bounds.top, reading.bounds.bottom, refClip.top, refClip.bottom)
                                != FinalPlacement.NONE;
                // Clipped-at-both-ends is a viewport rectangle, not a fresh paragraph anchor.
                if (independentlyPlaced || reliable || region.group == 0) {
                    anchor.trustedAt = reading.startedAt;
                    // A good sample can confirm that the same paragraph did not move.
                    // Refresh the existing Canvas patch now, without waiting for a layout tick.
                    if (overlay != null && moving && updated.bounds.equals(region.bounds)
                            && java.util.Objects.equals(updated.clip, region.clip))
                        overlay.renewSamePlacement(updated, reading.startedAt);
                    changed |= anchor.staleHidden;
                    needsFullUpdate |= anchor.staleHidden;
                    anchor.staleHidden = false;
                }
                changed |= recovering;
                if (moving) DIAG.checkPlacement(region.bounds.top, updated.bounds.top);
                if (report && (common != null || region.bounds.top != updated.bounds.top)) {
                    int matches = 0;
                    if (common != null) for (ScrollMath.Shift vote : votes.get(region.group)) {
                        if (ScrollMath.sameObservedShift(common, vote)) matches++;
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
                if (moving && anchor.paragraph != null && !anchor.independent && !anchor.provisional
                        && updated.clip != null) {
                    ScrollMath.Shift basis = common != null ? common : origin(region.group);
                    anchor.paragraph = ScrollMath.latch(anchor.paragraph, updated.bounds.left,
                            updated.bounds.top, updated.bounds.bottom, updated.clip.top, updated.clip.bottom, basis);
                }
                if (overlay != null && !region.bounds.equals(updated.bounds)) overlay.relocated(region);
                if (!moving) bindPosition(anchor, updated);
                else if (anchor.paragraph == null) {
                    ScrollMath.Shift baseline = joint ? jointBaseline : common;
                    if (baseline != null && updated.bounds.top > updated.clip.top && updated.bounds.bottom < updated.clip.bottom) {
                        bindPosition(anchor, updated, baseline);
                        anchor.provisional = joint;
                    }
                } else if (common != null) {
                    anchor.independent = !ScrollMath.sameObservedShift(anchor.observedOrigin(updated.bounds), common);
                    if (anchor.independent) anchor.sharedMotion = false;
                    else if (movingTogether.contains(region.group)) {
                        anchor.sharedMotion = true;
                        anchor.provisional = false;
                    }
                }
            } else if (anchor != null && movesWithContainer(anchor) && common != null && !anchor.guard.hidden()
                    && anchor.placement.accepts(voteTimes.get(region.group))) {
                ScrollMath.Shift prior = originsBeforeAgree.getOrDefault(region.group, ScrollMath.Shift.ZERO);
                int dx = ScrollFollow.containerDx(prior.x(), common.x());
                int dy = ScrollFollow.containerDx(prior.y(), common.y());
                if (!ScrollFollow.acceptContainerStep(dx, dy)) {
                    next.add(region);
                    continue;
                }
                Rect box = new Rect(region.bounds);
                box.offset(dx, dy);
                if (visualBlocks(anchor, box.top) || directConflicts(anchor, box)) {
                    next.add(region);
                    continue;
                }
                updated = region.atPosition(box, region.clip);
                anchor.placement.observed(voteTimes.get(region.group));
                anchor.trustedAt = voteTimes.get(region.group);
                anchor.staleHidden = false;
            }
            Rect groupClip = groupClips.get(region.group);
            if (groupClip != null) updated = updated.atPosition(updated.bounds, groupClip);
            if (updated != region) {
                changed = true;
                needsFullUpdate |= common == null || updated.bounds.width() != region.bounds.width()
                        || updated.bounds.height() != region.bounds.height();
            }
            next.add(updated);
        }
        if (changed) {
            visible = next;
            updateAreaRects();
            // If common movement is independently confirmed, reuse unchanged layouts immediately.
            // Reconcile structural changes immediately, other pure motion on the next pulse.
            if (moving && !agreed.isEmpty() && overlay != null) {
                List<ReadingOverlay.Follow> moved = new ArrayList<>();
                for (TextRegion region : visible) if (agreed.containsKey(region.group)) {
                    LiveAnchor anchor = anchors.get(RegionKey.of(region));
                    if (anchor != null && anchor.node != null && !anchor.pending && !anchor.staleHidden
                            && !anchor.guard.hidden() && anchor.trustedAt > 0)
                        moved.add(new ReadingOverlay.Follow(region, anchor.trustedAt));
                }
                if (overlay.movePrepared(moved, protectedAreas, accessibleTextAreas, blockingWindows)) {
                    if (needsFullUpdate) render();
                    else keepFreshnessPulse();
                    return;
                }
            }
            render();
        }
    }

    private List<TextRegion> filterImageText(List<TextRegion> images) {
        List<TextRegion> filtered = filterRegions(images, protectedAreas);
        if (filtered.isEmpty()) return filtered;
        List<TextRegion> separate = new ArrayList<>(filtered.size());
        for (TextRegion region : filtered) {
            if (!ImageReading.overlaps(region.bounds, accessibleTextAreas)
                    && !ImageReading.overlaps(region.bounds, blockingWindows)) separate.add(region);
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
        List<Rect> blocking = new ArrayList<>();
        for (AccessibilityWindowInfo window : windows) {
            int type = window.getType();
            if (window.getId() == active.getId() || window.getLayer() <= active.getLayer()
                    || type != AccessibilityWindowInfo.TYPE_INPUT_METHOD && type != AccessibilityWindowInfo.TYPE_SYSTEM
                            && type != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
            Rect cover = new Rect();
            window.getBoundsInScreen(cover);
            if (cover.intersect(bounds)) blocking.add(cover);
        }
        AccessibilityNodeInfo root = active.getRoot();
        if (root == null || root.getPackageName() == null) {
            return active.getId() == previousWindow && !previousOwner.isEmpty()
                    ? new Foreground(active.getId(), previousOwner, bounds, null, blocking) : null;
        }
        String pkg = root.getPackageName().toString();
        if (PrivacyGuard.isBlockedPackage(pkg, getPackageName())) return null;
        return new Foreground(active.getId(), pkg, bounds, root, blocking);
    }

    private static boolean nearViewport(Rect box, Rect clip) {
        if (box.isEmpty()) return false;
        Rect nearby = new Rect(clip);
        nearby.inset(-clip.width() / 2, -clip.height());
        return Rect.intersects(box, nearby);
    }

    private final class ScanRun {
        final int epoch, revision, motion;
        final boolean moving;
        final long began = SystemClock.elapsedRealtimeNanos();
        boolean cancelled;

        ScanRun(int epoch, int revision, int motion, boolean moving) {
            this.epoch = epoch; this.revision = revision; this.motion = motion; this.moving = moving;
        }

        boolean obsolete() {
            if (!cancelled) cancelled = ScanTuning.scanObsolete(epoch != windowEpoch || revision != contentRevision,
                    motion != scrollSequence, moving, SystemClock.elapsedRealtimeNanos() - began);
            return cancelled;
        }
    }

    private NodeScan collect(AccessibilityNodeInfo root, Rect screen, String source, String target,
                             boolean refineBounds, ScanRun run, Map<String, TextRegion> styles) {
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
        List<AheadReading.Candidate> upcoming = new ArrayList<>();
        List<AheadReading.OrderedText> ordered = new ArrayList<>();
        // Expanding discovery must not send newly visible-to-us but offscreen text to a server.
        boolean localLookahead = !SettingsStore.online(this);
        int inspected = 0, interactiveCount = 0, skipped = 0;
        int refinements = 0;
        int aheadVisited = 0, aheadRead = 0, aheadFiltered = 0, aheadNoPosition = 0, aheadInherited = 0;
        int inspectionLimit = refineBounds ? 450 : 320;
        long motionDeadline = refineBounds ? Long.MAX_VALUE
                : SystemClock.elapsedRealtimeNanos() + 85_000_000L;
        while (!pending.isEmpty() && inspected < inspectionLimit) {
            if (run.obsolete() || SystemClock.elapsedRealtimeNanos() > motionDeadline) return null;
            inspected++;
            NodeEntry entry = pending.removeFirst();
            AccessibilityNodeInfo node = entry.node;
            boolean nodeVisible = node.isVisibleToUser();
            Rect box = new Rect();
            node.getBoundsInScreen(box);
            long boxReadAt = entry.acquiredAt;
            String nodeClass = String.valueOf(node.getClassName());
            String viewId = node.getViewIdResourceName();
            boolean privateNode = node.isPassword()
                    || Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive();
            if (PrivacyGuard.triggersSensitivePage(node.isPassword(),
                    Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive(), nodeVisible)) {
                sensitive = true;
                break;
            }
            if (privateNode || interactive(node, box, screen, nodeClass, viewId)) {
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
            boolean webClass = webClass(nodeClass);
            boolean web = entry.web || webClass;
            hasWeb |= web;
            ScrollGroups.Container container = entry.container;
            boolean scrollable = node.isScrollable();
            if (scrollable || web && !entry.web) {
                Rect area = new Rect(box);
                if (area.intersect(container == null ? screen : container.area())) {
                    container = new ScrollGroups.Container(node.hashCode(), area, node, container, nativeOrigin(node, box));
                }
            }
            Rect groupClip = container == null ? screen : container.area();
            boolean draw = nodeVisible && Rect.intersects(box, groupClip);
            boolean boundsKnown = !box.isEmpty();
            boolean near = boundsKnown && nearViewport(box, groupClip);
            if (!draw && !AheadReading.exploreHidden(container != null || web, boundsKnown, near,
                    entry.aheadParent != null, entry.hiddenDepth, aheadVisited)) continue;
            if (!draw) aheadVisited++;
            CharSequence raw = node.getText();
            String text = raw == null ? "" : raw.toString().trim();
            int childCount = node.getChildCount();
            boolean wrapper = childCount > 0 && (node == root || scrollable || webClass);
            CardPlacement.Box card = web || scrollable ? null : entry.card;
            if (draw && childCount > 0 && !web && !wrapper
                    && CardPlacement.declared(nodeClass, viewId)
                    && CardPlacement.qualifies(nodeClass, viewId, TextRegion.cardBox(box),
                            TextRegion.cardBox(groupClip), childCount, false, false)) {
                card = TextRegion.cardBox(box);
            }
            TextRegion.Eligibility eligibility = TextRegion.eligibility(text, source, target);
            if (eligibility == TextRegion.Eligibility.SHORT || eligibility == TextRegion.Eligibility.TARGET_SCRIPT) skipped++;
            boolean translatable = eligibility == TextRegion.Eligibility.TRANSLATE;
            // A wrapper's visibility and its descendants' availability are separate.
            // Use a hidden parent's position only to rank the child's text, never to draw it.
            Rect childHint = !draw && near && !Rect.intersects(box, groupClip) ? new Rect(box)
                    : !draw ? entry.aheadParent : null;
            int childLimit = draw ? childCount : Math.min(childCount, AheadReading.MAX_SPECULATIVE_CHILDREN);
            int hiddenDepth = draw ? 0 : entry.hiddenDepth + 1;
            for (int index = 0; index < childLimit && pending.size() < 450; index++) {
                if (run.obsolete()) return null;
                if (SystemClock.elapsedRealtimeNanos() > motionDeadline) break;
                AccessibilityNodeInfo child = node.getChild(index);
                if (child != null) pending.add(new NodeEntry(child, container, web,
                        SystemClock.elapsedRealtimeNanos(), hiddenDepth, childHint, entry.path + (char) (index + 1), card));
            }
            if (draw && !wrapper && text.length() >= 2 && !box.isEmpty()) {
                int group = container == null ? 0 : container.id();
                areas.add(new ScreenArea(new AreaKey(group, node.hashCode()), new Rect(box), groupClip, false, false));
            }
            boolean eligibleForOrder = localLookahead && container != null && translatable && !wrapper
                    && childCount == 0 && !node.isClickable() && text.length() >= 18
                    && text.length() <= 1400 && ordered.size() < 96;
            if (eligibleForOrder && (draw || !boundsKnown && entry.aheadParent == null)) {
                ordered.add(new AheadReading.OrderedText(text, entry.path, container.id(), draw));
            }
            if (!draw) {
                if (text.isEmpty()) continue;
                aheadRead++;
                if (!translatable || wrapper || node.isClickable() || childCount != 0
                        || upcoming.size() >= AheadReading.MAX_OBSERVED) {
                    aheadFiltered++;
                    continue;
                }
                Rect aheadBox = boundsKnown ? box : entry.aheadParent;
                if (aheadBox == null || !nearViewport(aheadBox, groupClip)) {
                    aheadNoPosition++;
                    continue;
                }
                AheadReading.Candidate next = AheadReading.candidate(text, container == null ? 0 : container.id(),
                        aheadBox.top, aheadBox.bottom, groupClip.top, groupClip.bottom);
                if (next == null) aheadNoPosition++;
                else {
                    if (!boundsKnown) aheadInherited++;
                    upcoming.add(next);
                }
                continue;
            }
            if (node.isCheckable() || regions.size() >= 130 || wrapper || !translatable || box.isEmpty()) continue;
            restoreNativeHeight(node, box, groupClip, web);
            Rect clipped = new Rect(box);
            float lineHeight = estimateLineHeight(box, text);
            int alignment = ReadingOverlay.LEFT;
            int nodeId = node.hashCode();
            String sourceNorm = fragmentCache.normalize(raw == null ? "" : raw.toString());
            GlyphKey glyphKey = new GlyphKey(root.hashCode(), nodeId, sourceNorm, box.width(), box.height());
            GlyphShape shape = glyphShapes.get(glyphKey);
            if (shape == null) {
                // Gemini: reuse normalized glyph measurement across equivalent frames
                String glyphMemo = sourceNorm + "|" + box.width() + "|" + box.height() + "|" + groupClip.width();
                shape = fragmentCache.memoPeek(glyphMemo);
                if (shape != null) glyphShapes.put(glyphKey, shape);
            }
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
                    final int resolvedAlignment = alignment;
                    final int leftPad = Math.max(0, box.left - glyphs.left);
                    final int topPad = Math.max(0, box.top - glyphs.top);
                    final int rightPad = Math.max(0, glyphs.right - box.right);
                    final int bottomPad = Math.max(0, glyphs.bottom - box.bottom);
                    final int lineCount = measurement.lines == null ? 1 : measurement.lines.count();
                    final float glyphW = glyphs.width();
                    final float glyphH = glyphs.height();
                    shape = new GlyphShape(resolvedAlignment, leftPad, topPad, rightPad, bottomPad, measurement.lines);
                    glyphShapes.put(glyphKey, shape);
                    fragmentCache.memoStore(sourceNorm + "|" + box.width() + "|" + box.height() + "|" + groupClip.width(), shape);
                    fragmentCache.glyph(sourceNorm + "|gm|" + box.width() + "|" + box.height(),
                            () -> new FragmentCache.GlyphMeasure(glyphW, glyphH, lineCount, 0, lineCount,
                                    resolvedAlignment, leftPad, topPad, rightPad, bottomPad));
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
            region = region.withCover(mask).withCard(card);
            if (shape != null) region = region.withLines(shape.lines);
            TextRegion style = styles.get(styleKey(region));
            if (style != null) region = region.withColors(style.background, style.backgroundEnd,
                    style.horizontalGradient, style.foreground, style.complexBackgroundFallback)
                    .withAppearance(style.lineHeight, style.alignment, style.fontStyle, style.inkVerified);
            regions.add(region);
            bindings.put(region, new LiveAnchor(node, container, boxReadAt));
        }
        if (run.obsolete()) return null;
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
        if (!sensitive) {
            int positioned = upcoming.size();
            for (AheadReading.Candidate candidate : AheadReading.fromOrder(ordered)) {
                if (upcoming.size() >= AheadReading.MAX_OBSERVED) break;
                upcoming.add(candidate);
            }
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.AHEAD_TREE_ORDERED, upcoming.size() - positioned);
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.AHEAD_TREE_VISITED, aheadVisited);
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.AHEAD_TREE_TEXT, aheadRead);
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.AHEAD_TREE_FILTERED, aheadFiltered);
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.AHEAD_TREE_NO_POSITION, aheadNoPosition);
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.AHEAD_TREE_INHERITED, aheadInherited);
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.AHEAD_TREE_ACCEPTED, upcoming.size());
        }
        return new NodeScan(unique, bindings, areas, hasWeb, sensitive, inspected, interactiveCount,
                skipped, new ArrayList<>(upcoming));
    }

    private boolean interactive(AccessibilityNodeInfo node, Rect box, Rect screen, String nodeClass, String viewId) {
        if (node.isEditable() || node.isCheckable()
                || (node.getActions() & AccessibilityNodeInfo.ACTION_SET_TEXT) != 0) return true;
        String role = nodeClass.toLowerCase(java.util.Locale.ROOT);
        String id = viewId == null ? "" : viewId.toLowerCase(java.util.Locale.ROOT);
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

    private static DirectPlacement.Source directSource(TextRegion region, AnchorReading reading, Rect clip, long now) {
        if (clip == null || reading.node == null || reading.bounds == null
                || !ScrollFollow.current(reading.startedAt, now, DirectPlacement.LIVE_MS)) return null;
        Rect raw = reading.bounds, known = region.bounds;
        return DirectPlacement.Source.validated(raw.left, raw.top, raw.right, raw.bottom,
                clip.left, clip.top, clip.right, clip.bottom, known.left, known.right, known.height(),
                reading.startedAt, reading.readAt);
    }

    private boolean directConflicts(LiveAnchor anchor, Rect next) {
        return anchor.direct != null && anchor.direct.conflicts(next.top, next.bottom, SystemClock.elapsedRealtimeNanos());
    }

    private boolean visualBlocks(LiveAnchor anchor, int top) {
        return VisualAnchor.blocks(anchor.visualAt, anchor.visualSequence, scrollSequence,
                SystemClock.elapsedRealtimeNanos(), anchor.visualTop, top, anchor.visualMotionLock);
    }

    private boolean visualProtects(LiveAnchor anchor) {
        return VisualAnchor.current(anchor.visualAt, anchor.visualSequence, scrollSequence,
                SystemClock.elapsedRealtimeNanos(), anchor.visualMotionLock);
    }

    private void captureAfterSettle() {
        if (Build.VERSION.SDK_INT < 34 || !isActive() || destroyed || windowId < 0
                || verifiedWindow != windowId || secureWindow == windowId || visible.isEmpty()) return;
        long now = SystemClock.uptimeMillis();
        long motion = Math.max(lastMotion, visualMotionAt);
        long quiet = now - motion;
        if (quiet > 700) return;
        if (quiet < ScrollMath.SETTLE_MS || capturing || now - lastCapture < 360) {
            handler.postDelayed(visualSettle, Math.max(35, Math.max(ScrollMath.SETTLE_MS - quiet, 360 - (now - lastCapture))));
            return;
        }
        capture(windowId, SettingsStore.online(this) ? "auto" : SettingsStore.source(this), SettingsStore.target(this));
    }

    private void captureVisualDuringMotion() {
        if (Build.VERSION.SDK_INT < 34 || !isActive() || destroyed || windowId < 0 || capturing
                || verifiedWindow != windowId || secureWindow == windowId
                || visualTemplates.isEmpty() || SystemClock.uptimeMillis() - lastCapture < 360) return;
        capture(windowId, SettingsStore.online(this) ? "auto" : SettingsStore.source(this), SettingsStore.target(this), true);
    }

    private List<VisualInput> visualInputs(Rect frame) {
        List<VisualInput> rows = new ArrayList<>();
        long now = SystemClock.elapsedRealtimeNanos();
        for (TextRegion region : visible) {
            RegionKey key = RegionKey.of(region);
            LiveAnchor anchor = anchors.get(key);
            if (region.fromImage || region.nodeId == 0 || region.source.length() < 26
                    || anchor == null || anchor.pending || anchor.node == null || region.clip == null) continue;
            Rect clip = new Rect(region.clip);
            if (!clip.intersect(frame)) continue;
            VisualAnchor.Sample seed = visualTemplates.get(key);
            boolean seedable = anchor.visualNativeBounds != null && !anchor.guard.hidden()
                    && ScrollFollow.current(anchor.visualNativeAt, now, 450)
                    && Math.abs(region.bounds.top - anchor.visualNativeBounds.top) <= 5
                    && Math.abs(region.bounds.left - anchor.visualNativeBounds.left) <= 4
                    && clip.contains(region.bounds);
            if (seed == null && !seedable) continue;
            rows.add(new VisualInput(key, region.bounds.top, clip, new Rect(region.bounds), seedable, seed));
        }
        rows.sort(java.util.Comparator.comparing((VisualInput r) -> r.seed == null)
                .thenComparingInt(r -> Math.abs(r.bounds.centerY() - frame.centerY())));
        List<VisualInput> selected = new ArrayList<>(rows.subList(0, Math.min(rows.size(), 4)));
        if (rows.size() > 4 && selected.get(3).seed != null) {
            for (int i = 4; i < rows.size(); i++) if (rows.get(i).seed == null) {
                selected.set(3, rows.get(i));
                break;
            }
        }
        return selected;
    }

    private static VisualResult matchVisual(Bitmap bitmap, Rect frame, List<VisualInput> inputs, long started) {
        Map<RegionKey, VisualAnchor.Sample> seeds = new LinkedHashMap<>();
        Map<RegionKey, Integer> tops = new LinkedHashMap<>();
        // A size or scale mismatch is not evidence of motion.
        if (bitmap.getWidth() != frame.width() || bitmap.getHeight() != frame.height()) return new VisualResult(seeds, tops);
        for (VisualInput r : inputs) {
            if (System.nanoTime() - started > VisualAnchor.MAX_MS * 1_000_000L) break;
            VisualAnchor.Sample old = r.seed;
            int left = old == null ? r.bounds.left + 5 : old.left();
            int width = old == null ? Math.min(880, r.bounds.width() - 10) : old.width();
            if (width < 70 || left < r.clip.left || left + width > r.clip.right
                    || old != null && Math.abs(left - r.bounds.left - 5) > 5) continue;
            int lo = r.clip.top, hi = r.clip.bottom;
            int height = hi - lo;
            int[][] columns = new int[32][height];
            for (int col = 0; col < columns.length; col++) {
                int x = left + col * width / columns.length;
                bitmap.getPixels(columns[col], 0, 1, x - frame.left, lo - frame.top, 1, height);
            }
            VisualAnchor.Gray gray = (x, y) -> {
                int col = ((x - left) * 32 + width - 1) / width;
                int c = columns[col][y - lo];
                return ((c >>> 16 & 255) + 2 * (c >>> 8 & 255) + (c & 255)) / 4;
            };
            if (old != null) {
                VisualAnchor.Match match = VisualAnchor.find(old, gray, r.top, lo, hi);
                if (match != null) tops.put(r.key, match.top());
            } else if (r.seedable) {
                int sampleTop = r.bounds.top + 4;
                int sampleHeight = Math.min(164, r.bounds.bottom - sampleTop - 2);
                VisualAnchor.Sample sample = VisualAnchor.sample(gray, left, sampleTop, width, sampleHeight, r.top, r.bounds.height());
                if (sample != null && VisualAnchor.find(sample, gray, r.top, lo, hi) != null) seeds.put(r.key, sample);
            }
        }
        return new VisualResult(seeds, tops);
    }

    private void applyVisual(VisualResult result, int motion, long started, boolean moving) {
        if (System.nanoTime() - started > (moving ? 75L : VisualAnchor.MAX_MS) * 1_000_000L) {
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.VISUAL_EXPIRED, result.tops.size());
            return;
        }
        if (!moving) visualTemplates.putAll(result.seeds);
        while (visualTemplates.size() > 32) visualTemplates.remove(visualTemplates.keySet().iterator().next());
        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.VISUAL_SEEDED, result.seeds.size());
        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.VISUAL_MATCHED, result.tops.size());
        if (result.tops.isEmpty()) return;
        long now = SystemClock.elapsedRealtimeNanos();
        List<TextRegion> corrected = new ArrayList<>(visible.size());
        int count = 0;
        for (TextRegion r : visible) {
            RegionKey key = RegionKey.of(r);
            Integer y = result.tops.get(key);
            VisualAnchor.Sample seed = visualTemplates.get(key);
            int dy = y == null ? 0 : y - r.bounds.top;
            boolean peer = false;
            if (moving && Math.abs((long) dy) > 48) for (TextRegion other : visible) {
                Integer otherY = result.tops.get(RegionKey.of(other));
                if (other != r && other.group == r.group && otherY != null
                        && Math.abs((long) otherY - other.bounds.top - dy) <= 14) {
                    peer = true;
                    break;
                }
            }
            LiveAnchor anchor = anchors.get(key);
            if (y != null && anchor != null && anchor.node != null && !anchor.pending && r.clip != null
                    && Math.abs((long) dy) <= VisualAnchor.RANGE
                    && (!moving || VisualAnchor.movingMatch(dy, peer))) {
                Rect chosen = new Rect(r.bounds);
                chosen.offsetTo(chosen.left, y);
                // Restore only a previously measured full-height paragraph, never the height
                // of the viewport or guessed blank space. Existing paint clips still apply.
                if (seed != null && seed.paragraphHeight() > chosen.height())
                    chosen.bottom = chosen.top + seed.paragraphHeight();
                if (chosen.equals(r.bounds) || Math.abs((long) dy) < 3 && chosen.height() == r.bounds.height()) {
                    corrected.add(r);
                    continue;
                }
                Rect exposed = new Rect(chosen);
                if (exposed.intersect(r.clip) && exposed.intersect(viewport)
                        && protectedAreas.stream().noneMatch(area -> Rect.intersects(area, exposed))
                        && blockingWindows.stream().noneMatch(area -> Rect.intersects(area, exposed))) {
                    boolean extentChanged = r.bounds.height() != chosen.height();
                    r = r.atPosition(chosen, r.clip);
                    anchor.visualMotionLock = moving;
                    anchor.visualAt = now;
                    anchor.visualSequence = motion;
                    anchor.visualTop = y;
                    anchor.trustedAt = now;
                    anchor.staleHidden = false;
                    anchor.guard.accept(y, y, now, true);
                    anchor.placement.observed(now);
                    // Keep the corrected paragraph out of whole-column motion until rebound.
                    if (!moving) {
                        anchor.independent = true;
                        anchor.sharedMotion = false;
                    }
                    DIAG.renderIssue(exposed.top > chosen.top || exposed.bottom < chosen.bottom
                            ? DiagnosticsRecorder.RenderIssue.VISUAL_SOURCE_CLIPPED
                            : DiagnosticsRecorder.RenderIssue.VISUAL_SOURCE_COMPLETE, 1);
                    if (overlay != null) overlay.acceptVisual(r, now, y - dy, moving, extentChanged);
                    count++;
                }
            }
            corrected.add(r);
        }
        if (count > 0) {
            visible = corrected;
            updateAreaRects();
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.VISUAL_APPLIED, count);
        }
    }

    private void queueShareReference() {
        if (Build.VERSION.SDK_INT < 34 || destroyed || !isActive() || !ScreenShareService.active) return;
        long now = SystemClock.uptimeMillis(), generation = ScreenShareService.shareGeneration;
        if (shareBootstrapGeneration != generation) {
            shareBootstrapGeneration = generation;
            shareBootstrapUntil = now + 2400;
        }
        if (!handler.hasCallbacks(shareReferenceTick)) handler.post(shareReferenceTick);
    }

    @android.annotation.TargetApi(34)
    private void bootstrapShareReference() {
        if (Build.VERSION.SDK_INT < 34 || destroyed || !isActive() || !ScreenShareService.active || !unlocked()) return;
        long now = SystemClock.uptimeMillis();
        int id = windowId, epoch = windowEpoch;
        long generation = ScreenShareService.shareGeneration;
        if (id >= 0 && secureWindow == id) return;
        boolean ready = id >= 0 && verifiedWindow == id && !capturing && !shareReferenceInFlight;
        Rect frame = new Rect(viewport);
        List<ShareCalibration.Box> coveredOverlays = ready ? coveredOverlayBoxes(frame) : Collections.emptyList();
        Rect roi = ready ? referenceReadingArea(frame, coveredOverlays) : null;
        if (!ready || roi == null || !ShareBootstrap.due(shareReferenceAttempt, now)
                || !ShareBootstrap.due(lastCapture, now)) {
            if (now < shareBootstrapUntil) {
                if (id < 0 || verifiedWindow != id) schedule(0, true);
                else if (roi == null) requestAnchors(0);
                handler.postDelayed(shareReferenceTick, 145);
            }
            return;
        }
        shareReferenceAttempt = now;
        lastCapture = now;
        shareReferenceInFlight = true;
        long ticket = ++shareReferenceTicket;
        handler.postDelayed(() -> {
            if (ticket != shareReferenceTicket || !shareReferenceInFlight) return;
            shareReferenceTicket++;
            shareReferenceInFlight = false;
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_BOOTSTRAP_CAPTURE_FAILED, 1);
            if (SystemClock.uptimeMillis() < shareBootstrapUntil) queueShareReference();
        }, 680);
        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_BOOTSTRAP_REQUEST, 1);
        try {
            takeScreenshotOfWindow(id, shareReferenceReader, new TakeScreenshotCallback() {
                @Override public void onSuccess(ScreenshotResult result) {
                    long capturedAt = screenshotCaptureTime(result);
                    ScreenShareService.Reference readyReference = null;
                    try (HardwareBuffer buffer = result.getHardwareBuffer()) {
                        Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                        if (hardware != null) try {
                            Bitmap bitmap = hardware.copy(Bitmap.Config.ARGB_8888, false);
                            if (bitmap != null) try { readyReference = sourceReference(bitmap, frame, roi, coveredOverlays, epoch, id, capturedAt); }
                            finally { bitmap.recycle(); }
                        } finally { hardware.recycle(); }
                    } catch (RuntimeException unavailable) {
                        // Android may invalidate its surface as the reader switches apps.
                    }
                    ScreenShareService.Reference delivered = readyReference;
                    handler.post(() -> {
                        if (ticket != shareReferenceTicket) return;
                        shareReferenceInFlight = false;
                        if (destroyed || !isActive() || !ScreenShareService.active || !unlocked()
                                || !ShareBootstrap.sameTarget(generation, ScreenShareService.shareGeneration,
                                        epoch, windowEpoch, id, windowId)
                                || verifiedWindow != id || secureWindow == id || !frame.equals(viewport)) return;
                        if (delivered != null && ScreenShareService.publishReference(delivered)) {
                            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_REFERENCE_READY, 1);
                            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_BOOTSTRAP_READY, 1);
                        } else if (SystemClock.uptimeMillis() < shareBootstrapUntil) queueShareReference();
                    });
                }

                @Override public void onFailure(int error) {
                    handler.post(() -> {
                        if (ticket != shareReferenceTicket) return;
                        shareReferenceInFlight = false;
                        DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_BOOTSTRAP_CAPTURE_FAILED, 1);
                        if (destroyed || !isActive() || !ScreenShareService.active
                                || !ShareBootstrap.sameTarget(generation, ScreenShareService.shareGeneration,
                                        epoch, windowEpoch, id, windowId)) return;
                        if (error == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                            secureWindow = id;
                            verifiedWindow = -1;
                            translator.stopOnline();
                            clearContent();
                            recordWindow(DiagnosticsRecorder.Window.PROTECTED_WINDOW_SKIPPED);
                        } else if (SystemClock.uptimeMillis() < shareBootstrapUntil) queueShareReference();
                    });
                }
            });
        } catch (RuntimeException unavailable) {
            shareReferenceInFlight = false;
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_BOOTSTRAP_CAPTURE_FAILED, 1);
            if (now < shareBootstrapUntil) handler.postDelayed(shareReferenceTick,145);
        }
    }

    @android.annotation.TargetApi(34)
    private void capture(int id, String from, String to) { capture(id, from, to, false); }

    @android.annotation.TargetApi(34)
    private void capture(int id, String from, String to, boolean movingVisual) {
        if (sensitiveContent || shareReferenceInFlight || !movingVisual
                && ScrollMath.moving(Math.max(lastMotion, visualMotionAt), SystemClock.uptimeMillis())) return;
        long snapshotStarted = System.nanoTime();
        lastCapture = SystemClock.uptimeMillis();
        capturing = true;
        int version = scene;
        int epoch = windowEpoch;
        int capturedMotion = scrollSequence;
        boolean refreshOcr = visualDirty;
        if (!movingVisual) visualDirty = false;
        Rect frame = new Rect(viewport);
        List<VisualInput> visualRows = verifiedWindow == id ? visualInputs(frame) : Collections.emptyList();
        if (movingVisual && visualRows.isEmpty()) { capturing = false; return; }
        DIAG.renderIssue(movingVisual ? DiagnosticsRecorder.RenderIssue.VISUAL_MOTION_CAPTURE
                : DiagnosticsRecorder.RenderIssue.VISUAL_IDLE_CAPTURE, 1);
        try {
            takeScreenshotOfWindow(id, images, new TakeScreenshotCallback() {
                @Override public void onSuccess(ScreenshotResult screenshot) {
                    long capturedAt = screenshotCaptureTime(screenshot);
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
                    if (movingVisual) {
                        VisualResult result = null;
                        if (bitmap != null) {
                            try { result = matchVisual(bitmap, frame, visualRows, snapshotStarted); }
                            catch (RuntimeException invalid) { /* An invalid surface is not geometry. */ }
                            finally { bitmap.recycle(); }
                        }
                        VisualResult found = result;
                        handler.post(() -> {
                            capturing = false;
                            if (found == null || epoch != windowEpoch || id != windowId || !isActive()
                                    || version != scene || capturedMotion != scrollSequence || secureWindow == id) {
                                DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.VISUAL_EXPIRED, 1);
                                return;
                            }
                            applyVisual(found, capturedMotion, snapshotStarted, true);
                            if (!found.tops.isEmpty()) render();
                        });
                        return;
                    }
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
                        readImage(bitmap, version, id, frame, from, to, refreshOcr, snapshotStarted, capturedMotion, visualRows, capturedAt);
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
                           boolean refreshOcr, long snapshotStarted, int capturedMotion, List<VisualInput> visualRows,
                           long capturedAt) {
        if (bitmap == null || destroyed || version != scene || !isActive()) {
            recordSnapshot(snapshotStarted, -1, -1, destroyed || version != scene || !isActive());
            if (bitmap != null) bitmap.recycle();
            if (!destroyed && version == scene) visualDirty = true;
            capturing = false;
            return;
        }
        List<TextRegion> nativeSnapshot = visible;
        boolean shareActive = ScreenShareService.active && verifiedWindow == id && secureWindow != id;
        List<ShareCalibration.Box> coveredOverlays = shareActive ? coveredOverlayBoxes(frame) : Collections.emptyList();
        Rect flowRect = shareActive ? referenceReadingArea(frame, coveredOverlays) : null;
        if (ScreenShareService.active && flowRect == null)
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_NO_TRUSTED_ROI, 1);
        int flowEpoch = windowEpoch;
        long flowSession = ScreenShareService.shareGeneration;
        List<TextRegion> imageSnapshot = imageText;
        Map<String, Long> fingerprints = new HashMap<>(imageFingerprints);
        images.execute(() -> {
            // Gemini: drop stale screenshot/OCR/scan work as soon as the validity window expires
            if (ocrStale(version, capturedMotion)) {
                recordSnapshot(snapshotStarted, -1, -1, true);
                bitmap.recycle();
                handler.post(() -> capturing = false);
                return;
            }
            Map<String, TextRegion> samples = new HashMap<>();
            List<TextRegion> checked = new ArrayList<>();
            android.os.Trace.beginSection("Qingi/SNAPSHOT_PREPARE");
            try {
                if (ocrStale(version, capturedMotion)) {
                    recordSnapshot(snapshotStarted, -1, -1, true);
                    bitmap.recycle();
                    handler.post(() -> capturing = false);
                    return;
                }
                ScreenShareService.Reference shareRef = sourceReference(bitmap, frame, flowRect, coveredOverlays, flowEpoch, id, capturedAt);
                VisualResult visual = matchVisual(bitmap, frame, visualRows, snapshotStarted);
                handler.post(() -> {
                    if (id == windowId && !ocrStale(version, capturedMotion)) {
                        if (shareRef != null && ScreenShareService.active && flowEpoch == windowEpoch
                                && flowSession == ScreenShareService.shareGeneration
                                && ScreenShareService.publishReference(shareRef)) {
                            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_REFERENCE_READY, 1);
                        }
                        applyVisual(visual, capturedMotion, snapshotStarted, false);
                        if (!visual.tops.isEmpty()) render();
                    }
                });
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
                        refreshOcr, samples, imageSnapshot, checked, snapshotStarted, pickUs, capturedMotion));
            } catch (RuntimeException unavailable) {
                recordSnapshot(snapshotStarted, -1, -1, false);
                bitmap.recycle();
                handler.post(() -> capturing = false);
            } finally { android.os.Trace.endSection(); }
        });
    }

    private List<ShareCalibration.Box> coveredOverlayBoxes(Rect frame) {
        if (overlay == null || !overlay.hasTranslations() || frame == null || frame.isEmpty()) {
            return Collections.emptyList();
        }
        boolean online = SettingsStore.online(this);
        boolean useBergamot = !online && settings != null && settings.getBoolean(SettingsStore.BERGAMOT, false);
        String from = SettingsStore.source(this);
        String to = SettingsStore.target(this);
        List<ShareCalibration.Box> covered = new ArrayList<>();
        for (TextRegion row : visible) {
            if (translator.cachedForDisplay(from, to, online, useBergamot, row.source) == null) continue;
            Rect mask = new Rect(row.cover);
            if (row.clip != null && !mask.intersect(row.clip)) continue;
            if (mask.intersect(frame)) {
                covered.add(new ShareCalibration.Box(mask.left, mask.top, mask.right, mask.bottom));
            }
        }
        for (TextRegion row : imageText) {
            if (translator.cachedForDisplay(from, to, online, useBergamot, row.source) == null) continue;
            Rect mask = new Rect(row.cover);
            if (mask.intersect(frame)) {
                covered.add(new ShareCalibration.Box(mask.left, mask.top, mask.right, mask.bottom));
            }
        }
        return covered;
    }

    private Rect referenceReadingArea(Rect frame, List<ShareCalibration.Box> coveredOverlays) {
        long now = SystemClock.elapsedRealtimeNanos();
        // Prefer an unoccluded region of the target window so MediaProjection (which includes
        // ReadingOverlay) and takeScreenshotOfWindow (target app only) compare identical pixels.
        Rect nativeFallback = null;
        for (TextRegion row : visible) {
            LiveAnchor a = anchors.get(RegionKey.of(row));
            if (row.fromImage || a == null || a.node == null || a.pending || a.guard.hidden()
                    || !ScrollFollow.current(a.trustedAt, now, 200)) continue;
            Rect candidate = new Rect(row.bounds);
            if (!candidate.intersect(frame) || row.clip == null || !candidate.intersect(row.clip)
                    || candidate.width() < frame.width() / 3 || candidate.height() < 100) continue;
            if (nativeFallback == null
                    || (long) candidate.width() * candidate.height() > (long) nativeFallback.width() * nativeFallback.height()) {
                nativeFallback = candidate;
            }
        }
        ShareCalibration.Box fallbackBox = nativeFallback != null
                ? new ShareCalibration.Box(nativeFallback.left, nativeFallback.top, nativeFallback.right, nativeFallback.bottom)
                : null;
        if (fallbackBox == null && overlay != null) {
            Rect drawn = overlay.calibrationArea(now);
            if (drawn != null && drawn.intersect(frame) && drawn.height() >= 100 && drawn.width() >= frame.width() / 3) {
                fallbackBox = new ShareCalibration.Box(drawn.left, drawn.top, drawn.right, drawn.bottom);
            }
        }
        ShareCalibration.Box chosen = ShareCalibration.selectUnoccludedRoi(
                new ShareCalibration.Box(frame.left, frame.top, frame.right, frame.bottom),
                coveredOverlays, fallbackBox);
        if (chosen == null) return null;
        if (nativeFallback != null) DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_REFERENCE_NATIVE, 1);
        return new Rect(chosen.left(), chosen.top(), chosen.right(), chosen.bottom());
    }

    private static long screenshotCaptureTime(ScreenshotResult result) {
        return ShareBootstrap.screenshotTime(result.getTimestamp(), SystemClock.uptimeMillis(),
                SystemClock.elapsedRealtimeNanos());
    }

    private static ScreenShareService.Reference sourceReference(Bitmap bitmap, Rect frame, Rect roi,
                                                                 List<ShareCalibration.Box> coveredOverlays,
                                                                 int epoch, int id, long capturedAt) {
        if (roi == null || capturedAt == 0) return null;
        if (!FrameSampling.sameAspect(bitmap.getWidth(), bitmap.getHeight(), frame.width(), frame.height())
                || !roi.intersect(frame) || roi.height() < 100 || roi.width() < frame.width() / 3) {
            DIAG.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_REFERENCE_GEOMETRY_REJECTED, 1);
            return null;
        }
        int w = ContinuousMotion.WIDTH, h = ContinuousMotion.HEIGHT;
        int sampleWidth = FrameSampling.rasterSize(frame.width(), frame.height());
        int sampleHeight = FrameSampling.rasterSize(frame.height(), frame.width());
        Bitmap reduced = Bitmap.createScaledBitmap(bitmap, sampleWidth, sampleHeight, true);
        byte[] shade = new byte[w * h];
        try {
            int[] row = new int[sampleWidth];
            for (int y = 0; y < h; y++) {
                reduced.getPixels(row, 0, sampleWidth, 0, FrameSampling.center(y,sampleHeight,h), sampleWidth, 1);
                for (int x = 0; x < w; x++) {
                    int c = row[FrameSampling.center(x,sampleWidth,w)];
                    shade[y*w+x] = FrameSampling.shade(c >>> 16 & 255, c >>> 8 & 255, c & 255);
                }
            }
        } finally { if (reduced != bitmap) reduced.recycle(); }
        int[] occluded = ShareCalibration.toExcludedGrid(
                new ShareCalibration.Box(frame.left, frame.top, frame.right, frame.bottom),
                coveredOverlays, w, h);
        return new ScreenShareService.Reference(epoch, id, frame.width(), frame.height(),
                capturedAt, (roi.left-frame.left)*w/frame.width(),
                (roi.top-frame.top)*h/frame.height(), (roi.right-frame.left)*w/frame.width(),
                (roi.bottom-frame.top)*h/frame.height(), shade, occluded);
    }

    private void applyImage(Bitmap bitmap, int version, int id, Rect frame, String from, String to,
                            boolean refreshOcr, Map<String, TextRegion> samples,
                            List<TextRegion> imageSnapshot, List<TextRegion> checked,
                            long snapshotStarted, long pickUs, int capturedMotion) {
        if (id != windowId || ocrStale(version, capturedMotion)) {
            if (!destroyed && version == scene) visualDirty = true;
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
        if (imageChanged) imageText = filterImageText(checked);
        submitAndRender();
        long now = SystemClock.uptimeMillis();
        long motion = Math.max(lastMotion, visualMotionAt);
        boolean hasNativeText = !visible.isEmpty() || !accessibleTextAreas.isEmpty();
        if (!SettingsStore.ocr(this) || !FinalPlacement.ocrDue(motion, now, lastOcr,
                refreshOcr || imageChanged, hasNativeText, !imageText.isEmpty())) {
            recordSnapshot(snapshotStarted, pickUs, -1, false);
            bitmap.recycle();
            capturing = false;
            return;
        }
        lastOcr = now;
        String ocrSource = "auto".equals(from) ? SettingsStore.source(this) : from;

        long ocrStarted = System.nanoTime();
        List<Rect> textAreas = new ArrayList<>(accessibleTextAreas);
        textAreas.addAll(protectedAreas);
        textAreas.addAll(blockingWindows);
        Runnable mlKit = () -> {
            TextRecognizer recognizer = recognizers.computeIfAbsent(ocrSource, ImageReading::recognizer);
            recognizer.process(InputImage.fromBitmap(bitmap, 0)).addOnCompleteListener(task -> {
                if (ocrStale(version, capturedMotion) || !task.isSuccessful()) {
                    recordSnapshot(snapshotStarted, pickUs, DiagnosticsRecorder.microsSince(ocrStarted),
                            ocrStale(version, capturedMotion));
                    bitmap.recycle();
                    capturing = false;
                    return;
                }
                com.google.mlkit.vision.text.Text first = task.getResult();
                long retryNow = SystemClock.uptimeMillis();
                boolean allowRetry = ImageReading.needsRetry(first) && textAreas.size() < 28
                        && (lastOcrRetry == 0 || retryNow - lastOcrRetry >= 3000);
                if (!allowRetry) {
                    finishOcr(bitmap, null, first, null, frame, textAreas, from, to, version, capturedMotion,
                            snapshotStarted, pickUs, ocrStarted, false);
                    return;
                }
                lastOcrRetry = retryNow;
                try {
                    images.execute(() -> {
                        if (ocrStale(version, capturedMotion)) {
                            handler.post(() -> finishOcr(bitmap, null, first, null, frame, textAreas, from, to,
                                    version, capturedMotion, snapshotStarted, pickUs, ocrStarted, true));
                            return;
                        }
                        Bitmap enhanced;
                        try {
                            enhanced = ImageReading.enhance(bitmap);
                        } catch (RuntimeException | OutOfMemoryError failed) {
                            handler.post(() -> finishOcr(bitmap, null, first, null, frame, textAreas, from, to,
                                    version, capturedMotion, snapshotStarted, pickUs, ocrStarted, true));
                            return;
                        }
                        handler.post(() -> {
                            if (ocrStale(version, capturedMotion)) {
                                finishOcr(bitmap, enhanced, first, null, frame, textAreas, from, to, version,
                                        capturedMotion, snapshotStarted, pickUs, ocrStarted, true);
                                return;
                            }
                            try {
                                recognizer.process(InputImage.fromBitmap(enhanced, 0)).addOnCompleteListener(retry ->
                                        finishOcr(bitmap, enhanced, first, retry.isSuccessful() ? retry.getResult() : null,
                                                frame, textAreas, from, to, version, capturedMotion,
                                                snapshotStarted, pickUs, ocrStarted, true));
                            } catch (RuntimeException failed) {
                                finishOcr(bitmap, enhanced, first, null, frame, textAreas, from, to, version,
                                        capturedMotion, snapshotStarted, pickUs, ocrStarted, true);
                            }
                        });
                    });
                } catch (java.util.concurrent.RejectedExecutionException unavailable) {
                    bitmap.recycle();
                    capturing = false;
                }
            });

        };
        boolean usePaddle = SettingsStore.prefs(this).getBoolean(SettingsStore.PADDLE,false)
                && ("en".equals(ocrSource) || "zh".equals(ocrSource));
        if (!usePaddle && (!"en".equals(ocrSource) || !SettingsStore.prefs(this).getBoolean(SettingsStore.ENGLISH_OCR, false))) {
            mlKit.run();
            return;
        }
        try {
            englishReader.execute(() -> {
                if (ocrStale(version, capturedMotion)) {
                    handler.post(() -> finishRegions(bitmap, null, null, null, frame, textAreas, from, to, version,
                            capturedMotion, snapshotStarted, pickUs, ocrStarted, false, java.util.Collections.emptyList()));
                    return;
                }
                List<TextRegion> lines = usePaddle ? paddleRows(bitmap, frame, textAreas, from, to, version, capturedMotion)
                        : EnglishOcr.read(this, bitmap, frame, textAreas, from, to);
                handler.post(() -> {
                    if (lines.isEmpty() && !ocrStale(version, capturedMotion)) mlKit.run();
                    else finishRegions(bitmap, null, null, null, frame, textAreas, from, to, version,
                            capturedMotion, snapshotStarted, pickUs, ocrStarted, false, lines);
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException closed) {
            bitmap.recycle();
            capturing = false;
        }
    }

    private void releasePaddle() {
        if (paddle!=null) { paddle.close(); paddle=null; }
    }

    private List<TextRegion> paddleRows(Bitmap bitmap, Rect frame, List<Rect> excluded,
                                        String from,String to,int version,int motion) {
        List<TextRegion> rows=new ArrayList<>();
        java.util.function.BooleanSupplier stale=()->destroyed || scene!=version || scrollSequence!=motion;
        try {
            if(stale.getAsBoolean())return rows;
            if(paddle==null)paddle=new PaddleReader(name->getAssets().open("paddle/"+name));
            int width=bitmap.getWidth(), height=bitmap.getHeight();
            int[] pixels=new int[width*height];
            bitmap.getPixels(pixels,0,width,0,0,width,height);
            for(PaddleReader.Line line:paddle.read(pixels,width,height,stale)){
                Rect area=ImageReading.screenBounds(new Rect(line.left(),line.top(),line.right(),line.bottom()),
                        frame,width,height);
                if(area!=null && !ImageReading.overlaps(area,excluded) && TextRegion.canTranslate(line.text(),from,to))
                    rows.add(new TextRegion(area,line.text(),true,area.height(),ReadingOverlay.LEFT,
                            android.graphics.Color.WHITE,android.graphics.Color.BLACK));
            }
        } catch(Exception | LinkageError | OutOfMemoryError failed) {
            releasePaddle();
            rows.clear();
        }
        if(!stale.getAsBoolean()) DIAG.renderIssue(rows.isEmpty()?DiagnosticsRecorder.RenderIssue.PADDLE_FALLBACK:
                DiagnosticsRecorder.RenderIssue.PADDLE_LINES,Math.max(1,rows.size()));
        return rows;
    }

    private boolean ocrStale(int version, int capturedMotion) {
        return destroyed || sensitiveContent || version != scene || capturedMotion != scrollSequence || !isActive()
                || ScrollMath.moving(Math.max(lastMotion, visualMotionAt), SystemClock.uptimeMillis());
    }

    private void finishOcr(Bitmap bitmap, Bitmap enhanced, com.google.mlkit.vision.text.Text first,
                           com.google.mlkit.vision.text.Text retry, Rect frame, List<Rect> textAreas,
                           String from, String to, int version, int capturedMotion, long snapshotStarted,
                           long pickUs, long ocrStarted, boolean retried) {
        finishRegions(bitmap, enhanced, first, retry, frame, textAreas, from, to, version, capturedMotion,
                snapshotStarted, pickUs, ocrStarted, retried, null);
    }

    private void finishRegions(Bitmap bitmap, Bitmap enhanced, com.google.mlkit.vision.text.Text first,
                           com.google.mlkit.vision.text.Text retry, Rect frame, List<Rect> textAreas,
                           String from, String to, int version, int capturedMotion, long snapshotStarted,
                           long pickUs, long ocrStarted, boolean retried, List<TextRegion> lines) {
        if (ocrStale(version, capturedMotion) || (first == null && lines == null)) {
            recordSnapshot(snapshotStarted, pickUs, DiagnosticsRecorder.microsSince(ocrStarted),
                    ocrStale(version, capturedMotion));
            if (enhanced != null) enhanced.recycle();
            bitmap.recycle();
            capturing = false;
            return;
        }
        try {
            images.execute(() -> {
                if (ocrStale(version, capturedMotion)) {
                    handler.post(() -> {
                        capturing = false;
                        recordSnapshot(snapshotStarted, pickUs, DiagnosticsRecorder.microsSince(ocrStarted), true);
                    });
                    if (enhanced != null) enhanced.recycle();
                    bitmap.recycle();
                    return;
                }
                List<TextRegion> styled = new ArrayList<>();
                Map<String, Long> fingerprints = new HashMap<>();
                android.os.Trace.beginSection("Qingi/OCR_POSTPROCESS");
                try {
                    int[] skips = {0};
                    List<TextRegion> found = lines != null ? lines : ImageReading.regions(first, frame, bitmap.getWidth(),
                            bitmap.getHeight(), textAreas, from, to, count -> skips[0] += count);
                    int firstCount = found.size();
                    int added = retry == null ? 0 : ImageReading.addMissing(found, ImageReading.regions(retry, frame,
                            enhanced.getWidth(), enhanced.getHeight(), textAreas, from, to, count -> {}));
                    DIAG.ocrEvidence(firstCount, added, retried, retry != null,
                            enhanced == null ? 1000 : enhanced.getWidth() * 1000 / bitmap.getWidth());
                    for (TextRegion item : found) {
                        TextRegion region = ImageReading.sample(item, bitmap, frame);
                        styled.add(region);
                        fingerprints.put(styleKey(region), ImageReading.fingerprint(region, bitmap, frame));
                    }
                    handler.post(() -> {
                        capturing = false;
                        long ocrUs = DiagnosticsRecorder.microsSince(ocrStarted);
                        if (ocrStale(version, capturedMotion)) {
                            if (version == scene) visualDirty = true;
                            recordSnapshot(snapshotStarted, pickUs, ocrUs, true);
                            return;
                        }
                        translator.recordInputSkips(this, skips[0]);
                        imageFingerprints.clear();
                        imageFingerprints.putAll(fingerprints);
                        imageText = filterImageText(styled);
                        lastOcrApplied = SystemClock.uptimeMillis();
                        submitAndRender();
                        recordSnapshot(snapshotStarted, pickUs, ocrUs, false);
                    });
                } catch (RuntimeException unavailable) {
                    recordSnapshot(snapshotStarted, pickUs, DiagnosticsRecorder.microsSince(ocrStarted), false);
                    handler.post(() -> capturing = false);
                } finally {
                    android.os.Trace.endSection();
                    if (enhanced != null) enhanced.recycle();
                    bitmap.recycle();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException unavailable) {
            if (enhanced != null) enhanced.recycle();
            bitmap.recycle();
            capturing = false;
        }
    }

    private String styleKey(TextRegion region) {
        return region.source + '\n' + region.group + ':' + region.bounds.left + ':'
                + region.bounds.width() + ':' + region.bounds.height();
    }

    private void prepareOverlay() {
        if (overlay != null) return;
        ReadingOverlay candidate = new ReadingOverlay(this, () -> requestAnchors(0), this::scheduleRender, this::prioritizePlacement);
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
        // Apply a verified cached result now, before starting work for the cache misses.
        render();
        if ((!strings.isEmpty() || !upcomingText.isEmpty()) && (!online || Build.VERSION.SDK_INT < 34 || verifiedWindow == windowId)) {
            translator.submit(this, from, to, online, strings, AheadReading.rank(upcomingText, movingGroup, readingDirection));
        } else {
            translator.discardPending();
        }
    }

    private void render() {
        if (overlay == null) return;
        if (!isActive() || windowId < 0
                || SettingsStore.online(this) && Build.VERSION.SDK_INT >= 34 && verifiedWindow != windowId) {
            overlay.clear();
            return;
        }
        long now = SystemClock.uptimeMillis();
        long nowNanos = SystemClock.elapsedRealtimeNanos();
        boolean moving = ScrollMath.moving(lastMotion, now) || ScrollMath.moving(visualMotionAt, now);
        if (!imageText.isEmpty() && lastOcrApplied > 0 && now - lastOcrApplied >= 3600) {
            imageText = Collections.emptyList();
            imageFingerprints.clear();
            visualDirty = true;
        }
        List<TextRegion> frame = new ArrayList<>(visible.size() + imageText.size());
        Map<TextRegion, Long> ready = new HashMap<>();
        boolean retryPlacement = false;
        String from = SettingsStore.source(this), to = SettingsStore.target(this);
        boolean online = SettingsStore.online(this);
        boolean useBergamot=SettingsStore.prefs(this).getBoolean(SettingsStore.BERGAMOT,false);
        for (TextRegion region : visible) {
            LiveAnchor anchor = anchors.get(RegionKey.of(region));
            if (anchor != null && moving && !anchor.pending && !anchor.staleHidden
                    && !ScrollFollow.current(anchor.trustedAt, nowNanos, ScrollFollow.DISPLAY_HOLD_MS)) {
                anchor.staleHidden = true;
                DIAG.renderIssueSample(DiagnosticsRecorder.RenderIssue.STALE_GEOMETRY_DISCARDED, 1);
            }
            boolean fresh = anchor != null && anchor.node != null && !anchor.pending
                    && !anchor.guard.hidden() && !anchor.staleHidden;
            // The overlay glides from this measured top. Adding another lead here
            // draws the block ahead of the text and the next sample snaps it back.
            frame.add(region);
            if (fresh) {
                ready.put(region, !moving ? Long.MAX_VALUE : anchor.trustedAt);
                anchor.cachePlacementRetry = false;
            } else if (anchor != null && anchor.node != null
                    && Rect.intersects(region.bounds, viewport) && translator.cachedForDisplay(from, to, online, useBergamot, region.source) != null) {
                if (moving) recoveryAnchors.offer(RegionKey.of(region), now);
                if (!anchor.cachePlacementRetry) {
                    anchor.cachePlacementRetry = true;
                    retryPlacement = true;
                }
            }
        }
        frame.addAll(imageText);
        overlay.update(frame, viewport, to, text -> translator.cachedForDisplay(from, to, online, useBergamot, text),
                SettingsStore.fontScale(this),
                SettingsStore.compare(this), protectedAreas, accessibleTextAreas, blockingWindows, moving,
                region -> region.fromImage ? Long.MAX_VALUE : ready.getOrDefault(region, 0L));
        if (retryPlacement) {
            DIAG.renderIssueSample(DiagnosticsRecorder.RenderIssue.CACHED_PLACEMENT_RETRY, 1);
            requestAnchors(moving ? 0 : 36);
        } else if (overlay.hasTranslations()) requestAnchors(80);
        if (moving) keepFreshnessPulse();
    }

    private void keepFreshnessPulse() {
        if (!freshnessScheduled && !visible.isEmpty()) {
            freshnessScheduled = true;
            handler.postDelayed(freshnessTick, 48);
        }
    }

    private void clearContent() {
        recoveryAnchors.clear();
        visible = Collections.emptyList();
        anchors.clear();
        ScreenShareService.clearReference();
        visualTemplates.clear();
        handler.removeCallbacks(visualSettle);
        groupOrigins.clear();
        motionLeads.clear();
        groupSampleTimes.clear();
        groupClips.clear();
        visualMotionAt = 0;
        batchRetries.clear();
        clipSampleTimes.clear();
        responsiveBatchGroup = 0;
        secondProbeAfter = null;
        handler.removeCallbacks(originTick);
        originScheduled = false;
        movingGroup = 0;
        readingDirection = 0;
        verticalScrolls.clear();
        nativeOrigins.clear();
        if (pendingScrollEvent != null) {
            pendingScrollEvent.recycle();
            pendingScrollEvent = null;
        }
        remainingAtRest = 0;
        anchorCursor = 0;
        handler.removeCallbacks(anchorTick);
        handler.removeCallbacks(freshnessTick);
        anchorScheduled = false;
        freshnessScheduled = false;
        imageText = Collections.emptyList();
        upcomingText = Collections.emptyList();
        sceneAreas = Collections.emptyList();
        protectedAreas = Collections.emptyList();
        blockingWindows = Collections.emptyList();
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
        treeDebounceUntil = SystemClock.uptimeMillis() + ScanTuning.GEOMETRY_DEBOUNCE_MS;
        webWindow = false;
        protectedAreas = Collections.emptyList();
        secureWindow = -1;
        verifiedWindow = -1;
        sensitiveContent = false;
        lastOcr = lastOcrRetry = lastOcrApplied = 0;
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
    private record Foreground(int id, String owner, Rect bounds, AccessibilityNodeInfo root, List<Rect> blocking) {}
    private static final class LiveAnchor {
        AccessibilityNodeInfo node;
        final ScrollGroups.Container container;
        long readAt, trustedAt, visualAt, visualNativeAt;
        int visualTop, visualSequence;
        boolean visualMotionLock;
        int missedReads;
        DirectPlacement.Source direct;
        Rect visualNativeBounds;
        final CoverGeometry.Placement placement;
        final ScrollFollow.Guard guard = new ScrollFollow.Guard();
        boolean pending, independent, sharedMotion, provisional, cachePlacementRetry, staleHidden;
        long unusableSince;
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
    private record AnchorReading(AccessibilityNodeInfo node, Rect bounds, Rect clip, long startedAt, long readAt, boolean unknown) {}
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
                            boolean sensitive, int inspected, int interactive, int skipped, List<AheadReading.Candidate> upcoming) {}
    private record NodeEntry(AccessibilityNodeInfo node, ScrollGroups.Container container, boolean web,
                             long acquiredAt, int hiddenDepth, Rect aheadParent, String path, CardPlacement.Box card) {
        NodeEntry(AccessibilityNodeInfo node, ScrollGroups.Container container, boolean web) {
            this(node, container, web, SystemClock.elapsedRealtimeNanos(), 0, null, "", null);
        }
    }
}
