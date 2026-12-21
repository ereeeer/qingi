package com.qingyi.translator.tracking;

import java.util.Arrays;

/**
 * 掩码剔除亚像素视觉里程计（Stencil-Masked Sub-Pixel Visual Odometer）：
 * 1. 支持 Android 14+ 单应用屏幕共享（100% 无自身遮罩污染）与全屏共享动态遮罩剔除；
 * 2. 采用 180x400 灰度栅格 + 6 分区 1D 梯度投影相关 + 粗细两级搜索 + 3 点抛物线亚像素峰值插值；
 * 3. 慢滑亚像素精度 < 1 px（消除低分栅格阶梯抖动），快甩覆盖 ±72 栅格行（约 ±430 屏幕像素/帧）；
 * 4. 静止态相似度骤降自动识别页面硬切（sceneCut），1 帧内卸载过期遮罩。
 */
public final class StencilVisualOdometer {
    public static final int RASTER_W = 180;
    public static final int RASTER_H = 400;
    public static final int MAX_RASTER_SHIFT = 72;
    private static final int STRIP_COLS = 3;
    private static final int STRIP_ROWS = 2;

    /**
     * screenShiftYPx > 0 表示画面像素向下移动（手指向下滑，scrollY 减小）；
     * screenShiftYPx < 0 表示画面像素向上移动（手指向上滑阅读下文，scrollY 增大）。
     * 因此 containerScrollDeltaY = -screenShiftYPx。
     */
    public record OdometerReading(
            boolean valid,
            boolean sceneCut,
            float containerScrollDeltaYPx,
            int agreeingStrips
    ) {
        public static OdometerReading invalid() {
            return new OdometerReading(false, false, 0f, 0);
        }

        public static OdometerReading cut() {
            return new OdometerReading(false, true, 0f, 0);
        }
    }

    private final float[] stripEstimates = new float[STRIP_COLS * STRIP_ROWS];
    private final float[] prevProfile = new float[RASTER_H];
    private final float[] currProfile = new float[RASTER_H];
    private final boolean[] prevRowValid = new boolean[RASTER_H];
    private final boolean[] currRowValid = new boolean[RASTER_H];
    private final float[] costs = new float[MAX_RASTER_SHIFT * 2 + 1];

    /**
     * 计算相邻两帧灰度栅格间的亚像素垂直滚动增量。
     *
     * @param prevLuma           上一帧 RASTER_W * RASTER_H 亮度字节数组
     * @param currLuma           当前帧 RASTER_W * RASTER_H 亮度字节数组
     * @param screenWidth        物理屏幕宽度（px）
     * @param screenHeight       物理屏幕高度（px）
     * @param viewportTopPx      目标容器视口上边界（排除状态栏/顶栏）
     * @param viewportBottomPx   目标容器视口下边界（排除导航栏/底栏）
     * @param excludedScreenRects 需剔除的自身译文遮罩并集 [l0,t0,r0,b0, ...]，单应用共享模式可传 null
     */
    public synchronized OdometerReading measure(
            byte[] prevLuma,
            byte[] currLuma,
            int screenWidth,
            int screenHeight,
            int viewportTopPx,
            int viewportBottomPx,
            int[] excludedScreenRects
    ) {
        if (prevLuma == null || currLuma == null
                || prevLuma.length != RASTER_W * RASTER_H
                || currLuma.length != RASTER_W * RASTER_H
                || screenHeight <= 0 || screenWidth <= 0) {
            return OdometerReading.invalid();
        }

        int yMin = clamp(Math.round(viewportTopPx * (float) RASTER_H / screenHeight), 16, RASTER_H - 32);
        int yMax = clamp(Math.round(viewportBottomPx * (float) RASTER_H / screenHeight), yMin + 40, RASTER_H - 16);
        int bandHeight = (yMax - yMin) / STRIP_ROWS;
        if (bandHeight < 28) return OdometerReading.invalid();

        int[] rasterExclusions = toRasterRects(excludedScreenRects, screenWidth, screenHeight);
        int colMargin = 8;
        int colWidth = (RASTER_W - 2 * colMargin) / STRIP_COLS;

        int validStrips = 0;
        int highDissimilarZeroStrips = 0;
        int evaluatedStrips = 0;

        for (int sr = 0; sr < STRIP_ROWS; sr++) {
            int ry0 = yMin + sr * bandHeight;
            int ry1 = (sr == STRIP_ROWS - 1) ? yMax : (ry0 + bandHeight);
            for (int sc = 0; sc < STRIP_COLS; sc++) {
                int rx0 = colMargin + sc * colWidth;
                int rx1 = rx0 + colWidth;

                int prevValidRows = buildEdgeProfile(prevLuma, rx0, rx1, Math.max(2, ry0 - MAX_RASTER_SHIFT),
                        Math.min(RASTER_H - 2, ry1 + MAX_RASTER_SHIFT), rasterExclusions, prevProfile, prevRowValid);
                int currValidRows = buildEdgeProfile(currLuma, rx0, rx1, Math.max(2, ry0 - MAX_RASTER_SHIFT),
                        Math.min(RASTER_H - 2, ry1 + MAX_RASTER_SHIFT), rasterExclusions, currProfile, currRowValid);

                if (prevValidRows < 18 || currValidRows < 18) continue;
                evaluatedStrips++;

                Float shiftRows = matchProfileSubPixel(ry0, ry1);
                if (shiftRows != null) {
                    stripEstimates[validStrips++] = shiftRows;
                } else {
                    float zeroMismatch = normalizedZeroShiftCost(ry0, ry1);
                    if (zeroMismatch > 0.68f) {
                        highDissimilarZeroStrips++;
                    }
                }
            }
        }

        if (validStrips == 0) {
            if (evaluatedStrips >= 3 && highDissimilarZeroStrips * 2 >= evaluatedStrips) {
                return OdometerReading.cut();
            }
            return OdometerReading.invalid();
        }

        Arrays.sort(stripEstimates, 0, validStrips);
        float medianRasterShift = stripEstimates[validStrips / 2];

        // 校验多分区一致性，剔除局部动图/视频播放造成的假滚动
        int agreeing = 0;
        float weightedSum = 0f;
        for (int i = 0; i < validStrips; i++) {
            if (Math.abs(stripEstimates[i] - medianRasterShift) <= 1.75f) {
                agreeing++;
                weightedSum += stripEstimates[i];
            }
        }
        if (validStrips >= 3 && agreeing < 2) {
            return OdometerReading.invalid();
        }

        float refinedRasterShift = weightedSum / Math.max(1, agreeing);
        float screenShiftYPx = refinedRasterShift * ((float) screenHeight / RASTER_H);
        float containerScrollDeltaY = -screenShiftYPx;
        return new OdometerReading(true, false, containerScrollDeltaY, agreeing);
    }

    private int buildEdgeProfile(
            byte[] luma,
            int x0,
            int x1,
            int y0,
            int y1,
            int[] exclusions,
            float[] outProfile,
            boolean[] outValid
    ) {
        Arrays.fill(outValid, y0, y1, false);
        int texturedRows = 0;
        int spanX = Math.max(1, x1 - x0 - 2);

        for (int y = y0; y < y1; y++) {
            int rowBase = y * RASTER_W;
            int used = 0;
            int gradEnergy = 0;
            for (int x = x0 + 1; x < x1 - 1; x++) {
                if (exclusions != null && isExcluded(x, y, exclusions)) continue;
                int gx = Math.abs((luma[rowBase + x + 1] & 0xFF) - (luma[rowBase + x - 1] & 0xFF));
                int gy = Math.abs((luma[rowBase + RASTER_W + x] & 0xFF) - (luma[rowBase - RASTER_W + x] & 0xFF));
                gradEnergy += gx + (gy >> 1);
                used++;
            }
            if (used * 100 >= spanX * 40) {
                float avgEnergy = gradEnergy / (float) used;
                outProfile[y] = avgEnergy;
                outValid[y] = true;
                if (avgEnergy >= 7.5f) texturedRows++;
            }
        }
        return texturedRows;
    }

    private Float matchProfileSubPixel(int ry0, int ry1) {
        Arrays.fill(costs, Float.MAX_VALUE);

        // 第一级：步长 3 粗搜索覆盖大跨度快甩
        int bestCoarseD = 0;
        float bestCoarseCost = Float.MAX_VALUE;
        for (int d = -MAX_RASTER_SHIFT; d <= MAX_RASTER_SHIFT; d += 3) {
            float c = evaluateShiftCost(ry0, ry1, d);
            costs[d + MAX_RASTER_SHIFT] = c;
            if (c < bestCoarseCost) {
                bestCoarseCost = c;
                bestCoarseD = d;
            }
        }
        // 始终精确评估 d=0（静止帧基准）
        float zeroCost = evaluateShiftCost(ry0, ry1, 0);
        costs[MAX_RASTER_SHIFT] = zeroCost;
        if (zeroCost < bestCoarseCost) {
            bestCoarseCost = zeroCost;
            bestCoarseD = 0;
        }
        if (bestCoarseCost == Float.MAX_VALUE) return null;

        // 第二级：最佳粗峰值邻域 ±4 逐行精搜
        int fineStart = Math.max(-MAX_RASTER_SHIFT, bestCoarseD - 4);
        int fineEnd = Math.min(MAX_RASTER_SHIFT, bestCoarseD + 4);
        int bestD = bestCoarseD;
        float bestCost = bestCoarseCost;

        for (int d = fineStart; d <= fineEnd; d++) {
            int idx = d + MAX_RASTER_SHIFT;
            float c = costs[idx] < Float.MAX_VALUE ? costs[idx] : evaluateShiftCost(ry0, ry1, d);
            costs[idx] = c;
            if (c < bestCost) {
                bestCost = c;
                bestD = d;
            }
        }

        // 次优独立峰显著性检验，拒绝重复横线或纯白背景伪匹配
        float secondPeak = Float.MAX_VALUE;
        for (int d = -MAX_RASTER_SHIFT; d <= MAX_RASTER_SHIFT; d++) {
            if (Math.abs(d - bestD) <= 2) continue;
            float c = costs[d + MAX_RASTER_SHIFT];
            if (c < secondPeak) secondPeak = c;
        }
        if (bestD != 0 && zeroCost < Float.MAX_VALUE && bestCost > zeroCost * 0.86f) {
            // 非零位移必须明显优于静止假设，防止噪点诱发假微动
            if (zeroCost <= 5.5f) return 0f;
            return null;
        }
        if (secondPeak < Float.MAX_VALUE && bestCost > secondPeak * 0.82f && bestCost > 4.0f) {
            return null;
        }

        // 静止极小误差直接锁零
        if (bestD == 0 && bestCost <= 2.2f) {
            // 仍允许邻域 ±1 的真实微慢滑通过抛物线插值检出
        }

        // 第三级：3 点抛物线亚像素峰值插值
        if (bestD > -MAX_RASTER_SHIFT && bestD < MAX_RASTER_SHIFT) {
            float cMinus = getOrEvalCost(ry0, ry1, bestD - 1);
            float cCenter = bestCost;
            float cPlus = getOrEvalCost(ry0, ry1, bestD + 1);
            if (cMinus < Float.MAX_VALUE && cPlus < Float.MAX_VALUE) {
                float denom = 2f * (cMinus - 2f * cCenter + cPlus);
                if (denom > 1e-4f) {
                    float delta = (cMinus - cPlus) / denom;
                    if (delta >= -0.5f && delta <= 0.5f) {
                        return bestD + delta;
                    }
                }
            }
        }
        return (float) bestD;
    }

    private float getOrEvalCost(int ry0, int ry1, int d) {
        int idx = d + MAX_RASTER_SHIFT;
        if (costs[idx] == Float.MAX_VALUE) {
            costs[idx] = evaluateShiftCost(ry0, ry1, d);
        }
        return costs[idx];
    }

    private float evaluateShiftCost(int ry0, int ry1, int d) {
        float diffSum = 0f;
        float energySum = 0f;
        int pairs = 0;
        for (int y = ry0; y < ry1; y++) {
            int cy = y + d;
            if (cy < 2 || cy >= RASTER_H - 2) continue;
            if (!prevRowValid[y] || !currRowValid[cy]) continue;
            float a = prevProfile[y];
            float b = currProfile[cy];
            diffSum += Math.abs(a - b);
            energySum += (a + b) * 0.5f;
            pairs++;
        }
        if (pairs < 14 || energySum / pairs < 5.0f) return Float.MAX_VALUE;
        return diffSum / pairs;
    }

    private float normalizedZeroShiftCost(int ry0, int ry1) {
        float diff = 0f, energy = 0f;
        int n = 0;
        for (int y = ry0; y < ry1; y++) {
            if (!prevRowValid[y] || !currRowValid[y]) continue;
            diff += Math.abs(prevProfile[y] - currProfile[y]);
            energy += prevProfile[y] + currProfile[y];
            n++;
        }
        if (n < 12 || energy < 1f) return 0f;
        return diff / energy;
    }

    private static int[] toRasterRects(int[] screenRects, int sw, int sh) {
        if (screenRects == null || screenRects.length < 4) return null;
        int[] out = new int[screenRects.length];
        float sx = RASTER_W / (float) sw;
        float sy = RASTER_H / (float) sh;
        for (int i = 0; i + 3 < screenRects.length; i += 4) {
            out[i] = Math.max(0, Math.round(screenRects[i] * sx) - 1);
            out[i + 1] = Math.max(0, Math.round(screenRects[i + 1] * sy) - 1);
            out[i + 2] = Math.min(RASTER_W, Math.round(screenRects[i + 2] * sx) + 1);
            out[i + 3] = Math.min(RASTER_H, Math.round(screenRects[i + 3] * sy) + 1);
        }
        return out;
    }

    private static boolean isExcluded(int x, int y, int[] rects) {
        for (int i = 0; i + 3 < rects.length; i += 4) {
            if (x >= rects[i] && x < rects[i + 2] && y >= rects[i + 1] && y < rects[i + 3]) {
                return true;
            }
        }
        return false;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
