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
    private List<Rect> protectedAreas = java.util.Collections.emptyList();
    private List<Rect> surroundingText = java.util.Collections.emptyList();
    private boolean moving;
    private final List<Patch> patches = new ArrayList<>();
    private final List<Patch> onScreen = new ArrayList<>();
    private final CoverGeometry.Claims coverage = new CoverGeometry.Claims();
    private final Runnable layoutReady;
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

    ReadingOverlay(Context context, Runnable layoutReady) {
        super(context);
        this.layoutReady = layoutReady;
        density = context.getResources().getDisplayMetrics().density;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    }

    void scanStats(int nodes, int interactive) {
        scanNodeCount = nodes;
        scanFilteredCount = interactive;
    }

    void update(List<TextRegion> regions, Rect viewport, String from, String to,
                boolean online, int fontScale, boolean compare, List<Rect> protectedAreas,
                List<Rect> surroundingText, boolean moving, java.util.function.Predicate<TextRegion> positioned) {
        long started = System.nanoTime();
        this.protectedAreas = protectedAreas;
        this.surroundingText = surroundingText;
        this.moving = moving;
        usableScreen.set(viewport);
        patches.clear();
        List<LayoutKey> missing = new ArrayList<>();
        int rejected = 0;
        TranslationEngine engine = TranslationEngine.INSTANCE;
        for (TextRegion region : regions) {
            String translated = engine.get(from, to, online, region.source);
            if (translated == null) {
                continue;
            }
            String text = translated.trim();
            if (text.isEmpty() || text.equalsIgnoreCase(region.source.trim())) continue;
            if (region.bounds.width() < 11 * density) {
                rejected++;
                continue;
            }
            LayoutKey key = new LayoutKey(text, region.source, compare, region.bounds.width(), region.bounds.height(),
                    region.alignment, region.fontStyle, fontScale, to, region.lines);
            Fitted fitted = layouts.get(key);
            PresentedKey sameParagraph = region.fromImage || region.nodeId == 0 ? null
                    : new PresentedKey(region.group, region.nodeId, region.source, text, to, compare, fontScale);
            if (fitted == null) {
                missing.add(key);
                if (sameParagraph != null) fitted = presented.get(sameParagraph);
            } else if (sameParagraph != null) {
                presented.put(sameParagraph, fitted);
            }
            if (fitted != null && positioned.test(region)) patches.add(new Patch(region, fitted, shader(region)));
        }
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
                            Fitted layout = prepareLayout(key);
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
        presented.evictAll();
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
        if (!key.compare && translation.getHeight() < key.height && key.height >= size * 2) {
            translation = paragraphLayout(key, translation, width, size, locale);
        }
        StaticLayout shortTranslation = brief.isEmpty() ? null
                : layout(key, brief, width, size * 0.68f, Color.GRAY, Typeface.NORMAL, locale);
        int gap = original == null && shortTranslation == null ? 0 : Math.max(1, Math.round(density));
        return new Fitted(translation, original, shortTranslation, padding, gap);
    }

    private StaticLayout paragraphLayout(LayoutKey key, StaticLayout natural, int width, float size, Locale locale) {
        // Estimate source rows once for the full paragraph. The scroll offset and the currently
        // visible slice do not participate in line breaking.
        float sourceSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                16f, getResources().getDisplayMetrics());
        int available = key.height;
        int sourceRows;
        if (key.lines != null) {
            sourceRows = key.lines.count();
            available -= key.lines.topInset() + key.lines.bottomInset();
        } else {
            sourceRows = layout(key, key.original, width, sourceSize, Color.BLACK, key.style, Locale.ROOT).getLineCount();
        }
        int rows = Math.min(sourceRows, Math.max(1, (int)(available / size)));
        if (rows < 2) return natural;
        StaticLayout result = natural;
        if (result.getLineCount() < rows) {
            // Keep whole words and grapheme clusters under Android's normal line breaker.
            int low = Math.max(1, width / 2), high = width;
            while (low <= high) {
                int mid = low + (high - low) / 2;
                StaticLayout probe = layout(key, key.text, mid, size, Color.BLACK, key.style, locale);
                if (probe.getLineCount() >= rows) {
                    if (probe.getHeight() <= available) result = probe;
                    low = mid + 1;
                } else {
                    if (probe.getLineCount() > result.getLineCount() && probe.getHeight() <= available) result = probe;
                    high = mid - 1;
                }
            }
        }
        int extra = CoverGeometry.rowSpacing(available, result.getHeight(), result.getLineCount(), size);
        if (extra == 0) return result;
        return layout(key, key.text, result.getWidth(), size, Color.BLACK, key.style, locale, extra);
    }

    private StaticLayout layout(LayoutKey key, String text, int width, float size, int color, int style, Locale locale) {
        return layout(key, text, width, size, color, style, locale, 0);
    }

    private StaticLayout layout(LayoutKey key, String text, int width, float size, int color, int style,
                                Locale locale, int extraSpacing) {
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
        return StaticLayout.Builder.obtain(text, 0, text.length(), ink, width)
                .setAlignment(alignment)
                .setIncludePad(false)
                .setLineSpacing(extraSpacing, 0.89f)
                .build();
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
        super.onDraw(canvas);
        if (patches.isEmpty()) {
            requestRefresh(false);
            recordDraw(drawStarted, false, 0, 0);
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
        for (Rect area : protectedAreas) canvas.clipOutRect(area);
        coverage.reset(patches.size());
        for (Patch patch : patches) {
            TextRegion region = patch.region;
            if (!claimVisibleArea(region.bounds, region.clip)) continue;
            onScreen.add(patch);
            drawMask(canvas, patch);
        }
        for (int i = 0; i < onScreen.size(); i++) drawTranslation(canvas, onScreen.get(i), i);
        canvas.restoreToCount(checkpoint);
        requestRefresh(moving);
        recordDraw(drawStarted, moving, onScreen.size(), protectedAreas.size());
    }

    private void recordDraw(long started, boolean animating, int painted, int clips) {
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

    private boolean claimVisibleArea(Rect box, Rect clip) {
        Rect limit = clip == null ? usableScreen : clip;
        return Rect.intersects(box, limit) && Rect.intersects(box, usableScreen)
                && coverage.claim(box.left, box.top, box.right, box.bottom);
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
        if (region.clip != null) canvas.clipRect(region.clip);
        if (!box.equals(region.cover)) {
            for (Rect neighbor : surroundingText) {
                if (!Rect.intersects(neighbor, box) && Rect.intersects(neighbor, region.cover)) canvas.clipOutRect(neighbor);
            }
            for (Patch other : patches) {
                Rect neighbor = other.region.bounds;
                if (!Rect.intersects(neighbor, box) && Rect.intersects(neighbor, region.cover)) canvas.clipOutRect(neighbor);
            }
        }
        mask.setColor(region.background | 0xff000000);
        mask.setShader(patch.background);
        canvas.drawRect(region.cover, mask);
        canvas.restoreToCount(layer);
    }

    private void drawTranslation(Canvas canvas, Patch patch, int index) {
        TextRegion region = patch.region;
        Rect box = region.bounds;
        int layer = canvas.save();
        if (region.clip != null) canvas.clipRect(region.clip);
        Fitted fitted = patch.fitted;
        int bottom = box.bottom;
        int topInset = region.lines == null || fitted.original != null ? 0 : region.lines.topInset();
        if (fitted.height() + topInset > box.height()) {
            bottom = region.clip == null ? usableScreen.bottom : Math.min(usableScreen.bottom, region.clip.bottom);
            for (Rect neighbor : surroundingText) bottom = overflowBottom(box, neighbor, bottom);
            for (Patch other : onScreen) bottom = overflowBottom(box, other.region.bounds, bottom);
        }
        canvas.clipRect(box.left, box.top, box.right, bottom);
        for (int i = 0; i < index; i++) {
            TextRegion owner = onScreen.get(i).region;
            if (!Rect.intersects(box, owner.bounds)) continue;
            Rect limit = owner.clip == null ? usableScreen : owner.clip;
            int x = Math.max(owner.bounds.left, limit.left), y = Math.max(owner.bounds.top, limit.top);
            int right = Math.min(owner.bounds.right, limit.right);
            int ownerBottom = Math.min(owner.bounds.bottom, limit.bottom);
            if (x < right && y < ownerBottom) canvas.clipOutRect(x, y, right, ownerBottom);
        }
        canvas.translate(box.left + fitted.padding, box.top + topInset);
        if (fitted.original != null) {
            fitted.original.getPaint().setColor(Color.luminance(region.background) > 0.3f
                    ? 0xff595959 : 0xffc5c5c5);
            fitted.original.draw(canvas);
            canvas.translate(0, fitted.original.getHeight() + fitted.gap);
        }
        fitted.layout.getPaint().setColor(region.foreground);
        int column = Math.max(0, box.width() - 2 * fitted.padding - fitted.layout.getWidth());
        int offset = region.alignment == CENTER ? column / 2 : region.alignment == RIGHT ? column : 0;
        canvas.save();
        canvas.translate(offset, 0);
        fitted.layout.draw(canvas);
        canvas.restore();
        if (fitted.brief != null) {
            canvas.translate(0, fitted.layout.getHeight() + fitted.gap);
            fitted.brief.getPaint().setColor(region.foreground);
            fitted.brief.draw(canvas);
        }
        canvas.restoreToCount(layer);
    }

    private static int overflowBottom(Rect box, Rect neighbor, int limit) {
        return CoverGeometry.overflowBottom(box.left, box.right, box.bottom, neighbor.left, neighbor.right,
                neighbor.top, neighbor.bottom, limit);
    }

    private record LayoutKey(String text, String original, boolean compare, int width, int height, int alignment, int style,
                             int fontScale, String target, TextRegion.Lines lines) {}
    private record PresentedKey(int group, int node, String source, String translation, String target,
                                boolean compare, int fontScale) {}
    private record Fitted(StaticLayout layout, StaticLayout original, StaticLayout brief, int padding, int gap) {
        int height() {
            return layout.getHeight() + (original == null ? 0 : original.getHeight() + gap)
                    + (brief == null ? 0 : brief.getHeight() + gap);
        }
    }
    private record Patch(TextRegion region, Fitted fitted, Shader background) {}
}
