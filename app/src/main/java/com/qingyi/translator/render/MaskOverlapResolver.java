package com.qingyi.translator.render;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * 纯几何遮罩重叠退让器（零 Android 依赖，纯 JVM 可单测）。
 *
 * <p>铁律：遮罩只做<b>整块平移</b>退让，绝不缩放、绝不裁切字形——宁可标记未消解，
 * 也不产出半截残字或互相叠压的译文块。对「未消解」的块，上层渲染管线应保持其
 * 原位置绘制，并把该帧计入 {@code AcceptanceMetrics.recordFrameRenderQuality}
 * 的碰撞数，让遮挡裁切率如实暴露，而不是藏掉译文。</p>
 *
 * <p>算法确定性：按优先级升序稳定排序后依次占位（优先级相同保持输入顺序）；
 * 后占位者若与已占位者重叠，先尝试向下平移至最小不重叠位置，被容器底边挡住则
 * 尝试向上，两向皆不可行则保持原位并标记 unresolved。已占位集合含未消解块，
 * 保证同一输入在任意运行环境输出完全一致。</p>
 */
public final class MaskOverlapResolver {

    /** 输入遮罩：屏幕坐标矩形（左闭右开）与占位优先级（数值越小越先占位）。 */
    public record MaskRect(String id, int left, int top, int right, int bottom, int priority) {
        public MaskRect {
            Objects.requireNonNull(id, "id must not be null");
            if (id.isEmpty()) {
                throw new IllegalArgumentException("id must not be empty");
            }
            if (right <= left || bottom <= top) {
                throw new IllegalArgumentException("degenerate rect: " + left + "," + top + "," + right + "," + bottom);
            }
        }

        public int width() {
            return right - left;
        }

        public int height() {
            return bottom - top;
        }
    }

    /** 消解结果：moved 表示发生了安全退让平移；unresolved 表示无法在不重叠的前提下放入容器。 */
    public record Placement(String id, int left, int top, int right, int bottom,
                            boolean moved, boolean unresolved) {
        public int width() {
            return right - left;
        }

        public int height() {
            return bottom - top;
        }
    }

    private MaskOverlapResolver() {
    }

    /**
     * 对一组屏幕坐标遮罩做确定性重叠消解。
     *
     * @param masks            输入遮罩（可为空列表）
     * @param containerLeft    可视容器左边界（屏幕坐标）
     * @param containerTop     可视容器上边界
     * @param containerRight   可视容器右边界
     * @param containerBottom  可视容器下边界
     * @param minGapPx         相邻遮罩间最小间隙（像素，&ge;0）
     * @return 与输入同序的结果列表（每项对应同下标的输入）
     */
    public static List<Placement> resolve(List<MaskRect> masks, int containerLeft, int containerTop,
                                          int containerRight, int containerBottom, int minGapPx) {
        if (containerRight <= containerLeft || containerBottom <= containerTop) {
            throw new IllegalArgumentException("degenerate container");
        }
        if (minGapPx < 0) {
            throw new IllegalArgumentException("minGapPx must be >= 0");
        }
        List<MaskRect> inputs = new ArrayList<>(masks);
        if (inputs.isEmpty()) {
            return new ArrayList<>();
        }
        // 稳定排序：优先级小者先占位，同优先级保持输入顺序
        List<Integer> order = new ArrayList<>(inputs.size());
        for (int i = 0; i < inputs.size(); i++) {
            order.add(i);
        }
        order.sort(Comparator.comparingInt((Integer idx) -> inputs.get(idx).priority()).thenComparingInt(idx -> idx));

        Placement[] byInput = new Placement[inputs.size()];
        List<int[]> occupied = new ArrayList<>(inputs.size());
        for (int idx : order) {
            MaskRect m = inputs.get(idx);
            byInput[idx] = placeOne(m, occupied, containerLeft, containerTop, containerRight, containerBottom, minGapPx);
            // 未消解块也按原位置计入已占位集合，保持确定性并防止后续块叠压上去
            Placement p = byInput[idx];
            occupied.add(new int[]{p.left(), p.top(), p.right(), p.bottom()});
        }
        List<Placement> result = new ArrayList<>(inputs.size());
        for (int i = 0; i < inputs.size(); i++) {
            result.add(byInput[i]);
        }
        return result;
    }

    private static Placement placeOne(MaskRect m, List<int[]> occupied,
                                      int cLeft, int cTop, int cRight, int cBottom, int gap) {
        int w = m.width();
        int h = m.height();
        if (w > cRight - cLeft || h > cBottom - cTop) {
            return new Placement(m.id(), m.left(), m.top(), m.right(), m.bottom(), false, true);
        }

        // 原位可行则不动
        if (within(m.left(), m.top(), w, h, cLeft, cTop, cRight, cBottom)
                && !overlapsAny(m.left(), m.top(), w, h, occupied, gap)) {
            return new Placement(m.id(), m.left(), m.top(), m.right(), m.bottom(), false, false);
        }

        // 向下最小退让
        int downTop = resolveDown(m.left(), m.top(), w, h, occupied, gap);
        if (downTop + h <= cBottom && within(downTop, h, cTop, cBottom)
                && !overlapsAny(m.left(), downTop, w, h, occupied, gap)) {
            return new Placement(m.id(), m.left(), downTop, m.left() + w, downTop + h, downTop != m.top(), false);
        }

        // 向上最小退让
        int upBottom = resolveUp(m.left(), m.bottom(), w, h, occupied, gap);
        int upTop = upBottom - h;
        if (upTop >= cTop && within(upTop, h, cTop, cBottom)
                && !overlapsAny(m.left(), upTop, w, h, occupied, gap)) {
            return new Placement(m.id(), m.left(), upTop, m.left() + w, upBottom, upTop != m.top(), false);
        }

        // 两向皆不可行：保持原位、如实标记，绝不缩放或裁切
        return new Placement(m.id(), m.left(), m.top(), m.right(), m.bottom(), false, true);
    }

    /** 向下迭代求最小不重叠 top（只与水平带相交的已占位者相互作用）。 */
    private static int resolveDown(int left, int top, int w, int h, List<int[]> occupied, int gap) {
        int t = top;
        boolean changed = true;
        int guard = 0;
        while (changed && guard++ <= occupied.size() + 2) {
            changed = false;
            for (int[] o : occupied) {
                if (horizontalBandOverlap(left, w, o)
                        && o[3] + gap > t && o[1] < t + h) {
                    t = o[3] + gap;
                    changed = true;
                }
            }
        }
        return t;
    }

    /** 向上迭代求最小不重叠 bottom。 */
    private static int resolveUp(int left, int bottom, int w, int h, List<int[]> occupied, int gap) {
        int b = bottom;
        boolean changed = true;
        int guard = 0;
        while (changed && guard++ <= occupied.size() + 2) {
            changed = false;
            for (int[] o : occupied) {
                if (horizontalBandOverlap(left, w, o)
                        && o[1] < b && o[3] - gap > b - h) {
                    b = o[1] - gap;
                    changed = true;
                }
            }
        }
        return b;
    }

    private static boolean horizontalBandOverlap(int left, int w, int[] o) {
        return left < o[2] && o[0] < left + w;
    }

    private static boolean overlapsAny(int left, int top, int w, int h, List<int[]> occupied, int gap) {
        for (int[] o : occupied) {
            if (left < o[2] + gap && o[0] < left + w + gap
                    && top < o[3] + gap && o[1] < top + h + gap) {
                return true;
            }
        }
        return false;
    }

    private static boolean within(int left, int top, int w, int h, int cLeft, int cTop, int cRight, int cBottom) {
        return left >= cLeft && top >= cTop && left + w <= cRight && top + h <= cBottom;
    }

    private static boolean within(int top, int h, int cTop, int cBottom) {
        return top >= cTop && top + h <= cBottom;
    }
}
