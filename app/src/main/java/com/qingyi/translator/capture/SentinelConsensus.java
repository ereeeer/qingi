package com.qingyi.translator.capture;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 同容器多哨兵相位校验。纯函数，不持有场景，也不改块坐标。
 *
 * <p>只回答一件事：这批观测能不能改写容器的 scrollY。
 * 偏差大于 {@link #AGREE_PX} 时记 splitRejected，相位保持原值。
 * 不比已接受样本更新的观测记 staleRejected，同样不改相位。
 * 视口截断框和静态栏不参与投票，避免半截坐标把刚体拽歪。
 * 没有速度项，调用方等待期间不会从这里得到提前量。
 */
public final class SentinelConsensus {
    /** 同一容器未截断哨兵隐含位移的最大允许极差。超过则整批拒止。 */
    public static final int AGREE_PX = 8;

    private SentinelConsensus() {}

    /**
     * 一条哨兵读数。docTop 必须是先前未截断时烘焙的文档坐标，screenTop 是这次屏幕观测。
     * 隐含相位 = docTop - screenTop。未烘焙、截断、静态栏都不能当哨兵。
     */
    public record Reading(
            int containerId,
            String blockKey,
            int docTop,
            int screenTop,
            boolean baked,
            boolean clipped,
            boolean chrome,
            long sampledAtNanos
    ) {}

    /** 容器当前相位。初次使用 {@link #initial(int)}，acceptedAtNanos 为 Long.MIN_VALUE。 */
    public record Phase(int containerId, float scrollY, long acceptedAtNanos) {}

    /**
     * 一次校验结果。phaseChanged 为 false 时 scrollY 等于入参相位。
     * consumed 为 true 时，调用方仍要把 acceptedAtNanos 推进到本次 sampleNanos，
     * 包括分歧拒止；只有整批过期时 consumed 为 false。
     * splitRejected / staleRejected 为本次调用新增的计数，供指标层累加。
     */
    public record Decision(
            int containerId,
            boolean phaseChanged,
            boolean consumed,
            float scrollY,
            int splitRejected,
            int staleRejected,
            int clippedIgnored
    ) {}


    public static Phase initial(int containerId) {
        return new Phase(containerId, 0f, Long.MIN_VALUE);
    }

    public static int impliedScroll(int docTop, int screenTop) {
        return docTop - screenTop;
    }

    public static boolean agrees(int left, int right) {
        return Math.abs(left - right) <= AGREE_PX;
    }

    /**
     * 只处理与 current 同一 containerId 的读数。其他容器的读数忽略。
     * sampleNanos 必须严格晚于已接受时间，否则整批按过期剔除。
     */
    public static Decision evaluate(Phase current, List<Reading> readings, long sampleNanos) {
        if (current == null) {
            throw new IllegalArgumentException("current phase required");
        }
        if (sampleNanos <= current.acceptedAtNanos) {
            return hold(current, false, 0, 1, 0);
        }
        int stale = 0;
        int clipped = 0;
        int[] implied = new int[readings == null ? 0 : readings.size()];
        int count = 0;
        if (readings != null) {
            for (int i = 0; i < readings.size(); i++) {
                Reading reading = readings.get(i);
                if (reading == null || reading.containerId != current.containerId) {
                    continue;
                }
                if (reading.sampledAtNanos < current.acceptedAtNanos) {
                    stale++;
                    continue;
                }
                if (reading.clipped) {
                    clipped++;
                    continue;
                }
                if (reading.chrome || !reading.baked) {
                    continue;
                }
                implied[count++] = impliedScroll(reading.docTop, reading.screenTop);
            }
        }
        if (count == 0) {
            return hold(current, true, 0, stale, clipped);
        }
        int min = implied[0];
        int max = implied[0];
        for (int i = 1; i < count; i++) {
            if (implied[i] < min) {
                min = implied[i];
            }
            if (implied[i] > max) {
                max = implied[i];
            }
        }
        if (count >= 2 && max - min > AGREE_PX) {
            return hold(current, true, 1, stale, clipped);
        }
        float next = median(implied, count);
        boolean changed = Float.compare(next, current.scrollY) != 0;
        return new Decision(current.containerId, changed, true, next, 0, stale, clipped);
    }

    /** 按容器拆开一批读数。缺少相位的容器从 {@link #initial(int)} 起算。 */
    public static List<Decision> evaluateAll(List<Phase> phases, List<Reading> readings, long sampleNanos) {
        List<Integer> ids = new ArrayList<Integer>();
        if (phases != null) {
            for (int i = 0; i < phases.size(); i++) {
                if (phases.get(i) != null && !ids.contains(phases.get(i).containerId)) {
                    ids.add(phases.get(i).containerId);
                }
            }
        }
        if (readings != null) {
            for (int i = 0; i < readings.size(); i++) {
                Reading reading = readings.get(i);
                if (reading != null && !ids.contains(reading.containerId)) {
                    ids.add(reading.containerId);
                }
            }
        }
        List<Decision> out = new ArrayList<Decision>(ids.size());
        for (int i = 0; i < ids.size(); i++) {
            int id = ids.get(i);
            Phase phase = initial(id);
            if (phases != null) {
                for (int p = 0; p < phases.size(); p++) {
                    if (phases.get(p) != null && phases.get(p).containerId == id) {
                        phase = phases.get(p);
                        break;
                    }
                }
            }
            out.add(evaluate(phase, readings, sampleNanos));
        }
        return out;
    }

    private static Decision hold(Phase current, boolean consumed, int split, int stale, int clipped) {
        return new Decision(current.containerId, false, consumed, current.scrollY, split, stale, clipped);
    }

    private static float median(int[] values, int count) {
        int[] copy = Arrays.copyOf(values, count);
        Arrays.sort(copy);
        return copy[(count - 1) / 2];
    }
}
