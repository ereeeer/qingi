package com.qingyi.translator.capture;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.SystemClock;
import com.qingyi.translator.model.VisualStyle;
import java.util.Arrays;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 仅驻留易失内存的目标窗口无遮挡像素采样器：
 * 在 Android 14+ 优先使用 takeScreenshotOfWindow 获取不含无障碍悬浮层遮罩的纯净原应用画面，
 * 用于提取原位卡片背景色/渐变、原文字色，以及停稳后的局部 OCR 补盲。用完立即回收，零落盘、零上传。
 */
public final class WindowPixelSampler {
    private static final long MIN_CAPTURE_INTERVAL_MS = 420L;

    public record WindowFrame(int windowId, Bitmap softwareBitmap, long capturedAtNanos) {}

    private final AtomicBoolean inFlight = new AtomicBoolean(false);
    private volatile long lastCaptureUptimeMs = 0L;

    public boolean requestUnoccludedWindowFrame(
            AccessibilityService service,
            int windowId,
            Executor worker,
            Consumer<WindowFrame> onFrame
    ) {
        if (service == null || windowId < 0 || Build.VERSION.SDK_INT < 34) return false;
        long nowMs = SystemClock.uptimeMillis();
        if (nowMs - lastCaptureUptimeMs < MIN_CAPTURE_INTERVAL_MS) return false;
        if (!inFlight.compareAndSet(false, true)) return false;
        lastCaptureUptimeMs = nowMs;

        try {
            service.takeScreenshotOfWindow(windowId, worker, new AccessibilityService.TakeScreenshotCallback() {
                @Override
                public void onSuccess(AccessibilityService.ScreenshotResult screenshot) {
                    Bitmap soft = null;
                    try (HardwareBuffer hb = screenshot.getHardwareBuffer()) {
                        if (hb != null) {
                            Bitmap hw = Bitmap.wrapHardwareBuffer(hb, screenshot.getColorSpace());
                            if (hw != null) {
                                soft = hw.copy(Bitmap.Config.ARGB_8888, false);
                                hw.recycle();
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        inFlight.set(false);
                    }
                    if (soft != null) {
                        long stamp = SystemClock.elapsedRealtimeNanos();
                        onFrame.accept(new WindowFrame(windowId, soft, stamp));
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    inFlight.set(false);
                }
            });
            return true;
        } catch (Throwable t) {
            inFlight.set(false);
            return false;
        }
    }

    /**
     * 从无遮罩位图中采样文本块周边的真实背景色（支持上下线性渐变检测）与高对比原文字色。
     */
    public static VisualStyle sampleStyle(
            Bitmap bitmap,
            Rect screenRect,
            Rect windowBounds,
            boolean darkHint,
            float estimatedTextSizePx,
            float density
    ) {
        if (bitmap == null || bitmap.isRecycled() || screenRect == null || screenRect.isEmpty()) {
            return darkHint
                    ? VisualStyle.fallbackDark(estimatedTextSizePx, density)
                    : VisualStyle.fallbackLight(estimatedTextSizePx, density);
        }

        int bw = bitmap.getWidth();
        int bh = bitmap.getHeight();
        int winW = Math.max(1, windowBounds.width());
        int winH = Math.max(1, windowBounds.height());
        float sx = bw / (float) winW;
        float sy = bh / (float) winH;

        int l = clamp(Math.round((screenRect.left - windowBounds.left) * sx), 1, bw - 2);
        int t = clamp(Math.round((screenRect.top - windowBounds.top) * sy), 1, bh - 2);
        int r = clamp(Math.round((screenRect.right - windowBounds.left) * sx), l + 1, bw - 1);
        int b = clamp(Math.round((screenRect.bottom - windowBounds.top) * sy), t + 1, bh - 1);

        int[] topSamplesR = new int[24], topSamplesG = new int[24], topSamplesB = new int[24];
        int[] botSamplesR = new int[24], botSamplesG = new int[24], botSamplesB = new int[24];
        int topN = 0, botN = 0;

        int stepX = Math.max(1, (r - l) / 10);
        int topY = Math.max(0, t - 2);
        int botY = Math.min(bh - 1, b + 2);
        for (int x = l; x <= r && topN < 24; x += stepX) {
            int cTop = bitmap.getPixel(x, topY);
            topSamplesR[topN] = Color.red(cTop);
            topSamplesG[topN] = Color.green(cTop);
            topSamplesB[topN] = Color.blue(cTop);
            topN++;

            int cBot = bitmap.getPixel(x, botY);
            botSamplesR[botN] = Color.red(cBot);
            botSamplesG[botN] = Color.green(cBot);
            botSamplesB[botN] = Color.blue(cBot);
            botN++;
        }

        if (topN == 0) {
            return darkHint
                    ? VisualStyle.fallbackDark(estimatedTextSizePx, density)
                    : VisualStyle.fallbackLight(estimatedTextSizePx, density);
        }

        int bgTop = Color.rgb(median(topSamplesR, topN), median(topSamplesG, topN), median(topSamplesB, topN));
        int bgBot = Color.rgb(median(botSamplesR, botN), median(botSamplesG, botN), median(botSamplesB, botN));
        boolean hasGrad = colorDistance(bgTop, bgBot) >= 22 && colorDistance(bgTop, bgBot) <= 140;
        int bgLuminance = luminance(bgTop);

        // 在矩形内部采样与背景对比度最高的像素作为真实字色（保留灰字、蓝链、深浅色主题）
        int bestInk = bgLuminance < 128 ? 0xFFF2F4F8 : 0xFF181B22;
        int bestContrast = 0;
        int inStepX = Math.max(1, (r - l) / 14);
        int inStepY = Math.max(1, (b - t) / 8);
        int[] inkR = new int[48], inkG = new int[48], inkB = new int[48];
        int inkN = 0;

        for (int y = t + 1; y < b && inkN < 48; y += inStepY) {
            for (int x = l + 1; x < r && inkN < 48; x += inStepX) {
                int px = bitmap.getPixel(x, y);
                int dist = colorDistance(px, bgTop);
                if (dist >= 75) {
                    inkR[inkN] = Color.red(px);
                    inkG[inkN] = Color.green(px);
                    inkB[inkN] = Color.blue(px);
                    inkN++;
                    if (dist > bestContrast) {
                        bestContrast = dist;
                        bestInk = px;
                    }
                }
            }
        }

        int chosenInk = inkN >= 3
                ? Color.rgb(median(inkR, inkN), median(inkG, inkN), median(inkB, inkN))
                : bestInk;
        if (colorDistance(chosenInk, bgTop) < 85) {
            chosenInk = bgLuminance < 128 ? 0xFFF2F4F8 : 0xFF181B22;
        }

        return new VisualStyle(bgTop, hasGrad ? bgBot : bgTop, hasGrad, chosenInk,
                estimatedTextSizePx, 4f * density, true);
    }

    private static int median(int[] values, int count) {
        int[] copy = Arrays.copyOf(values, count);
        Arrays.sort(copy);
        return copy[count / 2];
    }

    private static int luminance(int color) {
        return (Color.red(color) * 299 + Color.green(color) * 587 + Color.blue(color) * 114) / 1000;
    }

    private static int colorDistance(int a, int b) {
        return Math.abs(Color.red(a) - Color.red(b))
                + Math.abs(Color.green(a) - Color.green(b))
                + Math.abs(Color.blue(a) - Color.blue(b));
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
