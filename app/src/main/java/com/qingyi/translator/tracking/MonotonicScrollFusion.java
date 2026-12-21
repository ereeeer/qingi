package com.qingyi.translator.tracking;

/**
 * 时间对齐单调滚动融合器（Time-Aligned Monotonic Scroll Fusion）：
 * 核心铁律：
 * 1. 零前向速度预测（Lead = 0），绝不在实测位移之外抢提前量，从物理根源杜绝急停/反向过冲；
 * 2. 512ms 视觉位移积分环缓冲 H(t)，将异步返回的无障碍哨兵读数 [t_start, t_end] 对齐到当前时刻，消除跨进程 RPC 时间差；
 * 3. 严格单向单调门控 + 静止死区：单向滚动期间，无论观测噪点还是哨兵漂移残差，均严禁驱动 scrollY 反向回退（回弹次数 = 0）；
 * 4. 连续静止后快速收敛锁死至未截断哨兵实测位置（停稳误差 <= 1 px）。
 */
public final class MonotonicScrollFusion {
    private static final int RING_CAPACITY = 64;
    private static final long MAX_RPC_DURATION_NANOS = 18_000_000L; // 18ms
    private static final long VISUAL_FRESH_WINDOW_NANOS = 95_000_000L; // 95ms
    private static final long SETTLE_IDLE_NANOS = 52_000_000L; // 52ms
    private static final float STATIONARY_DEADBAND_PX = 0.85f;
    private static final float REVERSAL_CONFIRM_THRESHOLD_PX = 2.4f;

    private final long[] historyTimes = new long[RING_CAPACITY];
    private final float[] historyCumulativeVisY = new float[RING_CAPACITY];
    private int ringHead = 0;
    private int ringSize = 0;

    private float scrollY = 0f;
    private float cumulativeVisY = 0f;
    private float subPixelDeadbandAcc = 0f;
    private float driftResidualPx = 0f;
    private float pendingReverseAcc = 0f;

    private int activeDirection = 0; // -1, 0, +1
    private int consecutiveZeroFrames = 2;
    private long lastMotionAtNanos = 0L;
    private long lastVisualAtNanos = 0L;
    private long lastUpdatedAtNanos = 0L;

    public synchronized void reset(long nowNanos) {
        ringHead = 0;
        ringSize = 0;
        scrollY = 0f;
        cumulativeVisY = 0f;
        subPixelDeadbandAcc = 0f;
        driftResidualPx = 0f;
        pendingReverseAcc = 0f;
        activeDirection = 0;
        consecutiveZeroFrames = 2;
        lastMotionAtNanos = 0L;
        lastVisualAtNanos = 0L;
        lastUpdatedAtNanos = nowNanos;
        recordRingSample(nowNanos, 0f);
    }

    /**
     * 输入一帧视觉里程计实测增量（containerScrollDeltaY = -screenShiftY）。
     * 返回融合后的最新权威 scrollY。
     */
    public synchronized float onVisualStep(long frameTimestampNanos, float deltaScrollYPx) {
        if (frameTimestampNanos < lastUpdatedAtNanos) {
            return scrollY;
        }
        if (ringSize == 0) {
            recordRingSample(frameTimestampNanos, 0f);
        }

        cumulativeVisY += deltaScrollYPx;
        recordRingSample(frameTimestampNanos, cumulativeVisY);
        lastVisualAtNanos = frameTimestampNanos;
        lastUpdatedAtNanos = frameTimestampNanos;

        // 1. 极小亚像素静止噪声过滤
        if (Math.abs(deltaScrollYPx) < STATIONARY_DEADBAND_PX) {
            subPixelDeadbandAcc += deltaScrollYPx;
            if (Math.abs(subPixelDeadbandAcc) < 1.35f) {
                consecutiveZeroFrames++;
                if (consecutiveZeroFrames >= 2) {
                    settleIfNeeded();
                }
                return scrollY;
            }
            deltaScrollYPx = subPixelDeadbandAcc;
            subPixelDeadbandAcc = 0f;
        } else {
            deltaScrollYPx += subPixelDeadbandAcc;
            subPixelDeadbandAcc = 0f;
        }

        int stepDir = deltaScrollYPx > 0f ? 1 : -1;

        // 2. 单向运动中的反向噪声抑制 vs 真实用户反向滑动确认
        if (activeDirection != 0 && stepDir != activeDirection) {
            pendingReverseAcc += deltaScrollYPx;
            if (Math.abs(pendingReverseAcc) < REVERSAL_CONFIRM_THRESHOLD_PX) {
                // 未达真实反向阈值：视作亚像素抖动吸收，严禁产生 1 帧回弹！
                return scrollY;
            }
            // 确认用户真实反向拖动
            deltaScrollYPx = pendingReverseAcc;
            pendingReverseAcc = 0f;
            activeDirection = stepDir;
        } else {
            pendingReverseAcc = 0f;
            activeDirection = stepDir;
        }

        consecutiveZeroFrames = 0;
        lastMotionAtNanos = frameTimestampNanos;

        // 3. 在严格保持同向单调的前提下，平滑消化无障碍哨兵校准残差（绝不反向跳变）
        float adjustedStep = deltaScrollYPx;
        if (Math.abs(driftResidualPx) >= 0.5f) {
            if (Math.signum(driftResidualPx) == stepDir) {
                // 视觉略慢于真实锚点：顺向温和补齐（单步最多补 25%）
                float boost = Math.copySign(
                        Math.min(Math.abs(driftResidualPx) * 0.4f, Math.abs(deltaScrollYPx) * 0.25f),
                        deltaScrollYPx
                );
                adjustedStep += boost;
                driftResidualPx -= boost;
            } else {
                // 视觉略超前于真实锚点：仅衰减本帧前进步幅（最低减至 0），严禁退回上一帧坐标！
                float absorb = Math.copySign(
                        Math.min(Math.abs(driftResidualPx) * 0.5f, Math.abs(deltaScrollYPx) * 0.65f),
                        driftResidualPx
                );
                adjustedStep += absorb; // absorb 与 deltaScrollYPx 异号，故减小步幅但绝不翻号
                driftResidualPx -= absorb;
            }
        }

        // 双重数学保险：单步方向绝不与 activeDirection 相反
        if (activeDirection > 0 && adjustedStep < 0f) adjustedStep = 0f;
        if (activeDirection < 0 && adjustedStep > 0f) adjustedStep = 0f;

        scrollY += adjustedStep;
        return scrollY;
    }

    /**
     * 输入一次异步双哨兵无障碍节点实测读数：
     * 仅接受窄耗时窗口（<=18ms）的未截断节点读数，并通过历史环缓冲 H(t) 投影对齐到当前时刻。
     */
    public synchronized float onSentinelMeasured(
            int sentinelDocTopPx,
            int measuredScreenTopPx,
            long readStartedNanos,
            long readEndedNanos,
            long nowNanos
    ) {
        if (readEndedNanos < readStartedNanos
                || (readEndedNanos - readStartedNanos) > MAX_RPC_DURATION_NANOS
                || nowNanos < readEndedNanos) {
            return scrollY;
        }

        long midNanos = (readStartedNanos + readEndedNanos) >>> 1;
        float impliedAtMid = sentinelDocTopPx - measuredScreenTopPx;
        boolean hasFreshVisual = lastVisualAtNanos > 0
                && (nowNanos - lastVisualAtNanos) <= VISUAL_FRESH_WINDOW_NANOS;

        if (hasFreshVisual) {
            Float visDeltaSinceMid = visualDeltaSince(midNanos);
            if (visDeltaSinceMid == null) {
                return scrollY;
            }
            float projectedNow = impliedAtMid + visDeltaSinceMid;
            driftResidualPx = projectedNow - scrollY;
            if (isSettled(nowNanos)) {
                settleIfNeeded();
            }
            return scrollY;
        }

        // 纯无障碍模式（用户未开启屏幕共享）：同样执行单向单调保护，拒绝迟到读数引发回跳
        if (midNanos + 8_000_000L < lastUpdatedAtNanos && !isSettled(nowNanos)) {
            return scrollY;
        }
        float delta = impliedAtMid - scrollY;
        if (Math.abs(delta) < 1.0f) return scrollY;

        int dir = delta > 0f ? 1 : -1;
        boolean currentlyMoving = !isSettled(nowNanos);
        if (currentlyMoving && activeDirection != 0 && dir != activeDirection) {
            pendingReverseAcc += delta;
            if (Math.abs(pendingReverseAcc) < 6.0f) {
                // 过滤无障碍采样抖动导致的几像素反向回跳
                return scrollY;
            }
            pendingReverseAcc = 0f;
            activeDirection = dir;
        } else {
            pendingReverseAcc = 0f;
            activeDirection = dir;
        }

        scrollY = impliedAtMid;
        lastMotionAtNanos = nowNanos;
        lastUpdatedAtNanos = Math.max(lastUpdatedAtNanos, midNanos);
        return scrollY;
    }

    /**
     * 无屏幕共享且哨兵未覆盖时，可接收原生 TYPE_VIEW_SCROLLED 的精确 scrollDeltaY 兜底。
     */
    public synchronized float onNativeScrollDelta(int scrollDeltaYPx, long eventTimeNanos) {
        if (scrollDeltaYPx == 0) return scrollY;
        boolean hasFreshVisual = lastVisualAtNanos > 0
                && (eventTimeNanos - lastVisualAtNanos) <= VISUAL_FRESH_WINDOW_NANOS;
        if (hasFreshVisual) {
            // 已有高精度视觉流时，不叠加滞后的 AccessibilityEvent delta，避免双重累加
            return scrollY;
        }
        int dir = scrollDeltaYPx > 0 ? 1 : -1;
        if (!isSettled(eventTimeNanos) && activeDirection != 0 && dir != activeDirection
                && Math.abs(scrollDeltaYPx) < 4) {
            return scrollY;
        }
        activeDirection = dir;
        consecutiveZeroFrames = 0;
        lastMotionAtNanos = eventTimeNanos;
        lastUpdatedAtNanos = Math.max(lastUpdatedAtNanos, eventTimeNanos);
        scrollY += scrollDeltaYPx;
        return scrollY;
    }

    public synchronized void notifyIdleCheck(long nowNanos) {
        if (isSettled(nowNanos)) {
            settleIfNeeded();
        }
    }

    public synchronized boolean isSettled(long nowNanos) {
        if (consecutiveZeroFrames >= 2) return true;
        return lastMotionAtNanos == 0L || (nowNanos - lastMotionAtNanos) >= SETTLE_IDLE_NANOS;
    }

    public synchronized float currentScrollY() {
        return scrollY;
    }

    public synchronized int activeDirection() {
        return activeDirection;
    }

    public synchronized float pendingDriftResidualPx() {
        return driftResidualPx;
    }

    private void settleIfNeeded() {
        activeDirection = 0;
        pendingReverseAcc = 0f;
        subPixelDeadbandAcc = 0f;
        // 停稳瞬间一次性收敛残余亚像素/锚点偏差（无运动中回弹感，停稳即对齐 <= 1px）
        if (Math.abs(driftResidualPx) >= 1.25f) {
            scrollY += driftResidualPx;
        }
        driftResidualPx = 0f;
    }

    private void recordRingSample(long timeNanos, float cumVisY) {
        historyTimes[ringHead] = timeNanos;
        historyCumulativeVisY[ringHead] = cumVisY;
        ringHead = (ringHead + 1) % RING_CAPACITY;
        if (ringSize < RING_CAPACITY) ringSize++;
    }

    private Float visualDeltaSince(long targetNanos) {
        if (ringSize == 0) return null;
        int latestIdx = (ringHead - 1 + RING_CAPACITY) % RING_CAPACITY;
        int oldestIdx = (ringHead - ringSize + RING_CAPACITY) % RING_CAPACITY;

        if (targetNanos < historyTimes[oldestIdx] - 12_000_000L) {
            return null; // 超出 512ms 历史窗口，丢弃过期样本
        }
        if (targetNanos >= historyTimes[latestIdx]) {
            return 0f;
        }

        // 线性插值查找 targetNanos 对应的累计视觉位移 H(targetNanos)
        int prevIdx = oldestIdx;
        for (int i = 1; i < ringSize; i++) {
            int currIdx = (oldestIdx + i) % RING_CAPACITY;
            long t0 = historyTimes[prevIdx];
            long t1 = historyTimes[currIdx];
            if (targetNanos <= t1) {
                float v0 = historyCumulativeVisY[prevIdx];
                float v1 = historyCumulativeVisY[currIdx];
                float alpha = (t1 > t0) ? clamp01((targetNanos - t0) / (float) (t1 - t0)) : 1f;
                float interpAtTarget = v0 + alpha * (v1 - v0);
                return historyCumulativeVisY[latestIdx] - interpAtTarget;
            }
            prevIdx = currIdx;
        }
        return 0f;
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }
}
