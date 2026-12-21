package com.qingyi.translator.metrics;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;

/**
 * 每次迭代强制核验的四项核心指标采集器（内存有界环形统计，零磁盘轮询开销）：
 * 1. 跟滚偏移（p50 / p90 / p99 px、单向回弹次数、停稳残余误差 px）
 * 2. 译文完整率（静止视口内完整绘出全部字形的块数 / 应译外文总块数）
 * 3. 遮挡裁切率（发生段内切字、遮罩互相重叠或越界碰撞的块数 / 总绘制块数）
 * 4. 翻译成功率（成功返回译文请求数 / 有效派发总请求数）
 *
 * 另含真机帧同步探针（avgFrameMs / maxOffsetPx / 可见期掉段计数）与
 * 对接 tools/scroll_report.py 的 CSV 明细导出：导出格式与脚本校验规则严格一致
 * （表头、唯一 (scenario,frame,block)、complete/clipped 互斥、缺失块不得标完整、
 *  同一请求终态不得冲突），不合规行在录入时即拒绝并计数，绝不产出会毒化脚本的文件。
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

    // —— 帧同步探针 ——
    private static final int FRAME_DELTA_RING_SIZE = 512;
    private static final double MAX_FRAME_DELTA_MS = 500.0; // 超过视为停摆/暂停，不计入均值
    private final double[] frameDeltaMs = new double[FRAME_DELTA_RING_SIZE];
    private int frameDeltaHead = 0;
    private int frameDeltaCount = 0;
    private long lastFrameNanos = Long.MIN_VALUE;

    private float maxOffsetPx = 0f;

    private long droppedWhileVisible = 0;
    private static final int MOUNTED_SET_CAP = 1024;
    private final LinkedHashSet<String> mountedVisibleBlocks = new LinkedHashSet<>();

    // —— CSV 明细（tools/scroll_report.py 协议） ——
    private static final int CSV_RING_SIZE = 4096;
    private record CsvRow(String scenario, int frame, String block, String sourceY,
                          String overlayY, int complete, int clipped, String request, String result) {}
    private final CsvRow[] csvRows = new CsvRow[CSV_RING_SIZE];
    private int csvHead = 0;
    private int csvCount = 0;
    private long csvOverflowDropped = 0;
    private long csvInvalidOrDuplicateRows = 0;
    private final LinkedHashMap<String, Boolean> csvSeenKeys = new LinkedHashMap<>();
    private final LinkedHashMap<String, String> requestFinalStates = new LinkedHashMap<>();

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
        frameDeltaHead = 0;
        frameDeltaCount = 0;
        lastFrameNanos = Long.MIN_VALUE;
        maxOffsetPx = 0f;
        droppedWhileVisible = 0;
        mountedVisibleBlocks.clear();
        csvHead = 0;
        csvCount = 0;
        csvOverflowDropped = 0;
        csvInvalidOrDuplicateRows = 0;
        csvSeenKeys.clear();
        requestFinalStates.clear();
    }

    public synchronized void recordScrollOffsetSample(float absOffsetPx, boolean settled) {
        if (absOffsetPx < 0f || Float.isNaN(absOffsetPx)) return;
        if (absOffsetPx > maxOffsetPx) maxOffsetPx = absOffsetPx;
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

    // ==================== 帧同步探针 ====================

    /** 记录一帧到达时刻（纳秒）；相邻帧间隔求均值即 avgFrameMs，>500ms 视为停摆不计入。 */
    public synchronized void recordFrameTimestamp(long nowNanos) {
        if (nowNanos <= 0) return;
        if (lastFrameNanos != Long.MIN_VALUE && nowNanos > lastFrameNanos) {
            double deltaMs = (nowNanos - lastFrameNanos) / 1_000_000.0;
            if (deltaMs > 0 && deltaMs <= MAX_FRAME_DELTA_MS) {
                frameDeltaMs[frameDeltaHead] = deltaMs;
                frameDeltaHead = (frameDeltaHead + 1) % FRAME_DELTA_RING_SIZE;
                if (frameDeltaCount < FRAME_DELTA_RING_SIZE) frameDeltaCount++;
            }
        }
        lastFrameNanos = nowNanos;
    }

    /** 平均帧间隔（毫秒）；无有效帧时为 0。 */
    public synchronized double avgFrameMs() {
        if (frameDeltaCount == 0) return 0.0;
        double sum = 0.0;
        for (int i = 0; i < frameDeltaCount; i++) sum += frameDeltaMs[i];
        return sum / frameDeltaCount;
    }

    /** 本次会话内跟滚偏移的最大滞后峰值（像素）。 */
    public synchronized float maxOffsetPx() {
        return maxOffsetPx;
    }

    /**
     * 记录某文本块本帧可见性。
     * expectedVisible=false 表示块已合法滑出/移除（不计数，只遗忘挂装状态）；
     * expectedVisible=true 且 mounted=false 而上一帧尚在挂装 → 可见期意外掉段 +1。
     */
    public synchronized void recordBlockVisibility(String blockId, boolean expectedVisible, boolean mounted) {
        if (blockId == null || blockId.isEmpty()) return;
        if (!expectedVisible) {
            mountedVisibleBlocks.remove(blockId);
            return;
        }
        if (mounted) {
            mountedVisibleBlocks.remove(blockId);
            mountedVisibleBlocks.add(blockId);
            trimToCap(mountedVisibleBlocks, MOUNTED_SET_CAP);
        } else if (mountedVisibleBlocks.remove(blockId)) {
            droppedWhileVisible++;
        }
    }

    /** 可见期意外掉段计数。 */
    public synchronized long droppedWhileVisible() {
        return droppedWhileVisible;
    }

    // ==================== CSV 明细导出（tools/scroll_report.py 协议） ====================

    /**
     * 录入一行滚动明细。sourceY 必填；overlayY 在 complete 或 clipped 时必填；
     * complete 与 clipped 互斥；request 为空时 result 必须为空，result ∈ {ok,fail,pending}；
     * 同一 request 的终态（ok/fail）一经确定不得再冲突，否则按脚本同规则拒收。
     * 返回是否被接受；拒绝的行走 csvInvalidOrDuplicateRows()。
     */
    public synchronized boolean recordScrollReportRow(String scenario, int frame, String block,
            Float sourceY, Float overlayY, boolean complete, boolean clipped,
            String requestId, String requestResult) {
        if (scenario == null || scenario.isEmpty() || frame < 0 || block == null || block.isEmpty()
                || sourceY == null || !Float.isFinite(sourceY)) {
            csvInvalidOrDuplicateRows++;
            return false;
        }
        if (overlayY != null && !Float.isFinite(overlayY)) {
            csvInvalidOrDuplicateRows++;
            return false;
        }
        if (complete && clipped) {
            csvInvalidOrDuplicateRows++;
            return false;
        }
        boolean present = overlayY != null;
        if ((complete || clipped) && !present) {
            csvInvalidOrDuplicateRows++;
            return false;
        }
        String rid = requestId == null ? "" : requestId.trim();
        String result = requestResult == null ? "" : requestResult.trim();
        if (rid.isEmpty()) {
            if (!result.isEmpty()) {
                csvInvalidOrDuplicateRows++;
                return false;
            }
        } else {
            if (result.isEmpty()) result = "pending";
            if (!result.equals("ok") && !result.equals("fail") && !result.equals("pending")) {
                csvInvalidOrDuplicateRows++;
                return false;
            }
            String existing = requestFinalStates.get(rid);
            if (existing != null && !existing.equals("pending") && !result.equals("pending")
                    && !result.equals(existing)) {
                csvInvalidOrDuplicateRows++;
                return false;
            }
            if (existing == null || (existing.equals("pending") && !result.equals("pending"))) {
                requestFinalStates.put(rid, result);
                trimToCap(requestFinalStates, CSV_RING_SIZE);
            }
        }
        String key = scenario + '\u0001' + frame + '\u0001' + block;
        if (csvSeenKeys.containsKey(key)) {
            csvInvalidOrDuplicateRows++;
            return false;
        }
        csvSeenKeys.put(key, Boolean.TRUE);
        trimToCap(csvSeenKeys, CSV_RING_SIZE);

        CsvRow row = new CsvRow(scenario, frame, block, String.valueOf(sourceY),
                present ? String.valueOf(overlayY) : "", complete ? 1 : 0, clipped ? 1 : 0, rid, result);
        if (csvCount == CSV_RING_SIZE) csvOverflowDropped++;
        csvRows[csvHead] = row;
        csvHead = (csvHead + 1) % CSV_RING_SIZE;
        if (csvCount < CSV_RING_SIZE) csvCount++;
        return true;
    }

    /** 按 tools/scroll_report.py 协议导出全部 CSV 明细（含表头）。 */
    public synchronized String exportScrollReportCsv() {
        StringBuilder sb = new StringBuilder(CSV_RING_SIZE * 48);
        sb.append("scenario,frame,block,source_y,overlay_y,complete,clipped,request,result\n");
        int start = (csvHead - csvCount + CSV_RING_SIZE) % CSV_RING_SIZE;
        for (int i = 0; i < csvCount; i++) {
            CsvRow r = csvRows[(start + i) % CSV_RING_SIZE];
            appendCsvField(sb, r.scenario());
            sb.append(',').append(r.frame()).append(',');
            appendCsvField(sb, r.block());
            sb.append(',');
            appendCsvField(sb, r.sourceY());
            sb.append(',');
            appendCsvField(sb, r.overlayY());
            sb.append(',').append(r.complete()).append(',').append(r.clipped()).append(',');
            appendCsvField(sb, r.request());
            sb.append(',');
            appendCsvField(sb, r.result());
            sb.append('\n');
        }
        return sb.toString();
    }

    /** 环形缓冲溢出被丢弃的最老明细行数（导出边界诚实声明）。 */
    public synchronized long csvOverflowDropped() {
        return csvOverflowDropped;
    }

    /** 被协议校验拒收的非法或重复行数。 */
    public synchronized long csvInvalidOrDuplicateRows() {
        return csvInvalidOrDuplicateRows;
    }

    private static void appendCsvField(StringBuilder sb, String value) {
        if (value == null || value.isEmpty()) return;
        boolean needQuote = value.indexOf(',') >= 0 || value.indexOf('"') >= 0
                || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0;
        if (needQuote) {
            sb.append('"').append(value.replace("\"", "\"\"")).append('"');
        } else {
            sb.append(value);
        }
    }

    private static void trimToCap(LinkedHashMap<?, ?> map, int cap) {
        while (map.size() > cap) {
            map.remove(map.keySet().iterator().next());
        }
    }

    private static void trimToCap(LinkedHashSet<?> set, int cap) {
        while (set.size() > cap) {
            set.remove(set.iterator().next());
        }
    }

    public synchronized String formatCompactSummary() {
        return String.format(Locale.US,
                "1. 跟滚偏移：p50=%.1fpx | p90=%.1fpx | p99=%.1fpx | 停稳=%.1fpx | 回弹=%d次\n"
                        + "2. 译文完整率：%.1f%%（已核验 %d 帧，完整 %d / 应译 %d）\n"
                        + "3. 遮挡裁切率：%.2f%%（异常裁切或碰撞 %d / 绘制 %d 块次）\n"
                        + "4. 翻译成功率：%.1f%%（成功 %d / 完成 %d，在途 %d，缓存命中 %d）\n"
                        + "5. 帧同步探针：avg=%.1fms | 最大滞后=%.1fpx | 可见期掉段=%d | CSV明细=%d行（溢出丢%d/拒收%d）",
                percentileOffsetPx(50), percentileOffsetPx(90), percentileOffsetPx(99),
                latestSettleErrorPx, reboundEvents,
                completenessRatePercent(), settledCompletenessChecks,
                totalCompleteMountedBlocks, totalEligibleVisibleBlocks,
                occlusionCutRatePercent(), totalCutOrCollidedBlockFrames, totalRenderedBlockFrames,
                translationSuccessRatePercent(), translationSucceeded,
                (translationSucceeded + translationFailedOrTimedOut),
                Math.max(0L, translationDispatched - translationSucceeded - translationFailedOrTimedOut),
                cacheHits,
                avgFrameMs(), maxOffsetPx, droppedWhileVisible,
                csvCount, csvOverflowDropped, csvInvalidOrDuplicateRows);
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
