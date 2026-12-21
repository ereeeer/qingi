package app.qingyi;

import android.accessibilityservice.AccessibilityService;
import android.os.*;
import app.qingyi.capture.*;
import app.qingyi.render.*;
import app.qingyi.tracking.*;
import app.qingyi.translation.*;
import java.util.*;
import java.util.concurrent.*;
import static app.qingyi.tracking.Scene.*;

/** Sole presentation authority, confined to the main looper. Workers deliver data, never coordinates. */
final class ReadingSession implements AutoCloseable {
    private static final class Block {
        final int width, height;
        Style style;
        boolean composing, rejected;
        long nextSample;
        Typesetter.Patch patch;
        Block(Box box) { width = box.width(); height = box.height(); }
        boolean fits(Box box) { return width == box.width() && height == box.height(); }
        void release() { if (patch != null) patch.close(); patch = null; }
    }
    final String target;
    private final OverlayService service;
    private final Tracker tracker = new Tracker();
    private final Translations translations;
    private final WindowLayers layers;
    private final ObservationLoop loop;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService paint = Executors.newSingleThreadExecutor();
    private final float density;
    private final Map<Key,Block> blocks = new HashMap<>();
    private Map<Anchor,Style> samples = Map.of();
    private Scene scene;
    private boolean closed, sampling;
    private int generation;
    private long nextShot;
    private int responses, successes, unfit;
    private String state = "等待目标应用";

    ReadingSession(OverlayService service, String target, Engine engine) {
        this.service = service;
        this.target = target;
        density = service.getResources().getDisplayMetrics().density;
        layers = new WindowLayers(service);
        translations = new Translations(engine,this::completed);
        loop = new ObservationLoop(new WindowReader(service,target),this::observed);
    }

    String status() {
        return state + "  ·  翻译成功 " + successes + "/" + responses + "  ·  排版未通过 " + unfit;
    }

    void refresh(boolean scrolling) { if (!closed) loop.request(scrolling); }

    private void completed(boolean success) {
        responses++;
        if (success) successes++;
        if (scene != null) refresh(false);
    }

    private void observed(Scene updated) {
        if (updated == null) { pause("已离开阅读窗口或触发隐私保护"); return; }
        if (scene != null && (scene.window() != updated.window() || scene.width() != updated.width()
                || scene.height() != updated.height())) reset();
        scene = updated;
        List<Anchor> anchors = tracker.measure(updated);
        Map<Key,Typesetter.Patch> ready = new HashMap<>();
        List<Anchor> needColor = new ArrayList<>();
        Set<String> demand = new LinkedHashSet<>();
        Set<Key> found = new HashSet<>();
        long now = SystemClock.uptimeMillis();
        for (Anchor a : anchors) {
            Key key = a.key();
            found.add(key);
            Block block = blocks.get(key);
            if (block == null || !block.fits(a.whole())) {
                if (block != null) block.release();
                block = new Block(a.whole());
                blocks.put(key,block);
            }
            if (block.style == null) block.style = samples.get(a);
            if (block.style == null) {
                if (a.whole().equals(a.visible()) && now >= block.nextSample) needColor.add(a);
                continue;
            }
            if (block.patch != null) { ready.put(key,block.patch); continue; }
            if (block.composing || block.rejected || layers.contains(key)) continue;
            String translated = translations.get(key.text());
            if (translated == null) demand.add(key.text());
            else compose(key,block,translated);
        }
        samples = Map.of();
        blocks.entrySet().removeIf(e -> {
            if (found.contains(e.getKey())) return false;
            e.getValue().release();
            return true;
        });
        try {
            layers.commit(updated.window(),anchors,ready);
        } catch (RuntimeException unavailable) {
            pause("此窗口无法附加文字图层");
            return;
        } finally {
            for (Key key : ready.keySet()) {
                Block block = blocks.get(key);
                if (block != null) block.release();
            }
        }
        state = anchors.isEmpty() ? "未找到可定位的英文正文" : "正在阅读";
        translations.request(demand,now);
        if (!sampling && !needColor.isEmpty() && now >= nextShot) sample(updated,needColor,now);
    }

    private void compose(Key key, Block block, String text) {
        block.composing = true;
        int ticket = generation;
        paint.execute(() -> {
            Typesetter.Patch made;
            try { made = Typesetter.compose(text,block.style,density); }
            catch (RuntimeException failed) { made = null; }
            Typesetter.Patch result = made;
            main.post(() -> {
                if (ticket != generation || blocks.get(key) != block) {
                    if (result != null) result.close();
                    return;
                }
                block.composing = false;
                block.patch = result;
                if (result == null) { block.rejected = true; unfit++; }
                else refresh(false); // new bounds are mandatory even when the result was instant
            });
        });
    }

    private void sample(Scene snapshot, List<Anchor> due, long now) {
        int ticket = generation;
        sampling = true;
        nextShot = now+450;
        try {
            service.takeScreenshotOfWindow(snapshot.window(),main::post,
                    new AccessibilityService.TakeScreenshotCallback() {
                @Override public void onSuccess(AccessibilityService.ScreenshotResult shot) {
                    if (ticket != generation) { shot.getHardwareBuffer().close(); return; }
                    paint.execute(() -> {
                        Map<Anchor,Style> measured;
                        try { measured = Swatches.read(shot,snapshot.width(),snapshot.height(),due); }
                        catch (RuntimeException invalid) { measured = Map.of(); }
                        Map<Anchor,Style> result = measured;
                        main.post(() -> {
                            if (ticket != generation) return;
                            sampling = false;
                            samples = result;
                            for (Anchor a : due) {
                                Block b = blocks.get(a.key());
                                if (b != null && !result.containsKey(a))
                                    b.nextSample = SystemClock.uptimeMillis()+5000;
                            }
                            refresh(false);
                        });
                    });
                }
                @Override public void onFailure(int error) {
                    if (ticket != generation) return;
                    sampling = false;
                    if (error != AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT)
                        pause("窗口禁止取色或取色不可用");
                }
            });
        } catch (RuntimeException denied) { pause("未获得窗口取色权限"); }
    }

    void pause(String reason) {
        loop.pause();
        if (scene != null) reset();
        state = reason;
    }
    private void reset() {
        generation++;
        scene = null;
        translations.clear();
        tracker.reset();
        blocks.values().forEach(Block::release);
        blocks.clear();
        samples = Map.of();
        sampling = false;
        nextShot = 0;
        layers.close();
    }
    @Override public void close() {
        closed = true;
        pause("已停止");
        loop.close();
        translations.close();
        paint.shutdown(); // let outstanding hardware buffer owners release them
    }
}
