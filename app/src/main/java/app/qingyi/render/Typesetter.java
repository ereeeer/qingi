package app.qingyi.render;

import android.graphics.*;
import android.graphics.text.LineBreaker;
import android.hardware.HardwareBuffer;
import android.hardware.SyncFence;
import android.text.*;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import app.qingyi.tracking.Box;

/** One immutable buffer contains both cover and glyphs. No partial layouts. */
public final class Typesetter {
    public record Patch(Box box, HardwareBuffer buffer) implements AutoCloseable {
        @Override public void close() { buffer.close(); }
    }

    public static Patch compose(String text, Style style, float density) {
        if (text == null || text.isBlank()) return null;
        Box box = style.ink();
        int width = box.width(), height = box.height();
        int min = Math.max(10,Math.round(density * 9));
        int hi = Math.min(Math.round(style.textPx()*1.15f), height);
        StaticLayout best = null;
        while (min <= hi) {
            int size = (min + hi) / 2;
            TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
            paint.setTextSize(size);
            paint.setColor(style.color());
            StaticLayout layout = StaticLayout.Builder.obtain(text,0,text.length(),paint,width)
                    .setIncludePad(false).setUseLineSpacingFromFallbacks(true)
                    .setAlignment(style.centered() ? Layout.Alignment.ALIGN_CENTER : Layout.Alignment.ALIGN_NORMAL)
                    .setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE)
                    .build();
            boolean fits = layout.getHeight() <= height &&
                    layout.getLineEnd(layout.getLineCount()-1) == text.length();
            for (int i = 0; fits && i < layout.getLineCount(); i++)
                fits = layout.getLineWidth(i) <= width && layout.getEllipsisCount(i) == 0;
            if (fits) { best = layout; min = size + 1; }
            else hi = size - 1;
        }
        if (best == null) return null;
        // Bitmap.Config.HARDWARE does not guarantee COMPOSER_OVERLAY usage.
        // Allocate for both hardware composition and GPU composition explicitly.
        long usage = HardwareBuffer.USAGE_COMPOSER_OVERLAY | HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE
                | HardwareBuffer.USAGE_GPU_COLOR_OUTPUT;
        if (!HardwareBuffer.isSupported(width,height,HardwareBuffer.RGBA_8888,1,usage)) return null;
        HardwareBuffer buffer = HardwareBuffer.create(width,height,HardwareBuffer.RGBA_8888,1,usage);
        boolean delivered = false;
        try (HardwareBufferRenderer renderer = new HardwareBufferRenderer(buffer)) {
            RenderNode node = new RenderNode("paragraph");
            node.setPosition(0,0,width,height);
            Canvas canvas = node.beginRecording();
            try {
                canvas.drawColor(style.paper());
                canvas.translate(0,(height-best.getHeight())/2f);
                best.draw(canvas);
            } finally { node.endRecording(); }
            renderer.setContentRoot(node);
            CompletableFuture<HardwareBufferRenderer.RenderResult> completed = new CompletableFuture<>();
            renderer.obtainRenderRequest().draw(Runnable::run, result -> {
                if (!completed.complete(result)) result.getFence().close();
            });
            HardwareBufferRenderer.RenderResult result;
            try {
                result = completed.get(3,TimeUnit.SECONDS);
            } catch (TimeoutException | ExecutionException | InterruptedException interrupted) {
                if (interrupted instanceof InterruptedException) Thread.currentThread().interrupt();
                if (!completed.cancel(false)) completed.thenAccept(r -> r.getFence().close());
                return null;
            }
            try (SyncFence fence = result.getFence()) {
                if (result.getStatus() != HardwareBufferRenderer.RenderResult.SUCCESS
                        || (fence.isValid() && !fence.await(Duration.ofSeconds(2)))) return null;
            }
            delivered = true;
            return new Patch(box,buffer);
        } finally { if (!delivered) buffer.close(); }
    }
    private Typesetter() {}
}
