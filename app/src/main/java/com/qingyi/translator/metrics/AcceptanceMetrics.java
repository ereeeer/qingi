package com.qingyi.translator.metrics;

import java.util.Arrays;
import java.util.Locale;

/**
 * 每次迭代强制核验的四项核心指标采集器（内存有界环形统计，零磁盘轮询开销）：
 * 1. 跟滚偏移（p50 / p90 / p99 px、单向回弹次数、停稳残余误差 px）
 * 2. 译文完整率（静止视口内完整绘出全部字形的块数 / 应译外文总块数）
 * 3. 遮挡裁切率（发生段内切字、遮罩互相重叠或越界碰撞的块数 / 总绘制块数）
 * 4. 翻译成功率（成功返回译文请求数 / 有效派发总请求数）
 */
public final class AcceptanceMetrics {
    public static final AcceptanceMetrics INSTANCE = new AcceptanceMetrics();
    private static final int OFFSET_RING_SIZE = 256;

    private final float[] offsetSamplesPx = new float[OFFSET_RING_SIZE];
    private int offsetHead = 0;
    private int offsetCount = 0;
    private long reboundEvents = 0;
    private float latestSettleErrorPx = 0f;

    private long settledCompletenessChecks = 0;
    private long totalEligibleVisibleBlocks = 0;
    private long totalCompleteMountedBlocks = 0;

    private long totalRenderedBlockFrames = 0;
    private long totalCutOrCollidedBlockFrames = 0;

    private long translationDispatched = 0;
    private long translationSucceeded = 0;
    private long translationFailedOrTimedOut = 0;
    private long cacheHits = 0;

    public synchronized void reset() {
        offsetHead = 0;
        offsetCount = 0;
        reboundEvents = 0;
        latestSettleErrorPx = 0f;
        settledCompletenessChecks = 0;
        totalEligibleVisibleBlocks = 0;
        totalCompleteMountedBlocks = 0;
        totalRenderedBlockFrames = 0;
        totalCutOrCollidedBlockFrames = 0;
        translationDispatched = 0;
        translationSucceeded = 0;
        translationFailedOrTimedOut = 0;
        cacheHits = 0;
    }

    public synchronized void recordScrollOffsetSample(float absOffsetPx, boolean settled) {
        if (absOffsetPx < 0f || Float.isNaN(absOffsetPx)) return;
        offsetSamplesPx[offsetHead] = absOffsetPx;
        offsetHead = (offsetHead + 1) % OFFSET_RING_SIZE;
        if (offsetCount < OFFSET_RING_SIZE) offsetCount++;
        if (settled) {
            latestSettleErrorPx = absOffsetPx;
        }
    }

    public synchronized void recordReboundViolation() {
        reboundEvents++;
    }

    public synchronized void recordSettledCompleteness(int eligibleBlocks, int completeMountedBlocks) {
        if (eligibleBlocks <= 0) return;
        settledCompletenessChecks++;
        totalEligibleVisibleBlocks += eligibleBlocks;
        totalCompleteMountedBlocks += Math.min(eligibleBlocks, Math.max(0, completeMountedBlocks));
    }

    public synchronized void recordFrameRenderQuality(int renderedBlocks, int cutOrCollidedBlocks) {
        if (renderedBlocks <= 0) return;
        totalRenderedBlockFrames += renderedBlocks;
        totalCutOrCollidedBlockFrames += Math.max(0, cutOrCollidedBlocks);
    }

    public synchronized void recordCacheHit() {
        cacheHits++;
    }

    public synchronized void recordTranslationDispatched() {
        translationDispatched++;
    }

    public synchronized void recordTranslationResult(boolean success) {
        if (success) translationSucceeded++;
        else translationFailedOrTimedOut++;
    }

    public synchronized float percentileOffsetPx(int percentile) {
        if (offsetCount == 0) return 0f;
        float[] copy = Arrays.copyOf(offsetSamplesPx, offsetCount);
        Arrays.sort(copy);
        int idx = Math.min(offsetCount - 1, Math.max(0, Math.round((percentile / 100f) * (offsetCount - 1))));
        return copy[idx];
    }

    public synchronized long reboundCount() {
        return reboundEvents;
    }

    public synchronized float latestSettleErrorPx() {
        return latestSettleErrorPx;
    }

    public synchronized float completenessRatePercent() {
        if (totalEligibleVisibleBlocks == 0) return 100f;
        return (totalCompleteMountedBlocks * 100f) / totalEligibleVisibleBlocks;
    }

    public synchronized float occlusionCutRatePercent() {
        if (totalRenderedBlockFrames == 0) return 0f;
        return (totalCutOrCollidedBlockFrames * 100f) / totalRenderedBlockFrames;
    }

    public synchronized float translationSuccessRatePercent() {
        long total = translationSucceeded + translationFailedOrTimedOut;
        if (total == 0) return cacheHits > 0 ? 100f : 100f;
        return (translationSucceeded * 100f) / total;
    }

    public synchronized String formatCompactSummary() {
        return String.format(Locale.US,
                "1. 跟滚偏移：p50=%.1fpx | p90=%.1fpx | p99=%.1fpx | 停稳=%.1fpx | 回弹=%d次\n"
                        + "2. 译文完整率：%.1f%%（已核验 %d 帧，完整 %d / 应译 %d）\n"
                        + "3. 遮挡裁切率：%.2f%%（异常裁切或碰撞 %d / 绘制 %d 块次）\n"
                        + "4. 翻译成功率：%.1f%%（成功 %d / 完成 %d，在途 %d，缓存命中 %d）",
                percentileOffsetPx(50), percentileOffsetPx(90), percentileOffsetPx(99),
                latestSettleErrorPx, reboundEvents,
                completenessRatePercent(), settledCompletenessChecks,
                totalCompleteMountedBlocks, totalEligibleVisibleBlocks,
                occlusionCutRatePercent(), totalCutOrCollidedBlockFrames, totalRenderedBlockFrames,
                translationSuccessRatePercent(), translationSucceeded,
                (translationSucceeded + translationFailedOrTimedOut),
                Math.max(0L, translationDispatched - translationSucceeded - translationFailedOrTimedOut),
                cacheHits);
    }

    public synchronized String exportDiagnosticReport(String versionName, int versionCode, boolean screenShareActive) {
        return "=== 轻译 (Qingyi) 真机四项指标验收报告 ===\n"
                + "版本: " + versionName + " (versionCode=" + versionCode + ")\n"
                + "包名: com.qingyi.translator\n"
                + "视觉无遮挡跟滚通道: " + (screenShareActive ? "已启用 (MediaProjection)" : "未启用 (纯无障碍双哨兵模式)") + "\n"
                + "前向激进预测: 已物理禁用 (Lead = 0 px)\n\n"
                + formatCompactSummary() + "\n";
    }
}
