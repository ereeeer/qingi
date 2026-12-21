package com.suix.reader;

/**
 * Gemini reply 1 item 4：平滑滚动时对高频 B/Q 采样，状态突变时记全量。
 */
final class DiagSampling {
    static final int SMOOTH_SAMPLE_EVERY = 8; // 连续平滑帧每 8 帧记一次
    static final int SCROLL_ERROR_THRESHOLD_PX = 40; // 约等于日志 Y p90

    private int smoothStreak;
    private int frameCounter;

    void reset() {
        smoothStreak = 0;
        frameCounter = 0;
    }

    /**
     * @param deltaYStable 本帧 deltaY 稳定变化且 A 状态无变化
     * @param failedToApply 本帧失败数
     * @param relocated 是否发生重定位
     * @param slowDraw 是否慢绘制
     * @param scrollErrorPx 坐标误差（绝对值）
     */
    boolean shouldEmitDetail(boolean deltaYStable, int failedToApply, boolean relocated,
                             boolean slowDraw, int scrollErrorPx) {
        frameCounter++;
        boolean stateChange = failedToApply > 0 || relocated || slowDraw
                || scrollErrorPx >= SCROLL_ERROR_THRESHOLD_PX;
        if (stateChange) {
            smoothStreak = 0;
            return true;
        }
        if (deltaYStable) {
            smoothStreak++;
            return smoothStreak % SMOOTH_SAMPLE_EVERY == 0;
        }
        smoothStreak = 0;
        return true;
    }
}
